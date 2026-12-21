/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.ratelimit

import com.mozgobolt.core.utility.functions.closeAllResources
import com.mozgobolt.core.utility.functions.runSuspendCatching
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.plugins.ratelimit.RateLimiter
import io.lettuce.core.ClientOptions
import io.lettuce.core.ExperimentalLettuceCoroutinesApi
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisException
import io.lettuce.core.RedisNoScriptException
import io.lettuce.core.RedisURI
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.SocketOptions
import io.lettuce.core.TimeoutOptions
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.coroutines
import io.lettuce.core.resource.EpollProvider
import io.lettuce.core.resource.IOUringProvider
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import java.time.Duration as JavaDuration

private val logger = KotlinLogging.logger {}
private val REDIS_COMMAND_TIMEOUT = 2.seconds
private const val CONNECT_TIMEOUT_SECONDS = 2L
private const val KEEP_ALIVE_IDLE_SECONDS = 30L
private const val KEEP_ALIVE_INTERVAL_SECONDS = 10L
private const val KEEP_ALIVE_COUNT = 3
private const val TCP_USER_TIMEOUT_SECONDS = 30L
private const val MAX_REQUEST_QUEUE_SIZE = 2_048
private val BASE64_URL_ENCODER: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
private const val RATE_LIMIT_KEY_PREFIX = "mozgobolt:rate-limits:v2:"
private const val RATE_LIMIT_KEY_CONTEXT = "mozgobolt:rate-limits:v2"

@Suppress("MultilineRawStringIndentation") // Lua ignores leading whitespace; keep the script as a constant.
private const val RATE_LIMIT_SCRIPT =
    """
    local limit = tonumber(ARGV[1])
    local period = tonumber(ARGV[2])
    local weight = tonumber(ARGV[3])
    if weight > limit then
        return {0, 0, 0, period}
    end
    local time = redis.call('TIME')
    local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
    local capacity = period * limit
    local cost = period * weight

    local raw = redis.call('GET', KEYS[1])
    local lastNow = now
    local prevDebt = 0
    if raw then
        local sep = string.find(raw, ':', 1, true)
        if sep then
            lastNow = tonumber(string.sub(raw, 1, sep - 1)) or now
            prevDebt = tonumber(string.sub(raw, sep + 1)) or 0
        end
    end

    local elapsed = math.max(0, now - lastNow)
    local debt = math.max(0, prevDebt - elapsed * limit)
    local newDebt = debt + cost

    if newDebt > capacity then
        local remaining = math.floor(math.max(0, (capacity - debt) / period))
        local waitMs = math.max(1, math.ceil((newDebt - capacity) / limit))
        local refillAt = now + math.ceil(debt / limit)
        return {0, remaining, refillAt, waitMs}
    end

    local remaining = math.floor(math.max(0, (capacity - newDebt) / period))
    local ttlMs = math.max(1, math.ceil(newDebt / limit))
    redis.call('SET', KEYS[1], string.format('%.0f:%.0f', now, newDebt), 'PX', ttlMs)

    return {1, remaining, now + ttlMs, 0}
    """

/**
 * Shares atomic GCRA (Generic Cell Rate Algorithm) rate-limit buckets across application instances
 * using one Valkey/Redis script. Request identifiers use keyed hashes before they become Redis keys.
 */
class RedisRateLimitStore(
    redisUri: String,
    namespace: String,
    keySecret: String,
) {
    private val redisUri =
        RedisURI
            .create(redisUri)
            .apply { timeout = JavaDuration.ofMillis(REDIS_COMMAND_TIMEOUT.inWholeMilliseconds) }
    private val namespace = namespace.takeIf(String::isNotBlank) ?: error("Rate-limit namespace must not be blank")
    private val key =
        keySecret.takeIf(String::isNotBlank)?.let {
            SecretKeySpec(it.toByteArray(StandardCharsets.UTF_8), "HmacSHA256")
        } ?: error("Rate-limit key secret must not be blank")

    private val macThreadLocal =
        ThreadLocal.withInitial {
            Mac.getInstance("HmacSHA256").apply { init(key) }
        }

    @Volatile
    private var client: RedisClient? = null

    @Volatile
    private var connection: StatefulRedisConnection<String, String>? = null

    @Volatile
    private var scriptSha: String? = null

    @Synchronized
    fun start() {
        check(client == null) { "RedisRateLimitStore.start() may only be called once" }
        val newClient = RedisClient.create(redisUri)
        newClient.options = createClientOptions()
        try {
            val newConnection = newClient.connect()
            client = newClient
            connection = newConnection
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: Throwable,
        ) {
            newClient.shutdown()
            throw failure
        }
    }

    @Synchronized
    fun stop() {
        val redisConnection = connection
        val redisClient = client
        connection = null
        client = null
        scriptSha = null
        closeAllResources(
            { redisConnection?.close() },
            { redisClient?.shutdown() },
        )
    }

    fun rateLimiter(
        bucket: String,
        requestKey: Any,
        limit: Int,
        refillPeriod: Duration,
    ): RateLimiter {
        require(bucket.isNotBlank()) { "Rate-limit bucket must not be blank" }
        return RedisBackedRateLimiter(
            store = this,
            redisKey = redisKey(bucket, requestKey.toString()),
            limit = limit,
            refillPeriod = refillPeriod,
        )
    }

    @OptIn(ExperimentalLettuceCoroutinesApi::class)
    suspend fun ping() {
        val redisConnection =
            checkNotNull(connection) {
                "RedisRateLimitStore.start() must be called before ping()"
            }
        executeRedisCommand { redisConnection.coroutines().ping() }
    }

    @Suppress("GroovyScriptInjection") // The script is fixed; request-specific values are bound as EVAL args.
    @OptIn(ExperimentalLettuceCoroutinesApi::class)
    private suspend fun tryConsume(
        redisKey: String,
        limit: Int,
        refillPeriod: Duration,
        weight: Int,
    ): RateLimiter.State {
        require(limit > 0) { "Rate limit must be greater than zero" }
        require(weight > 0) { "Rate-limit request weight must be greater than zero" }
        val refillPeriodMillis = refillPeriod.inWholeMilliseconds
        require(refillPeriodMillis > 0) { "Rate-limit refill period must be at least one millisecond" }

        val redisConnection =
            checkNotNull(connection) {
                "RedisRateLimitStore.start() must be called before rate limiting"
            }
        val values =
            executeRedisCommand {
                evalRateLimitScript(
                    redisConnection = redisConnection,
                    redisKey = redisKey,
                    limitArg = limit.toString(),
                    periodArg = refillPeriodMillis.toString(),
                    weightArg = weight.toString(),
                )
            }

        check(values.size == SCRIPT_RESULT_SIZE) { "Redis rate-limit script returned an invalid result" }
        val isAllowed = values[ALLOWED_RESULT] == 1L
        val remaining = values[REMAINING_RESULT].toInt()
        val refillAt = values[REFILL_AT_RESULT]
        val toWait = values[WAIT_RESULT]
        return if (isAllowed) {
            RateLimiter.State.Available(remaining, limit, refillAt)
        } else {
            RateLimiter.State.Exhausted(toWait.milliseconds)
        }
    }

    @Suppress("GroovyScriptInjection") // Script source is fixed; values are bound as ARGV.
    @OptIn(ExperimentalLettuceCoroutinesApi::class)
    private suspend fun evalRateLimitScript(
        redisConnection: StatefulRedisConnection<String, String>,
        redisKey: String,
        limitArg: String,
        periodArg: String,
        weightArg: String,
    ): List<Long>? {
        val commands = redisConnection.coroutines()
        val cachedSha = scriptSha
        if (cachedSha != null) {
            try {
                return commands.evalsha<List<Long>>(
                    cachedSha,
                    ScriptOutputType.MULTI,
                    arrayOf(redisKey),
                    limitArg,
                    periodArg,
                    weightArg,
                )
            } catch (_: RedisNoScriptException) {
                scriptSha = null
            }
        }
        val loadedSha = commands.scriptLoad(RATE_LIMIT_SCRIPT)
        if (loadedSha != null) {
            scriptSha = loadedSha
        }
        return commands.eval<List<Long>>(
            RATE_LIMIT_SCRIPT,
            ScriptOutputType.MULTI,
            arrayOf(redisKey),
            limitArg,
            periodArg,
            weightArg,
        )
    }

    private fun createClientOptions(
        isNativeTransportAvailable: Boolean = EpollProvider.isAvailable() || IOUringProvider.isAvailable(),
    ): ClientOptions {
        val socketOptionsBuilder =
            SocketOptions
                .builder()
                .tcpNoDelay(true)
                .connectTimeout(JavaDuration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                .keepAlive(
                    SocketOptions.KeepAliveOptions
                        .builder()
                        .enable(true)
                        .idle(JavaDuration.ofSeconds(KEEP_ALIVE_IDLE_SECONDS))
                        .interval(JavaDuration.ofSeconds(KEEP_ALIVE_INTERVAL_SECONDS))
                        .count(KEEP_ALIVE_COUNT)
                        .build(),
                )
        if (isNativeTransportAvailable) {
            socketOptionsBuilder.tcpUserTimeout(
                SocketOptions.TcpUserTimeoutOptions
                    .builder()
                    .enable(true)
                    .tcpUserTimeout(JavaDuration.ofSeconds(TCP_USER_TIMEOUT_SECONDS))
                    .build(),
            )
        }
        val timeoutOptions = TimeoutOptions.enabled(JavaDuration.ofMillis(REDIS_COMMAND_TIMEOUT.inWholeMilliseconds))
        return ClientOptions
            .builder()
            .autoReconnect(true)
            .requestQueueSize(MAX_REQUEST_QUEUE_SIZE)
            .socketOptions(socketOptionsBuilder.build())
            .timeoutOptions(timeoutOptions)
            .build()
    }

    private fun redisKey(
        bucket: String,
        requestKey: String,
    ): String {
        val identity =
            "$RATE_LIMIT_KEY_CONTEXT\u0000$namespace\u0000$bucket\u0000$requestKey"
                .toByteArray(StandardCharsets.UTF_8)
        val digest = macThreadLocal.get().doFinal(identity)
        return RATE_LIMIT_KEY_PREFIX + BASE64_URL_ENCODER.encodeToString(digest)
    }

    private suspend fun <T : Any> executeRedisCommand(command: suspend () -> T?): T =
        runSuspendCatching {
            withTimeoutOrNull(REDIS_COMMAND_TIMEOUT) { command() } ?: throw RateLimitStoreUnavailableException()
        }.getOrElse { failure ->
            if (failure is RedisException) {
                logger.warn {
                    "Shared rate-limit storage failed (${failure.javaClass.simpleName}); rejecting the request"
                }
            }
            throw failure.toRateLimitStoreFailure()
        }

    private fun Throwable.toRateLimitStoreFailure() =
        when (this) {
            is RedisException,
            is RateLimitStoreUnavailableException,
            -> RateLimitStoreUnavailableException()

            else -> this
        }

    private class RedisBackedRateLimiter(
        private val store: RedisRateLimitStore,
        private val redisKey: String,
        private val limit: Int,
        private val refillPeriod: Duration,
    ) : RateLimiter {
        override suspend fun tryConsume(tokens: Int): RateLimiter.State =
            store.tryConsume(redisKey = redisKey, limit = limit, refillPeriod = refillPeriod, weight = tokens)
    }

    companion object {
        private const val SCRIPT_RESULT_SIZE = 4
        private const val ALLOWED_RESULT = 0
        private const val REMAINING_RESULT = 1
        private const val REFILL_AT_RESULT = 2
        private const val WAIT_RESULT = 3
    }
}

class RateLimitStoreUnavailableException : RuntimeException("Shared rate-limit storage is unavailable")

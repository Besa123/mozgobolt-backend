/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.health.routing

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.di.APP_LIFECYCLE_ATTRIBUTE
import com.mozgobolt.core.di.MESSAGE_RELAY_ATTRIBUTE
import com.mozgobolt.core.modules.plugin.RATE_LIMIT_STORE_ATTRIBUTE
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.runSuspendCatching
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.jdbc.selectValue
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}
private const val STATUS_KEY = "status"
private val DB_READINESS_TIMEOUT = 3.seconds
private val securityTxtContent: String = loadSecurityTxt()

private fun loadSecurityTxt(): String {
    val stream =
        checkNotNull(ProblemDetails::class.java.classLoader.getResourceAsStream("well-known/security.txt")) {
            "Missing classpath resource well-known/security.txt"
        }
    return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
}

fun Route.infrastructureRoutes(tx: TransactionalRunner) {
    infrastructureRoutes(
        checkDatabaseReady = {
            tx.transactional {
                selectValue(intLiteral(1)) == 1
            }
        },
    )
}

fun Route.infrastructureRoutes(checkDatabaseReady: suspend () -> Boolean) {
    get("/health") {
        call.respond(HttpStatusCode.OK, mapOf(STATUS_KEY to "healthy"))
    }

    get("/.well-known/security.txt") {
        call.respondText(
            text = securityTxtContent,
            contentType = ContentType.Text.Plain.withCharset(Charsets.UTF_8),
            status = HttpStatusCode.OK,
        )
    }

    get("/startup") {
        val lifecycle = call.application.attributes.getOrNull(APP_LIFECYCLE_ATTRIBUTE)
        if (lifecycle == null || lifecycle.isStarted) {
            call.respond(HttpStatusCode.OK, mapOf(STATUS_KEY to "started"))
        } else {
            call.respondProblem(status = HttpStatusCode.ServiceUnavailable, code = "STARTING")
        }
    }

    get("/ready") {
        val lifecycle = call.application.attributes.getOrNull(APP_LIFECYCLE_ATTRIBUTE)
        val unavailableCode =
            when {
                lifecycle?.isDraining == true -> "SERVER_DRAINING"
                lifecycle != null && !lifecycle.isStarted -> "STARTING"
                else -> probeDependencyUnavailableCode(call, checkDatabaseReady)
            }
        if (unavailableCode == null) {
            call.respond(HttpStatusCode.OK, mapOf(STATUS_KEY to "ready"))
        } else {
            call.respondProblem(status = HttpStatusCode.ServiceUnavailable, code = unavailableCode)
        }
    }
}

private suspend fun probeDependencyUnavailableCode(
    call: ApplicationCall,
    checkDatabaseReady: suspend () -> Boolean,
): String? {
    val isDatabaseReady = probeDatabaseReadiness(checkDatabaseReady)
    val isSharedRateLimitStoreReady = probeSharedRateLimitStore(call)
    val messageRelay =
        call.application.attributes
            .getOrNull(MESSAGE_RELAY_ATTRIBUTE)
    val isMessageRelayReady = messageRelay?.isReady != false
    val failureReason =
        when {
            !isDatabaseReady -> "DATABASE_UNAVAILABLE"
            !isSharedRateLimitStoreReady -> "RATE_LIMIT_STORE_UNAVAILABLE"
            !isMessageRelayReady -> "MESSAGE_RELAY_UNAVAILABLE"
            else -> null
        }
    return failureReason?.let { reason ->
        logger.warn { "Readiness probe failed: $reason" }
        "NOT_READY"
    }
}

private suspend fun probeDatabaseReadiness(checkDatabaseReady: suspend () -> Boolean): Boolean {
    val databaseProbe =
        withTimeoutOrNull(DB_READINESS_TIMEOUT) {
            runSuspendCatching { checkDatabaseReady() }
        }
    if (databaseProbe == null) logger.warn { "Readiness check database probe timed out" }
    return databaseProbe?.run {
        onError { logger.warn(it) { "Readiness check database probe failed" } }
            .getOrElse { false }
    } ?: false
}

private suspend fun probeSharedRateLimitStore(call: ApplicationCall): Boolean {
    val rateLimitStore = call.application.attributes.getOrNull(RATE_LIMIT_STORE_ATTRIBUTE) ?: return true
    val result =
        runSuspendCatching { rateLimitStore.ping() }
            .map { true }
            .onError { failure ->
                logger.warn {
                    "Readiness check shared rate-limit backend failed (${failure.javaClass.simpleName})"
                }
            }
    return result.getOrElse { false }
}

/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.health.routing

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.di.MESSAGE_RELAY_ATTRIBUTE
import com.mozgobolt.core.modules.plugin.RATE_LIMIT_STORE_ATTRIBUTE
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.runSuspendCatching
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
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

    get("/ready") {
        val databaseProbe =
            withTimeoutOrNull(DB_READINESS_TIMEOUT) {
                runSuspendCatching { checkDatabaseReady() }
            }
        if (databaseProbe == null) logger.warn { "Readiness check database probe timed out" }
        val isDatabaseReady =
            databaseProbe
                ?.let { probe ->
                    probe
                        .onError { logger.warn(it) { "Readiness check database probe failed" } }
                        .getOrElse { false }
                }
                ?: false
        val rateLimitStore = call.application.attributes.getOrNull(RATE_LIMIT_STORE_ATTRIBUTE)
        val isSharedRateLimitStoreReady =
            if (rateLimitStore == null) {
                true
            } else {
                val result =
                    runSuspendCatching { rateLimitStore.ping() }
                        .map { true }
                        .onError { failure ->
                            logger.warn {
                                "Readiness check shared rate-limit backend failed (${failure.javaClass.simpleName})"
                            }
                        }
                result.getOrElse { false }
            }
        val isMessageRelayReady =
            call.application.attributes
                .getOrNull(MESSAGE_RELAY_ATTRIBUTE)
                ?.isReady
                ?: true
        val isApplicationReady = isDatabaseReady && isSharedRateLimitStoreReady && isMessageRelayReady

        if (isApplicationReady) {
            call.respond(HttpStatusCode.OK, mapOf(STATUS_KEY to "ready"))
        } else {
            val code =
                when {
                    !isDatabaseReady -> "DATABASE_UNAVAILABLE"
                    !isSharedRateLimitStoreReady -> "RATE_LIMIT_STORE_UNAVAILABLE"
                    else -> "MESSAGE_RELAY_UNAVAILABLE"
                }
            call.respondProblem(status = HttpStatusCode.ServiceUnavailable, code = code)
        }
    }
}

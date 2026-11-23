/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.routing.dto.response.respondProblem
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.request.httpMethod

private val SAFE_HTTP_METHODS = setOf(HttpMethod.Get, HttpMethod.Head, HttpMethod.Options)

private val EarlyDataGuardPlugin =
    createApplicationPlugin("EarlyDataGuard") {
        onCall { call ->
            val isEarlyData =
                call.request.headers
                    .getAll("Early-Data")
                    .orEmpty()
                    .asSequence()
                    .flatMap { it.split(',').asSequence() }
                    .any { it.trim() == "1" }
            if (isEarlyData && call.request.httpMethod !in SAFE_HTTP_METHODS) {
                call.respondProblem(
                    status = HttpStatusCode.TooEarly,
                    code = "TOO_EARLY",
                    detail = "Early data is not accepted for state-changing requests",
                )
            }
        }
    }

fun Application.configureEarlyDataGuard() {
    install(EarlyDataGuardPlugin)
}

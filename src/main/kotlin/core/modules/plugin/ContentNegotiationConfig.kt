/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.modules.appEnvironment
import io.ktor.http.ContentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import kotlinx.serialization.json.Json

private val MERGE_PATCH_CONTENT_TYPE = ContentType("application", "merge-patch+json")

fun Application.configureContentNegotiation() {
    val appEnv = appEnvironment()
    val appJson =
        Json {
            prettyPrint = appEnv.isLocalOrTest
            ignoreUnknownKeys = false
        }
    install(ContentNegotiation) {
        json(appJson)
        json(appJson, contentType = MERGE_PATCH_CONTENT_TYPE)
    }
}

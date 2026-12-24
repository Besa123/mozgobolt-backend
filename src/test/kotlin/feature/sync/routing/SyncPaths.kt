/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.routing

import com.mozgobolt.core.TEST_JWT_AUDIENCE
import com.mozgobolt.core.TEST_JWT_ISSUER
import com.mozgobolt.core.TEST_JWT_SECRET
import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.core.testAccessTokenSessionValidator
import com.mozgobolt.feature.sync.data.DisabledPubNubSyncService
import com.mozgobolt.feature.sync.domain.PubNubSyncService
import com.mozgobolt.feature.sync.domain.SyncEventHub
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.service.InMemorySyncEventHub
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import java.time.Clock

object SyncPaths {
    private const val BASE = "/api/v1/sync"

    fun since(
        cursor: Long? = null,
        limit: Int? = null,
    ): String {
        val params =
            buildList {
                cursor?.let { add("since=$it") }
                limit?.let { add("limit=$it") }
            }
        return if (params.isEmpty()) BASE else "$BASE?${params.joinToString("&")}"
    }

    fun pubNubAccess(): String = "$BASE/pubnub-access"
}

fun Application.installSyncRoutesTestApp(
    syncService: SyncService,
    syncEventHub: SyncEventHub = InMemorySyncEventHub(),
    accessTokenSessionValidator: AccessTokenSessionValidator = testAccessTokenSessionValidator(),
    pubNubSyncService: PubNubSyncService = DisabledPubNubSyncService(),
    jwtClock: Clock = Clock.systemUTC(),
    isUserEmailVerified: suspend (Long) -> Boolean = { true },
) {
    installTestModules(
        accessTokenSessionValidator = accessTokenSessionValidator,
        tokenManager =
            JwtTokenManager(
                secret = TEST_JWT_SECRET,
                audience = TEST_JWT_AUDIENCE,
                issuer = TEST_JWT_ISSUER,
                clock = jwtClock,
            ),
    )
    routing {
        apiV1 {
            syncRoutes(
                syncService = syncService,
                syncEventHub = syncEventHub,
                accessTokenSessionValidator = accessTokenSessionValidator,
                pubNubSyncService = pubNubSyncService,
                isUserEmailVerified = isUserEmailVerified,
            )
        }
    }
}

suspend fun ApplicationTestBuilder.getJson(
    path: String,
    userId: Long? = 1,
    block: HttpRequestBuilder.() -> Unit = {},
): HttpResponse =
    client.get(path) {
        contentType(ContentType.Application.Json)
        userId?.let { bearerAuth(testAccessTokenFor(it)) }
        block()
    }

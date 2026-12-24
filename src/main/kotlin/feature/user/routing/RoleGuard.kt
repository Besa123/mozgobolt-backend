/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.currentUserRoleOrNull
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.feature.user.domain.model.UserRole
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.application.isHandled
import io.ktor.server.auth.AuthenticationChecked
import io.ktor.server.auth.authentication
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.routing.Route
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.server.routing.intercept

fun Route.vendorOnly(build: Route.() -> Unit): Route = requireRoles(setOf(UserRole.VENDOR), build)

fun Route.buyerOnly(build: Route.() -> Unit): Route = requireRoles(setOf(UserRole.BUYER), build)

fun Route.anyAuthenticatedRole(build: Route.() -> Unit): Route = requireRoles(UserRole.entries.toSet(), build)

@Suppress("DEPRECATION") // Call-phase guard short-circuits child Call interceptors if plugin already responded.
fun Route.requireRoles(
    allowedRoles: Set<UserRole>,
    build: Route.() -> Unit,
): Route {
    require(allowedRoles.isNotEmpty()) { "allowedRoles must not be empty" }
    val allowedRoleNames = allowedRoles.map { it.name }.toSet()
    val child = createChild(RoleAuthorizationRouteSelector(allowedRoleNames))
    child.install(RoleAuthorizationPlugin) {
        this.allowedRoleNames = allowedRoleNames
    }
    child.intercept(ApplicationCallPipeline.Call) {
        if (context.response.isCommitted || context.isHandled) {
            finish()
        }
    }
    child.build()
    return child
}

@Suppress("DEPRECATION") // Call-phase guard short-circuits child Call interceptors if plugin already responded.
fun Route.requireVerifiedEmail(
    isUserEmailVerified: suspend (Long) -> Boolean,
    message: String = "Verify your email address before continuing",
    build: Route.() -> Unit,
): Route {
    val child = createChild(VerifiedEmailRouteSelector())
    child.install(VerifiedEmailPlugin) {
        this.isUserEmailVerified = isUserEmailVerified
        this.message = message
    }
    child.intercept(ApplicationCallPipeline.Call) {
        if (context.response.isCommitted || context.isHandled) {
            finish()
        }
    }
    child.build()
    return child
}

fun Route.requireVerifiedBuyerEmail(
    isUserEmailVerified: suspend (Long) -> Boolean,
    message: String,
    build: Route.() -> Unit,
): Route = requireVerifiedEmail(isUserEmailVerified = isUserEmailVerified, message = message, build = build)

private class RoleAuthorizationConfig {
    var allowedRoleNames: Set<String> = emptySet()
}

private val RoleAuthorizationPlugin =
    createRouteScopedPlugin(
        name = "RoleAuthorization",
        createConfiguration = ::RoleAuthorizationConfig,
    ) {
        val allowedRoleNames = pluginConfig.allowedRoleNames
        on(AuthenticationChecked) { call ->
            if (call.response.isCommitted || call.isHandled) return@on
            if (call.principal<JWTPrincipal>() == null) {
                if (call.authentication.allFailures.isEmpty()) {
                    call.respondUnauthorized()
                }
                return@on
            }
            val role = call.currentUserRoleOrNull()
            if (role == null || role !in allowedRoleNames) {
                call.respondProblem(status = HttpStatusCode.Forbidden, code = "FORBIDDEN")
            }
        }
    }

// Non-data class: identity equality ensures sibling wrapper blocks get distinct child route nodes.
private class RoleAuthorizationRouteSelector(
    private val allowedRoleNames: Set<String>,
) : RouteSelector() {
    override suspend fun evaluate(
        context: RoutingResolveContext,
        segmentIndex: Int,
    ): RouteSelectorEvaluation = RouteSelectorEvaluation.Transparent

    override fun toString(): String =
        allowedRoleNames
            .sorted()
            .joinToString(separator = ",", prefix = "(roles:", postfix = ")")
}

private class VerifiedEmailConfig {
    var isUserEmailVerified: suspend (Long) -> Boolean = { false }
    var message: String = ""
}

private val VerifiedEmailPlugin =
    createRouteScopedPlugin(
        name = "VerifiedEmail",
        createConfiguration = ::VerifiedEmailConfig,
    ) {
        val isUserEmailVerified = pluginConfig.isUserEmailVerified
        val message = pluginConfig.message
        on(AuthenticationChecked) { call ->
            if (call.response.isCommitted || call.isHandled) return@on
            if (call.principal<JWTPrincipal>() == null) {
                if (call.authentication.allFailures.isEmpty()) {
                    call.respondUnauthorized()
                }
                return@on
            }
            val userId = call.currentUserIdOrNull()
            if (userId == null || !isUserEmailVerified(userId)) {
                call.respondProblem(
                    status = HttpStatusCode.Forbidden,
                    code = "EMAIL_NOT_VERIFIED",
                    detail = message,
                )
            }
        }
    }

// Non-data class: identity equality ensures sibling wrapper blocks get distinct child route nodes.
private class VerifiedEmailRouteSelector : RouteSelector() {
    override suspend fun evaluate(
        context: RoutingResolveContext,
        segmentIndex: Int,
    ): RouteSelectorEvaluation = RouteSelectorEvaluation.Transparent

    override fun toString(): String = "(verifiedEmail)"
}

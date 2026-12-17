/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.pluginOrNull
import io.ktor.server.request.path
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.PathSegmentConstantRouteSelector
import io.ktor.server.routing.PathSegmentOptionalParameterRouteSelector
import io.ktor.server.routing.PathSegmentParameterRouteSelector
import io.ktor.server.routing.PathSegmentTailcardRouteSelector
import io.ktor.server.routing.PathSegmentWildcardRouteSelector
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingRoot

internal fun resolveAllowHeader(call: ApplicationCall): String {
    val root = call.application.pluginOrNull(RoutingRoot) ?: return ""
    val segments =
        call.request
            .path()
            .split('/')
            .filter { it.isNotEmpty() }
    val methods = linkedSetOf<String>()
    collectMethods(node = root, segments = segments, index = 0, methods = methods)
    if (HttpMethod.Get.value in methods) {
        methods.add(HttpMethod.Head.value)
    }
    return methods.sorted().joinToString(", ")
}

private fun collectMethods(
    node: RoutingNode,
    segments: List<String>,
    index: Int,
    methods: MutableSet<String>,
) {
    val selector = node.selector
    if (selector is HttpMethodRouteSelector && index == segments.size) {
        methods.add(selector.method.value)
        return
    }
    for (child in node.children) {
        collectChildMethods(child = child, segments = segments, index = index, methods = methods)
    }
}

private fun collectChildMethods(
    child: RoutingNode,
    segments: List<String>,
    index: Int,
    methods: MutableSet<String>,
) {
    when (val childSelector = child.selector) {
        is PathSegmentConstantRouteSelector -> {
            if (index < segments.size && childSelector.value == segments[index]) {
                collectMethods(node = child, segments = segments, index = index + 1, methods = methods)
            }
        }

        is PathSegmentParameterRouteSelector,
        is PathSegmentWildcardRouteSelector,
        -> {
            if (index < segments.size) {
                collectMethods(node = child, segments = segments, index = index + 1, methods = methods)
            }
        }

        is PathSegmentOptionalParameterRouteSelector -> {
            collectMethods(node = child, segments = segments, index = index, methods = methods)
            if (index < segments.size) {
                collectMethods(node = child, segments = segments, index = index + 1, methods = methods)
            }
        }

        is PathSegmentTailcardRouteSelector -> {
            collectMethods(node = child, segments = segments, index = segments.size, methods = methods)
        }

        else -> {
            collectMethods(node = child, segments = segments, index = index, methods = methods)
        }
    }
}

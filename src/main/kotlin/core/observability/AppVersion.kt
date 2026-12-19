/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.observability

import java.io.IOException
import java.io.InputStream
import java.util.Properties

/**
 * Resolves the application version exposed as the `version` common tag on every Prometheus metric.
 * The value is filtered into `build-info.properties` by Gradle's `processResources` task.
 */
object AppVersion {
    private const val RESOURCE = "build-info.properties"
    private const val VERSION_KEY = "version"
    private const val UNFILTERED_PLACEHOLDER = "@version@"
    private const val UNKNOWN = "unknown"

    /** The resolved build version, or [UNKNOWN] when the resource is absent or unfiltered. */
    val current: String by lazy { loadVersion() }

    private fun loadVersion(): String {
        val stream = javaClass.classLoader.getResourceAsStream(RESOURCE)
        if (stream == null) return UNKNOWN
        val value = readVersion(stream)
        return if (value.isNotBlank() && value != UNFILTERED_PLACEHOLDER) value else UNKNOWN
    }

    private fun readVersion(stream: InputStream): String =
        try {
            stream.use { input ->
                val properties = Properties()
                properties.load(input)
                properties.getProperty(VERSION_KEY).orEmpty()
            }
        } catch (_: IOException) {
            UNKNOWN
        }
}

/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.di

import com.mozgobolt.core.modules.AppEnvironment

/** Returns [configured] when set; production-hardened environments require it, others use [fallback]. */
internal fun secretOrFallback(
    configured: String,
    envName: String,
    runtimeEnvironment: AppEnvironment,
    fallback: () -> String,
): String =
    configured.takeIf(String::isNotBlank)
        ?: if (runtimeEnvironment.isProductionHardened) {
            error("$envName must be configured in production")
        } else {
            fallback()
        }

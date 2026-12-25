/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.validation

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.utility.functions.runSyncCatching
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** Reports whether [value] is a valid ISO-8601 calendar date. */
fun isValidIsoDate(value: String): Boolean =
    runSyncCatching { LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE) } is AppResult.Success

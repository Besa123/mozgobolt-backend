/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.jdbc.selectValue
import java.time.Instant

/** Reads PostgreSQL's UTC wall clock inside the caller's active Exposed transaction. */
internal object PostgresDatabaseClock {
    private val CLOCK_TIMESTAMP = CustomFunction<Instant>("clock_timestamp", InstantTimestamptzColumnType())

    fun now(): Instant = selectValue(CLOCK_TIMESTAMP)
}

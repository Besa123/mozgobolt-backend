/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi
import java.io.InputStream
import java.sql.Timestamp
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class InstantTimestamptzColumnTypeTest {
    private class RecordingPreparedStatement : PreparedStatementApi {
        var lastNullIndex: Int? = null
        var lastSetIndex: Int? = null
        var lastSetValue: Any? = null

        override fun set(
            index: Int,
            value: Any,
            columnType: IColumnType<*>,
        ) {
            lastSetIndex = index
            lastSetValue = value
        }

        override fun setNull(
            index: Int,
            columnType: IColumnType<*>,
        ) {
            lastNullIndex = index
        }

        override fun setInputStream(
            index: Int,
            inputStream: InputStream,
            setAsBlobObject: Boolean,
        ) = error("unused")

        override fun setArray(
            index: Int,
            type: ArrayColumnType<*, *>,
            array: Array<*>,
        ) = error("unused")
    }

    private val columnType = InstantTimestamptzColumnType()

    @Test
    fun `exposes PostgreSQL TIMESTAMPTZ metadata and formats UTC literals`() {
        val instant = Instant.parse("2026-03-08T07:30:00.123456Z")

        assertEquals("TIMESTAMP WITH TIME ZONE", columnType.sqlType())
        assertTrue(columnType.hasTimePart)
        assertEquals(OffsetDateTime.ofInstant(instant, ZoneOffset.UTC), columnType.notNullValueToDB(instant))
        assertEquals("'2026-03-08T07:30:00.123456Z'", columnType.nonNullValueToString(instant))
        assertEquals(
            "'2026-03-08T07:30:00.123456Z'::timestamp with time zone",
            columnType.nonNullValueAsDefaultString(instant),
        )
    }

    @Test
    fun `reads OffsetDateTime, ZonedDateTime, Instant, Timestamp, and text formats`() {
        val instant = Instant.parse("2026-03-08T07:30:00.123456Z")

        assertEquals(
            instant,
            columnType.valueFromDB(OffsetDateTime.ofInstant(instant, ZoneOffset.ofHours(2))),
        )
        assertEquals(
            instant,
            columnType.valueFromDB(ZonedDateTime.ofInstant(instant, ZoneId.of("America/New_York"))),
        )
        assertEquals(instant, columnType.valueFromDB(instant))
        assertEquals(instant, columnType.valueFromDB(Timestamp.from(instant)))
        assertEquals(instant, columnType.valueFromDB("2026-03-08T09:30:00.123456+02:00"))
        assertEquals(instant, columnType.valueFromDB("2026-03-08 07:30:00.123456+00"))
        assertEquals(
            Instant.parse("2026-03-08T07:30:00Z"),
            columnType.valueFromDB("2026-03-08 09:30:00+02"),
        )
        assertFailsWith<IllegalStateException> {
            columnType.valueFromDB(42)
        }
    }

    @Test
    fun `binds Instant as UTC OffsetDateTime and delegates null values`() {
        val instant = Instant.parse("2026-11-01T05:30:00Z")
        val statement = RecordingPreparedStatement()

        columnType.setParameter(statement, 1, instant)
        assertEquals(1, statement.lastSetIndex)
        assertEquals(OffsetDateTime.ofInstant(instant, ZoneOffset.UTC), statement.lastSetValue)

        columnType.setParameter(statement, 2, null)
        assertEquals(2, statement.lastNullIndex)
    }
}

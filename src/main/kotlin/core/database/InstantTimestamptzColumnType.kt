/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.IDateColumnType
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import java.sql.Timestamp
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException

/** Maps [Instant] values to PostgreSQL `TIMESTAMP WITH TIME ZONE` via UTC [OffsetDateTime]. */
class InstantTimestamptzColumnType :
    ColumnType<Instant>(),
    IDateColumnType {
    override val hasTimePart: Boolean = true

    override fun sqlType(): String = "TIMESTAMP WITH TIME ZONE"

    override fun notNullValueToDB(value: Instant): Any = OffsetDateTime.ofInstant(value, ZoneOffset.UTC)

    override fun setParameter(
        stmt: PreparedStatementApi,
        index: Int,
        value: Any?,
    ) {
        val normalized = if (value is Instant) OffsetDateTime.ofInstant(value, ZoneOffset.UTC) else value
        super.setParameter(stmt, index, normalized)
    }

    override fun readObject(
        rs: RowApi,
        index: Int,
    ): Any? = rs.getObject(index, OffsetDateTime::class.java, this)

    override fun nonNullValueToString(value: Instant): String = "'${OffsetDateTime.ofInstant(value, ZoneOffset.UTC)}'"

    override fun nonNullValueAsDefaultString(value: Instant): String =
        "'${OffsetDateTime.ofInstant(value, ZoneOffset.UTC)}'::timestamp with time zone"

    override fun valueFromDB(value: Any): Instant =
        when (value) {
            is OffsetDateTime -> value.toInstant()
            is ZonedDateTime -> value.toInstant()
            is Instant -> value
            is Timestamp -> value.toInstant()
            is String -> parseTimestamptzString(value)
            else -> unexpectedValue(value)
        }

    private fun unexpectedValue(value: Any): Nothing =
        error("Unexpected TIMESTAMPTZ value $value of ${value::class.qualifiedName ?: value.javaClass.name}")

    private fun parseTimestamptzString(raw: String): Instant =
        try {
            OffsetDateTime.parse(raw).toInstant()
        } catch (_: DateTimeParseException) {
            // Fallback handles PostgreSQL text representations such as "2026-01-01 00:00:00+00".
            OffsetDateTime.parse(raw, PG_TEXT_FORMATTER).toInstant()
        }

    private companion object {
        val PG_TEXT_FORMATTER: DateTimeFormatter =
            DateTimeFormatterBuilder()
                .append(DateTimeFormatter.ISO_LOCAL_DATE)
                .appendLiteral(' ')
                .append(DateTimeFormatter.ISO_LOCAL_TIME)
                .appendOffset("+HH:mm", "Z")
                .toFormatter()
    }
}

/** Registers a PostgreSQL `TIMESTAMP WITH TIME ZONE` column mapped to [Instant]. */
fun Table.timestamptz(name: String): Column<Instant> = registerColumn(name, InstantTimestamptzColumnType())

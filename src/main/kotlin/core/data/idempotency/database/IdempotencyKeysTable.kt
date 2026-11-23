/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.idempotency.database

import com.mozgobolt.core.data.idempotency.IdempotencyStatus
import com.mozgobolt.core.database.timestamptz
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.inList

private const val PRINCIPAL_SCOPE_MAX_LENGTH = 128
private const val HTTP_METHOD_MAX_LENGTH = 16
private const val ROUTE_TEMPLATE_MAX_LENGTH = 255
private const val IDEMPOTENCY_KEY_MAX_LENGTH = 64
private const val REQUEST_HASH_MAX_LENGTH = 64
private const val STATUS_MAX_LENGTH = 16

object IdempotencyKeysTable : Table("idempotency_keys") {
    val principalScope = varchar("principal_scope", PRINCIPAL_SCOPE_MAX_LENGTH)
    val httpMethod = varchar("http_method", HTTP_METHOD_MAX_LENGTH)
    val routeTemplate = varchar("route_template", ROUTE_TEMPLATE_MAX_LENGTH)
    val idempotencyKey = varchar("idempotency_key", IDEMPOTENCY_KEY_MAX_LENGTH)
    val requestHash = varchar("request_hash", REQUEST_HASH_MAX_LENGTH)
    val status =
        enumerationByName<IdempotencyStatus>("status", STATUS_MAX_LENGTH)
            .default(IdempotencyStatus.COMPLETED)
    val statusCode = integer("status_code")
    val responseBody = text("response_body")
    val responseHeaders = text("response_headers").default("{}")
    val createdAt = timestamptz("created_at")
    val expiresAt = timestamptz("expires_at").index("idx_idempotency_keys_expires_at")

    override val primaryKey = PrimaryKey(principalScope, httpMethod, routeTemplate, idempotencyKey)

    init {
        check("idempotency_keys_status_check") {
            status inList IdempotencyStatus.entries
        }
    }
}

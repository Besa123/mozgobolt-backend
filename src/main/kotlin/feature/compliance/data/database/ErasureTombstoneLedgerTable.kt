/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.feature.compliance.domain.model.ComplianceConstraints
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable

/**
 * Append-only erasure tombstone ledger storing keyed HMAC subject identifiers with zero PII.
 *
 * Immutability is enforced by a `BEFORE UPDATE OR DELETE` PostgreSQL trigger in
 * `V1__init_schema.sql`.
 */
data object ErasureTombstoneLedgerTable : LongIdTable("erasure_tombstone_ledger") {
    val subjectHmacId = varchar("subject_hmac_id", ComplianceConstraints.SUBJECT_HMAC_ID_LENGTH)
    val erasedAt = timestamptz("erased_at")

    init {
        index("erasure_tombstone_ledger_erased_at_idx", false, erasedAt)
    }
}

/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.audit

/** No-op [SecurityAuditLog] for tests that do not exercise audit log persistence. */
object NoOpSecurityAuditLog : SecurityAuditLog {
    override fun appendInCurrentTransaction(entry: SecurityAuditEntry) = Unit
}

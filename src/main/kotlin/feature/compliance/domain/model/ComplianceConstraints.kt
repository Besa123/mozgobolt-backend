/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.domain.model

/**
 * Column width and input validation bounds shared between compliance DTOs and Exposed tables.
 */
object ComplianceConstraints {
    const val DOC_TYPE_COLUMN_LENGTH = 40
    const val PURPOSE_COLUMN_LENGTH = 40
    const val ACTION_COLUMN_LENGTH = 16
    const val LANGUAGE_MAX_LENGTH = 16
    const val VERSION_MAX_LENGTH = 32
    const val CONTENT_SHA256_LENGTH = 64
    const val UI_SURFACE_MAX_LENGTH = 100
    const val METHOD_MAX_LENGTH = 50
    const val ACTOR_CAPACITY_MAX_LENGTH = 32
    const val HOLD_TYPE_COLUMN_LENGTH = 32
    const val LEGAL_HOLD_REFERENCE_ID_MAX_LENGTH = 128
    const val SUBJECT_HMAC_ID_LENGTH = 64
    const val RESTRICTION_REASON_MAX_LENGTH = 500
    val ALLOWED_ACTOR_CAPACITIES = setOf("EMPLOYEE", "CONTRACTOR_SOLE_PROPRIETOR")
}

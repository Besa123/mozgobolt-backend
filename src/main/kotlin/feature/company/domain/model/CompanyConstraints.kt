/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.domain.model

/**
 * Single source of truth for the invite code's shape — shared between
 * [com.mozgobolt.feature.company.service.CompanyServiceI]'s generation and
 * [com.mozgobolt.feature.company.data.database.CompaniesTable]'s column width, so the two can
 * never quietly drift out of sync (a generator change that outgrows the column would otherwise
 * only surface as an insert failure, not a compile error).
 */
object CompanyConstraints {
    /** [com.mozgobolt.core.domain.security.SecureTokenGenerator.generate] base64url-encodes this
     * many random bytes, with no padding. */
    const val INVITE_CODE_BYTE_LENGTH = 6

    /** Base64 (no padding) emits 4 output characters per 3 input bytes, rounded up —
     * `ceil(a / b)` as integer arithmetic is `(a + b - 1) / b`. */
    const val INVITE_CODE_LENGTH = (INVITE_CODE_BYTE_LENGTH * 4 + 2) / 3

    /** Longest [CompanyRole] name is "MEMBER" (6 chars) — rounded up with headroom the same way
     * [com.mozgobolt.feature.user.domain.model.UserRole]'s column width already is. */
    const val ROLE_COLUMN_LENGTH = 10

    /** Maximum number of companies a single user can create or belong to. */
    const val MAX_COMPANIES_PER_USER = 20

    /** Maximum character length of a company's registered legal name (`210/2009. Korm. r.`). */
    const val LEGAL_NAME_MAX_LENGTH = 200

    /** Maximum character length of a company's registered seat address. */
    const val REGISTERED_SEAT_MAX_LENGTH = 300

    /** Maximum character length of a company's tax number. */
    const val TAX_NUMBER_MAX_LENGTH = 32

    /** Maximum character length of a company's mozgóbolt registration number. */
    const val REGISTRATION_NUMBER_MAX_LENGTH = 64

    /** Maximum character length of a company's commercial register number. */
    const val COMMERCIAL_REGISTER_NUMBER_MAX_LENGTH = 64
}

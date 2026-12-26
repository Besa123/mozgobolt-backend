/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.domain.model

enum class CompanyError {
    COMPANY_NOT_FOUND,
    INVALID_INVITE_CODE,
    ALREADY_MEMBER,
    NOT_A_MEMBER,
    NOT_ADMIN,
    NOT_COMPANY_ADMIN,
    TARGET_NOT_A_MEMBER,
    LAST_ADMIN,
    PRECONDITION_FAILED,
    COMPANY_LIMIT_REACHED,
    LEGAL_HOLD_ACTIVE,
}

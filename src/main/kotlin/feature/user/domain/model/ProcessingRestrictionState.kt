/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain.model

enum class ProcessingRestrictionState {
    NONE,
    RESTRICTED_ACCURACY,
    RESTRICTED_UNLAWFUL_ALT,
    RESTRICTED_LEGAL_CLAIM,
    RESTRICTED_OBJECTION_PENDING,
}

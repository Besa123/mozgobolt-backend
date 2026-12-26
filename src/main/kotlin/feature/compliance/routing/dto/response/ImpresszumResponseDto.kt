/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing.dto.response

import kotlinx.serialization.Serializable

/** Public service-provider impresszum (`Ekertv. § 4(a)–(h)`, `DSA Arts. 11–12`). */
@Serializable
data class ImpresszumResponseDto(
    val providerName: String,
    val seatAddress: String,
    val contactEmail: String,
    val registrationCourt: String,
    val registrationNumber: String,
    val taxNumber: String,
    val hostingProviderName: String,
    val hostingProviderAddress: String,
    val hostingProviderEmail: String,
    val dsaAuthorityContactEmail: String,
    val dsaUserContactEmail: String,
    val dsaUserContactUrl: String,
    val dsaAcceptedLanguages: List<String>,
    val isNonAutomatedUserContact: Boolean = true,
)

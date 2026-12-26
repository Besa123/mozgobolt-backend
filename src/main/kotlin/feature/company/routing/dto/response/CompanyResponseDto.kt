/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.routing.dto.response

import com.mozgobolt.feature.company.domain.model.Company
import kotlinx.serialization.Serializable

@Serializable
data class CompanyResponseDto(
    val id: Long,
    val name: String,
    val inviteCode: String? = null,
    val legalName: String? = null,
    val registeredSeat: String? = null,
    val taxNumber: String? = null,
    val registrationNumber: String? = null,
    val commercialRegisterNumber: String? = null,
    val mozgoboltNoticeAttestedAt: String? = null,
)

@Serializable
data class InviteCodeResponseDto(
    val inviteCode: String,
)

fun Company.toResponseDto() =
    CompanyResponseDto(
        id = id,
        name = name,
        inviteCode = inviteCode,
        legalName = legalName,
        registeredSeat = registeredSeat,
        taxNumber = taxNumber,
        registrationNumber = registrationNumber,
        commercialRegisterNumber = commercialRegisterNumber,
        mozgoboltNoticeAttestedAt = mozgoboltNoticeAttestedAt?.toString(),
    )

fun Company.toMemberResponseDto() =
    CompanyResponseDto(
        id = id,
        name = name,
        legalName = legalName,
        registeredSeat = registeredSeat,
        taxNumber = taxNumber,
        registrationNumber = registrationNumber,
        commercialRegisterNumber = commercialRegisterNumber,
        mozgoboltNoticeAttestedAt = mozgoboltNoticeAttestedAt?.toString(),
    )

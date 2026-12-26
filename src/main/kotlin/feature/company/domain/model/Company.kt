/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.domain.model

import java.time.Instant

data class Company(
    val id: Long,
    val name: String,
    val inviteCode: String,
    val createdAt: Instant,
    val version: Long = 1L,
    val legalName: String? = null,
    val registeredSeat: String? = null,
    val taxNumber: String? = null,
    val registrationNumber: String? = null,
    val commercialRegisterNumber: String? = null,
    val mozgoboltNoticeAttestedAt: Instant? = null,
)

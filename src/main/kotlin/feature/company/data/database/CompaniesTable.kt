/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.core.domain.validation.DISPLAY_NAME_MAX_LENGTH
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.dao.LongEntity
import org.jetbrains.exposed.v1.dao.LongEntityClass

data object CompaniesTable : LongIdTable("companies") {
    val name = varchar("name", DISPLAY_NAME_MAX_LENGTH)
    val inviteCode = varchar("invite_code", CompanyConstraints.INVITE_CODE_LENGTH).uniqueIndex()
    val createdAt = timestamptz("created_at")
    val version = long("version").default(1L)
    val legalName = varchar("legal_name", CompanyConstraints.LEGAL_NAME_MAX_LENGTH).nullable()
    val registeredSeat = varchar("registered_seat", CompanyConstraints.REGISTERED_SEAT_MAX_LENGTH).nullable()
    val taxNumber = varchar("tax_number", CompanyConstraints.TAX_NUMBER_MAX_LENGTH).nullable()
    val registrationNumber =
        varchar("registration_number", CompanyConstraints.REGISTRATION_NUMBER_MAX_LENGTH).nullable()
    val commercialRegisterNumber =
        varchar("commercial_register_number", CompanyConstraints.COMMERCIAL_REGISTER_NUMBER_MAX_LENGTH).nullable()
    val mozgoboltNoticeAttestedAt = timestamptz("mozgobolt_notice_attested_at").nullable()

    init {
        check("companies_version_positive_check") {
            version greaterEq 1L
        }
    }
}

class CompanyEntity(
    id: EntityID<Long>,
) : LongEntity(id) {
    var name by CompaniesTable.name
    var inviteCode by CompaniesTable.inviteCode
    var createdAt by CompaniesTable.createdAt
    var version by CompaniesTable.version
    var legalName by CompaniesTable.legalName
    var registeredSeat by CompaniesTable.registeredSeat
    var taxNumber by CompaniesTable.taxNumber
    var registrationNumber by CompaniesTable.registrationNumber
    var commercialRegisterNumber by CompaniesTable.commercialRegisterNumber
    var mozgoboltNoticeAttestedAt by CompaniesTable.mozgoboltNoticeAttestedAt

    companion object : LongEntityClass<CompanyEntity>(CompaniesTable)
}

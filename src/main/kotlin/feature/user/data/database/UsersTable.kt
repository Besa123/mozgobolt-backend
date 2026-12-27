/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.core.domain.validation.DISPLAY_NAME_MAX_LENGTH
import com.mozgobolt.core.domain.validation.MESSENGER_USERNAME_MAX_LENGTH
import com.mozgobolt.core.domain.validation.PHONE_NUMBER_MAX_LENGTH
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionState
import com.mozgobolt.feature.user.domain.model.UserRole
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.dao.LongEntity
import org.jetbrains.exposed.v1.dao.LongEntityClass

data object UsersTable : LongIdTable("users") {
    val email = varchar("email", 255).uniqueIndex()
    val name = varchar("name", DISPLAY_NAME_MAX_LENGTH)
    val passwordHash = varchar("password_hash", 255)
    val role = enumerationByName<UserRole>("role", 20)
    val phoneNumber = varchar("phone_number", PHONE_NUMBER_MAX_LENGTH).nullable()
    val phoneNumberVisible = bool("phone_number_visible").default(false)
    val whatsappNumber = varchar("whatsapp_number", PHONE_NUMBER_MAX_LENGTH).nullable()
    val whatsappVisible = bool("whatsapp_visible").default(false)
    val viberNumber = varchar("viber_number", PHONE_NUMBER_MAX_LENGTH).nullable()
    val viberVisible = bool("viber_visible").default(false)
    val messengerUsername = varchar("messenger_username", MESSENGER_USERNAME_MAX_LENGTH).nullable()
    val messengerVisible = bool("messenger_visible").default(false)
    val failedLoginAttempts = integer("failed_login_attempts").default(0)
    val lockedUntil = timestamptz("locked_until").nullable()
    val isEmailVerified = bool("is_email_verified").default(false)
    val processingRestrictionState =
        enumerationByName<ProcessingRestrictionState>("processing_restriction_state", 40)
            .default(ProcessingRestrictionState.NONE)
    val restrictedAt = timestamptz("restricted_at").nullable()
    val restrictionReason = varchar("restriction_reason", 500).nullable()
    val totpSecretEncrypted = varchar("totp_secret_encrypted", 512).nullable()
    val totpPendingSecretEncrypted = varchar("totp_pending_secret_encrypted", 512).nullable()
    val totpEnabledAt = timestamptz("totp_enabled_at").nullable()
    val lastUsedTotpStep = long("last_used_totp_step").nullable()
    val version = long("version").default(1L)

    init {
        check("users_role_check") {
            role inList UserRole.entries
        }
        check("users_processing_restriction_state_check") {
            processingRestrictionState inList ProcessingRestrictionState.entries
        }
        check("users_failed_login_attempts_nonnegative_check") {
            failedLoginAttempts greaterEq 0
        }
        check("users_version_positive_check") {
            version greaterEq 1L
        }
        check("users_totp_enabled_secret_check") {
            totpEnabledAt.isNull() or totpSecretEncrypted.isNotNull()
        }
        check("users_last_used_totp_step_nonnegative_check") {
            lastUsedTotpStep.isNull() or (lastUsedTotpStep greaterEq 0L)
        }
    }
}

class UserEntity(
    id: EntityID<Long>,
) : LongEntity(id) {
    var email by UsersTable.email
    var name by UsersTable.name
    var passwordHash by UsersTable.passwordHash
    var role by UsersTable.role
    var phoneNumber by UsersTable.phoneNumber
    var phoneNumberVisible by UsersTable.phoneNumberVisible
    var whatsappNumber by UsersTable.whatsappNumber
    var whatsappVisible by UsersTable.whatsappVisible
    var viberNumber by UsersTable.viberNumber
    var viberVisible by UsersTable.viberVisible
    var messengerUsername by UsersTable.messengerUsername
    var messengerVisible by UsersTable.messengerVisible
    var failedLoginAttempts by UsersTable.failedLoginAttempts
    var lockedUntil by UsersTable.lockedUntil
    var isEmailVerified by UsersTable.isEmailVerified
    var processingRestrictionState by UsersTable.processingRestrictionState
    var restrictedAt by UsersTable.restrictedAt
    var restrictionReason by UsersTable.restrictionReason
    var totpSecretEncrypted by UsersTable.totpSecretEncrypted
    var totpPendingSecretEncrypted by UsersTable.totpPendingSecretEncrypted
    var totpEnabledAt by UsersTable.totpEnabledAt
    var lastUsedTotpStep by UsersTable.lastUsedTotpStep
    var version by UsersTable.version

    companion object : LongEntityClass<UserEntity>(UsersTable)
}

/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain.model

/** Contact fields normalized before registration's short database transaction. */
data class PreparedRegistrationContactInfo(
    val phoneNumber: String?,
    val whatsappNumber: String?,
    val viberNumber: String?,
    val messengerUsername: String?,
) {
    override fun toString(): String = "PreparedRegistrationContactInfo(<redacted>)"
}

/** Untrusted registration input carried to password preparation without exposing it in logs. */
@ConsistentCopyVisibility
data class UserRegistrationInput internal constructor(
    internal val password: String,
    internal val email: String,
    val name: String,
    val role: UserRole,
    internal val contactInfo: PreparedRegistrationContactInfo,
) {
    override fun toString(): String = "UserRegistrationInput(role=$role, credentials=<redacted>)"
}

/** Validated registration input with expensive password work already completed. */
@ConsistentCopyVisibility
data class PreparedUserRegistration internal constructor(
    val email: String,
    internal val passwordHash: String,
    val name: String,
    val role: UserRole,
    internal val contactInfo: PreparedRegistrationContactInfo,
) {
    override fun toString(): String = "PreparedUserRegistration(email=<redacted>, role=$role)"
}

/** Reset-token and password checks completed before the short mutation transaction. */
@ConsistentCopyVisibility
data class PreparedPasswordReset internal constructor(
    internal val userId: Long,
    internal val hashedToken: String,
    internal val expectedPasswordHash: String,
    internal val isSameAsOld: Boolean,
    internal val newPasswordHash: String?,
) {
    override fun toString(): String = "PreparedPasswordReset(userId=$userId, secrets=<redacted>)"
}

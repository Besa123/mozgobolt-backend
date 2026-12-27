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
sealed interface PreparedPasswordReset {
    val userId: Long
    val hashedToken: String
    val expectedPasswordHash: String

    /** Prepared reset whose candidate password matched the user's current password hash. */
    @ConsistentCopyVisibility
    data class SameAsOld internal constructor(
        override val userId: Long,
        override val hashedToken: String,
        override val expectedPasswordHash: String,
    ) : PreparedPasswordReset {
        override fun toString(): String = "PreparedPasswordReset.SameAsOld(userId=$userId, secrets=<redacted>)"
    }

    /** Prepared reset carrying a newly hashed replacement password. */
    @ConsistentCopyVisibility
    data class NewPassword internal constructor(
        override val userId: Long,
        override val hashedToken: String,
        override val expectedPasswordHash: String,
        internal val newPasswordHash: String,
    ) : PreparedPasswordReset {
        override fun toString(): String = "PreparedPasswordReset.NewPassword(userId=$userId, secrets=<redacted>)"
    }
}

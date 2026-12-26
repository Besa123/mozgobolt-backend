/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.compliance.domain.model.PersonalDataExport
import com.mozgobolt.feature.compliance.domain.model.PrivacyExportScope
import com.mozgobolt.feature.compliance.domain.model.PrivacyRightsError
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionState
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionStatus

/** Self-service GDPR Art. 15 (access), Art. 18 (restriction), and Art. 20 (portability) use cases. */
interface PrivacyRightsService {
    /**
     * Exports [userId]'s personal data under GDPR Art. 15 ([PrivacyExportScope.ACCESS]) or
     * Art. 20 ([PrivacyExportScope.PORTABILITY]).
     */
    suspend fun exportPersonalData(
        userId: Long,
        scope: PrivacyExportScope,
    ): AppResult<PersonalDataExport, PrivacyRightsError>

    /**
     * Applies a GDPR Art. 18 processing restriction (rejects [ProcessingRestrictionState.NONE])
     * and takes any active vehicle shift offline post-commit.
     */
    suspend fun requestRestriction(
        userId: Long,
        state: ProcessingRestrictionState,
        reason: String?,
    ): AppResult<ProcessingRestrictionStatus, PrivacyRightsError>

    /** Lifts an active GDPR Art. 18 processing restriction back to [ProcessingRestrictionState.NONE]. */
    suspend fun liftRestriction(userId: Long): AppResult<ProcessingRestrictionStatus, PrivacyRightsError>
}

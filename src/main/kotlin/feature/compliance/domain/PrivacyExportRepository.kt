/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.domain

import com.mozgobolt.feature.compliance.domain.model.PersonalDataExportSnapshot

/** Read-only repository gathering exclusively a single user's own data for GDPR Art. 15/20 exports. */
interface PrivacyExportRepository {
    /** Loads all exportable records owned solely by [userId], or `null` if the user does not exist. */
    suspend fun findUserPersonalData(userId: Long): PersonalDataExportSnapshot?
}

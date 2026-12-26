/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.moderation.domain

import com.mozgobolt.feature.moderation.domain.model.ContentReport
import com.mozgobolt.feature.moderation.domain.model.NewContentReport

/** Persistence operations for DSA Art. 16 and Ekertv. § 13 content reports. */
interface ModerationRepository {
    /** Persists a new [report] and returns the stored record with its generated ID. */
    suspend fun create(report: NewContentReport): ContentReport

    /** Finds a content report by [reportId], or returns `null` when absent. */
    suspend fun findById(reportId: Long): ContentReport?

    /**
     * Anonymizes reports attributed to [userId] by clearing `submittedByUserId`, `reporterName`,
     * and `reporterEmail` strictly where `submittedByUserId == userId`.
     */
    suspend fun anonymizeReportsSubmittedBy(userId: Long): Int
}

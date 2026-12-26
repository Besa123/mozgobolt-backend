/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.moderation.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.moderation.domain.model.ContentReport
import com.mozgobolt.feature.moderation.domain.model.ModerationError
import com.mozgobolt.feature.moderation.domain.model.SubmitContentReportCommand

/** DSA Art. 16 and Ekertv. § 13 notice-and-action intake use cases. */
interface ModerationService {
    /** Validates and records a new content report, computing track SLA and privacy flags. */
    suspend fun submitReport(command: SubmitContentReportCommand): AppResult<ContentReport, ModerationError>
}

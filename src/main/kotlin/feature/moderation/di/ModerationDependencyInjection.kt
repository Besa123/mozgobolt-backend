/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.moderation.di

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.validation.EmailValidator
import com.mozgobolt.feature.moderation.data.repository.ModerationRepositoryI
import com.mozgobolt.feature.moderation.domain.ModerationRepository
import com.mozgobolt.feature.moderation.domain.ModerationService
import com.mozgobolt.feature.moderation.service.ModerationServiceI
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.provide
import io.ktor.server.plugins.di.resolve
import java.time.Clock

fun Application.configureModerationDependencyInjection() {
    dependencies {
        provide<ModerationRepository> { ModerationRepositoryI() }
        provide<ModerationService> {
            ModerationServiceI(
                moderationRepository = resolve<ModerationRepository>(),
                emailValidator = resolve<EmailValidator>(),
                tx = resolve<TransactionalRunner>(),
                clock = Clock.systemUTC(),
            )
        }
    }
}

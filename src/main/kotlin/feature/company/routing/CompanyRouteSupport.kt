/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.routing

import com.mozgobolt.core.routing.matchesIfNoneMatch
import com.mozgobolt.core.routing.respondNotModifiedWithEtag
import com.mozgobolt.core.routing.setVersionEtag
import com.mozgobolt.feature.company.domain.model.CompanyDetail
import com.mozgobolt.feature.company.domain.model.CompanyError
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.company.routing.dto.response.toMemberResponseDto
import com.mozgobolt.feature.company.routing.dto.response.toResponseDto
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.RoutingContext

internal suspend fun RoutingContext.respondCompanyDetail(detail: CompanyDetail) {
    if (call.matchesIfNoneMatch(detail.company.version)) {
        call.respondNotModifiedWithEtag(detail.company.version)
        return
    }
    call.setVersionEtag(detail.company.version)
    val dto =
        if (detail.role == CompanyRole.ADMIN) {
            detail.company.toResponseDto()
        } else {
            detail.company.toMemberResponseDto()
        }
    call.respond(HttpStatusCode.OK, dto)
}

internal fun CompanyError.toHttpStatusCode() =
    when (this) {
        CompanyError.COMPANY_NOT_FOUND -> HttpStatusCode.NotFound
        CompanyError.INVALID_INVITE_CODE -> HttpStatusCode.BadRequest
        CompanyError.ALREADY_MEMBER -> HttpStatusCode.Conflict
        CompanyError.NOT_A_MEMBER -> HttpStatusCode.Forbidden
        CompanyError.NOT_ADMIN -> HttpStatusCode.Forbidden
        CompanyError.NOT_COMPANY_ADMIN -> HttpStatusCode.Forbidden
        CompanyError.TARGET_NOT_A_MEMBER -> HttpStatusCode.NotFound
        CompanyError.LAST_ADMIN -> HttpStatusCode.Conflict
        CompanyError.PRECONDITION_FAILED -> HttpStatusCode.PreconditionFailed
        CompanyError.COMPANY_LIMIT_REACHED -> HttpStatusCode.Conflict
        CompanyError.LEGAL_HOLD_ACTIVE -> HttpStatusCode.Conflict
    }

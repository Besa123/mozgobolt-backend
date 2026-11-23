/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.mozgobolt.core.domain.security.VirusScanResult
import com.mozgobolt.core.domain.security.VirusScanner
import java.nio.file.Path

class NoOpVirusScanner : VirusScanner {
    override suspend fun scan(file: Path): VirusScanResult = VirusScanResult.Clean
}

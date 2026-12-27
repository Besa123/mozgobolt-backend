/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt

import ch.qos.logback.classic.LoggerContext
import com.mozgobolt.core.database.DatabaseFactory.runFlywayMigration
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.validateForMigration
import com.mozgobolt.core.utility.functions.runWithCleanup
import io.github.cdimascio.dotenv.dotenv
import io.ktor.server.netty.EngineMain
import org.slf4j.LoggerFactory
import java.util.TimeZone

private const val MIGRATE_ONLY_FLAG = "--migrate-only"

/** Loads optional environment-file values and either runs Flyway migrations or starts Ktor. */
fun main(args: Array<String>) {
    dotenv {
        ignoreIfMissing = true
    }.entries().forEach { entry ->
        if (System.getenv(entry.key) == null) {
            System.setProperty(entry.key, entry.value)
        }
    }

    if (MIGRATE_ONLY_FLAG in args) {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        runFlywayMigration(loadMigrationDatabaseConfig())
        return
    }

    runWithCleanup(cleanup = { (LoggerFactory.getILoggerFactory() as? LoggerContext)?.stop() }) {
        EngineMain.main(args)
    }
}

internal fun loadMigrationDatabaseConfig(
    readSetting: (String) -> String = { key -> System.getenv(key) ?: System.getProperty(key).orEmpty() },
): AppConfig.Database {
    val environment = readSetting("ENVIRONMENT").trim()
    val dbConfig =
        AppConfig.Database(
            url = readSetting("DB_URL").trim(),
            user = readSetting("DB_USER").trim(),
            password = readSetting("DB_PASSWORD"),
            directUrl = readSetting("DB_DIRECT_URL").trim(),
            migrationUser = readSetting("DB_MIGRATION_USER").trim(),
            migrationPassword = readSetting("DB_MIGRATION_PASSWORD"),
        )
    dbConfig.validateForMigration(environment)
    return dbConfig
}

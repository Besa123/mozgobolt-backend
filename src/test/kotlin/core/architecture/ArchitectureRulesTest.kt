/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.architecture

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.ext.list.withPackage
import com.lemonappdev.konsist.api.verify.assertFalse
import com.lemonappdev.konsist.api.verify.assertTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue as assertBooleanTrue

class ArchitectureRulesTest {
    @Test
    fun `domain code does not depend on frameworks or implementation layers`() {
        Konsist
            .scopeFromProduction()
            .files
            .withPackage("..domain..")
            .assertFalse { file ->
                file.imports.any { imported ->
                    val name = imported.name
                    name.startsWith("io.ktor.") ||
                        name.startsWith("org.jetbrains.exposed.") ||
                        name.startsWith("com.mozgobolt.core.data.") ||
                        name.startsWith("com.mozgobolt.core.database.") ||
                        (
                            name.startsWith("com.mozgobolt.feature.") &&
                                (".data." in name || ".service." in name)
                        )
                }
            }
    }

    @Test
    fun `feature routing code does not import data, database, or TransactionalRunner directly`() {
        Konsist
            .scopeFromProduction()
            .files
            .withPackage("..feature..routing..")
            .assertFalse { file ->
                file.imports.any { imported ->
                    val name = imported.name
                    name.startsWith("org.jetbrains.exposed.") ||
                        name == "com.mozgobolt.core.database.TransactionalRunner" ||
                        (name.startsWith("com.mozgobolt.feature.") && (".data." in name || ".database." in name))
                }
            }
    }

    @Test
    fun `feature service code does not import another feature's data or database layer`() {
        Konsist
            .scopeFromProduction()
            .files
            .withPackage("..feature..service..")
            .assertFalse { file ->
                val ownFeature =
                    file.packagee
                        ?.name
                        ?.substringAfter("com.mozgobolt.feature.", "")
                        ?.substringBefore('.')
                        .orEmpty()
                file.imports.any { imported ->
                    val name = imported.name
                    if (!name.startsWith("com.mozgobolt.feature.")) return@any false
                    val importedFeature = name.substringAfter("com.mozgobolt.feature.").substringBefore('.')
                    importedFeature != ownFeature && (".data." in name || ".database." in name)
                }
            }
    }

    @Test
    fun `feature service implementations use the I suffix`() {
        Konsist
            .scopeFromProduction()
            .classes()
            .withPackage("..feature..service..")
            .assertTrue { declaration ->
                !declaration.name.contains("Service") || declaration.name.endsWith("ServiceI")
            }
    }

    @Test
    fun `all Exposed table objects belong to packages registered in build gradle exposed migrations`() {
        val configuredPackages = readConfiguredTablePackages()
        val missingTablePackages =
            Konsist
                .scopeFromProduction()
                .objects()
                .filter { obj -> obj.parents().any { parent -> parent.name in EXPOSED_TABLE_PARENTS } }
                .mapNotNull { obj ->
                    val pkg = obj.packagee?.name ?: return@mapNotNull "${obj.name} (default package)"
                    if (isPackageCovered(pkg, configuredPackages)) null else "${obj.name} -> $pkg"
                }

        assertBooleanTrue(
            missingTablePackages.isEmpty(),
            "Register missing Exposed table package(s) in build.gradle.kts " +
                "exposed.migrations.tablesPackages: $missingTablePackages",
        )
    }

    @Test
    fun `no regular class extends an Exposed Table`() {
        Konsist
            .scopeFromProduction()
            .classes()
            .assertFalse { declaration ->
                declaration.parents().any { parent -> parent.name in EXPOSED_TABLE_PARENTS }
            }
    }

    @Test
    fun `exposed migration tablesPackages contain only Exposed tables and entities without Ktor or DI imports`() {
        val configuredPackages = readConfiguredTablePackages()
        val tablePackageFiles =
            Konsist
                .scopeFromProduction()
                .files
                .filter { file ->
                    val pkg = file.packagee?.name
                    pkg != null && isPackageCovered(pkg, configuredPackages)
                }

        assertBooleanTrue(tablePackageFiles.isNotEmpty(), "Expected files in exposed.migrations.tablesPackages")

        tablePackageFiles.assertFalse { file ->
            file.imports.any { imported -> imported.name.startsWith("io.ktor.") }
        }

        val nonTableObjects =
            tablePackageFiles
                .flatMap { file -> file.objects(includeNested = false) }
                .filter { obj -> !obj.parents().any { parent -> parent.name in EXPOSED_TABLE_PARENTS } }
        assertBooleanTrue(
            nonTableObjects.isEmpty(),
            "Non-table top-level object(s) in tablesPackages: ${nonTableObjects.map { obj -> obj.name }}",
        )

        val nonEntityClasses =
            tablePackageFiles
                .flatMap { file -> file.classes(includeNested = false, includeLocal = false) }
                .filter { cls -> !cls.parents().any { parent -> parent.name in EXPOSED_ENTITY_PARENTS } }
        assertBooleanTrue(
            nonEntityClasses.isEmpty(),
            "Non-entity top-level class(es) in tablesPackages: ${nonEntityClasses.map { cls -> cls.name }}",
        )
    }

    @Test
    fun `production code does not use legacy Exposed SqlExpressionBuilder or newSuspendedTransaction`() {
        Konsist
            .scopeFromProduction()
            .files
            .assertFalse { file ->
                file.imports.any { imported ->
                    imported.name.endsWith(".SqlExpressionBuilder") ||
                        imported.name.endsWith(".newSuspendedTransaction")
                }
            }
    }

    @Test
    fun `feature routes do not use raw Ktor HTTP mutation methods`() {
        Konsist
            .scopeFromProduction()
            .files
            .withPackage("..feature..routing..")
            .assertFalse { file ->
                file.imports.any { imported -> imported.name in RAW_KTOR_MUTATION_IMPORTS }
            }
    }

    @Test
    fun `feature routes use boundary helpers instead of raw authenticate or rateLimit`() {
        Konsist
            .scopeFromProduction()
            .files
            .withPackage("..feature..routing..")
            .assertFalse { file ->
                file.imports.any { imported -> imported.name in RAW_SECURITY_OR_LIMIT_IMPORTS }
            }
    }

    @Test
    fun `feature route files registering endpoints use approved API boundary helpers`() {
        val routeFiles =
            Konsist
                .scopeFromProduction()
                .files
                .withPackage("..feature..routing..")
                .filter { file -> file.nameWithExtension != HEALTH_ROUTES_FILE }
                .filter { file ->
                    val stripped = stripCommentsAndLiterals(file.text)
                    ENDPOINT_REGISTRATION_REGEX.containsMatchIn(stripped)
                }

        assertBooleanTrue(routeFiles.isNotEmpty(), "Expected feature route files registering endpoints")

        routeFiles.assertTrue { file ->
            val stripped = stripCommentsAndLiterals(file.text)
            API_BOUNDARY_CALL_REGEX.containsMatchIn(stripped)
        }
    }

    @Test
    fun `feature routes using protectedApi declare structural role authorization wrappers`() {
        val protectedRouteFiles =
            Konsist
                .scopeFromProduction()
                .files
                .withPackage("..feature..routing..")
                .filter { file ->
                    file.imports.any { imported -> imported.name == PROTECTED_API_IMPORT } ||
                        PROTECTED_API_CALL_REGEX.containsMatchIn(stripCommentsAndLiterals(file.text))
                }

        assertBooleanTrue(protectedRouteFiles.isNotEmpty(), "Expected feature routing files using protectedApi")

        protectedRouteFiles.assertTrue { file ->
            val stripped = stripCommentsAndLiterals(file.text)
            val importsLegacyRequireRole =
                file.imports.any { imported -> imported.name == LEGACY_REQUIRE_ROLE_IMPORT }
            val callsLegacyRequireRole = LEGACY_REQUIRE_ROLE_CALL_REGEX.containsMatchIn(stripped)
            val hasRoleWrapperImport =
                file.packagee?.name == ROLE_GUARD_PACKAGE ||
                    file.imports.any { imported -> imported.name in ROLE_WRAPPER_IMPORTS }
            val protectedApiBodies = findProtectedApiBodies(stripped)
            val allBlocksWrapped =
                !protectedApiBodies.isNullOrEmpty() &&
                    protectedApiBodies.all(::hasOnlyRoleWrappersAtTopLevel)
            !importsLegacyRequireRole && !callsLegacyRequireRole && hasRoleWrapperImport && allBlocksWrapped
        }
    }

    @Test
    fun `production code does not wrap DataSource getConnection or JDBC calls in coroutine withTimeout`() {
        val violations =
            Konsist
                .scopeFromProduction()
                .files
                .mapNotNull { file ->
                    val stripped = stripCommentsAndLiterals(file.text)
                    val timeoutBodies = findCallBodies(stripped, WITH_TIMEOUT_CALL_REGEX)
                    val hasJdbcTimeout =
                        timeoutBodies.any { body -> JDBC_OR_DB_CALL_REGEX.containsMatchIn(body) }
                    if (hasJdbcTimeout) file.nameWithExtension else null
                }

        assertBooleanTrue(
            violations.isEmpty(),
            "Do not wrap blocking DataSource/getConnection/JDBC calls in withTimeout/withTimeoutOrNull " +
                "(use Hikari/statement timeouts instead): $violations",
        )
    }

    private fun stripCommentsAndLiterals(source: String): String {
        val result = StringBuilder(source.length)
        var index = 0
        while (index < source.length) {
            val next = consumeIgnoredSpan(source, index)
            if (next > index) {
                result.append(' ')
                index = next
            } else {
                result.append(source[index])
                index++
            }
        }
        return result.toString()
    }

    private fun consumeIgnoredSpan(
        source: String,
        index: Int,
    ): Int =
        when {
            source.startsWith("//", index) -> findLineEnd(source, index + 2)
            source.startsWith("/*", index) -> findBlockCommentEnd(source, index + 2)
            source.startsWith("\"\"\"", index) -> findTripleStringEnd(source, index + 3)
            source[index] == '"' -> findQuotedEnd(source, index + 1, '"')
            source[index] == '\'' -> findQuotedEnd(source, index + 1, '\'')
            else -> index
        }

    private fun findLineEnd(
        text: String,
        start: Int,
    ): Int {
        val newline = text.indexOf('\n', start)
        return if (newline == -1) text.length else newline + 1
    }

    private fun findBlockCommentEnd(
        text: String,
        start: Int,
    ): Int {
        var depth = 1
        var index = start
        while (index < text.length && depth > 0) {
            when {
                text.startsWith("/*", index) -> {
                    depth++
                    index += 2
                }

                text.startsWith("*/", index) -> {
                    depth--
                    index += 2
                }

                else -> {
                    index++
                }
            }
        }
        return index
    }

    private fun findTripleStringEnd(
        text: String,
        start: Int,
    ): Int {
        val closeIndex = text.indexOf("\"\"\"", start)
        if (closeIndex == -1) return text.length
        var end = closeIndex + 3
        while (end < text.length && text[end] == '"') {
            end++
        }
        return end
    }

    private fun findQuotedEnd(
        text: String,
        start: Int,
        quoteChar: Char,
    ): Int {
        var index = start
        while (index < text.length) {
            when (text[index]) {
                '\\' -> index += 2
                quoteChar -> return index + 1
                else -> index++
            }
        }
        return text.length
    }

    private fun findProtectedApiBodies(strippedSource: String): List<String>? =
        findCallBodies(strippedSource, PROTECTED_API_CALL_REGEX, strict = true)

    private fun findCallBodies(
        strippedSource: String,
        callRegex: Regex,
        strict: Boolean = false,
    ): List<String> {
        val extracted =
            callRegex
                .findAll(strippedSource)
                .map { match -> extractBraceBodyOrNull(strippedSource, match.range.last + 1) }
                .toList()
        return if (strict && extracted.any { it == null }) emptyList() else extracted.filterNotNull()
    }

    private fun extractBraceBodyOrNull(
        strippedSource: String,
        afterCallName: Int,
    ): String? {
        val afterCall = skipOptionalParentheses(strippedSource, afterCallName)
        if (afterCall == -1 || strippedSource.getOrNull(afterCall) != '{') return null
        val closeBrace = findMatchingDelimiter(strippedSource, afterCall, '{', '}')
        return if (closeBrace == -1) null else strippedSource.substring(afterCall + 1, closeBrace)
    }

    private fun hasOnlyRoleWrappersAtTopLevel(body: String): Boolean {
        var index = skipWhitespaceAndSemicolons(body, 0)
        var wrapperCount = 0
        while (index < body.length) {
            val nextIndex = consumeRoleWrapperBlock(body, index)
            if (nextIndex == -1) return false
            wrapperCount++
            index = skipWhitespaceAndSemicolons(body, nextIndex)
        }
        return wrapperCount > 0
    }

    private fun consumeRoleWrapperBlock(
        body: String,
        start: Int,
    ): Int {
        val match = ROLE_WRAPPER_PREFIX_REGEX.matchAt(body, start) ?: return -1
        val afterWrapper = skipOptionalParentheses(body, match.range.last + 1)
        val openBrace = if (afterWrapper != -1 && body.getOrNull(afterWrapper) == '{') afterWrapper else -1
        if (openBrace == -1) return -1
        val closeBrace = findMatchingDelimiter(body, openBrace, '{', '}')
        return if (closeBrace == -1) -1 else closeBrace + 1
    }

    private fun skipOptionalParentheses(
        text: String,
        start: Int,
    ): Int {
        val afterSpace = skipWhitespace(text, start)
        if (text.getOrNull(afterSpace) != '(') return afterSpace
        val closeParen = findMatchingDelimiter(text, afterSpace, '(', ')')
        return if (closeParen == -1) -1 else skipWhitespace(text, closeParen + 1)
    }

    private fun findMatchingDelimiter(
        text: String,
        openIndex: Int,
        openChar: Char,
        closeChar: Char,
    ): Int {
        var depth = 0
        for (index in openIndex until text.length) {
            when (text[index]) {
                openChar -> depth++
                closeChar -> depth--
            }
            if (depth == 0) return index
        }
        return -1
    }

    private fun skipWhitespace(
        text: String,
        start: Int,
    ): Int {
        var index = start
        while (index < text.length && text[index].isWhitespace()) {
            index++
        }
        return index
    }

    private fun skipWhitespaceAndSemicolons(
        text: String,
        start: Int,
    ): Int {
        var index = start
        while (index < text.length && text[index].isWhitespaceOrSemicolon()) {
            index++
        }
        return index
    }

    private fun Char.isWhitespaceOrSemicolon(): Boolean = isWhitespace() || this == ';'

    private fun readConfiguredTablePackages(): Set<String> {
        val buildFile = Files.readString(Path.of("build.gradle.kts"))
        val blockMatch =
            Regex("""tablesPackages\.set\((.*?)\)""", setOf(RegexOption.DOT_MATCHES_ALL))
                .find(buildFile)
                ?: error("Missing exposed.migrations.tablesPackages block in build.gradle.kts")
        val configuredPackages =
            Regex(""""([A-Za-z0-9_.]+)"""").findAll(blockMatch.groupValues[1]).map { it.groupValues[1] }.toSet()
        assertBooleanTrue(configuredPackages.isNotEmpty(), "exposed.migrations.tablesPackages must not be empty")
        return configuredPackages
    }

    private fun isPackageCovered(
        packageName: String,
        configuredPackages: Set<String>,
    ): Boolean =
        configuredPackages.any { configured ->
            packageName == configured || packageName.startsWith("$configured.")
        }

    @Test
    fun `production code does not use wildcard imports or GlobalScope`() {
        Konsist
            .scopeFromProduction()
            .files
            .assertFalse { file ->
                file.imports.any { imported ->
                    imported.isWildcard || imported.name == "kotlinx.coroutines.GlobalScope"
                }
            }
    }

    @Test
    fun `test code does not import mocking frameworks or GlobalScope`() {
        Konsist
            .scopeFromTest()
            .files
            .assertFalse { file ->
                file.imports.any { imported ->
                    imported.name.startsWith("io.mockk.") ||
                        imported.name.startsWith("org.mockito.") ||
                        imported.name == "kotlinx.coroutines.GlobalScope"
                }
            }
    }

    @Test
    fun `test code does not use Thread sleep or disabled test annotations`() {
        Konsist
            .scopeFromTest()
            .files
            .filterNot { it.nameWithExtension == "ArchitectureRulesTest.kt" }
            .assertFalse { file ->
                file.text.contains("Thread.sleep(") ||
                    file.functions().any { fn -> fn.hasAnnotationWithName("Ignore", "Disabled") }
            }
    }

    private companion object {
        const val HEALTH_ROUTES_FILE = "HealthRoutes.kt"
        const val PROTECTED_API_IMPORT = "com.mozgobolt.core.utility.functions.protectedApi"
        const val ROLE_GUARD_PACKAGE = "com.mozgobolt.feature.user.routing"
        const val LEGACY_REQUIRE_ROLE_IMPORT = "$ROLE_GUARD_PACKAGE.requireRole"

        val RAW_KTOR_MUTATION_IMPORTS =
            setOf(
                "io.ktor.server.routing.post",
                "io.ktor.server.routing.put",
                "io.ktor.server.routing.patch",
                "io.ktor.server.routing.delete",
            )

        val RAW_SECURITY_OR_LIMIT_IMPORTS =
            setOf(
                "io.ktor.server.auth.authenticate",
                "io.ktor.server.plugins.ratelimit.rateLimit",
            )

        val ROLE_WRAPPER_IMPORTS =
            setOf(
                "$ROLE_GUARD_PACKAGE.vendorOnly",
                "$ROLE_GUARD_PACKAGE.buyerOnly",
                "$ROLE_GUARD_PACKAGE.anyAuthenticatedRole",
                "$ROLE_GUARD_PACKAGE.requireRoles",
            )

        val ENDPOINT_REGISTRATION_REGEX =
            Regex(
                """(?<![.\w])(get|sse|validatedPost|validatedPut|validatedPatch|""" +
                    """limitedPost|limitedDelete|limitedFileUploadPost|limitedFileUploadPut)\s*[({<]""",
            )

        val API_BOUNDARY_CALL_REGEX =
            Regex("""(?<![.\w])(protectedApi|publicRateLimitedApi|optionalAuthRateLimitedApi)\s*[({]""")

        val PROTECTED_API_CALL_REGEX =
            Regex("""(?<![.\w])protectedApi(?=[\s({])""")

        val WITH_TIMEOUT_CALL_REGEX =
            Regex("""(?<![.\w])(withTimeout|withTimeoutOrNull)(?=[\s(<{])""")

        val JDBC_OR_DB_CALL_REGEX =
            Regex(
                """\b(DataSource|getConnection|DriverManager|PreparedStatement|CallableStatement|""" +
                    """Statement|Connection|selectValue|checkDatabaseReady|transactional|""" +
                    """suspendTransaction|transaction)\b""",
            )

        val LEGACY_REQUIRE_ROLE_CALL_REGEX =
            Regex("""(?<![.\w])requireRole\s*\(""")

        val ROLE_WRAPPER_PREFIX_REGEX =
            Regex("""(vendorOnly|buyerOnly|anyAuthenticatedRole|requireRoles)(?=[\s({])""")

        val EXPOSED_TABLE_PARENTS =
            setOf(
                "Table",
                "IdTable",
                "IntIdTable",
                "LongIdTable",
                "UIntIdTable",
                "ULongIdTable",
                "UuidTable",
                "UUIDTable",
                "CompositeIdTable",
            )

        val EXPOSED_ENTITY_PARENTS =
            setOf(
                "IntEntity",
                "LongEntity",
                "UUIDEntity",
                "Entity",
            )
    }
}

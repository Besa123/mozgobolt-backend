/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt

import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.OpenApiRoutePathFormat
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.getAllRoutes
import io.ktor.server.routing.path
import io.ktor.server.routing.routingRoot
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OpenApiGovernanceTest {
    @Test
    fun `document declares OpenAPI 3_1_0`() {
        val document = openApiDocument()

        assertEquals("3.1.0", document.stringOrNull("openapi"), "OpenAPI document must declare version 3.1.0")
    }

    @Test
    fun `every local reference resolves through JSON Pointer tokens`() {
        val document = openApiDocument()

        assertNoViolations("OpenAPI references", invalidLocalReferenceViolations(document))
    }

    @Test
    fun `every operation has a nonblank unique operationId`() {
        val document = openApiDocument()

        assertNoViolations("operationId uniqueness", operationIdViolations(document))
    }

    @Test
    fun `path template parameters match declared path parameters`() {
        val document = openApiDocument()

        assertNoViolations("path parameter contract", pathParameterViolations(document))
    }

    @Test
    fun `registered routes match documented operations`() =
        testApplication {
            configureWiredTestApplication()

            assertEquals(HttpStatusCode.OK, client.get("/health").status)
            val violations =
                routeParityViolations(
                    actual = registeredOperations(application),
                    documented = documentedOperations(openApiDocument()).map { it.label }.toSet(),
                )

            assertNoViolations("runtime route tree", violations)
        }

    @Test
    fun `every operation documents the locked 500 Problem Details response`() {
        val document = openApiDocument()

        assertNoViolations("500 Problem Details contract", internalServerErrorViolations(document))
    }

    @Test
    fun `legacy OpenAPI constructs and ErrorResponse references are absent`() {
        val document = openApiDocument()
        val violations = forbiddenConstructViolations(document) + errorResponseReferenceViolations(document)

        assertNoViolations("OpenAPI 3.1 hygiene", violations)
    }

    @Test
    fun `every error response uses application problem json`() {
        val document = openApiDocument()

        assertNoViolations("error response media types", errorResponseMediaTypeViolations(document))
    }

    @Test
    fun `every SSE live GET operation documents text event-stream response content`() {
        val document = openApiDocument()

        assertNoViolations("SSE response media types", sseLiveResponseMediaTypeViolations(document))
    }
}

private const val OPENAPI_RESOURCE = "openapi/documentation.json"
private const val PROBLEM_JSON_MEDIA_TYPE = "application/problem+json"
private const val EVENT_STREAM_MEDIA_TYPE = "text/event-stream"
private val HTTP_METHODS = setOf("get", "put", "post", "delete", "options", "head", "patch", "trace")
private val PATH_TEMPLATE_PARAMETER = Regex("\\{([^{}]+)}")
private val INTERNAL_SERVER_ERROR_FIELDS = setOf("type", "title", "status", "detail", "instance", "code")
private val ALLOWED_UNWIRED_OPERATIONS = setOf("get /metrics")
private val TOOLING_ROUTE_PREFIXES = listOf("/swagger-ui", "/swagger-ui-init.js", "/swagger-ui-assets")
private val INTERNAL_SERVER_ERROR_STRING_CONSTANTS =
    mapOf(
        "type" to "urn:mozgobolt:problem:internal-server-error",
        "title" to "Internal Server Error",
        "detail" to "An unexpected error occurred",
        "code" to "INTERNAL_SERVER_ERROR",
    )

private data class DocumentedOperation(
    val path: String,
    val method: String,
    val operation: JsonObject,
) {
    val label: String = "$method $path"
}

private fun openApiDocument(): JsonObject {
    val stream =
        OpenApiGovernanceTest::class.java.classLoader.getResourceAsStream(OPENAPI_RESOURCE)
            ?: error("OpenAPI document $OPENAPI_RESOURCE is missing from the test runtime classpath")
    return stream.bufferedReader(Charsets.UTF_8).use { reader ->
        Json.parseToJsonElement(reader.readText()).jsonObject
    }
}

private fun assertNoViolations(
    subject: String,
    violations: List<String>,
) {
    assertTrue(
        violations.isEmpty(),
        "$subject has ${violations.size} violation(s):\n${violations.joinToString("\n") { " - $it" }}",
    )
}

private fun documentedOperations(document: JsonObject): List<DocumentedOperation> {
    val paths = document["paths"] as? JsonObject ?: return emptyList()
    return paths.flatMap { (path, rawPathItem) ->
        val pathItem = rawPathItem as? JsonObject ?: return@flatMap emptyList()
        HTTP_METHODS.mapNotNull { method ->
            val operation = pathItem[method] as? JsonObject ?: return@mapNotNull null
            DocumentedOperation(path = path, method = method, operation = operation)
        }
    }
}

private fun JsonObject.stringOrNull(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

private fun escapePointerToken(token: String): String = token.replace("~", "~0").replace("/", "~1")

private fun JsonElement.resolvePointer(reference: String): JsonElement? {
    if (reference == "#") return this
    if (!reference.startsWith("#/")) return null
    var current: JsonElement? = this
    for (rawToken in reference.removePrefix("#/").split('/')) {
        val token = rawToken.replace("~1", "/").replace("~0", "~")
        current = current.resolvePointerToken(token)
    }
    return current
}

private fun JsonElement?.resolvePointerToken(token: String): JsonElement? =
    when (this) {
        is JsonObject -> this[token]
        is JsonArray -> token.toIntOrNull()?.let { index -> this.getOrNull(index) }
        is JsonPrimitive -> null
        null -> null
    }

private fun JsonElement.dereference(root: JsonElement): JsonElement {
    var current = this
    val seenReferences = mutableSetOf<String>()
    while (current is JsonObject) {
        val reference = current.stringOrNull("\$ref") ?: return current
        check(seenReferences.add(reference)) { "Circular local reference chain involving '$reference'" }
        current = root.resolvePointer(reference) ?: error("Unresolved local reference '$reference'")
    }
    return current
}

private fun JsonElement.visitJsonObjects(
    pointer: String,
    visit: (JsonObject, String) -> Unit,
) {
    when (this) {
        is JsonObject -> visitObject(pointer, visit)
        is JsonArray -> forEachIndexed { index, item -> item.visitJsonObjects("$pointer/$index", visit) }
        is JsonPrimitive -> Unit
    }
}

private fun JsonObject.visitObject(
    pointer: String,
    visit: (JsonObject, String) -> Unit,
) {
    visit(this, pointer)
    forEach { (key, value) ->
        val childPointer = "$pointer/${escapePointerToken(key)}"
        if (key == "properties" && value is JsonObject) {
            visitPropertySchemas(value, childPointer, visit)
        } else {
            value.visitJsonObjects(childPointer, visit)
        }
    }
}

private fun visitPropertySchemas(
    properties: JsonObject,
    pointer: String,
    visit: (JsonObject, String) -> Unit,
) {
    properties.forEach { (name, schema) ->
        schema.visitJsonObjects("$pointer/${escapePointerToken(name)}", visit)
    }
}

private fun invalidLocalReferenceViolations(document: JsonObject): List<String> {
    val violations = mutableListOf<String>()
    document.visitJsonObjects("#") { node, pointer ->
        if ("\$ref" !in node) return@visitJsonObjects
        val reference = node.stringOrNull("\$ref")?.takeIf { it.isNotBlank() }
        if (reference == null) {
            violations += "$pointer/\$ref must be a nonblank string"
            return@visitJsonObjects
        }
        if (reference != "#" && !reference.startsWith("#/")) {
            violations += "$pointer/\$ref '$reference' is not a local reference"
            return@visitJsonObjects
        }
        if (document.resolvePointer(reference) == null) {
            violations += "$pointer/\$ref '$reference' does not resolve"
        }
    }
    return violations
}

private fun operationIdViolations(document: JsonObject): List<String> {
    val violations = mutableListOf<String>()
    val labelsByOperationId = linkedMapOf<String, MutableList<String>>()
    for (operation in documentedOperations(document)) {
        val operationId = operation.operation.stringOrNull("operationId")
        if (operationId.isNullOrBlank()) {
            violations += "${operation.label}: operationId is missing or blank"
        } else {
            labelsByOperationId.getOrPut(operationId) { mutableListOf() }.add(operation.label)
        }
    }
    for ((operationId, labels) in labelsByOperationId) {
        if (labels.size > 1) {
            violations += "operationId '$operationId' is used by: ${labels.sorted().joinToString()}"
        }
    }
    return violations
}

private fun pathParameterViolations(document: JsonObject): List<String> {
    val paths = document["paths"] as? JsonObject ?: return emptyList()
    val violations = mutableListOf<String>()
    for ((path, rawPathItem) in paths) {
        val pathItem = rawPathItem as? JsonObject ?: continue
        val templateNames = PATH_TEMPLATE_PARAMETER.findAll(path).map { it.groupValues[1] }.toList()
        val pathLevelParameters = pathParametersOf(document, pathItem)
        for (method in HTTP_METHODS) {
            val operation = pathItem[method] as? JsonObject ?: continue
            violations +=
                pathParameterViolationsForOperation(
                    label = "$method $path",
                    templateNames = templateNames,
                    declaredParameters = pathLevelParameters + pathParametersOf(document, operation),
                )
        }
    }
    return violations
}

private fun pathParametersOf(
    root: JsonElement,
    owner: JsonObject,
): List<JsonObject> =
    (owner["parameters"] as? JsonArray)
        .orEmpty()
        .mapNotNull { it.dereference(root) as? JsonObject }
        .filter { it.stringOrNull("in") == "path" }

private fun pathParameterViolationsForOperation(
    label: String,
    templateNames: List<String>,
    declaredParameters: List<JsonObject>,
): List<String> {
    val violations = mutableListOf<String>()
    val declaredNames = declaredParameters.mapNotNull { it.stringOrNull("name") }.toSet()
    for (name in templateNames.distinct()) {
        if (name !in declaredNames) {
            violations += "$label: path template parameter '{$name}' has no matching path parameter declaration"
        }
    }
    for (parameter in declaredParameters) {
        val name = parameter.stringOrNull("name")
        if (name == null || name !in templateNames) {
            violations += "$label: declared path parameter '${name ?: "<unnamed>"}' is not in the path template"
        }
        if ((parameter["required"] as? JsonPrimitive)?.booleanOrNull != true) {
            violations += "$label: path parameter '${name ?: "<unnamed>"}' must declare required: true"
        }
    }
    return violations
}

private fun registeredOperations(application: Application): Set<String> {
    val operations = mutableSetOf<String>()
    for (node in application.routingRoot.getAllRoutes()) {
        val method = node.httpMethodOrNull() ?: continue
        val operation = "${method.lowercase()} ${node.path(OpenApiRoutePathFormat)}"
        if (!isSwaggerSelfDocumentationRoute(operation)) {
            operations += operation
        }
    }
    return operations
}

private fun RoutingNode.httpMethodOrNull(): String? =
    generateSequence(this) { it.parent }
        .mapNotNull { (it.selector as? HttpMethodRouteSelector)?.method?.value }
        .firstOrNull()

private fun isSwaggerSelfDocumentationRoute(route: String): Boolean {
    val path = route.substringAfter(' ')
    return path == "/openapi.json" ||
        TOOLING_ROUTE_PREFIXES.any { prefix -> path == prefix || path.startsWith("$prefix/") }
}

private fun routeParityViolations(
    actual: Set<String>,
    documented: Set<String>,
): List<String> {
    val violations = mutableListOf<String>()
    for (route in (actual - documented).sorted()) {
        violations += "Runtime route '$route' is not documented in OpenAPI"
    }
    for (operation in (documented - actual - ALLOWED_UNWIRED_OPERATIONS).sorted()) {
        violations += "Documented operation '$operation' is absent from the runtime route tree"
    }
    return violations
}

private fun internalServerErrorViolations(document: JsonObject): List<String> {
    val violations = mutableListOf<String>()
    for (operation in documentedOperations(document)) {
        val response = (operation.operation["responses"] as? JsonObject)?.get("500")
        if (response == null) {
            violations += "${operation.label}: missing 500 response"
            continue
        }
        violations += internalServerErrorResponseViolations(document, operation.label, response)
    }
    return violations
}

private fun internalServerErrorResponseViolations(
    root: JsonElement,
    operationLabel: String,
    rawResponse: JsonElement,
): List<String> {
    val resolvedResponse = rawResponse.dereference(root) as? JsonObject
    val content = resolvedResponse?.get("content") as? JsonObject
    if (content == null) return listOf("$operationLabel 500: response has no content object")
    val problemMediaTypes = content.entries.filter { normalizeMediaType(it.key) == PROBLEM_JSON_MEDIA_TYPE }
    if (problemMediaTypes.isEmpty()) {
        return listOf(
            "$operationLabel 500: response must expose $PROBLEM_JSON_MEDIA_TYPE, " +
                "found ${content.keys.sorted()}",
        )
    }
    return problemMediaTypes.flatMap { (mediaType, media) ->
        val schema = (media as? JsonObject)?.get("schema")
        val label = "$operationLabel 500 [${normalizeMediaType(mediaType)}]"
        if (schema == null) {
            listOf("$label: media type has no schema")
        } else {
            (schema.dereference(root) as? JsonObject)
                ?.let { resolvedSchema -> internalServerErrorSchemaViolations(root, label, resolvedSchema) }
                ?: listOf("$label: schema does not resolve to an object")
        }
    }
}

private fun internalServerErrorSchemaViolations(
    root: JsonElement,
    label: String,
    schema: JsonObject,
): List<String> {
    val violations = mutableListOf<String>()
    if (schema.stringOrNull("type") != "object") {
        violations += "$label: schema type must be 'object'"
    }
    if ((schema["additionalProperties"] as? JsonPrimitive)?.booleanOrNull != false) {
        violations += "$label: additionalProperties must be false"
    }
    val requiredFields =
        (schema["required"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet()
    if (requiredFields != INTERNAL_SERVER_ERROR_FIELDS) {
        val foundRequiredFields = requiredFields?.toString() ?: "<missing>"
        violations += "$label: required must be exactly $INTERNAL_SERVER_ERROR_FIELDS, found $foundRequiredFields"
    }
    val properties = schema["properties"] as? JsonObject
    if (properties == null) {
        violations += "$label: properties must declare exactly $INTERNAL_SERVER_ERROR_FIELDS"
        return violations
    }
    if (properties.keys != INTERNAL_SERVER_ERROR_FIELDS) {
        violations += "$label: properties must be exactly $INTERNAL_SERVER_ERROR_FIELDS, found ${properties.keys}"
    }
    if ("errors" in properties) {
        violations += "$label: the locked 500 schema must not declare an 'errors' field"
    }
    violations += internalServerErrorFieldViolations(root, label, properties)
    return violations
}

private fun internalServerErrorFieldViolations(
    root: JsonElement,
    label: String,
    properties: JsonObject,
): List<String> {
    val violations = mutableListOf<String>()
    for ((field, expected) in INTERNAL_SERVER_ERROR_STRING_CONSTANTS) {
        val fieldSchema = properties[field]?.dereference(root) as? JsonObject
        val actual = (fieldSchema?.get("const") as? JsonPrimitive)?.contentOrNull
        if (actual != expected) {
            violations += "$label: property '$field' must be const '$expected', found '$actual'"
        }
    }
    val statusSchema = properties["status"]?.dereference(root) as? JsonObject
    val statusConstant = statusSchema?.get("const") as? JsonPrimitive
    if (!statusConstant.isNumericConstant(500)) {
        val foundStatus = statusConstant?.content ?: "<missing>"
        violations += "$label: property 'status' must be the numeric const 500, found '$foundStatus'"
    }
    val instanceSchema = properties["instance"]?.dereference(root) as? JsonObject
    if (instanceSchema?.stringOrNull("type") != "string") {
        violations += "$label: property 'instance' must have type 'string'"
    }
    return violations
}

private fun forbiddenConstructViolations(document: JsonObject): List<String> {
    val violations = mutableListOf<String>()
    document.visitJsonObjects("#") { node, pointer ->
        collectForbiddenKeywords(node, pointer, violations)
    }
    return violations
}

private fun collectForbiddenKeywords(
    node: JsonObject,
    pointer: String,
    violations: MutableList<String>,
) {
    if ("nullable" in node) {
        violations += "$pointer: 'nullable' is forbidden in OpenAPI 3.1; express nullability with type arrays"
    }
    if (node.stringOrNull("format") == "binary") {
        violations += "$pointer/format: 'binary' is forbidden; use contentMediaType/contentEncoding"
    }
    if ("x-implementation-notes" in node) {
        violations += "$pointer: 'x-implementation-notes' must be stripped from the published contract"
    }
    val flows = node["flows"] as? JsonObject
    if (flows != null && "implicit" in flows) {
        violations += "$pointer/flows: the OAuth 2.1-forbidden 'implicit' flow is declared"
    }
    if ("pattern" in node) {
        val pattern = node.stringOrNull("pattern")
        if (pattern == null) {
            violations += "$pointer/pattern: pattern must be a string"
        } else if (!pattern.startsWith("^") || !pattern.endsWith("$")) {
            violations += "$pointer/pattern: '$pattern' must start with '^' and end with '\$'"
        }
    }
}

private fun errorResponseReferenceViolations(document: JsonObject): List<String> {
    val violations = mutableListOf<String>()
    document.visitJsonObjects("#") { node, pointer ->
        val reference = node.stringOrNull("\$ref") ?: return@visitJsonObjects
        if (reference.split('/').any { token -> token == "ErrorResponse" }) {
            violations += "$pointer/\$ref: reference '$reference' still targets the removed ErrorResponse schema"
        }
    }
    return violations
}

private fun normalizeMediaType(mediaType: String): String = mediaType.substringBefore(';').trim().lowercase()

private fun isErrorStatus(status: String): Boolean = status.firstOrNull()?.let { it == '4' || it == '5' } == true

private fun JsonPrimitive?.isNumericConstant(expected: Int): Boolean {
    if (this == null || isString) return false
    return intOrNull == expected
}

private fun errorResponseMediaTypeViolations(document: JsonObject): List<String> {
    val violations = mutableListOf<String>()
    for (operation in documentedOperations(document)) {
        violations += errorResponseMediaTypeViolationsForOperation(document, operation)
    }
    return violations
}

private fun errorResponseMediaTypeViolationsForOperation(
    document: JsonObject,
    operation: DocumentedOperation,
): List<String> {
    val responses = operation.operation["responses"] as? JsonObject ?: return emptyList()
    return responses.mapNotNull { (status, rawResponse) ->
        if (!isErrorStatus(status)) return@mapNotNull null
        errorResponseMediaTypeViolation(document, operation, status, rawResponse)
    }
}

private fun errorResponseMediaTypeViolation(
    document: JsonObject,
    operation: DocumentedOperation,
    status: String,
    rawResponse: JsonElement,
): String? {
    val response = rawResponse.dereference(document) as? JsonObject
    val content = response?.get("content") as? JsonObject
    val mediaTypes = content?.keys?.map(::normalizeMediaType).orEmpty()
    if (mediaTypes == listOf(PROBLEM_JSON_MEDIA_TYPE)) return null
    val found = if (mediaTypes.isEmpty()) "<no content>" else mediaTypes.joinToString()
    return "${operation.label} $status response must use only $PROBLEM_JSON_MEDIA_TYPE, found $found"
}

private fun sseLiveResponseMediaTypeViolations(document: JsonObject): List<String> {
    val sseOperations =
        documentedOperations(document).filter { operation ->
            operation.method == "get" && operation.path.endsWith("/live")
        }
    if (sseOperations.isEmpty()) {
        return listOf("Expected at least one GET .../live SSE operation in OpenAPI document")
    }
    return sseOperations.mapNotNull { operation ->
        val rawSuccessResponse = (operation.operation["responses"] as? JsonObject)?.get("200")
        val response = rawSuccessResponse?.dereference(document) as? JsonObject
        val content = response?.get("content") as? JsonObject
        val mediaTypes = content?.keys?.map(::normalizeMediaType).orEmpty()
        if (EVENT_STREAM_MEDIA_TYPE in mediaTypes) {
            null
        } else {
            val found = if (mediaTypes.isEmpty()) "<no content>" else mediaTypes.joinToString()
            "${operation.label} 200 response must document $EVENT_STREAM_MEDIA_TYPE, found $found"
        }
    }
}

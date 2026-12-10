package org.projectcontinuum.core.api.server.openapi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.TestConstructor.AutowireMode
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.io.File

/**
 * Guards the OpenAPI spec against drift: every endpoint is documented, internal endpoints stay hidden, every operation
 * is complete enough for client generation, and the spec equals the committed `docs/api/continuum-api-server.openapi.yaml`.
 *
 * After an intended API change, regenerate the committed spec and review the diff:
 * `./gradlew :continuum-api-server:test --tests '*OpenApiSpecTest*' -PupdateOpenApiSpec`
 */
@SpringBootTest(
  properties = [
    FullContextWithoutExternalSystems.MAIN_APPLICATION_YML,
    FullContextWithoutExternalSystems.H2_DATASOURCE,
    FullContextWithoutExternalSystems.H2_DRIVER,
    FullContextWithoutExternalSystems.H2_USER,
    FullContextWithoutExternalSystems.H2_PASSWORD,
    FullContextWithoutExternalSystems.H2_DIALECT,
    FullContextWithoutExternalSystems.NO_SCHEMA_INIT,
    FullContextWithoutExternalSystems.NO_MINIO_BUCKET_INIT,
    FullContextWithoutExternalSystems.TEMPORAL_TARGET,
    "continuum.core.api-docs.internal-group-enabled=true",
    // Relative: the committed spec works against any host, directly or behind a proxy prefix.
    "continuum.core.api-docs.server-url=/",
  ],
)
@AutoConfigureMockMvc
@Suppress("LargeClass")
@TestConstructor(autowireMode = AutowireMode.ALL)
class OpenApiSpecTest(
  private val mockMvc: MockMvc,
  @Qualifier("requestMappingHandlerMapping") private val handlerMapping: RequestMappingHandlerMapping,
) : FullContextWithoutExternalSystems() {

  companion object {
    private const val CONTROLLER_PACKAGE = "org.projectcontinuum.core.api.server"
    private val INTERNAL_PATH_PREFIXES = listOf("/api/v1/admin")
    private val HTTP_METHODS = setOf("get", "put", "post", "delete", "patch", "head", "options", "trace")
  }

  private val objectMapper = ObjectMapper()

  private fun fetchJson(path: String): JsonNode {
    val body = mockMvc.perform(get(path))
      .andExpect(status().isOk)
      .andReturn().response.contentAsString
    System.getProperty("continuum.openapi.dump-dir")?.let { dumpDir ->
      File(dumpDir).mkdirs()
      File(dumpDir, path.trim('/').replace('/', '_') + ".json").writeText(body)
    }
    return objectMapper.readTree(body)
  }

  /** `METHOD path` of every operation in [spec]. */
  private fun operationKeys(spec: JsonNode): Set<String> = spec.path("paths").properties().flatMap { (path, pathItem) ->
    pathItem.properties()
      .filter { (method, _) -> method in HTTP_METHODS }
      .map { (method, _) -> "${method.uppercase()} $path" }
  }.toSet()

  private fun operations(spec: JsonNode): List<Pair<String, JsonNode>> = spec.path("paths").properties().flatMap { (path, pathItem) ->
    pathItem.properties()
      .filter { (method, _) -> method in HTTP_METHODS }
      .map { (method, operation) -> "${method.uppercase()} $path" to operation }
  }

  /** `METHOD path` of every handler of the API server's own `@RestController`s. */
  private fun restControllerOperationKeys(): Set<String> = handlerMapping.handlerMethods.entries
    .filter { (_, handler) ->
      handler.beanType.isAnnotationPresent(RestController::class.java) &&
        handler.beanType.packageName.startsWith(CONTROLLER_PACKAGE)
    }
    .flatMap { (mapping, _) ->
      val paths: Set<String> = mapping.pathPatternsCondition?.patternValues.orEmpty()
      val methods: List<String> = mapping.methodsCondition.methods.map { requestMethod -> requestMethod.name }
      paths.flatMap { path -> methods.map { method -> "$method $path" } }
    }
    .toSet()

  private fun isInternal(operationKey: String): Boolean {
    val path = operationKey.substringAfter(' ')
    return INTERNAL_PATH_PREFIXES.any { prefix -> path == prefix || path.startsWith("$prefix/") }
  }

  @Test
  fun `every request mapping is documented in the public or the internal group`() {
    val documented = operationKeys(fetchJson("/v3/api-docs/public")) + operationKeys(fetchJson("/v3/api-docs/internal"))
    val undocumented = restControllerOperationKeys() - documented
    assertTrue(undocumented.isEmpty(), "Request mappings missing from the spec: $undocumented")
  }

  @Test
  fun `internal endpoints are absent from the public and the ungrouped spec`() {
    for (specPath in listOf("/v3/api-docs/public", "/v3/api-docs")) {
      val spec = fetchJson(specPath)
      val leaked = operationKeys(spec).filter { isInternal(it) }
      assertTrue(leaked.isEmpty(), "Internal endpoints in $specPath: $leaked")
      // Neither may their schemas, tags or security schemes hint at them.
      val internalSchemas = spec.path("components").path("schemas").propertyNames().filter { it.startsWith("ScheduleValidation") }
      assertTrue(internalSchemas.isEmpty(), "Internal schemas in $specPath: $internalSchemas")
      val tagNames = spec.path("tags").map { tag -> tag.path("name").asString("") }
      assertFalse("Administration" in tagNames, "Administration tag in $specPath")
      assertTrue(spec.path("components").path("securitySchemes").path("continuumUserGroups").isMissingNode, "Groups scheme in $specPath")
    }
    val internalOnly = operationKeys(fetchJson("/v3/api-docs/internal"))
    assertTrue(internalOnly.isNotEmpty() && internalOnly.all { isInternal(it) }, "Internal group: $internalOnly")
  }

  @Test
  fun `no TODO reaches a published spec`() {
    for (specPath in listOf("/v3/api-docs/public", "/v3/api-docs/internal")) {
      val body = mockMvc.perform(get(specPath)).andExpect(status().isOk).andReturn().response.contentAsString
      assertFalse(body.contains("TODO"), "$specPath contains a TODO; open questions belong in docs/api/ENDPOINT_INVENTORY.md")
    }
  }

  @Test
  fun `every operation has a summary, a tag, an operationId and an error response`() {
    for (specPath in listOf("/v3/api-docs/public", "/v3/api-docs/internal")) {
      for ((operationKey, operation) in operations(fetchJson(specPath))) {
        assertFalse(operation.path("summary").asString("").isBlank(), "$operationKey has no summary")
        assertTrue(operation.path("summary").asString("").length < 80, "$operationKey summary is 80 characters or longer")
        assertTrue(operation.path("tags").size() > 0, "$operationKey has no tag")
        assertFalse(operation.path("operationId").asString("").isBlank(), "$operationKey has no operationId")
        val errorStatuses = operation.path("responses").propertyNames().filter { it.startsWith("4") || it.startsWith("5") }
        assertTrue(errorStatuses.isNotEmpty(), "$operationKey documents no error response")
      }
    }
  }

  @Test
  fun `operationIds are unique across all groups`() {
    val operationIds = listOf("/v3/api-docs/public", "/v3/api-docs/internal")
      .flatMap { specPath -> operations(fetchJson(specPath)).map { (_, operation) -> operation.path("operationId").asString("") } }
    val duplicates = operationIds.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    assertTrue(duplicates.isEmpty(), "Duplicate operationIds: $duplicates")
  }

  @Test
  fun `identity headers are a security scheme, never a parameter`() {
    val spec = fetchJson("/v3/api-docs/public")
    val identityParameters = operations(spec).flatMap { (operationKey, operation) ->
      operation.path("parameters")
        .filter { parameter -> parameter.path("name").asString("").startsWith("x-continuum-") }
        .map { "$operationKey ${it.path("name").asString("")}" }
    }
    assertTrue(identityParameters.isEmpty(), "Identity headers documented as parameters: $identityParameters")
    assertEquals("x-continuum-user-id", spec.path("components").path("securitySchemes").path("continuumUserId").path("name").asString(""))
  }

  @Test
  fun `the unsupported version example names the path of the operation it is documented on`() {
    // Given the public spec, in which both the start and the schedule creation operation document the example
    val spec = fetchJson(path = "/v3/api-docs/public")
    val documentedOn = mutableListOf<String>()
    val wrongInstances = mutableListOf<String>()

    // When the example's `instance` is compared with the path of each operation that carries it
    for ((operationKey, operation) in operations(spec = spec)) {
      val path = operationKey.substringAfter(delimiter = ' ')
      val example = operation.path("responses").path("400").path("content").path("application/problem+json")
        .path("examples").path("unsupportedVersion")
      if (example.isMissingNode) continue
      documentedOn.add(operationKey)
      // The example value is either an embedded object or a JSON string, depending on how it was declared
      val value = example.path("value")
      val problem = if (value.isString) objectMapper.readTree(value.asString()) else value
      val instance = problem.path("instance").asString("")
      if (instance != path) wrongInstances.add("$operationKey has instance $instance")
    }

    // Then both operations carry it and a client author copying it sees the real `instance` of that endpoint
    assertEquals(setOf("POST /api/v1/workflow", "POST /api/v1/workflow/schedule"), documentedOn.toSet())
    assertTrue(wrongInstances.isEmpty(), "Examples with a wrong instance: $wrongInstances")
  }

  /**
   * Ensures each endpoint's malformed-version example matches the request path, because clients use examples as
   * concrete responses and the instance must not point at a different operation.
   */
  @Test
  fun `non-integer version examples name the path of their operation`() {
    // Given the three operations that read a workflow and document the strict-integer refusal
    val expectedInstances = buildMap<String, String>(
      builderAction = {
        put(key = "POST /api/v1/workflow", value = "/api/v1/workflow")
        put(key = "POST /api/v1/workflow/validate", value = "/api/v1/workflow/validate")
        put(key = "POST /api/v1/workflow/schedule", value = "/api/v1/workflow/schedule")
      },
    )
    val documentedInstances = mutableMapOf<String, String>()

    // When the public spec is fetched, read the example's instance from each operation that carries it
    val spec = fetchJson(path = "/v3/api-docs/public")
    for ((operationKey, operation) in operations(spec = spec)) {
      val example = operation.path("responses").path("400").path("content").path("application/problem+json")
        .path("examples").path("versionNotInteger")
      if (example.isMissingNode) continue

      // The example can be embedded as an object or represented as a JSON string
      val value = example.path("value")
      val problem = if (value.isString) objectMapper.readTree(value.asString()) else value
      documentedInstances[operationKey] = problem.path("instance").asString("")
    }

    // Then every endpoint has a concrete example whose instance is its own path
    assertEquals(expectedInstances, documentedInstances)
  }

  /**
   * Checks that an optional `NodeData` runtime field is documented as nullable int32 data, never as a required
   * workflow setting.
   *
   * @param schema the generated OpenAPI schema for `NodeData`
   * @param propertyName the loop runtime property to inspect
   * @param semanticPhrase the field-specific meaning that must be visible to API clients
   */
  private fun assertOptionalNullableInt32Field(schema: JsonNode, propertyName: String, semanticPhrase: String) {
    // Locate the field and collect its OpenAPI 3.1 union members, where nullability is represented as a type.
    val property = schema.path("properties").path(propertyName)
    val types = property.path("type")
    val typeNames = mutableSetOf<String>()
    if (types.isArray) {
      types.forEach(action = { schemaType -> typeNames.add(element = schemaType.asString("")) })
    } else {
      typeNames.add(element = types.asString(""))
    }

    // Require a documented nullable integer and keep it out of the parent schema's required list.
    assertFalse(property.isMissingNode, "NodeData.$propertyName must be present in the generated schema")
    assertTrue("integer" in typeNames, "NodeData.$propertyName must be an integer")
    assertTrue("null" in typeNames, "NodeData.$propertyName must be nullable")
    assertEquals("int32", property.path("format").asString(""))
    val requiredProperties = schema.path("required")
    assertTrue(
      requiredProperties.isMissingNode || requiredProperties.none(predicate = { required -> required.asString("") == propertyName }),
      "NodeData.$propertyName must remain optional",
    )
    assertTrue(
      property.path("description").asString("").contains("backend-owned"),
      "NodeData.$propertyName must explain that it is backend-owned runtime data",
    )
    assertTrue(
      property.path("description").asString("").contains(semanticPhrase),
      "NodeData.$propertyName must describe $semanticPhrase",
    )
  }

  @Test
  fun `loop runtime counts are optional nullable integers in the public schema`() {
    // Given the generated public API schema for node data
    val nodeDataSchema = fetchJson(path = "/v3/api-docs/public")
      .path("components")
      .path("schemas")
      .path("NodeData")

    // When the two loop runtime fields are checked against the shared nullable-int32 contract
    assertOptionalNullableInt32Field(
      schema = nodeDataSchema,
      propertyName = "iterationCount",
      semanticPhrase = "most recently entered",
    )
    assertOptionalNullableInt32Field(
      schema = nodeDataSchema,
      propertyName = "maxIterations",
      semanticPhrase = "validated",
    )
    // Then a missing type, nullable marker, optionality or field meaning fails the assertions in the helper.
  }

  @Test
  fun `exact node definition operation documents the complete node schema and not-found response`() {
    // Given the generated public contract for the exact-id node definition route.
    val spec = fetchJson(path = "/v3/api-docs/public")
    val operation = spec.path("paths").path("/api/v1/node-explorer/nodes/{nodeId}").path("get")

    // When the operation response and shared NodeData schema are inspected.
    assertFalse(operation.isMissingNode, "The exact node definition route must be public")
    assertEquals(
      "#/components/schemas/NodeData",
      operation.path("responses").path("200").path("content").path("application/json")
        .path("schema").path("\$ref").asString(""),
    )
    assertTrue(operation.path("responses").has("404"), "An unregistered node id must be documented as 404")
    assertEquals(
      "#/components/schemas/ProblemDetail",
      operation.path("responses").path("404").path("content").path("application/problem+json")
        .path("schema").path("\$ref").asString(""),
    )

    val nodeDataSchema = spec.path("components").path("schemas").path("NodeData")
    val definitionFields = mutableSetOf<String>().apply(block = {
      add(element = "properties")
      add(element = "propertiesSchema")
      add(element = "propertiesUISchema")
      add(element = "inputs")
      add(element = "outputs")
    })
    val missingFields = definitionFields.filter(predicate = { field ->
      nodeDataSchema.path("properties").path(field).isMissingNode
    })

    // Then clients can generate types for authored defaults, both schemas and registered input/output ports.
    assertTrue(missingFields.isEmpty(), "NodeData is missing definition fields: $missingFields")
  }

  @Test
  fun `node availability operation documents its limits, statuses and both kinds of 400`() {
    // Given the generated public contract for the batch availability route.
    val spec = fetchJson(path = "/v3/api-docs/public")
    val operation = spec.path("paths").path("/api/v1/node-explorer/nodes/availability").path("post")
    val schemas = spec.path("components").path("schemas")

    // When the operation id and the request and response schemas are inspected.
    assertFalse(operation.isMissingNode, "The availability route must be public")
    assertEquals("getNodeAvailability", operation.path("operationId").asString(""))
    assertEquals(
      "#/components/schemas/NodeAvailabilityRequest",
      operation.path("requestBody").path("content").path("application/json").path("schema").path("\$ref").asString(""),
    )
    assertEquals(
      "#/components/schemas/NodeAvailabilityResponse",
      operation.path("responses").path("200").path("content").path("application/json")
        .path("schema").path("\$ref").asString(""),
    )

    // Then the request bounds the list and every id, so a client can validate before sending.
    val nodeIds = schemas.path("NodeAvailabilityRequest").path("properties").path("nodeIds")
    assertEquals(500, nodeIds.path("maxItems").asInt(0), "The list of ids must be limited to 500 entries")
    assertEquals(500, nodeIds.path("items").path("maxLength").asInt(0), "Each id must be limited to 500 characters")

    // And the status is a closed enum with the three documented values.
    val statusValues = schemas.path("NodeAvailabilityItem").path("properties").path("status").path("enum")
      .map(transform = { value -> value.asString("") })
    assertEquals(listOf("LIVE", "EXPIRED", "UNKNOWN"), statusValues)

    // And the 400 is documented with the plain problem schema that every 400 body of this route satisfies, so the
    // limit, blank-id and over-long-id answers (which carry no errors or warnings) are not declared as the
    // refused-body shape that requires them.
    val badRequest = operation.path("responses").path("400").path("content").path("application/problem+json")
    assertEquals("#/components/schemas/ProblemDetail", badRequest.path("schema").path("\$ref").asString(""))
    val plainProblem = badRequest.path("examples").path("blankNodeId").path("value")
    assertFalse(plainProblem.isMissingNode, "The plain 400 must have an example")
    assertFalse(plainProblem.has("errors"), "The plain 400 example must not carry errors")
    assertFalse(plainProblem.has("warnings"), "The plain 400 example must not carry warnings")
    val problemRequired = schemas.path("ProblemDetail").path("required").map(transform = { field -> field.asString("") })
    assertFalse("errors" in problemRequired, "ProblemDetail must not require errors")
    assertFalse("warnings" in problemRequired, "ProblemDetail must not require warnings")

    // And the 400 description says which cases carry which shape.
    val description = operation.path("responses").path("400").path("description").asString("")
    assertTrue(description.contains("`ProblemDetail`"), "The 400 description must name the plain shape: $description")
    assertTrue(
      description.contains("`WorkflowValidationProblem`"),
      "The 400 description must name the refused-body shape: $description",
    )
  }

  @Test
  fun `the spec has real metadata`() {
    val info = fetchJson("/v3/api-docs/public").path("info")
    assertNotEquals("OpenAPI definition", info.path("title").asString(""))
    assertFalse(info.path("description").asString("").isBlank())
    assertFalse(info.path("license").path("name").asString("").isBlank())
  }

  @Test
  fun `the public spec equals the committed docs-api spec`() {
    val generated = mockMvc.perform(get("/v3/api-docs.yaml/public"))
      .andExpect(status().isOk)
      .andReturn().response.getContentAsString(Charsets.UTF_8)
      .let { if (it.endsWith("\n")) it else "$it\n" }
    val committedSpecFile = File(System.getProperty("continuum.openapi.spec-file") ?: error("continuum.openapi.spec-file is not set (run through Gradle)"))
    if (System.getProperty("continuum.openapi.update-spec").toBoolean()) {
      committedSpecFile.parentFile.mkdirs()
      committedSpecFile.writeText(generated)
      return
    }
    assertTrue(committedSpecFile.exists(), "${committedSpecFile.path} is missing; generate it with -PupdateOpenApiSpec")
    assertEquals(
      committedSpecFile.readText(),
      generated,
      "The API changed but ${committedSpecFile.name} was not regenerated. Run " +
        "./gradlew :continuum-api-server:test --tests '*OpenApiSpecTest*' -PupdateOpenApiSpec and review the diff.",
    )
  }
}

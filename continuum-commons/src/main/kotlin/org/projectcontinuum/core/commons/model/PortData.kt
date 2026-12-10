package org.projectcontinuum.core.commons.model

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import io.swagger.v3.oas.annotations.media.Schema

/**
 * Schema-only marker for the JSON object branch of [PortData.data] (a flow variables map): it gives the `oneOf` an
 * explicit `type: object`, which a plain `Map` does not (springdoc renders it as an empty schema).
 */
@Schema(
  name = "PortDataJsonObject",
  types = ["object"],
  description = "A JSON object. For `\$variable`: flow variable names to their values.",
)
internal interface PortDataJsonObject

@Schema(
  name = "PortData",
  description = "One output of a node. A produced port references its Parquet file in object storage; a failed node has " +
    "the port `\$error` whose `data` is the error message. The system key `\$variable`, present for every finished " +
    "node (failed ones too), holds the node's flow variables as a JSON object in `data`: the ones it set plus the " +
    "default ones the worker exports for every run (`<nodeType>_<nodeId>.executionStatus`, `.durationMs`, ...).",
)
data class PortData @JsonCreator constructor(
  @field:Schema(description = "Whether the port was produced (`SUCCESS`), produced with warnings (`WARNING`) or is the error of a failed node (`FAILED`).", example = "SUCCESS")
  @param:JsonProperty("status") val status: PortDataStatus,
  @field:Schema(
    description = "Media type of `data`: `application/parquet` for a stored table, `text/plain` for the `\$error` message, " +
      "`application/json` for the `\$variable` flow variables.",
    type = "string",
    example = "application/parquet",
  )
  @param:JsonProperty("contentType") val contentType: Any,
  @field:Schema(description = "Columns of the table: one `{name, contentType}` entry per column. Empty for `\$error` and `\$variable`.")
  @param:JsonProperty("tableSpec") val tableSpec: List<Map<String, String>>,
  @field:Schema(
    description = "A string or a JSON object, depending on the port. For a table: a string, its location " +
      "`{remote}<workflowId>/<nodeId>/<executionFolder>/output.<port>.parquet`, under the run's workflow id, where " +
      "`<executionFolder>` (`<yyyyMMdd>T<HHmmssSSS>Z-<uuid>`, UTC) is new for every attempt of the node. For `\$error`: a " +
      "string, the error message. For `\$variable`: a JSON object of flow variable names to values.",
    // oneOf, not a multi-type `type: [string, object]`: openapi-generator cannot turn the latter into a TypeScript type.
    oneOf = [String::class, PortDataJsonObject::class],
    example = "{remote}6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10/normalize/20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b/output.data.parquet",
  )
  @param:JsonProperty("data") val data: Any,
)

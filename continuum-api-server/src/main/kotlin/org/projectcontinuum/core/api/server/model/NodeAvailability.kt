package org.projectcontinuum.core.api.server.model

import io.swagger.v3.oas.annotations.media.ArraySchema
import io.swagger.v3.oas.annotations.media.Schema

@Schema(
  name = "NodeAvailabilityRequest",
  description = "The node ids whose availability is asked for. Duplicates are answered once.",
)
data class NodeAvailabilityRequest(
  @field:ArraySchema(
    schema = Schema(type = "string", maxLength = 500, example = "org.projectcontinuum.feature.base.analytics.node.TextNormalizerNodeModel"),
    maxItems = 500,
    arraySchema = Schema(
      description = "Exact node model ids. At most 500 entries; none may be blank, longer than 500 characters, or " +
        "contain a NUL character. An empty list is allowed and gives an empty answer.",
    ),
  )
  val nodeIds: List<String>,
)

@Schema(
  name = "NodeAvailabilityResponse",
  description = "The availability of each requested node id, once per distinct id, in the order first requested.",
)
data class NodeAvailabilityResponse(
  @field:Schema(description = "One entry per distinct requested id.")
  val nodes: List<NodeAvailabilityItem>,
)

@Schema(name = "NodeAvailabilityItem", description = "The availability of one node id.")
data class NodeAvailabilityItem(
  @field:Schema(description = "The requested node id.", example = "org.projectcontinuum.feature.base.analytics.node.TextNormalizerNodeModel")
  val nodeId: String,
  @field:Schema(description = "Whether the node is currently available.")
  val status: NodeAvailabilityStatus,
)

@Schema(
  name = "NodeAvailabilityStatus",
  description = "`LIVE`: registered and its registration has not expired (the same rule as the node palette). " +
    "`EXPIRED`: registered, but its registration has expired or never reported an expiry, so the palette does not list it. " +
    "`UNKNOWN`: no registration exists for this id.",
)
enum class NodeAvailabilityStatus {
  LIVE,
  EXPIRED,
  UNKNOWN,
}

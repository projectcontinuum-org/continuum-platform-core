package org.projectcontinuum.core.api.server.model

import io.swagger.v3.oas.annotations.media.Schema

/**
 * One flow variable the target node of `POST /api/v1/workflow/flow-variables` has, with enough provenance for the
 * two workbench views that both call this endpoint: the CEL condition/property picker (which only cares about
 * [scope] and [sourceNodeId], since it asks about a node before it has run) and the Node Outputs dialog's Flow
 * Variables tab (which also needs [origin] and [inheritedValue], to label a row "set here", "inherited" or "overrides
 * inherited" exactly like it used to compute locally).
 *
 * [type] is a plain JSON Schema type name, since [value] itself is sent as a JSON literal of whatever type it holds
 * (an editor showing a list does not need to inspect the literal to label it).
 */
@Schema(name = "FlowVariableInfo", description = "One flow variable the target node has, and where it comes from.")
data class FlowVariableInfo(
  @field:Schema(description = "The variable's name.", example = "total")
  val name: String,
  @field:Schema(description = "The variable's current value, as a JSON literal.", example = "5")
  val value: Any,
  @field:Schema(description = "JSON Schema type name of `value`.", example = "number", allowableValues = ["string", "number", "boolean", "object", "array", "null"])
  val type: String,
  @field:Schema(description = "Id of the node (or, for a loop-carried or builtin variable, the loop) this variable ultimately comes from.", example = "fetch")
  val sourceNodeId: String,
  @field:Schema(
    description = "How the value reached the target: `upstream` (set by an ancestor node and fanned in unchanged), " +
      "`loop-carried` (overridden by what an enclosing loop's members carried out of a previous iteration, because the " +
      "target is one of the loop's entry members), `builtin` (the orchestrator's own `iteration` counter, always " +
      "offered inside a loop), or `own` (the target node set this value itself, in its own cached output).",
    example = "upstream",
    allowableValues = ["upstream", "loop-carried", "builtin", "own"],
  )
  val scope: String,
  @field:Schema(
    description = "Whether the target set this value itself, only inherited it, or did both: `set` (only the target " +
      "set it, nothing with this name was inherited), `inherited` (the target did not set a value under this name " +
      "itself) or `overridden` (the target set its own value, replacing a different one it would otherwise have " +
      "inherited; see `inheritedValue`).",
    example = "inherited",
    allowableValues = ["set", "inherited", "overridden"],
  )
  val origin: String,
  @field:Schema(
    description = "Only present for `origin: overridden`: the value the target would have inherited had it not set its own.",
    requiredMode = Schema.RequiredMode.NOT_REQUIRED,
  )
  val inheritedValue: Any? = null,
)

/** A name reached the target through two different parents; `keptFromNodeId`'s (the lower input port) was used. */
@Schema(name = "FlowVariableConflictInfo", description = "A name two parents of the target offered with different values.")
data class FlowVariableConflictInfo(
  @field:Schema(description = "The conflicting variable's name.", example = "k")
  val name: String,
  @field:Schema(description = "Id of the parent whose value was kept (it feeds the lower-indexed, or otherwise earlier, input port).", example = "create")
  val keptFromNodeId: String,
  @field:Schema(description = "Id of the parent whose value was ignored.", example = "normalize")
  val ignoredFromNodeId: String,
)

/** Response of `POST /api/v1/workflow/flow-variables`. */
@Schema(name = "FlowVariablesResponse", description = "The flow variables the target node has, and two hints for a picker UI.")
data class FlowVariablesResponse(
  @field:Schema(description = "Every variable the target node has, in no particular order.")
  val variables: List<FlowVariableInfo>,
  @field:Schema(description = "Fan-in conflicts found while merging the target's parents (or, for a loop node target, its external parents); a UI may explain these next to the chosen values above.")
  val conflicts: List<FlowVariableConflictInfo>,
  @field:Schema(description = "True when nothing but the built-in `iteration` is known: every ancestor is either uncached or set nothing.", example = "false")
  val onlyBuiltIn: Boolean,
  @field:Schema(description = "True when a direct or transitive ancestor of the target has no entry at all in `nodeToOutputsMap`, so the variables it may set are unknown and this list could be incomplete.", example = "false")
  val someAncestorNotRun: Boolean,
)

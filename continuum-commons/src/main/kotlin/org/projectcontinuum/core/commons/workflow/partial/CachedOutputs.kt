package org.projectcontinuum.core.commons.workflow.partial

import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus

/** The port that carries a node's failure; it never counts as a reusable result. */
private const val ERROR_PORT_ID = "\$error"

/** True when at least one port other than the error port carries a non-FAILED result, so the entry can be reused. */
internal fun Map<String, PortData>.hasReusableResult(): Boolean =
  any { (portId, output) -> portId != ERROR_PORT_ID && output.status != PortDataStatus.FAILED }

package org.projectcontinuum.core.api.server.config

import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling

/**
 * Turns on `@Scheduled` methods for the whole api-server. Today that is `NodeOutputCachePruner`, which evicts the
 * local node-output cache; without this annotation it never runs and the cache grows without bound.
 */
@Configuration
@EnableScheduling
class SchedulingConfig

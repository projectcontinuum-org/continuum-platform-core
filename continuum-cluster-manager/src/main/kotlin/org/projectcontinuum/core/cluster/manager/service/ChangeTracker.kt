package org.projectcontinuum.core.cluster.manager.service

import org.projectcontinuum.core.cluster.manager.entity.WorkbenchInstanceEntity
import org.projectcontinuum.core.cluster.manager.model.WorkbenchUpdateRequest

/**
 * Computes the change-detail map for an update-workbench audit log entry.
 *
 * Given the update request and the entity before the update, produces a map of
 * field → {from, to} for every field that actually changed. Extracted from
 * [WorkbenchService] to keep the update method focused on orchestration.
 */
object ChangeTracker {

  /**
   * Returns a map of changed fields with their old and new values.
   * Empty when nothing changed.
   */
  fun buildChangeDetails(request: WorkbenchUpdateRequest, entity: WorkbenchInstanceEntity): Map<String, Any> = buildMap {
    // Image change
    request.image?.let { newImage ->
      if (newImage != entity.image) {
        put("image", mapOf("from" to entity.image, "to" to newImage))
      }
    }

    // Resource field changes
    val resources = request.resources
    if (resources != null) {
      addIfChanged("cpuRequest", resources.cpuRequest, entity.cpuRequest)
      addIfChanged("cpuLimit", resources.cpuLimit, entity.cpuLimit)
      addIfChanged("memoryRequest", resources.memoryRequest, entity.memoryRequest)
      addIfChanged("memoryLimit", resources.memoryLimit, entity.memoryLimit)
      addIfChanged("storageSize", resources.storageSize, entity.storageSize)
    }
  }

  /**
   * Adds a field to the [buildMap] builder when the new value differs from the old.
   */
  private fun MutableMap<String, Any>.addIfChanged(
    fieldName: String,
    newValue: String?,
    oldValue: String,
  ) {
    newValue?.let {
      if (it != oldValue) {
        put(fieldName, mapOf("from" to oldValue, "to" to it))
      }
    }
  }
}

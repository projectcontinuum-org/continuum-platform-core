package org.projectcontinuum.core.cluster.manager.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.projectcontinuum.core.cluster.manager.config.WorkbenchProperties
import org.projectcontinuum.core.cluster.manager.entity.WorkbenchInstanceEntity
import org.projectcontinuum.core.cluster.manager.exception.WorkbenchAlreadyExistsException
import org.projectcontinuum.core.cluster.manager.exception.WorkbenchNotFoundException
import org.projectcontinuum.core.cluster.manager.model.ResourceSpec
import org.projectcontinuum.core.cluster.manager.model.WorkbenchCreateRequest
import org.projectcontinuum.core.cluster.manager.model.WorkbenchLivenessResponse
import org.projectcontinuum.core.cluster.manager.model.WorkbenchResponse
import org.projectcontinuum.core.cluster.manager.model.WorkbenchStatus
import org.projectcontinuum.core.cluster.manager.model.WorkbenchUpdateRequest
import org.projectcontinuum.core.cluster.manager.repository.WorkbenchInstanceRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

/**
 * Orchestrates the full lifecycle of per-user Kubernetes workbenches: create, suspend,
 * resume, update, delete, status refresh and access authorization.
 *
 * The service validates every caller-supplied value before it reaches a template, applies
 * K8s resources through [K8sResourceOperations] (which also verifies the rendered manifests),
 * and writes to the database only after Kubernetes confirmed the change. Audit logging is
 * delegated to [AuditLogger].
 *
 * K8s mutation always happens before DB write. If K8s fails, the DB is not updated (DB is
 * the final record of confirmed state). Rollback is attempted on failure.
 */
@Suppress("LargeClass", "TooManyFunctions")
@Service
class WorkbenchService(
  private val repository: WorkbenchInstanceRepository,
  private val transactionTemplate: TransactionTemplate,
  private val workbenchProperties: WorkbenchProperties,
  private val overlayService: OverlayService,
  private val k8sOps: K8sResourceOperations,
  private val auditLogger: AuditLogger,
) {

  private val logger = LoggerFactory.getLogger(WorkbenchService::class.java)
  private val objectMapper = jacksonObjectMapper()
  private val inputValidator = WorkbenchInputValidator(workbenchProperties)

  init {
    // Server-side config that is interpolated into the templates: fail fast on a bad value.
    inputValidator.validateImagePullPolicy(workbenchProperties.imagePullPolicy)
    inputValidator.validateNamespace(workbenchProperties.namespace)
  }

  // ── Public API ───────────────────────────────────────────────────────

  /**
   * Creates the caller's workbench: validates the request, renders and applies all four
   * K8s resources (PVC, Deployment, Service, Ingress), and stores the entity only after
   * Kubernetes confirmed them. Rolls back on failure.
   */
  @Suppress("TooGenericExceptionCaught", "ThrowsCount")
  fun createWorkbench(userId: String, request: WorkbenchCreateRequest): WorkbenchResponse {
    auditLogger.logInitiated(
      operation = AuditLogger.Operation.CREATE,
      userId = userId,
      instanceName = request.instanceName,
    )

    // Validate and check for duplicates before any side effect.
    validateCreateOrThrow(userId = userId, request = request)

    val entity = buildEntityFromRequest(userId = userId, request = request)
    val templateModel = buildTemplateModel(entity = entity)
    val variant = entity.overlayVariant
    val k8sResourceIds = mutableListOf<String>()

    try {
      // Create all K8s resources in order: PVC, Deployment, Service, Ingress.
      val ingressUrl = applyAllResources(templateModel, entity.instanceId, entity.namespace, variant, k8sResourceIds)

      // Save to DB only after all K8s resources are successfully created.
      val savedEntity = transactionTemplate.execute {
        val entityToSave = entity.copy(
          status = WorkbenchStatus.RUNNING.name,
          ingressUrl = ingressUrl,
          k8sResources = objectMapper.writeValueAsString(k8sResourceIds),
          updatedAt = Instant.now(),
        )
        repository.save(entityToSave)
      }!!

      auditLogger.logSuccess(
        operation = AuditLogger.Operation.CREATE,
        userId = userId,
        instanceId = entity.instanceId,
        instanceName = request.instanceName,
        details = mapOf(
          "namespace" to entity.namespace,
          "image" to entity.image,
          "cpuRequest" to entity.cpuRequest,
          "memoryRequest" to entity.memoryRequest,
          "storageSize" to entity.storageSize,
          "overlayVariant" to variant,
        ),
      )

      return toResponse(savedEntity)
    } catch (ex: Exception) {
      logger.error("Failed to create K8s resources for workbench ${entity.instanceId}, rolling back", ex)
      auditLogger.logFailure(
        operation = AuditLogger.Operation.CREATE,
        userId = userId,
        reason = (ex.message ?: "Unknown error"),
        instanceId = entity.instanceId,
        instanceName = request.instanceName,
      )
      // Rollback K8s resources that were created.
      k8sOps.rollbackResources(k8sResourceIds, entity.namespace)
      throw ex
    }
  }

  /**
   * Validates a create request and rejects a duplicate active workbench with the same name.
   * Throws [IllegalArgumentException] for invalid values or [WorkbenchAlreadyExistsException]
   * for a duplicate, with an audit log entry in both cases.
   */
  private fun validateCreateOrThrow(userId: String, request: WorkbenchCreateRequest) {
    try {
      validateCreateRequest(userId, request)
    } catch (ex: IllegalArgumentException) {
      auditLogger.logFailure(
        operation = AuditLogger.Operation.CREATE,
        userId = userId,
        reason = "Invalid request: ${ex.message}",
        instanceName = request.instanceName,
      )
      throw ex
    }

    // Reject a duplicate active workbench with the same name.
    val existing = repository.findByUserIdAndInstanceName(userId, request.instanceName)
    val activeStatuses = setOf(WorkbenchStatus.RUNNING.name, WorkbenchStatus.SUSPENDED.name)
    if (existing != null && existing.status in activeStatuses) {
      auditLogger.logFailure(
        operation = AuditLogger.Operation.CREATE,
        userId = userId,
        reason = "Workbench already exists",
        instanceName = request.instanceName,
      )
      throw WorkbenchAlreadyExistsException("Workbench '${request.instanceName}' already exists for user '$userId'")
    }
  }

  /** Returns the workbench after refreshing its status from its live Deployment. */
  fun getWorkbenchStatus(userId: String, instanceName: String): WorkbenchResponse {
    val entity = findEntityOrThrow(userId, instanceName, AuditLogger.Operation.GET_STATUS)
    val refreshedEntity = refreshStatusFromK8s(entity)

    auditLogger.logSuccess(
      operation = AuditLogger.Operation.GET_STATUS,
      userId = userId,
      instanceId = entity.instanceId,
      instanceName = instanceName,
      details = mapOf("workbenchStatus" to refreshedEntity.status),
    )

    return toResponse(refreshedEntity)
  }

  /**
   * Decides whether `userId` may access the workbench identified by `forwardedHost`,
   * the `X-Forwarded-Host` value a Traefik `forwardAuth` middleware sets to the
   * original request's Host header. Looks the workbench up by its stored `ingressUrl`
   * rather than parsing the instance id out of the hostname.
   */
  fun authorizeAccess(userId: String, forwardedHost: String): Boolean {
    val entity = repository.findByIngressUrl("https://$forwardedHost") ?: run {
      logger.debug("Authorize denied: no workbench found for host '{}'", forwardedHost)
      return false
    }

    if (entity.userId != userId) {
      logger.debug("Authorize denied: user '{}' is not the owner of workbench '{}'", userId, entity.instanceId)
      return false
    }

    if (entity.status != WorkbenchStatus.RUNNING.name) {
      logger.debug("Authorize denied: workbench '{}' is not running (status: {})", entity.instanceId, entity.status)
      return false
    }

    return true
  }

  /** Deletes all K8s resources (including PVC) and marks the workbench DELETED. */
  @Suppress("TooGenericExceptionCaught", "ThrowsCount")
  fun deleteWorkbench(userId: String, instanceName: String) {
    auditLogger.logInitiated(
      operation = AuditLogger.Operation.DELETE,
      userId = userId,
      instanceName = instanceName,
    )

    val entity = findEntityOrThrow(userId, instanceName, AuditLogger.Operation.DELETE)

    // Delete K8s resources first; only update DB after success.
    try {
      k8sOps.deleteAllByLabel(entity.instanceId.toString(), entity.namespace)
    } catch (ex: Exception) {
      logger.error("Failed to delete K8s resources for workbench ${entity.instanceId}", ex)
      auditLogger.logFailure(
        operation = AuditLogger.Operation.DELETE,
        userId = userId,
        reason = "Failed to delete K8s resources: ${ex.message}",
        instanceId = entity.instanceId,
        instanceName = instanceName,
      )
      throw ex
    }

    // Only update DB after K8s resources are successfully deleted.
    transactionTemplate.execute {
      val deletedEntity = entity.copy(
        status = WorkbenchStatus.DELETED.name,
        updatedAt = Instant.now(),
      )
      repository.save(deletedEntity)
    }

    auditLogger.logSuccess(
      operation = AuditLogger.Operation.DELETE,
      userId = userId,
      instanceId = entity.instanceId,
      instanceName = instanceName,
      details = mapOf("previousStatus" to entity.status),
    )
  }

  /** Lists the caller's non-deleted workbenches with their stored status (not refreshed from K8s). */
  @Transactional(readOnly = true)
  fun listWorkbenches(userId: String): List<WorkbenchResponse> {
    val entities = repository.findByUserId(userId)

    auditLogger.logSuccess(
      operation = AuditLogger.Operation.LIST,
      userId = userId,
      details = mapOf("count" to entities.size),
    )

    return entities.map { toResponse(it) }
  }

  /** Suspends a workbench: deletes Deployment, Service and Ingress but keeps the PVC. */
  @Suppress("TooGenericExceptionCaught", "ThrowsCount")
  fun suspendWorkbench(userId: String, instanceName: String): WorkbenchResponse {
    auditLogger.logInitiated(
      operation = AuditLogger.Operation.SUSPEND,
      userId = userId,
      instanceName = instanceName,
    )

    val entity = findEntityOrThrow(userId, instanceName, AuditLogger.Operation.SUSPEND)

    // Reject a double-suspend.
    if (entity.status == WorkbenchStatus.SUSPENDED.name) {
      auditLogger.logFailure(
        operation = AuditLogger.Operation.SUSPEND,
        userId = userId,
        reason = "Workbench already suspended",
        instanceId = entity.instanceId,
        instanceName = instanceName,
      )
      throw IllegalArgumentException("Workbench '$instanceName' is already suspended")
    }

    // Suspend K8s resources first (delete deployment, service, and ingress — keep PVC).
    try {
      k8sOps.deleteComputeByLabel(entity.instanceId.toString(), entity.namespace)
    } catch (ex: Exception) {
      logger.error("Failed to suspend K8s resources for workbench ${entity.instanceId}", ex)
      auditLogger.logFailure(
        operation = AuditLogger.Operation.SUSPEND,
        userId = userId,
        reason = "Failed to suspend K8s resources: ${ex.message}",
        instanceId = entity.instanceId,
        instanceName = instanceName,
      )
      throw ex
    }

    // Only update DB after K8s resources are successfully suspended.
    val suspendedEntity = transactionTemplate.execute {
      val entityToSave = entity.copy(
        status = WorkbenchStatus.SUSPENDED.name,
        updatedAt = Instant.now(),
      )
      repository.save(entityToSave)
    }!!

    auditLogger.logSuccess(
      operation = AuditLogger.Operation.SUSPEND,
      userId = userId,
      instanceId = entity.instanceId,
      instanceName = instanceName,
      details = mapOf("previousStatus" to entity.status),
    )

    return toResponse(suspendedEntity)
  }

  /** Recreates the Deployment, Service and Ingress of a suspended workbench from its stored settings. */
  @Suppress("TooGenericExceptionCaught", "ThrowsCount")
  fun resumeWorkbench(userId: String, instanceName: String): WorkbenchResponse {
    auditLogger.logInitiated(
      operation = AuditLogger.Operation.RESUME,
      userId = userId,
      instanceName = instanceName,
    )

    val entity = findEntityOrThrow(userId, instanceName, AuditLogger.Operation.RESUME)

    // Reject resuming a workbench that is not suspended.
    if (entity.status != WorkbenchStatus.SUSPENDED.name) {
      auditLogger.logFailure(
        operation = AuditLogger.Operation.RESUME,
        userId = userId,
        reason = "Workbench is not suspended",
        instanceId = entity.instanceId,
        instanceName = instanceName,
        extraDetails = mapOf("currentStatus" to entity.status),
      )
      throw IllegalArgumentException("Workbench '$instanceName' is not suspended")
    }

    val templateModel = buildTemplateModel(entity)
    val variant = entity.overlayVariant

    // Recreate K8s resources; rollback on failure.
    var ingressUrl: String? = null
    try {
      k8sOps.renderAndApply("deployment.ftl", templateModel, ResourceType.DEPLOYMENT, entity.namespace, overlayService, variant)
      k8sOps.renderAndApply("service.ftl", templateModel, ResourceType.SERVICE, entity.namespace, overlayService, variant)
      val ingressYaml = k8sOps.renderAndApply("ingress.ftl", templateModel, ResourceType.INGRESS, entity.namespace, overlayService, variant)
      ingressUrl = extractIngressHost(ingressYaml)?.let { "https://$it" }
    } catch (ex: Exception) {
      logger.error("Failed to resume K8s resources for workbench ${entity.instanceId}, rolling back", ex)
      auditLogger.logFailure(
        operation = AuditLogger.Operation.RESUME,
        userId = userId,
        reason = "Failed to resume K8s resources: ${ex.message}",
        instanceId = entity.instanceId,
        instanceName = instanceName,
      )
      // Rollback any partially created resources.
      try {
        k8sOps.deleteComputeByLabel(entity.instanceId.toString(), entity.namespace)
      } catch (rollbackEx: Exception) {
        logger.error("Failed to rollback K8s resources during resume failure", rollbackEx)
      }
      throw ex
    }

    // Only update DB after K8s resources are successfully created.
    val resumedEntity = transactionTemplate.execute {
      val entityToSave = entity.copy(
        status = WorkbenchStatus.RUNNING.name,
        ingressUrl = ingressUrl,
        updatedAt = Instant.now(),
      )
      repository.save(entityToSave)
    }!!

    auditLogger.logSuccess(
      operation = AuditLogger.Operation.RESUME,
      userId = userId,
      instanceId = entity.instanceId,
      instanceName = instanceName,
      details = mapOf("previousStatus" to entity.status),
    )

    return toResponse(resumedEntity)
  }

  /** Re-applies the workbench's resources with the given image and/or resources. */
  @Suppress("TooGenericExceptionCaught")
  fun updateWorkbench(userId: String, instanceName: String, request: WorkbenchUpdateRequest): WorkbenchResponse {
    auditLogger.logInitiated(
      operation = AuditLogger.Operation.UPDATE,
      userId = userId,
      instanceName = instanceName,
    )

    val entity = findEntityOrThrow(userId, instanceName, AuditLogger.Operation.UPDATE)

    // Validate the requested image if one is supplied, then build and re-validate the merged entity.
    val updatedEntity = validateUpdateOrThrow(userId, instanceName, entity, request)

    // Build the change-detail map for the audit log.
    val changes = ChangeTracker.buildChangeDetails(request = request, entity = entity)

    // A suspended workbench has no Deployment, Service or Ingress: applying them would start it
    // again while the record stays SUSPENDED. Store the new settings only; resume applies them.
    if (entity.status == WorkbenchStatus.SUSPENDED.name) {
      return saveSuspendedUpdate(userId, instanceName, entity.instanceId, updatedEntity, changes)
    }

    // Update K8s resources; rollback to old configuration on failure.
    val ingressUrl = applyWorkbenchUpdate(userId, instanceName, entity, updatedEntity)

    // Only save to DB after K8s resources are successfully updated.
    val savedEntity = transactionTemplate.execute {
      repository.save(updatedEntity.copy(ingressUrl = ingressUrl))
    }!!

    auditLogger.logSuccess(
      operation = AuditLogger.Operation.UPDATE,
      userId = userId,
      instanceId = entity.instanceId,
      instanceName = instanceName,
      details = if (changes.isNotEmpty()) mapOf("changes" to changes) else emptyMap(),
    )

    return toResponse(savedEntity)
  }

  /**
   * Validates the update request image and re-validates the merged entity's template values.
   * Throws [IllegalArgumentException] with an audit log entry on failure.
   */
  private fun validateUpdateOrThrow(
    userId: String,
    instanceName: String,
    entity: WorkbenchInstanceEntity,
    request: WorkbenchUpdateRequest,
  ): WorkbenchInstanceEntity {
    // Validate the requested image if one is supplied.
    try {
      request.image?.let { inputValidator.validateRequestedImage(it) }
    } catch (ex: IllegalArgumentException) {
      auditLogger.logFailure(
        operation = AuditLogger.Operation.UPDATE,
        userId = userId,
        reason = "Invalid request: ${ex.message}",
        instanceId = entity.instanceId,
        instanceName = instanceName,
      )
      throw ex
    }

    // Build the updated entity (omitted fields keep their current value).
    val updatedEntity = entity.copy(
      image = request.image ?: entity.image,
      cpuRequest = request.resources?.cpuRequest ?: entity.cpuRequest,
      cpuLimit = request.resources?.cpuLimit ?: entity.cpuLimit,
      memoryRequest = request.resources?.memoryRequest ?: entity.memoryRequest,
      memoryLimit = request.resources?.memoryLimit ?: entity.memoryLimit,
      storageSize = request.resources?.storageSize ?: entity.storageSize,
      storageClassName = request.resources?.storageClassName ?: entity.storageClassName,
      updatedAt = Instant.now(),
    )

    // Re-validate every template value on the merged entity.
    try {
      validateEntityTemplateValues(updatedEntity)
    } catch (ex: IllegalArgumentException) {
      auditLogger.logFailure(
        operation = AuditLogger.Operation.UPDATE,
        userId = userId,
        reason = "Invalid request: ${ex.message}",
        instanceId = entity.instanceId,
        instanceName = instanceName,
      )
      throw ex
    }

    return updatedEntity
  }

  /**
   * Saves a suspended workbench's updated entity without touching Kubernetes and logs the audit event.
   * The settings are applied on the next resume.
   */
  private fun saveSuspendedUpdate(
    userId: String,
    instanceName: String,
    instanceId: UUID,
    updatedEntity: WorkbenchInstanceEntity,
    changes: Map<String, Any>,
  ): WorkbenchResponse {
    val savedSuspendedEntity = transactionTemplate.execute {
      repository.save(updatedEntity)
    }!!
    auditLogger.logSuccess(
      operation = AuditLogger.Operation.UPDATE,
      userId = userId,
      instanceId = instanceId,
      instanceName = instanceName,
      details = mapOf("appliedOnResume" to true) + (if (changes.isNotEmpty()) mapOf("changes" to changes) else emptyMap()),
    )
    return toResponse(savedSuspendedEntity)
  }

  /**
   * Applies the workbench's Deployment, Service and Ingress with the updated entity.
   * On failure, rolls back by reapplying the old entity's manifests, then rethrows.
   * Returns the extracted ingress URL (null when the ingress has no rules).
   */
  @Suppress("TooGenericExceptionCaught")
  private fun applyWorkbenchUpdate(
    userId: String,
    instanceName: String,
    oldEntity: WorkbenchInstanceEntity,
    updatedEntity: WorkbenchInstanceEntity,
  ): String? {
    val templateModel = buildTemplateModel(updatedEntity)
    val variant = updatedEntity.overlayVariant
    var ingressUrl: String? = null
    try {
      k8sOps.renderAndApply("deployment.ftl", templateModel, ResourceType.DEPLOYMENT, updatedEntity.namespace, overlayService, variant)
      k8sOps.renderAndApply("service.ftl", templateModel, ResourceType.SERVICE, updatedEntity.namespace, overlayService, variant)
      val ingressYaml = k8sOps.renderAndApply("ingress.ftl", templateModel, ResourceType.INGRESS, updatedEntity.namespace, overlayService, variant)
      ingressUrl = extractIngressHost(ingressYaml)?.let { "https://$it" }
    } catch (ex: Exception) {
      logger.error("Failed to update K8s resources for workbench ${oldEntity.instanceId}, rolling back", ex)
      auditLogger.logFailure(
        operation = AuditLogger.Operation.UPDATE,
        userId = userId,
        reason = "Failed to update K8s resources: ${ex.message}",
        instanceId = oldEntity.instanceId,
        instanceName = instanceName,
      )
      // Rollback by reapplying old configuration.
      try {
        rollbackToOldManifests(oldEntity)
      } catch (rollbackEx: Exception) {
        logger.error("Failed to rollback K8s resources during update failure", rollbackEx)
      }
      throw ex
    }
    return ingressUrl
  }

  /**
   * Reapplies the old entity's manifests to roll back a failed update.
   */
  private fun rollbackToOldManifests(oldEntity: WorkbenchInstanceEntity) {
    val oldTemplateModel = buildTemplateModel(entity = oldEntity)
    val oldVariant = oldEntity.overlayVariant
    k8sOps.renderAndApply("deployment.ftl", oldTemplateModel, ResourceType.DEPLOYMENT, oldEntity.namespace, overlayService, oldVariant)
    k8sOps.renderAndApply("service.ftl", oldTemplateModel, ResourceType.SERVICE, oldEntity.namespace, overlayService, oldVariant)
    k8sOps.renderAndApply("ingress.ftl", oldTemplateModel, ResourceType.INGRESS, oldEntity.namespace, overlayService, oldVariant)
  }

  /** True only when the workbench is RUNNING and its pod reports a ready replica. */
  fun getWorkbenchLiveness(userId: String, instanceName: String): WorkbenchLivenessResponse {
    val entity = repository.findByUserIdAndInstanceName(userId, instanceName)
      ?: throw WorkbenchNotFoundException("Workbench '$instanceName' not found for user '$userId'")

    if (entity.status != WorkbenchStatus.RUNNING.name) {
      return WorkbenchLivenessResponse(ready = false, status = entity.status)
    }

    val ready = k8sOps.isDeploymentReady(entity.instanceId.toString(), entity.namespace)
    return WorkbenchLivenessResponse(ready = ready, status = entity.status)
  }

  // ── Private helpers ─────────────────────────────────────────────────

  /**
   * Finds the entity or throws [WorkbenchNotFoundException] with an audit log entry.
   */
  private fun findEntityOrThrow(
    userId: String,
    instanceName: String,
    operation: AuditLogger.Operation,
  ): WorkbenchInstanceEntity {
    val entity = repository.findByUserIdAndInstanceName(userId, instanceName)
    if (entity == null) {
      auditLogger.logNotFound(
        operation = operation,
        userId = userId,
        instanceName = instanceName,
      )
      throw WorkbenchNotFoundException("Workbench '$instanceName' not found for user '$userId'")
    }
    return entity
  }

  /**
   * Applies all four K8s resources (PVC, Deployment, Service, Ingress) in order and
   * tracks their IDs for potential rollback. Returns the extracted ingress URL
   * (null when the ingress has no rules).
   */
  private fun applyAllResources(
    templateModel: Map<String, Any?>,
    instanceId: UUID,
    namespace: String,
    variant: String?,
    k8sResourceIds: MutableList<String>,
  ): String? {
    k8sOps.renderAndApply("pvc.ftl", templateModel, ResourceType.PVC, namespace, overlayService, variant)
    k8sResourceIds.add("persistentvolumeclaim/wb-$instanceId-pvc")

    k8sOps.renderAndApply("deployment.ftl", templateModel, ResourceType.DEPLOYMENT, namespace, overlayService, variant)
    k8sResourceIds.add("deployment/wb-$instanceId-deployment")

    k8sOps.renderAndApply("service.ftl", templateModel, ResourceType.SERVICE, namespace, overlayService, variant)
    k8sResourceIds.add("service/wb-$instanceId-svc")

    val ingressYaml = k8sOps.renderAndApply("ingress.ftl", templateModel, ResourceType.INGRESS, namespace, overlayService, variant)
    k8sResourceIds.add("ingress/wb-$instanceId-ingress")
    return extractIngressHost(ingressYaml)?.let { "https://$it" }
  }

  /**
   * Refreshes the workbench status from the live K8s deployment. A SUSPENDED workbench
   * has no Deployment on purpose and is never refreshed.
   */
  private fun refreshStatusFromK8s(entity: WorkbenchInstanceEntity): WorkbenchInstanceEntity {
    // A suspended workbench has no Deployment on purpose; reading it must not turn SUSPENDED into UNKNOWN.
    if (entity.status == WorkbenchStatus.SUSPENDED.name) {
      return entity
    }

    val newStatus = k8sOps.queryDeploymentStatus(entity.instanceId.toString(), entity.namespace)
      ?: return entity // K8s query failed; keep the old status.

    return if (newStatus != entity.status) {
      val updated = entity.copy(status = newStatus, updatedAt = Instant.now())
      repository.save(updated)
      updated
    } else {
      entity
    }
  }

  /**
   * Boundary validation for a create request. Every value that reaches a template is
   * checked here, before any K8s or DB side effect.
   */
  private fun validateCreateRequest(userId: String, request: WorkbenchCreateRequest) {
    inputValidator.validateUserId(userId)
    request.image?.let { inputValidator.validateRequestedImage(it) }
    inputValidator.validateImageSyntax(request.resolvedImage())
    val resources = request.resolvedResources()
    inputValidator.validateResources(
      cpuRequest = resources.cpuRequest,
      cpuLimit = resources.cpuLimit,
      memoryRequest = resources.memoryRequest,
      memoryLimit = resources.memoryLimit,
      storageSize = resources.storageSize,
      storageClassName = resources.storageClassName,
    )
    overlayService.requireKnownVariant(request.variant)
  }

  /**
   * Syntax checks for every entity value interpolated into a template. Runs on every render
   * (create/resume/update/rollback) so a value stored before validation existed can't inject
   * either.
   */
  private fun validateEntityTemplateValues(entity: WorkbenchInstanceEntity) {
    inputValidator.validateUserId(entity.userId)
    inputValidator.validateNamespace(entity.namespace)
    inputValidator.validateImageSyntax(entity.image)
    inputValidator.validateResources(
      cpuRequest = entity.cpuRequest,
      cpuLimit = entity.cpuLimit,
      memoryRequest = entity.memoryRequest,
      memoryLimit = entity.memoryLimit,
      storageSize = entity.storageSize,
      storageClassName = entity.storageClassName,
    )
  }

  /**
   * Builds the FreeMarker template model from the entity, re-validating every value first.
   */
  private fun buildTemplateModel(entity: WorkbenchInstanceEntity): Map<String, Any?> {
    validateEntityTemplateValues(entity)
    return mapOf(
      "instanceId" to entity.instanceId.toString(),
      "namespace" to entity.namespace,
      "userId" to entity.userId,
      "image" to entity.image,
      "imagePullPolicy" to workbenchProperties.imagePullPolicy,
      "cpuRequest" to entity.cpuRequest,
      "cpuLimit" to entity.cpuLimit,
      "memoryRequest" to entity.memoryRequest,
      "memoryLimit" to entity.memoryLimit,
      "storageSize" to entity.storageSize,
      "storageClassName" to (entity.storageClassName ?: ""),
    )
  }

  /**
   * Builds a new entity from a create request, resolving defaults.
   */
  private fun buildEntityFromRequest(userId: String, request: WorkbenchCreateRequest): WorkbenchInstanceEntity {
    val now = Instant.now()
    return WorkbenchInstanceEntity(
      instanceId = UUID.randomUUID(),
      instanceName = request.instanceName,
      namespace = workbenchProperties.namespace,
      userId = userId,
      status = WorkbenchStatus.PENDING.name,
      image = request.resolvedImage(),
      cpuRequest = request.resolvedResources().cpuRequest,
      cpuLimit = request.resolvedResources().cpuLimit,
      memoryRequest = request.resolvedResources().memoryRequest,
      memoryLimit = request.resolvedResources().memoryLimit,
      storageSize = request.resolvedResources().storageSize,
      storageClassName = request.resolvedResources().storageClassName,
      overlayVariant = request.variant,
      createdAt = now,
      updatedAt = now,
    )
  }

  /**
   * Extracts the first Ingress host from a rendered Ingress YAML.
   * Returns null when the Ingress has no rules (base template with `spec: {}`)
   * or when the YAML cannot be parsed.
   */
  @Suppress("TooGenericExceptionCaught", "SwallowedException")
  private fun extractIngressHost(yaml: String): String? = try {
    val tree = ObjectMapper(YAMLFactory()).readTree(yaml)
    tree.at("/spec/rules/0/host").asText().takeIf { it.isNotBlank() }
  } catch (_: Exception) {
    // A parse failure means no extractable host; the caller handles null gracefully.
    // The exception is intentionally not logged: this is a best-effort extraction from
    // already-applied YAML, and a parse failure is expected for templates with no rules.
    null
  }

  /**
   * Maps the entity to the API response model.
   */
  private fun toResponse(entity: WorkbenchInstanceEntity): WorkbenchResponse = WorkbenchResponse(
    instanceId = entity.instanceId,
    instanceName = entity.instanceName,
    namespace = entity.namespace,
    userId = entity.userId,
    status = entity.status,
    image = entity.image,
    resources = ResourceSpec(
      cpuRequest = entity.cpuRequest,
      cpuLimit = entity.cpuLimit,
      memoryRequest = entity.memoryRequest,
      memoryLimit = entity.memoryLimit,
      storageSize = entity.storageSize,
      storageClassName = entity.storageClassName,
    ),
    overlayVariant = entity.overlayVariant,
    serviceEndpoint = "wb-${entity.instanceId}-svc.${entity.namespace}.svc.cluster.local:8080",
    ingressUrl = entity.ingressUrl,
    createdAt = entity.createdAt,
    updatedAt = entity.updatedAt,
  )
}

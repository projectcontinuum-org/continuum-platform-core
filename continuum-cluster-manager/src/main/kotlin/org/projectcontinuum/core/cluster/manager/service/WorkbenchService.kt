package org.projectcontinuum.core.cluster.manager.service

import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import freemarker.template.Configuration
import io.fabric8.kubernetes.api.model.HasMetadata
import io.fabric8.kubernetes.client.KubernetesClient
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
import java.io.StringWriter
import java.time.Instant
import java.util.UUID

@Service
class WorkbenchService(
  private val repository: WorkbenchInstanceRepository,
  private val kubernetesClient: KubernetesClient,
  private val freemarkerConfig: Configuration,
  private val transactionTemplate: TransactionTemplate,
  private val workbenchProperties: WorkbenchProperties,
  private val overlayService: OverlayService,
) {

  private val logger = LoggerFactory.getLogger(WorkbenchService::class.java)
  private val objectMapper = jacksonObjectMapper()
  private val inputValidator = WorkbenchInputValidator(workbenchProperties)

  init {
    // Server-side config that is interpolated into the templates: fail fast on a bad value.
    inputValidator.validateImagePullPolicy(workbenchProperties.imagePullPolicy)
    inputValidator.validateNamespace(workbenchProperties.namespace)
  }

  /**
   * Audit operation types for workbench lifecycle events
   */
  private enum class AuditOperation {
    CREATE,
    DELETE,
    SUSPEND,
    RESUME,
    UPDATE,
    GET_STATUS,
    LIST,
  }

  /**
   * Logs an audit event for workbench operations.
   * Format: AUDIT | operation=X | userId=Y | instanceId=Z | instanceName=W | status=S | details={...}
   */
  private fun logAudit(
    operation: AuditOperation,
    userId: String,
    instanceId: UUID? = null,
    instanceName: String? = null,
    status: String = "SUCCESS",
    details: Map<String, Any?> = emptyMap(),
  ) {
    val detailsJson = if (details.isNotEmpty()) objectMapper.writeValueAsString(details) else "{}"
    logger.info(
      "AUDIT | operation={} | userId={} | instanceId={} | instanceName={} | status={} | details={}",
      operation.name,
      userId,
      instanceId?.toString() ?: "N/A",
      instanceName ?: "N/A",
      status,
      detailsJson,
    )
  }

  fun createWorkbench(userId: String, request: WorkbenchCreateRequest): WorkbenchResponse {
    logger.info("AUDIT | operation=CREATE | userId={} | instanceName={} | status=INITIATED", userId, request.instanceName)

    try {
      validateCreateRequest(userId, request)
    } catch (ex: IllegalArgumentException) {
      logAudit(
        operation = AuditOperation.CREATE,
        userId = userId,
        instanceName = request.instanceName,
        status = "FAILED",
        details = mapOf("reason" to "Invalid request: ${ex.message}"),
      )
      throw ex
    }

    val existing = repository.findByUserIdAndInstanceName(userId, request.instanceName)
    val activeStatuses = setOf(WorkbenchStatus.RUNNING.name, WorkbenchStatus.SUSPENDED.name)
    if (existing != null && existing.status in activeStatuses) {
      logAudit(
        operation = AuditOperation.CREATE,
        userId = userId,
        instanceName = request.instanceName,
        status = "FAILED",
        details = mapOf("reason" to "Workbench already exists"),
      )
      throw WorkbenchAlreadyExistsException("Workbench '${request.instanceName}' already exists for user '$userId'")
    }

    val instanceId = UUID.randomUUID()
    val now = Instant.now()
    val namespace = workbenchProperties.namespace

    val entity = WorkbenchInstanceEntity(
      instanceId = instanceId,
      instanceName = request.instanceName,
      namespace = namespace,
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

    val templateModel = buildTemplateModel(entity)
    val variant = entity.overlayVariant
    val k8sResourceIds = mutableListOf<String>()

    try {
      // First, create all K8s resources
      renderAndApply("pvc.ftl", templateModel, ResourceType.PVC, namespace, variant)
      k8sResourceIds.add("persistentvolumeclaim/wb-$instanceId-pvc")

      renderAndApply("deployment.ftl", templateModel, ResourceType.DEPLOYMENT, namespace, variant)
      k8sResourceIds.add("deployment/wb-$instanceId-deployment")

      renderAndApply("service.ftl", templateModel, ResourceType.SERVICE, namespace, variant)
      k8sResourceIds.add("service/wb-$instanceId-svc")

      val ingressYaml = renderAndApply("ingress.ftl", templateModel, ResourceType.INGRESS, namespace, variant)
      k8sResourceIds.add("ingress/wb-$instanceId-ingress")
      val ingressUrl = extractIngressHost(ingressYaml)?.let { "https://$it" }

      // Only save to DB after all K8s resources are successfully created
      val savedEntity = transactionTemplate.execute {
        val entityToSave = entity.copy(
          status = WorkbenchStatus.RUNNING.name,
          ingressUrl = ingressUrl,
          k8sResources = objectMapper.writeValueAsString(k8sResourceIds),
          updatedAt = Instant.now(),
        )
        repository.save(entityToSave)
      }!!

      logAudit(
        operation = AuditOperation.CREATE,
        userId = userId,
        instanceId = instanceId,
        instanceName = request.instanceName,
        status = "SUCCESS",
        details = mapOf(
          "namespace" to namespace,
          "image" to request.resolvedImage(),
          "cpuRequest" to request.resolvedResources().cpuRequest,
          "memoryRequest" to request.resolvedResources().memoryRequest,
          "storageSize" to request.resolvedResources().storageSize,
          "overlayVariant" to variant,
        ),
      )

      return toResponse(savedEntity)
    } catch (ex: Exception) {
      logger.error("Failed to create K8s resources for workbench $instanceId, rolling back", ex)
      logAudit(
        operation = AuditOperation.CREATE,
        userId = userId,
        instanceId = instanceId,
        instanceName = request.instanceName,
        status = "FAILED",
        details = mapOf("reason" to (ex.message ?: "Unknown error")),
      )
      // Rollback K8s resources that were created
      rollbackK8sResources(k8sResourceIds, namespace)
      throw ex
    }
  }

  fun getWorkbenchStatus(userId: String, instanceName: String): WorkbenchResponse {
    val entity = repository.findByUserIdAndInstanceName(userId, instanceName)
      ?: run {
        logAudit(
          operation = AuditOperation.GET_STATUS,
          userId = userId,
          instanceName = instanceName,
          status = "FAILED",
          details = mapOf("reason" to "Workbench not found"),
        )
        throw WorkbenchNotFoundException("Workbench '$instanceName' not found for user '$userId'")
      }

    val refreshedEntity = refreshStatusFromK8s(entity)

    logAudit(
      operation = AuditOperation.GET_STATUS,
      userId = userId,
      instanceId = entity.instanceId,
      instanceName = instanceName,
      status = "SUCCESS",
      details = mapOf("workbenchStatus" to refreshedEntity.status),
    )

    return toResponse(refreshedEntity)
  }

  /**
   * Decides whether `userId` may access the workbench identified by `forwardedHost`,
   * the `X-Forwarded-Host` value a Traefik `forwardAuth` middleware sets to the
   * original request's Host header. Looks the workbench up by its stored `ingressUrl`
   * (set at create/resume/update time from the rendered Ingress's host) rather than
   * parsing the instance id out of the hostname, so it isn't tied to any particular
   * host-naming convention an overlay might choose.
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

  fun deleteWorkbench(userId: String, instanceName: String) {
    logger.info("AUDIT | operation=DELETE | userId={} | instanceName={} | status=INITIATED", userId, instanceName)

    val entity = repository.findByUserIdAndInstanceName(userId, instanceName)
      ?: run {
        logAudit(
          operation = AuditOperation.DELETE,
          userId = userId,
          instanceName = instanceName,
          status = "FAILED",
          details = mapOf("reason" to "Workbench not found"),
        )
        throw WorkbenchNotFoundException("Workbench '$instanceName' not found for user '$userId'")
      }

    // First, delete K8s resources
    try {
      deleteK8sResourcesByLabel(entity.instanceId.toString(), entity.namespace)
    } catch (ex: Exception) {
      logger.error("Failed to delete K8s resources for workbench ${entity.instanceId}", ex)
      logAudit(
        operation = AuditOperation.DELETE,
        userId = userId,
        instanceId = entity.instanceId,
        instanceName = instanceName,
        status = "FAILED",
        details = mapOf("reason" to "Failed to delete K8s resources: ${ex.message}"),
      )
      throw ex
    }

    // Only update DB after K8s resources are successfully deleted
    transactionTemplate.execute {
      val deletedEntity = entity.copy(
        status = WorkbenchStatus.DELETED.name,
        updatedAt = Instant.now(),
      )
      repository.save(deletedEntity)
    }

    logAudit(
      operation = AuditOperation.DELETE,
      userId = userId,
      instanceId = entity.instanceId,
      instanceName = instanceName,
      status = "SUCCESS",
      details = mapOf("previousStatus" to entity.status),
    )
  }

  @Transactional(readOnly = true)
  fun listWorkbenches(userId: String): List<WorkbenchResponse> {
    val entities = repository.findByUserId(userId)

    logAudit(
      operation = AuditOperation.LIST,
      userId = userId,
      status = "SUCCESS",
      details = mapOf("count" to entities.size),
    )

    return entities.map { toResponse(it) }
  }

  fun suspendWorkbench(userId: String, instanceName: String): WorkbenchResponse {
    logger.info("AUDIT | operation=SUSPEND | userId={} | instanceName={} | status=INITIATED", userId, instanceName)

    val entity = repository.findByUserIdAndInstanceName(userId, instanceName)
      ?: run {
        logAudit(
          operation = AuditOperation.SUSPEND,
          userId = userId,
          instanceName = instanceName,
          status = "FAILED",
          details = mapOf("reason" to "Workbench not found"),
        )
        throw WorkbenchNotFoundException("Workbench '$instanceName' not found for user '$userId'")
      }

    if (entity.status == WorkbenchStatus.SUSPENDED.name) {
      logAudit(
        operation = AuditOperation.SUSPEND,
        userId = userId,
        instanceId = entity.instanceId,
        instanceName = instanceName,
        status = "FAILED",
        details = mapOf("reason" to "Workbench already suspended"),
      )
      throw IllegalArgumentException("Workbench '$instanceName' is already suspended")
    }

    // First, suspend K8s resources (delete deployment, service, and ingress — keep PVC)
    try {
      suspendK8sResources(entity.instanceId.toString(), entity.namespace)
    } catch (ex: Exception) {
      logger.error("Failed to suspend K8s resources for workbench ${entity.instanceId}", ex)
      logAudit(
        operation = AuditOperation.SUSPEND,
        userId = userId,
        instanceId = entity.instanceId,
        instanceName = instanceName,
        status = "FAILED",
        details = mapOf("reason" to "Failed to suspend K8s resources: ${ex.message}"),
      )
      throw ex
    }

    // Only update DB after K8s resources are successfully suspended
    val suspendedEntity = transactionTemplate.execute {
      val entityToSave = entity.copy(
        status = WorkbenchStatus.SUSPENDED.name,
        updatedAt = Instant.now(),
      )
      repository.save(entityToSave)
    }!!

    logAudit(
      operation = AuditOperation.SUSPEND,
      userId = userId,
      instanceId = entity.instanceId,
      instanceName = instanceName,
      status = "SUCCESS",
      details = mapOf("previousStatus" to entity.status),
    )

    return toResponse(suspendedEntity)
  }

  fun resumeWorkbench(userId: String, instanceName: String): WorkbenchResponse {
    logger.info("AUDIT | operation=RESUME | userId={} | instanceName={} | status=INITIATED", userId, instanceName)

    val entity = repository.findByUserIdAndInstanceName(userId, instanceName)
      ?: run {
        logAudit(
          operation = AuditOperation.RESUME,
          userId = userId,
          instanceName = instanceName,
          status = "FAILED",
          details = mapOf("reason" to "Workbench not found"),
        )
        throw WorkbenchNotFoundException("Workbench '$instanceName' not found for user '$userId'")
      }

    if (entity.status != WorkbenchStatus.SUSPENDED.name) {
      logAudit(
        operation = AuditOperation.RESUME,
        userId = userId,
        instanceId = entity.instanceId,
        instanceName = instanceName,
        status = "FAILED",
        details = mapOf("reason" to "Workbench is not suspended", "currentStatus" to entity.status),
      )
      throw IllegalArgumentException("Workbench '$instanceName' is not suspended")
    }

    val templateModel = buildTemplateModel(entity)
    val variant = entity.overlayVariant

    // First, recreate K8s resources
    var ingressUrl: String? = null
    try {
      renderAndApply("deployment.ftl", templateModel, ResourceType.DEPLOYMENT, entity.namespace, variant)
      renderAndApply("service.ftl", templateModel, ResourceType.SERVICE, entity.namespace, variant)
      val ingressYaml = renderAndApply("ingress.ftl", templateModel, ResourceType.INGRESS, entity.namespace, variant)
      ingressUrl = extractIngressHost(ingressYaml)?.let { "https://$it" }
    } catch (ex: Exception) {
      logger.error("Failed to resume K8s resources for workbench ${entity.instanceId}, rolling back", ex)
      logAudit(
        operation = AuditOperation.RESUME,
        userId = userId,
        instanceId = entity.instanceId,
        instanceName = instanceName,
        status = "FAILED",
        details = mapOf("reason" to "Failed to resume K8s resources: ${ex.message}"),
      )
      // Rollback any partially created resources
      try {
        suspendK8sResources(entity.instanceId.toString(), entity.namespace)
      } catch (rollbackEx: Exception) {
        logger.error("Failed to rollback K8s resources during resume failure", rollbackEx)
      }
      throw ex
    }

    // Only update DB after K8s resources are successfully created
    val resumedEntity = transactionTemplate.execute {
      val entityToSave = entity.copy(
        status = WorkbenchStatus.RUNNING.name,
        ingressUrl = ingressUrl,
        updatedAt = Instant.now(),
      )
      repository.save(entityToSave)
    }!!

    logAudit(
      operation = AuditOperation.RESUME,
      userId = userId,
      instanceId = entity.instanceId,
      instanceName = instanceName,
      status = "SUCCESS",
      details = mapOf("previousStatus" to entity.status),
    )

    return toResponse(resumedEntity)
  }

  fun updateWorkbench(userId: String, instanceName: String, request: WorkbenchUpdateRequest): WorkbenchResponse {
    logger.info("AUDIT | operation=UPDATE | userId={} | instanceName={} | status=INITIATED", userId, instanceName)

    val entity = repository.findByUserIdAndInstanceName(userId, instanceName)
      ?: run {
        logAudit(
          operation = AuditOperation.UPDATE,
          userId = userId,
          instanceName = instanceName,
          status = "FAILED",
          details = mapOf("reason" to "Workbench not found"),
        )
        throw WorkbenchNotFoundException("Workbench '$instanceName' not found for user '$userId'")
      }

    try {
      request.image?.let { inputValidator.validateRequestedImage(it) }
    } catch (ex: IllegalArgumentException) {
      logAudit(
        operation = AuditOperation.UPDATE,
        userId = userId,
        instanceId = entity.instanceId,
        instanceName = instanceName,
        status = "FAILED",
        details = mapOf("reason" to "Invalid request: ${ex.message}"),
      )
      throw ex
    }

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

    try {
      validateEntityTemplateValues(updatedEntity)
    } catch (ex: IllegalArgumentException) {
      logAudit(
        operation = AuditOperation.UPDATE,
        userId = userId,
        instanceId = entity.instanceId,
        instanceName = instanceName,
        status = "FAILED",
        details = mapOf("reason" to "Invalid request: ${ex.message}"),
      )
      throw ex
    }

    // Build change details for audit
    val changes = buildMap<String, Any> {
      request.image?.let { if (it != entity.image) put("image", mapOf("from" to entity.image, "to" to it)) }
      request.resources?.cpuRequest?.let { if (it != entity.cpuRequest) put("cpuRequest", mapOf("from" to entity.cpuRequest, "to" to it)) }
      request.resources?.cpuLimit?.let { if (it != entity.cpuLimit) put("cpuLimit", mapOf("from" to entity.cpuLimit, "to" to it)) }
      request.resources?.memoryRequest?.let { if (it != entity.memoryRequest) put("memoryRequest", mapOf("from" to entity.memoryRequest, "to" to it)) }
      request.resources?.memoryLimit?.let { if (it != entity.memoryLimit) put("memoryLimit", mapOf("from" to entity.memoryLimit, "to" to it)) }
      request.resources?.storageSize?.let { if (it != entity.storageSize) put("storageSize", mapOf("from" to entity.storageSize, "to" to it)) }
    }

    // A suspended workbench has no Deployment, Service or Ingress: applying them would start it again while the record
    // stays SUSPENDED. Store the new settings only; resume applies them.
    if (entity.status == WorkbenchStatus.SUSPENDED.name) {
      val savedSuspendedEntity = transactionTemplate.execute {
        repository.save(updatedEntity)
      }!!
      logAudit(
        operation = AuditOperation.UPDATE,
        userId = userId,
        instanceId = entity.instanceId,
        instanceName = instanceName,
        status = "SUCCESS",
        details = mapOf("appliedOnResume" to true) + (if (changes.isNotEmpty()) mapOf("changes" to changes) else emptyMap()),
      )
      return toResponse(savedSuspendedEntity)
    }

    val templateModel = buildTemplateModel(updatedEntity)
    val variant = updatedEntity.overlayVariant

    // First, update K8s resources
    var ingressUrl: String? = null
    try {
      renderAndApply("deployment.ftl", templateModel, ResourceType.DEPLOYMENT, updatedEntity.namespace, variant)
      renderAndApply("service.ftl", templateModel, ResourceType.SERVICE, updatedEntity.namespace, variant)
      val ingressYaml = renderAndApply("ingress.ftl", templateModel, ResourceType.INGRESS, updatedEntity.namespace, variant)
      ingressUrl = extractIngressHost(ingressYaml)?.let { "https://$it" }
    } catch (ex: Exception) {
      logger.error("Failed to update K8s resources for workbench ${entity.instanceId}, rolling back", ex)
      logAudit(
        operation = AuditOperation.UPDATE,
        userId = userId,
        instanceId = entity.instanceId,
        instanceName = instanceName,
        status = "FAILED",
        details = mapOf("reason" to "Failed to update K8s resources: ${ex.message}"),
      )
      // Rollback by reapplying old configuration
      try {
        val oldTemplateModel = buildTemplateModel(entity)
        val oldVariant = entity.overlayVariant
        renderAndApply("deployment.ftl", oldTemplateModel, ResourceType.DEPLOYMENT, entity.namespace, oldVariant)
        renderAndApply("service.ftl", oldTemplateModel, ResourceType.SERVICE, entity.namespace, oldVariant)
        renderAndApply("ingress.ftl", oldTemplateModel, ResourceType.INGRESS, entity.namespace, oldVariant)
      } catch (rollbackEx: Exception) {
        logger.error("Failed to rollback K8s resources during update failure", rollbackEx)
      }
      throw ex
    }

    // Only save to DB after K8s resources are successfully updated
    val savedEntity = transactionTemplate.execute {
      repository.save(updatedEntity.copy(ingressUrl = ingressUrl))
    }!!

    logAudit(
      operation = AuditOperation.UPDATE,
      userId = userId,
      instanceId = entity.instanceId,
      instanceName = instanceName,
      status = "SUCCESS",
      details = if (changes.isNotEmpty()) mapOf("changes" to changes) else emptyMap(),
    )

    return toResponse(savedEntity)
  }

  fun getWorkbenchLiveness(userId: String, instanceName: String): WorkbenchLivenessResponse {
    val entity = repository.findByUserIdAndInstanceName(userId, instanceName)
      ?: throw WorkbenchNotFoundException("Workbench '$instanceName' not found for user '$userId'")

    if (entity.status != WorkbenchStatus.RUNNING.name) {
      return WorkbenchLivenessResponse(ready = false, status = entity.status)
    }

    val ready = isDeploymentReady(entity.instanceId.toString(), entity.namespace)
    return WorkbenchLivenessResponse(ready = ready, status = entity.status)
  }

  /**
   * True when the workbench's K8s Deployment reports at least one ready replica.
   * Shared by refreshStatusFromK8s() and getWorkbenchLiveness() to avoid duplicating
   * the Fabric8 lookup.
   */
  private fun isDeploymentReady(instanceId: String, namespace: String): Boolean = try {
    val deployment = kubernetesClient.apps().deployments()
      .inNamespace(namespace)
      .withName("wb-$instanceId-deployment")
      .get()
    (deployment?.status?.readyReplicas ?: 0) > 0
  } catch (ex: Exception) {
    logger.warn("Could not query deployment readiness for workbench $instanceId", ex)
    false
  }

  private fun refreshStatusFromK8s(entity: WorkbenchInstanceEntity): WorkbenchInstanceEntity {
    // A suspended workbench has no Deployment on purpose; reading it must not turn SUSPENDED into UNKNOWN, after
    // which it could no longer be resumed.
    if (entity.status == WorkbenchStatus.SUSPENDED.name) {
      return entity
    }
    return try {
      val deployment = kubernetesClient.apps().deployments()
        .inNamespace(entity.namespace)
        .withName("wb-${entity.instanceId}-deployment")
        .get()

      val newStatus = if (deployment == null) {
        WorkbenchStatus.UNKNOWN.name
      } else {
        val readyReplicas = deployment.status?.readyReplicas ?: 0
        if (readyReplicas > 0) WorkbenchStatus.RUNNING.name else WorkbenchStatus.PENDING.name
      }

      if (newStatus != entity.status) {
        val updated = entity.copy(status = newStatus, updatedAt = Instant.now())
        repository.save(updated)
        updated
      } else {
        entity
      }
    } catch (ex: Exception) {
      logger.warn("Could not refresh K8s status for workbench ${entity.instanceId}", ex)
      entity
    }
  }

  private fun rollbackK8sResources(resourceIds: List<String>, namespace: String) {
    for (resourceId in resourceIds.reversed()) {
      try {
        val parts = resourceId.split("/")
        if (parts.size != 2) continue
        val (kind, name) = parts
        when (kind) {
          "persistentvolumeclaim" -> kubernetesClient.persistentVolumeClaims()
            .inNamespace(namespace).withName(name).delete()

          "deployment" -> kubernetesClient.apps().deployments()
            .inNamespace(namespace).withName(name).delete()

          "service" -> kubernetesClient.services()
            .inNamespace(namespace).withName(name).delete()

          "ingress" -> kubernetesClient.network().v1().ingresses()
            .inNamespace(namespace).withName(name).delete()
        }
        logger.info("Rolled back K8s resource: $resourceId")
      } catch (ex: Exception) {
        logger.warn("Failed to rollback K8s resource: $resourceId", ex)
      }
    }
  }

  private fun deleteK8sResourcesByLabel(instanceId: String, namespace: String) {
    val labels = mapOf(
      "instance-id" to instanceId,
      "app" to "continuum-workbench",
      "managed-by" to "continuum-cluster-manager",
    )

    kubernetesClient.apps().deployments()
      .inNamespace(namespace).withLabels(labels).delete()
    kubernetesClient.services()
      .inNamespace(namespace).withLabels(labels).delete()
    kubernetesClient.persistentVolumeClaims()
      .inNamespace(namespace).withLabels(labels).delete()
    kubernetesClient.network().v1().ingresses()
      .inNamespace(namespace).withLabels(labels).delete()
  }

  private fun suspendK8sResources(instanceId: String, namespace: String) {
    val labels = mapOf(
      "instance-id" to instanceId,
      "app" to "continuum-workbench",
      "managed-by" to "continuum-cluster-manager",
    )

    kubernetesClient.apps().deployments()
      .inNamespace(namespace).withLabels(labels).delete()
    kubernetesClient.services()
      .inNamespace(namespace).withLabels(labels).delete()
    kubernetesClient.network().v1().ingresses()
      .inNamespace(namespace).withLabels(labels).delete()
  }

  private fun renderTemplate(templateName: String, model: Map<String, Any?>): String {
    val template = freemarkerConfig.getTemplate(templateName)
    val writer = StringWriter()
    template.process(model, writer)
    return writer.toString()
  }

  /**
   * Parses the final (template + overlay) YAML and applies it — but only after
   * [verifyRenderedResources] has confirmed it is exactly the one resource this template
   * is meant to produce. Anything else (an injected extra document, a changed kind/name/
   * namespace) is refused and nothing from this YAML is sent to Kubernetes.
   */
  @Suppress("DEPRECATION")
  private fun applyYaml(yaml: String, resourceType: ResourceType, instanceId: String, namespace: String) {
    val resources: List<HasMetadata> = kubernetesClient.load(yaml.byteInputStream()).items()
    verifyRenderedResources(resources, resourceType, instanceId, namespace)
    for (resource in resources) {
      kubernetesClient.resource(resource)
        .inNamespace(namespace)
        .createOrReplace()
    }
  }

  private fun verifyRenderedResources(
    resources: List<HasMetadata>,
    resourceType: ResourceType,
    instanceId: String,
    namespace: String,
  ) {
    val expectedName = resourceType.expectedName(instanceId)
    fun reject(reason: String): Nothing {
      logger.error(
        "Refusing to apply rendered {} manifest for workbench {}: {}",
        resourceType.name,
        instanceId,
        reason,
      )
      throw IllegalStateException("Rendered ${resourceType.kind} manifest for workbench $instanceId failed verification: $reason")
    }

    if (resources.size != 1) {
      reject("expected exactly 1 resource, got ${resources.size} (${resources.joinToString { "${it.kind}/${it.metadata?.name}" }})")
    }
    val resource = resources.single()
    if (resource.apiVersion != resourceType.apiVersion || resource.kind != resourceType.kind) {
      reject("expected ${resourceType.apiVersion}/${resourceType.kind}, got ${resource.apiVersion}/${resource.kind}")
    }
    val metadata = resource.metadata ?: reject("missing metadata")
    if (metadata.name != expectedName) {
      reject("expected name '$expectedName', got '${metadata.name}'")
    }
    if (metadata.namespace != namespace) {
      reject("expected namespace '$namespace', got '${metadata.namespace}'")
    }
    val labels = metadata.labels.orEmpty()
    if (labels["instance-id"] != instanceId ||
      labels["app"] != "continuum-workbench" ||
      labels["managed-by"] != "continuum-cluster-manager"
    ) {
      reject("lifecycle labels (instance-id/app/managed-by) do not match")
    }
  }

  /**
   * Renders a FreeMarker template, applies any configured overlay for the
   * given variant, sends the resulting YAML to Kubernetes, and returns
   * the merged YAML for post-processing (e.g. extracting ingress host).
   */
  private fun renderAndApply(
    templateName: String,
    model: Map<String, Any?>,
    resourceType: ResourceType,
    namespace: String,
    variant: String? = null,
  ): String {
    val yaml = renderTemplate(templateName, model)
    val mergedYaml = overlayService.applyOverlay(yaml, resourceType, model, variant)
    applyYaml(mergedYaml, resourceType, model["instanceId"] as String, namespace)
    return mergedYaml
  }

  /**
   * Boundary validation for a create request. Every value that reaches a template is
   * checked here, before any K8s or DB side effect. `instanceId` (server-generated UUID),
   * `namespace` and `imagePullPolicy` (server config, checked in `init`) are not caller-controlled.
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
   * either. The image allow-list is only enforced on caller-supplied images (create/update)
   * so existing workbenches keep resuming if the allow-list is tightened later.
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
   * Extracts the first Ingress host from a rendered Ingress YAML.
   * Returns null when the Ingress has no rules (base template with `spec: {}`).
   */
  private fun extractIngressHost(yaml: String): String? = try {
    val tree = com.fasterxml.jackson.databind.ObjectMapper(YAMLFactory()).readTree(yaml)
    tree.at("/spec/rules/0/host").asText().takeIf { it.isNotBlank() }
  } catch (_: Exception) {
    null
  }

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

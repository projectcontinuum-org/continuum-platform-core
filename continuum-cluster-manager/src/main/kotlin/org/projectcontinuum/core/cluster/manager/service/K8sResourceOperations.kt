package org.projectcontinuum.core.cluster.manager.service

import freemarker.template.Configuration
import io.fabric8.kubernetes.api.model.HasMetadata
import io.fabric8.kubernetes.client.KubernetesClient
import org.projectcontinuum.core.cluster.manager.model.WorkbenchStatus
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.io.StringWriter

/**
 * Low-level Kubernetes resource operations used by [WorkbenchService] to create,
 * delete, suspend and verify workbench resources (PVC, Deployment, Service, Ingress).
 *
 * Extracted from [WorkbenchService] so the service class focuses on lifecycle orchestration
 * (validation, DB state, audit) while this collaborator owns the Fabric8 client calls
 * and the FreeMarker rendering.
 *
 * The rendered-manifest verification ([verifyRenderedResources]) is the second layer of
 * defence against template injection: after the FreeMarker template and overlay are merged,
 * the resulting YAML must contain exactly one resource of the expected kind, name, namespace
 * and labels before anything is sent to Kubernetes. Anything else throws and nothing is applied.
 *
 * @param kubernetesClient the Fabric8 Kubernetes client for cluster operations
 * @param freemarkerConfig the FreeMarker template configuration for rendering manifest templates
 */
@Suppress("LargeClass")
@Component
class K8sResourceOperations(
  private val kubernetesClient: KubernetesClient,
  private val freemarkerConfig: Configuration,
) {
  private val logger = LoggerFactory.getLogger(K8sResourceOperations::class.java)

  /**
   * Parses the final (template + overlay) YAML and applies it — but only after
   * [verifyRenderedResources] has confirmed it is exactly the one resource this template
   * is meant to produce. Anything else (an injected extra document, a changed kind/name/
   * namespace) is refused and nothing from this YAML is sent to Kubernetes.
   *
   * @param yaml the merged YAML string to apply
   * @param resourceType the expected resource type for verification
   * @param instanceId the workbench instance ID (for the expected resource name)
   * @param namespace the target Kubernetes namespace
   */
  @Suppress("DEPRECATION")
  fun applyYaml(yaml: String, resourceType: ResourceType, instanceId: String, namespace: String) {
    val resources: List<HasMetadata> = kubernetesClient.load(yaml.byteInputStream()).items()
    verifyRenderedResources(resources, resourceType, instanceId, namespace)
    for (resource in resources) {
      kubernetesClient.resource(resource)
        .inNamespace(namespace)
        .createOrReplace()
    }
  }

  /**
   * Renders a FreeMarker template, applies any configured overlay for the
   * given variant, sends the resulting YAML to Kubernetes, and returns
   * the merged YAML for post-processing (e.g. extracting ingress host).
   *
   * @param templateName the FreeMarker template file name (e.g. "deployment.ftl")
   * @param model the template variables (instanceId, namespace, userId, image, resources, etc.)
   * @param resourceType the expected K8s resource type for manifest verification
   * @param namespace the target Kubernetes namespace
   * @param overlayService the overlay service for applying variant overlays
   * @param variant the optional overlay variant name; null means no overlay
   * @return the merged YAML string (template + overlay)
   */
  @Suppress("LongParameterList")
  fun renderAndApply(
    templateName: String,
    model: Map<String, Any?>,
    resourceType: ResourceType,
    namespace: String,
    overlayService: OverlayService,
    variant: String? = null,
  ): String {
    val instanceId = model["instanceId"] as String
    val yaml = renderTemplate(templateName, model)
    val mergedYaml = overlayService.applyOverlay(yaml, resourceType, model, variant)
    applyYaml(mergedYaml, resourceType, instanceId, namespace)
    return mergedYaml
  }

  /**
   * True when the workbench's K8s Deployment reports at least one ready replica.
   * Used by status refresh and liveness checks to avoid duplicating the Fabric8 lookup.
   */
  @Suppress("TooGenericExceptionCaught")
  fun isDeploymentReady(instanceId: String, namespace: String): Boolean = try {
    val deployment = kubernetesClient.apps().deployments()
      .inNamespace(namespace)
      .withName("wb-$instanceId-deployment")
      .get()
    (deployment?.status?.readyReplicas ?: 0) > 0
  } catch (ex: Exception) {
    // A Fabric8 or network failure is non-fatal here: report not-ready rather than propagating.
    logger.warn("Could not query deployment readiness for workbench $instanceId", ex)
    false
  }

  /**
   * Queries the live deployment and derives the workbench status:
   * RUNNING (at least one ready replica), PENDING (zero ready replicas),
   * UNKNOWN (deployment missing). Returns null when the query itself fails
   * so the caller can decide whether to keep the old status.
   */
  @Suppress("TooGenericExceptionCaught")
  fun queryDeploymentStatus(instanceId: String, namespace: String): String? = try {
    val deployment = kubernetesClient.apps().deployments()
      .inNamespace(namespace)
      .withName("wb-$instanceId-deployment")
      .get()

    if (deployment == null) {
      WorkbenchStatus.UNKNOWN.name
    } else {
      val readyReplicas = deployment.status?.readyReplicas ?: 0
      if (readyReplicas > 0) WorkbenchStatus.RUNNING.name else WorkbenchStatus.PENDING.name
    }
  } catch (ex: Exception) {
    // A Fabric8 or network failure is non-fatal: return null so the caller keeps the old status.
    logger.warn("Could not refresh K8s status for workbench $instanceId", ex)
    null
  }

  /**
   * Deletes all workbench resources (Deployment, Service, Ingress, PVC) by label.
   * Used when deleting a workbench entirely.
   */
  fun deleteAllByLabel(instanceId: String, namespace: String) {
    val labels = workbenchLabels(instanceId)
    kubernetesClient.apps().deployments()
      .inNamespace(namespace).withLabels(labels).delete()
    kubernetesClient.services()
      .inNamespace(namespace).withLabels(labels).delete()
    kubernetesClient.persistentVolumeClaims()
      .inNamespace(namespace).withLabels(labels).delete()
    kubernetesClient.network().v1().ingresses()
      .inNamespace(namespace).withLabels(labels).delete()
  }

  /**
   * Deletes the workbench's compute resources (Deployment, Service, Ingress) by label,
   * keeping the PVC so the user's files persist. Used when suspending a workbench.
   */
  fun deleteComputeByLabel(instanceId: String, namespace: String) {
    val labels = workbenchLabels(instanceId)
    kubernetesClient.apps().deployments()
      .inNamespace(namespace).withLabels(labels).delete()
    kubernetesClient.services()
      .inNamespace(namespace).withLabels(labels).delete()
    kubernetesClient.network().v1().ingresses()
      .inNamespace(namespace).withLabels(labels).delete()
  }

  /**
   * Rolls back K8s resources that were already created, deleting them in reverse order.
   * Used when a multi-resource create fails partway through.
   */
  @Suppress("TooGenericExceptionCaught")
  fun rollbackResources(resourceIds: List<String>, namespace: String) {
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
        // A rollback failure must not prevent the remaining resources from being cleaned up.
        logger.warn("Failed to rollback K8s resource: $resourceId", ex)
      }
    }
  }

  /**
   * Renders a FreeMarker template with the given model and returns the YAML string.
   */
  private fun renderTemplate(templateName: String, model: Map<String, Any?>): String {
    val template = freemarkerConfig.getTemplate(templateName)
    val writer = StringWriter()
    template.process(model, writer)
    return writer.toString()
  }

  /**
   * The standard labels every workbench resource carries, used for bulk operations by label.
   */
  private fun workbenchLabels(instanceId: String): Map<String, String> = mapOf(
    "instance-id" to instanceId,
    "app" to "continuum-workbench",
    "managed-by" to "continuum-cluster-manager",
  )

  /**
   * Verifies the rendered resources list contains exactly one resource of the expected
   * type, name, namespace and lifecycle labels. Throws on any mismatch, preventing
   * a tampered template or overlay from injecting unexpected resources.
   *
   * Uses `check()` for the invariant violations per Kotlin best practice (the condition
   * is a programming error, not a user input error).
   */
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
      // error() returns Nothing, satisfying the function's return type.
      error("Rendered ${resourceType.kind} manifest for workbench $instanceId failed verification: $reason")
    }

    // Exactly one resource: no injected extra documents.
    if (resources.size != 1) {
      reject("expected exactly 1 resource, got ${resources.size} (${resources.joinToString { "${it.kind}/${it.metadata?.name}" }})")
    }
    val resource = resources.single()

    // The kind and apiVersion must match what the template is supposed to produce.
    if (resource.apiVersion != resourceType.apiVersion || resource.kind != resourceType.kind) {
      reject("expected ${resourceType.apiVersion}/${resourceType.kind}, got ${resource.apiVersion}/${resource.kind}")
    }

    // The name must be the expected wb-{instanceId}-{suffix}.
    val metadata = resource.metadata ?: reject("missing metadata")
    if (metadata.name != expectedName) {
      reject("expected name '$expectedName', got '${metadata.name}'")
    }

    // The namespace must match the configured workbench namespace.
    if (metadata.namespace != namespace) {
      reject("expected namespace '$namespace', got '${metadata.namespace}'")
    }

    // The lifecycle labels must be present and match (an overlay may not change them).
    val labels = metadata.labels.orEmpty()
    if (labels["instance-id"] != instanceId ||
      labels["app"] != "continuum-workbench" ||
      labels["managed-by"] != "continuum-cluster-manager"
    ) {
      reject("lifecycle labels (instance-id/app/managed-by) do not match")
    }
  }
}

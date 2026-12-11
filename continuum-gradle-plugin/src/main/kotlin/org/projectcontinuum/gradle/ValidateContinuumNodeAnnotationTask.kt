package org.projectcontinuum.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.net.URLClassLoader

/**
 * Gradle task that validates all classes implementing ContinuumNodeModel
 * are annotated with @ContinuumNode. Runs after compilation to provide
 * a clear build-time error when the annotation is missing.
 *
 * The task produces no output files, so there is nothing to cache or restore; caching is disabled explicitly
 * (Gradle 9 requires every task type to state its caching intent).
 */
@DisableCachingByDefault(because = "Produces no outputs, it only validates compiled classes")
abstract class ValidateContinuumNodeAnnotationTask : DefaultTask() {

  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val classesDir: DirectoryProperty

  @get:Classpath
  abstract val compilationClasspath: ConfigurableFileCollection

  init {
    group = "verification"
    description = "Validates that all ContinuumNodeModel implementations are annotated with @ContinuumNode"
  }

  /**
   * Entry point for the validation task.
   *
   * Scans compiled `.class` files in the output directory, loads each one, and checks that every
   * concrete implementation of `ContinuumNodeModel` carries the `@ContinuumNode` annotation. If
   * any are missing, the build fails with a message listing the offending classes.
   */
  @TaskAction
  fun validate() {
    val classesDirFile = classesDir.get().asFile
    // Nothing to validate if compilation produced no output directory yet.
    if (!classesDirFile.exists()) return

    // Build a classloader spanning compiled classes plus their dependencies, then load the
    // interface and annotation that the scan relies on. If either is absent from the classpath
    // the scan is a no-op rather than a failure: the feature may not depend on continuum-commons.
    val classLoader = createClassLoader(classesDirFile)
    val nodeModelInterface = loadRequiredClass(
      classLoader = classLoader,
      className = "org.projectcontinuum.core.commons.node.ContinuumNodeModel",
      skipMessage = "ContinuumNodeModel not found on classpath, skipping validation",
    ) ?: return
    val nodeAnnotation = loadRequiredClass(
      classLoader = classLoader,
      className = "org.projectcontinuum.core.commons.annotation.ContinuumNode",
      skipMessage = "@ContinuumNode annotation not found on classpath, skipping validation",
    ) ?: return

    // Walk every compiled class and collect those that implement the interface without the annotation.
    val violations = findViolations(
      classesDirFile = classesDirFile,
      classLoader = classLoader,
      nodeModelInterface = nodeModelInterface,
      nodeAnnotation = nodeAnnotation,
    )

    if (violations.isNotEmpty()) {
      throw GradleException(NodeValidationMessageBuilder.build(violations))
    }

    if (logger.isInfoEnabled) {
      logger.info("Continuum node annotation validation passed")
    }
  }

  /**
   * Creates a [URLClassLoader] whose search path covers the compiled classes directory and every
   * entry on the compilation classpath, so reflectively loaded classes can resolve their dependencies.
   */
  private fun createClassLoader(classesDirFile: File): URLClassLoader {
    // Combine the classes directory with all classpath entries that actually exist on disk.
    val urls = (listOf(classesDirFile) + compilationClasspath.files)
      .filter { it.exists() }
      .map { it.toURI().toURL() }
      .toTypedArray()

    // URLClassLoader is a Java API; its constructor parameters are not named-capable in Kotlin.
    return URLClassLoader(urls, this::class.java.classLoader)
  }

  /**
   * Loads a class by fully-qualified name from the given classloader.
   *
   * Returns `null` and logs `skipMessage` at info level when the class is absent, signalling that
   * the validation scan should be skipped because the feature does not carry the dependency. The
   * [ClassNotFoundException] is logged (not swallowed) so the reason is visible in build output.
   */
  private fun loadRequiredClass(classLoader: ClassLoader, className: String, skipMessage: String): Class<*>? = try {
    classLoader.loadClass(className)
  } catch (e: ClassNotFoundException) {
    // The dependency that declares this class is not on the project's classpath, so there is
    // nothing to validate. Log the exception detail alongside the skip message so the cause is
    // visible rather than silently dropped.
    logger.info("$skipMessage (cause: ${e.message})")
    null
  }

  /**
   * Walks the compiled-classes directory and returns the fully-qualified names of concrete
   * `ContinuumNodeModel` implementations that are missing the `@ContinuumNode` annotation.
   *
   * Inner and anonymous classes (names containing `$`), abstract classes, and interfaces are
   * skipped: only concrete top-level or nested-named classes can be valid node implementations.
   */
  private fun findViolations(
    classesDirFile: File,
    classLoader: ClassLoader,
    nodeModelInterface: Class<*>,
    nodeAnnotation: Class<*>,
  ): List<String> {
    val violations = mutableListOf<String>()

    classesDirFile.walkTopDown()
      .filter { it.isFile && it.extension == "class" }
      .forEach { classFile ->
        val relativePath = classFile.relativeTo(classesDirFile).path
        val className = relativePath
          .removeSuffix(".class")
          .replace(File.separatorChar, '.')

        // Skip inner classes and anonymous classes — only named top-level or nested classes
        // are candidates for node implementations.
        if (className.contains('$')) return@forEach

        // Skip any class that cannot be loaded or is not a concrete node implementation.
        if (!isConcreteNodeImplementation(classLoader = classLoader, className = className, nodeModelInterface = nodeModelInterface)) {
          return@forEach
        }

        // Check whether the loaded class carries the @ContinuumNode annotation.
        if (!hasContinuumNodeAnnotation(classLoader = classLoader, className = className, nodeAnnotation = nodeAnnotation)) {
          violations.add(className)
        }
      }

    return violations
  }

  /**
   * Returns `true` when the class at `className` is a concrete (non-abstract, non-interface)
   * implementation of `nodeModelInterface` and can be loaded from `classLoader`.
   *
   * A class that fails to load — typically because a dependency is missing at validation time —
   * is treated as a non-match so it is silently skipped rather than causing a build failure.
   */
  private fun isConcreteNodeImplementation(
    classLoader: ClassLoader,
    className: String,
    nodeModelInterface: Class<*>,
  ): Boolean {
    return try {
      val clazz = classLoader.loadClass(className)

      // Exclude abstract classes and interfaces — only concrete classes can be instantiated nodes.
      if (java.lang.reflect.Modifier.isAbstract(clazz.modifiers)) return false
      if (clazz.isInterface) return false

      nodeModelInterface.isAssignableFrom(clazz)
    } catch (e: LinkageError) {
      // A linkage error (NoClassDefFoundError, UnsatisfiedLinkError, etc.) means a transitive
      // dependency is unavailable during validation; skip this class rather than failing the build.
      logger.debug("Could not load class $className: ${e.message}")
      false
    } catch (e: ClassNotFoundException) {
      // The class disappeared between walking the directory and loading it; skip it safely.
      logger.debug("Could not load class $className: ${e.message}")
      false
    }
  }

  /**
   * Returns `true` when the class at `className` carries an annotation whose Java name matches
   * that of `nodeAnnotation`. The comparison is by name rather than by identity because the
   * annotation is loaded from the project's classloader, not the plugin's.
   */
  private fun hasContinuumNodeAnnotation(
    classLoader: ClassLoader,
    className: String,
    nodeAnnotation: Class<*>,
  ): Boolean = try {
    val clazz = classLoader.loadClass(className)
    clazz.annotations.any { it.annotationClass.java.name == nodeAnnotation.name }
  } catch (e: LinkageError) {
    logger.debug("Could not inspect annotations of class $className: ${e.message}")
    false
  } catch (e: ClassNotFoundException) {
    logger.debug("Could not inspect annotations of class $className: ${e.message}")
    false
  }
}

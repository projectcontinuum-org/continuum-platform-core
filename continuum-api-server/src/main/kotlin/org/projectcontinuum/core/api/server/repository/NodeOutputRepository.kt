package org.projectcontinuum.core.api.server.repository

import org.duckdb.DuckDBArray
import org.duckdb.DuckDBConnection
import org.duckdb.DuckDBResultSet
import org.duckdb.DuckDBStruct
import org.projectcontinuum.core.api.server.exception.InvalidRequestException
import org.projectcontinuum.core.api.server.exception.ResourceNotFoundException
import org.projectcontinuum.core.api.server.model.CellDto
import org.projectcontinuum.core.api.server.model.Page
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Repository
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.S3Exception
import software.amazon.awssdk.transfer.s3.S3TransferManager
import software.amazon.awssdk.transfer.s3.model.DownloadFileRequest
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletionException

@Repository
// LargeClass: S3/Parquet I/O plus DuckDB query logic; splitting would scatter a cohesive data-access concern.
@Suppress("LargeClass")
class NodeOutputRepository(
  private val duckDBConnection: DuckDBConnection,
  private val s3TransferManager: S3TransferManager,
  @param:Value("\${continuum.core.api-server.storage.bucket-name}")
  val s3BucketName: String,
  @param:Value("\${continuum.core.api-server.storage.bucket-base-path}")
  val s3BucketBasePath: String,
  @param:Value("\${continuum.core.api-server.dataFileExtension:parquet}")
  val dataFileExtension: String,
  @param:Value("\${continuum.core.api-server.cache-directory-base-path}")
  val cacheDirectoryBasePath: String,
) {

  companion object {
    private val logger = LoggerFactory.getLogger(NodeOutputRepository::class.java)

    /** Largest page a client may request; larger values are rejected with 400. */
    const val MAX_PAGE_SIZE = 1000

    private const val COUNT_SQL = "SELECT COUNT(*) AS total FROM read_parquet(?)"
    private const val PAGE_SQL = "SELECT * FROM read_parquet(?) LIMIT ? OFFSET ?"

    /** True when the download failed because the object does not exist (S3 `NoSuchKey` or a plain 404). */
    fun isMissingObject(failure: Throwable): Boolean = generateSequence(failure) { it.cause }.any { cause ->
      cause is NoSuchKeyException || (cause is S3Exception && cause.statusCode() == 404)
    }

    fun validatePaging(page: Int, pageSize: Int) {
      if (page < 0) {
        throw InvalidRequestException("Invalid page: must be >= 0")
      }
      if (pageSize !in 1..MAX_PAGE_SIZE) {
        throw InvalidRequestException("Invalid pageSize: must be between 1 and $MAX_PAGE_SIZE")
      }
    }
  }

  /**
   * Reads one page of the output of node [nodeId], port [outputId], of the run with workflow id [workflowId].
   * Outputs are stored under the workflow id, the same id `POST /api/v1/workflow` returns:
   * `<workflowId>/<nodeId>/<executionFolder>/output.<outputId>.<ext>`. The caller must have checked ownership first
   * and takes [executionFolder] from the run record's stored reference.
   *
   * [cacheable] is true only when the run reached a final status. The cache file is never revalidated, and a run that
   * is still going may yet store a newer reference, so until then the output is downloaded fresh for this request and
   * the file is deleted after the read, instead of being kept in the shared cache.
   *
   * @param executionFolder The execution folder named by the stored reference.
   */
  @Suppress("LongParameterList")
  fun getOutput(
    workflowId: String,
    nodeId: String,
    outputId: String,
    page: Int = 0,
    pageSize: Int = 100,
    cacheable: Boolean = true,
    executionFolder: String,
  ): Page<List<CellDto>> {
    // Validate the paging before anything is located or downloaded
    validatePaging(page = page, pageSize = pageSize)
    // Resolve the Parquet file: the shared cache file, or a private fresh download for a run that is not final
    val localFile = getCachedOutputFile(
      workflowId = workflowId,
      nodeId = nodeId,
      outputId = outputId,
      cacheable = cacheable,
      executionFolder = executionFolder,
    )
    try {
      return readPage(file = localFile, page = page, pageSize = pageSize)
    } finally {
      if (!cacheable) {
        Files.deleteIfExists(localFile.toPath())
      }
    }
  }

  /** Reads page [page] of [pageSize] rows from the Parquet [file] through DuckDB. */
  private fun readPage(file: File, page: Int, pageSize: Int): Page<List<CellDto>> {
    val localFile = file
    // The path is passed as a bound parameter (DuckDB JDBC supports `read_parquet(?)`), never interpolated
    // into SQL: the connection has httpfs loaded, so SQL injection here would reach the network and filesystem.
    val filePath = localFile.path
    val offset = page.toLong() * pageSize

    val totalRows = duckDBConnection.prepareStatement(COUNT_SQL).use { statement ->
      statement.setString(1, filePath)
      statement.executeQuery().use { resultSet ->
        resultSet.next()
        resultSet.getLong("total")
      }
    }

    val rows = mutableListOf<List<CellDto>>()
    duckDBConnection.prepareStatement(PAGE_SQL).use { statement ->
      statement.setString(1, filePath)
      statement.setLong(2, pageSize.toLong())
      statement.setLong(3, offset)
      statement.executeQuery().use { resultSet ->
        while (resultSet.next()) {
          // map dataset to avro object
          val cells = resultSet.getArray("cells") as DuckDBArray

          @Suppress("UNCHECKED_CAST")
          val cellsDtos = (cells.array as Array<Object>).mapNotNull {
            if (it is DuckDBStruct) {
              val value = (it.map["value"] as DuckDBResultSet.DuckDBBlobResult)
              CellDto(
                name = it.map["name"] as String,
                contentType = it.map["contentType"] as String,
                value = value.getBytes(
                  1,
                  value.length().toInt(),
                ),
              )
            } else {
              null
            }
          }
          rows.add(cellsDtos)
        }
      }
    }
    // Calculate total pages
    val totalPages = if (totalRows % pageSize == 0L) {
      totalRows / pageSize
    } else {
      (totalRows / pageSize) + 1
    }
    // Return the Page object
    return Page(
      data = rows,
      currentPage = page,
      currentPageSize = pageSize,
      totalPages = totalPages.toInt(),
      totalElements = totalRows,
      hasNext = page < totalPages - 1,
      hasPrevious = page > 0,
    )
  }

  /**
   * Validates the ids, resolves the local cache file for the output (downloading it from S3 on a cache miss)
   * and returns it. The S3 key is `<bucket-base-path>/<workflowId>/<nodeId>/<executionFolder>/output.<outputId>.<ext>`
   * and the cache file `<cache-directory>/<workflowId>/<nodeId>/<executionFolder>/output.<outputId>.<ext>`, the layout
   * the worker writes. Because the execution folder is part of the cache path, two executions of the same node never
   * share a cache file. Throws [InvalidRequestException] for ids that fail [NodeOutputIdRules] or would resolve outside
   * [cacheDirectoryBasePath].
   *
   * When [cacheable] is false the shared cache file is neither read nor written: the object is downloaded to a file
   * unique to this request, which is returned and which the caller deletes after use.
   */
  fun getCachedOutputFile(
    workflowId: String,
    nodeId: String,
    outputId: String,
    cacheable: Boolean = true,
    executionFolder: String,
  ): File {
    // Validate every id against its allow-list before it is used in a path
    NodeOutputIdRules.validateWorkflowId(value = workflowId)
    NodeOutputIdRules.validatePathId(name = "nodeId", value = nodeId)
    NodeOutputIdRules.validatePathId(name = "outputId", value = outputId)
    NodeOutputIdRules.validatePathId(name = "executionFolder", value = executionFolder)

    // Build the S3 key and the local cache file from the same segments
    val fileName = "output.$outputId.$dataFileExtension"
    val pathSegments = listOf(workflowId, nodeId, executionFolder, fileName)
    val bucketKey = "$s3BucketBasePath/${pathSegments.joinToString(separator = "/")}"
    val cacheBaseDir = File(cacheDirectoryBasePath).canonicalFile
    val localCacheFile = File(cacheBaseDir, pathSegments.joinToString(separator = File.separator))
      .canonicalFile
    // Defence in depth on top of the allow-list: the resolved file must stay under the cache base dir.
    if (!localCacheFile.toPath().startsWith(cacheBaseDir.toPath())) {
      throw InvalidRequestException("Invalid output path")
    }

    // A run that is not final is always downloaded, into a file only this request uses
    if (!cacheable) {
      localCacheFile.parentFile?.mkdirs()
      val privateFile = localCacheFile.toPath()
        .resolveSibling("${localCacheFile.name}.${UUID.randomUUID()}.fresh")
      try {
        downloadOutput(bucketKey = bucketKey, destination = privateFile)
      } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
        // Any failure (I/O, S3, interruption) must clean up the private download file.
        Files.deleteIfExists(privateFile)
        throw e
      }
      logger.debug("Read S3 object {} fresh into {} (run not final)", bucketKey, privateFile)
      return privateFile.toFile()
    }

    // Check if the file exists locally
    if (!localCacheFile.exists()) {
      // Ensure parent directories exist
      val parentDir = localCacheFile.parentFile
      if (parentDir != null && !parentDir.exists()) {
        parentDir.mkdirs()
      }

      // Download to a temporary file unique to this request and move it into place only once it is complete, so a
      // concurrent reader never sees a half-written cache file and a failed download never deletes another reader's.
      val temporaryFile = localCacheFile.toPath()
        .resolveSibling("${localCacheFile.name}.${UUID.randomUUID()}.tmp")
      logger.debug("Downloading file from S3: {} to {}", bucketKey, localCacheFile)
      try {
        downloadOutput(bucketKey = bucketKey, destination = temporaryFile)
        Files.move(
          temporaryFile,
          localCacheFile.toPath(),
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING,
        )
      } finally {
        // Only this request's own partial download is removed; the shared cache file is never touched here.
        Files.deleteIfExists(temporaryFile)
      }
    }

    // Mark the file as used, so the cache pruner measures its age from the last read, not from the download
    runCatching { Files.setLastModifiedTime(localCacheFile.toPath(), FileTime.from(Instant.now())) }
    logger.debug("Using local cache file: {} for S3 object: {}", localCacheFile, bucketKey)
    return localCacheFile
  }

  /**
   * Downloads [bucketKey] to [destination]. A missing object is a [ResourceNotFoundException]; any other storage
   * failure is rethrown as the [CompletionException] the transfer manager reported.
   */
  private fun downloadOutput(bucketKey: String, destination: Path) {
    try {
      s3TransferManager
        .downloadFile(
          DownloadFileRequest.builder()
            .getObjectRequest(
              GetObjectRequest.builder()
                .bucket(s3BucketName)
                .key(bucketKey)
                .build(),
            )
            .destination(destination)
            .build(),
        )
        .completionFuture()
        .join()
    } catch (e: CompletionException) {
      if (isMissingObject(e)) {
        throw ResourceNotFoundException("Node output not found")
      }
      throw e
    }
  }
}

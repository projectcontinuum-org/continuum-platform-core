package org.projectcontinuum.core.api.server.repository

import org.duckdb.DuckDBConnection
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.api.server.exception.InvalidRequestException
import org.projectcontinuum.core.api.server.exception.ResourceNotFoundException
import org.projectcontinuum.core.commons.utils.NodeOutputWriter
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.S3Exception
import software.amazon.awssdk.transfer.s3.S3TransferManager
import software.amazon.awssdk.transfer.s3.model.DownloadFileRequest
import software.amazon.awssdk.transfer.s3.model.FileDownload
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.concurrent.CompletableFuture
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Suppress("LargeClass")
class NodeOutputRepositoryTest {

  @TempDir
  lateinit var cacheDir: Path

  private lateinit var connection: DuckDBConnection
  private lateinit var s3TransferManager: S3TransferManager
  private lateinit var repository: NodeOutputRepository

  @BeforeEach
  fun setUp() {
    connection = DriverManager.getConnection("jdbc:duckdb:") as DuckDBConnection
    s3TransferManager = mock()
    repository = NodeOutputRepository(
      duckDBConnection = connection,
      s3TransferManager = s3TransferManager,
      s3BucketName = "bucket",
      s3BucketBasePath = "workflow-data",
      dataFileExtension = "parquet",
      cacheDirectoryBasePath = cacheDir.toString(),
    )
  }

  @AfterEach
  fun tearDown() {
    connection.close()
  }

  /** Writes a cached output file for the ids so no S3 download is attempted. */
  private fun writeCachedOutput(workflowId: String, nodeId: String, outputId: String, rows: Int, executionFolder: String = "exec-1") {
    val dir = cacheDir.resolve(workflowId).resolve(nodeId).resolve(executionFolder)
    dir.toFile().mkdirs()
    NodeOutputWriter(outputDirectoryPath = dir).createOutputPortWriter(portId = outputId).use { writer ->
      repeat(times = rows) { rowNumber -> writer.write(rowNumber = rowNumber.toLong(), row = mapOf("n" to rowNumber)) }
    }
  }

  @Test
  fun `reads a page of a cached output with realistic ids`() {
    // Given a cached output of 7 rows under a UUID workflow id
    val workflowId = "0195c2a1-7d1e-7b3c-9a4f-1c2d3e4f5a6b"
    writeCachedOutput(workflowId = workflowId, nodeId = "reactflow_node.12", outputId = "output-1", rows = 7)

    // When the second page of 3 rows is read
    val page = repository.getOutput(
      workflowId = workflowId,
      nodeId = "reactflow_node.12",
      outputId = "output-1",
      page = 1,
      pageSize = 3,
      executionFolder = "exec-1",
    )

    // Then the page and totals are right and S3 is never asked

    assertEquals(7, page.totalElements)
    assertEquals(3, page.totalPages)
    assertEquals(3, page.data.size)
    assertTrue(page.hasNext)
    assertTrue(page.hasPrevious)
    verifyNoInteractions(s3TransferManager)
  }

  @ParameterizedTest
  @ValueSource(
    strings = [
      "'",
      "x'); SELECT 1; --",
      "'); SELECT 1; --",
      "../",
      "..",
      ".",
      "a/../../etc",
      "a\\b",
      "\$(id)",
      "`id`",
      "a\nb",
      "a b",
      "",
      "s3://bucket/key",
      "https://evil.example/x",
    ],
  )
  fun `rejects hostile ids in every position without touching S3 or DuckDB`(hostile: String) {
    // Each hostile value is tried as the workflow id, the node id and the output id in turn
    assertThrows<InvalidRequestException> { repository.getOutput(workflowId = hostile, nodeId = "1", outputId = "output", executionFolder = "exec-1") }
    assertThrows<InvalidRequestException> { repository.getOutput(workflowId = "wf-1", nodeId = hostile, outputId = "output", executionFolder = "exec-1") }
    assertThrows<InvalidRequestException> { repository.getOutput(workflowId = "wf-1", nodeId = "1", outputId = hostile, executionFolder = "exec-1") }
    // and none of them reaches the object store
    verify(s3TransferManager, never()).downloadFile(any<DownloadFileRequest>())
  }

  @Test
  fun `cache file always resolves under the cache base dir`() {
    // Given a cached output
    writeCachedOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "output", rows = 1)

    // When its cache file is resolved
    val file = repository.getCachedOutputFile(workflowId = "wf-1", nodeId = "node-1", outputId = "output", executionFolder = "exec-1")

    // Then it is <cache>/<workflowId>/<nodeId>/<exec>/output.<port>.parquet, under the cache base dir
    val canonicalBase = File(cacheDir.toString()).canonicalFile.toPath()
    assertTrue(actual = file.toPath().startsWith(canonicalBase))
    assertEquals(expected = canonicalBase.resolve("wf-1").resolve("node-1").resolve("exec-1").resolve("output.output.parquet"), actual = file.toPath())
  }

  @Test
  fun `a scheduled run's workflow id with colons reads its cached output through DuckDB`() {
    // Given an output cached under the id shape Temporal gives a scheduled run (it ends in an RFC 3339 time)
    val scheduledWorkflowId = "1d0f3c52-7a3b-4c8e-9d4f-2b6a8e1f0c3d-2026-11-22T01:00:00Z"
    writeCachedOutput(workflowId = scheduledWorkflowId, nodeId = "node-1", outputId = "data", rows = 4)

    // When it is read
    val page = repository.getOutput(workflowId = scheduledWorkflowId, nodeId = "node-1", outputId = "data", page = 0, pageSize = 10, executionFolder = "exec-1")

    // Then DuckDB returns every row and no download is attempted
    assertEquals(expected = 4, actual = page.totalElements)
    assertEquals(expected = 4, actual = page.data.size)
    verifyNoInteractions(s3TransferManager)
  }

  @Test
  fun `a cache miss downloads the workflow-id key from S3`() {
    // Given no cached file and a download that reports the object as missing
    stubDownloadFailure(failure = NoSuchKeyException.builder().message("The specified key does not exist.").build())

    // When the output is read
    assertThrows<ResourceNotFoundException> {
      repository.getOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "data", page = 0, pageSize = 10, executionFolder = "exec-1")
    }

    // Then the requested key is <bucket-base-path>/<workflowId>/<nodeId>/output.<port>.parquet
    val request = argumentCaptor<DownloadFileRequest>()
    verify(s3TransferManager).downloadFile(request.capture())
    assertEquals(expected = "workflow-data/wf-1/node-1/exec-1/output.data.parquet", actual = request.firstValue.getObjectRequest().key())
    assertEquals(expected = "bucket", actual = request.firstValue.getObjectRequest().bucket())
  }

  @Test
  fun `a quote in the cache base path is bound as a literal, not parsed as SQL`() {
    // The ids are allow-listed, but the configured base dir is not; it is bound via read_parquet(?), so a quote
    // in it is treated as part of the file name.
    val quotedBase = cacheDir.resolve("it's'); SELECT 1; --").toFile().apply { mkdirs() }
    val quotedRepository = NodeOutputRepository(
      duckDBConnection = connection,
      s3TransferManager = s3TransferManager,
      s3BucketName = "bucket",
      s3BucketBasePath = "workflow-data",
      dataFileExtension = "parquet",
      cacheDirectoryBasePath = quotedBase.path,
    )
    val dir = quotedBase.toPath().resolve("wf-1").resolve("node-1").resolve("exec-1")
    dir.toFile().mkdirs()
    NodeOutputWriter(outputDirectoryPath = dir).createOutputPortWriter(portId = "output").use { writer ->
      writer.write(rowNumber = 0, row = mapOf("n" to 1))
    }

    val page = quotedRepository.getOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "output", page = 0, pageSize = 10, executionFolder = "exec-1")

    assertEquals(1, page.totalElements)
    assertEquals(1, page.data.size)
  }

  @ParameterizedTest
  @ValueSource(ints = [0, -1, NodeOutputRepository.MAX_PAGE_SIZE + 1, Int.MAX_VALUE])
  fun `rejects out-of-range page sizes`(pageSize: Int) {
    assertThrows<InvalidRequestException> {
      repository.getOutput(workflowId = "wf-1", nodeId = "1", outputId = "output", page = 0, pageSize = pageSize, executionFolder = "exec-1")
    }
  }

  @Test
  fun `rejects negative pages`() {
    assertThrows<InvalidRequestException> {
      repository.getOutput(workflowId = "wf-1", nodeId = "1", outputId = "output", page = -1, pageSize = 10, executionFolder = "exec-1")
    }
  }

  @Test
  fun `large page numbers do not overflow the offset`() {
    writeCachedOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "output", rows = 2)

    val page = repository.getOutput(
      workflowId = "wf-1",
      nodeId = "node-1",
      outputId = "output",
      page = Int.MAX_VALUE,
      pageSize = NodeOutputRepository.MAX_PAGE_SIZE,
      executionFolder = "exec-1",
    )

    assertEquals(0, page.data.size)
    assertEquals(2, page.totalElements)
  }

  /** Makes the S3 download of any output fail with [failure], as the transfer manager does (inside the future). */
  private fun stubDownloadFailure(failure: Throwable) {
    val download: FileDownload = mock()
    whenever(download.completionFuture()).thenReturn(CompletableFuture.failedFuture(failure))
    whenever(s3TransferManager.downloadFile(any<DownloadFileRequest>())).thenReturn(download)
  }

  @Test
  fun `an output that is not in S3 is not found and leaves no cache file`() {
    stubDownloadFailure(failure = NoSuchKeyException.builder().message("The specified key does not exist.").build())

    assertThrows<ResourceNotFoundException> {
      repository.getOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "no-such-port", page = 0, pageSize = 10, executionFolder = "exec-1")
    }
    assertFalse(actual = cacheDir.resolve("wf-1").resolve("node-1").resolve("exec-1").resolve("output.no-such-port.parquet").toFile().exists())
  }

  @Test
  fun `a 404 from an S3-compatible store is not found too`() {
    stubDownloadFailure(failure = S3Exception.builder().statusCode(404).message("Not Found").build())

    assertThrows<ResourceNotFoundException> {
      repository.getOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "data", page = 0, pageSize = 10, executionFolder = "exec-1")
    }
  }

  @Test
  fun `other storage failures are not hidden as not found`() {
    stubDownloadFailure(failure = S3Exception.builder().statusCode(503).message("Slow Down").build())

    assertThrows<java.util.concurrent.CompletionException> {
      repository.getOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "data", page = 0, pageSize = 10, executionFolder = "exec-1")
    }
  }

  /** The files in the cache folder of `wf-1`/`node-1`/`exec-1`, by name. */
  private fun cachedFileNames(): List<String> = cacheDir.resolve("wf-1").resolve("node-1").resolve("exec-1").toFile().list()?.sorted().orEmpty()

  @Test
  fun `a cache miss downloads to a temporary file and moves it into place when complete`() {
    // Given a download that writes a real parquet file to whatever destination it is given
    val destinations = mutableListOf<Path>()
    val download: FileDownload = mock()
    whenever(s3TransferManager.downloadFile(any<DownloadFileRequest>())).thenAnswer { invocation ->
      val destination = invocation.getArgument<DownloadFileRequest>(0).destination()
      destinations.add(element = destination)
      val source = cacheDir.resolve("source").also { it.toFile().mkdirs() }
      NodeOutputWriter(outputDirectoryPath = source).createOutputPortWriter(portId = "data").use { writer ->
        writer.write(rowNumber = 0, row = mapOf("n" to 1))
      }
      Files.move(source.resolve("output.data.parquet"), destination)
      whenever(download.completionFuture()).thenReturn(CompletableFuture.completedFuture(null))
      download
    }

    // When the output is read for the first time
    val page = repository.getOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "data", page = 0, pageSize = 10, executionFolder = "exec-1")

    // Then the download went to a temporary sibling, never to the cache file itself, and only the cache file remains
    assertEquals(expected = 1, actual = page.totalElements)
    val temporaryName = destinations.single().fileName.toString()
    assertTrue(actual = temporaryName.startsWith(prefix = "output.data.parquet.") && temporaryName.endsWith(suffix = ".tmp"))
    assertEquals(expected = listOf("output.data.parquet"), actual = cachedFileNames())
  }

  @Test
  fun `a failed download removes its own partial file and never the cache file another reader completed`() {
    // Given a download that writes a partial temporary file, during which another reader completes the cache file
    val cacheFile = cacheDir.resolve("wf-1").resolve("node-1").resolve("exec-1").resolve("output.data.parquet")
    val download: FileDownload = mock()
    whenever(s3TransferManager.downloadFile(any<DownloadFileRequest>())).thenAnswer { invocation ->
      Files.writeString(invocation.getArgument<DownloadFileRequest>(0).destination(), "partial")
      Files.writeString(cacheFile, "complete")
      whenever(download.completionFuture()).thenReturn(
        CompletableFuture.failedFuture(S3Exception.builder().statusCode(503).message("Slow Down").build()),
      )
      download
    }

    // When this reader's download fails
    assertThrows<java.util.concurrent.CompletionException> {
      repository.getOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "data", page = 0, pageSize = 10, executionFolder = "exec-1")
    }

    // Then its partial temporary file is gone and the other reader's cache file is untouched
    assertEquals(expected = listOf("output.data.parquet"), actual = cachedFileNames())
    assertEquals(expected = "complete", actual = Files.readString(cacheFile))
  }

  /** Makes every S3 download write a real parquet file with [rows] rows of column `n` to its destination. */
  private fun stubDownloadWithRows(rows: () -> Int): MutableList<Path> {
    val destinations = mutableListOf<Path>()
    whenever(s3TransferManager.downloadFile(any<DownloadFileRequest>())).thenAnswer { invocation ->
      val destination = invocation.getArgument<DownloadFileRequest>(0).destination()
      destinations.add(element = destination)
      val source = cacheDir.resolve("source-${java.util.UUID.randomUUID()}").also { it.toFile().mkdirs() }
      NodeOutputWriter(outputDirectoryPath = source).createOutputPortWriter(portId = "data").use { writer ->
        repeat(times = rows()) { rowNumber -> writer.write(rowNumber = rowNumber.toLong(), row = mapOf("n" to rowNumber)) }
      }
      Files.move(source.resolve("output.data.parquet"), destination)
      mock<FileDownload>().also { download ->
        whenever(download.completionFuture()).thenReturn(CompletableFuture.completedFuture(null))
      }
    }
    return destinations
  }

  @Test
  fun `a run that is not final is read fresh on every request and never pins the cache`() {
    // Given an output that a loop rewrites between two reads: iteration 1 has 1 row, iteration 2 has 3
    var rowsInStorage = 1
    stubDownloadWithRows(rows = { rowsInStorage })

    // When it is read during iteration 1 and again during iteration 2
    val first = repository.getOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "data", page = 0, pageSize = 10, cacheable = false, executionFolder = "exec-1")
    rowsInStorage = 3
    val second = repository.getOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "data", page = 0, pageSize = 10, cacheable = false, executionFolder = "exec-1")

    // Then each read sees the current version, and no file is left behind for a later read to reuse
    assertEquals(expected = 1, actual = first.totalElements)
    assertEquals(expected = 3, actual = second.totalElements)
    verify(s3TransferManager, org.mockito.kotlin.times(2)).downloadFile(any<DownloadFileRequest>())
    assertEquals(expected = emptyList(), actual = cachedFileNames())
  }

  @Test
  fun `a read while the run is not final ignores a cache file that is already there`() {
    // Given a cache file of iteration 1 (1 row) and storage holding iteration 2 (3 rows)
    writeCachedOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "data", rows = 1)
    stubDownloadWithRows(rows = { 3 })

    // When the run is still in progress, then the read returns the current 3 rows, not the cached 1
    val page = repository.getOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "data", page = 0, pageSize = 10, cacheable = false, executionFolder = "exec-1")
    assertEquals(expected = 3, actual = page.totalElements)
    // and the shared cache file is left as it was, without the private download next to it
    assertEquals(expected = listOf("output.data.parquet"), actual = cachedFileNames())
  }

  @Test
  fun `a final run's output is downloaded once and then served from the cache`() {
    // Given storage holding the final version
    stubDownloadWithRows(rows = { 2 })

    // When it is read twice after the run finished
    repeat(times = 2) {
      repository.getOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "data", page = 0, pageSize = 10, cacheable = true, executionFolder = "exec-1")
    }

    // Then it was downloaded once and kept
    verify(s3TransferManager, org.mockito.kotlin.times(1)).downloadFile(any<DownloadFileRequest>())
    assertEquals(expected = listOf("output.data.parquet"), actual = cachedFileNames())
  }

  @Test
  fun `a missing output of a run that is not final is not found and leaves no file`() {
    stubDownloadFailure(failure = NoSuchKeyException.builder().message("The specified key does not exist.").build())

    assertThrows<ResourceNotFoundException> {
      repository.getOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "data", page = 0, pageSize = 10, cacheable = false, executionFolder = "exec-1")
    }
    assertEquals(expected = emptyList(), actual = cachedFileNames())
  }

  @Test
  fun `a cache hit refreshes the file's modified time, so the pruner measures age from the last read`() {
    // Given a cached output last touched two days ago
    writeCachedOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "data", rows = 1)
    val cacheFile = cacheDir.resolve("wf-1").resolve("node-1").resolve("exec-1").resolve("output.data.parquet")
    val twoDaysAgo = java.nio.file.attribute.FileTime.from(java.time.Instant.now().minus(java.time.Duration.ofDays(2)))
    Files.setLastModifiedTime(cacheFile, twoDaysAgo)

    // When it is read from the cache
    repository.getOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "data", page = 0, pageSize = 10, cacheable = true, executionFolder = "exec-1")

    // Then its modified time is now, not two days ago
    assertTrue(actual = Files.getLastModifiedTime(cacheFile) > twoDaysAgo)
  }

  // --------------------------------------------------------------------------
  // Execution folder named by the run record's stored reference
  // --------------------------------------------------------------------------

  private val executionFolder = "20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b"

  @Test
  fun `an output in an execution folder is downloaded from that key and cached in that folder`() {
    // Given storage holding the output of one execution
    stubDownloadWithRows(rows = { 2 })

    // When a final run's output is read with the execution folder of its stored reference
    val page = repository.getOutput(
      workflowId = "wf-1",
      nodeId = "node-1",
      outputId = "data",
      page = 0,
      pageSize = 10,
      cacheable = true,
      executionFolder = executionFolder,
    )

    // Then the key and the cache file both carry the execution folder
    val request = argumentCaptor<DownloadFileRequest>()
    verify(mock = s3TransferManager).downloadFile(request.capture())
    assertEquals(
      expected = "workflow-data/wf-1/node-1/$executionFolder/output.data.parquet",
      actual = request.firstValue.getObjectRequest().key(),
    )
    assertEquals(expected = 2, actual = page.totalElements)
    val cacheFile = cacheDir.resolve("wf-1").resolve("node-1").resolve(executionFolder).resolve("output.data.parquet")
    assertTrue(actual = Files.exists(cacheFile))
  }

  @Test
  fun `two executions of the same node never share a cache file`() {
    // Given storage that answers every download with a file
    stubDownloadWithRows(rows = { 1 })
    val otherExecutionFolder = "20261203T142502456Z-0a1b2c3d-4e5f-4a6b-9c7d-8e9f0a1b2c3d"

    // When the same node's output is resolved for two execution folders
    val first = repository.getCachedOutputFile(workflowId = "wf-1", nodeId = "node-1", outputId = "data", executionFolder = executionFolder)
    val second = repository.getCachedOutputFile(workflowId = "wf-1", nodeId = "node-1", outputId = "data", executionFolder = otherExecutionFolder)

    // Then each has its own cache file and both were downloaded
    assertTrue(actual = first.toPath() != second.toPath())
    verify(mock = s3TransferManager, mode = org.mockito.kotlin.times(numInvocations = 2)).downloadFile(any<DownloadFileRequest>())
  }

  @ParameterizedTest
  @ValueSource(strings = ["..", ".", "a/b", "a\\b", "a'b", "", "a b"])
  fun `a hostile execution folder is rejected without touching S3 or DuckDB`(hostile: String) {
    // When an execution folder that could leave its folder or break a path is passed, then it is refused
    assertThrows<InvalidRequestException> {
      repository.getOutput(workflowId = "wf-1", nodeId = "node-1", outputId = "data", executionFolder = hostile)
    }
    verify(mock = s3TransferManager, mode = never()).downloadFile(any<DownloadFileRequest>())
  }
}

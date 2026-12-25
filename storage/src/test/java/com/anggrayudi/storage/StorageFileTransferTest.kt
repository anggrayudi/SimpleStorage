package com.anggrayudi.storage

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.anggrayudi.storage.transfer.TransferResult
import com.anggrayudi.storage.transfer.getOrNull
import com.anggrayudi.storage.transfer.isSuccess
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * End-to-end tests for the v3 one-shot transfer operations on the raw-file backend. Conflict
 * resolution paths require a live main looper and are covered by instrumentation, not here.
 *
 * Created on 7/11/26
 *
 * @author Anggrayudi H
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StorageFileTransferTest {

  @get:Rule val tempFolder = TemporaryFolder()

  private lateinit var context: Context
  private lateinit var sourceDir: File
  private lateinit var targetDir: File

  @Before
  fun setUp() {
    context = RuntimeEnvironment.getApplication()
    sourceDir = tempFolder.newFolder("source")
    targetDir = tempFolder.newFolder("target")
    File(sourceDir, "a.txt").writeText("hello world")
    File(sourceDir, "sub").mkdirs()
    File(sourceDir, "sub/b.txt").writeText("nested content")
  }

  private fun storageFile(file: File): StorageFile = StorageFile.from(context, file)

  @Test
  fun `copyTo copies a single file into the target folder`() = runBlocking {
    val result =
      storageFile(File(sourceDir, "a.txt")).copyTo(storageFile(targetDir)) {
        checkAvailableSpace = false
      }
    assertTrue("expected success but was $result", result.isSuccess)
    val copied = File(targetDir, "a.txt")
    assertTrue(copied.exists())
    assertEquals("hello world", copied.readText())
    assertTrue(File(sourceDir, "a.txt").exists()) // source untouched
    assertEquals("a.txt", result.getOrNull()?.name)
  }

  @Test
  fun `moveTo moves a single file and removes the source`() = runBlocking {
    val result =
      storageFile(File(sourceDir, "a.txt")).moveTo(storageFile(targetDir)) {
        checkAvailableSpace = false
      }
    assertTrue("expected success but was $result", result.isSuccess)
    assertEquals("hello world", File(targetDir, "a.txt").readText())
    assertFalse(File(sourceDir, "a.txt").exists())
  }

  @Test
  fun `copyTo copies a folder recursively`() = runBlocking {
    val result =
      storageFile(sourceDir).copyTo(storageFile(targetDir)) { checkAvailableSpace = false }
    assertTrue("expected success but was $result", result.isSuccess)
    assertEquals("hello world", File(targetDir, "source/a.txt").readText())
    assertEquals("nested content", File(targetDir, "source/sub/b.txt").readText())
  }

  @Test
  fun `copyTo into an invalid target fails with INVALID_TARGET`() = runBlocking {
    val notAFolder = storageFile(File(sourceDir, "a.txt"))
    val result = storageFile(File(sourceDir, "sub/b.txt")).copyTo(notAFolder)
    assertTrue(result is TransferResult.Failure)
    assertEquals(
      com.anggrayudi.storage.transfer.TransferErrorCode.INVALID_TARGET,
      (result as TransferResult.Failure).errorCode,
    )
  }

  @Test
  fun `zipTo then unzipTo round-trips contents`() = runBlocking {
    // ZIP entry paths are derived from storage-volume base paths, so the tree must live under
    // the (Robolectric-faked) external storage directory rather than a plain JVM temp dir.
    val external = android.os.Environment.getExternalStorageDirectory()
    val zipSource = File(external, "zipsource").apply { mkdirs() }
    File(zipSource, "a.txt").writeText("hello world")
    File(zipSource, "sub").mkdirs()
    File(zipSource, "sub/b.txt").writeText("nested content")
    val zipRaw = File(external, "archive.zip").apply { createNewFile() }

    val zipResult =
      listOf(storageFile(zipSource)).zipTo(storageFile(zipRaw)) { checkAvailableSpace = false }
    assertTrue("zip failed: $zipResult", zipResult.isSuccess)
    assertTrue(zipRaw.length() > 0)

    val unzipDir = File(external, "unzipped").apply { mkdirs() }
    val unzipResult =
      storageFile(zipRaw).unzipTo(storageFile(unzipDir)) { checkAvailableSpace = false }
    assertTrue("unzip failed: $unzipResult", unzipResult.isSuccess)
    val extracted = unzipDir.walkTopDown().filter { it.isFile }.map { it.name }.toSet()
    assertEquals(setOf("a.txt", "b.txt"), extracted)
  }

  /** Creates the files under external storage, zips [sources] and returns the archive's entries. */
  private fun zipEntriesOf(files: List<String>, sources: List<String>): Set<String> = runBlocking {
    val external = android.os.Environment.getExternalStorageDirectory()
    files.forEach { path -> File(external, path).apply { parentFile!!.mkdirs() }.writeText(path) }
    val archive = File(external, "entries.zip").apply { createNewFile() }
    val result =
      sources
        .map { storageFile(File(external, it)) }
        .zipTo(storageFile(archive)) { checkAvailableSpace = false }
    assertTrue("zip failed: $result", result.isSuccess)
    ZipFile(archive).use { zip -> zip.entries().asSequence().map { it.name }.toSet() }
  }

  @Test
  fun `zipTo stores a deeply nested folder under its own name`() {
    val entries =
      zipEntriesOf(
        files = listOf("Download/backup/photos/a.txt", "Download/backup/photos/sub/b.txt"),
        sources = listOf("Download/backup/photos"),
      )
    assertEquals(setOf("photos/a.txt", "photos/sub/b.txt"), entries)
  }

  @Test
  fun `zipTo keeps the folder structure when only sub folders have files`() {
    val entries =
      zipEntriesOf(files = listOf("album/x/1.txt", "album/y/1.txt"), sources = listOf("album"))
    assertEquals(setOf("album/x/1.txt", "album/y/1.txt"), entries)
  }

  @Test
  fun `zipTo tells same-named folders apart by their parents`() {
    val entries =
      zipEntriesOf(
        files = listOf("Download/A/src/x.txt", "Download/B/src/x.txt"),
        sources = listOf("Download/A/src", "Download/B/src"),
      )
    assertEquals(setOf("A/src/x.txt", "B/src/x.txt"), entries)
  }

  @Test
  fun `zipTo names a loose file in the storage root`() {
    val entries = zipEntriesOf(files = listOf("report.txt"), sources = listOf("report.txt"))
    assertEquals(setOf("report.txt"), entries)
  }

  @Test
  fun `zipTo does not mix up folders whose names share a prefix`() {
    val entries =
      zipEntriesOf(
        files = listOf("Download/Music/a.txt", "Download/Music Indo/b.txt"),
        sources = listOf("Download/Music/a.txt", "Download/Music Indo"),
      )
    assertEquals(setOf("a.txt", "Music Indo/b.txt"), entries)
  }

  @Test
  fun `zipTo keeps loose files relative to their topmost parent`() {
    val entries =
      zipEntriesOf(
        files = listOf("Download/a.txt", "Download/sub/b.txt"),
        sources = listOf("Download/a.txt", "Download/sub/b.txt"),
      )
    assertEquals(setOf("a.txt", "sub/b.txt"), entries)
  }

  /**
   * A folder of the Downloads provider with a MediaStore document ID, as older pickers return it.
   * Such an ID says nothing about where the folder is. [files] maps names to contents.
   */
  private fun mediaStoreFolder(id: Int, name: String, files: Map<String, String>): DocumentFile {
    fun document(documentId: String, displayName: String, parent: DocumentFile?): DocumentFile =
      mockk(relaxed = true) {
        every { uri } returns
          Uri.parse(
            "content://com.android.providers.downloads.documents/tree/msd%3A$id/document/" +
              Uri.encode(documentId)
          )
        every { getName() } returns displayName
        every { parentFile } returns parent
        every { exists() } returns true
        every { canRead() } returns true
        every { isFile } returns (parent != null)
        every { isDirectory } returns (parent == null)
      }
    val folder = document("msd:$id", name, parent = null)
    val children =
      files.entries.mapIndexed { index, (fileName, content) ->
        document("msf:$id$index", fileName, folder).also {
          shadowOf(context.contentResolver).registerInputStreamSupplier(it.uri) {
            content.byteInputStream()
          }
        }
      }
    every { folder.listFiles() } returns children.toTypedArray()
    return folder
  }

  private fun zip(vararg folders: DocumentFile): Map<String, String> = runBlocking {
    val archive = tempFolder.newFile("archive.zip")
    val result =
      folders
        .map { it.toStorageFile(context) }
        .zipTo(storageFile(archive)) { checkAvailableSpace = false }
    assertTrue("zip failed: $result", result.isSuccess)
    ZipFile(archive).use { zip ->
      zip.entries().asSequence().associate { entry ->
        entry.name to zip.getInputStream(entry).use { it.readBytes().decodeToString() }
      }
    }
  }

  @Test
  fun `zipTo stores a folder with a MediaStore ID under its own name`() {
    val folder = mediaStoreFolder(1, "photos", mapOf("a.txt" to "a"))
    assertEquals(mapOf("photos/a.txt" to "a"), zip(folder))
  }

  @Test
  fun `zipTo keeps every folder when their MediaStore IDs hide that they differ`() {
    val first = mediaStoreFolder(1, "photos", mapOf("a.txt" to "a"))
    val second = mediaStoreFolder(2, "photos", mapOf("b.txt" to "b"))
    assertEquals(mapOf("photos/a.txt" to "a", "photos/b.txt" to "b"), zip(first, second))
  }

  @Test
  fun `deleteRecursively removes folder tree`() = runBlocking {
    assertTrue(storageFile(sourceDir).deleteRecursively())
    assertFalse(sourceDir.exists())
  }

  @Test
  fun `search over StorageFile finds nested files`() = runBlocking {
    val results = mutableListOf<String>()
    storageFile(sourceDir).search(recursive = true, regex = Regex("^.*\\.txt$")).collect { files ->
      results.clear()
      results.addAll(files.map { it.name })
    }
    assertEquals(setOf("a.txt", "b.txt"), results.toSet())
  }
}

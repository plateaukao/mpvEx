package app.marlboroadvance.mpvex.database.repository

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import app.marlboroadvance.mpvex.database.dao.BookmarkDao
import app.marlboroadvance.mpvex.database.dao.TagWithCount
import app.marlboroadvance.mpvex.database.entities.BookmarkEntity
import app.marlboroadvance.mpvex.database.entities.TagEntity
import kotlinx.coroutines.flow.Flow
import java.io.File
import java.io.FileNotFoundException

class BookmarkRepository(private val bookmarkDao: BookmarkDao) {
  // Bookmark operations
  suspend fun createBookmark(
    videoUri: String,
    videoPath: String,
    fileName: String,
    mediaIdentifier: String,
    positionMs: Long,
    durationMs: Long,
    tagId: Int?,
    note: String? = null,
  ): Long {
    val id = bookmarkDao.insertBookmark(
      BookmarkEntity(
        videoUri = videoUri,
        videoPath = videoPath,
        fileName = fileName,
        mediaIdentifier = mediaIdentifier,
        positionMs = positionMs,
        durationMs = durationMs,
        thumbnailPath = null,
        note = note,
        tagId = tagId,
        createdAt = System.currentTimeMillis(),
      ),
    )
    // Merge near-duplicates: a same-video, same-tag bookmark within DEDUP_WINDOW_MS of this
    // one marks the same moment — drop the older one(s) and keep the new bookmark.
    bookmarkDao
      .findNearbyBookmarks(mediaIdentifier, id.toInt(), tagId, positionMs, DEDUP_WINDOW_MS)
      .forEach { deleteBookmark(it) }
    return id
  }

  suspend fun updateThumbnailPath(id: Int, path: String?) = bookmarkDao.updateThumbnailPath(id, path)

  suspend fun setBookmarkTag(id: Int, tagId: Int?) = bookmarkDao.setBookmarkTag(id, tagId)

  suspend fun getBookmarkById(id: Int): BookmarkEntity? = bookmarkDao.getBookmarkById(id)

  /** Delete a bookmark and its thumbnail file (orphan cleanup). */
  suspend fun deleteBookmark(bookmark: BookmarkEntity) {
    bookmark.thumbnailPath?.let { path ->
      runCatching { File(path).takeIf { it.exists() }?.delete() }
    }
    bookmarkDao.deleteBookmark(bookmark)
  }

  /**
   * Rebase bookmarks for [mediaIdentifier] after a head/tail trim. Bookmarks inside the kept
   * range `[prefixMs, prefixMs + keptDurationMs]` are shifted left by [prefixMs] and re-stamped
   * with the new duration; bookmarks that fell in the cropped head or tail are deleted (their
   * moment no longer exists).
   */
  suspend fun shiftBookmarksAfterTrim(
    mediaIdentifier: String,
    prefixMs: Long,
    keptDurationMs: Long,
  ) {
    val endMs = prefixMs + keptDurationMs
    bookmarkDao.getBookmarksByMedia(mediaIdentifier).forEach { bookmark ->
      if (bookmark.positionMs < prefixMs || bookmark.positionMs > endMs) {
        deleteBookmark(bookmark)
      } else {
        bookmarkDao.updateBookmark(
          bookmark.copy(
            positionMs = bookmark.positionMs - prefixMs,
            durationMs = keptDurationMs,
          ),
        )
      }
    }
  }

  fun observeAllBookmarks(): Flow<List<BookmarkEntity>> = bookmarkDao.observeAllBookmarks()

  fun observeBookmarksForTag(tagId: Int): Flow<List<BookmarkEntity>> = bookmarkDao.observeBookmarksForTag(tagId)

  suspend fun getBookmarksForTag(tagId: Int): List<BookmarkEntity> = bookmarkDao.getBookmarksForTag(tagId)

  fun observeUntaggedBookmarks(): Flow<List<BookmarkEntity>> = bookmarkDao.observeUntaggedBookmarks()

  suspend fun getUntaggedBookmarks(): List<BookmarkEntity> = bookmarkDao.getUntaggedBookmarks()

  suspend fun getAllBookmarks(): List<BookmarkEntity> = bookmarkDao.getAllBookmarks()

  // Tag operations
  suspend fun getOrCreateTag(name: String): Int {
    val trimmed = name.trim()
    bookmarkDao.getTagByName(trimmed)?.let { return it.id }
    val id = bookmarkDao.insertTag(TagEntity(name = trimmed, createdAt = System.currentTimeMillis()))
    // insertTag may return -1 on IGNORE conflict (race); re-read by name in that case.
    return if (id > 0) id.toInt() else bookmarkDao.getTagByName(trimmed)?.id ?: -1
  }

  suspend fun getTagById(id: Int): TagEntity? = bookmarkDao.getTagById(id)

  suspend fun deleteTag(tag: TagEntity) = bookmarkDao.deleteTag(tag)

  fun observeAllTags(): Flow<List<TagEntity>> = bookmarkDao.observeAllTags()

  fun observeTagsWithCounts(): Flow<List<TagWithCount>> = bookmarkDao.observeTagsWithCounts()

  fun observeBookmarkCount(): Flow<Int> = bookmarkDao.observeBookmarkCount()

  fun observeUntaggedCount(): Flow<Int> = bookmarkDao.observeUntaggedCount()

  /**
   * Delete bookmarks belonging to a deleted video (and their orphan thumbnail files).
   * Matches exact path/URI and, when [context] is provided, any same-name bookmark whose
   * backing URI is no longer accessible (handles content:// vs file:// URI mismatches).
   */
  suspend fun deleteBookmarksForVideo(
    videoPath: String,
    videoUri: String? = null,
    context: Context? = null,
  ) {
    val file = if (videoPath.isNotBlank()) File(videoPath) else null
    val fileUri = file?.let { Uri.fromFile(it).toString() }
    val fileName = file?.name ?: ""
    val candidates = bookmarkDao.findBookmarksForVideo(
      videoUri = videoUri ?: fileUri ?: "",
      videoPath = videoPath,
      mediaIdentifier = fileName,
    )
    candidates.forEach { bookmark ->
      val exactMatch =
        (videoPath.isNotBlank() && bookmark.videoPath == videoPath) ||
          (fileUri != null && bookmark.videoUri == fileUri) ||
          (!videoUri.isNullOrBlank() && bookmark.videoUri == videoUri)
      val sameNameGone =
        fileName.isNotBlank() &&
          bookmark.mediaIdentifier == fileName &&
          when {
            context != null -> !isBookmarkMediaAccessible(context, bookmark)
            bookmark.videoPath.startsWith("/") -> !File(bookmark.videoPath).exists()
            else -> false
          }
      if (exactMatch || sameNameGone) {
        deleteBookmark(bookmark)
      }
    }
  }

  /**
   * Update bookmark paths/names when a local video file is renamed or moved.
   */
  suspend fun updateBookmarksAfterRename(
    oldPath: String,
    newPath: String,
  ) {
    if (!oldPath.startsWith("/") || !newPath.startsWith("/")) return
    val oldFile = File(oldPath)
    val newFile = File(newPath)
    val oldFileUri = Uri.fromFile(oldFile).toString()
    val newFileUri = Uri.fromFile(newFile).toString()
    val candidates = bookmarkDao.findBookmarksForVideo(
      videoUri = oldFileUri,
      videoPath = oldPath,
      mediaIdentifier = oldFile.name,
    )
    candidates.forEach { bookmark ->
      val exactMatch = bookmark.videoPath == oldPath || bookmark.videoUri == oldFileUri
      if (exactMatch) {
        bookmarkDao.updateBookmark(
          bookmark.copy(
            videoUri = if (bookmark.videoUri == oldFileUri) newFileUri else bookmark.videoUri,
            videoPath = if (bookmark.videoPath == oldPath) newPath else bookmark.videoPath,
            fileName = newFile.name,
            mediaIdentifier = newFile.name,
          ),
        )
      }
    }
  }

  /**
   * Remove bookmarks whose local video files or content URIs no longer exist on the device.
   * Remote stream bookmarks and bookmarks on temporarily unmounted removable storage are kept.
   * Safe to call off the main thread.
   */
  suspend fun pruneMissingBookmarks(context: Context): Int {
    var removed = 0
    getAllBookmarks().forEach { bookmark ->
      if (!isBookmarkMediaAccessible(context, bookmark)) {
        deleteBookmark(bookmark)
        removed++
      }
    }
    return removed
  }

  private fun isBookmarkMediaAccessible(context: Context, bookmark: BookmarkEntity): Boolean {
    val uri = bookmark.videoUri.toUri()
    val scheme = uri.scheme?.lowercase()
    if (scheme in REMOTE_SCHEMES) return true

    if (scheme == "file" || bookmark.videoPath.startsWith("/")) {
      val path = bookmark.videoPath.takeIf { it.startsWith("/") }
        ?: (if (uri.fragment != null) bookmark.videoUri.removePrefix("file://") else uri.path)
        ?: return false
      // Don't prune bookmarks pointing to an unmounted removable volume (e.g. ejected SD card).
      if (path.startsWith("/storage/") &&
        !path.startsWith("/storage/emulated/") &&
        !path.startsWith("/storage/self/")
      ) {
        val volumeName = path.removePrefix("/storage/").substringBefore("/")
        if (volumeName.isNotEmpty() && !File("/storage/$volumeName").exists()) {
          return true
        }
      }
      return File(path).exists()
    }

    if (scheme == "content") {
      return isContentUriAccessible(context, uri)
    }

    return true
  }

  private fun isContentUriAccessible(context: Context, uri: Uri): Boolean =
    try {
      context.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
    } catch (_: FileNotFoundException) {
      false
    } catch (_: IllegalArgumentException) {
      // MediaProvider throws IllegalArgumentException for some deleted/invalid row IDs.
      false
    } catch (_: SecurityException) {
      // Permission denied (e.g. expired SAF grant); keep DB row conservatively while
      // PlayerActivity still skips unresolvable items.
      true
    } catch (_: Exception) {
      true
    }

  /**
   * Remove thumbnail files in [bookmarksDir] that have no matching bookmark id.
   * Bounded startup sweep; safe to call off the main thread.
   */
  suspend fun sweepOrphanThumbnails(bookmarksDir: File) {
    if (!bookmarksDir.isDirectory) return
    val validIds = getAllBookmarks().mapNotNull { it.id }.toHashSet()
    bookmarksDir.listFiles()?.forEach { file ->
      val id = file.nameWithoutExtension.toIntOrNull()
      if (id == null || id !in validIds) {
        runCatching { file.delete() }
      }
    }
  }

  companion object {
    /** A new bookmark within this window of an existing same-video, same-tag bookmark replaces it. */
    private const val DEDUP_WINDOW_MS = 20_000L

    private val REMOTE_SCHEMES = setOf(
      "http",
      "https",
      "rtsp",
      "rtmp",
      "mms",
      "smb",
      "ftp",
      "ftps",
      "webdav",
      "webdavs",
    )
  }
}

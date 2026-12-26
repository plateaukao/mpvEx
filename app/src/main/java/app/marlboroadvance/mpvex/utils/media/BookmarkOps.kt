package app.marlboroadvance.mpvex.utils.media

import android.content.Context
import android.util.Log
import app.marlboroadvance.mpvex.database.repository.BookmarkRepository
import org.koin.java.KoinJavaComponent.inject

/**
 * Utility for keeping bookmarks in sync when video files are deleted or renamed.
 */
object BookmarkOps {
  private const val TAG = "BookmarkOps"
  private val repository: BookmarkRepository by inject(BookmarkRepository::class.java)

  suspend fun onVideoDeleted(
    filePath: String,
    videoUri: String? = null,
    context: Context? = null,
  ) {
    if (filePath.isBlank() && videoUri.isNullOrBlank()) return

    try {
      repository.deleteBookmarksForVideo(
        videoPath = filePath,
        videoUri = videoUri,
        context = context,
      )
      Log.d(TAG, "Cleaned up bookmarks for deleted video: $filePath")
    } catch (e: Exception) {
      Log.w(TAG, "Failed to clean up bookmarks for $filePath: ${e.message}")
    }
  }

  suspend fun onVideoRenamed(
    oldPath: String,
    newPath: String,
  ) {
    if (oldPath.isBlank() || newPath.isBlank()) return

    try {
      repository.updateBookmarksAfterRename(oldPath, newPath)
      Log.d(TAG, "Updated bookmarks for renamed video: $oldPath -> $newPath")
    } catch (e: Exception) {
      Log.w(TAG, "Failed to update bookmarks for rename $oldPath -> $newPath: ${e.message}")
    }
  }
}

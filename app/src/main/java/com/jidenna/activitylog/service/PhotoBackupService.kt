package com.jidenna.activitylog.service

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

/**
 * Backs up all photos on the phone (camera photos, screenshots, images
 * saved from any app) into the app's own private storage, the same way
 * MediaBackupService does for WhatsApp media, so they survive deletion
 * from the phone's gallery.
 *
 * Uses MediaStore (Android's own index of media on the device) to find
 * images regardless of which app saved them or which folder they're in,
 * rather than guessing specific folder paths.
 */
object PhotoBackupService {

    private val imageExtensions = listOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp")

    fun backupFolder(context: Context): File {
        val dir = File(context.getExternalFilesDir(null), "PhotoBackup")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** Scans the phone's photo index (MediaStore) and copies anything new
     *  into our backup folder. Safe to call often. */
    fun backupOnce(context: Context) {
        if (!hasAllFilesAccess()) return

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val deletedNames = deletedFileNames(context)
                val destDir = backupFolder(context)
                val ownBackupPath = context.getExternalFilesDir(null)?.absolutePath

                val projection = arrayOf(
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.DATA
                )
                val uri: Uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI

                context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                    val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATA)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)

                    while (cursor.moveToNext()) {
                        val path = cursor.getString(dataCol) ?: continue
                        val name = cursor.getString(nameCol) ?: continue
                        val source = File(path)

                        if (!source.exists() || !source.isFile) continue
                        // Never back up our own already-backed-up copies.
                        if (ownBackupPath != null && source.absolutePath.startsWith(ownBackupPath)) continue
                        if (source.extension.lowercase() !in imageExtensions) continue
                        if (name in deletedNames) continue

                        val dest = File(destDir, name)
                        if (!dest.exists() || dest.length() != source.length()) {
                            try {
                                source.copyTo(dest, overwrite = true)
                            } catch (e: Exception) {
                                // skip files that are locked/unreadable, keep going
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                // MediaStore query can fail on some devices/permission states; skip this pass.
            }
        }
    }

    /** Finds and deletes the original image on the phone matching [fileName],
     *  searched via MediaStore so it works regardless of which folder it's in. */
    fun deleteOriginal(context: Context, fileName: String): Boolean {
        if (!hasAllFilesAccess()) return false
        return try {
            val projection = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DATA)
            val selection = "${MediaStore.Images.Media.DISPLAY_NAME} = ?"
            val selectionArgs = arrayOf(fileName)
            var deletedAny = false

            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection, selection, selectionArgs, null
            )?.use { cursor ->
                val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATA)
                while (cursor.moveToNext()) {
                    val path = cursor.getString(dataCol) ?: continue
                    val file = File(path)
                    if (file.exists()) {
                        try {
                            if (file.delete()) deletedAny = true
                        } catch (e: Exception) {
                            // ignore, keep looking
                        }
                    }
                }
            }
            deletedAny
        } catch (e: Exception) {
            false
        }
    }

    /** All backed-up photo files whose lastModified() is at or after [since].
     *  Mirrors MediaBackupService.mediaFilesSince, for digest use later. */
    fun photoFilesSince(context: Context, since: Long): List<File> {
        val dir = backupFolder(context)
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in imageExtensions && it.lastModified() >= since }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    private fun deletedFileNames(context: Context): Set<String> {
        val prefs = context.getSharedPreferences("photo_backup_prefs", Context.MODE_PRIVATE)
        return prefs.getStringSet("deleted_filenames", emptySet()) ?: emptySet()
    }

    private fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }
}

package com.jidenna.activitylog.service

import android.content.Context
import android.os.Build
import android.os.Environment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

/**
 * Copies WhatsApp media into the app's own private storage so it's kept
 * even after the original is deleted from WhatsApp (e.g. disappearing
 * messages, manual deletion, WhatsApp's own auto-cleanup).
 *
 * Also supports deleting the original WhatsApp file when the user deletes
 * it from our gallery, so "delete" in the app means delete from the phone,
 * not just from our backup copy.
 */
object MediaBackupService {

    private val audioExtensions = listOf("opus", "m4a")
    private val videoExtensions = listOf("mp4", "3gp")
    private val imageExtensions = listOf("jpg", "jpeg", "png", "webp")
    private val allExtensions = audioExtensions + videoExtensions + imageExtensions

    private fun sourceRoots(): List<File> = listOf(
        File(Environment.getExternalStorageDirectory(), "WhatsApp/Media/WhatsApp Voice Notes"),
        File(Environment.getExternalStorageDirectory(), "WhatsApp/Media/WhatsApp Video"),
        File(Environment.getExternalStorageDirectory(), "WhatsApp/Media/WhatsApp Images"),
        File(Environment.getExternalStorageDirectory(), "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Voice Notes"),
        File(Environment.getExternalStorageDirectory(), "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Video"),
        File(Environment.getExternalStorageDirectory(), "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images")
    )

    fun backupFolder(context: Context): File {
        val dir = File(context.getExternalFilesDir(null), "WhatsAppBackup")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** Scans WhatsApp's media folders and copies anything new into our backup folder. Safe to call often. */
    fun backupOnce(context: Context) {
        if (!hasAllFilesAccess()) return

        CoroutineScope(Dispatchers.IO).launch {
            val deletedNames = deletedFileNames(context)
            val destDir = backupFolder(context)

            for (root in sourceRoots()) {
                if (!root.exists() || !root.isDirectory) continue
                root.walkTopDown().forEach { f ->
                    if (f.isFile && f.extension.lowercase() in allExtensions) {
                        // Skip anything the user explicitly deleted from the
                        // gallery, so it doesn't silently come back.
                        if (f.name in deletedNames) return@forEach

                        val dest = File(destDir, f.name)
                        if (!dest.exists() || dest.length() != f.length()) {
                            try {
                                f.copyTo(dest, overwrite = true)
                            } catch (e: Exception) {
                                // skip files that are locked/unreadable, keep going
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Finds and deletes the original file in WhatsApp's own media folders
     * matching [fileName]. Returns true if a file was found and deleted.
     * Searches all known source roots since we don't track which one a
     * given backup file came from.
     */
    fun deleteOriginal(context: Context, fileName: String): Boolean {
        if (!hasAllFilesAccess()) return false
        var deletedAny = false
        for (root in sourceRoots()) {
            if (!root.exists() || !root.isDirectory) continue
            root.walkTopDown().forEach { f ->
                if (f.isFile && f.name == fileName) {
                    try {
                        if (f.delete()) deletedAny = true
                    } catch (e: Exception) {
                        // ignore, keep looking in other roots
                    }
                }
            }
        }
        return deletedAny
    }

    /** All backed-up media files whose lastModified() is at or after [since].
     *  Used by the daily digest to attach the day's new WhatsApp media. */
    fun mediaFilesSince(context: Context, since: Long): List<File> {
        val dir = backupFolder(context)
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in allExtensions && it.lastModified() >= since }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    private fun deletedFileNames(context: Context): Set<String> {
        val prefs = context.getSharedPreferences("media_backup_prefs", Context.MODE_PRIVATE)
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

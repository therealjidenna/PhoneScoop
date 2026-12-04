package com.jidenna.activitylog.ui

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.jidenna.activitylog.R
import com.jidenna.activitylog.service.MediaBackupService
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MediaGalleryActivity : AppCompatActivity() {

    private lateinit var listView: ListView
    private lateinit var statusText: TextView
    private val mediaFiles = mutableListOf<File>()
    private var player: MediaPlayer? = null
    private val fmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())

    private val audioExtensions = listOf("opus", "m4a")
    private val videoExtensions = listOf("mp4", "3gp")
    private val imageExtensions = listOf("jpg", "jpeg", "png", "webp")

    private val prefs by lazy { getSharedPreferences("media_gallery_prefs", Context.MODE_PRIVATE) }
    private var lastSeenAtOpen: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_media_gallery)

        listView = findViewById(R.id.media_list)
        statusText = findViewById(R.id.media_status)
        findViewById<Button>(R.id.btn_grant_all_files).setOnClickListener {
            openAllFilesAccessSettings()
        }

        // Read once per visit to this screen, so files stay tagged NEW while
        // you're still browsing — only updated (cleared) when you leave.
        lastSeenAtOpen = prefs.getLong("last_seen_ts", 0L)
    }

    override fun onResume() {
        super.onResume()
        if (hasAllFilesAccess()) {
            MediaBackupService.backupOnce(this)
            loadMedia(preserveScroll = true)
        } else {
            statusText.text = "Needs \"All files access\" permission — tap the button below."
        }
    }

    override fun onPause() {
        super.onPause()
        // Mark everything as "seen" once you leave this screen, so NEW tags
        // only show for files that arrived since your last visit.
        prefs.edit().putLong("last_seen_ts", System.currentTimeMillis()).apply()
    }

    override fun onDestroy() {
        player?.release()
        player = null
        super.onDestroy()
    }

    private fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            intent.data = Uri.parse("package:$packageName")
            startActivity(intent)
        }
    }

    private fun loadMedia(preserveScroll: Boolean) {
        // Capture current scroll position before rebuilding, so the list
        // doesn't jump back to the top every time this runs.
        val firstVisiblePos = if (preserveScroll) listView.firstVisiblePosition else 0
        val topView = listView.getChildAt(0)
        val topOffset = if (preserveScroll && topView != null) topView.top else 0

        mediaFiles.clear()
        // Read from our own backup folder, not the live WhatsApp folder,
        // so files still show even after being deleted from WhatsApp.
        val backupDir = MediaBackupService.backupFolder(this)
        val allExtensions = audioExtensions + videoExtensions + imageExtensions

        if (backupDir.exists() && backupDir.isDirectory) {
            backupDir.listFiles()?.forEach { f ->
                if (f.isFile && f.extension.lowercase() in allExtensions) {
                    mediaFiles.add(f)
                }
            }
        }

        mediaFiles.sortByDescending { it.lastModified() }

        if (mediaFiles.isEmpty()) {
            statusText.text = "No WhatsApp voice notes, videos, or images found yet. Open this screen again after new media arrives."
        } else {
            statusText.text = "${mediaFiles.size} file(s) saved"
        }

        val labels = mediaFiles.map { f ->
            val time = fmt.format(Date(f.lastModified()))
            val ext = f.extension.lowercase()
            val kind = when {
                ext in audioExtensions -> "🎤 Voice"
                ext in videoExtensions -> "🎬 Video"
                ext in imageExtensions -> "🖼 Image"
                else -> "📄 File"
            }
            val isNew = f.lastModified() > lastSeenAtOpen
            val newTag = if (isNew) "🆕 " else ""
            "$newTag$kind — $time\n${f.name}"
        }

        listView.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)

        listView.setOnItemClickListener { _, _, position, _ ->
            val file = mediaFiles[position]
            val ext = file.extension.lowercase()
            when {
                ext in audioExtensions -> playAudio(file)
                ext in videoExtensions -> openViewer(file, "video")
                ext in imageExtensions -> openViewer(file, "image")
            }
        }

        listView.setOnItemLongClickListener { _, _, position, _ ->
            showFileOptions(mediaFiles[position])
            true
        }

        if (preserveScroll) {
            listView.post { listView.setSelectionFromTop(firstVisiblePos, topOffset) }
        }
    }

    private fun showFileOptions(file: File) {
        AlertDialog.Builder(this)
            .setTitle(file.name)
            .setItems(arrayOf("Share", "Delete", "Cancel")) { dialog, which ->
                when (which) {
                    0 -> shareFile(file)
                    1 -> confirmDelete(file)
                }
                dialog.dismiss()
            }
            .show()
    }

    private fun shareFile(file: File) {
        val uri: Uri = FileProvider.getUriForFile(this, "com.jidenna.activitylog.fileprovider", file)
        val mimeType = when (file.extension.lowercase()) {
            in audioExtensions -> "audio/*"
            in videoExtensions -> "video/*"
            in imageExtensions -> "image/*"
            else -> "*/*"
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        try {
            startActivity(Intent.createChooser(intent, "Share via"))
        } catch (e: Exception) {
            Toast.makeText(this, "No app found to share this file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDelete(file: File) {
        AlertDialog.Builder(this)
            .setTitle("Delete this file?")
            .setMessage(file.name)
            .setPositiveButton("Delete") { _, _ ->
                val deleted = try { file.delete() } catch (e: Exception) { false }
                if (deleted) {
                    Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show()
                    loadMedia(preserveScroll = true)
                } else {
                    Toast.makeText(this, "Couldn't delete this file", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun playAudio(file: File) {
        player?.release()
        player = MediaPlayer().apply {
            setDataSource(file.absolutePath)
            setOnPreparedListener { start() }
            setOnCompletionListener { Toast.makeText(this@MediaGalleryActivity, "Finished playing", Toast.LENGTH_SHORT).show() }
            prepareAsync()
        }
        Toast.makeText(this, "Playing ${file.name}", Toast.LENGTH_SHORT).show()
    }

    private fun openViewer(file: File, type: String) {
        val intent = Intent(this, MediaViewerActivity::class.java).apply {
            putExtra(MediaViewerActivity.EXTRA_FILE_PATH, file.absolutePath)
            putExtra(MediaViewerActivity.EXTRA_MEDIA_TYPE, type)
        }
        startActivity(intent)
    }
}

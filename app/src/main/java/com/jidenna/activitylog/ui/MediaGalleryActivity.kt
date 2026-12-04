package com.jidenna.activitylog.ui

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.widget.AbsListView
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

    private val MENU_SHARE = 1
    private val MENU_DELETE = 2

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

        listView.choiceMode = ListView.CHOICE_MODE_MULTIPLE_MODAL
        listView.setMultiChoiceModeListener(object : AbsListView.MultiChoiceModeListener {
            override fun onItemCheckedStateChanged(
                mode: ActionMode, position: Int, id: Long, checked: Boolean
            ) {
                val count = listView.checkedItemCount
                mode.title = "$count selected"
            }

            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(Menu.NONE, MENU_SHARE, 0, "Share")
                menu.add(Menu.NONE, MENU_DELETE, 1, "Delete")
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                val checkedPositions = listView.checkedItemPositions
                val selectedFiles = mutableListOf<File>()
                for (i in 0 until checkedPositions.size()) {
                    if (checkedPositions.valueAt(i)) {
                        selectedFiles.add(mediaFiles[checkedPositions.keyAt(i)])
                    }
                }
                when (item.itemId) {
                    MENU_SHARE -> shareFiles(selectedFiles)
                    MENU_DELETE -> confirmDeleteMultiple(selectedFiles)
                }
                mode.finish()
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) {}
        })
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
            statusText.text = "${mediaFiles.size} file(s) saved. Long-press to select."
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

        listView.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_multiple_choice, labels)

        listView.setOnItemClickListener { _, _, position, _ ->
            // Only fires for a plain tap outside selection mode (the list
            // intercepts taps for checking items while a selection is active).
            val file = mediaFiles[position]
            val ext = file.extension.lowercase()
            when {
                ext in audioExtensions -> playAudio(file)
                ext in videoExtensions -> openViewer(file, "video")
                ext in imageExtensions -> openViewer(file, "image")
            }
        }

        if (preserveScroll) {
            listView.post { listView.setSelectionFromTop(firstVisiblePos, topOffset) }
        }
    }

    private fun mimeTypeFor(file: File): String {
        return when (file.extension.lowercase()) {
            in audioExtensions -> "audio/*"
            in videoExtensions -> "video/*"
            in imageExtensions -> "image/*"
            else -> "*/*"
        }
    }

    private fun shareFiles(files: List<File>) {
        if (files.isEmpty()) return
        val uris = ArrayList<Uri>()
        files.forEach { f ->
            uris.add(FileProvider.getUriForFile(this, "com.jidenna.activitylog.fileprovider", f))
        }
        val distinctTypes = files.map { mimeTypeFor(it) }.distinct()
        val mimeType = if (distinctTypes.size == 1) distinctTypes.first() else "*/*"

        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = mimeType
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        try {
            startActivity(Intent.createChooser(intent, "Share via"))
        } catch (e: Exception) {
            Toast.makeText(this, "No app found to share these files", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDeleteMultiple(files: List<File>) {
        if (files.isEmpty()) return
        val message = if (files.size == 1) files[0].name else "${files.size} files"
        AlertDialog.Builder(this)
            .setTitle("Delete?")
            .setMessage(message)
            .setPositiveButton("Delete") { _, _ -> deleteFiles(files) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun deleteFiles(files: List<File>) {
        var successCount = 0
        val deletedNames = mutableListOf<String>()
        files.forEach { f ->
            val name = f.name
            val backupDeleted = try { f.delete() } catch (e: Exception) { false }
            // Also delete the original from WhatsApp's own folder, not just
            // our backup copy, so it's actually gone from the phone.
            val originalDeleted = MediaBackupService.deleteOriginal(this, name)
            if (backupDeleted || originalDeleted) {
                successCount++
                deletedNames.add(name)
            }
        }
        if (deletedNames.isNotEmpty()) {
            markAsDeleted(deletedNames)
        }
        Toast.makeText(this, "Deleted $successCount file(s)", Toast.LENGTH_SHORT).show()
        loadMedia(preserveScroll = true)
    }

    /** Records deleted filenames in shared prefs so MediaBackupService can
     *  skip re-copying them from WhatsApp's live folder on the next backup
     *  pass, instead of silently restoring what you just deleted. */
    private fun markAsDeleted(fileNames: List<String>) {
        val backupPrefs = getSharedPreferences("media_backup_prefs", Context.MODE_PRIVATE)
        val current = backupPrefs.getStringSet("deleted_filenames", emptySet()) ?: emptySet()
        val updated = HashSet(current)
        updated.addAll(fileNames)
        backupPrefs.edit().putStringSet("deleted_filenames", updated).apply()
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

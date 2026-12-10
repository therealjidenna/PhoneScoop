package com.jidenna.activitylog.ui

import android.content.Context
import android.content.Intent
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
import com.jidenna.activitylog.service.PhotoBackupService
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PhotoGalleryActivity : AppCompatActivity() {

    private lateinit var listView: ListView
    private lateinit var statusText: TextView
    private val photoFiles = mutableListOf<File>()
    private val fmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())

    private val prefs by lazy { getSharedPreferences("photo_gallery_prefs", Context.MODE_PRIVATE) }
    private var lastSeenAtOpen: Long = 0L

    private val MENU_SHARE = 1
    private val MENU_DELETE = 2

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_photo_gallery)

        listView = findViewById(R.id.photo_list)
        statusText = findViewById(R.id.photo_status)
        findViewById<Button>(R.id.btn_grant_all_files_photo).setOnClickListener {
            openAllFilesAccessSettings()
        }

        lastSeenAtOpen = prefs.getLong("last_seen_ts", 0L)

        listView.choiceMode = ListView.CHOICE_MODE_MULTIPLE_MODAL
        listView.setMultiChoiceModeListener(object : AbsListView.MultiChoiceModeListener {
            override fun onItemCheckedStateChanged(
                mode: ActionMode, position: Int, id: Long, checked: Boolean
            ) {
                mode.title = "${listView.checkedItemCount} selected"
            }

            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(Menu.NONE, MENU_SHARE, 0, "Share")
                menu.add(Menu.NONE, MENU_DELETE, 1, "Delete")
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                val checkedPositions = listView.checkedItemPositions
                val selected = mutableListOf<File>()
                for (i in 0 until checkedPositions.size()) {
                    if (checkedPositions.valueAt(i)) {
                        selected.add(photoFiles[checkedPositions.keyAt(i)])
                    }
                }
                when (item.itemId) {
                    MENU_SHARE -> shareFiles(selected)
                    MENU_DELETE -> confirmDeleteMultiple(selected)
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
            PhotoBackupService.backupOnce(this)
            loadPhotos(preserveScroll = true)
        } else {
            statusText.text = "Needs \"All files access\" permission — tap the button below."
        }
    }

    override fun onPause() {
        super.onPause()
        prefs.edit().putLong("last_seen_ts", System.currentTimeMillis()).apply()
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

    private fun loadPhotos(preserveScroll: Boolean) {
        val firstVisiblePos = if (preserveScroll) listView.firstVisiblePosition else 0
        val topView = listView.getChildAt(0)
        val topOffset = if (preserveScroll && topView != null) topView.top else 0

        photoFiles.clear()
        val backupDir = PhotoBackupService.backupFolder(this)
        if (backupDir.exists() && backupDir.isDirectory) {
            backupDir.listFiles()?.forEach { f ->
                if (f.isFile) photoFiles.add(f)
            }
        }
        photoFiles.sortByDescending { it.lastModified() }

        statusText.text = if (photoFiles.isEmpty()) {
            "No photos backed up yet. Open this screen again after new photos arrive."
        } else {
            "${photoFiles.size} photo(s) saved. Long-press to select."
        }

        val labels = photoFiles.map { f ->
            val time = fmt.format(Date(f.lastModified()))
            val isNew = f.lastModified() > lastSeenAtOpen
            val newTag = if (isNew) "🆕 " else ""
            "$newTag🖼 Photo — $time\n${f.name}"
        }

        listView.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_multiple_choice, labels)

        listView.setOnItemClickListener { _, _, position, _ ->
            val file = photoFiles[position]
            val intent = Intent(this, MediaViewerActivity::class.java).apply {
                putExtra(MediaViewerActivity.EXTRA_FILE_PATH, file.absolutePath)
                putExtra(MediaViewerActivity.EXTRA_MEDIA_TYPE, "image")
            }
            startActivity(intent)
        }

        if (preserveScroll) {
            listView.post { listView.setSelectionFromTop(firstVisiblePos, topOffset) }
        }
    }

    private fun shareFiles(files: List<File>) {
        if (files.isEmpty()) return
        val uris = ArrayList<Uri>()
        files.forEach { f ->
            uris.add(FileProvider.getUriForFile(this, "com.jidenna.activitylog.fileprovider", f))
        }
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        try {
            startActivity(Intent.createChooser(intent, "Share via"))
        } catch (e: Exception) {
            Toast.makeText(this, "No app found to share these photos", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDeleteMultiple(files: List<File>) {
        if (files.isEmpty()) return
        val message = if (files.size == 1) files[0].name else "${files.size} photos"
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
            val originalDeleted = PhotoBackupService.deleteOriginal(this, name)
            if (backupDeleted || originalDeleted) {
                successCount++
                deletedNames.add(name)
            }
        }
        if (deletedNames.isNotEmpty()) markAsDeleted(deletedNames)
        Toast.makeText(this, "Deleted $successCount photo(s)", Toast.LENGTH_SHORT).show()
        loadPhotos(preserveScroll = true)
    }

    private fun markAsDeleted(fileNames: List<String>) {
        val backupPrefs = getSharedPreferences("photo_backup_prefs", Context.MODE_PRIVATE)
        val current = backupPrefs.getStringSet("deleted_filenames", emptySet()) ?: emptySet()
        val updated = HashSet(current)
        updated.addAll(fileNames)
        backupPrefs.edit().putStringSet("deleted_filenames", updated).apply()
    }
}

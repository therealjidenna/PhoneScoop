package com.jidenna.activitylog.ui

import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import com.jidenna.activitylog.R
import java.io.File

/**
 * Shows a saved WhatsApp image or video inside the app itself, instead of
 * handing off to an external gallery/player app via ACTION_VIEW.
 */
class MediaViewerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FILE_PATH = "file_path"
        const val EXTRA_MEDIA_TYPE = "media_type" // "image" or "video"
    }

    private var videoView: VideoView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_media_viewer)

        val path = intent.getStringExtra(EXTRA_FILE_PATH)
        val type = intent.getStringExtra(EXTRA_MEDIA_TYPE)
        val imageView = findViewById<ImageView>(R.id.viewer_image)
        videoView = findViewById(R.id.viewer_video)

        if (path == null) {
            Toast.makeText(this, "File not found", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val file = File(path)
        if (!file.exists()) {
            Toast.makeText(this, "File no longer exists", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        when (type) {
            "video" -> {
                imageView.visibility = View.GONE
                videoView?.visibility = View.VISIBLE
                videoView?.let { vv ->
                    val controller = MediaController(this)
                    controller.setAnchorView(vv)
                    vv.setMediaController(controller)
                    vv.setVideoURI(Uri.fromFile(file))
                    vv.setOnPreparedListener { it.start() }
                    vv.setOnErrorListener { _, _, _ ->
                        Toast.makeText(this, "Couldn't play this video", Toast.LENGTH_SHORT).show()
                        true
                    }
                }
            }
            "image" -> {
                videoView?.visibility = View.GONE
                imageView.visibility = View.VISIBLE
                imageView.setImageURI(Uri.fromFile(file))
            }
            else -> {
                Toast.makeText(this, "Unsupported media type", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    override fun onDestroy() {
        videoView?.stopPlayback()
        super.onDestroy()
    }
}

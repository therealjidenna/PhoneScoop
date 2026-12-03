package com.jidenna.activitylog.ui

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.jidenna.activitylog.R
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * Shows how long you've spent in each app today, using Android's own
 * UsageStatsManager (the same source Digital Wellbeing reads from) rather
 * than a custom tracker. No background service needed — this reads totals
 * on demand whenever the screen is opened.
 */
class AppUsageActivity : AppCompatActivity() {

    private lateinit var listView: ListView
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_usage_stats)

        listView = findViewById(R.id.usage_list)
        statusText = findViewById(R.id.usage_status)
        findViewById<Button>(R.id.btn_grant_usage).setOnClickListener {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasUsageAccess()) {
            loadUsage()
        } else {
            statusText.text = "Needs \"Usage access\" permission — tap the button below."
            listView.adapter = null
        }
    }

    private fun hasUsageAccess(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun loadUsage() {
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val pm = packageManager

        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val startOfDay = cal.timeInMillis
        val now = System.currentTimeMillis()

        // INTERVAL_BEST can return several entries per package across the
        // range; sum them so each app's total is correct, not just its last bucket.
        val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_BEST, startOfDay, now)
        val totals = LinkedHashMap<String, Long>()
        stats?.forEach { stat ->
            val existing = totals[stat.packageName] ?: 0L
            totals[stat.packageName] = existing + stat.totalTimeInForeground
        }

        val sorted = totals.entries
            .filter { it.value > 0L }
            .sortedByDescending { it.value }

        statusText.text = if (sorted.isEmpty()) {
            "No usage recorded yet today."
        } else {
            "Time spent today"
        }

        val labels = sorted.map { (pkg, millis) ->
            val label = try {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            } catch (e: Exception) {
                pkg
            }
            "$label — ${formatDuration(millis)}"
        }

        listView.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
    }

    private fun formatDuration(millis: Long): String {
        val totalMinutes = TimeUnit.MILLISECONDS.toMinutes(millis)
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return when {
            hours > 0 -> "${hours}h ${minutes}m"
            minutes > 0 -> "${minutes}m"
            else -> "<1m"
        }
    }
}

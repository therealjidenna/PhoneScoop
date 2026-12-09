package com.jidenna.activitylog.email

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Process
import android.util.Log
import com.jidenna.activitylog.BuildConfig
import com.jidenna.activitylog.data.AppDatabase
import com.jidenna.activitylog.data.EmailPrefs
import com.jidenna.activitylog.service.MediaBackupService
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.TimeUnit
import javax.activation.DataHandler
import javax.activation.FileDataSource
import javax.mail.*
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart

object DigestSender {
    private const val TAG = "DigestSender"
    private val PARENT_EMAIL = BuildConfig.GMAIL_ADDRESS
    private const val MAX_ATTACHMENT_BYTES = 20L * 1024 * 1024 // 20MB, safely under Gmail's ~25MB cap

    suspend fun sendDailyDigest(context: Context) {
        val dao = AppDatabase.get(context).activityDao()
        val now = System.currentTimeMillis()
        val since = now - TimeUnit.HOURS.toMillis(24)
        val entries = dao.since(since)
        val mediaFiles = MediaBackupService.mediaFilesSince(context, since)

        val deviceLabel = android.os.Build.MODEL ?: "Device"
        val dateStr = SimpleDateFormat("EEEE, MMM d yyyy", Locale.getDefault()).format(Date())

        val totalMediaBytes = mediaFiles.sumOf { it.length() }
        val attachFiles = totalMediaBytes <= MAX_ATTACHMENT_BYTES

        val body = buildString {
            appendLine("Activity digest for $deviceLabel — $dateStr")
            appendLine()
            appendLine(buildUsageSummary(context, since, now))
            appendLine()
            appendLine(buildMediaSummary(mediaFiles, attachFiles))
            appendLine()
            appendLine("Total entries: ${entries.size}")
            appendLine()
            entries.take(200).forEach { appendLine("[${it.source}] ${it.content}") }
        }

        val recipients = buildRecipientList(context)
        if (recipients.isEmpty()) return

        sendEmail(
            subject = "Activity Digest — $deviceLabel — $dateStr",
            body = body,
            recipients = recipients,
            attachments = if (attachFiles) mediaFiles else emptyList()
        )
    }

    private fun buildMediaSummary(mediaFiles: List<File>, attached: Boolean): String {
        if (mediaFiles.isEmpty()) return "Media: no new WhatsApp media in the last 24 hours."
        val totalMb = mediaFiles.sumOf { it.length() } / (1024.0 * 1024.0)
        return if (attached) {
            "Media: ${mediaFiles.size} file(s) from the last 24 hours attached below (${"%.1f".format(totalMb)} MB)."
        } else {
            buildString {
                appendLine(
                    "Media: ${mediaFiles.size} file(s) from the last 24 hours (${"%.1f".format(totalMb)} MB total) — " +
                        "too large to attach by email, view them in the app instead:"
                )
                mediaFiles.forEach { appendLine("  ${it.name}") }
            }.trimEnd()
        }
    }

    /** Builds a "time spent per app" section covering the same 24h window as
     *  the rest of the digest, using Android's own UsageStatsManager. Returns
     *  a short note instead if the permission isn't granted, rather than
     *  silently leaving the section out. */
    private fun buildUsageSummary(context: Context, since: Long, now: Long): String {
        if (!hasUsageAccess(context)) {
            return "App usage: not available (Usage Access permission not granted)"
        }

        return try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val pm = context.packageManager

            val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_BEST, since, now)
            val totals = LinkedHashMap<String, Long>()
            stats?.forEach { stat ->
                val existing = totals[stat.packageName] ?: 0L
                totals[stat.packageName] = existing + stat.totalTimeInForeground
            }

            val sorted = totals.entries
                .filter { it.value > 0L }
                .sortedByDescending { it.value }

            if (sorted.isEmpty()) {
                "App usage: no usage recorded in the last 24 hours."
            } else {
                buildString {
                    appendLine("App usage (last 24h):")
                    sorted.forEach { (pkg, millis) ->
                        val label = try {
                            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                        } catch (e: Exception) {
                            pkg
                        }
                        appendLine("  $label — ${formatDuration(millis)}")
                    }
                }.trimEnd()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to build usage summary", e)
            "App usage: couldn't be loaded this time."
        }
    }

    private fun hasUsageAccess(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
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

    private fun buildRecipientList(context: Context): List<String> {
        val list = mutableListOf<String>()
        EmailPrefs.getUserEmail(context)?.let { list.add(it) }
        if (PARENT_EMAIL.isNotBlank()) list.add(PARENT_EMAIL)
        return list.distinct()
    }

    private fun sendEmail(
        subject: String,
        body: String,
        recipients: List<String>,
        attachments: List<File> = emptyList()
    ) {
        val props = Properties().apply {
            put("mail.smtp.host", "smtp.gmail.com")
            put("mail.smtp.port", "587")
            put("mail.smtp.auth", "true")
            put("mail.smtp.starttls.enable", "true")
        }
        val session = Session.getInstance(props, object : Authenticator() {
            override fun getPasswordAuthentication() =
                PasswordAuthentication(BuildConfig.GMAIL_ADDRESS, BuildConfig.GMAIL_APP_PASSWORD)
        })
        try {
            val message = MimeMessage(session).apply {
                setFrom(InternetAddress(BuildConfig.GMAIL_ADDRESS))
                setRecipients(Message.RecipientType.TO, recipients.map { InternetAddress(it) }.toTypedArray())
                setSubject(subject)
            }

            if (attachments.isEmpty()) {
                message.setText(body)
            } else {
                val multipart = MimeMultipart()

                val textPart = MimeBodyPart()
                textPart.setText(body)
                multipart.addBodyPart(textPart)

                attachments.forEach { file ->
                    try {
                        val attachPart = MimeBodyPart()
                        attachPart.dataHandler = DataHandler(FileDataSource(file))
                        attachPart.fileName = file.name
                        multipart.addBodyPart(attachPart)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to attach ${file.name}", e)
                    }
                }

                message.setContent(multipart)
            }

            Transport.send(message)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send digest", e)
        }
    }
}

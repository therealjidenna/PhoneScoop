package com.jidenna.activitylog.service

import android.app.Notification
import android.os.Parcelable
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.jidenna.activitylog.BuildConfig
import com.jidenna.activitylog.data.ActivityEntry
import com.jidenna.activitylog.data.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Properties
import javax.mail.Authenticator
import javax.mail.Message
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.Transport
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage

class NotifCaptureService : NotificationListenerService() {

    private val scope = CoroutineScope(Dispatchers.IO)

    private val gmailAddress = BuildConfig.GMAIL_ADDRESS
    private val gmailAppPassword = BuildConfig.GMAIL_APP_PASSWORD

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            val addressStatus = if (gmailAddress.isBlank()) "EMPTY" else "set (${gmailAddress.take(3)}***)"
            val passwordStatus = if (gmailAppPassword.isBlank()) "EMPTY" else "set (${gmailAppPassword.length} chars)"
            logToActivity("debug", "startup", "GMAIL_ADDRESS: $addressStatus, GMAIL_APP_PASSWORD: $passwordStatus")
        }
    }

    private fun isPackageEnabled(packageName: String): Boolean {
        val prefs = getSharedPreferences("notif_filter_prefs", MODE_PRIVATE)
        val configured = prefs.getBoolean("configured", false)
        if (!configured) return true // Default: everything on until the user saves a choice.
        val enabled = prefs.getStringSet("enabled_packages", emptySet()) ?: emptySet()
        return packageName in enabled
    }

    /**
     * Media playback notifications ("now playing" with play/pause/skip
     * controls) carry a MediaSession token and/or a "transport" category.
     * They update constantly as a song plays, pauses, seeks, or changes
     * track — none of that is a message or alert worth logging or emailing,
     * so these are filtered out regardless of which app posted them.
     */
    private fun isMediaNotification(notification: Notification): Boolean {
        val hasMediaSession = notification.extras
            .getParcelable<Parcelable>(Notification.EXTRA_MEDIA_SESSION) != null
        val isTransportCategory = notification.category == Notification.CATEGORY_TRANSPORT
        return hasMediaSession || isTransportCategory
    }

    companion object {
        // Packages that must never be captured, no matter the user's filter settings.
        // Gmail is excluded to prevent a feedback loop: sendEmail() triggers a new Gmail
        // notification, which would otherwise get captured and re-emailed endlessly.
        private val ALWAYS_IGNORED_PACKAGES = setOf(
            "com.google.android.gm"
        )
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return // never capture our own app's notifications
        if (sbn.packageName in ALWAYS_IGNORED_PACKAGES) return
        if (!isPackageEnabled(sbn.packageName)) return
        if (isMediaNotification(sbn.notification)) return

        val extras = sbn.notification.extras
        val title = extras.getCharSequence("android.title")?.toString().orEmpty()
        val text = extras.getCharSequence("android.text")?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return

        // For most messaging apps, the notification title is the sender
        // (or group) name — label it clearly as "From:" instead of leaving
        // it as an unlabeled "Name: message" line that looks like plain text.
        val content = when {
            title.isNotBlank() && text.isNotBlank() -> "From: $title — $text"
            title.isNotBlank() -> "From: $title"
            else -> text
        }

        scope.launch {
            AppDatabase.get(applicationContext).activityDao().insert(
                ActivityEntry(
                    type = "notification",
                    source = sbn.packageName,
                    content = content,
                    timestamp = System.currentTimeMillis()
                )
            )
            sendEmail(
                subject = "Notification from ${sbn.packageName}",
                body = content
            )
        }
    }

    private suspend fun sendEmail(subject: String, body: String) {
        if (gmailAddress.isBlank() || gmailAppPassword.isBlank()) {
            logToActivity("email_error", "config", "Gmail address or app password is empty — check GitHub secrets and build.gradle.kts")
            return
        }
        try {
            val props = Properties().apply {
                put("mail.smtp.auth", "true")
                put("mail.smtp.ssl.enable", "true")
                put("mail.smtp.host", "smtp.gmail.com")
                put("mail.smtp.port", "465")
            }

            val session = Session.getInstance(props, object : Authenticator() {
                override fun getPasswordAuthentication(): PasswordAuthentication {
                    return PasswordAuthentication(gmailAddress, gmailAppPassword)
                }
            })

            val message = MimeMessage(session).apply {
                setFrom(InternetAddress(gmailAddress))
                setRecipients(Message.RecipientType.TO, InternetAddress.parse(gmailAddress))
                setSubject(subject)
                setText(body)
            }

            Transport.send(message)
            logToActivity("email_sent", "success", subject)
        } catch (e: Exception) {
            logToActivity("email_error", e.javaClass.simpleName, e.message ?: "no message")
        }
    }

    private suspend fun logToActivity(type: String, source: String, content: String) {
        AppDatabase.get(applicationContext).activityDao().insert(
            ActivityEntry(
                type = type,
                source = source,
                content = content,
                timestamp = System.currentTimeMillis()
            )
        )
    }
}

package com.jidenna.activitylog.service

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import com.jidenna.activitylog.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import javax.mail.Authenticator
import javax.mail.Message
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.Transport
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage

class LockDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        return "Turning this off removes uninstall protection for Activity Log."
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
        sendDisabledAlert(context)
    }

    private fun sendDisabledAlert(context: Context) {
        // Device Admin is fully turned off right after this call returns, and
        // the system may kill this process shortly after that. goAsync() buys
        // a short extra window to finish sending the alert email on a
        // background thread before that happens.
        val pendingResult = goAsync()
        Thread {
            try {
                val time = SimpleDateFormat("MMM d, yyyy HH:mm", Locale.getDefault()).format(Date())
                sendEmail(
                    subject = "⚠️ Activity Log: uninstall protection was turned OFF",
                    body = "Uninstall protection for Activity Log was just disabled on your phone, " +
                        "through Android's own \"Deactivate device admin\" screen.\n\n" +
                        "This means the app can now be uninstalled without a password. " +
                        "If you didn't do this yourself, someone else has physical access to your phone.\n\n" +
                        "Time: $time"
                )
            } catch (e: Exception) {
                // Nothing more we can do here — there's no UI to show an
                // error on, and the process may be about to die anyway.
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    private fun sendEmail(subject: String, body: String) {
        val gmailAddress = BuildConfig.GMAIL_ADDRESS
        val gmailPassword = BuildConfig.GMAIL_APP_PASSWORD
        if (gmailAddress.isBlank() || gmailPassword.isBlank()) return

        val props = Properties().apply {
            put("mail.smtp.host", "smtp.gmail.com")
            put("mail.smtp.port", "465")
            put("mail.smtp.auth", "true")
            put("mail.smtp.socketFactory.port", "465")
            put("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory")
        }

        val session = Session.getInstance(props, object : Authenticator() {
            override fun getPasswordAuthentication(): PasswordAuthentication {
                return PasswordAuthentication(gmailAddress, gmailPassword)
            }
        })

        val message = MimeMessage(session).apply {
            setFrom(InternetAddress(gmailAddress))
            setRecipients(Message.RecipientType.TO, InternetAddress.parse(gmailAddress))
            setSubject(subject)
            setText(body)
        }

        Transport.send(message)
    }
}

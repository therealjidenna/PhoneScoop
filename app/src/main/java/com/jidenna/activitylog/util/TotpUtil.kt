package com.jidenna.activitylog.util

import android.content.Context
import com.jidenna.activitylog.BuildConfig
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Time-based one-time code (TOTP, RFC 6238 — the same algorithm behind
 * Google Authenticator/Authy). Gates first-time access to the app: on a
 * fresh install, the real owner enters the current 6-digit code shown by
 * their authenticator app (which holds the same secret, set up once).
 * Nobody else can generate a valid code without that secret, so getting a
 * copy of the installed APK alone isn't enough to use the app.
 *
 * Reinstalling the app clears the "unlocked" flag (it's stored in this
 * app's own data, wiped on uninstall), so a fresh install always needs a
 * fresh code — and since the code is time-based, it's naturally different
 * from whatever code was used last time.
 */
object TotpUtil {
    private const val PREFS = "lock_prefs"
    private const val KEY_TOTP_UNLOCKED = "totp_unlocked"
    private const val PERIOD_SECONDS = 30L
    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun isUnlocked(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_TOTP_UNLOCKED, false)
    }

    /** Checks the entered code against the current time step and one step on
     *  either side (±30s), to allow for clock drift or a slow typist. */
    fun verifyCode(context: Context, inputCode: String): Boolean {
        val secret = BuildConfig.TOTP_SECRET
        if (secret.isBlank()) return false

        val cleaned = inputCode.trim()
        if (cleaned.length != 6 || cleaned.any { !it.isDigit() }) return false

        val currentStep = (System.currentTimeMillis() / 1000L) / PERIOD_SECONDS
        for (offset in -1..1) {
            if (generateCode(secret, currentStep + offset) == cleaned) {
                markUnlocked(context)
                return true
            }
        }
        return false
    }

    private fun markUnlocked(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_TOTP_UNLOCKED, true)
            .apply()
    }

    private fun generateCode(secretBase32: String, timeStep: Long): String {
        val key = base32Decode(secretBase32)
        val data = ByteArray(8)
        var value = timeStep
        for (i in 7 downTo 0) {
            data[i] = (value and 0xFF).toByte()
            value = value ushr 8
        }

        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        val hash = mac.doFinal(data)

        val offset = hash[hash.size - 1].toInt() and 0xF
        val binary = ((hash[offset].toInt() and 0x7F) shl 24) or
            ((hash[offset + 1].toInt() and 0xFF) shl 16) or
            ((hash[offset + 2].toInt() and 0xFF) shl 8) or
            (hash[offset + 3].toInt() and 0xFF)

        val otp = binary % 1_000_000
        return otp.toString().padStart(6, '0')
    }

    private fun base32Decode(base32: String): ByteArray {
        val clean = base32.uppercase().replace("=", "").replace(" ", "")
        var bits = 0
        var value = 0
        val output = ArrayList<Byte>()
        for (c in clean) {
            val idx = BASE32_ALPHABET.indexOf(c)
            if (idx < 0) continue
            value = (value shl 5) or idx
            bits += 5
            if (bits >= 8) {
                bits -= 8
                output.add(((value shr bits) and 0xFF).toByte())
            }
        }
        return output.toByteArray()
    }
}

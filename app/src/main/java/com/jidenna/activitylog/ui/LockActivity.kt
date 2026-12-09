package com.jidenna.activitylog.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.jidenna.activitylog.R
import com.jidenna.activitylog.util.PasswordUtil
import com.jidenna.activitylog.util.TotpUtil

class LockActivity : AppCompatActivity() {

    private lateinit var passwordField: EditText
    private lateinit var confirmField: EditText
    private lateinit var errorText: TextView
    private lateinit var actionButton: Button
    private var settingUp = false
    private var awaitingTotp = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_lock)

        passwordField = findViewById(R.id.password_field)
        confirmField = findViewById(R.id.confirm_field)
        errorText = findViewById(R.id.error_text)
        actionButton = findViewById(R.id.action_button)

        if (!TotpUtil.isUnlocked(this)) {
            showTotpStage()
        } else {
            showPasswordStage()
        }

        actionButton.setOnClickListener {
            if (awaitingTotp) onSubmitTotp() else onSubmitPassword()
        }
    }

    /** First gate on a fresh install: a time-based code only the real owner
     *  can generate, via an authenticator app holding the same secret. This
     *  runs before the password screen below, so nobody else ever reaches
     *  the point of being able to set their own password. */
    private fun showTotpStage() {
        awaitingTotp = true
        errorText.visibility = View.GONE
        confirmField.visibility = View.GONE
        passwordField.text.clear()
        passwordField.hint = "Enter unlock code"
        actionButton.text = "Verify Code"
    }

    private fun onSubmitTotp() {
        val code = passwordField.text.toString().trim()
        if (code.isBlank()) {
            showError("Enter the unlock code")
            return
        }
        if (TotpUtil.verifyCode(this, code)) {
            awaitingTotp = false
            errorText.visibility = View.GONE
            showPasswordStage()
        } else {
            showError("Incorrect or expired code")
            passwordField.text.clear()
        }
    }

    private fun showPasswordStage() {
        awaitingTotp = false
        passwordField.text.clear()
        settingUp = !PasswordUtil.hasPassword(this)
        if (settingUp) {
            confirmField.visibility = View.VISIBLE
            passwordField.hint = "New password"
            actionButton.text = "Set Password"
        } else {
            confirmField.visibility = View.GONE
            passwordField.hint = "Password"
            actionButton.text = "Unlock"
        }
    }

    private fun onSubmitPassword() {
        val password = passwordField.text.toString()
        if (password.isBlank()) {
            showError("Enter a password")
            return
        }

        if (settingUp) {
            val confirm = confirmField.text.toString()
            if (password != confirm) {
                showError("Passwords don't match")
                confirmField.text.clear()
                return
            }
            PasswordUtil.setPassword(this, password)
            proceed()
        } else {
            if (PasswordUtil.checkPassword(this, password)) {
                proceed()
            } else {
                showError("Incorrect password")
                passwordField.text.clear()
            }
        }
    }

    private fun showError(message: String) {
        errorText.text = message
        errorText.visibility = View.VISIBLE
    }

    private fun proceed() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}

package dev.opencode.usagewidget

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class ConfigActivity : Activity() {

    @Volatile
    private var loginAttempt = 0
    private var codeText = ""

    private lateinit var openAiStatus: TextView
    private lateinit var openAiLoginBox: LinearLayout
    private lateinit var openAiCode: TextView
    private lateinit var openAiWaiting: TextView
    private lateinit var openAiOpenBrowser: Button
    private lateinit var openAiCopyCode: Button
    private lateinit var openAiCancelLogin: Button
    private lateinit var openAiLoginButton: Button
    private lateinit var openAiLogoutButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_config)

        val input = findViewById<EditText>(R.id.api_key_input)
        val showKey = findViewById<CheckBox>(R.id.show_key)
        val saveButton = findViewById<Button>(R.id.save_button)
        val clearButton = findViewById<Button>(R.id.clear_button)

        input.setText(UsageStore.apiKey(this))
        input.setSelection(input.text.length)

        showKey.setOnCheckedChangeListener { _, shown ->
            input.transformationMethod = if (shown) null else PasswordTransformationMethod.getInstance()
        }
        saveButton.setOnClickListener { save(input) }
        clearButton.setOnClickListener {
            UsageStore.clearOpenCode(this)
            UsageWidgetProvider.requestRefresh(this)
            Toast.makeText(this, R.string.key_cleared, Toast.LENGTH_SHORT).show()
            finish()
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                save(input)
                true
            } else {
                false
            }
        }

        openAiStatus = findViewById(R.id.openai_status)
        openAiLoginBox = findViewById(R.id.openai_login_box)
        openAiCode = findViewById(R.id.openai_code)
        openAiWaiting = findViewById(R.id.openai_login_waiting)
        openAiOpenBrowser = findViewById(R.id.openai_open_browser)
        openAiCopyCode = findViewById(R.id.openai_copy_code)
        openAiCancelLogin = findViewById(R.id.openai_cancel_login)
        openAiLoginButton = findViewById(R.id.openai_login_button)
        openAiLogoutButton = findViewById(R.id.openai_logout_button)

        openAiLoginButton.setOnClickListener { startOpenAiLogin() }
        openAiLogoutButton.setOnClickListener { logoutOpenAi() }
        openAiOpenBrowser.setOnClickListener { openOpenAiBrowser() }
        openAiCopyCode.setOnClickListener { copyOpenAiCode() }
        openAiCancelLogin.setOnClickListener { cancelOpenAiLogin() }

        renderOpenAiIdle(UsageStore.openAiTokens(this) != null)
    }

    override fun onDestroy() {
        loginAttempt++
        super.onDestroy()
    }

    private fun save(input: EditText) {
        val key = input.text.toString().trim()
        if (key.isEmpty()) {
            input.error = getString(R.string.error_empty_key)
            input.requestFocus()
            return
        }
        UsageStore.saveApiKey(this, key)
        UsageWidgetProvider.requestRefresh(this)
        Toast.makeText(this, R.string.key_saved, Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun startOpenAiLogin() {
        val attempt = ++loginAttempt
        codeText = ""
        openAiStatus.setText(R.string.openai_requesting_code)
        openAiStatus.setTextColor(getColor(R.color.text_primary))
        openAiLoginBox.visibility = View.VISIBLE
        openAiCode.text = "…"
        openAiWaiting.setText(R.string.openai_requesting_code)
        openAiOpenBrowser.isEnabled = false
        openAiCopyCode.isEnabled = false
        openAiCancelLogin.isEnabled = true
        openAiLoginButton.visibility = View.GONE
        openAiLogoutButton.visibility = View.GONE

        val appContext = applicationContext
        Thread {
            val result = OpenAiAuth.loginWithDeviceCode(
                onCode = { code ->
                    runOnUiThread {
                        if (loginAttempt != attempt || isDestroyed) return@runOnUiThread
                        codeText = code.userCode
                        openAiCode.text = code.userCode
                        openAiWaiting.setText(R.string.openai_code_waiting)
                        openAiOpenBrowser.isEnabled = true
                        openAiCopyCode.isEnabled = true
                    }
                },
                isCancelled = { loginAttempt != attempt },
            )
            if (result is OpenAiLoginResult.Success && loginAttempt == attempt) {
                UsageStore.saveOpenAiTokens(appContext, result.tokens, clearUsage = true)
                UsageWidgetProvider.requestRefresh(appContext)
            }
            runOnUiThread {
                if (loginAttempt != attempt || isDestroyed) return@runOnUiThread
                codeText = ""
                when (result) {
                    is OpenAiLoginResult.Success -> {
                        renderOpenAiIdle(loggedIn = true)
                        Toast.makeText(this, R.string.openai_login_success, Toast.LENGTH_SHORT).show()
                    }
                    is OpenAiLoginResult.Error -> {
                        renderOpenAiIdle(UsageStore.openAiTokens(this) != null)
                        if (result.kind != OpenAiLoginError.CANCELLED) {
                            showOpenAiError(result.kind)
                        }
                    }
                }
            }
        }.start()
    }

    private fun cancelOpenAiLogin() {
        loginAttempt++
        codeText = ""
        renderOpenAiIdle(UsageStore.openAiTokens(this) != null)
    }

    private fun logoutOpenAi() {
        loginAttempt++
        codeText = ""
        UsageStore.clearOpenAi(this)
        UsageWidgetProvider.requestRefresh(this)
        renderOpenAiIdle(loggedIn = false)
        Toast.makeText(this, R.string.openai_logged_out, Toast.LENGTH_SHORT).show()
    }

    private fun renderOpenAiIdle(loggedIn: Boolean) {
        openAiLoginBox.visibility = View.GONE
        openAiLoginButton.visibility = View.VISIBLE
        openAiLoginButton.setText(if (loggedIn) R.string.openai_relogin else R.string.openai_login)
        openAiLogoutButton.visibility = if (loggedIn) View.VISIBLE else View.GONE
        openAiStatus.setText(if (loggedIn) R.string.openai_status_logged_in else R.string.openai_status_not_logged_in)
        openAiStatus.setTextColor(getColor(R.color.text_primary))
    }

    private fun showOpenAiError(kind: OpenAiLoginError) {
        val messageRes = when (kind) {
            OpenAiLoginError.DEVICE_DISABLED -> R.string.openai_login_device_disabled
            OpenAiLoginError.NETWORK -> R.string.openai_login_network
            OpenAiLoginError.EXPIRED -> R.string.openai_login_expired
            else -> R.string.openai_login_failed
        }
        openAiStatus.setText(messageRes)
        openAiStatus.setTextColor(getColor(R.color.danger))
    }

    private fun openOpenAiBrowser() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(OpenAiAuth.VERIFICATION_URL)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.openai_login_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyOpenAiCode() {
        if (codeText.isEmpty()) return
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("OpenAI device code", codeText))
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
            Toast.makeText(this, R.string.openai_code_copied, Toast.LENGTH_SHORT).show()
        }
    }
}

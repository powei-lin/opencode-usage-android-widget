package dev.opencode.usagewidget

import android.app.Activity
import android.os.Bundle
import android.text.method.PasswordTransformationMethod
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Toast

class ConfigActivity : Activity() {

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
            UsageStore.clear(this)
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
}

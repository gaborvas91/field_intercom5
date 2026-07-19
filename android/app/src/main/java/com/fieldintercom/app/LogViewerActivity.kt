package com.fieldintercom.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * Shows this app's own recent log output directly on the phone -- no
 * computer, cable, or adb needed. Android automatically restricts a
 * third-party app's logcat access to its own process, so this doesn't need
 * any special permission and can't see other apps' logs.
 */
class LogViewerActivity : AppCompatActivity() {

    private lateinit var logText: TextView
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_log_viewer)

        logText = findViewById(R.id.logText)
        findViewById<Button>(R.id.refreshLogButton).setOnClickListener { loadLogs() }
        findViewById<Button>(R.id.copyLogButton).setOnClickListener { copyLogsToClipboard() }
        findViewById<Button>(R.id.clearLogButton).setOnClickListener { clearLogs() }
        findViewById<Button>(R.id.closeLogButton).setOnClickListener { finish() }

        loadLogs()
    }

    private fun loadLogs() {
        logText.text = getString(R.string.log_loading)
        Thread {
            val text = try {
                // -d: dump the current buffer and exit (not a live stream).
                // -t 1000: only the most recent 1000 lines, so this stays readable.
                val process = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time", "-t", "1000"))
                val output = process.inputStream.bufferedReader().readText()
                process.waitFor()
                output.ifBlank { "(no log output yet)" }
            } catch (e: Exception) {
                "Couldn't read logs: ${e.message}"
            }
            mainHandler.post { logText.text = text }
        }.start()
    }

    private fun copyLogsToClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Field Intercom logs", logText.text))
        Toast.makeText(this, R.string.log_copied_toast, Toast.LENGTH_SHORT).show()
    }

    private fun clearLogs() {
        Thread {
            try {
                Runtime.getRuntime().exec(arrayOf("logcat", "-c"))
            } catch (e: Exception) {
                // ignore -- worst case the log just isn't cleared
            }
            mainHandler.post { loadLogs() }
        }.start()
    }
}

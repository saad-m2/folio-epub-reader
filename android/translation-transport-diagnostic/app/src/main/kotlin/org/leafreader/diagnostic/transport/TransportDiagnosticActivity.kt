package org.leafreader.diagnostic.transport

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import java.util.concurrent.Executors
import org.leafreader.diagnostic.transport.debug.R
import org.leafreader.translation.adapters.AndroidLoopbackTransportRunner

/**
 * Simple native UI for running the disposable A15 HTTPS transport runtime diagnostic.
 *
 * Provides predictable controls (btn_run_diagnostics, btn_clear_output) and displays only
 * sanitized check lines. No external inputs, no logging, no persistence, and no WebView.
 */
class TransportDiagnosticActivity : Activity() {
    private val runner by lazy { AndroidLoopbackTransportRunner(applicationContext) }
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "diag-transport-runner").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var summaryView: TextView
    private lateinit var resultsView: TextView
    private lateinit var runButton: Button
    private lateinit var clearButton: Button
    @Volatile private var busy: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diagnostic)

        summaryView = findViewById(R.id.txt_summary)
        resultsView = findViewById(R.id.txt_results)
        runButton = findViewById(R.id.btn_run_diagnostics)
        clearButton = findViewById(R.id.btn_clear_output)

        runButton.setOnClickListener { startDiagnosticRun() }
        clearButton.setOnClickListener { clearOutput() }
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdown()
    }

    private fun startDiagnosticRun() {
        if (busy) return
        setBusy(true)
        summaryView.text = "STATUS: RUNNING"
        resultsView.text = "Running A15 HTTPS transport diagnostic checks..."

        executor.execute {
            val result = try {
                val report = runner.runAll()
                report.summaryLine() to report.formattedBody()
            } catch (_: RuntimeException) {
                "STATUS: FAIL" to "Diagnostic execution failed."
            } catch (_: Throwable) {
                "STATUS: FAIL" to "Diagnostic execution failed."
            }
            showResult(result.first, result.second)
        }
    }

    private fun showResult(summary: String, details: String) {
        mainHandler.post {
            if (isFinishing || isDestroyed) return@post
            summaryView.text = summary
            resultsView.text = details
            setBusy(false)
        }
    }

    private fun clearOutput() {
        if (busy) return
        summaryView.setText(R.string.status_ready)
        resultsView.setText(R.string.results_ready)
    }

    private fun setBusy(value: Boolean) {
        busy = value
        val enabled = !value
        runButton.isEnabled = enabled
        clearButton.isEnabled = enabled
    }
}

package org.leafreader.diagnostic.keystore;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.TextView;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.leafreader.diagnostic.keystore.debug.R;

/**
 * Simple native UI for running the disposable A14 AndroidKeyStore runtime diagnostic.
 *
 * <p>Provides predictable controls ({@code btn_run_diagnostics}, {@code btn_cleanup_alias},
 * {@code btn_clear_output}) and displays only sanitized check lines. No external inputs, no
 * logging, no persistence, and no network or storage permissions.</p>
 */
public final class DiagnosticActivity extends Activity {
    private final KeystoreRuntimeDiagnosticRunner runner = new KeystoreRuntimeDiagnosticRunner();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private TextView summaryView;
    private TextView resultsView;
    private Button runButton;
    private Button cleanupButton;
    private Button clearButton;
    private boolean busy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_diagnostic);

        summaryView = findViewById(R.id.txt_summary);
        resultsView = findViewById(R.id.txt_results);
        runButton = findViewById(R.id.btn_run_diagnostics);
        cleanupButton = findViewById(R.id.btn_cleanup_alias);
        clearButton = findViewById(R.id.btn_clear_output);

        runButton.setOnClickListener(view -> startDiagnosticRun());
        cleanupButton.setOnClickListener(view -> startCleanupTrackedAlias());
        clearButton.setOnClickListener(view -> clearOutput());
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        executor.shutdown();
    }

    private void startDiagnosticRun() {
        if (busy) {
            return;
        }
        setBusy(true);
        summaryView.setText("STATUS: RUNNING");
        resultsView.setText("Running A14 AndroidKeyStore diagnostic checks...");

        executor.execute(() -> {
            try {
                KeystoreRuntimeDiagnosticRunner.RunReport report = runner.runAll();
                showResult(report.summaryLine(), report.formattedBody());
            } catch (RuntimeException e) {
                showResult("STATUS: FAIL", "Diagnostic execution failed.");
            }
        });
    }

    private void startCleanupTrackedAlias() {
        if (busy) {
            return;
        }
        setBusy(true);
        summaryView.setText("STATUS: CLEANING");

        executor.execute(() -> {
            try {
                String line = runner.cleanupTrackedAliasOnly();
                showResult(line.startsWith("CLEANUP: FAIL")
                        ? "STATUS: CLEANUP_FAIL"
                        : "STATUS: READY", line);
            } catch (RuntimeException e) {
                showResult("STATUS: CLEANUP_FAIL", "Diagnostic alias cleanup failed.");
            }
        });
    }

    private void showResult(String summary, String details) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            summaryView.setText(summary);
            resultsView.setText(details);
            setBusy(false);
        });
    }

    private void clearOutput() {
        if (busy) {
            return;
        }
        summaryView.setText(R.string.status_ready);
        resultsView.setText(R.string.results_ready);
    }

    private void setBusy(boolean value) {
        busy = value;
        boolean enabled = !value;
        runButton.setEnabled(enabled);
        cleanupButton.setEnabled(enabled);
        clearButton.setEnabled(enabled);
    }
}

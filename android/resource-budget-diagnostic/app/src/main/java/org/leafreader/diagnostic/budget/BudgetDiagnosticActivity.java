package org.leafreader.diagnostic.budget;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.TextView;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.leafreader.diagnostic.budget.debug.R;

/**
 * Simple native UI for the disposable A03/A04 resource-budget runtime diagnostic.
 *
 * <p>Runs seven deterministic in-memory checks on a single background worker and posts only
 * sanitized check lines back to the UI thread via a main-thread {@link Handler}. No permissions,
 * no logging, no persistence, and no disk I/O.</p>
 */
public final class BudgetDiagnosticActivity extends Activity {
    private final BudgetDiagnosticRunner runner = new BudgetDiagnosticRunner();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private TextView summaryView;
    private TextView resultsView;
    private Button runButton;
    private Button clearButton;
    private boolean busy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_diagnostic);

        summaryView = findViewById(R.id.txt_summary);
        resultsView = findViewById(R.id.txt_results);
        runButton = findViewById(R.id.btn_run_diagnostics);
        clearButton = findViewById(R.id.btn_clear_output);

        runButton.setOnClickListener(view -> startDiagnosticRun());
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
        resultsView.setText("Running A03/A04 resource-budget diagnostic checks...");

        executor.execute(() -> {
            final BudgetDiagnosticRunner.RunReport report;
            try {
                report = runner.runAll();
            } catch (RuntimeException e) {
                postResult("STATUS: FAIL (0/7, API " + android.os.Build.VERSION.SDK_INT + ")",
                        "Diagnostic execution failed.");
                return;
            }
            postResult(report.summaryLine(), report.formattedBody());
        });
    }

    private void postResult(String summary, String details) {
        mainHandler.post(() -> {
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
        clearButton.setEnabled(enabled);
    }
}
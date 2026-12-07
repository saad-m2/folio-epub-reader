package org.leafreader.spike.saf;

import org.leafreader.spike.saf.core.BaseSafProbeActivity;

/**
 * Minimal disposable same-UID Android activity for the A02 SAF feasibility probe.
 *
 * <p>Same-UID scope note: because {@link SafDocumentsProvider} and this activity
 * share the same APK and Linux UID ({@code org.leafreader.spike.saf}), this
 * entry point preserves the baseline same-UID picker, persistable-grant
 * observation, and read-only pipe streaming behavior. Cross-UID grant
 * enforcement, reopen across process restart, and post-release verification are
 * exercised by the separate {@code org.leafreader.spike.saf.consumer} APK.
 */
public final class SafProbeActivity extends BaseSafProbeActivity {

    @Override
    protected boolean isCrossUidConsumer() {
        return false;
    }
}

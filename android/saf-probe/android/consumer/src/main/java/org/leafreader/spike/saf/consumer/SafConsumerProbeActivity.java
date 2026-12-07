package org.leafreader.spike.saf.consumer;

import org.leafreader.spike.saf.core.BaseSafProbeActivity;

/**
 * Minimal distinct debug client for the A02 cross-app SAF diagnostic.
 *
 * <p>Runs as its own Linux UID via the distinct application ID
 * {@code org.leafreader.spike.saf.consumer}, so picker-issued content URI grants
 * are exercised across UIDs, unlike the accepted same-UID app
 * ({@code org.leafreader.spike.saf}) which packages provider and client together.
 *
 * <p>Uses the shared {@link BaseSafProbeActivity} cross-UID consumer flow: genuine
 * {@link android.content.Intent#ACTION_OPEN_DOCUMENT} picker selection over the
 * synthetic {@code org.leafreader.spike.saf} provider, strict pre-validation of the
 * exact synthetic document IDs, read-only persistable URI grants via
 * {@code takePersistableUriPermission}, bounded pipe reads, persisted-grant reopen after
 * client restart, diagnostic grant release, and fixed-output access status reporting.
 */
public final class SafConsumerProbeActivity extends BaseSafProbeActivity {

    @Override
    protected boolean isCrossUidConsumer() {
        return true;
    }
}

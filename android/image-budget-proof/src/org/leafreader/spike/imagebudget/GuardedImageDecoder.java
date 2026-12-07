package org.leafreader.spike.imagebudget;

import java.util.Objects;

/**
 * Coordinates pre-decode bounds probing, budget evaluation, and guarded full decoding over one
 * immutable byte snapshot.
 *
 * <p>If preflight metadata is missing, unknown, non-positive, failed, or exceeds any dimension or
 * decoded-pixel cap, the full decoder is never invoked. When admitted, the full decoder receives
 * the exact same immutable {@link EncodedImageBytes} snapshot that was probed.</p>
 *
 * @param <T> decoded image representation
 */
public final class GuardedImageDecoder<T> {
    private final ImageBoundsProber boundsProber;
    private final ImageFullDecoder<T> fullDecoder;
    private final ImageBudgetEvaluator evaluator;

    public GuardedImageDecoder(
            ImageBoundsProber boundsProber,
            ImageFullDecoder<T> fullDecoder) {
        this(boundsProber, fullDecoder, new ImageBudgetEvaluator());
    }

    public GuardedImageDecoder(
            ImageBoundsProber boundsProber,
            ImageFullDecoder<T> fullDecoder,
            ImageBudgetEvaluator evaluator) {
        this.boundsProber = Objects.requireNonNull(boundsProber, "boundsProber");
        this.fullDecoder = Objects.requireNonNull(fullDecoder, "fullDecoder");
        this.evaluator = Objects.requireNonNull(evaluator, "evaluator");
    }

    /**
     * Snapshots {@code rawEncodedBytes} defensively, probes bounds on that snapshot, evaluates
     * {@code limits}, and invokes full decode on the exact same snapshot only when admitted.
     */
    public GuardedImageDecodeResult<T> decode(
            byte[] rawEncodedBytes,
            ImageBudgetLimits limits) {
        Objects.requireNonNull(limits, "limits");
        if (rawEncodedBytes == null || rawEncodedBytes.length == 0) {
            return GuardedImageDecodeResult.rejected(
                    ImageBudgetDecision.rejected(
                            ImageBudgetDecision.Reason.EMPTY_INPUT,
                            null,
                            -1L));
        }
        return decode(EncodedImageBytes.copyOf(rawEncodedBytes), limits);
    }

    /**
     * Probes bounds on {@code encodedBytes}, evaluates {@code limits}, and invokes full decode on
     * the exact same {@code encodedBytes} only when admitted.
     */
    public GuardedImageDecodeResult<T> decode(
            EncodedImageBytes encodedBytes,
            ImageBudgetLimits limits) {
        Objects.requireNonNull(limits, "limits");
        if (encodedBytes == null || encodedBytes.isEmpty()) {
            return GuardedImageDecodeResult.rejected(
                    ImageBudgetDecision.rejected(
                            ImageBudgetDecision.Reason.EMPTY_INPUT,
                            null,
                            -1L));
        }

        ImageMetadataProbeResult probeResult;
        try {
            probeResult = boundsProber.probeBounds(encodedBytes);
        } catch (Exception probeError) {
            probeResult = ImageMetadataProbeResult.failed();
        }

        ImageBudgetDecision decision = evaluator.evaluate(probeResult, limits);
        if (!decision.isAdmitted()) {
            return GuardedImageDecodeResult.rejected(decision);
        }

        final T decoded;
        try {
            decoded = fullDecoder.decode(encodedBytes, decision.dimensions());
        } catch (Exception decodeError) {
            return GuardedImageDecodeResult.decodeFailed(decision);
        }
        if (decoded == null) {
            return GuardedImageDecodeResult.decodeFailed(decision);
        }
        return GuardedImageDecodeResult.decoded(decision, decoded);
    }
}

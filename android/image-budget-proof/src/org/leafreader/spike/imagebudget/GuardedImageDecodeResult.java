package org.leafreader.spike.imagebudget;

import java.util.Objects;

/**
 * Immutable outcome of one guarded preflight-then-decode operation.
 *
 * <p>Diagnostics exclude file paths, URIs, entry names, encoded image bytes, and raw exception
 * text.</p>
 *
 * @param <T> decoded image representation
 */
public final class GuardedImageDecodeResult<T> {
    public enum Status {
        DECODED,
        REJECTED,
        DECODE_FAILED
    }

    private final Status status;
    private final ImageBudgetDecision decision;
    private final T image;
    private final boolean fullDecodeAttempted;

    private GuardedImageDecodeResult(
            Status status,
            ImageBudgetDecision decision,
            T image,
            boolean fullDecodeAttempted) {
        this.status = status;
        this.decision = Objects.requireNonNull(decision, "decision");
        this.image = image;
        this.fullDecodeAttempted = fullDecodeAttempted;
    }

    static <T> GuardedImageDecodeResult<T> decoded(ImageBudgetDecision decision, T image) {
        return new GuardedImageDecodeResult<>(
                Status.DECODED,
                decision,
                Objects.requireNonNull(image, "image"),
                true);
    }

    static <T> GuardedImageDecodeResult<T> rejected(ImageBudgetDecision decision) {
        return new GuardedImageDecodeResult<>(Status.REJECTED, decision, null, false);
    }

    static <T> GuardedImageDecodeResult<T> decodeFailed(ImageBudgetDecision decision) {
        return new GuardedImageDecodeResult<>(Status.DECODE_FAILED, decision, null, true);
    }

    public Status status() {
        return status;
    }

    public boolean isDecoded() {
        return status == Status.DECODED;
    }

    public ImageBudgetDecision decision() {
        return decision;
    }

    /** Decoded image when {@link #status()} is {@link Status#DECODED}; {@code null} otherwise. */
    public T image() {
        return image;
    }

    /** True only when preflight admitted the image and full decode was invoked. */
    public boolean fullDecodeAttempted() {
        return fullDecodeAttempted;
    }

    @Override
    public String toString() {
        return "GuardedImageDecodeResult{status=" + status
                + ", fullDecodeAttempted=" + fullDecodeAttempted
                + ", decision=" + decision + '}';
    }
}

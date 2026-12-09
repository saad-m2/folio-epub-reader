package org.leafreader.android.core.epub;

import java.util.Objects;
import org.leafreader.android.core.model.SafeErrorCode;

/**
 * Result of guarded EPUB validation.
 */
public final class EpubValidationResult {

    private final boolean ok;
    private final ValidatedEpub value;
    private final SafeErrorCode errorCode;
    private final String message;

    private EpubValidationResult(boolean ok, ValidatedEpub value, SafeErrorCode errorCode, String message) {
        this.ok = ok;
        this.value = value;
        this.errorCode = errorCode;
        this.message = message;
    }

    public static EpubValidationResult success(ValidatedEpub value) {
        return new EpubValidationResult(true, Objects.requireNonNull(value, "value"), null, null);
    }

    public static EpubValidationResult failure(SafeErrorCode code, String message) {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(message, "message");
        if (message.isBlank()) {
            throw new IllegalArgumentException("message must not be blank");
        }
        return new EpubValidationResult(false, null, code, message);
    }

    public boolean ok() {
        return ok;
    }

    public ValidatedEpub value() {
        return value;
    }

    public SafeErrorCode errorCode() {
        return errorCode;
    }

    public String message() {
        return message;
    }

    @Override
    public String toString() {
        if (ok) {
            return "EpubValidationResult{ok=true}";
        }
        return "EpubValidationResult{ok=false,errorCode=" + errorCode + "}";
    }
}

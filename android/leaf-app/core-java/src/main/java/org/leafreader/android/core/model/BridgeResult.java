package org.leafreader.android.core.model;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Bridge result envelope. Carries either a value (ok) or a safe error code.
 *
 * <p>correlationId is always a UUID.
 */
public final class BridgeResult<T> {

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private final boolean ok;
    private final T value;
    private final SafeErrorCode errorCode;
    private final String correlationId;

    private BridgeResult(boolean ok, T value, SafeErrorCode errorCode, String correlationId) {
        this.ok = ok;
        this.value = value;
        this.errorCode = errorCode;
        this.correlationId = requireUuid(correlationId);
    }

    public static <T> BridgeResult<T> ok(T value, String correlationId) {
        return new BridgeResult<T>(true, value, null, correlationId);
    }

    public static <T> BridgeResult<T> error(SafeErrorCode code, String correlationId) {
        Objects.requireNonNull(code, "code");
        return new BridgeResult<T>(false, null, code, correlationId);
    }

    public boolean ok() {
        return ok;
    }

    public T value() {
        return value;
    }

    public SafeErrorCode errorCode() {
        return errorCode;
    }

    public String correlationId() {
        return correlationId;
    }

    @Override
    public String toString() {
        if (ok) {
            return "BridgeResult{ok=true, correlationId=" + correlationId + "}";
        }
        return "BridgeResult{ok=false, errorCode=" + errorCode + ", correlationId=" + correlationId + "}";
    }

    private static String requireUuid(String value) {
        Objects.requireNonNull(value, "correlationId");
        if (!UUID_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("correlationId must be a valid UUID");
        }
        return value;
    }
}

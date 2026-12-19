package org.leafreader.android.core.peer;

public final class PeerProtocolLimits {
    public static final int PROTOCOL_VERSION = 1;
    public static final String ALPN_PAIR = "leaf-pair/v1";
    public static final String ALPN_RPC = "leaf-rpc/v1";

    public static final int MAX_CONTROL_FRAME_BYTES = 64 * 1024;
    public static final int MAX_DELTA_FRAME_BYTES = 16 * 1024;
    public static final int MAX_SYNC_FRAME_BYTES = 512 * 1024;
    public static final int MAX_STREAM_OUTPUT_CHARS = 20_000;
    public static final int MAX_SYNC_BATCH_BOOKS = 200;
    public static final int MAX_CATALOG_BATCH_BOOKS = 200;
    public static final long MAX_BOOK_TRANSFER_BYTES = 128L * 1024L * 1024L;
    public static final int BOOK_TRANSFER_CHUNK_BYTES = 64 * 1024;
    public static final int MAX_CONCURRENT_STREAMS_PER_PEER = 4;
    public static final long CLOCK_SKEW_THRESHOLD_MS = 60_000L;
    public static final long PAIRING_TTL_MS = 180_000L;
    public static final int PAIRING_MAX_FAILED_ATTEMPTS = 3;
    public static final long CONNECT_TIMEOUT_MS = 10_000L;
    public static final long STATUS_TIMEOUT_MS = 5_000L;
    public static final long CATALOG_TIMEOUT_MS = 15_000L;
    public static final long BOOK_TRANSFER_TIMEOUT_MS = 300_000L;
    public static final long LOAD_TIMEOUT_MS = 120_000L;
    public static final long TRANSLATE_TIMEOUT_MS = 45_000L;
    public static final long TRANSLATE_IDLE_CHUNK_TIMEOUT_MS = 15_000L;
    public static final int MAX_DEVICE_NAME_LENGTH = 80;
    public static final int MAX_RELAY_URL_LENGTH = 256;
    public static final int MAX_IPC_TEXT_CHARS = 5_000;

    private PeerProtocolLimits() {
    }
}

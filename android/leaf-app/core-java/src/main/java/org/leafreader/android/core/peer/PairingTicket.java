package org.leafreader.android.core.peer;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PairingTicket {
    private static final Pattern ENDPOINT_ID_PATTERN = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern TICKET_PATTERN =
        Pattern.compile("^leaf-pair:v1:([0-9a-f]{64}):([A-Za-z0-9_-]{43})(?::((?i:https)://\\S+))?$");

    private final String desktopEndpointId;
    private final String pairingSecretBase64Url;
    private final byte[] pairingSecretBytes;
    private final String relayUrlHint;

    private PairingTicket(
        String desktopEndpointId,
        String pairingSecretBase64Url,
        byte[] pairingSecretBytes,
        String relayUrlHint
    ) {
        this.desktopEndpointId = desktopEndpointId;
        this.pairingSecretBase64Url = pairingSecretBase64Url;
        this.pairingSecretBytes = Arrays.copyOf(pairingSecretBytes, pairingSecretBytes.length);
        this.relayUrlHint = relayUrlHint;
    }

    public int version() {
        return 1;
    }

    public String desktopEndpointId() {
        return desktopEndpointId;
    }

    public String pairingSecretBase64Url() {
        return pairingSecretBase64Url;
    }

    public byte[] pairingSecretBytes() {
        return Arrays.copyOf(pairingSecretBytes, pairingSecretBytes.length);
    }

    public Optional<String> relayUrlHint() {
        return Optional.ofNullable(relayUrlHint);
    }

    public static boolean isValidEndpointId(String value) {
        return value != null && ENDPOINT_ID_PATTERN.matcher(value).matches();
    }

    public static boolean isValidRelayUrl(String value) {
        if (value == null || value.length() < 8 || value.length() > PeerProtocolLimits.MAX_RELAY_URL_LENGTH) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.isWhitespace(value.charAt(i))) {
                return false;
            }
        }
        try {
            URI uri = new URI(value);
            return "https".equalsIgnoreCase(uri.getScheme())
                && uri.getHost() != null
                && !uri.getHost().isEmpty()
                && uri.getUserInfo() == null;
        } catch (URISyntaxException ex) {
            return false;
        }
    }

    public static String encodeBase64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static Optional<byte[]> decodeBase64Url(String input) {
        if (input == null || input.isEmpty()) {
            return Optional.empty();
        }
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            boolean valid = (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '-' || c == '_';
            if (!valid) {
                return Optional.empty();
            }
        }
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(input);
            if (!encodeBase64Url(decoded).equals(input)) {
                return Optional.empty();
            }
            return Optional.of(decoded);
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    public static String format(String desktopEndpointId, byte[] pairingSecretBytes, String relayUrlHint) {
        if (!isValidEndpointId(desktopEndpointId)) {
            throw new IllegalArgumentException("Invalid desktop endpoint ID");
        }
        if (pairingSecretBytes == null || pairingSecretBytes.length != 32) {
            throw new IllegalArgumentException("Pairing secret must be 32 bytes");
        }
        String secretB64u = encodeBase64Url(pairingSecretBytes);
        if (relayUrlHint != null && !relayUrlHint.isEmpty()) {
            if (!isValidRelayUrl(relayUrlHint)) {
                throw new IllegalArgumentException("Invalid relay URL hint");
            }
            return "leaf-pair:v1:" + desktopEndpointId + ":" + secretB64u + ":" + relayUrlHint;
        }
        return "leaf-pair:v1:" + desktopEndpointId + ":" + secretB64u;
    }

    public static Optional<PairingTicket> parse(String rawTicket) {
        if (rawTicket == null) {
            return Optional.empty();
        }
        String trimmed = rawTicket.trim();
        if (trimmed.isEmpty() || trimmed.length() > 420) {
            return Optional.empty();
        }
        Matcher matcher = TICKET_PATTERN.matcher(trimmed);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        String endpointId = matcher.group(1);
        String secretB64u = matcher.group(2);
        String rawRelayHint = matcher.group(3);
        String relayHint = rawRelayHint == null ? null : "https://" + rawRelayHint.substring(8);
        Optional<byte[]> secret = decodeBase64Url(secretB64u);
        if (secret.isEmpty() || secret.get().length != 32) {
            return Optional.empty();
        }
        if (relayHint != null && !isValidRelayUrl(relayHint)) {
            return Optional.empty();
        }
        return Optional.of(new PairingTicket(endpointId, secretB64u, secret.get(), relayHint));
    }
}

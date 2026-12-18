package org.leafreader.android.core;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;
import org.leafreader.android.core.peer.PairingCrypto;
import org.leafreader.android.core.peer.PairingTicket;
import org.leafreader.android.core.peer.PeerFrameCodec;
import org.leafreader.android.core.peer.PeerProtocolLimits;

public final class PeerProtocolConformanceTest {
    private static final String VECTOR_SECRET_B64U = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8";
    private static final String VECTOR_DESKTOP_ID = "a".repeat(64);
    private static final String VECTOR_ANDROID_ID = "b".repeat(64);
    private static final String VECTOR_RELAY_URL = "https://use1-1.relay.n0.iroh.link./";
    private static final String VECTOR_INIT_PROOF = "8f66893529afa4fbacce25382ffe9fc9f86e28fa3a5be3c986cb9e6f4a4c57af";
    private static final String VECTOR_RESP_PROOF = "61c954bd1b085eed1fc174c8d127069dc803d61db8f074f2cff2925bd7a649f3";
    private static final String VECTOR_SAS = "120683";

    public static void main(String[] args) throws Exception {
        testDeterministicCryptoAndTicketVectors();
        testTicketValidationEdgeCases();
        testBoundedFraming();
        System.out.println("PeerProtocolConformanceTest: ALL PASSED");
    }

    private static void testDeterministicCryptoAndTicketVectors() {
        byte[] secret = new byte[32];
        for (int i = 0; i < 32; i++) {
            secret[i] = (byte) i;
        }
        String ticket = PairingTicket.format(VECTOR_DESKTOP_ID, secret, VECTOR_RELAY_URL);
        String expectedTicket = "leaf-pair:v1:" + VECTOR_DESKTOP_ID + ":" + VECTOR_SECRET_B64U + ":" + VECTOR_RELAY_URL;
        assertEquals(expectedTicket, ticket, "Formatted pairing ticket");

        Optional<PairingTicket> parsedOpt = PairingTicket.parse("  " + ticket + "\n");
        assertTrue(parsedOpt.isPresent(), "Ticket should parse");
        PairingTicket parsed = parsedOpt.get();
        assertEquals(VECTOR_DESKTOP_ID, parsed.desktopEndpointId(), "EndpointId");
        assertEquals(VECTOR_SECRET_B64U, parsed.pairingSecretBase64Url(), "Base64Url secret");
        assertTrue(Arrays.equals(secret, parsed.pairingSecretBytes()), "Raw secret bytes");
        assertEquals(Optional.of(VECTOR_RELAY_URL), parsed.relayUrlHint(), "Relay hint");

        String initProof = PairingCrypto.computeInitiatorProof(secret, VECTOR_ANDROID_ID, VECTOR_DESKTOP_ID);
        String respProof = PairingCrypto.computeResponderProof(secret, VECTOR_DESKTOP_ID, VECTOR_ANDROID_ID);
        String sas = PairingCrypto.derivePairingSas(secret, VECTOR_ANDROID_ID, VECTOR_DESKTOP_ID);

        assertEquals(VECTOR_INIT_PROOF, initProof, "Initiator HMAC proof");
        assertEquals(VECTOR_RESP_PROOF, respProof, "Responder HMAC proof");
        assertEquals(VECTOR_SAS, sas, "6-digit HKDF SAS");
        assertTrue(PairingCrypto.verifyHexProofConstantTime(VECTOR_INIT_PROOF, initProof), "Constant-time verify match");
        assertTrue(!PairingCrypto.verifyHexProofConstantTime(VECTOR_INIT_PROOF, respProof), "Constant-time verify mismatch");
        assertTrue(!PairingCrypto.verifyHexProofConstantTime(VECTOR_INIT_PROOF, "not-hex"), "Constant-time reject invalid");
    }

    private static void testTicketValidationEdgeCases() {
        byte[] secret = PairingCrypto.generatePairingSecret();
        assertEquals(32, secret.length, "Generated secret length");
        String withoutRelay = PairingTicket.format(VECTOR_DESKTOP_ID, secret, null);
        Optional<PairingTicket> parsed = PairingTicket.parse(withoutRelay);
        assertTrue(parsed.isPresent(), "Ticket without relay should parse");
        assertTrue(parsed.get().relayUrlHint().isEmpty(), "Relay hint should be empty");

        assertTrue(PairingTicket.parse("").isEmpty(), "Empty ticket rejected");
        assertTrue(PairingTicket.parse("leaf-pair:v2:" + VECTOR_DESKTOP_ID + ":" + VECTOR_SECRET_B64U).isEmpty(), "v2 rejected");
        assertTrue(PairingTicket.parse("leaf-pair:v1:" + "A".repeat(64) + ":" + VECTOR_SECRET_B64U).isEmpty(), "Uppercase id rejected");
        assertTrue(
            PairingTicket.parse("leaf-pair:v1:" + VECTOR_DESKTOP_ID + ":" + VECTOR_SECRET_B64U + ":http://insecure.example/").isEmpty(),
            "HTTP relay rejected"
        );
        assertTrue(
            PairingTicket.parse("leaf-pair:v1:" + VECTOR_DESKTOP_ID + ":" + VECTOR_SECRET_B64U + ":https://user:pass@relay.example/").isEmpty(),
            "Credentials in relay rejected"
        );
    }

    private static void testBoundedFraming() throws Exception {
        String payload = "{\"type\":\"pair_confirm\",\"protocolVersion\":1,\"accepted\":true}";
        byte[] frame = PeerFrameCodec.encodeUtf8Frame(payload, PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES);
        assertEquals(payload, PeerFrameCodec.decodeUtf8Frame(frame, PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES), "Round-trip frame");

        String fromStream = PeerFrameCodec.readUtf8Frame(
            new ByteArrayInputStream(frame),
            PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES
        );
        assertEquals(payload, fromStream, "Stream read frame");

        // Oversized length header rejected before body read
        byte[] oversizedHeader = new byte[] { 0x00, 0x01, 0x00, 0x01 };
        try {
            PeerFrameCodec.readUtf8Frame(new ByteArrayInputStream(oversizedHeader), PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES);
            throw new AssertionError("Expected FRAME_TOO_LARGE");
        } catch (PeerFrameCodec.FrameException ex) {
            assertEquals(PeerFrameCodec.ErrorCode.FRAME_TOO_LARGE, ex.code(), "Oversized code");
        }

        // Invalid UTF-8 rejected
        byte[] invalidUtf8 = new byte[] { 0x00, 0x00, 0x00, 0x02, (byte) 0xFF, (byte) 0xFE };
        try {
            PeerFrameCodec.decodeUtf8Frame(invalidUtf8, PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES);
            throw new AssertionError("Expected INVALID_UTF8");
        } catch (PeerFrameCodec.FrameException ex) {
            assertEquals(PeerFrameCodec.ErrorCode.INVALID_UTF8, ex.code(), "Invalid UTF-8 code");
        }

        // Zero-length rejected
        try {
            PeerFrameCodec.parseLengthHeader(new byte[] { 0, 0, 0, 0 }, PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES);
            throw new AssertionError("Expected EMPTY_FRAME");
        } catch (PeerFrameCodec.FrameException ex) {
            assertEquals(PeerFrameCodec.ErrorCode.EMPTY_FRAME, ex.code(), "Zero-length code");
        }
        assertEquals(payload.getBytes(StandardCharsets.UTF_8).length, frame.length - 4, "Header length");
    }

    private static void assertTrue(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("Assertion failed: " + label);
        }
    }

    private static void assertEquals(Object expected, Object actual, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected <" + expected + "> but got <" + actual + ">");
        }
    }
}

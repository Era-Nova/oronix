package today.honkai.oronix.core;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Pure-JVM canonical ASN.1 DER + Base64 {@code SHA256withECDSA} (NIST P-256 / secp256r1)
 * detached signature verifier for the signed {@code oronix-gpu} catalog.
 */
public final class EcdsaP256Logic {
    private static final Pattern B64_SINGLE_LINE_RE = Pattern.compile("^[A-Za-z0-9+/]+={0,2}$");
    private static final BigInteger P256_ORDER = new BigInteger(
        "FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16);

    private EcdsaP256Logic() {}

    /**
     * Validates that {@code der} is a strictly canonical ASN.1 DER-encoded ECDSA P-256 signature
     * ({@code SEQUENCE { INTEGER r, INTEGER s }}) with short-form minimal lengths, minimal positive
     * integer encodings, {@code 0 < r < n}, {@code 0 < s < n}, and zero trailing bytes.
     */
    public static boolean isCanonicalP256DerSignature(byte[] der) {
        if (der == null || der.length < 8 || der.length > 72) return false;
        if ((der[0] & 0xff) != 0x30) return false;
        int seqLen = der[1] & 0xff;
        if ((seqLen & 0x80) != 0 || 2 + seqLen != der.length) return false;
        int pos = validateDerP256Scalar(der, 2);
        if (pos < 0) return false;
        pos = validateDerP256Scalar(der, pos);
        return pos == der.length;
    }

    private static int validateDerP256Scalar(byte[] der, int pos) {
        if (pos + 2 > der.length || (der[pos] & 0xff) != 0x02) return -1;
        int len = der[pos + 1] & 0xff;
        if ((len & 0x80) != 0 || len < 1 || len > 33) return -1;
        int valStart = pos + 2;
        if (valStart + len > der.length) return -1;
        int first = der[valStart] & 0xff;
        if ((first & 0x80) != 0) return -1;
        if (len > 1 && first == 0x00 && ((der[valStart + 1] & 0x80) == 0)) return -1;
        if (len == 33 && first != 0x00) return -1;
        BigInteger scalar = new BigInteger(1, Arrays.copyOfRange(der, valStart, valStart + len));
        if (scalar.signum() <= 0 || scalar.compareTo(P256_ORDER) >= 0) return -1;
        return valStart + len;
    }

    /**
     * Verifies a detached single-line canonical Base64 ASN.1 DER {@code SHA256withECDSA} signature
     * over {@code payloadBytes} against one of the X.509 SPKI Base64-encoded EC P-256 public keys.
     * Fails closed when {@code spkiBase64Keys} is null or empty.
     */
    public static boolean verifyDetachedSignature(byte[] payloadBytes,
                                                  int maxPayloadBytes,
                                                  String sigBase64,
                                                  List<String> spkiBase64Keys) {
        if (payloadBytes == null || payloadBytes.length == 0
                || maxPayloadBytes <= 0 || payloadBytes.length > maxPayloadBytes) {
            return false;
        }
        if (sigBase64 == null || sigBase64.length() > 1024
                || spkiBase64Keys == null || spkiBase64Keys.isEmpty()) {
            return false;
        }
        for (int i = 0; i < sigBase64.length(); i++) {
            char c = sigBase64.charAt(i);
            if ((c < 0x20 && c != '\n' && c != '\r' && c != '\t') || c >= 0x7f) {
                return false;
            }
        }
        String trimmedSig = sigBase64.trim();
        if (trimmedSig.isEmpty() || trimmedSig.length() > 512
                || (trimmedSig.length() % 4) != 0
                || !B64_SINGLE_LINE_RE.matcher(trimmedSig).matches()) {
            return false;
        }
        final byte[] derSig;
        try {
            derSig = Base64.getDecoder().decode(trimmedSig);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (!Base64.getEncoder().encodeToString(derSig).equals(trimmedSig)) {
            return false;
        }
        if (!isCanonicalP256DerSignature(derSig)) {
            return false;
        }

        final KeyFactory kf;
        try {
            kf = KeyFactory.getInstance("EC");
        } catch (GeneralSecurityException e) {
            return false;
        }

        for (String spkiB64 : spkiBase64Keys) {
            if (spkiB64 == null) continue;
            String cleanKey = spkiB64.trim();
            if (cleanKey.isEmpty() || !B64_SINGLE_LINE_RE.matcher(cleanKey).matches()) continue;
            try {
                byte[] spkiBytes = Base64.getDecoder().decode(cleanKey);
                PublicKey pubKey = kf.generatePublic(new X509EncodedKeySpec(spkiBytes));
                Signature verifier = Signature.getInstance("SHA256withECDSA");
                verifier.initVerify(pubKey);
                verifier.update(payloadBytes);
                if (verifier.verify(derSig)) {
                    return true;
                }
            } catch (GeneralSecurityException | IllegalArgumentException ignored) {
                /* Try next pinned key */
            }
        }
        return false;
    }
}

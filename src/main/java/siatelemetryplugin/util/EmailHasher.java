package siatelemetryplugin.util;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.security.InvalidKeyException;
import java.util.HexFormat;

/**
 * One-way hashing utility for PII (email addresses) before they are ever
 * transmitted over the network or leave the local machine.
 *
 * Security rationale:
 *  - Emails are hashed with HMAC-SHA256 using an application-level pepper,
 *    so the backend/database NEVER stores or receives plain-text emails.
 *  - Using HMAC (keyed hash) instead of plain SHA-256 mitigates rainbow-table
 *    and dictionary attacks against the small, guessable email address space
 *    (unlike passwords, emails have low entropy and are easily enumerable).
 *  - The same email always produces the same hash (deterministic), which is
 *    required so the backend can correlate/aggregate records for the same
 *    developer without ever knowing their real address.
 *  - This is a one-way transform: hashes cannot be reversed to recover the
 *    original email, so a backend/database breach does not leak PII.
 *  - The pepper is overridable via the {@code SIA_TELEMETRY_HASH_PEPPER}
 *    environment variable for production deployments, so anyone with only
 *    the plugin source/jar (which is not secret) cannot precompute hashes
 *    for a known email dictionary against a real deployment's data.
 */
public final class EmailHasher {

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String PEPPER_ENV_VAR = "SIA_TELEMETRY_HASH_PEPPER";

    // Fallback pepper used only when SIA_TELEMETRY_HASH_PEPPER is not set
    // (e.g. local development). Its only purpose is to prevent generic
    // SHA-256 rainbow-table lookups; it is NOT meant to provide
    // cryptographic-key-grade secrecy. Production deployments MUST set
    // SIA_TELEMETRY_HASH_PEPPER to a securely generated, kept-secret value.
    private static final byte[] DEFAULT_PEPPER =
            "sia-telemetry-plugin::email-hmac::v1".getBytes(StandardCharsets.UTF_8);

    private EmailHasher() {
    }

    private static byte[] resolvePepper() {
        String envPepper = System.getenv(PEPPER_ENV_VAR);
        return (envPepper != null && !envPepper.isBlank())
                ? envPepper.getBytes(StandardCharsets.UTF_8)
                : DEFAULT_PEPPER;
    }

    /**
     * Returns the lower-case, trimmed HMAC-SHA256 hex digest of the given
     * email address, or {@code null} if the input is null/blank.
     * The returned value contains no PII and is safe to log, transmit, or persist.
     */
    @Nullable
    public static String hashEmail(@Nullable String email) {
        if (email == null || email.isBlank()) return null;
        String normalized = email.trim().toLowerCase();
        return hmacSha256Hex(normalized);
    }

    @NotNull
    private static String hmacSha256Hex(@NotNull String input) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(resolvePepper(), HMAC_ALGORITHM));
            byte[] digest = mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            // HmacSHA256 is guaranteed available on all standard JVMs; this
            // branch should be unreachable in practice.
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }
}


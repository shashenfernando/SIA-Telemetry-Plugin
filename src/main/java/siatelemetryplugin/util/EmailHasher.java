package siatelemetryplugin.util;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import siatelemetryplugin.config.ConfigResolver;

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
 *  - Emails are hashed with HMAC-SHA256 using a study-wide pepper (secret
 *    key), so the backend/database NEVER stores or receives plain-text emails.
 *  - Using HMAC (keyed hash) instead of plain SHA-256 mitigates rainbow-table
 *    and dictionary attacks against the small, guessable email address space
 *    (unlike passwords, emails have low entropy and are easily enumerable).
 *  - The same email always produces the same hash (deterministic), which is
 *    required so the backend can correlate/aggregate records for the same
 *    developer without ever knowing their real address.
 *  - This is a one-way transform: hashes cannot be reversed to recover the
 *    original email, so a backend/database breach does not leak PII.
 *
 * Pepper management (fail-closed — see repository PRIVACY.md):
 *  - The pepper is resolved via {@code ConfigResolver} with precedence:
 *    (1) {@code SIA_TELEMETRY_HASH_PEPPER} environment variable — the ONLY
 *        mechanism that should carry a real production secret, injected
 *        identically for every participant from a single, centrally-managed
 *        value distributed by the research team (e.g. via a secrets manager
 *        at packaging/deployment time);
 *    (2) {@code application.local.properties} — gitignored, local developer
 *        convenience only, loaded ONLY when running with the {@code local}
 *        environment flag set ({@code sia.telemetry.env}/{@code
 *        SIA_TELEMETRY_ENV}; see {@code ConfigResolver}); never consulted in
 *        {@code dev} or {@code production}, so never used for real
 *        participant data;
 *    (3) {@code application.properties} — committed default (used in both
 *        {@code dev} and {@code production}), which MUST only
 *        ever contain a {@code ${SIA_TELEMETRY_HASH_PEPPER}} placeholder,
 *        never a literal value, since that file ships inside the
 *        distributable plugin and is not secret.
 *  - A constant literally embedded in the plugin source/jar is trivially
 *    extractable and therefore not a secret, which would let anyone forge
 *    or pre-compute hashes; this is why there is no built-in default.
 *  - If every participant used their own private/unset pepper, each would
 *    produce different hashes for the same email, and the backend could not
 *    correlate records belonging to the same developer across sessions —
 *    breaking the entire pseudonymization scheme. There is therefore
 *    intentionally NO per-developer override and NO silent default: this
 *    class fails closed (returns {@code null}, refusing to hash) when the
 *    shared pepper is not configured, rather than silently falling back to
 *    a constant that would be both insecure and inconsistent across machines.
 */
public final class EmailHasher {

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String PEPPER_ENV_VAR = "SIA_TELEMETRY_HASH_PEPPER";
    private static final String PEPPER_PROPERTY_KEY = "SIA_TELEMETRY_HASH_PEPPER";

    /** Minimum pepper length (chars) required to reject trivially weak secrets. */
    private static final int MIN_PEPPER_LENGTH = 16;

    private EmailHasher() {
    }

    @Nullable
    private static byte[] resolvePepper() {
        String pepper = ConfigResolver.resolve(PEPPER_ENV_VAR, PEPPER_PROPERTY_KEY);
        if (pepper == null || pepper.length() < MIN_PEPPER_LENGTH) {
            return null;
        }
        return pepper.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Returns {@code true} if a valid, study-wide pepper is configured (see
     * {@link ConfigResolver} for resolution precedence). Callers (e.g.
     * {@code BackendHttpService}) MUST check this before collecting/sending
     * telemetry — hashing (and therefore sending) identity data without a
     * properly configured pepper is refused by design.
     */
    public static boolean isConfigured() {
        return resolvePepper() != null;
    }

    /**
     * Returns the lower-case, trimmed HMAC-SHA256 hex digest of the given
     * email address, or {@code null} if the input is null/blank OR if no
     * valid study-wide pepper is configured (fail-closed; see class javadoc).
     * The returned value contains no PII and is safe to log, transmit, or persist.
     */
    @Nullable
    public static String hashEmail(@Nullable String email) {
        if (email == null || email.isBlank()) return null;
        byte[] pepper = resolvePepper();
        if (pepper == null) return null;
        String normalized = email.trim().toLowerCase();
        return hmacSha256Hex(normalized, pepper);
    }

    @NotNull
    private static String hmacSha256Hex(@NotNull String input, @NotNull byte[] pepper) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(pepper, HMAC_ALGORITHM));
            byte[] digest = mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            // HmacSHA256 is guaranteed available on all standard JVMs; this
            // branch should be unreachable in practice.
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }
}


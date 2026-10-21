package siatelemetryplugin.util;

import org.jetbrains.annotations.Nullable;

import java.util.regex.Pattern;

/**
 * Validates user-supplied email addresses before they enter the telemetry
 * pipeline.
 *
 * Security rationale:
 *  - Prevents injection of oversized, malformed, or control-character-laden
 *    strings into the JSON payload sent to the backend (defense-in-depth
 *    against payload/log injection and backend parser abuse).
 *  - Enforces a conservative RFC-5322-ish syntax and a hard length cap,
 *    mitigating resource-exhaustion (extremely long strings) and
 *    homograph/control-character spoofing in downstream logs or dashboards.
 */
public final class EmailValidator {

    /** Conservative email pattern: local-part@domain, no whitespace/control chars. */
    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,63}$");

    /** Hard cap to prevent oversized payloads / resource-exhaustion abuse. */
    private static final int MAX_EMAIL_LENGTH = 254; // RFC 5321 max mailbox length

    private EmailValidator() {
    }

    /**
     * Returns {@code true} if the given value is a syntactically valid,
     * reasonably-sized email address containing no control characters.
     */
    public static boolean isValid(@Nullable String value) {
        if (value == null) return false;
        String trimmed = value.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_EMAIL_LENGTH) return false;
        if (containsControlCharacters(trimmed)) return false;
        return EMAIL_PATTERN.matcher(trimmed).matches();
    }

    private static boolean containsControlCharacters(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c)) return true;
        }
        return false;
    }
}


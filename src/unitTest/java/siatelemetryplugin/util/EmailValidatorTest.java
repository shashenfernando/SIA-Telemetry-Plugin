package siatelemetryplugin.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link EmailValidator}. Covers requirement: no sensitive or
 * malformed identity data (oversized strings, control characters) is ever
 * allowed to enter the telemetry pipeline.
 */
class EmailValidatorTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "dev@example.com",
            "first.last@sub.example.co.uk",
            "name+tag@example.io",
            "a@b.cc"
    })
    void acceptsWellFormedEmails(String email) {
        assertTrue(EmailValidator.isValid(email));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "not-an-email",
            "missing-at.example.com",
            "double@@example.com",
            "trailing-dot@example.",
            "@example.com",
            "user@",
    })
    void rejectsMalformedEmails(String email) {
        assertFalse(EmailValidator.isValid(email));
    }

    @Test
    void rejectsNull() {
        assertFalse(EmailValidator.isValid(null));
    }

    @Test
    void rejectsControlCharacters() {
        assertFalse(EmailValidator.isValid("dev@example.com\r\nBcc: attacker@evil.com"));
        assertFalse(EmailValidator.isValid("dev\u0000@example.com"));
    }

    @Test
    void rejectsOversizedInput() {
        String longLocalPart = "a".repeat(300);
        assertFalse(EmailValidator.isValid(longLocalPart + "@example.com"));
    }
}

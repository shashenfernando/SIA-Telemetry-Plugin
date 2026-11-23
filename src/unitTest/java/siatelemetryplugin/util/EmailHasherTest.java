package siatelemetryplugin.util;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link EmailHasher} covering the fail-closed pepper
 * requirement and the deterministic/pseudonymous hashing guarantee.
 *
 * NOTE on test isolation: {@code ConfigResolver} caches its merged
 * configuration in a static field for the lifetime of the JVM, and the
 * "local environment" flag that makes it read {@code application.local.properties}
 * (where the test pepper lives) must be set BEFORE that first read. This
 * test class is the only consumer of {@code ConfigResolver}/{@code EmailHasher}
 * in the suite and uses {@code @TestMethodOrder} + a {@code @BeforeAll} to
 * guarantee the system property is set before any resolution happens,
 * regardless of overall suite ordering.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class EmailHasherTest {

    @BeforeAll
    static void enableLocalEnvironment() {
        // Mirrors what ./gradlew runIde sets automatically for the dev sandbox,
        // so application.local.properties (committed, 16+ char test pepper) is
        // consulted here. Never set for buildPlugin/production artifacts.
        System.setProperty("sia.telemetry.env", "local");
    }

    @AfterAll
    static void cleanup() {
        System.clearProperty("sia.telemetry.env");
    }

    @Test
    @Order(1)
    void pepperIsConfiguredInLocalEnvironment() {
        assertTrue(EmailHasher.isConfigured(),
                "application.local.properties ships a 16+ char test pepper and must be picked up in local env");
    }

    @Test
    @Order(2)
    void nullAndBlankEmailsHashToNull() {
        assertNull(EmailHasher.hashEmail(null));
        assertNull(EmailHasher.hashEmail(""));
        assertNull(EmailHasher.hashEmail("   "));
    }

    @Test
    @Order(3)
    void hashingIsDeterministic() {
        String first = EmailHasher.hashEmail("developer@example.com");
        String second = EmailHasher.hashEmail("developer@example.com");
        assertNotNull(first);
        assertEquals(first, second, "Same email must always produce the same hash (required for backend correlation)");
    }

    @Test
    @Order(4)
    void hashingIsCaseInsensitiveAndTrimmed() {
        String canonical = EmailHasher.hashEmail("Developer@Example.com");
        String padded = EmailHasher.hashEmail("  developer@example.com  ");
        assertEquals(canonical, padded);
    }

    @Test
    @Order(5)
    void differentEmailsProduceDifferentHashes() {
        String a = EmailHasher.hashEmail("dev-a@example.com");
        String b = EmailHasher.hashEmail("dev-b@example.com");
        assertNotEquals(a, b);
    }

    @Test
    @Order(6)
    void hashNeverContainsPlainTextEmail() {
        String email = "secret.dev@example.com";
        String hash = EmailHasher.hashEmail(email);
        assertNotNull(hash);
        assertFalse(hash.toLowerCase().contains("secret"));
        assertFalse(hash.toLowerCase().contains("example"));
        // HMAC-SHA256 hex digest is always 64 hex characters.
        assertEquals(64, hash.length());
        assertTrue(hash.matches("[0-9a-f]{64}"));
    }
}

package siatelemetryplugin.ui;

import siatelemetryplugin.util.EmailValidator;

import java.io.BufferedReader;
import java.io.InputStreamReader;

public class GitEmailFetcher {

    /**
     * Reads {@code git config user.email} from the local repository/global
     * config. The result is validated as a well-formed email before being
     * returned — malformed, empty, or tampered config values (e.g. control
     * characters) fall back to "Unknown" rather than being propagated
     * downstream into the telemetry payload.
     */
    public static String getAutoGitEmail() {
        try {
            ProcessBuilder pb = new ProcessBuilder("git", "config", "user.email");
            pb.redirectErrorStream(true);
            Process process = pb.start();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {
                String line = reader.readLine();
                if (line != null && !line.isBlank()) {
                    String trimmed = line.trim();
                    if (EmailValidator.isValid(trimmed)) {
                        return trimmed;
                    }
                }
            } finally {
                process.destroy();
            }
        } catch (Exception e) {

        }
        return "Unknown";
    }
}

package siatelemetryplugin.ui;

import com.intellij.openapi.project.Project;
import siatelemetryplugin.util.EmailValidator;

import java.io.BufferedReader;
import java.io.InputStreamReader;

public class GitEmailFetcher {

    public static String getAutoGitEmail(Project project) {

        if (project == null || project.getBasePath() == null) {
            return null;
        }

        try {
            ProcessBuilder pb = new ProcessBuilder(
                    "git",
                    "-C",
                    project.getBasePath(),
                    "config",
                    "user.email"
            );

            pb.redirectErrorStream(true);
            Process process = pb.start();

            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {

                String line = reader.readLine();

                if (line != null && !line.isBlank()) {
                    String email = line.trim();

                    if (EmailValidator.isValid(email)) {
                        return email;
                    }
                }
            } finally {
                process.destroy();
            }

        } catch (Exception ignored) {
        }

        return null;
    }
}

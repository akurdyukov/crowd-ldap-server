package net.wimpi.crowd.ldap;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.Properties;

/**
 * Loads configuration. System properties win over environment variables, which win over the file.
 */
final class ServerConfig {

    private static final Map<String, String> PROPERTY_BY_VARIABLE = Map.of(
            "CROWD_APP_NAME", "application.name",
            "CROWD_APP_PW", "application.password",
            "CROWD_APP_URL", "application.login.url",
            "CROWD_URL", "crowd.server.url");

    private ServerConfig() {
    }

    static Properties load(File file, Map<String, String> environment, Properties systemProperties)
            throws IOException {
        Properties config = new Properties();
        try (Reader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            config.load(reader);
        } catch (IOException e) {
            throw new IOException("Cannot read configuration file " + file.getAbsolutePath(), e);
        }
        PROPERTY_BY_VARIABLE.forEach((variable, property) -> {
            String value = environment.get(variable);
            if (value != null) {
                config.setProperty(property, value);
            }
        });
        config.putAll(systemProperties);
        return config;
    }
}

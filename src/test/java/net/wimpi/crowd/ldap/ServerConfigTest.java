package net.wimpi.crowd.ldap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ServerConfigTest {

    @TempDir
    Path dir;
    private File file;

    @BeforeEach
    void writeFile() throws IOException {
        file = dir.resolve("crowd.properties").toFile();
        Files.writeString(file.toPath(), "application.name=from-file\napplication.password=from-file\n");
    }

    @Test
    void readsFile() throws Exception {
        Properties config = ServerConfig.load(file, Map.of(), new Properties());
        assertThat(config.getProperty("application.name")).isEqualTo("from-file");
    }

    @Test
    void environmentOverridesFile() throws Exception {
        Properties config = ServerConfig.load(file, Map.of(
                "CROWD_APP_NAME", "ldap",
                "CROWD_APP_PW", "pw with spaces",
                "CROWD_APP_URL", "https://crowd.example.com/console",
                "CROWD_URL", "https://crowd.example.com/crowd"), new Properties());

        assertThat(config.getProperty("application.name")).isEqualTo("ldap");
        assertThat(config.getProperty("application.password")).isEqualTo("pw with spaces");
        assertThat(config.getProperty("application.login.url")).isEqualTo("https://crowd.example.com/console");
        assertThat(config.getProperty("crowd.server.url")).isEqualTo("https://crowd.example.com/crowd");
    }

    @Test
    void systemPropertyOverridesEnvironment() throws Exception {
        Properties system = new Properties();
        system.setProperty("application.name", "from-system");
        Properties config = ServerConfig.load(file, Map.of("CROWD_APP_NAME", "from-env"), system);
        assertThat(config.getProperty("application.name")).isEqualTo("from-system");
    }

    @Test
    void missingFileNamesThePath() {
        File missing = dir.resolve("missing.properties").toFile();
        assertThatThrownBy(() -> ServerConfig.load(missing, Map.of(), new Properties()))
                .isInstanceOf(IOException.class)
                .hasMessageContaining(missing.getAbsolutePath());
    }
}

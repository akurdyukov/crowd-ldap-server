package net.wimpi.crowd.ldap;

import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.SearchScope;
import com.unboundid.util.ssl.SSLUtil;
import com.unboundid.util.ssl.TrustAllTrustManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class LdapsTest {

    @Test
    void servesLdapsWithConfiguredKeystore(@TempDir Path dir) throws Exception {
        Path keystore = dir.resolve("test.keystore");
        int exit = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-keyalg", "RSA", "-dname", "CN=localhost", "-storepass", "changeit",
                "-keystore", keystore.toString()).inheritIO().start().waitFor();
        assertThat(exit).isZero();

        FakeCrowd crowd = new FakeCrowd().user("alice", "secret", "Alice Smith", "alice@example.com", Map.of());
        try (LdapTestServer server = LdapTestServer.start(crowd.client, Map.of(
                "ssl.enabled", "true",
                "ssl.keystore", keystore.toString(),
                "ssl.certificate.password", "changeit"));
             LDAPConnection connection = new LDAPConnection(
                     new SSLUtil(new TrustAllTrustManager()).createSSLSocketFactory(), "127.0.0.1", server.port())) {
            connection.bind("uid=alice,ou=users,dc=crowd", "secret");
            assertThat(connection.search("ou=users,dc=crowd", SearchScope.SUB, "(uid=alice)").getEntryCount())
                    .isEqualTo(1);
        }
    }
}

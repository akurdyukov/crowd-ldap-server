package net.wimpi.crowd.ldap;

import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.SearchResultEntry;
import com.unboundid.ldap.sdk.SearchScope;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class CacheTest {

    private static final String USERS = "ou=users,dc=crowd";

    private final FakeCrowd crowd;

    CacheTest() throws Exception {
        crowd = new FakeCrowd()
                .user("alice", "secret", "Alice Smith", "alice@example.com", Map.of())
                .user("bob", "secret", "Bob Jones", "bob@example.com", Map.of())
                .group("dev", "bob");
    }

    private LdapTestServer serverWithTtl(int seconds) throws Exception {
        return LdapTestServer.start(crowd.client, Map.of(
                "emulate.ad.memberof", "true",
                "cache.ttl.seconds", String.valueOf(seconds)));
    }

    @Test
    void repeatedSearchUsesCache() throws Exception {
        try (LdapTestServer server = serverWithTtl(60); LDAPConnection connection = server.bindAs("alice", "secret")) {
            find(connection, "bob");
            find(connection, "bob");
        }
        verify(crowd.client, times(1)).getUserWithAttributes("bob");
    }

    @Test
    void groupRemovalAppearsAfterExpiry() throws Exception {
        try (LdapTestServer server = serverWithTtl(1); LDAPConnection connection = server.bindAs("alice", "secret")) {
            assertThat(find(connection, "bob").getAttributeValues("memberOf"))
                    .containsExactly("cn=dev,ou=groups,dc=crowd");

            crowd.group("dev");

            Instant deadline = Instant.now().plus(Duration.ofSeconds(5));
            while (find(connection, "bob").hasAttribute("memberOf") && Instant.now().isBefore(deadline)) {
                Thread.sleep(100);
            }
            assertThat(find(connection, "bob").hasAttribute("memberOf")).isFalse();
        }
    }

    @Test
    void zeroTtlDisablesCache() throws Exception {
        try (LdapTestServer server = serverWithTtl(0); LDAPConnection connection = server.bindAs("alice", "secret")) {
            find(connection, "bob");
            crowd.user("bob", "secret", "Bob Jones", "new@example.com", Map.of());
            assertThat(find(connection, "bob").getAttributeValue("mail")).isEqualTo("new@example.com");
        }
    }

    @Test
    void baseEntriesSurviveExpiry() throws Exception {
        try (LdapTestServer server = serverWithTtl(1); LDAPConnection connection = server.bindAs("alice", "secret")) {
            Thread.sleep(1500);
            assertThat(connection.search(USERS, SearchScope.BASE, "(objectClass=*)").getEntryCount()).isEqualTo(1);
        }
    }

    @Test
    void concurrentSearchesSucceed() throws Exception {
        int userCount = 400;
        for (int i = 0; i < userCount; i++) {
            crowd.user("user" + i, "secret", "User Number" + i, "user" + i + "@example.com", Map.of());
        }
        try (LdapTestServer server = serverWithTtl(1);
             ExecutorService threads = Executors.newFixedThreadPool(16)) {
            List<Future<?>> clients = new ArrayList<>();
            for (int t = 0; t < 16; t++) {
                int offset = t * 25;
                clients.add(threads.submit(() -> {
                    try (LDAPConnection connection = server.bindAs("alice", "secret")) {
                        for (int i = 0; i < 50; i++) {
                            String name = "user" + (offset + i) % userCount;
                            assertThat(find(connection, name).getAttributeValue("mail"))
                                    .isEqualTo(name + "@example.com");
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> client : clients) {
                client.get();
            }
        }
    }

    private static SearchResultEntry find(LDAPConnection connection, String user) throws Exception {
        List<SearchResultEntry> entries =
                connection.search(USERS, SearchScope.SUB, "(uid=" + user + ")").getSearchEntries();
        assertThat(entries).hasSize(1);
        return entries.get(0);
    }
}

package net.wimpi.crowd.ldap;

import com.atlassian.crowd.exception.OperationFailedException;
import com.atlassian.crowd.service.client.CrowdClient;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPSearchException;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchScope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentMatchers;

import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;

class AvailabilityTest {

    private static final String USERS = "ou=users,dc=crowd";
    private static final String GROUPS = "ou=groups,dc=crowd";

    @RegisterExtension
    static final WireMockExtension slowCrowd = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().containerThreads(60)).build();

    @Test
    void outageIsNotReportedAsMissingUser() throws Exception {
        FakeCrowd crowd = people();
        try (LdapTestServer server = LdapTestServer.start(crowd.client, Map.of());
             LDAPConnection connection = server.bindAs("alice", "secret")) {
            OperationFailedException outage = new OperationFailedException("Crowd is down");
            doThrow(outage).when(crowd.client).searchUserNames(ArgumentMatchers.any(), anyInt(), anyInt());
            doThrow(outage).when(crowd.client).searchGroupNames(ArgumentMatchers.any(), anyInt(), anyInt());
            assertUnavailable(connection, USERS, SearchScope.SUB, "(uid=alice)");
            assertUnavailable(connection, GROUPS, SearchScope.SUB, "(objectClass=*)");
        }
    }

    @Test
    void oneUserFailingToLoadFailsTheSearch() throws Exception {
        FakeCrowd crowd = people();
        try (LdapTestServer server = LdapTestServer.start(crowd.client, Map.of());
             LDAPConnection connection = server.bindAs("alice", "secret")) {
            doThrow(new OperationFailedException("Crowd is down")).when(crowd.client).getUserWithAttributes("bob");
            assertUnavailable(connection, USERS, SearchScope.SUB, "(uid=*)");
            assertUnavailable(connection, "uid=bob," + USERS, SearchScope.BASE, "(objectClass=*)");
        }
    }

    @Test
    void largeResultsAreComplete() throws Exception {
        FakeCrowd crowd = people();
        for (int i = 0; i < 250; i++) {
            crowd.user("user" + i, "secret", "User Number" + i, "user" + i + "@example.com", Map.of());
        }
        try (LdapTestServer server = LdapTestServer.start(crowd.client, Map.of());
             LDAPConnection connection = server.bindAs("alice", "secret")) {
            assertThat(connection.search(USERS, SearchScope.SUB, "(uid=*)").getEntryCount()).isEqualTo(252);
        }
    }

    @Test
    @Timeout(40)
    void hangingCrowdDoesNotBlockOtherRequests() throws Exception {
        slowCrowd.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/xml")
                .withHeader("X-Embedded-Crowd-Version", "Crowd/5.2.4")
                .withBody("<users expand=\"user\"/>")));
        Properties config = new Properties();
        config.setProperty("application.name", "ldap");
        config.setProperty("application.password", "app-password");
        config.setProperty("crowd.server.url", slowCrowd.baseUrl() + "/crowd/");
        config.setProperty("socket.timeout", "2000");
        CrowdClient client = CrowdLDAPServer.connectToCrowd(config);

        try (LdapTestServer server = LdapTestServer.start(client, Map.of());
             ExecutorService clients = Executors.newFixedThreadPool(20)) {
            slowCrowd.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withFixedDelay(5_000)));
            for (int i = 0; i < 20; i++) {
                String user = "user" + i;
                clients.submit(() -> server.bindAs(user, "secret"));
            }
            Thread.sleep(500);

            long start = System.nanoTime();
            try (LDAPConnection connection = server.connect()) {
                assertThat(connection.getRootDSE()).isNotNull();
            }
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(1000);
        }
    }

    @Test
    void crowdRequestsTimeOutByDefault() {
        Properties config = CrowdLDAPServer.withTimeouts(new Properties());
        assertThat(config.getProperty("http.timeout")).isEqualTo("5000");
        assertThat(config.getProperty("socket.timeout")).isEqualTo("10000");

        Properties own = new Properties();
        own.setProperty("socket.timeout", "30000");
        assertThat(CrowdLDAPServer.withTimeouts(own).getProperty("socket.timeout")).isEqualTo("30000");
    }

    private static FakeCrowd people() throws Exception {
        return new FakeCrowd()
                .user("alice", "secret", "Alice Smith", "alice@example.com", Map.of())
                .user("bob", "secret", "Bob Jones", "bob@example.com", Map.of())
                .group("dev", "alice");
    }

    private static void assertUnavailable(LDAPConnection connection, String base, SearchScope scope, String filter) {
        LDAPSearchException failed = catchThrowableOfType(LDAPSearchException.class,
                () -> connection.search(base, scope, filter));
        assertThat(failed).isNotNull();
        assertThat(failed.getResultCode()).isEqualTo(ResultCode.UNAVAILABLE);
    }
}

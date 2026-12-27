package net.wimpi.crowd.ldap;

import com.unboundid.ldap.sdk.Attribute;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchResult;
import com.unboundid.ldap.sdk.SearchResultEntry;
import com.unboundid.ldap.sdk.SearchScope;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class BindAndSearchTest {

    private static final String USERS = "ou=users,dc=crowd";
    private static final String GROUPS = "ou=groups,dc=crowd";

    private static FakeCrowd crowd;
    private static LdapTestServer server;

    @BeforeAll
    static void startServer() throws Exception {
        crowd = new FakeCrowd()
                .user("alice", "secret", "Alice Smith", "alice@example.com",
                        Map.of("uidNumber", "1001", "gidNumber", "100"))
                .user("bob", "hunter2", "Bob Jones", "bob@example.com",
                        Map.of("uidNumber", "1002", "gidNumber", "100"))
                .user("carol", "", "Carol White", "carol@example.com",
                        Map.of("uidNumber", "1003", "gidNumber", "100"))
                .group("dev", "alice");
        server = LdapTestServer.start(crowd.client, Map.of());
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void validPasswordBinds() throws Exception {
        try (LDAPConnection connection = server.bindAs("alice", "secret")) {
            assertThat(connection.isConnected()).isTrue();
        }
    }

    @Test
    void wrongPasswordIsRefused() {
        LDAPException refused = catchThrowableOfType(LDAPException.class, () -> server.bindAs("alice", "wrong"));
        assertThat(refused.getResultCode()).isEqualTo(ResultCode.INVALID_CREDENTIALS);
    }

    @Test
    void emptyPasswordIsRefused() throws Exception {
        assertThatThrownBy(() -> server.bindAs("carol", "")).isInstanceOf(LDAPException.class);
        verify(crowd.client, never()).authenticateUser(eq("carol"), any());
    }

    /** ApacheDS has a built-in administrator with a well-known password. Only Crowd may let anyone in. */
    @Test
    void builtInAdministratorIsRefused() throws Exception {
        try (LDAPConnection connection = server.connect()) {
            LDAPException refused = catchThrowableOfType(LDAPException.class,
                    () -> connection.bind("uid=admin,ou=system", "secret"));
            assertThat(refused.getResultCode()).isEqualTo(ResultCode.INVALID_CREDENTIALS);
        }
    }

    @Test
    void anonymousSearchIsRefused() throws Exception {
        try (LDAPConnection connection = server.connect()) {
            assertThatThrownBy(() -> connection.search(USERS, SearchScope.SUB, "(uid=alice)"))
                    .isInstanceOf(LDAPException.class);
        }
    }

    @Test
    void findsUserByUid() throws Exception {
        SearchResult result = search(USERS, "(uid=alice)");

        assertThat(result.getEntryCount()).isEqualTo(1);
        SearchResultEntry alice = result.getSearchEntries().get(0);
        assertThat(alice.getDN()).isEqualTo("uid=alice,ou=users,dc=crowd");
        assertThat(alice.getAttributeValue("uid")).isEqualTo("alice");
        assertThat(alice.getAttributeValue("mail")).isEqualTo("alice@example.com");
        assertThat(alice.getAttributeValue("cn")).isEqualTo("Alice Smith");
        assertThat(alice.getAttributeValue("sn")).isEqualTo("Smith");
        assertThat(alice.getAttributeValue("uidNumber")).isEqualTo("1001");
        assertThat(alice.getAttributeValue("gidNumber")).isEqualTo("100");
    }

    @Test
    void unknownUserGivesNoEntries() throws Exception {
        SearchResult result = search(USERS, "(uid=nobody)");

        assertThat(result.getResultCode()).isEqualTo(ResultCode.SUCCESS);
        assertThat(result.getEntryCount()).isZero();
    }

    @Test
    void wildcardListsAllUsers() throws Exception {
        assertThat(search(USERS, "(uid=*)").getSearchEntries())
                .extracting(entry -> entry.getAttributeValue("uid"))
                .containsExactlyInAnyOrder("alice", "bob", "carol");
    }

    @Test
    void listsGroupsWithMembers() throws Exception {
        SearchResult result = search(GROUPS, "(objectClass=*)");

        assertThat(result.getEntryCount()).isEqualTo(1);
        SearchResultEntry dev = result.getSearchEntries().get(0);
        assertThat(dev.getDN()).isEqualTo("uid=dev,ou=groups,dc=crowd");
        assertThat(dev.getAttributeValue("cn")).isEqualTo("dev");
        assertThat(dev.getAttributeValues("member")).containsExactly("uid=alice,ou=users,dc=crowd");
    }

    @Test
    void writesAreRefused() throws Exception {
        try (LDAPConnection connection = server.bindAs("alice", "secret")) {
            assertThatThrownBy(() -> connection.add("uid=eve,ou=users,dc=crowd",
                    new Attribute("objectClass", "inetOrgPerson"),
                    new Attribute("cn", "Eve"),
                    new Attribute("sn", "Eve")))
                    .isInstanceOf(LDAPException.class);
            assertThatThrownBy(() -> connection.modify("uid=alice,ou=users,dc=crowd",
                    new Modification(ModificationType.REPLACE, "mail", "eve@example.com")))
                    .isInstanceOf(LDAPException.class);
            assertThatThrownBy(() -> connection.delete("uid=alice,ou=users,dc=crowd"))
                    .isInstanceOf(LDAPException.class);
        }
    }

    /** As the Jenkins LDAP plugin does. */
    @Test
    void operationalAttributesCanBeRequested() throws Exception {
        try (LDAPConnection connection = server.bindAs("alice", "secret")) {
            SearchResultEntry user = connection.search(USERS, SearchScope.SUB, "(uid=alice)", "*", "+")
                    .getSearchEntry("uid=alice,ou=users,dc=crowd");
            assertThat(user.getAttributeValue("mail")).isEqualTo("alice@example.com");
            assertThat(user.getAttributeValue("nbChildren")).isEqualTo("0");
            assertThat(user.getAttributeValue("nbSubordinates")).isEqualTo("0");

            assertThat(connection.search(GROUPS, SearchScope.SUB, "(cn=dev)", "*", "+").getEntryCount()).isEqualTo(1);
            assertThat(connection.getEntry("uid=alice,ou=users,dc=crowd", "*", "+")).isNotNull();
            assertThat(connection.getEntry(USERS, "*", "+")).isNotNull();
        }
    }

    private static SearchResult search(String base, String filter) throws Exception {
        try (LDAPConnection connection = server.bindAs("alice", "secret")) {
            return connection.search(base, SearchScope.SUB, filter);
        }
    }
}

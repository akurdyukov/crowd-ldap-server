package net.wimpi.crowd.ldap;

import com.unboundid.ldap.sdk.Attribute;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.Modification;
import com.unboundid.ldap.sdk.ModificationType;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchResultEntry;
import com.unboundid.ldap.sdk.SearchScope;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** Bob is in "blocked" and "ops" and not in "dev", which only alice belongs to. */
class AccessControlTest {

    private static final String USERS = "ou=users,dc=crowd";
    private static final String GROUPS = "ou=groups,dc=crowd";
    private static final String DEV = "cn=dev,ou=groups,dc=crowd";
    private static final String BLOCKED = "cn=blocked,ou=groups,dc=crowd";

    private static LdapTestServer server;

    @BeforeAll
    static void startServer() throws Exception {
        FakeCrowd crowd = new FakeCrowd()
                .user("alice", "secret", "Alice Smith", "alice@example.com", Map.of())
                .user("bob", "secret", "Bob Jones", "bob@example.com", Map.of())
                .user("admin", "secret", "Crowd Admin", "admin@example.com", Map.of())
                .user("straße", "secret", "First User", "first@example.com", Map.of())
                .user("strasse", "secret", "Second User", "second@example.com", Map.of())
                .group("dev", "alice")
                .group("ops", "bob")
                .group("blocked", "bob")
                .group("priv", "straße");
        server = LdapTestServer.start(crowd.client, Map.of("emulate.ad.memberof", "true"));
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void usersCannotChangeTheServersOwnEntries() throws Exception {
        try (LDAPConnection connection = server.bindAs("alice", "secret")) {
            // Harmless values: this must fail without them, too.
            assertRefused(() -> connection.modify("cn=nis,ou=schema",
                    new Modification(ModificationType.REPLACE, "m-disabled", "TRUE")));
            assertRefused(() -> connection.add("ou=evil,ou=system",
                    new Attribute("objectClass", "organizationalUnit"), new Attribute("ou", "evil")));
            assertRefused(() -> connection.delete("ou=services,ou=configuration,ou=system"));
            assertRefused(() -> connection.modifyDN("ou=services,ou=configuration,ou=system", "ou=renamed", true));
        }
    }

    private static void assertRefused(Executable write) {
        LDAPException refused = catchThrowableOfType(LDAPException.class, write::execute);
        assertThat(refused).isNotNull();
        assertThat(refused.getResultCode()).isEqualTo(ResultCode.UNWILLING_TO_PERFORM);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "uid=admin,ou=system",
            "uid=alice,ou=system",
            "uid=alice,ou=groups,dc=crowd",
            "cn=alice,ou=system",
            "cn=alice,ou=groups,dc=crowd",
            "cn=Alice Smith,ou=users,dc=crowd",
            "sn=alice,ou=users,dc=crowd",
            "uid=alice+cn=bob,ou=users,dc=crowd",
            "mail=alice,uid=bob,ou=users,dc=crowd"})
    void onlyUserEntriesCanBind(String dn) throws Exception {
        try (LDAPConnection connection = server.connect()) {
            LDAPException refused = catchThrowableOfType(LDAPException.class, () -> connection.bind(dn, "secret"));
            assertThat(refused).isNotNull();
            assertThat(refused.getResultCode()).isEqualTo(ResultCode.INVALID_CREDENTIALS);
        }
    }

    @Test
    void userNameAsCnCanBindAndSearch() throws Exception {
        try (LDAPConnection connection = server.connect()) {
            assertThat(connection.bind("cn=alice,ou=users,dc=crowd", "secret").getResultCode())
                    .isEqualTo(ResultCode.SUCCESS);
            assertThat(connection.search(USERS, SearchScope.SUB, "(uid=bob)").getSearchEntries())
                    .extracting(SearchResultEntry::getDN).containsExactly("uid=bob," + USERS);
        }
    }

    @Test
    void userNameAsCnNeedsThePassword() throws Exception {
        try (LDAPConnection connection = server.connect()) {
            LDAPException refused = catchThrowableOfType(LDAPException.class,
                    () -> connection.bind("cn=alice,ou=users,dc=crowd", "wrong"));
            assertThat(refused).isNotNull();
            assertThat(refused.getResultCode()).isEqualTo(ResultCode.INVALID_CREDENTIALS);
        }
    }

    /** Only logins accept cn=. Entries and members keep their uid= names. */
    @Test
    void userNameAsCnNamesNoMember() throws Exception {
        assertThat(dns(GROUPS, SearchScope.SUB, "(member=cn=bob," + USERS + ")")).isEmpty();
    }

    @Test
    void bindIgnoresCase() throws Exception {
        try (LDAPConnection connection = server.connect()) {
            assertThat(connection.bind("UID=Alice,OU=Users,DC=Crowd", "secret").getResultCode())
                    .isEqualTo(ResultCode.SUCCESS);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "(memberOf=cn=dev*)",
            "(memberOf=*dev*)",
            "(!(memberOf=cn=blo*))",
            "(!(memberOf:1.2.840.113556.1.4.1941:=" + BLOCKED + "))",
            "(!(memberOf>=" + BLOCKED + "))",
            "(!(memberOf~=" + BLOCKED + "))",
            "(|(memberOf=" + DEV + ")(uid=root))",
            "(|(memberOf=" + DEV + ")(mail=root@example.com))",
            "(|(memberOf=" + DEV + ")(employeeType=admin))",
            "(|(memberOf=" + DEV + ")(objectClass=device))"})
    void memberOfConditionsKeepOthersOut(String condition) throws Exception {
        assertThat(dns(USERS, SearchScope.SUB, "(&(uid=bob)" + condition + ")")).isEmpty();
        assertThat(dns("uid=bob," + USERS, SearchScope.BASE, condition)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "(memberOf=" + DEV + ")",
            "(|(memberOf=" + BLOCKED + ")(uid=alice))",
            "(&(objectClass=posixAccount)(memberOf=" + DEV + "))",
            "(&(objectClass=user)(memberOf=" + DEV + ")(mail=alice@example.com))"})
    void memberOfConditionsLetMembersIn(String condition) throws Exception {
        assertThat(dns(USERS, SearchScope.SUB, "(&(uid=alice)" + condition + ")")).hasSize(1);
    }

    @Test
    void groupLookupChecksMember() throws Exception {
        String dev = "uid=dev," + GROUPS;
        assertThat(dns(dev, SearchScope.BASE, "(member=uid=bob," + USERS + ")")).isEmpty();
        assertThat(dns(dev, SearchScope.BASE, "(member=uid=alice," + USERS + ")")).containsExactly(dev);
        assertThat(dns(dev, SearchScope.BASE, "(objectClass=*)")).containsExactly(dev);
    }

    @Test
    void groupSearchAppliesEveryCondition() throws Exception {
        String bob = "(member=uid=bob," + USERS + ")";
        assertThat(dns(GROUPS, SearchScope.SUB, "(&(cn=dev)" + bob + ")")).isEmpty();
        assertThat(dns(GROUPS, SearchScope.SUB, "(&(cn=ops)" + bob + ")")).containsExactly("uid=ops," + GROUPS);
        assertThat(dns(GROUPS, SearchScope.SUB, "(cn=dev)")).containsExactly("uid=dev," + GROUPS);
        assertThat(dns(GROUPS, SearchScope.SUB, "(uid=dev)")).containsExactly("uid=dev," + GROUPS);
        assertThat(dns(GROUPS, SearchScope.SUB, "(uniqueMember=uid=bob," + USERS + ")")).isEmpty();
        assertThat(dns(GROUPS, SearchScope.SUB, "(!" + bob + ")"))
                .containsExactlyInAnyOrder("uid=dev," + GROUPS, "uid=priv," + GROUPS);
        assertThat(dns(GROUPS, SearchScope.SUB, "(|" + bob + "(uniqueMember=uid=bob," + USERS + "))"))
                .containsExactlyInAnyOrder("uid=ops," + GROUPS, "uid=blocked," + GROUPS);
        assertThat(dns(GROUPS, SearchScope.SUB, "(&(objectClass=posixGroup)(cn=dev))"))
                .containsExactly("uid=dev," + GROUPS);
    }

    @Test
    void similarNamesDoNotShareCachedEntries() throws Exception {
        assertThat(dns(USERS, SearchScope.SUB, "(&(uid=straße)(memberOf=cn=priv," + GROUPS + "))")).hasSize(1);
        assertThat(dns(USERS, SearchScope.SUB, "(&(uid=strasse)(memberOf=cn=priv," + GROUPS + "))")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"(memberOf=" + DEV + ")", "(!(memberOf=" + BLOCKED + "))", "(memberOf=*)"})
    void memberOfFindsNobodyWhenItIsTurnedOff(String condition) throws Exception {
        FakeCrowd crowd = new FakeCrowd()
                .user("bob", "secret", "Bob Jones", "bob@example.com", Map.of())
                .group("blocked", "bob");
        try (LdapTestServer plain = LdapTestServer.start(crowd.client, Map.of());
             LDAPConnection connection = plain.bindAs("bob", "secret")) {
            assertThat(connection.search(USERS, SearchScope.SUB, "(&(uid=bob)" + condition + ")").getEntryCount())
                    .isZero();
        }
    }

    private static List<String> dns(String base, SearchScope scope, String filter) throws Exception {
        try (LDAPConnection connection = server.bindAs("alice", "secret")) {
            return connection.search(base, scope, filter).getSearchEntries().stream()
                    .map(SearchResultEntry::getDN).toList();
        }
    }
}

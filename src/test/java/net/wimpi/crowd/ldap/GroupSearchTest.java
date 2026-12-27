package net.wimpi.crowd.ldap;

import com.unboundid.ldap.sdk.DN;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchResult;
import com.unboundid.ldap.sdk.SearchResultEntry;
import com.unboundid.ldap.sdk.SearchScope;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GroupSearchTest {

    private static final String USERS = "ou=users,dc=crowd";
    private static final String GROUPS = "ou=groups,dc=crowd";
    private static final String ALICE = "uid=alice,ou=users,dc=crowd";

    private static LdapTestServer plain;
    private static LdapTestServer memberOf;
    private static LdapTestServer nestedAndMapped;

    @BeforeAll
    static void startServers() throws Exception {
        FakeCrowd crowd = new FakeCrowd()
                .user("alice", "secret", "Alice Smith", "alice@example.com", Map.of())
                .user("bob", "secret", "Bob Jones", "bob@example.com", Map.of())
                .group("dev", "alice")
                .group("ops", "bob")
                .group("Dev, Ops", "alice")
                .nested("all-staff", "alice", "bob");
        plain = LdapTestServer.start(crowd.client, Map.of());
        memberOf = LdapTestServer.start(crowd.client, Map.of("emulate.ad.memberof", "true"));
        nestedAndMapped = LdapTestServer.start(crowd.client, Map.of(
                "emulate.ad.memberof", "true",
                "emulate.ad.include.nested", "true",
                "map.member.cn", "dev",
                "map.member.ou", "groups",
                "map.member.dc", "crowd",
                "map.member.gid", "27"));
    }

    @AfterAll
    static void stopServers() throws Exception {
        for (LdapTestServer server : new LdapTestServer[]{plain, memberOf, nestedAndMapped}) {
            if (server != null) {
                server.close();
            }
        }
    }

    @Test
    void memberOfListsDirectGroups() throws Exception {
        assertThat(groupNames(user(memberOf, "alice"))).containsExactlyInAnyOrder("dev", "Dev, Ops");
    }

    @Test
    void memberOfIncludesNestedGroups() throws Exception {
        assertThat(groupNames(user(nestedAndMapped, "alice")))
                .containsExactlyInAnyOrder("dev", "Dev, Ops", "all-staff");
    }

    @Test
    void groupNameWithCommaIsEscaped() throws Exception {
        assertThat(user(memberOf, "alice").getAttributeValues("memberOf"))
                .contains("cn=Dev\\, Ops,ou=groups,dc=crowd");
    }

    @Test
    void memberOfFilterMatches() throws Exception {
        assertThat(search(memberOf, ALICE, SearchScope.BASE, "(memberOf=cn=dev,ou=groups,dc=crowd)").getEntryCount())
                .isEqualTo(1);
    }

    @Test
    void memberOfFilterRejectsOtherGroup() throws Exception {
        assertThat(search(memberOf, ALICE, SearchScope.BASE, "(memberOf=cn=ops,ou=groups,dc=crowd)").getEntryCount())
                .isZero();
    }

    @Test
    void subtreeSearchAppliesMemberOfFilter() throws Exception {
        assertThat(uids(memberOf, "(&(uid=alice)(memberOf=cn=dev,ou=groups,dc=crowd))")).containsExactly("alice");
        assertThat(uids(memberOf, "(&(uid=bob)(memberOf=cn=dev,ou=groups,dc=crowd))")).isEmpty();
    }

    @Test
    void memberOfFilterAcceptsAnyOfSeveralGroups() throws Exception {
        String devOrOps = "(|(memberOf=cn=dev,ou=groups,dc=crowd)(memberOf=cn=ops,ou=groups,dc=crowd))";
        assertThat(uids(memberOf, "(&(uid=alice)" + devOrOps + ")")).containsExactly("alice");
        assertThat(uids(memberOf, "(&(uid=bob)" + devOrOps + ")")).containsExactly("bob");
    }

    @Test
    void negatedMemberOfFilterExcludesMembers() throws Exception {
        assertThat(uids(memberOf, "(&(uid=alice)(!(memberOf=cn=dev,ou=groups,dc=crowd)))")).isEmpty();
        assertThat(uids(memberOf, "(&(uid=bob)(!(memberOf=cn=dev,ou=groups,dc=crowd)))")).containsExactly("bob");
    }

    @Test
    void memberOfFilterMatchesNobodyWhenEmulationIsOff() throws Exception {
        assertThat(uids(plain, "(&(uid=alice)(memberOf=cn=dev,ou=groups,dc=crowd))")).isEmpty();
    }

    @Test
    void memberFilterFindsUsersGroups() throws Exception {
        assertThat(cns(memberOf, "(member=uid=bob,ou=users,dc=crowd)")).containsExactly("ops");
        assertThat(cns(memberOf, "(&(objectClass=groupOfNames)(member=uid=bob,ou=users,dc=crowd))"))
                .containsExactly("ops");
    }

    @Test
    void mappedGroupSetsGid() throws Exception {
        assertThat(user(nestedAndMapped, "alice").getAttributeValue("gidNumber")).isEqualTo("27");
        assertThat(user(nestedAndMapped, "bob").getAttributeValue("gidNumber")).isNull();
    }

    @Test
    void userWithoutUnixAttributes() throws Exception {
        SearchResultEntry alice = user(plain, "alice");
        assertThat(alice.getAttributeValue("mail")).isEqualTo("alice@example.com");
        assertThat(alice.hasAttribute("uidNumber")).isFalse();
        assertThat(alice.hasAttribute("gidNumber")).isFalse();
    }

    @Test
    void gidNumberFilterGivesNoEntries() throws Exception {
        SearchResult result = search(memberOf, USERS, SearchScope.SUB, "(gidNumber=27)");
        assertThat(result.getResultCode()).isEqualTo(ResultCode.SUCCESS);
        assertThat(result.getEntryCount()).isZero();
    }

    private static SearchResult search(LdapTestServer server, String base, SearchScope scope, String filter)
            throws Exception {
        try (LDAPConnection connection = server.bindAs("alice", "secret")) {
            return connection.search(base, scope, filter);
        }
    }

    private static SearchResultEntry user(LdapTestServer server, String name) throws Exception {
        List<SearchResultEntry> entries =
                search(server, USERS, SearchScope.SUB, "(uid=" + name + ")").getSearchEntries();
        assertThat(entries).hasSize(1);
        return entries.get(0);
    }

    private static List<String> uids(LdapTestServer server, String filter) throws Exception {
        return search(server, USERS, SearchScope.SUB, filter).getSearchEntries().stream()
                .map(entry -> entry.getAttributeValue("uid")).toList();
    }

    private static List<String> cns(LdapTestServer server, String filter) throws Exception {
        return search(server, GROUPS, SearchScope.SUB, filter).getSearchEntries().stream()
                .map(entry -> entry.getAttributeValue("cn")).toList();
    }

    private static List<String> groupNames(SearchResultEntry user) throws Exception {
        List<String> names = new ArrayList<>();
        for (String dn : user.getAttributeValues("memberOf")) {
            names.add(new DN(dn).getRDN().getAttributeValues()[0]);
        }
        return names;
    }
}

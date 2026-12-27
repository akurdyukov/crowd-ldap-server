package net.wimpi.crowd.ldap;

import com.atlassian.crowd.embedded.api.SearchRestriction;
import com.atlassian.crowd.exception.GroupNotFoundException;
import com.atlassian.crowd.exception.InvalidAuthenticationException;
import com.atlassian.crowd.exception.UserNotFoundException;
import com.atlassian.crowd.model.group.Group;
import com.atlassian.crowd.model.user.User;
import com.atlassian.crowd.model.user.UserWithAttributes;
import com.atlassian.crowd.search.query.entity.restriction.TermRestriction;
import com.atlassian.crowd.service.client.CrowdClient;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * An in-memory Crowd behind a mocked {@link CrowdClient}. Tests can change it while the server runs.
 */
class FakeCrowd {

    private record Account(String name, String password, String displayName, String mail,
                           Map<String, String> attributes) {
    }

    final CrowdClient client = mock(CrowdClient.class);

    private final Map<String, Account> users = new ConcurrentSkipListMap<>(String.CASE_INSENSITIVE_ORDER);
    private final Map<String, Set<String>> directMembers = new ConcurrentSkipListMap<>(String.CASE_INSENSITIVE_ORDER);
    private final Map<String, Set<String>> nestedMembers = new ConcurrentHashMap<>();

    FakeCrowd() throws Exception {
        when(client.authenticateUser(anyString(), anyString())).thenAnswer(call -> {
            Account account = account(call.getArgument(0));
            if (!account.password().equals(call.getArgument(1))) {
                throw new InvalidAuthenticationException("wrong password");
            }
            return user(account);
        });
        when(client.getUser(anyString())).thenAnswer(call -> user(account(call.getArgument(0))));
        when(client.getUserWithAttributes(anyString())).thenAnswer(call -> user(account(call.getArgument(0))));
        when(client.searchUserNames(any(), anyInt(), anyInt())).thenAnswer(call -> {
            SearchRestriction restriction = call.getArgument(0);
            if (restriction instanceof TermRestriction<?> term) {
                Account account = users.get(String.valueOf(term.getValue()));
                return account == null ? List.of() : List.of(account.name());
            }
            return users.values().stream().map(Account::name).toList();
        });

        when(client.getGroup(anyString())).thenAnswer(call -> group(call.getArgument(0)));
        when(client.searchGroupNames(any(), anyInt(), anyInt())).thenAnswer(call -> List.copyOf(directMembers.keySet()));
        when(client.getNamesOfUsersOfGroup(anyString(), anyInt(), anyInt())).thenAnswer(call -> {
            Set<String> members = directMembers.get(call.<String>getArgument(0));
            if (members == null) {
                throw new GroupNotFoundException(call.getArgument(0));
            }
            return List.copyOf(members);
        });
        when(client.getGroupsForUser(anyString(), anyInt(), anyInt())).thenAnswer(call ->
                groupsOf(directMembers, call.getArgument(0)).stream().map(FakeCrowd::mockGroup).toList());
        when(client.getNamesOfGroupsForUser(anyString(), anyInt(), anyInt())).thenAnswer(call ->
                groupsOf(directMembers, call.getArgument(0)));
        when(client.getNamesOfGroupsForNestedUser(anyString(), anyInt(), anyInt())).thenAnswer(call -> {
            Set<String> all = new ConcurrentSkipListSet<>(groupsOf(directMembers, call.getArgument(0)));
            all.addAll(groupsOf(nestedMembers, call.getArgument(0)));
            return List.copyOf(all);
        });
    }

    FakeCrowd user(String name, String password, String displayName, String mail, Map<String, String> attributes) {
        users.put(name, new Account(name, password, displayName, mail, attributes));
        return this;
    }

    /** Sets the direct members of a group, creating the group if needed. */
    FakeCrowd group(String name, String... members) {
        directMembers.put(name, new ConcurrentSkipListSet<>(List.of(members)));
        return this;
    }

    /** Makes the users members of the group only through another group. */
    FakeCrowd nested(String name, String... members) {
        directMembers.putIfAbsent(name, new ConcurrentSkipListSet<>());
        nestedMembers.put(name, new ConcurrentSkipListSet<>(List.of(members)));
        return this;
    }

    private Account account(String name) throws UserNotFoundException {
        Account account = users.get(name);
        if (account == null) {
            throw new UserNotFoundException(name);
        }
        return account;
    }

    private Group group(String name) throws GroupNotFoundException {
        return directMembers.keySet().stream()
                .filter(name::equalsIgnoreCase)
                .findFirst()
                .map(FakeCrowd::mockGroup)
                .orElseThrow(() -> new GroupNotFoundException(name));
    }

    private static List<String> groupsOf(Map<String, Set<String>> groups, String user) {
        return groups.entrySet().stream()
                .filter(entry -> entry.getValue().contains(user))
                .map(Map.Entry::getKey)
                .toList();
    }

    private static User user(Account account) {
        String[] names = account.displayName().split(" ", 2);
        UserWithAttributes user = mock(UserWithAttributes.class, withSettings().stubOnly());
        when(user.getName()).thenReturn(account.name());
        when(user.getDisplayName()).thenReturn(account.displayName());
        when(user.getFirstName()).thenReturn(names[0]);
        when(user.getLastName()).thenReturn(names[names.length - 1]);
        when(user.getEmailAddress()).thenReturn(account.mail());
        when(user.getValue(anyString())).thenAnswer(call -> account.attributes().get(call.<String>getArgument(0)));
        return user;
    }

    private static Group mockGroup(String name) {
        Group group = mock(Group.class, withSettings().stubOnly());
        when(group.getName()).thenReturn(name);
        when(group.getDescription()).thenReturn(name + " group");
        return group;
    }
}

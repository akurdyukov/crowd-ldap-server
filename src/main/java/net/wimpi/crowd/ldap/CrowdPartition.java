package net.wimpi.crowd.ldap;

import com.atlassian.crowd.embedded.api.SearchRestriction;
import com.atlassian.crowd.exception.GroupNotFoundException;
import com.atlassian.crowd.exception.UserNotFoundException;
import com.atlassian.crowd.model.group.Group;
import com.atlassian.crowd.model.user.UserWithAttributes;
import com.atlassian.crowd.search.query.entity.restriction.*;
import com.atlassian.crowd.search.query.entity.restriction.constants.UserTermKeys;
import com.atlassian.crowd.service.client.CrowdClient;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import org.apache.directory.api.ldap.model.constants.SchemaConstants;
import org.apache.directory.api.ldap.model.cursor.EmptyCursor;
import org.apache.directory.api.ldap.model.cursor.ListCursor;
import org.apache.directory.api.ldap.model.entry.DefaultEntry;
import org.apache.directory.api.ldap.model.entry.Entry;
import org.apache.directory.api.ldap.model.exception.LdapException;
import org.apache.directory.api.ldap.model.exception.LdapInvalidDnException;
import org.apache.directory.api.ldap.model.exception.LdapServiceUnavailableException;
import org.apache.directory.api.ldap.model.filter.ExprNode;
import org.apache.directory.api.ldap.model.message.ResultCodeEnum;
import org.apache.directory.api.ldap.model.name.Dn;
import org.apache.directory.api.ldap.model.name.Rdn;
import org.apache.directory.api.ldap.model.schema.SchemaManager;
import org.apache.directory.server.core.api.entry.ClonedServerEntry;
import org.apache.directory.server.core.api.filtering.EntryFilteringCursor;
import org.apache.directory.server.core.api.filtering.EntryFilteringCursorImpl;
import org.apache.directory.server.core.api.interceptor.context.*;
import org.apache.directory.server.core.api.partition.Partition;
import org.apache.directory.server.core.api.partition.PartitionReadTxn;
import org.apache.directory.server.core.api.partition.PartitionTxn;
import org.apache.directory.server.core.api.partition.PartitionWriteTxn;
import org.apache.directory.server.core.api.partition.Subordinates;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.lang.Math.abs;

/**
 * A partition that bridges to the CrowdClient/Crowd REST interface.
 * <p>
 * Currently this implementation is read only.
 *
 * @author Dieter Wimberger
 */
public class CrowdPartition implements Partition {
    private static final Logger log = LoggerFactory.getLogger(CrowdPartition.class);

    private final CrowdClient crowdClient;

    private final String gidCn;
    private final String gidOu;
    private final String gidDc;
    private final Integer gid;


    // AD memberOf Emulation
    private final boolean emulateADmemberOf;
    private final boolean includeNested;

    private String id;
    private AtomicBoolean initialized;
    /** Users and groups loaded from Crowd, by Crowd name. LDAP's own normalization treats some names as equal. */
    private final Cache<String, Entry> entryCache;

    private SchemaManager schemaManager;
    private CrowdNames names;
    private SearchFilters filters;

    private Entry crowdEntry;
    private Entry crowdGroupsEntry;
    private Entry crowdUsersEntry;

    public CrowdPartition(CrowdClient client, boolean emulateADMemberOf, boolean includeNested, String mgidcn, String mgiddc, String mgidou, Integer mgid, Duration cacheTtl) {
        crowdClient = client;
        entryCache = CacheBuilder.newBuilder().maximumSize(300).expireAfterWrite(cacheTtl).build();
        initialized = new AtomicBoolean(false);
        emulateADmemberOf = emulateADMemberOf;
        this.includeNested = includeNested;
        gidCn = mgidcn;
        gidDc = mgiddc;
        gidOu = mgidou;
        gid = mgid;
    }

    public void initialize() {
        if (initialized.getAndSet(true)) {
            // already initialized
            return;
        }

        log.debug("==> CrowdPartition::init");
        log.info("Initializing {} with suffix {}", this.getClass().getSimpleName(), CrowdNames.CROWD_DN);

        // Create LDAP Dn
        Dn crowdDn;
        try {
            crowdDn = new Dn(this.schemaManager, CrowdNames.CROWD_DN);
        } catch (LdapInvalidDnException e) {
            log.error("Cannot create crowd DN", e);
            return;
        }

        Rdn rdn = crowdDn.getRdn();

        // Create crowd entry
        // dn: dc=example,dc=com
        // objectclass: top
        // objectclass: domain
        // dc: crowd
        // description: Crowd Domain
        crowdEntry = new DefaultEntry(schemaManager, crowdDn);

        crowdEntry.put(SchemaConstants.OBJECT_CLASS_AT, SchemaConstants.TOP_OC, SchemaConstants.DOMAIN_OC);
        crowdEntry.put(SchemaConstants.DC_AT, rdn.getAva().getValue().toString());
        crowdEntry.put("description", "Crowd Domain");

        // Create group entry
        // dn: ou=groups, dc=crowd
        // objectClass: top
        // objectClass: organizationalUnit
        // ou: groups

        Dn groupDn;
        try {
            groupDn = new Dn(schemaManager, CrowdNames.GROUPS_DN);
        } catch (LdapInvalidDnException e) {
            log.error("Cannot create group DN", e);
            return;
        }

        crowdGroupsEntry = new DefaultEntry(schemaManager, groupDn);
        crowdGroupsEntry.put(SchemaConstants.OBJECT_CLASS_AT, SchemaConstants.TOP_OC, SchemaConstants.ORGANIZATIONAL_UNIT_OC);
        crowdGroupsEntry.put(SchemaConstants.OU_AT, "groups");
        crowdGroupsEntry.put("description", "Crowd Groups");

        // Create users entry
        // dn: ou=users, dc=crowd
        // objectClass: top
        // objectClass: organizationalUnit
        // ou: users
        Dn usersDn;
        try {
            usersDn = new Dn(this.schemaManager, CrowdNames.USERS_DN);
        } catch (LdapInvalidDnException e) {
            log.error("Cannot create users DN", e);
            return;
        }

        crowdUsersEntry = new DefaultEntry(schemaManager, usersDn);
        crowdUsersEntry.put(SchemaConstants.OBJECT_CLASS_AT, SchemaConstants.TOP_OC, SchemaConstants.ORGANIZATIONAL_UNIT_OC);
        crowdUsersEntry.put(SchemaConstants.OU_AT, "users");
        crowdUsersEntry.put("description", "Crowd Users");

        log.debug("<== CrowdPartition::init");
    }

    @Override
    public void repair() throws Exception {
    }

    public boolean isInitialized() {
        return initialized.get();
    }

    @Override
    public void destroy(PartitionTxn partitionTxn) throws LdapException {
        log.info("destroying partition");
        crowdClient.shutdown();
    }

    public Dn getSuffixDn() {
        return crowdEntry.getDn();
    }

    @Override
    public void setSuffixDn(Dn dn) throws LdapInvalidDnException {
        crowdEntry.setDn(dn);
    }

    public SchemaManager getSchemaManager() {
        return schemaManager;
    }

    public void setSchemaManager(SchemaManager schemaManager) {
        this.schemaManager = schemaManager;
        names = new CrowdNames(schemaManager);
        filters = new SearchFilters(schemaManager);
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    private boolean isCrowd(Dn dn) {
        return crowdEntry.getDn().equals(dn);
    }

    private boolean isCrowdGroups(Dn dn) {
        return crowdGroupsEntry.getDn().equals(dn);
    }

    private boolean isCrowdUsers(Dn dn) {
        return crowdUsersEntry.getDn().equals(dn);
    }


    // potentialy problematic but we maybe can found some better
    // TODO: remove this
    private static int hash(String s) {
        int h = 0;
        for (int i = 0; i < s.length(); i++) {
            h = h + s.charAt(i);
        }
        return abs(h);
    }

    /** The groups to show in a user's {@code memberOf} attribute. */
    private Set<Dn> memberOfGroups(String user) throws Exception {
        Set<Dn> groups = new LinkedHashSet<>();
        for (String group : crowdClient.getNamesOfGroupsForUser(user, 0, Integer.MAX_VALUE)) {
            groups.add(names.memberOf(group));
        }
        if (includeNested) {
            for (String group : crowdClient.getNamesOfGroupsForNestedUser(user, 0, Integer.MAX_VALUE)) {
                groups.add(names.memberOf(group));
            }
        }
        return groups;
    }

    /** The {@code memberOf} DN of the group whose members get the configured gid, or null if none is configured. */
    @Nullable
    private Dn gidGroup() throws LdapInvalidDnException {
        if (gid == null) {
            return null;
        }
        return new Dn(schemaManager, "cn=" + Rdn.escapeValue(gidCn)
                + ",ou=" + Rdn.escapeValue(gidOu) + ",dc=" + Rdn.escapeValue(gidDc));
    }

    private static void putIfPresent(Entry entry, String attribute, @Nullable String value) throws LdapException {
        if (value != null) {
            entry.put(attribute, value);
        }
    }

    private static LdapException unavailable(Exception cause) {
        log.warn("Crowd request failed", cause);
        return new LdapServiceUnavailableException(ResultCodeEnum.UNAVAILABLE, "Crowd is not available.");
    }

    /** Returns null if Crowd has no such user, and fails if Crowd cannot tell. */
    @Nullable
    private Entry createUserEntry(Dn dn) throws LdapException {
        String user = CrowdNames.nameOf(dn);
        String cacheKey = "user/" + user;
        Entry cached = entryCache.getIfPresent(cacheKey);
        if (cached != null) {
            return cached;
        }

        try {
            // 1. Obtain from Crowd
            UserWithAttributes u = crowdClient.getUserWithAttributes(user);
            if (u == null) {
                return null;
            }

            // 2. Create entry
            Entry userEntry = new DefaultEntry(schemaManager, dn);
            userEntry.put(SchemaConstants.OBJECT_CLASS_AT,
                    SchemaConstants.TOP_OC,
                    SchemaConstants.ORGANIZATIONAL_PERSON_OC,
                    SchemaConstants.PERSON_OC,
                    SchemaConstants.INET_ORG_PERSON_OC);
            userEntry.put(SchemaConstants.UID_AT, user);
            putIfPresent(userEntry, SchemaConstants.CN_AT, u.getDisplayName());
            putIfPresent(userEntry, "mail", u.getEmailAddress());
            putIfPresent(userEntry, "givenname", u.getFirstName());
            putIfPresent(userEntry, SchemaConstants.SN_AT, u.getLastName());
            userEntry.put(SchemaConstants.OU_AT, "users");
            putIfPresent(userEntry, SchemaConstants.UID_NUMBER_AT, u.getValue("uidNumber"));
            putIfPresent(userEntry, SchemaConstants.GID_NUMBER_AT, u.getValue("gidNumber"));
            userEntry.put(SchemaConstants.HOME_DIRECTORY_AT, "/home/" + user + "/");
            userEntry.put(SchemaConstants.LOGIN_SHELL_AT, "/bin/bash");
            userEntry.put(SchemaConstants.GECOS_AT, "crowd user");

            if (emulateADmemberOf) {
                Set<Dn> groups = memberOfGroups(user);
                for (Dn group : groups) {
                    userEntry.add(MEMBER_OF, group.getName());
                }
                if (u.getValue("gidNumber") == null && groups.contains(gidGroup())) {
                    userEntry.put(SchemaConstants.GID_NUMBER_AT, String.valueOf(gid));
                }
            }

            log.debug("Loaded {}", userEntry);
            entryCache.put(cacheKey, userEntry);
            return userEntry;
        } catch (UserNotFoundException e) {
            return null;
        } catch (LdapException e) {
            log.warn("Cannot represent user {} in LDAP", user, e);
            return null;
        } catch (Exception e) {
            throw unavailable(e);
        }
    }

    /** Returns null if Crowd has no such group, and fails if Crowd cannot tell. */
    @Nullable
    private Entry createGroupEntry(Dn dn) throws LdapException {
        String group = CrowdNames.nameOf(dn);
        // Groups can be looked up by uid and, as in memberOf, by cn. The entry repeats the DN that was asked for.
        String cacheKey = "group/" + dn.getRdn().getNormType() + "/" + group;
        Entry cached = entryCache.getIfPresent(cacheKey);
        if (cached != null) {
            return cached;
        }

        try {
            // 1. Obtain from crowd
            Group g = crowdClient.getGroup(group);

            // 2. Create entry
            Entry groupEntry = new DefaultEntry(schemaManager, dn);
            groupEntry.put(SchemaConstants.OBJECT_CLASS_AT, SchemaConstants.GROUP_OF_NAMES_OC);
            groupEntry.put(SchemaConstants.CN_AT, g.getName());
            putIfPresent(groupEntry, SchemaConstants.DESCRIPTION_AT, g.getDescription());
            groupEntry.put(SchemaConstants.GID_NUMBER_AT, String.valueOf(hash(g.getName())));
            for (String user : crowdClient.getNamesOfUsersOfGroup(group, 0, Integer.MAX_VALUE)) {
                groupEntry.add(SchemaConstants.MEMBER_AT, names.user(user).getName());
            }

            entryCache.put(cacheKey, groupEntry);
            return groupEntry;
        } catch (GroupNotFoundException e) {
            return null;
        } catch (LdapException e) {
            log.warn("Cannot represent group {} in LDAP", group, e);
            return null;
        } catch (Exception e) {
            throw unavailable(e);
        }
    }

    /** Finds the entry with the given DN, loading it from Crowd if needed. Returns null if there is none. */
    @Nullable
    private Entry resolve(Dn requested) throws LdapException {
        Dn dn = requested.isSchemaAware() ? requested : new Dn(schemaManager, requested);
        if (isCrowd(dn)) {
            return crowdEntry;
        }
        if (isCrowdGroups(dn)) {
            return crowdGroupsEntry;
        }
        if (isCrowdUsers(dn)) {
            return crowdUsersEntry;
        }
        if (names.userOf(dn).isPresent()) {
            return createUserEntry(dn);
        }
        if (dn.size() == 3 && dn.getRdn().size() == 1 && isCrowdGroups(dn.getParent())) {
            return createGroupEntry(dn);
        }
        return null;
    }

    @Override
    @Nullable
    public Entry lookup(LookupOperationContext ctx) throws LdapException {
        Entry entry = resolve(ctx.getDn());
        return entry == null ? null : new ClonedServerEntry(entry);
    }

    @Override
    public boolean hasEntry(HasEntryOperationContext ctx) throws LdapException {
        return resolve(ctx.getDn()) != null;
    }

    private EntryFilteringCursor results(SearchOperationContext ctx, List<Entry> entries) {
        return new EntryFilteringCursorImpl(new ListCursor<>(entries), ctx, schemaManager);
    }

    private EntryFilteringCursor findObject(SearchOperationContext ctx, ExprNode filter) throws LdapException {
        Dn dn = ctx.getDn();
        Entry entry = resolve(dn);
        if (entry == null) {
            return results(ctx, List.of());
        }
        boolean isGroup = dn.size() == 3 && isCrowdGroups(entry.getDn().getParent());
        boolean matches = isGroup ? filters.matches(filter, entry) : userMatches(filter, entry);
        return results(ctx, matches ? List.of(entry) : List.of());
    }

    /**
     * Without a {@code memberOf} condition, only the {@code uid} counts: existing clients also send
     * conditions on attributes that Crowd users do not have.
     */
    private boolean userMatches(ExprNode filter, Entry user) {
        return !SearchFilters.mentionsMemberOf(filter) || filters.matches(filter, user);
    }

    private EntryFilteringCursor findOneLevel(SearchOperationContext ctx) throws LdapException {
        Dn dn = ctx.getDn();
        try {
            if (isCrowdGroups(dn)) {
                return results(ctx, findGroups(ctx.getFilter()));
            }
            if (isCrowdUsers(dn)) {
                return results(ctx, findUsers(ctx.getFilter()));
            }
        } catch (LdapException e) {
            throw e;
        } catch (Exception e) {
            throw unavailable(e);
        }
        // Searches from dc=crowd itself also find nothing. ApacheDS looks there at startup for entries
        // with administrative roles, and must not be given ordinary ones.
        return results(ctx, List.of());
    }

    private List<Entry> findGroups(ExprNode filter) throws Exception {
        List<String> groups;
        Optional<String> member = SearchFilters.requestedValue(filter, SchemaConstants.MEMBER_AT_OID)
                .filter(value -> !"*".equals(value));
        if (member.isPresent()) {
            if (!Dn.isValid(member.get())) {
                return List.of();
            }
            Optional<String> user = names.userOf(new Dn(schemaManager, member.get()));
            if (user.isEmpty()) {
                return List.of();
            }
            try {
                groups = crowdClient.getGroupsForUser(user.get(), 0, Integer.MAX_VALUE).stream()
                        .map(Group::getName).toList();
            } catch (UserNotFoundException e) {
                return List.of();
            }
        } else {
            groups = crowdClient.searchGroupNames(NullRestrictionImpl.INSTANCE, 0, Integer.MAX_VALUE);
        }

        List<Entry> entries = new ArrayList<>();
        for (String group : groups) {
            Entry entry = createGroupEntry(names.group(group));
            if (entry != null && filters.matches(filter, entry)) {
                entries.add(entry);
            }
        }
        return entries;
    }

    private List<Entry> findUsers(ExprNode filter) throws Exception {
        if (SearchFilters.requestedValue(filter, SchemaConstants.GID_NUMBER_AT_OID).isPresent()) {
            // Crowd cannot search by this attribute through the client.
            return List.of();
        }
        String uid = SearchFilters.requestedValue(filter, SchemaConstants.UID_AT_OID).orElse("");
        if (uid.isEmpty()) {
            return List.of();
        }
        // A "contains *" restriction finds nobody, so ask for everybody without one.
        SearchRestriction restriction = "*".equals(uid)
                ? NullRestrictionImpl.INSTANCE
                : new TermRestriction<>(UserTermKeys.USERNAME, MatchMode.EXACTLY_MATCHES, uid);

        List<Entry> entries = new ArrayList<>();
        for (String user : crowdClient.searchUserNames(restriction, 0, Integer.MAX_VALUE)) {
            Entry entry = createUserEntry(names.user(user));
            if (entry != null && userMatches(filter, entry)) {
                entries.add(entry);
            }
        }
        return entries;
    }

    private EntryFilteringCursor findSubTree(SearchOperationContext ctx) throws LdapException {
        Dn dn = ctx.getDn();

        log.debug("findSubTree()::dn={}", dn.getName());
        // Will only search at one level
        return findOneLevel(ctx);
    }

    /**
     * Build search result.
     * -base: the node itself
     * -one: one level under the node
     * -sub: all node under the node
     *
     * @param ctx search context
     * @return cursor
     */
    @Override
    public EntryFilteringCursor search(SearchOperationContext ctx) throws LdapException {
        log.debug("search((dn={}, filter={}, scope={})", ctx.getDn(), ctx.getFilter(), ctx.getScope());

        switch (ctx.getScope()) {
            case OBJECT:
                return findObject(ctx, ctx.getFilter());
            case ONELEVEL:
                return findOneLevel(ctx);
            case SUBTREE:
                return findSubTree(ctx);
            default:
                // return an empty result
                return new EntryFilteringCursorImpl(new EmptyCursor<>(), ctx, this.schemaManager);
        }
    }

    public void unbind(UnbindOperationContext opContext) {
        log.debug("unbind()::opContext={}", opContext);
    }

    @Override
    public void dumpIndex(PartitionTxn partitionTxn, OutputStream outputStream, String s) throws IOException {

    }

    @Override
    public PartitionReadTxn beginReadTransaction() {
        return new PartitionReadTxn();
    }

    @Override
    public PartitionWriteTxn beginWriteTransaction() {
        throw new UnsupportedOperationException(MODIFICATION_NOT_ALLOWED_MSG);
    }

    @Override
    public String getContextCsn(PartitionTxn partitionTxn) {
        return null;
    }

    @Override
    public void saveContextCsn(PartitionTxn partitionTxn) throws LdapException {

    }

    @Override
    public Subordinates getSubordinates(PartitionTxn partitionTxn, Entry entry) throws LdapException {
        // ApacheDS reads the counts when a client asks for operational attributes ("+"),
        // so null fails the whole search (error code 80)
        Subordinates subordinates = new Subordinates();
        subordinates.setNbChildren(0);
        subordinates.setNbSubordinates(0);
        return subordinates;
    }

    // The following methods are not supported by this partition, because it is
    // readonly.

    public void add(AddOperationContext opContext) throws LdapException {
        throw new LdapException(MODIFICATION_NOT_ALLOWED_MSG);
    }

    public Entry delete(DeleteOperationContext opContext)
            throws LdapException {
        throw new LdapException(
                MODIFICATION_NOT_ALLOWED_MSG);
    }

    public void modify(ModifyOperationContext ctx)
            throws LdapException {
        throw new LdapException(
                MODIFICATION_NOT_ALLOWED_MSG);
    }

    public void move(MoveOperationContext opContext) throws LdapException {
        throw new LdapException(MODIFICATION_NOT_ALLOWED_MSG);
    }

    public void rename(RenameOperationContext opContext) throws LdapException {
        throw new LdapException(MODIFICATION_NOT_ALLOWED_MSG);
    }

    public void moveAndRename(MoveAndRenameOperationContext opContext) throws LdapException {
        throw new LdapException(MODIFICATION_NOT_ALLOWED_MSG);
    }

    public void sync() {
    }

    private static final String MEMBER_OF = "memberOf";

    /**
     * Error message, if someone tries to modify the partition
     */
    private static final String MODIFICATION_NOT_ALLOWED_MSG = "This simple partition does not allow modification.";

}//class CrowdPartition
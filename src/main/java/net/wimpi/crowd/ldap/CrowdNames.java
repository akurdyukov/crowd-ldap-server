package net.wimpi.crowd.ldap;

import org.apache.directory.api.ldap.model.constants.SchemaConstants;
import org.apache.directory.api.ldap.model.exception.LdapInvalidDnException;
import org.apache.directory.api.ldap.model.name.Dn;
import org.apache.directory.api.ldap.model.name.Rdn;
import org.apache.directory.api.ldap.model.schema.SchemaManager;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Translates between Crowd names and LDAP distinguished names.
 */
final class CrowdNames {

    static final String CROWD_DN = "dc=crowd";
    static final String GROUPS_DN = "ou=groups," + CROWD_DN;
    static final String USERS_DN = "ou=users," + CROWD_DN;

    private final SchemaManager schemaManager;

    CrowdNames(SchemaManager schemaManager) {
        this.schemaManager = schemaManager;
    }

    /** The DN of a user's entry. */
    Dn user(String name) throws LdapInvalidDnException {
        return new Dn(schemaManager, "uid=" + Rdn.escapeValue(name) + "," + USERS_DN);
    }

    /** The DN of a group's entry. Existing clients know groups by {@code uid}, unlike in {@link #memberOf}. */
    Dn group(String name) throws LdapInvalidDnException {
        return new Dn(schemaManager, "uid=" + Rdn.escapeValue(name) + "," + GROUPS_DN);
    }

    /** The DN that stands for a group in a user's {@code memberOf} attribute. */
    Dn memberOf(String groupName) throws LdapInvalidDnException {
        return new Dn(schemaManager, "cn=" + Rdn.escapeValue(groupName) + "," + GROUPS_DN);
    }

    /**
     * Returns the Crowd name of the user a DN stands for, or empty unless the DN is exactly
     * {@code uid=<name>,ou=users,dc=crowd}.
     */
    Optional<String> userOf(Dn requested) throws LdapInvalidDnException {
        return userOf(requested, Set.of(SchemaConstants.UID_AT_OID));
    }

    /**
     * Returns the Crowd name of the user who logs in with a DN. Like {@link #userOf(Dn)}, but also accepts
     * {@code cn=<name>,ou=users,dc=crowd}, which version 2 did and many clients are set up with. The name is
     * the Crowd user name here as well, not the display name in the {@code cn} attribute.
     */
    Optional<String> loginOf(Dn requested) throws LdapInvalidDnException {
        return userOf(requested, Set.of(SchemaConstants.UID_AT_OID, SchemaConstants.CN_AT_OID));
    }

    private Optional<String> userOf(Dn requested, Set<String> nameTypes) throws LdapInvalidDnException {
        Dn dn = new Dn(schemaManager, requested);
        boolean isUser = dn.size() == 3
                && dn.getRdn().size() == 1
                && nameTypes.contains(dn.getRdn().getNormType())
                && dn.getParent().equals(new Dn(schemaManager, USERS_DN));
        return isUser ? Optional.of(nameOf(dn)) : Optional.empty();
    }

    /**
     * Returns the Crowd name in the first part of a DN, in lower case because Crowd names ignore case.
     * <p>
     * Not {@code Value.getNormalized()}: ApacheDS pads that form with spaces for its own comparisons.
     */
    static String nameOf(Dn dn) {
        return dn.getRdn().getValue().trim().toLowerCase(Locale.ROOT);
    }
}

package net.wimpi.crowd.ldap;

import org.apache.directory.api.ldap.model.exception.LdapInvalidDnException;
import org.apache.directory.api.ldap.model.name.Dn;
import org.apache.directory.api.ldap.model.name.Rdn;
import org.apache.directory.api.ldap.model.schema.SchemaManager;

import java.util.Locale;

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
     * Returns the Crowd name in the first part of a DN, in lower case because Crowd names ignore case.
     * <p>
     * Not {@code Value.getNormalized()}: ApacheDS pads that form with spaces for its own comparisons.
     */
    static String nameOf(Dn dn) {
        return dn.getRdn().getValue().trim().toLowerCase(Locale.ROOT);
    }
}

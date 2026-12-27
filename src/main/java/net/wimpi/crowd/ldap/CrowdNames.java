package net.wimpi.crowd.ldap;

import org.apache.directory.api.ldap.model.name.Dn;

import java.util.Locale;

/**
 * Translates between Crowd names and LDAP distinguished names.
 */
final class CrowdNames {

    private CrowdNames() {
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

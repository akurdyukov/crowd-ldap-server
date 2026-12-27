package net.wimpi.crowd.ldap;

import org.apache.directory.api.ldap.model.constants.SchemaConstants;
import org.apache.directory.api.ldap.model.exception.LdapInvalidDnException;
import org.apache.directory.api.ldap.model.filter.AndNode;
import org.apache.directory.api.ldap.model.filter.BranchNode;
import org.apache.directory.api.ldap.model.filter.EqualityNode;
import org.apache.directory.api.ldap.model.filter.ExprNode;
import org.apache.directory.api.ldap.model.filter.LeafNode;
import org.apache.directory.api.ldap.model.filter.NotNode;
import org.apache.directory.api.ldap.model.filter.OrNode;
import org.apache.directory.api.ldap.model.filter.PresenceNode;
import org.apache.directory.api.ldap.model.name.Dn;
import org.apache.directory.api.ldap.model.schema.SchemaManager;

import java.util.Optional;
import java.util.Set;

/**
 * Reads the parts of an LDAP search filter that the Crowd partition understands.
 */
final class SearchFilters {

    static final String MEMBER_OF_OID = "1.2.840.113556.1.2.102";

    private final SchemaManager schemaManager;

    SearchFilters(SchemaManager schemaManager) {
        this.schemaManager = schemaManager;
    }

    /**
     * Finds the first value the filter asks an attribute to have, ignoring negated conditions.
     *
     * @return the value, {@code *} if the attribute only has to be present, or empty if it is not mentioned.
     */
    static Optional<String> requestedValue(ExprNode filter, String attributeOid) {
        if (filter instanceof NotNode) {
            return Optional.empty();
        }
        if (filter instanceof BranchNode branch) {
            return branch.getChildren().stream()
                    .flatMap(child -> requestedValue(child, attributeOid).stream())
                    .findFirst();
        }
        if (!concerns(filter, attributeOid)) {
            return Optional.empty();
        }
        if (filter instanceof PresenceNode) {
            return Optional.of("*");
        }
        return filter instanceof EqualityNode<?> equality
                ? Optional.of(equality.getValue().getString())
                : Optional.empty();
    }

    /**
     * Tells whether the filter's {@code memberOf} conditions rule out a user with the given groups.
     * Conditions on other attributes are not evaluated and rule nobody out.
     */
    boolean excludesByMemberOf(ExprNode filter, Set<Dn> groups) {
        return Boolean.FALSE.equals(memberOfMatches(filter, groups));
    }

    /** Returns null where the answer depends on conditions that are not evaluated. */
    private Boolean memberOfMatches(ExprNode filter, Set<Dn> groups) {
        if (filter instanceof NotNode not) {
            Boolean matches = memberOfMatches(not.getFirstChild(), groups);
            return matches == null ? null : !matches;
        }
        if (filter instanceof AndNode and) {
            return combine(and, groups, false);
        }
        if (filter instanceof OrNode or) {
            return combine(or, groups, true);
        }
        if (asksForReferral(filter)) {
            return false;
        }
        if (!concerns(filter, MEMBER_OF_OID)) {
            return null;
        }
        if (filter instanceof PresenceNode) {
            return !groups.isEmpty();
        }
        if (filter instanceof EqualityNode<?> equality) {
            try {
                return groups.contains(new Dn(schemaManager, equality.getValue().getString()));
            } catch (LdapInvalidDnException e) {
                return false;
            }
        }
        return false;
    }

    /** One child with the deciding result settles it: false for AND, true for OR. */
    private Boolean combine(BranchNode branch, Set<Dn> groups, boolean deciding) {
        boolean unknown = false;
        for (ExprNode child : branch.getChildren()) {
            Boolean matches = memberOfMatches(child, groups);
            if (matches == null) {
                unknown = true;
            } else if (matches == deciding) {
                return deciding;
            }
        }
        return unknown ? null : !deciding;
    }

    /** ApacheDS turns every client filter into {@code (|(filter)(objectClass=referral))}. Crowd has no referrals. */
    private static boolean asksForReferral(ExprNode filter) {
        return concerns(filter, SchemaConstants.OBJECT_CLASS_AT_OID)
                && filter instanceof EqualityNode<?> equality
                && SchemaConstants.REFERRAL_OC.equalsIgnoreCase(equality.getValue().getString());
    }

    private static boolean concerns(ExprNode filter, String attributeOid) {
        return filter instanceof LeafNode leaf
                && leaf.getAttributeType() != null
                && attributeOid.equals(leaf.getAttributeType().getOid());
    }
}

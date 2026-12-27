package net.wimpi.crowd.ldap;

import org.apache.directory.api.ldap.model.constants.SchemaConstants;
import org.apache.directory.api.ldap.model.entry.Attribute;
import org.apache.directory.api.ldap.model.entry.Entry;
import org.apache.directory.api.ldap.model.entry.Value;
import org.apache.directory.api.ldap.model.exception.LdapInvalidDnException;
import org.apache.directory.api.ldap.model.filter.AndNode;
import org.apache.directory.api.ldap.model.filter.BranchNode;
import org.apache.directory.api.ldap.model.filter.EqualityNode;
import org.apache.directory.api.ldap.model.filter.ExprNode;
import org.apache.directory.api.ldap.model.filter.LeafNode;
import org.apache.directory.api.ldap.model.filter.NotNode;
import org.apache.directory.api.ldap.model.filter.ObjectClassNode;
import org.apache.directory.api.ldap.model.filter.OrNode;
import org.apache.directory.api.ldap.model.filter.PresenceNode;
import org.apache.directory.api.ldap.model.filter.SubstringNode;
import org.apache.directory.api.ldap.model.name.Dn;
import org.apache.directory.api.ldap.model.name.Rdn;
import org.apache.directory.api.ldap.model.schema.SchemaManager;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Reads and evaluates LDAP search filters. Clients use filters to decide who gets access, so a condition
 * that cannot be evaluated never makes an entry match, not even when it is negated.
 */
final class SearchFilters {

    private static final String MEMBER_OF = "memberOf";
    private static final String MEMBER_OF_OID = "1.2.840.113556.1.2.102";

    private enum Match {
        TRUE,
        FALSE,
        /** An object class the entry lacks. Clients often ask for ones such as posixAccount, so it is ignored. */
        IGNORED,
        /** As in RFC 4511: the condition cannot be evaluated. */
        UNDEFINED
    }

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

    static boolean mentionsMemberOf(ExprNode filter) {
        if (filter instanceof BranchNode branch) {
            return branch.getChildren().stream().anyMatch(SearchFilters::mentionsMemberOf);
        }
        // By name as well: without AD emulation, or early in a search, the filter does not refer to the schema.
        return concerns(filter, MEMBER_OF_OID)
                || filter instanceof LeafNode leaf
                && (MEMBER_OF.equalsIgnoreCase(leaf.getAttribute()) || MEMBER_OF_OID.equals(leaf.getAttribute()));
    }

    /** Tells whether a {@code memberOf} condition is anything but an exact value or a test for presence. */
    static boolean hasUnsupportedMemberOf(ExprNode filter) {
        if (filter instanceof BranchNode branch) {
            return branch.getChildren().stream().anyMatch(SearchFilters::hasUnsupportedMemberOf);
        }
        return mentionsMemberOf(filter) && !(filter instanceof EqualityNode<?>) && !(filter instanceof PresenceNode);
    }

    boolean matches(ExprNode filter, Entry entry) {
        Match match = evaluate(filter, entry);
        return match == Match.TRUE || match == Match.IGNORED;
    }

    private Match evaluate(ExprNode filter, Entry entry) {
        if (filter instanceof NotNode not) {
            return switch (evaluate(not.getFirstChild(), entry)) {
                case TRUE -> Match.FALSE;
                case FALSE -> Match.TRUE;
                case IGNORED -> Match.IGNORED;
                case UNDEFINED -> Match.UNDEFINED;
            };
        }
        if (filter instanceof AndNode and) {
            return strongest(and, entry, Match.TRUE, Match.FALSE, Match.UNDEFINED, Match.IGNORED);
        }
        if (filter instanceof OrNode or) {
            // An ignored condition must not let anyone in when the alternatives keep them out.
            return strongest(or, entry, Match.IGNORED, Match.TRUE, Match.UNDEFINED, Match.FALSE);
        }
        if (filter instanceof ObjectClassNode) {
            // What ApacheDS makes of (objectClass=*).
            return Match.TRUE;
        }
        if (!(filter instanceof LeafNode leaf) || leaf.getAttributeType() == null) {
            return Match.UNDEFINED;
        }
        if (concerns(leaf, SchemaConstants.OBJECT_CLASS_AT_OID)) {
            return filter instanceof PresenceNode || filter instanceof EqualityNode<?> && matchesLeaf(leaf, entry) == Match.TRUE
                    ? Match.TRUE
                    : Match.IGNORED;
        }
        return matchesLeaf(leaf, entry);
    }

    /** Returns the first of the given results that any condition has, or else {@code otherwise}. */
    private Match strongest(BranchNode branch, Entry entry, Match otherwise, Match... strongestFirst) {
        Set<Match> found = EnumSet.noneOf(Match.class);
        for (ExprNode child : branch.getChildren()) {
            if (!asksForReferral(child)) {
                found.add(evaluate(child, entry));
            }
        }
        for (Match match : strongestFirst) {
            if (found.contains(match)) {
                return match;
            }
        }
        return otherwise;
    }

    private Match matchesLeaf(LeafNode leaf, Entry entry) {
        Attribute attribute = entry.get(leaf.getAttributeType());
        Rdn rdn = entry.getDn().getRdn();
        boolean isNamingAttribute = leaf.getAttributeType().getOid().equals(rdn.getNormType());

        if (leaf instanceof PresenceNode) {
            return attribute != null || isNamingAttribute ? Match.TRUE : Match.FALSE;
        }
        boolean isDn = SchemaConstants.DN_SYNTAX.equals(leaf.getAttributeType().getSyntaxOid());
        if (leaf instanceof EqualityNode<?> equality) {
            String wanted = equality.getValue().getString();
            boolean equal = isNamingAttribute && rdn.getValue().equalsIgnoreCase(wanted)
                    || attribute != null && (isDn ? containsDn(attribute, wanted) : attribute.contains(wanted));
            return equal ? Match.TRUE : Match.FALSE;
        }
        if (leaf instanceof SubstringNode substring && !isDn) {
            if (isNamingAttribute && matchesSubstring(substring, rdn.getValue())) {
                return Match.TRUE;
            }
            if (attribute != null) {
                for (Value value : attribute) {
                    if (matchesSubstring(substring, value.getString())) {
                        return Match.TRUE;
                    }
                }
            }
            return Match.FALSE;
        }
        return Match.UNDEFINED;
    }

    private boolean containsDn(Attribute attribute, String wanted) {
        try {
            Dn dn = new Dn(schemaManager, wanted);
            for (Value value : attribute) {
                if (dn.equals(new Dn(schemaManager, value.getString()))) {
                    return true;
                }
            }
        } catch (LdapInvalidDnException e) {
            // Something that is no DN is equal to none.
        }
        return false;
    }

    private static boolean matchesSubstring(SubstringNode node, String value) {
        String rest = fold(value);
        String initial = fold(node.getInitial());
        if (!rest.startsWith(initial)) {
            return false;
        }
        rest = rest.substring(initial.length());
        for (String part : node.getAny()) {
            int at = rest.indexOf(fold(part));
            if (at < 0) {
                return false;
            }
            rest = rest.substring(at + fold(part).length());
        }
        return rest.endsWith(fold(node.getFinal()));
    }

    private static String fold(String text) {
        return text == null ? "" : text.toLowerCase(Locale.ROOT);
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

package net.wimpi.crowd.ldap;

import org.apache.directory.api.ldap.model.cursor.EmptyCursor;
import org.apache.directory.api.ldap.model.exception.LdapException;
import org.apache.directory.server.core.api.filtering.EntryFilteringCursor;
import org.apache.directory.server.core.api.filtering.EntryFilteringCursorImpl;
import org.apache.directory.server.core.api.interceptor.BaseInterceptor;
import org.apache.directory.server.core.api.interceptor.context.SearchOperationContext;

/**
 * Finds nothing for {@code memberOf} conditions that cannot be evaluated, such as {@code (memberOf=cn=dev*)}.
 * <p>
 * This has to happen here: before a search reaches the partition, ApacheDS replaces such a condition with a
 * placeholder that no longer says which attribute it was about, so the partition would ignore it.
 */
class UnsupportedFilterInterceptor extends BaseInterceptor {

    UnsupportedFilterInterceptor() {
        super("unsupportedFilterInterceptor");
    }

    @Override
    public EntryFilteringCursor search(SearchOperationContext context) throws LdapException {
        if (SearchFilters.hasUnsupportedMemberOf(context.getFilter())) {
            return new EntryFilteringCursorImpl(new EmptyCursor<>(), context,
                    context.getSession().getDirectoryService().getSchemaManager());
        }
        return next(context);
    }
}

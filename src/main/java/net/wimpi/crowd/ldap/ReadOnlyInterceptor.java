package net.wimpi.crowd.ldap;

import org.apache.directory.api.ldap.model.exception.LdapException;
import org.apache.directory.api.ldap.model.exception.LdapUnwillingToPerformException;
import org.apache.directory.api.ldap.model.message.ResultCodeEnum;
import org.apache.directory.server.core.api.interceptor.BaseInterceptor;
import org.apache.directory.server.core.api.interceptor.context.AddOperationContext;
import org.apache.directory.server.core.api.interceptor.context.DeleteOperationContext;
import org.apache.directory.server.core.api.interceptor.context.ModifyOperationContext;
import org.apache.directory.server.core.api.interceptor.context.MoveAndRenameOperationContext;
import org.apache.directory.server.core.api.interceptor.context.MoveOperationContext;
import org.apache.directory.server.core.api.interceptor.context.RenameOperationContext;

/**
 * Refuses every change. The Crowd partition is read-only by itself, but ApacheDS also keeps its schema and
 * settings in the directory, and would let any user who can log in change them.
 */
class ReadOnlyInterceptor extends BaseInterceptor {

    ReadOnlyInterceptor() {
        super("readOnlyInterceptor");
    }

    private static LdapException refused() {
        return new LdapUnwillingToPerformException(ResultCodeEnum.UNWILLING_TO_PERFORM, "This server is read-only.");
    }

    @Override
    public void add(AddOperationContext context) throws LdapException {
        throw refused();
    }

    @Override
    public void delete(DeleteOperationContext context) throws LdapException {
        throw refused();
    }

    @Override
    public void modify(ModifyOperationContext context) throws LdapException {
        throw refused();
    }

    @Override
    public void move(MoveOperationContext context) throws LdapException {
        throw refused();
    }

    @Override
    public void moveAndRename(MoveAndRenameOperationContext context) throws LdapException {
        throw refused();
    }

    @Override
    public void rename(RenameOperationContext context) throws LdapException {
        throw refused();
    }
}

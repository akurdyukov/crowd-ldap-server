package net.wimpi.crowd.ldap;

import com.atlassian.crowd.exception.ApplicationPermissionException;
import com.atlassian.crowd.exception.OperationFailedException;
import com.atlassian.crowd.service.client.CrowdClient;
import org.apache.directory.api.ldap.model.constants.AuthenticationLevel;
import org.apache.directory.api.ldap.model.exception.LdapAuthenticationException;
import org.apache.directory.api.ldap.model.exception.LdapException;
import org.apache.directory.server.core.api.DirectoryService;
import org.apache.directory.server.core.api.LdapPrincipal;
import org.apache.directory.server.core.api.interceptor.context.BindOperationContext;
import org.apache.directory.server.core.authn.AbstractAuthenticator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;

/**
 * Implements an Authenticator that uses the Crowd Client to authenticate a user.
 *
 * @author Dieter Wimberger
 */
public class CrowdAuthenticator extends AbstractAuthenticator {

    private static final Logger log = LoggerFactory.getLogger(CrowdAuthenticator.class);

    private final CrowdClient crowdClient;
    private final DirectoryService service;

    public CrowdAuthenticator(CrowdClient client, DirectoryService service) {
        super(AuthenticationLevel.SIMPLE);
        this.crowdClient = client;
        this.service = service;
    }

    @Override
    public LdapPrincipal authenticate(BindOperationContext ctx) throws LdapException {
        // Other DNs, such as uid=admin,ou=system, mean something else to ApacheDS and must not become its principal.
        CrowdNames names = new CrowdNames(service.getSchemaManager());
        String user = names.loginOf(ctx.getDn())
                .orElseThrow(() -> new LdapAuthenticationException("Not a user: " + ctx.getDn()));
        String password = new String(ctx.getCredentials(), StandardCharsets.UTF_8);

        try {
            if (crowdClient.authenticateUser(user, password) != null) {
                log.debug("Authenticated {}", user);
                // The DN of the user's entry, also after a login with cn=
                return new LdapPrincipal(service.getSchemaManager(), names.user(user), AuthenticationLevel.SIMPLE);
            }
        } catch (OperationFailedException | ApplicationPermissionException e) {
            log.warn("Crowd could not check the password of {}", user, e);
        } catch (Exception e) {
            log.debug("Crowd refused {}", user, e);
        }
        throw new LdapAuthenticationException("Cannot authenticate user " + user);
    }
}

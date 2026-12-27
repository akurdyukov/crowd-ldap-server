package net.wimpi.crowd.ldap;

import com.atlassian.crowd.service.client.CrowdClient;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPConnectionOptions;
import com.unboundid.ldap.sdk.LDAPException;
import org.apache.commons.io.FileUtils;

import java.io.File;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.util.Map;
import java.util.Properties;

/**
 * The real LDAP server on a free local port, in front of the given Crowd client.
 */
class LdapTestServer implements AutoCloseable {

    private final CrowdLDAPServer server;
    private final File workDir;
    private final int port;

    private LdapTestServer(CrowdLDAPServer server, File workDir, int port) {
        this.server = server;
        this.workDir = workDir;
        this.port = port;
    }

    static LdapTestServer start(CrowdClient crowd, Map<String, String> config) throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        Properties properties = new Properties();
        properties.putAll(config);
        properties.setProperty("listener.port", String.valueOf(port));

        File workDir = Files.createTempDirectory("crowd-ldap-test").toFile();
        CrowdLDAPServer server = new CrowdLDAPServer(workDir, properties, crowd);
        server.start();
        return new LdapTestServer(server, workDir, port);
    }

    LDAPConnection connect() throws LDAPException {
        LDAPConnectionOptions options = new LDAPConnectionOptions();
        // Let tests send a bind without a password, as a careless client would.
        options.setBindWithDNRequiresPassword(false);
        return new LDAPConnection(options, "127.0.0.1", port);
    }

    int port() {
        return port;
    }

    LDAPConnection bindAs(String user, String password) throws LDAPException {
        LDAPConnection connection = connect();
        try {
            connection.bind("uid=" + user + ",ou=users,dc=crowd", password);
            return connection;
        } catch (LDAPException e) {
            connection.close();
            throw e;
        }
    }

    @Override
    public void close() throws Exception {
        server.stop();
        FileUtils.deleteDirectory(workDir);
    }
}

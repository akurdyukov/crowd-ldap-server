/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package net.wimpi.crowd.ldap;


import com.atlassian.crowd.integration.rest.service.factory.RestCrowdClientFactory;
import com.atlassian.crowd.service.client.ClientPropertiesImpl;
import com.atlassian.crowd.service.client.CrowdClient;
import org.apache.commons.io.FileUtils;
import org.apache.directory.api.ldap.model.name.Dn;
import org.apache.directory.api.ldap.model.schema.SchemaManager;
import org.apache.directory.api.ldap.model.schema.registries.SchemaLoader;
import org.apache.directory.api.ldap.schema.extractor.SchemaLdifExtractor;
import org.apache.directory.api.ldap.schema.extractor.impl.DefaultSchemaLdifExtractor;
import org.apache.directory.api.ldap.schema.loader.LdifSchemaLoader;
import org.apache.directory.api.ldap.schema.manager.impl.DefaultSchemaManager;
import org.apache.directory.server.constants.ServerDNConstants;
import org.apache.directory.server.core.DefaultDirectoryService;
import org.apache.directory.server.core.api.DirectoryService;
import org.apache.directory.server.core.api.InstanceLayout;
import org.apache.directory.server.core.api.interceptor.Interceptor;
import org.apache.directory.server.core.api.schema.SchemaPartition;
import org.apache.directory.server.core.authn.AuthenticationInterceptor;
import org.apache.directory.server.core.authn.Authenticator;
import org.apache.directory.server.core.partition.impl.btree.jdbm.JdbmPartition;
import org.apache.directory.server.core.partition.ldif.LdifPartition;
import org.apache.directory.server.ldap.LdapServer;
import org.apache.directory.server.ldap.handlers.extended.StartTlsHandler;
import org.apache.directory.server.protocol.shared.transport.TcpTransport;
import org.apache.mina.filter.executor.ExecutorFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.text.MessageFormat;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * Main application taking care for setup and starting the embedded Apache Directory Server
 * in front of Atlassian Crowd.
 * <p/>
 * This code is partially derived from the embedded ApacheDS sample code.
 *
 * @author Dieter Wimberger (dieter at wimpi.net)
 */
public class CrowdLDAPServer {

    private static final Logger log = LoggerFactory.getLogger(CrowdLDAPServer.class);

    // Server Configuration
    private final Properties serverConfig;
    private final CrowdClient crowdClient;
    // Directory Service
    private DirectoryService service;
    private LdapServer server;
    // AD memberOf Emulation
    private final boolean emulateADmemberOf;
    private final boolean includeNested;

    private final String gidCn;
    private final String gidOu;
    private final String gidDc;
    private final Integer gid;
    private final Duration cacheTtl;

    private final File workDir;

    /**
     * Creates a new instance of the CrowdLDAPServer and prepares its directory service.
     *
     * @param workDir      the working directory.
     * @param serverConfig server configuration as properties.
     * @param crowdClient  the client for the Crowd server that holds users and groups.
     * @throws Exception if the directory service cannot be set up.
     */
    public CrowdLDAPServer(File workDir, Properties serverConfig, CrowdClient crowdClient) throws Exception {
        this.workDir = workDir;
        this.serverConfig = serverConfig;
        this.crowdClient = crowdClient;

        emulateADmemberOf = Boolean.parseBoolean(serverConfig.getProperty(CONFIG_KEY_EMULATE_MEMBEROF, "false"));
        includeNested = Boolean.parseBoolean(serverConfig.getProperty(CONFIG_KEY_INCLUDE_NESTED, "false"));

        String gidString = serverConfig.getProperty(MEMBER_OF_GID);
        gid = gidString == null ? null : Integer.valueOf(gidString.trim());
        gidCn = serverConfig.getProperty(MEMBER_OF_GID_CN, "false");
        gidDc = serverConfig.getProperty(MEMBER_OF_GID_DC, "false");
        gidOu = serverConfig.getProperty(MEMBER_OF_GID_OU, "false");

        cacheTtl = Duration.ofSeconds(Long.parseLong(serverConfig.getProperty(CONFIG_KEY_CACHE_TTL, "60").trim()));

        createNewLoaders();
        initDirectoryService();
    }

    private void copyStream(String resourcePath, File outputFile) throws IOException {
        if (outputFile.exists()) {
            return;
        }

        InputStream in = null;
        OutputStream out = null;
        try {
            in = getClass().getClassLoader().getResourceAsStream(resourcePath);
            out = new FileOutputStream(outputFile);

            // Transfer bytes from in to out
            byte[] buf = new byte[1024];
            int len;
            while ((len = in.read(buf)) > 0) {
                out.write(buf, 0, len);
            }
        } finally {
            if (in != null) {
                in.close();
            }
            if (out != null) {
                out.close();
            }
        }
    }

    private void createNewLoaders() throws IOException {
        // Extract the schema on disk (a brand new one) and load the registries
        SchemaLdifExtractor extractor = new DefaultSchemaLdifExtractor(workDir);
        extractor.extractOrCopy(true);

        File attributeTypesDir = new File(workDir, "schema/ou=schema/cn=other/ou=attributetypes");
        attributeTypesDir.mkdirs();

        // memberOf Support
        if (emulateADmemberOf) {
            File memberOfLDIF = new File(attributeTypesDir, "m-oid=1.2.840.113556.1.2.102.ldif");
            copyStream("net/wimpi/crowd/ldap/memberof.ldif", memberOfLDIF);
        }

        File rf2307bisSchemaDir = new File(workDir, "schema/ou=schema/cn=rfc2307bis/ou=attributetypes");
        rf2307bisSchemaDir.mkdirs();

        ArrayList<String> filenames = new ArrayList<String>();
        filenames.add("m-oid=1.3.6.1.1.1.1.0");
        filenames.add("m-oid=1.3.6.1.1.1.1.1");
        filenames.add("m-oid=1.3.6.1.1.1.1.2");
        filenames.add("m-oid=1.3.6.1.1.1.1.3");
        filenames.add("m-oid=1.3.6.1.1.1.1.4");


        for (String name : filenames) {
            File rf2307bisSchema = new File(attributeTypesDir, name + ".ldif");
            copyStream("net/wimpi/crowd/ldap/rfc2307/" + name + ".ldif", rf2307bisSchema);
        }
    }


    /**
     * Creates the Crowd client and checks that it can reach the server.
     *
     * @throws Exception if initialization fails.
     */
    static CrowdClient connectToCrowd(Properties crowdConfig) throws Exception {
        CrowdClient client = new RestCrowdClientFactory()
                .newInstance(ClientPropertiesImpl.newInstanceFromProperties(withTimeouts(crowdConfig)));
        client.testConnection();
        return client;
    }


    /** Adds limits the configuration does not set, so that a hanging Crowd cannot hold requests for long. */
    static Properties withTimeouts(Properties crowdConfig) {
        Properties config = new Properties();
        config.setProperty("http.timeout", "5000");
        config.setProperty("socket.timeout", "10000");
        config.setProperty("http.max.connections", String.valueOf(WORKER_THREADS));
        config.putAll(crowdConfig);
        return config;
    }

    /**
     * initialize the schema manager and add the schema partition to diectory service
     *
     * @throws Exception if the schema LDIF files are not found on the classpath
     */
    private void initSchemaPartition() throws Exception {
        File schemaRepository = new File(workDir, "schema");

        SchemaLoader loader = new LdifSchemaLoader(schemaRepository);
        SchemaManager schemaManager = new DefaultSchemaManager(loader);
        schemaManager.loadAllEnabled();
        service.setSchemaManager(schemaManager);


        SchemaPartition schemaPartition = new SchemaPartition(schemaManager);
        service.setSchemaPartition(schemaPartition);


        // Init the LdifPartition
        LdifPartition ldifPartition = new LdifPartition(service.getSchemaManager(), service.getDnFactory());
        ldifPartition.setPartitionPath(schemaRepository.toURI());

        schemaPartition.setWrappedPartition(ldifPartition);
        service.setInstanceLayout(new InstanceLayout(this.workDir));


        // We have to load the schema now, otherwise we won't be able
        // to initialize the Partitions, as we won't be able to parse
        // and normalize their suffix DN
        schemaManager.loadAllEnabled();


        List<Throwable> errors = schemaManager.getErrors();

        if (errors.size() != 0) {
            throw new Exception(MessageFormat.format("Schema load failed: {0}", errors));
        }
    }


    /**
     * Initialize the server. It creates the partition, adds the index, and
     * injects the context entries for the created partitions.
     *
     * @throws Exception if there were some problems while initializing the system
     */
    private void initDirectoryService() throws Exception {
        // Initialize the LDAP service
        service = new DefaultDirectoryService();

        // first load the schema
        initSchemaPartition();

        // then the system partition
        // this is a MANDATORY partition

        JdbmPartition partition = new JdbmPartition(service.getSchemaManager(), service.getDnFactory());
        partition.setId("system");
        partition.setPartitionPath(new File(this.workDir, "system").toURI());
        partition.setSuffixDn(new Dn(ServerDNConstants.SYSTEM_DN));

        service.setSystemPartition(partition);

        // Disable the ChangeLog system
        service.getChangeLog().setEnabled(false);
        service.setDenormalizeOpAttrsEnabled(false);

        //Disable Anonymous Access
        service.setAllowAnonymousAccess(false);

        List<Interceptor> interceptors = service.getInterceptors();

        for (Interceptor interceptor : interceptors) {
            if (interceptor instanceof AuthenticationInterceptor) {
                log.debug("Interceptor: {}", interceptor.getName());
                AuthenticationInterceptor ai = (AuthenticationInterceptor) interceptor;
                Set<Authenticator> auths = new HashSet<Authenticator>();
                auths.add(new CrowdAuthenticator(crowdClient, service));
                ai.setAuthenticators(auths);
            }
        }

        service.addFirst(new ReadOnlyInterceptor());
        service.addFirst(new UnsupportedFilterInterceptor());

        // Add Crowd Partition
        addCrowdPartition();

        // And start the service
        service.startup();
    }

    /**
     * Starts every worker at once. On its own, the pool adds one only if none looks idle when a request arrives,
     * so in a burst most requests would queue behind the first few.
     */
    private static void startWorkers(TcpTransport transport) {
        ExecutorFilter filter = (ExecutorFilter) transport.getAcceptor().getFilterChain().get("executor");
        ThreadPoolExecutor workers = (ThreadPoolExecutor) filter.getExecutor();
        workers.setCorePoolSize(WORKER_THREADS);
        workers.prestartAllCoreThreads();
    }

    /**
     * Starts the LdapServer
     *
     * @throws Exception if starting the LDAP server does not work.
     */
    public void start() throws Exception {
        server = new LdapServer();
        TcpTransport t = new TcpTransport(port());
        t.setNbThreads(WORKER_THREADS);

        // SSL Support
        boolean sslEnabled = Boolean.parseBoolean(serverConfig.getProperty(CONFIG_KEY_SSLENABLE, "false"));

        if (sslEnabled) {
            String keyStore = serverConfig.getProperty(CONFIG_KEY_KEYSTORE, "etc/crowd-ldap-server.keystore");
            String password = serverConfig.getProperty(CONFIG_KEY_CERTIFICATEPASSWD, "changeit");

            t.setEnableSSL(true);
            server.setKeystoreFile(keyStore);
            server.setCertificatePassword(password);
            server.addExtendedOperationHandler(new StartTlsHandler());
        }

        server.setTransports(t);
        // By default, searches stop with an error after 100 entries.
        server.setMaxSizeLimit(LdapServer.NO_SIZE_LIMIT);
        server.setDirectoryService(service);
        server.start();
        startWorkers(t);
    }

    private int port() {
        return Integer.parseInt(serverConfig.getProperty(CONFIG_KEY_PORT, "10389").trim());
    }

    /**
     * Stops the listener and the directory service.
     *
     * @throws Exception if the directory service does not shut down cleanly.
     */
    public void stop() throws Exception {
        if (server != null) {
            server.stop();
        }
        service.shutdown();
    }


    /**
     * Add a new partition to the server.
     *
     * @throws Exception If the partition can't be added
     */
    private void addCrowdPartition() throws Exception {
        CrowdPartition partition = new CrowdPartition(crowdClient, emulateADmemberOf, includeNested,
                gidCn, gidDc, gidOu, gid, cacheTtl);
        partition.setId("crowd");
        partition.setSchemaManager(service.getSchemaManager());
        partition.initialize();
        service.addPartition(partition);
    }

    /**
     * Main application method.
     *
     * @param args not used.
     */
    public static void main(String[] args) {
        try {
            File confDir = new File("etc");
            log.info("Configuration directory: {}", confDir.getAbsolutePath());
            Properties serverConfig = ServerConfig.load(
                    new File(confDir, "crowd-ldap-server.properties"), System.getenv(), System.getProperties());
            Properties crowdConfig = ServerConfig.load(
                    new File(confDir, "crowd.properties"), System.getenv(), System.getProperties());

            CrowdClient crowdClient = connectToCrowd(crowdConfig);

            // Emptied, not recreated: the server may own this directory but not its parent.
            File workDir = new File("work");
            FileUtils.forceMkdir(workDir);
            FileUtils.cleanDirectory(workDir);
            log.info("Working directory: {}", workDir.getAbsolutePath());

            CrowdLDAPServer server = new CrowdLDAPServer(workDir, serverConfig, crowdClient);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    server.stop();
                } catch (Exception e) {
                    log.error("Shutdown failed", e);
                }
            }, "shutdown"));
            server.start();
            log.info("Listening for LDAP connections on port {}", server.port());
        } catch (Exception e) {
            log.error("Startup failed", e);
            System.exit(1);
        }
    }

    /** Each request waits for Crowd in one of these. The ApacheDS default is 3. */
    private static final int WORKER_THREADS = 64;

    private static final String CONFIG_KEY_PORT = "listener.port";
    private static final String CONFIG_KEY_SSLENABLE = "ssl.enabled";

    private static final String CONFIG_KEY_KEYSTORE = "ssl.keystore";
    private static final String CONFIG_KEY_CERTIFICATEPASSWD = "ssl.certificate.password";

    private static final String CONFIG_KEY_CACHE_TTL = "cache.ttl.seconds";

    private static final String CONFIG_KEY_EMULATE_MEMBEROF = "emulate.ad.memberof";
    private static final String CONFIG_KEY_INCLUDE_NESTED = "emulate.ad.include.nested";

    private static final String MEMBER_OF_GID_CN = "map.member.cn";
    private static final String MEMBER_OF_GID_OU = "map.member.ou";
    private static final String MEMBER_OF_GID_DC = "map.member.dc";
    private static final String MEMBER_OF_GID = "map.member.gid";

}//class CrowdLDAPServer
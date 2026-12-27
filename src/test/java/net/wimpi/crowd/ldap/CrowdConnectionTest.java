package net.wimpi.crowd.ldap;

import com.atlassian.crowd.service.client.CrowdClient;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.ResultCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.Map;
import java.util.Properties;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** Uses the real Crowd REST client, which also proves that its XML library is in place. */
class CrowdConnectionTest {

    @RegisterExtension
    static final WireMockExtension crowd =
            WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    @Test
    void connectsAndAuthenticates() throws Exception {
        crowdIsHealthy();
        CrowdClient client = CrowdLDAPServer.connectToCrowd(config(crowd.baseUrl()));
        assertThat(client.authenticateUser("alice", "secret").getName()).isEqualTo("alice");
    }

    @Test
    void rejectedApplicationFails() {
        crowd.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(401)));
        assertThatThrownBy(() -> CrowdLDAPServer.connectToCrowd(config(crowd.baseUrl())))
                .isInstanceOf(Exception.class);
    }

    @Test
    void unreachableCrowdFails() {
        assertThatThrownBy(() -> CrowdLDAPServer.connectToCrowd(config("http://127.0.0.1:1")))
                .isInstanceOf(Exception.class);
    }

    @Test
    void bindsRecoverAfterCrowdOutage() throws Exception {
        crowdIsHealthy();
        CrowdClient client = CrowdLDAPServer.connectToCrowd(config(crowd.baseUrl()));
        try (LdapTestServer server = LdapTestServer.start(client, Map.of())) {
            crowd.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(503)));
            LDAPException refused =
                    catchThrowableOfType(LDAPException.class, () -> server.bindAs("alice", "secret"));
            assertThat(refused.getResultCode()).isEqualTo(ResultCode.INVALID_CREDENTIALS);

            crowdIsHealthy();
            try (LDAPConnection connection = server.bindAs("alice", "secret")) {
                assertThat(connection.isConnected()).isTrue();
            }
        }
    }

    private static void crowdIsHealthy() {
        crowd.stubFor(any(anyUrl()).willReturn(xml("<users expand=\"user\"/>")));
        crowd.stubFor(post(urlPathEqualTo("/crowd/rest/usermanagement/1/authentication"))
                .withQueryParam("username", equalTo("alice"))
                .withBasicAuth("ldap", "app-password")
                .willReturn(xml("""
                        <user name="alice">
                            <first-name>Alice</first-name>
                            <last-name>Smith</last-name>
                            <display-name>Alice Smith</display-name>
                            <email>alice@example.com</email>
                            <active>true</active>
                        </user>""")));
    }

    private static ResponseDefinitionBuilder xml(String body) {
        return aResponse().withStatus(200)
                .withHeader("Content-Type", "application/xml")
                // The client uses this header to recognise a Crowd server.
                .withHeader("X-Embedded-Crowd-Version", "Crowd/5.2.4")
                .withBody(body);
    }

    private static Properties config(String baseUrl) {
        Properties config = new Properties();
        config.setProperty("application.name", "ldap");
        config.setProperty("application.password", "app-password");
        config.setProperty("crowd.server.url", baseUrl + "/crowd/");
        config.setProperty("application.login.url", baseUrl + "/crowd/console/");
        config.setProperty("session.validationinterval", "0");
        return config;
    }
}

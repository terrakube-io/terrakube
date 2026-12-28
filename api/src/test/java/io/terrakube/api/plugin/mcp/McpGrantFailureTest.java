package io.terrakube.api.plugin.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.routing.PublicUrls;
import io.terrakube.api.plugin.token.login.ConsentPageRenderer;
import io.terrakube.api.plugin.token.login.DexExchangeClient;
import io.terrakube.api.plugin.token.login.DexIdentity;
import io.terrakube.api.plugin.token.login.PkceUtil;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.Cookie;
import liquibase.Contexts;
import liquibase.Liquibase;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.net.URI;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class McpGrantFailureTest {
    private static final String HOST = "api.example.com";
    private static final String REVOKE = "/mcp-oauth/revoke";
    private static final String TOKEN = "/mcp-oauth/token";
    private static final String COOKIE = "__Host-tk_mcp";
    private static final String REDIRECT = "http://127.0.0.1:3456/callback";
    private static final String PRIVATE_DETAIL = "private database detail";
    private static final String CLIENT = "client";
    private static final String SUBJECT = "subject";
    private static final String REFRESH_TOKEN = "refresh_token";
    private static final String GRANT_TYPE = "grant_type";
    private static final String CLIENT_ID = "client_id";
    private final EmbeddedDatabase database = new EmbeddedDatabaseBuilder()
            .generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
    private final JdbcTemplate db = spy(new JdbcTemplate(database));
    private final DexExchangeClient dex = mock(DexExchangeClient.class);
    private final DexExchangeClient.Grant identity = new DexExchangeClient.Grant(
            new DexIdentity("test@example.com", "Test", List.of()), SUBJECT, "upstream");
    private final long expires = McpGrants.now() + 300;
    private McpGrants grants;
    private MockMvc mvc;
    private String session;
    private String refresh;
    private String access;

    @BeforeEach
    void setUp() throws Exception {
        try (var migration = new Liquibase("db/changelog/local/changelog-2.35.0-mcp.xml",
                new ClassLoaderResourceAccessor(), new JdbcConnection(database.getConnection()))) {
            migration.update(new Contexts());
        }
        var mapper = new ObjectMapper();
        grants = new McpGrants(db, mapper, new PublicUrls("", HOST, "", ""),
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", "pat", "internal");
        var clients = new McpClients(grants, mapper, "");
        mvc = standaloneSetup(new McpOAuthController(grants, clients, new ConsentPageRenderer(), dex)).build();
        session = grants.save("session", CLIENT, expires);
        refresh = grants.save("refresh", new McpOAuthController.Refresh(session, CLIENT, SUBJECT, "upstream", expires), expires);
        access = grants.issue(identity, CLIENT, session, expires);
    }

    @AfterEach
    void close() {
        database.shutdown();
    }

    private void failLookups() {
        doThrow(new CannotGetJdbcConnectionException(PRIVATE_DETAIL))
                .when(db).queryForList(anyString(), eq(String.class), any(Object[].class));
    }

    private static MockHttpServletRequestBuilder form(String path) {
        return post(path).contentType(MediaType.APPLICATION_FORM_URLENCODED);
    }

    private void unavailable(MockHttpServletRequestBuilder request) throws Exception {
        mvc.perform(request).andExpect(status().isServiceUnavailable()).andExpect(content().string(""));
    }

    @Test
    void failedLookupOfEitherTokenReportsOutageAndCanBeRetried() throws Exception {
        failLookups();
        unavailable(form(REVOKE).param("token", refresh));
        unavailable(form(REVOKE).param("token", access));
        reset(db);
        grants.checkSession(session);
        mvc.perform(form(REVOKE).param("token", refresh)).andExpect(status().isOk());
        assertThatThrownBy(() -> grants.checkSession(session)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void failedDeleteReportsOutageAndRetryRevokesSession() throws Exception {
        doThrow(new QueryTimeoutException(PRIVATE_DETAIL)).doCallRealMethod()
                .when(db).update(startsWith("delete"), any(Object[].class));
        unavailable(form(REVOKE).param("token", access));
        grants.checkSession(session);
        mvc.perform(form(REVOKE).param("token", access)).andExpect(status().isOk());
        assertThatThrownBy(() -> grants.checkSession(session)).isInstanceOf(IllegalArgumentException.class);
        mvc.perform(form(REVOKE).param("token", access)).andExpect(status().isOk());
    }

    @Test
    void unknownAndExpiredTokensAreIndistinguishableFromSuccess() throws Exception {
        String expired = grants.issue(identity, CLIENT, session, McpGrants.now() - 5);
        for (String token : List.of(PkceUtil.generateCodeVerifier(), "invalid", "bad.jwt", expired)) {
            mvc.perform(form(REVOKE).param("token", token)).andExpect(status().isOk());
        }
        mvc.perform(form(REVOKE)).andExpect(status().isBadRequest());
        grants.checkSession(session);
    }

    @Test
    void failedSessionVerificationNeverChallengesOrDispatches() throws Exception {
        failLookups();
        var request = new MockHttpServletRequest("POST", "/mcp");
        request.setServletPath("/mcp");
        request.addHeader("Host", HOST);
        request.addHeader("Authorization", "Bearer " + access);
        var response = new MockHttpServletResponse();
        var chain = mock(FilterChain.class);
        new McpSecurity().requestFilter(grants, URI.create(grants.resource)).doFilter(request, response, chain);
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("WWW-Authenticate")).isNull();
        assertThat(response.getContentAsByteArray()).isEmpty();
        verifyNoInteractions(chain);
    }

    @Test
    void permanentDeleteFailureIsNotSuccessOrTemporaryUnavailability() throws Exception {
        doThrow(new DataIntegrityViolationException(PRIVATE_DETAIL)).when(db).update(startsWith("delete"), any(Object[].class));
        mvc.perform(form(REVOKE).param("token", refresh)).andExpect(status().isInternalServerError())
                .andExpect(content().string(""));
    }

    @Test
    void storeFailuresDuringRegistrationAndLoginDoNotBreakDiscovery() throws Exception {
        doThrow(new CannotGetJdbcConnectionException(PRIVATE_DETAIL))
                .when(db).queryForObject(anyString(), eq(Integer.class), any(Object[].class));
        unavailable(post("/mcp-oauth/register").contentType(MediaType.APPLICATION_JSON)
                .content("{\"redirect_uris\":[\"" + REDIRECT + "\"]}"));
        failLookups();
        unavailable(get("/mcp-oauth/authorize").param(CLIENT_ID, refresh).param("redirect_uri", REDIRECT)
                .param("response_type", "code").param("resource", grants.resource)
                .param("code_challenge_method", "S256").param("code_challenge", "A".repeat(43)));
        var cookie = new Cookie(COOKIE, refresh);
        unavailable(get("/mcp-oauth/callback").param("code", "code").param("state", refresh).cookie(cookie));
        unavailable(form("/mcp-oauth/consent").cookie(cookie).param("csrf", "csrf")
                .param("decision", "approve").header("Origin", grants.base));
        unavailable(form(TOKEN).param(GRANT_TYPE, "authorization_code").param("code", refresh));
        unavailable(refreshRequest());
        mvc.perform(get(McpOAuthController.SERVER_METADATA + "/mcp")).andExpect(status().isOk());
        mvc.perform(get(McpOAuthController.RESOURCE_METADATA + "/mcp")).andExpect(status().isOk());
        verifyNoInteractions(dex);
    }

    private MockHttpServletRequestBuilder refreshRequest() {
        return form(TOKEN).param(GRANT_TYPE, REFRESH_TOKEN).param(REFRESH_TOKEN, refresh).param(CLIENT_ID, CLIENT);
    }

    @Test
    void failedWriteAfterRefreshDoesNotAllowUpstreamReplay() throws Exception {
        when(dex.refresh("upstream")).thenReturn(identity);
        failNextInsert();
        unavailable(refreshRequest());
        mvc.perform(refreshRequest()).andExpect(status().isBadRequest());
        verify(dex, times(1)).refresh("upstream");
        assertThatThrownBy(() -> grants.checkSession(session)).isInstanceOf(IllegalArgumentException.class);
    }

    private void failNextInsert() {
        doThrow(new QueryTimeoutException(PRIVATE_DETAIL)).doCallRealMethod()
                .when(db).update(startsWith("insert"), any(Object[].class));
    }

    @Test
    void failedSessionWriteKeepsTheAuthorizationCodeConsumed() throws Exception {
        String verifier = PkceUtil.generateCodeVerifier();
        var request = new McpOAuthController.Request(CLIENT, REDIRECT, "state", PkceUtil.codeChallengeS256(verifier));
        String code = grants.save("code", new McpOAuthController.Code(request, identity), expires);
        failNextInsert();
        var exchange = form(TOKEN).param(GRANT_TYPE, "authorization_code").param("code", code)
                .param(CLIENT_ID, CLIENT).param("redirect_uri", REDIRECT).param("code_verifier", verifier);
        unavailable(exchange);
        mvc.perform(exchange).andExpect(status().isBadRequest());
    }

    @Test
    void failedConsentWriteDoesNotExchangeTheSameLoginTwice() throws Exception {
        String client = grants.save(CLIENT, new McpClients.Client("Test", List.of(REDIRECT)), expires);
        var request = new McpOAuthController.Request(client, REDIRECT, "state", "challenge");
        var login = new McpOAuthController.Login(request, "browser", "verifier");
        String state = grants.save("login", login, expires);
        when(dex.exchange(anyString(), anyString(), anyString())).thenReturn(identity);
        failNextInsert();
        var callback = get("/mcp-oauth/callback").param("state", state).param("code", "code")
                .cookie(new Cookie(COOKIE, "browser"));
        unavailable(callback);
        mvc.perform(callback).andExpect(status().isBadRequest());
        verify(dex, times(1)).exchange(anyString(), anyString(), anyString());
    }

    @Test
    void failedCodeWriteKeepsTheConsentTicketConsumed() throws Exception {
        var request = new McpOAuthController.Request(CLIENT, REDIRECT, "state", "challenge");
        String ticket = grants.save("consent", new McpOAuthController.Consent(request, "csrf", identity), expires);
        failNextInsert();
        var consent = form("/mcp-oauth/consent").cookie(new Cookie(COOKIE, ticket))
                .param("csrf", "csrf").param("decision", "approve").header("Origin", grants.base);
        unavailable(consent);
        mvc.perform(consent).andExpect(status().isBadRequest());
    }

    @Test
    void corruptStoredGrantDoesNotReportSuccessfulRevocation() throws Exception {
        db.update("update mcp_grant set payload=? where grant_hash=?", "broken", McpGrants.hash(refresh));
        mvc.perform(form(REVOKE).param("token", refresh)).andExpect(status().isInternalServerError())
                .andExpect(content().string(""));
        grants.checkSession(session);
    }
}

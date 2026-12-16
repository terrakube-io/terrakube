package io.terrakube.api.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.terrakube.api.plugin.routing.PublicUrls;

class PublicUrlsTest {

    @Test
    void splitDomainKeepsTodaysApiBase() {
        PublicUrls urls = new PublicUrls("", "terrakube-api.example.com", "", "");
        assertFalse(urls.isSingleDomain());
        assertEquals("https://terrakube-api.example.com", urls.apiBaseUrl());
        assertEquals("", urls.apiPathPrefix());
        assertEquals("", urls.publicHost());
    }

    @Test
    void singleDomainUsesCanonicalApiPrefix() {
        PublicUrls urls = new PublicUrls("https://app.example.com", "", "", "");
        assertTrue(urls.isSingleDomain());
        assertEquals("https://app.example.com/api", urls.apiBaseUrl());
        assertEquals("/api", urls.apiPathPrefix());
        assertEquals("app.example.com", urls.publicHost());
    }

    @Test
    void explicitHostnameWinsOverDerivedApiBase() {
        PublicUrls urls = new PublicUrls("https://app.example.com", "api.example.com", "", "");
        assertTrue(urls.isSingleDomain());
        assertEquals("https://api.example.com", urls.apiBaseUrl());
    }

    @Test
    void issuerHostPrefersExplicitHostnameThenPublicHost() {
        assertEquals("api.example.com", new PublicUrls("https://app.example.com", "api.example.com", "", "").issuerHost());
        assertEquals("app.example.com", new PublicUrls("https://app.example.com", "", "", "").issuerHost());
        assertEquals("api.example.com", new PublicUrls("", "api.example.com", "", "").issuerHost());
    }

    @Test
    void publicHostKeepsPort() {
        assertEquals("localhost:8443", new PublicUrls("https://localhost:8443", "", "", "").publicHost());
    }

    @Test
    void neitherSettingFailsStartup() {
        assertThrows(IllegalStateException.class, () -> new PublicUrls("", "", "", ""));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "https://app.example.com/", "https://app.example.com/terrakube", "app.example.com",
        "ftp://app.example.com", "https://app.example.com?x=1", "https://user@app.example.com"
    })
    void malformedPublicUrlFailsStartup(String value) {
        assertThrows(IllegalStateException.class, () -> new PublicUrls(value, "", "", ""));
    }

    @Test
    void webhookBaseUrlFollowsApiBaseWhenNotConfigured() {
        assertEquals("https://terrakube-api.example.com",
                new PublicUrls("", "terrakube-api.example.com", "", "").webhookBaseUrl());
        assertEquals("https://app.example.com/api", new PublicUrls("https://app.example.com", "", "", "").webhookBaseUrl());
    }

    @Test
    void webhookPublicUrlReplacesOnlyTheWebhookBase() {
        PublicUrls urls = new PublicUrls("", "api.internal.example.com", "https://hooks.example.com", "");
        assertEquals("https://hooks.example.com", urls.webhookBaseUrl());
        assertEquals("https://api.internal.example.com", urls.apiBaseUrl());
    }

    @Test
    void webhookPublicUrlIsNotAddedToSingleDomainApiPaths() {
        PublicUrls urls = new PublicUrls("https://app.example.com", "", "https://hooks.example.com", "");
        assertEquals("https://hooks.example.com", urls.webhookBaseUrl());
        assertEquals("https://app.example.com/api", urls.apiBaseUrl());
        assertEquals("https://app.example.com", urls.publicUrl());
    }

    @Test
    void blankWebhookPublicUrlMeansUnset() {
        assertEquals("https://api.example.com", new PublicUrls("", "api.example.com", "   ", "").webhookBaseUrl());
    }

    @Test
    void webhookPublicUrlKeepsAPath() {
        PublicUrls urls = new PublicUrls("", "api.example.com", "https://abc.execute-api.us-east-1.amazonaws.com/prod", "");
        assertEquals("https://abc.execute-api.us-east-1.amazonaws.com/prod", urls.webhookBaseUrl());
    }

    @Test
    void webhookPublicUrlStripsASingleTrailingSlash() {
        assertEquals("https://hooks.example.com", new PublicUrls("", "api.example.com", "https://hooks.example.com/", "").webhookBaseUrl());
        assertEquals("https://relay.example.com/tf", new PublicUrls("", "api.example.com", "https://relay.example.com/tf/", "").webhookBaseUrl());
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://hooks.example.com//", "https://hooks.example.com?x=1", "https://hooks.example.com/#frag",
        "https://hooks.example.com/tf?x=1", "https://hooks.example.com#frag", "ftp://hooks.example.com", "hooks.example.com",
        "https://user@hooks.example.com"})
    void malformedWebhookPublicUrlFailsStartupNamingTheSetting(String value) {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new PublicUrls("", "api.example.com", value, ""));
        assertTrue(e.getMessage().contains("TerrakubeWebhookPublicUrl"), e.getMessage());
    }

    @Test
    void oauthBaseDefaultsToApiEvenWithWebhookOverride() {
        assertEquals("https://api.example.com",
                new PublicUrls("", "api.example.com", "https://hooks.example.com/prod", "").oauthBaseUrl());
        assertEquals("https://api.example.com",
                new PublicUrls("", "api.example.com", "", "").oauthBaseUrl());
    }

    @Test
    void vcsPublicUrlOverridesOnlyOauthBase() {
        PublicUrls urls = new PublicUrls("", "api.example.com", "https://hooks.example.com/prod", "https://oauth.example.com:8443/callbacks");
        assertEquals("https://hooks.example.com/prod", urls.webhookBaseUrl());
        assertEquals("https://oauth.example.com:8443/callbacks", urls.oauthBaseUrl());
    }

    @Test
    void vcsPublicUrlKeepsAPrefixAndStripsATrailingSlash() {
        assertEquals("https://oauth.example.com/terrakube",
                new PublicUrls("", "api.example.com", "", "https://oauth.example.com/terrakube/").oauthBaseUrl());
    }

    @ParameterizedTest
    @ValueSource(strings = {"oauth.example.com/callback", "https://oauth.example.com//",
        "https://user@oauth.example.com", "https://oauth.example.com?x=1", "https://oauth.example.com#fragment"})
    void malformedVcsPublicUrlFailsStartup(String value) {
        assertThrows(IllegalStateException.class,
                () -> new PublicUrls("", "api.example.com", "", value));
    }
}

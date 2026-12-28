package io.terrakube.api.plugin.mcp;

import io.terrakube.api.plugin.token.login.*;
import io.terrakube.api.plugin.token.login.DexExchangeClient.Grant;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.util.UriComponentsBuilder;
import java.net.URI;
import java.text.ParseException;
import java.util.*;
import static io.terrakube.api.plugin.mcp.McpGrants.now;

@RestController
@ConditionalOnProperty(name = "io.terrakube.mcp.enabled", havingValue = "true")
@RequiredArgsConstructor
class McpOAuthController {
    private static final String READ_SCOPE = "mcp:read";
    private static final String REFRESH_TOKEN = "refresh_token";
    private static final String RESOURCE_PARAM = "resource";
    private static final String SCOPE_PARAM = "scope";
    private static final String CLIENT_ID = "client_id";
    private static final String LOGIN = "login";
    private static final String CONSENT = "consent";
    private static final String REFRESH = "refresh";

    private final McpGrants grants;
    private final McpClients clients;
    private final ConsentPageRenderer pages;
    private final DexExchangeClient dex;
    private static final String COOKIE = "__Host-tk_mcp";
    static final String RESOURCE_METADATA = "/.well-known/oauth-protected-resource";
    static final String SERVER_METADATA = "/.well-known/oauth-authorization-server";
    private static final String PREFIX = "/mcp-oauth";
    private static final List<String> SCOPE = List.of(READ_SCOPE);
    private static final List<String> GRANT_TYPES = List.of("authorization_code",REFRESH_TOKEN);

    record Request(String client, String redirect, String state, String challenge) {}
    record Login(Request request, String browser, String verifier) {}
    record Consent(Request request, String csrf, Grant grant) {}
    record Code(Request request, Grant grant) {}
    record Refresh(String session, String client, String subject, String upstream, long expires) {}

    @GetMapping({RESOURCE_METADATA + "/mcp", RESOURCE_METADATA + "/api/mcp"})
    Map<String,Object> resource() {
        return Map.of(RESOURCE_PARAM,grants.resource,"authorization_servers",List.of(grants.resource),
            "scopes_supported",SCOPE,"bearer_methods_supported",List.of("header"));
    }

    @GetMapping({SERVER_METADATA + "/mcp", SERVER_METADATA + "/api/mcp"})
    Map<String,Object> metadata() {
        String url = grants.base + PREFIX;
        return Map.ofEntries(Map.entry("issuer",grants.resource),Map.entry("authorization_endpoint",url+"/authorize"),
            Map.entry("token_endpoint",url+"/token"),Map.entry("registration_endpoint",url+"/register"),
            Map.entry("revocation_endpoint",url+"/revoke"),Map.entry("scopes_supported",SCOPE),
            Map.entry("response_types_supported",List.of("code")),Map.entry("grant_types_supported",GRANT_TYPES),
            Map.entry("token_endpoint_auth_methods_supported",List.of("none")),
            Map.entry("client_id_metadata_document_supported",clients.hasMetadata()),
            Map.entry("code_challenge_methods_supported",List.of("S256")));
    }

    @PostMapping(value=PREFIX+"/register", consumes=MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    Map<String,Object> register(@RequestBody McpClients.Client client) {
        return Map.of(CLIENT_ID,clients.register(client),"client_name",client.name(),"redirect_uris",client.redirects(),
            "token_endpoint_auth_method","none","grant_types",GRANT_TYPES,"response_types",List.of("code"));
    }

    private String cookie(String value, long age) {
        return ResponseCookie.from(COOKIE,value).secure(true).httpOnly(true).sameSite("Lax")
            .path("/").maxAge(age).build().toString();
    }

    @GetMapping(PREFIX+"/authorize")
    ResponseEntity<Void> authorize(@RequestParam Map<String,String> p) {
        clients.throttle();
        String client = p.get(CLIENT_ID);
        String redirect = p.get("redirect_uri");
        String challenge = p.get("code_challenge");
        if (!"code".equals(p.get("response_type")) || !"S256".equals(p.get("code_challenge_method"))
                || challenge == null || !challenge.matches("[A-Za-z0-9_-]{43}")
                || !grants.resource.equals(p.get(RESOURCE_PARAM)) || !READ_SCOPE.equals(p.getOrDefault(SCOPE_PARAM,READ_SCOPE))
                || !clients.resolve(client).redirects().contains(redirect) || !grants.capacity(LOGIN,1000)) {
            throw new IllegalArgumentException();
        }
        String verifier = PkceUtil.generateCodeVerifier();
        String browser = PkceUtil.generateCodeVerifier();
        var request = new Request(client,redirect,p.getOrDefault("state",""),challenge);
        String state = grants.save(LOGIN,new Login(request,browser,verifier),now()+300);
        String location = dex.buildAuthorizeRedirect(state,PkceUtil.codeChallengeS256(verifier),
            grants.base+PREFIX+"/callback",true);
        return ResponseEntity.status(302).header(HttpHeaders.SET_COOKIE,cookie(browser,300))
            .location(URI.create(location)).build();
    }

    @GetMapping(PREFIX+"/callback")
    ResponseEntity<String> callback(@RequestParam String code, @RequestParam String state,
            @RequestParam(required=false) String iss, @CookieValue(COOKIE) String browser) {
        Login login = grants.get(LOGIN,state,Login.class);
        if (!browser.equals(login.browser()) || (iss != null && !dex.issuerUri().equals(iss))
                || !grants.consume(LOGIN,state)) throw new IllegalArgumentException();
        Grant grant = dex.exchange(code,login.verifier(),grants.base+PREFIX+"/callback");
        if (grant.subject() == null || grant.subject().isBlank()) throw new IllegalArgumentException();
        var client = clients.resolve(login.request().client());
        String csrf = PkceUtil.generateCodeVerifier();
        String ticket = grants.save(CONSENT,new Consent(login.request(),csrf,grant),now()+300);
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML)
            .header(HttpHeaders.SET_COOKIE,cookie(ticket,300))
            .header("Content-Security-Policy","default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'")
            .body(pages.renderMcp(grant.identity().email(),client.name(),login.request().redirect(),csrf,grants.base+PREFIX+"/consent"));
    }

    @PostMapping(value=PREFIX+"/consent", consumes=MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    ResponseEntity<Void> consent(@CookieValue(COOKIE) String ticket, @RequestParam String csrf,
                                 @RequestParam String decision, @RequestHeader("Origin") String origin) {
        Consent consent = grants.get(CONSENT,ticket,Consent.class);
        if (!origin.equals("https://"+URI.create(grants.base).getAuthority()) || !csrf.equals(consent.csrf())
                || !grants.consume(CONSENT,ticket)) throw new IllegalArgumentException();
        var request = consent.request();
        var uri = UriComponentsBuilder.fromUriString(request.redirect()).queryParam("state","{state}");
        if ("approve".equals(decision)) uri.queryParam("code",grants.save("code",new Code(request,consent.grant()),now()+90));
        else uri.queryParam("error","access_denied");
        return ResponseEntity.status(303).header(HttpHeaders.SET_COOKIE,cookie("",0))
            .location(uri.encode().buildAndExpand(request.state()).toUri()).build();
    }

    @PostMapping(value=PREFIX+"/token", consumes=MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    Map<String,Object> token(@RequestParam Map<String,String> p) throws com.nimbusds.jose.JOSEException {
        String client = p.get(CLIENT_ID);
        if (!grants.resource.equals(p.getOrDefault(RESOURCE_PARAM,grants.resource))
                || !READ_SCOPE.equals(p.getOrDefault(SCOPE_PARAM,READ_SCOPE))) throw new IllegalArgumentException();
        Grant grant;
        String session;
        long expires;
        if ("authorization_code".equals(p.get("grant_type"))) {
            String code = p.get("code");
            Code entry = grants.get("code",code,Code.class);
            var req = entry.request();
            String verifier = p.getOrDefault("code_verifier","");
            if (!req.client().equals(client) || !req.redirect().equals(p.get("redirect_uri"))
                    || !verifier.matches("[A-Za-z0-9._~-]{43,128}") || !PkceUtil.verifyS256(verifier,req.challenge())
                    || !grants.consume("code",code)) throw new IllegalArgumentException();
            grant = entry.grant();
            expires = now()+28800;
            session = grants.save("session",client,expires);
        } else if (REFRESH_TOKEN.equals(p.get("grant_type"))) {
            String token = p.get(REFRESH_TOKEN);
            Refresh refresh = grants.get(REFRESH,token,Refresh.class);
            grant = rotate(client, token, refresh);
            session = refresh.session();
            expires = refresh.expires();
        } else throw new IllegalArgumentException();
        long end = Math.min(now()+600, expires);
        Map<String,Object> response = new LinkedHashMap<>();
        response.put("access_token",grants.issue(grant,client,session,end));
        response.put("token_type","Bearer");
        response.put(SCOPE_PARAM,READ_SCOPE);
        response.put("expires_in",end-now());
        if (grant.refreshToken()!=null && !grant.refreshToken().isBlank()) {
            response.put(REFRESH_TOKEN,grants.save(REFRESH,
                new Refresh(session,client,grant.subject(),grant.refreshToken(),expires),expires));
        }
        return response;
    }

    private Grant rotate(String client, String token, Refresh refresh) {
        if (!refresh.client().equals(client)) throw new IllegalArgumentException();
        String session = refresh.session();
        grants.checkSession(session);
        if (!grants.consume(REFRESH,token)) {
            grants.revoke(session);
            throw new IllegalArgumentException();
        }
        Grant grant = dex.refresh(refresh.upstream());
        if (!refresh.subject().equals(grant.subject())) {
            grants.revoke(session);
            throw new IllegalArgumentException();
        }
        return grant;
    }

    @PostMapping(value=PREFIX+"/revoke", consumes=MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    void revoke(@RequestParam String token) throws com.nimbusds.jose.JOSEException {
        String sid;
        try {
            sid = token.contains(".") ? grants.verify(token).getClaimAsString("sid")
                : grants.get(REFRESH,token,Refresh.class).session();
        } catch (ParseException | SecurityException | IllegalArgumentException _) {
            // RFC 7009 section 2.2: invalid and already revoked tokens also return 200.
            return;
        }
        grants.revoke(sid);
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Void> storeFailure(DataAccessException failure) {
        return ResponseEntity.status(McpGrants.unavailable(failure)
                ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.INTERNAL_SERVER_ERROR).build();
    }

    @ExceptionHandler({IllegalStateException.class, com.nimbusds.jose.JOSEException.class})
    ResponseEntity<Void> internalFailure() {
        return ResponseEntity.internalServerError().build();
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String,String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("error","invalid_request"));
    }
}

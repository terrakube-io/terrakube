package io.terrakube.registry.service.module;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModuleDownloadTicketServiceTest {

    private ModuleDownloadTicketService ticketService;
    private final String secret = Base64.getUrlEncoder().withoutPadding().encodeToString("my-super-secret-key-32-bytes-long!".getBytes());

    @BeforeEach
    void setUp() {
        ticketService = new ModuleDownloadTicketService(secret, 300);
    }

    @Test
    void testGenerateAndValidateTicket_Success() {
        String ticket = ticketService.generateTicket("my-org", "my-mod", "aws", "1.0.0");
        assertNotNull(ticket);
        assertTrue(ticketService.validateTicket(ticket, "my-org", "my-mod", "aws", "1.0.0"));
    }

    @Test
    void testValidateTicket_VersionMismatch() {
        String ticket = ticketService.generateTicket("my-org", "my-mod", "aws", "1.0.0");
        // Reusing ticket for different version must fail
        assertFalse(ticketService.validateTicket(ticket, "my-org", "my-mod", "aws", "1.0.1"));
        assertFalse(ticketService.validateTicket(ticket, "my-org", "my-mod", "aws", "2.0.0"));
    }

    @Test
    void testValidateTicket_OrganizationOrModuleMismatch() {
        String ticket = ticketService.generateTicket("my-org", "my-mod", "aws", "1.0.0");
        assertFalse(ticketService.validateTicket(ticket, "other-org", "my-mod", "aws", "1.0.0"));
        assertFalse(ticketService.validateTicket(ticket, "my-org", "other-mod", "aws", "1.0.0"));
        assertFalse(ticketService.validateTicket(ticket, "my-org", "my-mod", "gcp", "1.0.0"));
    }

    @Test
    void testValidateTicket_ExpiredTicket() {
        // Service with negative TTL so ticket is already expired
        ModuleDownloadTicketService expiredTicketService = new ModuleDownloadTicketService(secret, -10);
        String expiredTicket = expiredTicketService.generateTicket("my-org", "my-mod", "aws", "1.0.0");

        assertFalse(ticketService.validateTicket(expiredTicket, "my-org", "my-mod", "aws", "1.0.0"));
    }

    @Test
    void testValidateTicket_TamperedSignature() {
        String ticket = ticketService.generateTicket("my-org", "my-mod", "aws", "1.0.0");
        String tampered = ticket.substring(0, ticket.length() - 2) + "00";

        assertFalse(ticketService.validateTicket(tampered, "my-org", "my-mod", "aws", "1.0.0"));
    }

    @Test
    void testValidateTicket_MalformedTickets() {
        assertFalse(ticketService.validateTicket(null, "my-org", "my-mod", "aws", "1.0.0"));
        assertFalse(ticketService.validateTicket("", "my-org", "my-mod", "aws", "1.0.0"));
        assertFalse(ticketService.validateTicket("nodot", "my-org", "my-mod", "aws", "1.0.0"));
        assertFalse(ticketService.validateTicket(".nosig", "my-org", "my-mod", "aws", "1.0.0"));
        assertFalse(ticketService.validateTicket("notanumber.sig", "my-org", "my-mod", "aws", "1.0.0"));
        assertFalse(ticketService.validateTicket("12345.nothex!@#", "my-org", "my-mod", "aws", "1.0.0"));
    }

    @Test
    void testMissingSecretThrowsException() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> new ModuleDownloadTicketService("", 300));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> new ModuleDownloadTicketService(null, 300));
    }

    @Test
    void mirrorTicketRoundTrip() {
        String ticket = ticketService.generateMirrorTicket("my-org", "registry.terraform.io", "hashicorp", "aws", "5.0.0", "linux_amd64");
        assertTrue(ticketService.validateMirrorTicket(ticket, "my-org", "registry.terraform.io", "hashicorp", "aws", "5.0.0", "linux_amd64"));
        assertFalse(ticketService.validateMirrorTicket(ticket, "my-org", "registry.terraform.io", "hashicorp", "aws", "5.0.0", "darwin_arm64"));
        assertFalse(ticketService.validateMirrorTicket(ticket, "other-org", "registry.terraform.io", "hashicorp", "aws", "5.0.0", "linux_amd64"));
    }

    @Test
    void moduleTicketIsNotAMirrorTicket() {
        String ticket = ticketService.generateTicket("my-org", "my-mod", "aws", "1.0.0");
        assertFalse(ticketService.validateMirrorTicket(ticket, "my-org", "my-mod", "aws", "1.0.0", "x", "y"));
        assertFalse(ticketService.validateMirrorTicket(ticket, "my-org", "registry.terraform.io", "my-mod", "aws", "1.0.0", "linux_amd64"));
    }

    @Test
    void mirrorTicketIsNotAModuleTicket() {
        String ticket = ticketService.generateMirrorTicket("my-org", "registry.terraform.io", "hashicorp", "aws", "5.0.0", "linux_amd64");
        assertFalse(ticketService.validateTicket(ticket, "my-org", "registry.terraform.io", "hashicorp", "aws"));
        assertFalse(ticketService.validateTicket(ticket, "mirror", "my-org", "registry.terraform.io", "hashicorp"));
    }

    @Test
    void expiredMirrorTicketFails() {
        ModuleDownloadTicketService expired = new ModuleDownloadTicketService(secret, -10);
        String ticket = expired.generateMirrorTicket("my-org", "registry.terraform.io", "hashicorp", "aws", "5.0.0", "linux_amd64");
        assertFalse(ticketService.validateMirrorTicket(ticket, "my-org", "registry.terraform.io", "hashicorp", "aws", "5.0.0", "linux_amd64"));
    }
    private static final String ORG_ID = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
    private static final String PROVIDER_ID = "ccde2641-b998-4ffe-8a67-bd434ba4b00a";
    private static final String VERSION_ID = "76a3f378-895f-45f1-85f1-37d9a360f311";
    private static final String PACKAGE = "terraform-provider-internal_1.0.0_linux_amd64.zip";

    @Test
    void providerFileTicketValidatesOnlyForItsExactPath() {
        String ticket = ticketService.createProviderFileTicket(ORG_ID, PROVIDER_ID, VERSION_ID, PACKAGE);

        assertTrue(ticketService.validateProviderFileTicket(ticket, ORG_ID, PROVIDER_ID, VERSION_ID, PACKAGE));
        assertFalse(ticketService.validateProviderFileTicket(ticket, ORG_ID, PROVIDER_ID, VERSION_ID,
                "terraform-provider-internal_1.0.0_SHA256SUMS"));
        assertFalse(ticketService.validateProviderFileTicket(ticket, ORG_ID, PROVIDER_ID, VERSION_ID,
                "terraform-provider-internal_1.0.0_darwin_arm64.zip"));
        assertFalse(ticketService.validateProviderFileTicket(ticket, ORG_ID, PROVIDER_ID,
                "00000000-0000-0000-0000-000000000000", PACKAGE));
        assertFalse(ticketService.validateProviderFileTicket(ticket, ORG_ID, "00000000-0000-0000-0000-000000000000",
                VERSION_ID, PACKAGE));
        assertFalse(ticketService.validateProviderFileTicket(ticket, "00000000-0000-0000-0000-000000000000",
                PROVIDER_ID, VERSION_ID, PACKAGE));
        assertFalse(ticketService.validateProviderFileTicket(null, ORG_ID, PROVIDER_ID, VERSION_ID, PACKAGE));
        assertFalse(ticketService.validateProviderFileTicket("", ORG_ID, PROVIDER_ID, VERSION_ID, PACKAGE));
    }

    @Test
    void providerFileTicketIsSignedOverTheDocumentedPath() throws Exception {
        String ticket = ticketService.createProviderFileTicket(ORG_ID, PROVIDER_ID, VERSION_ID, PACKAGE);
        String exp = ticket.substring(0, ticket.indexOf('.'));

        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(Base64.getUrlDecoder().decode(secret), "HmacSHA256"));
        String expected = java.util.HexFormat.of().formatHex(mac.doFinal(
                ("provider-file/" + ORG_ID + "/" + PROVIDER_ID + "/" + VERSION_ID + "/" + PACKAGE + "/" + exp)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        org.junit.jupiter.api.Assertions.assertEquals(exp + "." + expected, ticket);
    }

    @Test
    void expiredProviderFileTicketFails() {
        ModuleDownloadTicketService expired = new ModuleDownloadTicketService(secret, -10);
        String ticket = expired.createProviderFileTicket(ORG_ID, PROVIDER_ID, VERSION_ID, PACKAGE);

        assertFalse(ticketService.validateProviderFileTicket(ticket, ORG_ID, PROVIDER_ID, VERSION_ID, PACKAGE));
    }

    @Test
    void providerFileTicketIsNotAModuleOrMirrorTicket() {
        String ticket = ticketService.createProviderFileTicket(ORG_ID, PROVIDER_ID, VERSION_ID, PACKAGE);

        assertFalse(ticketService.validateTicket(ticket, ORG_ID, PROVIDER_ID, VERSION_ID, PACKAGE));
        assertFalse(ticketService.validateTicket(ticket, "provider-file", ORG_ID, PROVIDER_ID, VERSION_ID));
        assertFalse(ticketService.validateMirrorTicket(ticket, ORG_ID, PROVIDER_ID, VERSION_ID, PACKAGE, "x", "y"));
        assertFalse(ticketService.validateMirrorTicket(ticket, "provider-file", ORG_ID, PROVIDER_ID, VERSION_ID, PACKAGE, "x"));
    }

    @Test
    void moduleAndMirrorTicketsAreNotProviderFileTickets() {
        String module = ticketService.generateTicket(ORG_ID, PROVIDER_ID, VERSION_ID, PACKAGE);
        String mirror = ticketService.generateMirrorTicket(ORG_ID, PROVIDER_ID, VERSION_ID, PACKAGE, "1.0.0", "linux_amd64");

        assertFalse(ticketService.validateProviderFileTicket(module, ORG_ID, PROVIDER_ID, VERSION_ID, PACKAGE));
        assertFalse(ticketService.validateProviderFileTicket(mirror, ORG_ID, PROVIDER_ID, VERSION_ID, PACKAGE));
    }

    // No fallback secret: without the internal secret the service cannot exist, so it issues and accepts nothing.
    @Test
    void blankSecretRefusesEveryTicketKind() {
        for (String blank : new String[]{null, "", "   ", "\t"}) {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> new ModuleDownloadTicketService(blank, 300));
        }
    }
}

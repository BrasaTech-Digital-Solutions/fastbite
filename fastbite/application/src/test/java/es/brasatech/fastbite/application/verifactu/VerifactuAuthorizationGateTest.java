package es.brasatech.fastbite.application.verifactu;

import es.brasatech.fastbite.application.fiscal.FiscalProfileService;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationGate.HoldReason;
import es.brasatech.fastbite.domain.fiscal.FiscalProfile;
import es.brasatech.fastbite.domain.tenant.TenantContext;
import es.brasatech.fastbite.domain.verifactu.VerifactuAuthorization;
import es.brasatech.fastbite.domain.verifactu.VerifactuAuthorizationStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VerifactuAuthorizationGateTest {

    private static final FiscalProfile VALID_PROFILE = new FiscalProfile(
            "Kebab House SL", "Kebab House", "B09767898",
            "Calle Mayor 1", "28013", "Madrid", "Madrid",
            "600123456", "owner@kebab.es", "KH", new BigDecimal("10"));

    private FiscalProfileService fiscalProfiles;
    private VerifactuAuthorizationService authorizations;

    @BeforeEach
    void setUp() {
        fiscalProfiles = mock(FiscalProfileService.class);
        authorizations = mock(VerifactuAuthorizationService.class);
        when(fiscalProfiles.get()).thenReturn(VALID_PROFILE);
        when(authorizations.isSigningConfigured()).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void sandboxAlwaysAllowsIssuingTicketsEvenWithoutFiscalProfileOrAuthorisation() {
        when(fiscalProfiles.get()).thenReturn(FiscalProfile.EMPTY);
        when(authorizations.isCollaborationActive()).thenReturn(false);
        when(authorizations.hasValidAuthorization("B09767898")).thenReturn(false);

        VerifactuAuthorizationGate gate = new VerifactuAuthorizationGate(
                new PlatformEnvironment("sandbox"), fiscalProfiles, authorizations);

        assertThat(gate.mayIssueTickets("kebab")).isTrue();
        assertThat(gate.holdReason("kebab")).isEmpty();
        gate.requireMayIssueTickets("kebab");
    }

    @Test
    void productionAllowsOnlyWhenCollaborationActiveValidNifAndValidAuthorisation() {
        when(authorizations.isCollaborationActive()).thenReturn(true);
        when(authorizations.hasValidAuthorization("B09767898")).thenReturn(true);

        VerifactuAuthorizationGate gate = new VerifactuAuthorizationGate(
                new PlatformEnvironment("production"), fiscalProfiles, authorizations);

        assertThat(gate.mayIssueTickets("bistro")).isTrue();
        assertThat(gate.holdReason("bistro")).isEmpty();
        gate.requireMayIssueTickets("bistro");
    }

    @Test
    void productionBlocksWhenCollaborationSwitchIsOffEvenWithValidAuthorisation() {
        when(authorizations.isCollaborationActive()).thenReturn(false);
        when(authorizations.hasValidAuthorization("B09767898")).thenReturn(true);

        VerifactuAuthorizationGate gate = new VerifactuAuthorizationGate(
                new PlatformEnvironment("production"), fiscalProfiles, authorizations);

        assertThat(gate.mayIssueTickets("bistro")).isFalse();
        assertThat(gate.holdReason("bistro")).contains(HoldReason.COLLABORATION_INACTIVE);
        assertThatThrownBy(() -> gate.requireMayIssueTickets("bistro"))
                .isInstanceOf(VerifactuAuthorizationRequiredException.class)
                .satisfies(ex -> {
                    var verr = (VerifactuAuthorizationRequiredException) ex;
                    assertThat(verr.reason()).isEqualTo(HoldReason.COLLABORATION_INACTIVE);
                    assertThat(verr.code()).isEqualTo("VERIFACTU_AUTHORIZATION_REQUIRED");
                });
    }

    @Test
    void productionHasNoBypassForKebabTenant() {
        when(authorizations.isCollaborationActive()).thenReturn(true);
        when(authorizations.hasValidAuthorization("B09767898")).thenReturn(false);
        when(authorizations.findCurrentForNif("B09767898")).thenReturn(Optional.empty());

        VerifactuAuthorizationGate gate = new VerifactuAuthorizationGate(
                new PlatformEnvironment("production"), fiscalProfiles, authorizations);

        assertThat(gate.mayIssueTickets("kebab")).isFalse();
        assertThat(gate.holdReason("kebab")).contains(HoldReason.NOT_SIGNED);
    }

    @Test
    void productionMapsRevokedAndIncompleteFiscalToHoldReasons() {
        when(authorizations.isCollaborationActive()).thenReturn(true);
        when(authorizations.hasValidAuthorization("B09767898")).thenReturn(false);
        Instant now = Instant.parse("2026-11-20T10:00:00Z");
        VerifactuAuthorization revoked = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Kebab House SL", VerifactuAuthorizationStatus.REVOKED,
                "req-1", "verifactu-B09767898-1", 1, "tpl-1", "Ana", "B09767898",
                "p1", "sha1", "p2", "sha2", null, "ana", now, now, now, now.plusSeconds(60), now, 1);
        when(authorizations.findCurrentForNif("B09767898")).thenReturn(Optional.of(revoked));

        VerifactuAuthorizationGate gate = new VerifactuAuthorizationGate(
                new PlatformEnvironment("production"), fiscalProfiles, authorizations);

        assertThat(gate.mayIssueTickets("bistro")).isFalse();
        assertThat(gate.holdReason("bistro")).contains(HoldReason.REVOKED);

        when(fiscalProfiles.get()).thenReturn(FiscalProfile.EMPTY);
        assertThat(gate.holdReason("bistro")).contains(HoldReason.FISCAL_INCOMPLETE);
    }

    @Test
    void productionMapsTestEnvironmentToHoldReasonWhileSandboxAllows() {
        when(authorizations.isCollaborationActive()).thenReturn(true);
        when(authorizations.hasValidAuthorization("B09767898")).thenReturn(false);
        Instant now = Instant.parse("2026-11-20T10:00:00Z");
        VerifactuAuthorization testEnv = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Kebab House SL", VerifactuAuthorizationStatus.TEST_ENVIRONMENT,
                "req-test", "verifactu-B09767898-1", 1, "tpl-1", "Ana", null,
                null, null, null, null, "TEST_ENVIRONMENT", "ana", now, now, null, null, now, 1);
        when(authorizations.findCurrentForNif("B09767898")).thenReturn(Optional.of(testEnv));

        VerifactuAuthorizationGate prodGate = new VerifactuAuthorizationGate(
                new PlatformEnvironment("production"), fiscalProfiles, authorizations);
        assertThat(prodGate.mayIssueTickets("bistro")).isFalse();
        assertThat(prodGate.holdReason("bistro")).contains(HoldReason.TEST_ENVIRONMENT);

        VerifactuAuthorizationGate sandboxGate = new VerifactuAuthorizationGate(
                new PlatformEnvironment("sandbox"), fiscalProfiles, authorizations);
        assertThat(sandboxGate.mayIssueTickets("bistro")).isTrue();
        assertThat(sandboxGate.holdReason("bistro")).isEmpty();

        VerifactuAuthorization liveEnv = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Kebab House SL", VerifactuAuthorizationStatus.LIVE_ENVIRONMENT,
                "req-live", "verifactu-B09767898-2", 2, "tpl-1", "Ana", null,
                null, null, null, null, "LIVE_ENVIRONMENT", "ana", now, now, null, null, now, 1);
        when(authorizations.findCurrentForNif("B09767898")).thenReturn(Optional.of(liveEnv));
        assertThat(sandboxGate.mayIssueTickets("bistro")).isTrue();
        assertThat(sandboxGate.holdReason("bistro")).isEmpty();
    }

    @Test
    void holdReasonSwitchesAndRestoresTenantContext() {
        TenantContext.setCurrentTenant("other-tenant");
        when(fiscalProfiles.get()).thenAnswer(inv -> {
            assertThat(TenantContext.getCurrentTenant()).isEqualTo("target-tenant");
            return VALID_PROFILE;
        });
        when(authorizations.isCollaborationActive()).thenReturn(true);
        when(authorizations.hasValidAuthorization("B09767898")).thenReturn(true);

        VerifactuAuthorizationGate gate = new VerifactuAuthorizationGate(
                new PlatformEnvironment("production"), fiscalProfiles, authorizations);

        assertThat(gate.mayIssueTickets("target-tenant")).isTrue();
        assertThat(TenantContext.getCurrentTenant()).isEqualTo("other-tenant");
    }

    @Test
    void revokedAuthorizationBlocksEveryLocationSharingTheNifWhilePastTicketsRemainAuthorized() {
        when(authorizations.isCollaborationActive()).thenReturn(true);
        when(authorizations.hasValidAuthorization("B09767898")).thenReturn(false);
        Instant validFrom = Instant.parse("2026-11-20T10:00:00Z");
        Instant revokedAt = Instant.parse("2026-11-20T12:00:00Z");
        VerifactuAuthorization revoked = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Kebab House SL", VerifactuAuthorizationStatus.REVOKED,
                "req-1", "verifactu-B09767898-1", 1, "tpl-1", "Ana", "B09767898",
                "p1", "sha1", "p2", "sha2", null, "ana", validFrom, revokedAt, validFrom, revokedAt, "ana",
                validFrom, 2, 0, null);
        when(authorizations.findCurrentForNif("B09767898")).thenReturn(Optional.of(revoked));
        when(authorizations.wasAuthorizedAt("B09767898", Instant.parse("2026-11-20T11:00:00Z"))).thenReturn(true);
        when(authorizations.wasAuthorizedAt("B09767898", revokedAt)).thenReturn(false);

        VerifactuAuthorizationGate gate = new VerifactuAuthorizationGate(
                new PlatformEnvironment("production"), fiscalProfiles, authorizations);

        assertThat(gate.mayIssueTickets("bistro-north")).isFalse();
        assertThat(gate.holdReason("bistro-north")).contains(HoldReason.REVOKED);
        assertThat(gate.mayIssueTickets("bistro-south")).isFalse();
        assertThat(gate.holdReason("bistro-south")).contains(HoldReason.REVOKED);
        assertThat(authorizations.wasAuthorizedAt("B09767898", Instant.parse("2026-11-20T11:00:00Z"))).isTrue();
        assertThat(authorizations.wasAuthorizedAt("B09767898", revokedAt)).isFalse();
    }

    @Test
    void rehearsalModeOpensCompleteTestEnvironmentAuthorisationAndHoldsWhenProductionEnabled() {
        when(authorizations.isCollaborationActive()).thenReturn(true);
        when(authorizations.hasValidAuthorization("B09767898")).thenReturn(false);
        Instant now = Instant.parse("2026-12-06T10:00:00Z");
        VerifactuAuthorization completeTestEnv = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Kebab House SL", VerifactuAuthorizationStatus.TEST_ENVIRONMENT,
                "req-test-ok", "verifactu-B09767898-1", 1, "tpl-1", "Ana", "B09767898",
                "B09767898/signed.pdf", "a".repeat(64), "B09767898/evidence.pdf", "b".repeat(64),
                "TEST_ENVIRONMENT", "ana", now, now, now, null, now, 1);
        when(authorizations.findCurrentForNif("B09767898")).thenReturn(Optional.of(completeTestEnv));

        // production-enabled=false -> open in rehearsal mode
        VerifactuAuthorizationGate rehearsalGate = new VerifactuAuthorizationGate(
                new PlatformEnvironment("production"), fiscalProfiles, authorizations, false);
        assertThat(rehearsalGate.isRehearsalMode()).isTrue();
        assertThat(rehearsalGate.mayIssueTickets("bistro")).isTrue();
        assertThat(rehearsalGate.holdReason("bistro")).isEmpty();
        rehearsalGate.requireMayIssueTickets("bistro");

        // production-enabled=true -> still on hold with TEST_ENVIRONMENT
        VerifactuAuthorizationGate liveGate = new VerifactuAuthorizationGate(
                new PlatformEnvironment("production"), fiscalProfiles, authorizations, true);
        assertThat(liveGate.isRehearsalMode()).isFalse();
        assertThat(liveGate.mayIssueTickets("bistro")).isFalse();
        assertThat(liveGate.holdReason("bistro")).contains(HoldReason.TEST_ENVIRONMENT);

        // collaboration-active=false -> still on hold even in rehearsal mode
        when(authorizations.isCollaborationActive()).thenReturn(false);
        assertThat(rehearsalGate.mayIssueTickets("bistro")).isFalse();
        assertThat(rehearsalGate.holdReason("bistro")).contains(HoldReason.COLLABORATION_INACTIVE);

        // incomplete TEST_ENVIRONMENT (missing PDFs / validFrom) -> still on hold in rehearsal mode
        when(authorizations.isCollaborationActive()).thenReturn(true);
        VerifactuAuthorization incompleteTestEnv = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Kebab House SL", VerifactuAuthorizationStatus.TEST_ENVIRONMENT,
                "req-test-no-pdfs", "verifactu-B09767898-2", 2, "tpl-1", "Ana", null,
                null, null, null, null, "TEST_ENVIRONMENT", "ana", now, now, null, null, now, 1);
        when(authorizations.findCurrentForNif("B09767898")).thenReturn(Optional.of(incompleteTestEnv));
        assertThat(rehearsalGate.mayIssueTickets("bistro")).isFalse();
        assertThat(rehearsalGate.holdReason("bistro")).contains(HoldReason.TEST_ENVIRONMENT);
    }

    @Test
    void rehearsalModeKeepsEveryOtherHoldReasonUnchanged() {
        when(authorizations.isCollaborationActive()).thenReturn(true);
        when(authorizations.hasValidAuthorization("B09767898")).thenReturn(false);
        Instant now = Instant.parse("2026-12-06T10:00:00Z");
        VerifactuAuthorizationGate rehearsalGate = new VerifactuAuthorizationGate(
                new PlatformEnvironment("production"), fiscalProfiles, authorizations, false);

        when(authorizations.findCurrentForNif("B09767898")).thenReturn(Optional.empty());
        assertThat(rehearsalGate.holdReason("bistro")).contains(HoldReason.NOT_SIGNED);

        for (var entry : Map.of(
                VerifactuAuthorizationStatus.IN_PROGRESS, HoldReason.IN_PROGRESS,
                VerifactuAuthorizationStatus.DOWNLOAD_FAILED, HoldReason.DOWNLOAD_FAILED,
                VerifactuAuthorizationStatus.DECLINED, HoldReason.DECLINED,
                VerifactuAuthorizationStatus.EXPIRED, HoldReason.EXPIRED,
                VerifactuAuthorizationStatus.CANCELLED, HoldReason.CANCELLED,
                VerifactuAuthorizationStatus.NIF_MISMATCH, HoldReason.NIF_MISMATCH,
                VerifactuAuthorizationStatus.NIF_UNVERIFIED, HoldReason.NIF_UNVERIFIED,
                VerifactuAuthorizationStatus.DOCUMENTS_GONE, HoldReason.DOCUMENTS_GONE,
                VerifactuAuthorizationStatus.REVOKED, HoldReason.REVOKED).entrySet()) {
            VerifactuAuthorization auth = new VerifactuAuthorization(
                    UUID.randomUUID(), "B09767898", "Kebab House SL", entry.getKey(),
                    "req-" + entry.getKey(), "verifactu-B09767898-1", 1, "tpl-1", "Ana", null,
                    null, null, null, null, entry.getKey().name(), "ana", now, now, null,
                    entry.getKey() == VerifactuAuthorizationStatus.REVOKED ? now : null, now, 1);
            when(authorizations.findCurrentForNif("B09767898")).thenReturn(Optional.of(auth));
            assertThat(rehearsalGate.holdReason("bistro")).as("status %s", entry.getKey()).contains(entry.getValue());
        }

        when(fiscalProfiles.get()).thenReturn(FiscalProfile.EMPTY);
        assertThat(rehearsalGate.holdReason("bistro")).contains(HoldReason.FISCAL_INCOMPLETE);
    }
}

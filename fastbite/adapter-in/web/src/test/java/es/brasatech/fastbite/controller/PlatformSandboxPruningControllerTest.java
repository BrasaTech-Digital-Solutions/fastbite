package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.TestConfig;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.application.tenant.SubscriptionService;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.config.TenantRoutingResolver;
import es.brasatech.fastbite.config.WebConfig;
import es.brasatech.fastbite.domain.exception.LocalizedRejection;
import es.brasatech.fastbite.domain.tenant.SandboxPruningAction;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettings;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettingsAudit;
import es.brasatech.fastbite.domain.tenant.SandboxPruningStage;
import es.brasatech.fastbite.security.SecurityConfig;
import es.brasatech.fastbite.security.TenantUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PlatformSandboxPruningControllerTest {

    private static MockHttpSession ownerSession(String username) {
        var authorities = AuthorityUtils.createAuthorityList("ROLE_OWNER");
        var user = new TenantUser(username, "hash", true, authorities, null);
        var session = new MockHttpSession();
        session.setAttribute("SPRING_SECURITY_CONTEXT",
                new SecurityContextImpl(UsernamePasswordAuthenticationToken.authenticated(user, null, authorities)));
        return session;
    }

    @Nested
    @WebMvcTest(controllers = PlatformSandboxPruningController.class)
    @ContextConfiguration(classes = {TestConfig.class, PlatformSandboxPruningController.class,
            EnvironmentAdvice.class, PlatformOfferAdvice.class, BadRequestAdvice.class, SecurityConfig.class,
            TenantRoutingResolver.class, WebConfig.class, PlatformEnvironment.class, PlatformAdmins.class})
    @TestPropertySource(properties = {
            "fastbite.environment=sandbox",
            "fastbite.platform.admins=brasatech",
            "spring.messages.basename=i18n/messages"
    })
    class InSandbox {

        @Autowired
        private MockMvc mockMvc;

        @MockitoBean
        private SandboxPruningService pruningService;

        @MockitoBean
        private TenantLocationService locations;

        @MockitoBean
        private SubscriptionService subscriptions;

        @BeforeEach
        void setUp() {
            Instant now = Instant.parse("2026-06-01T10:00:00Z");
            when(locations.getLocationsByOwner(anyString())).thenReturn(List.of());
            when(pruningService.getSettings("brasatech")).thenReturn(SandboxPruningSettings.DEFAULTS);
            when(pruningService.isLiveAllowed()).thenReturn(false);
            when(pruningService.listLocationViews("brasatech")).thenReturn(List.of(
                    new SandboxPruningService.LocationView(
                            "bistro", "ana", now.minusSeconds(86400L * 27), null,
                            SandboxPruningStage.IDLE_WARNING,
                            SandboxPruningAction.HIDE_IDLE, now.plusSeconds(86400L * 6),
                            false, false, null,
                            SandboxPruningAction.SEND_IDLE_WARNING, now, now),
                    new SandboxPruningService.LocationView(
                            "tapas", "luis", now.minusSeconds(86400L * 10), now,
                            SandboxPruningStage.ACTIVE,
                            SandboxPruningAction.SEND_IDLE_WARNING, now.plusSeconds(86400L * 26),
                            false, true, null,
                            null, null, now),
                    new SandboxPruningService.LocationView(
                            "paella", "marta", now.minusSeconds(86400L * 60), now.minusSeconds(86400L * 40),
                            SandboxPruningStage.ARCHIVED,
                            SandboxPruningAction.EXPIRE_ARCHIVE, now.plusSeconds(86400L * 365),
                            false, false, null,
                            SandboxPruningAction.EXPIRE_ARCHIVE, now.plusSeconds(86400L * 365), now,
                            now.plusSeconds(86400L * 365), true)));
            when(pruningService.listAudit("brasatech", 30)).thenReturn(List.of(
                    new SandboxPruningSettingsAudit(UUID.randomUUID(), "brasatech", now, "idleWarnDays: 26 -> 24")));
        }

        @Test
        void nonAdminAndAnonymousReceive404() throws Exception {
            mockMvc.perform(get("/owner/platform/sandbox-pruning"))
                    .andExpect(status().isNotFound());
            mockMvc.perform(get("/owner/platform/sandbox-pruning").session(ownerSession("ana")))
                    .andExpect(status().isNotFound());
        }

        @Test
        void platformAdminSeesLiveLockedNoticeFilterAndAuditInEsEnPt() throws Exception {
            mockMvc.perform(get("/owner/platform/sandbox-pruning")
                            .locale(Locale.forLanguageTag("es"))
                            .session(ownerSession("brasatech")))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("Limpieza de sandbox")))
                    .andExpect(content().string(containsString("Requiere nueva versión de los términos")))
                    .andExpect(content().string(containsString("/owner/platform/exceptions?q=bistro")))
                    .andExpect(content().string(containsString("idleWarnDays: 26 -&gt; 24")));

            mockMvc.perform(get("/owner/platform/sandbox-pruning")
                            .param("stage", "IDLE_WARNING")
                            .locale(Locale.ENGLISH)
                            .session(ownerSession("brasatech")))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("bistro")))
                    .andExpect(content().string(not(containsString("<td><strong>tapas</strong></td>"))));

            mockMvc.perform(get("/owner/platform/sandbox-pruning")
                            .locale(Locale.forLanguageTag("pt"))
                            .session(ownerSession("brasatech")))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("Limpeza de sandbox")));
        }

        @Test
        void missingDryRunParamPassesNullSoDryRunNeverChangesByAccident() throws Exception {
            when(pruningService.updateSettings(isNull(), eq(false), eq(20), eq(30), eq(45), eq(55), eq(60), eq(7), eq(7), eq(30), eq(12), eq("brasatech")))
                    .thenReturn(new SandboxPruningSettings(true, 20, 30, 45, 55, 60, 7, 7, 30, 12, "brasatech", Instant.now()));

            mockMvc.perform(post("/owner/platform/sandbox-pruning/settings")
                            .session(ownerSession("brasatech"))
                            .with(csrf())
                            .param("idleWarnDays", "20")
                            .param("idleHideDays", "30")
                            .param("promoteWarn1Days", "45")
                            .param("promoteWarn2Days", "55")
                            .param("promoteDeadlineDays", "60")
                            .param("promoteHideGraceDays", "7")
                            .param("undoGraceDays", "7")
                            .param("liveIdleDays", "30")
                            .param("archiveRetentionMonths", "12"))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/platform/sandbox-pruning"))
                    .andExpect(flash().attributeExists("notice"));

            verify(pruningService).updateSettings(null, false, 20, 30, 45, 55, 60, 7, 7, 30, 12, "brasatech");
        }

        @Test
        void liveModeLockedAndConfirmLiveAndValidationUseLocalizedErrorMessages() throws Exception {
            when(pruningService.updateSettings(eq(false), eq(false), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), eq("brasatech")))
                    .thenThrow(new LocalizedRejection("workspace.pruning.error.live_locked", "locked"));

            mockMvc.perform(post("/owner/platform/sandbox-pruning/settings")
                            .locale(Locale.forLanguageTag("es"))
                            .session(ownerSession("brasatech"))
                            .with(csrf())
                            .param("dryRun", "false")
                            .param("idleWarnDays", "26")
                            .param("idleHideDays", "33")
                            .param("promoteWarn1Days", "45")
                            .param("promoteWarn2Days", "55")
                            .param("promoteDeadlineDays", "60")
                            .param("promoteHideGraceDays", "7")
                            .param("undoGraceDays", "7")
                            .param("liveIdleDays", "30")
                            .param("archiveRetentionMonths", "12"))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/platform/sandbox-pruning"))
                    .andExpect(flash().attribute("error", "El modo activo está bloqueado (requiere nueva versión de los términos)."));

            when(pruningService.updateSettings(eq(false), eq(true), eq(26), eq(33), eq(45), eq(55), eq(60), eq(7), eq(7), eq(30), eq(12), eq("brasatech")))
                    .thenReturn(new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", Instant.now()));

            mockMvc.perform(post("/owner/platform/sandbox-pruning/settings")
                            .session(ownerSession("brasatech"))
                            .with(csrf())
                            .param("dryRun", "false")
                            .param("confirmLive", "true")
                            .param("idleWarnDays", "26")
                            .param("idleHideDays", "33")
                            .param("promoteWarn1Days", "45")
                            .param("promoteWarn2Days", "55")
                            .param("promoteDeadlineDays", "60")
                            .param("promoteHideGraceDays", "7")
                            .param("undoGraceDays", "7")
                            .param("liveIdleDays", "30")
                            .param("archiveRetentionMonths", "12"))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/platform/sandbox-pruning"))
                    .andExpect(flash().attributeExists("notice"));

            when(pruningService.updateSettings(any(), anyBoolean(), eq(35), eq(33), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), eq("brasatech")))
                    .thenThrow(new LocalizedRejection("workspace.pruning.error.idle_order", "raw text"));

            mockMvc.perform(post("/owner/platform/sandbox-pruning/settings")
                            .locale(Locale.forLanguageTag("es"))
                            .session(ownerSession("brasatech"))
                            .with(csrf())
                            .param("idleWarnDays", "35")
                            .param("idleHideDays", "33")
                            .param("promoteWarn1Days", "45")
                            .param("promoteWarn2Days", "55")
                            .param("promoteDeadlineDays", "60")
                            .param("promoteHideGraceDays", "7")
                            .param("undoGraceDays", "7"))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(flash().attribute("error", "Los días del aviso de inactividad deben ser menores que los de ocultación por inactividad."));
        }
    }

    @Nested
    @WebMvcTest(controllers = PlatformSandboxPruningController.class)
    @ContextConfiguration(classes = {TestConfig.class, PlatformSandboxPruningController.class,
            EnvironmentAdvice.class, PlatformOfferAdvice.class, BadRequestAdvice.class, SecurityConfig.class,
            TenantRoutingResolver.class, WebConfig.class, PlatformEnvironment.class, PlatformAdmins.class})
    @TestPropertySource(properties = {
            "fastbite.environment=production",
            "fastbite.platform.admins=brasatech",
            "spring.messages.basename=i18n/messages"
    })
    class InStandaloneProduction {

        @Autowired
        private MockMvc mockMvc;

        @MockitoBean
        private SandboxPruningService pruningService;

        @MockitoBean
        private TenantLocationService locations;

        @MockitoBean
        private SubscriptionService subscriptions;

        @Test
        void productionHasNoPruningPageEvenForPlatformAdmin() throws Exception {
            mockMvc.perform(get("/owner/platform/sandbox-pruning").session(ownerSession("brasatech")))
                    .andExpect(status().isNotFound());
            mockMvc.perform(post("/owner/platform/sandbox-pruning/settings")
                            .session(ownerSession("brasatech"))
                            .with(csrf())
                            .param("idleWarnDays", "26")
                            .param("idleHideDays", "33")
                            .param("promoteWarn1Days", "45")
                            .param("promoteWarn2Days", "55")
                            .param("promoteDeadlineDays", "60")
                            .param("promoteHideGraceDays", "7")
                            .param("undoGraceDays", "7"))
                    .andExpect(status().isNotFound());
        }
    }
}

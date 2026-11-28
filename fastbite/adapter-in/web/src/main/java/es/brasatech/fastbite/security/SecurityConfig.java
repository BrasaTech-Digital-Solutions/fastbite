package es.brasatech.fastbite.security;

import es.brasatech.fastbite.application.office.OwnerEmailService;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.tenant.PendingSignupService;
import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.config.TenantRoutingResolver;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.MessageSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.authentication.AccountStatusUserDetailsChecker;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.SavedRequestAwareAuthenticationSuccessHandler;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationFailureHandler;
import org.springframework.security.web.authentication.logout.LogoutSuccessHandler;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.security.web.savedrequest.RequestCache;
import org.springframework.security.web.savedrequest.SavedRequest;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, TenantLocationService tenantLocationService,
            ObjectProvider<TenantRoutingResolver> routingResolver,
            SessionCookie sessionCookie, Environment configuration, ObjectProvider<OwnerEmailService> ownerEmail,
            ObjectProvider<UserDetailsServiceImpl> users, PasswordEncoder encoder,
            ObjectProvider<PendingSignupService> pendingSignup,
            ObjectProvider<SandboxPruningService> sandboxPruning,
            ObjectProvider<PlatformAdmins> platformAdmins,
            MessageSource messages) throws Exception {
        var userDetails = users.getIfAvailable();
        if (userDetails != null) {
            var provider = new DaoAuthenticationProvider(userDetails);
            provider.setPasswordEncoder(encoder);
            provider.setPreAuthenticationChecks(user -> { });
            provider.setPostAuthenticationChecks(new AccountStatusUserDetailsChecker());
            http.authenticationProvider(provider);
        }
        var emailService = ownerEmail.getIfAvailable();
        http
                .authorizeHttpRequests(auth -> auth
                        // Public areas
                        .requestMatchers("/", "/menu/**", "/allergens", "/verifactu/declaracion-responsable", "/verifactu/declaracion-responsable/*.pdf", "/api/calculate-cart", "/api/calculate-confirmation", "/api/toast",
                                "/ticket/**", "/api/guest-ticket", "/api/create-order", "/api/order-status", "/api/order-status/live", "/order-confirmation/**", "/select-payment", "/signup", "/signup/**", "/verify-email", "/api/webhooks/stripe", "/api/stripe/**",
                                // Calls from the other environment, signed with the shared secret (LinkController)
                                "/internal/link/**",
                                // Scheduled background jobs triggered with X-FastBite-Jobs-Secret (InternalJobsController)
                                "/internal/jobs/run", "/internal/jobs/unsubscribe-token",
                                // Production's single-use sign-in links into the sandbox (SandboxEntryController)
                                "/link/enter",
                                // Legal pages, and each restaurant's privacy notice for its guests (LegalController)
                                "/legal/**", "/privacy", "/*/privacy", "/privacy/pdf", "/*/privacy/pdf",
                                // VERI*FACTU Digital Sign webhook (HMAC-SHA256 verified in DigitalSignWebhookController)
                                "/api/webhooks/digital-sign").permitAll()
                        .requestMatchers("/*/menu/**", "/*/allergens", "/*/api/calculate-cart", "/*/api/calculate-confirmation", "/*/api/toast",
                                "/*/ticket/**", "/*/api/guest-ticket", "/*/api/create-order", "/*/api/order-status", "/*/api/order-status/live", "/*/order-confirmation/**", "/*/select-payment", "/*/api/stripe/**").permitAll()
                        .requestMatchers("/css/**", "/js/**", "/images/**", "/webjars/**", "/user-images/**").permitAll()
                        .requestMatchers("/login", "/error", "/*/login", "/set-password", "/forgot-password", "/reset-password").permitAll()

                        // Platform-admin pages answer 404 to non-admins and anonymous users so their existence stays private
                        .requestMatchers("/owner/platform/**").permitAll()

                        // Owner Console access (strictly Tenant Owners)
                        .requestMatchers("/owner/**").hasRole("OWNER")

                        // Dashboard access (all staff roles + Owner)
                        .requestMatchers("/dashboard", "/dashboard/**", "/counter/**", "/api/order", "/api/order/**", "/api/orders/**", "/api/counter/**",
                                "/*/dashboard", "/*/dashboard/**", "/*/counter/**", "/*/api/order", "/*/api/order/**", "/*/api/orders/**", "/*/api/counter/**")
                        .hasAnyRole("ADMIN", "MANAGER", "CASHIER", "COOK", "WAITER", "OWNER")

                        // Maintenance access (strictly Admin or Owner)
                        .requestMatchers("/*/api/backoffice/maintenance/**").hasAnyRole("ADMIN", "OWNER")

                        // BackOffice access (admin and manager only)
                        .requestMatchers("/backoffice/**", "/api/backoffice/**", "/api/backoffice/orders/reassign-table",
                                "/*/backoffice/**", "/*/api/backoffice/**").hasAnyRole("ADMIN", "MANAGER")

                        // Everything else requires authentication
                        .anyRequest().authenticated())
                // Roles only count inside the restaurant they belong to; see TenantAccessFilter.
                .addFilterBefore(new TenantAccessFilter(tenantLocationService, routingResolver.getIfAvailable(), sandboxPruning.getIfAvailable(), platformAdmins.getIfAvailable()), AnonymousAuthenticationFilter.class)
                .formLogin(form -> form
                        .loginPage("/login")
                        .successHandler(new TenantAuthenticationSuccessHandler(sandboxPruning.getIfAvailable(), platformAdmins.getIfAvailable()))
                        .failureHandler(new TenantAuthenticationFailureHandler(pendingSignup.getIfAvailable(), encoder))
                        .permitAll())
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(new TenantAuthenticationEntryPoint()))
                .logout(logout -> logout
                        .logoutRequestMatcher(SecurityConfig::isLogoutRequest)
                        .logoutSuccessHandler(new TenantLogoutSuccessHandler(afterSignOut(configuration)))
                        .deleteCookies(sessionCookie.name())
                        .invalidateHttpSession(true)
                        .permitAll())
                .csrf(csrf -> csrf
                        .ignoringRequestMatchers("/api/webhooks/stripe", "/internal/link/**", "/internal/jobs/run", "/legal/unsubscribe")
                        // VERI*FACTU Digital Sign webhook
                        .ignoringRequestMatchers("/api/webhooks/digital-sign")
                )
                .headers(headers -> headers
                        .frameOptions(frameOptions -> frameOptions.sameOrigin())
                );

        if (emailService != null) http.addFilterAfter(new OwnerVerificationFilter(emailService,
                new PlatformEnvironment(configuration.getProperty("fastbite.environment", "sandbox")), messages), TenantAccessFilter.class);
        return http.build();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /**
     * Prefix for links inside the request's tenant: "" on a tenant host, "/{tenantId}" for path-based
     * tenants, or null outside any tenant. Set by {@link es.brasatech.fastbite.config.TenantContextFilter}.
     */
    private static String tenantUrlPrefix(HttpServletRequest request) {
        return (String) request.getAttribute(TenantRoutingResolver.TENANT_URL_PREFIX);
    }

    /** POST to /logout or /{tenantId}/logout. */
    private static boolean isLogoutRequest(HttpServletRequest request) {
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            return false;
        }
        String path = request.getRequestURI().substring(request.getContextPath().length());
        String first = TenantRoutingResolver.firstSegment(path);
        return path.equals("/logout") || (TenantRoutingResolver.isTenantSegment(first) && path.equals("/" + first + "/logout"));
    }

    private static class TenantAuthenticationEntryPoint implements AuthenticationEntryPoint {
        @Override
        public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException authException) throws IOException {
            String prefix = tenantUrlPrefix(request);
            response.sendRedirect(request.getContextPath() + (prefix != null ? prefix : "") + "/login");
        }
    }

    static class TenantAuthenticationSuccessHandler extends SavedRequestAwareAuthenticationSuccessHandler {
        private final SandboxPruningService sandboxPruning;
        private final PlatformAdmins platformAdmins;

        TenantAuthenticationSuccessHandler(SandboxPruningService sandboxPruning, PlatformAdmins platformAdmins) {
            this.sandboxPruning = sandboxPruning;
            this.platformAdmins = platformAdmins;
        }

        @Override
        public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response, Authentication authentication) throws IOException, ServletException {
            String prefix = tenantUrlPrefix(request);
            boolean owner = authentication.getAuthorities().stream().anyMatch(a -> "ROLE_OWNER".equals(a.getAuthority()));
            boolean isPlatformAdmin = platformAdmins != null && platformAdmins.isAdmin(authentication.getName());
            if (sandboxPruning != null && !isPlatformAdmin) {
                if (authentication.getPrincipal() instanceof TenantUser tu && tu.getHomeTenantId() != null && !tu.getHomeTenantId().isBlank()) {
                    sandboxPruning.recordTenantLogin(tu.getHomeTenantId());
                } else if (owner) {
                    sandboxPruning.recordOwnerLogin(authentication.getName());
                } else if (prefix != null && prefix.length() > 1) {
                    sandboxPruning.recordTenantLogin(prefix.substring(1));
                }
            }

            if ("".equals(prefix)) {
                setDefaultTargetUrl("/menu");
            } else if (owner) {
                setDefaultTargetUrl("/owner/console");
            } else if (prefix != null) {
                setDefaultTargetUrl(prefix + "/menu");
            } else {
                setDefaultTargetUrl("/");
            }

            // Keep devtools or background JSON requests from becoming the post-login redirect target
            RequestCache requestCache = new HttpSessionRequestCache();
            SavedRequest savedRequest = requestCache.getRequest(request, response);
            if (savedRequest != null) {
                String redirectUrl = savedRequest.getRedirectUrl();
                String target = localSavedTarget(redirectUrl);
                if (target == null || target.contains("com.chrome.devtools") || target.contains("/appspecific/") || target.endsWith(".json") || target.contains("/favicon.ico")) {
                    requestCache.removeRequest(request, response);
                } else {
                    clearAuthenticationAttributes(request);
                    getRedirectStrategy().sendRedirect(request, response, target);
                    return;
                }
            }

            super.onAuthenticationSuccess(request, response, authentication);
        }

        /** Keep the saved path and query, never the host supplied by a proxy or client. */
        private static String localSavedTarget(String url) {
            try {
                URI uri = new URI(url);
                String path = uri.getRawPath();
                if (!uri.isAbsolute() || uri.getHost() == null || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                        || path == null || !path.startsWith("/") || path.startsWith("//") || path.indexOf('\\') >= 0
                        || path.toLowerCase(java.util.Locale.ROOT).contains("%5c")) return null;
                return path + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
            } catch (URISyntaxException | IllegalArgumentException invalid) {
                return null;
            }
        }
    }

    /**
     * Where someone lands after signing out outside a restaurant: the signup page, or production for a
     * linked sandbox, which owners only enter from there. Read straight from the configuration, so
     * every web slice that imports this class has it.
     */
    private static String afterSignOut(Environment configuration) {
        boolean sandbox = !"production".equalsIgnoreCase(configuration.getProperty("fastbite.environment", "sandbox").strip());
        String partner = configuration.getProperty("fastbite.link.url", "").strip();
        return sandbox && !partner.isEmpty() ? partner : "/signup";
    }

    private record TenantLogoutSuccessHandler(String platformTarget) implements LogoutSuccessHandler {
        @Override
        public void onLogoutSuccess(HttpServletRequest request, HttpServletResponse response, Authentication authentication) throws IOException {
            String prefix = tenantUrlPrefix(request);
            response.sendRedirect(prefix != null ? request.getContextPath() + prefix + "/menu"
                    : platformTarget.startsWith("/") ? request.getContextPath() + platformTarget : platformTarget);
        }
    }

    private static class TenantAuthenticationFailureHandler extends SimpleUrlAuthenticationFailureHandler {
        private final PendingSignupService pending;
        private final PasswordEncoder encoder;
        TenantAuthenticationFailureHandler(PendingSignupService pending, PasswordEncoder encoder) {
            this.pending = pending; this.encoder = encoder;
        }
        @Override
        public void onAuthenticationFailure(HttpServletRequest request, HttpServletResponse response, AuthenticationException exception) throws IOException, ServletException {
            var session = request.getSession(false);
            if (pending != null && session != null && Boolean.TRUE.equals(session.getAttribute("pendingSignupReal"))
                    && session.getAttribute("pendingSignupId") instanceof String id) {
                var signup = pending.forBrowser(id);
                String username = request.getParameter("username"), password = request.getParameter("password");
                if (signup.isPresent() && password != null && username != null
                        && (username.equals(signup.get().signup().username()) || username.equalsIgnoreCase(signup.get().signup().email()))
                        && encoder.matches(password, signup.get().signup().passwordHash())) {
                    getRedirectStrategy().sendRedirect(request, response, "/signup/check-email"); return;
                }
            }
            String prefix = tenantUrlPrefix(request);
            if (prefix != null) {
                saveException(request, exception);
                getRedirectStrategy().sendRedirect(request, response, prefix + "/login?error");
            } else {
                setDefaultFailureUrl("/login?error");
                super.onAuthenticationFailure(request, response, exception);
            }
        }
    }

    /** Read straight from the configuration, so every web slice that imports this class has it. */
    @Bean
    public SessionCookie sessionCookie(Environment configuration) {
        return new SessionCookie(new PlatformEnvironment(configuration.getProperty("fastbite.environment", "sandbox")),
                configuration.getProperty("fastbite.session.cookie-name", ""),
                configuration.getProperty("fastbite.session.cookie-domain", ""));
    }

    /** One sign-in for the platform and its restaurant subdomains; see {@link SessionCookie}. */
    @Bean
    public CookieSerializer cookieSerializer(SessionCookie sessionCookie) {
        DefaultCookieSerializer serializer = new DefaultCookieSerializer();
        serializer.setCookieName(sessionCookie.name());
        sessionCookie.domainPattern().ifPresent(serializer::setDomainNamePattern);
        return serializer;
    }
}

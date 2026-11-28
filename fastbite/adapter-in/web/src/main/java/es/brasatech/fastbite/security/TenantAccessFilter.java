package es.brasatech.fastbite.security;

import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.config.TenantContextFilter;
import es.brasatech.fastbite.config.TenantRoutingResolver;
import es.brasatech.fastbite.domain.tenant.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * Scopes the signed-in user to the restaurant the request is for:
 * <ul>
 *   <li>Staff accounts keep their roles only inside their own restaurant.</li>
 *   <li>Platform (owner) accounts get ADMIN inside the restaurants they own and only OWNER elsewhere.</li>
 *   <li>Anyone else is treated as anonymous for this request.</li>
 * </ul>
 * Only the current request is affected; the authentication stored in the session is never modified.
 */
public class TenantAccessFilter extends OncePerRequestFilter {

    private static final String ROLE_OWNER = "ROLE_OWNER";
    private static final String ROLE_ADMIN = "ROLE_ADMIN";

    private final TenantLocationService tenantLocationService;
    private final TenantRoutingResolver routingResolver;
    private final SandboxPruningService sandboxPruning;
    private final PlatformAdmins platformAdmins;

    public TenantAccessFilter(TenantLocationService tenantLocationService) {
        this(tenantLocationService, null, null, null);
    }

    public TenantAccessFilter(TenantLocationService tenantLocationService, TenantRoutingResolver routingResolver) {
        this(tenantLocationService, routingResolver, null, null);
    }

    public TenantAccessFilter(TenantLocationService tenantLocationService, TenantRoutingResolver routingResolver,
            SandboxPruningService sandboxPruning) {
        this(tenantLocationService, routingResolver, sandboxPruning, null);
    }

    public TenantAccessFilter(TenantLocationService tenantLocationService, TenantRoutingResolver routingResolver,
            SandboxPruningService sandboxPruning, PlatformAdmins platformAdmins) {
        this.tenantLocationService = tenantLocationService;
        this.routingResolver = routingResolver;
        this.sandboxPruning = sandboxPruning;
        this.platformAdmins = platformAdmins;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String currentTenant = TenantContext.getCurrentTenant();
        String path = request.getRequestURI().substring(request.getContextPath().length());
        boolean exemptPath = path.equals("/error") || path.equals("/login") || path.equals("/logout")
                || path.startsWith("/css/") || path.startsWith("/js/") || path.startsWith("/images/");

        // Never allow any route (owner, staff, or anonymous guest /{tenant}/...) to hit a dropped sleeping sandbox schema.
        // Decision (J57): anonymous guest hits do NOT wake the sandbox and do NOT reset idle time; they receive a 404 sleeping page.
        boolean isTenantLoginPath = currentTenant != null && path.equals("/" + currentTenant + "/login");
        if (!exemptPath && !isTenantLoginPath && currentTenant != null
                && sandboxPruning != null && sandboxPruning.isSleeping(currentTenant)) {
            Authentication existingAuth = SecurityContextHolder.getContext().getAuthentication();
            boolean authenticated = existingAuth != null && existingAuth.isAuthenticated()
                    && !(existingAuth instanceof AnonymousAuthenticationToken);
            boolean isOwnerOfTenant = authenticated
                    && existingAuth.getPrincipal() instanceof TenantUser u && u.isPlatformAccount()
                    && tenantLocationService.isOwnerOf(u.getUsername(), currentTenant);
            boolean isStaffOfTenant = authenticated
                    && existingAuth.getPrincipal() instanceof TenantUser u && !u.isPlatformAccount()
                    && u.belongsTo(currentTenant);

            if (isOwnerOfTenant && !TenantContextFilter.isApiOrJsonRequest(request)) {
                response.sendRedirect(request.getContextPath() + "/owner/console?location=" + currentTenant);
                return;
            }
            if (!isOwnerOfTenant && !isStaffOfTenant) {
                writeSleepingGuestNotFound(request, response);
                return;
            }
            String prevTenant = TenantContext.getCurrentTenant();
            TenantContext.clear();
            SandboxPruningService.WakeResult wake;
            try {
                wake = sandboxPruning.ensureAwake(currentTenant, null);
            } finally {
                if (prevTenant != null) {
                    TenantContext.setCurrentTenant(prevTenant);
                }
            }
            if (wake == SandboxPruningService.WakeResult.IN_PROGRESS
                    || wake == SandboxPruningService.WakeResult.FAILED) {
                writeWakingResponse(request, response);
                return;
            }
        }

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken)) {
            if (!exemptPath && authentication.getPrincipal() instanceof TenantUser user && !user.isPlatformAccount()) {
                String homeTenant = user.getHomeTenantId();
                boolean active = homeTenant != null && (routingResolver != null
                        ? routingResolver.exists(homeTenant)
                        : tenantLocationService.getLocation(homeTenant)
                                .filter(loc -> !loc.isClosed() && !loc.isPendingDelete()).isPresent()
                          && !tenantLocationService.isClosed(homeTenant));
                if (!active) {
                    HttpSession session = request.getSession(false);
                    if (session != null) {
                        session.invalidate();
                    }
                    SecurityContextHolder.clearContext();
                    if (TenantContextFilter.isApiOrJsonRequest(request)) {
                        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                        response.setContentType("application/json;charset=UTF-8");
                        response.getWriter().write("{\"error\":\"session_invalidated\"}");
                    } else {
                        response.sendRedirect(request.getContextPath() + "/login");
                    }
                    return;
                }
            }
            Authentication scoped = scope(authentication, TenantContext.getCurrentTenant());
            if (scoped != authentication) {
                // A fresh context, so the one stored in the session stays untouched.
                // A null authentication is filled in as anonymous by AnonymousAuthenticationFilter.
                SecurityContext context = SecurityContextHolder.createEmptyContext();
                context.setAuthentication(scoped);
                SecurityContextHolder.setContext(context);
            }
            boolean isPlatformAdmin = platformAdmins != null && platformAdmins.isAdmin(authentication.getName());
            if (!exemptPath && sandboxPruning != null && scoped != null && !isPlatformAdmin) {
                if (authentication.getPrincipal() instanceof TenantUser user && !user.isPlatformAccount()
                        && user.getHomeTenantId() != null) {
                    sandboxPruning.recordActivityThrottled(user.getHomeTenantId());
                } else if (TenantContext.getCurrentTenant() != null) {
                    sandboxPruning.recordActivityThrottled(TenantContext.getCurrentTenant());
                }
            }
        }
        try {
            chain.doFilter(request, response);
        } catch (ServletException | RuntimeException ex) {
            if (!exemptPath && currentTenant != null && sandboxPruning != null
                    && !response.isCommitted() && isMissingSchemaException(ex)) {
                boolean sleepingNow = checkSleepingFresh(currentTenant);
                if (sleepingNow) {
                    writeWakingResponse(request, response);
                    return;
                }
            }
            throw ex;
        }
    }

    private boolean checkSleepingFresh(String tenantId) {
        String prevTenant = TenantContext.getCurrentTenant();
        TenantContext.clear();
        try {
            return sandboxPruning.isSleepingFresh(tenantId);
        } catch (RuntimeException ignored) {
            return false;
        } finally {
            if (prevTenant != null) {
                TenantContext.setCurrentTenant(prevTenant);
            }
        }
    }

    static boolean isMissingSchemaException(Throwable throwable) {
        Throwable cursor = throwable;
        int depth = 0;
        while (cursor != null && depth++ < 25) {
            if (cursor instanceof SQLException sqlEx) {
                String state = sqlEx.getSQLState();
                if ("3F000".equals(state) || "42P01".equals(state)
                        || "90079".equals(state) || "42102".equals(state)) {
                    return true;
                }
            }
            String message = cursor.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(Locale.ROOT);
                if ((lower.contains("schema") && (lower.contains("does not exist") || lower.contains("not found")))
                        || (lower.contains("relation") && lower.contains("does not exist"))) {
                    return true;
                }
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static void writeWakingResponse(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setHeader("Retry-After", "5");
        String msg = wakingMessage(request);
        if (TenantContextFilter.isApiOrJsonRequest(request)) {
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"status\":\"waking\",\"message\":\"" + msg + "\"}");
        } else {
            response.setContentType("text/html;charset=UTF-8");
            response.getWriter().write("<!DOCTYPE html><html><head><meta charset=\"UTF-8\"><title>"
                    + msg + "</title></head><body><h1>" + msg + "</h1></body></html>");
        }
    }

    Authentication scope(Authentication authentication, String tenantId) {
        if (!(authentication.getPrincipal() instanceof TenantUser user)) {
            return null; // signed in before logins were tenant-scoped
        }
        if (tenantId == null) {
            return user.isPlatformAccount() ? withAuthorities(authentication, this::isNotStaffRole, null) : null;
        }
        if (user.belongsTo(tenantId)) {
            return withAuthorities(authentication, a -> !ROLE_OWNER.equals(a.getAuthority()), null);
        }
        if (user.isPlatformAccount() && tenantLocationService.isOwnerOf(user.getUsername(), tenantId)) {
            return withAuthorities(authentication, a -> true, ROLE_ADMIN);
        }
        return null;
    }

    private boolean isNotStaffRole(GrantedAuthority authority) {
        String name = authority.getAuthority();
        return name == null || !name.startsWith("ROLE_") || ROLE_OWNER.equals(name);
    }

    private static Authentication withAuthorities(Authentication authentication, Predicate<GrantedAuthority> keep,
                                                  String extraRole) {
        List<GrantedAuthority> authorities = new ArrayList<>();
        authentication.getAuthorities().stream().filter(keep).forEach(authorities::add);
        if (extraRole != null && authorities.stream().noneMatch(a -> extraRole.equals(a.getAuthority()))) {
            authorities.add(new SimpleGrantedAuthority(extraRole));
        }
        if (authorities.size() == authentication.getAuthorities().size()
                && authorities.containsAll(authentication.getAuthorities())) {
            return authentication;
        }
        UsernamePasswordAuthenticationToken scoped =
                UsernamePasswordAuthenticationToken.authenticated(authentication.getPrincipal(), null, authorities);
        scoped.setDetails(authentication.getDetails());
        return scoped;
    }

    private static void writeSleepingGuestNotFound(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_NOT_FOUND);
        String msg = sleepingGuestMessage(request);
        if (TenantContextFilter.isApiOrJsonRequest(request)) {
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"status\":\"sleeping\",\"message\":\"" + msg + "\"}");
        } else {
            response.setContentType("text/html;charset=UTF-8");
            response.getWriter().write("<!DOCTYPE html><html><head><meta charset=\"UTF-8\"><title>"
                    + msg + "</title></head><body><h1>" + msg + "</h1></body></html>");
        }
    }

    private static String sleepingGuestMessage(HttpServletRequest request) {
        String lang = preferredLanguage(request);
        if ("es".equals(lang)) {
            return "Este sandbox está en reposo";
        }
        if ("pt".equals(lang)) {
            return "Este sandbox está em repouso";
        }
        return "This sandbox is sleeping";
    }

    private static String wakingMessage(HttpServletRequest request) {
        String lang = preferredLanguage(request);
        if ("es".equals(lang)) {
            return "Restaurando tu sandbox, recarga en unos segundos";
        }
        if ("pt".equals(lang)) {
            return "A restaurar o seu sandbox, recarregue dentro de alguns segundos";
        }
        return "Restoring your sandbox, please reload in a few seconds";
    }

    private static String preferredLanguage(HttpServletRequest request) {
        if (request == null || request.getLocale() == null) {
            return "en";
        }
        String lang = request.getLocale().getLanguage();
        return lang == null ? "en" : lang.toLowerCase(Locale.ROOT);
    }
}

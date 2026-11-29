package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import org.springframework.ui.Model;

import java.util.List;

/**
 * Shared pagination and navigation-shell helper for all {@code /owner/platform/**} controllers.
 */
public final class AdminConsoleSupport {

    public static final int PAGE_SIZE = 25;

    public record PageSlice<T>(
            List<T> items,
            int page,
            int totalPages,
            int totalItems,
            boolean hasPrev,
            boolean hasNext) {
    }

    private AdminConsoleSupport() {
    }

    public static <T> PageSlice<T> ofPage(List<T> pageItems, int totalItems, Integer pageParam) {
        int total = Math.max(0, totalItems);
        int totalPages = Math.max(1, (total + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = pageParam == null ? 1 : Math.max(1, Math.min(pageParam, totalPages));
        return new PageSlice<>(
                pageItems == null ? List.of() : pageItems,
                page,
                totalPages,
                total,
                page > 1,
                page < totalPages);
    }

    public static <T> PageSlice<T> paginate(List<T> all, Integer pageParam) {
        List<T> safe = all == null ? List.of() : all;
        int total = safe.size();
        int totalPages = Math.max(1, (total + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = pageParam == null ? 1 : Math.max(1, Math.min(pageParam, totalPages));
        int from = Math.min(total, (page - 1) * PAGE_SIZE);
        int to = Math.min(total, from + PAGE_SIZE);
        return new PageSlice<>(
                safe.subList(from, to),
                page,
                totalPages,
                total,
                page > 1,
                page < totalPages);
    }

    public static void populateShellAttributes(
            Model model,
            String activeNav,
            PlatformEnvironment environment,
            PlatformLink link) {
        boolean isProduction = environment != null && environment.production();
        boolean isSandbox = environment != null && environment.sandbox();
        boolean linkedProduction = link != null && link.linkedProduction();
        boolean linkedSandbox = link != null && link.linkedSandbox();
        model.addAttribute("adminNav", activeNav);
        model.addAttribute("isProduction", isProduction);
        model.addAttribute("isSandbox", isSandbox);
        model.addAttribute("linkedProduction", linkedProduction);
        model.addAttribute("linkedSandbox", linkedSandbox);
    }
}

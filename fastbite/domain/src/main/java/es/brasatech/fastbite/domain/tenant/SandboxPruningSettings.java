package es.brasatech.fastbite.domain.tenant;

import java.time.Instant;

public record SandboxPruningSettings(
        boolean dryRun,
        int idleWarnDays,
        int idleHideDays,
        int promoteWarn1Days,
        int promoteWarn2Days,
        int promoteDeadlineDays,
        int promoteHideGraceDays,
        String updatedBy,
        Instant updatedAt) {

    public static final SandboxPruningSettings DEFAULTS =
            new SandboxPruningSettings(true, 26, 33, 45, 55, 60, 7, null, null);

    public int promoteHideDays() {
        return promoteDeadlineDays + promoteHideGraceDays;
    }
}

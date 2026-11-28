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
        int undoGraceDays,
        int liveIdleDays,
        int archiveRetentionMonths,
        String updatedBy,
        Instant updatedAt) {

    public static final SandboxPruningSettings DEFAULTS =
            new SandboxPruningSettings(true, 26, 33, 45, 55, 60, 7, 7, 30, 12, null, null);

    public SandboxPruningSettings(
            boolean dryRun,
            int idleWarnDays,
            int idleHideDays,
            int promoteWarn1Days,
            int promoteWarn2Days,
            int promoteDeadlineDays,
            int promoteHideGraceDays,
            int undoGraceDays,
            String updatedBy,
            Instant updatedAt) {
        this(dryRun, idleWarnDays, idleHideDays, promoteWarn1Days, promoteWarn2Days,
                promoteDeadlineDays, promoteHideGraceDays, undoGraceDays, 30, 12, updatedBy, updatedAt);
    }

    public SandboxPruningSettings(
            boolean dryRun,
            int idleWarnDays,
            int idleHideDays,
            int promoteWarn1Days,
            int promoteWarn2Days,
            int promoteDeadlineDays,
            int promoteHideGraceDays,
            String updatedBy,
            Instant updatedAt) {
        this(dryRun, idleWarnDays, idleHideDays, promoteWarn1Days, promoteWarn2Days,
                promoteDeadlineDays, promoteHideGraceDays, 7, 30, 12, updatedBy, updatedAt);
    }

    public int promoteHideDays() {
        return promoteDeadlineDays + promoteHideGraceDays;
    }
}

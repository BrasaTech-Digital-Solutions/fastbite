package es.brasatech.fastbite.domain.tenant;

public enum SandboxPruningStage {
    ACTIVE,
    IDLE_WARNING,
    IDLE_HIDE_DUE,
    PROMOTE_REMINDER_1,
    PROMOTE_REMINDER_2,
    PROMOTE_DEADLINE,
    PROMOTE_HIDE_DUE,
    HIDDEN,
    PROMOTED,
    EXEMPT,
    SKIPPED_UNREACHABLE
}

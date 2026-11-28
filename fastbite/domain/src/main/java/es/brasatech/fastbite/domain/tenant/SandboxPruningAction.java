package es.brasatech.fastbite.domain.tenant;

public enum SandboxPruningAction {
    NONE,
    SEND_IDLE_WARNING,
    HIDE_IDLE,
    SEND_PROMOTE_REMINDER_1,
    SEND_PROMOTE_REMINDER_2,
    SEND_PROMOTE_DEADLINE,
    HIDE_UNPROMOTED,
    DROP_LIVE_IDLE,
    ARCHIVE_LIVE_IDLE,
    EXPIRE_ARCHIVE
}

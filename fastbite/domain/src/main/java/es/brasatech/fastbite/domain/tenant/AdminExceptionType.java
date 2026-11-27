package es.brasatech.fastbite.domain.tenant;

public enum AdminExceptionType {
    LEGAL_HOLD,
    PRUNING_EXEMPT,
    UNDO_WINDOW_DAYS,
    NAME_HOLD_DAYS,
    NIF_TRIAL_RESET,
    NIF_TRIAL_GRANT_DAYS,
    ADMIN_DELETE_ON_BEHALF;

    public boolean isAuditOnly() {
        return this == NIF_TRIAL_RESET
                || this == NIF_TRIAL_GRANT_DAYS
                || this == ADMIN_DELETE_ON_BEHALF;
    }
}

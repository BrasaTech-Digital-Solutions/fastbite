package es.brasatech.fastbite.application.mail;

public interface OwnerSetupMailPort {
    void sendSetupLink(String email, String username, String link);
    default void sendSetupLink(String email, String username, String link, String language) {
        sendSetupLink(email, username, link);
    }
    void sendSignupVerification(String email, String username, String link, String language);
    void sendOwnerVerification(String email, String username, String link, String language);
    void sendOwnerEmailNotice(String email, String language);
    void sendPasswordReset(String email, String username, String link, String language);
    void sendSignupNotice(String email, String language);
    default void sendVerifactuOnHold(String email, String tenantId, String link, String language) {
    }
    default void sendVerifactuOnHold(String email, String tenantId, String link, String language, String holdReason) {
        sendVerifactuOnHold(email, tenantId, link, language);
    }
    default void sendVerifactuOpened(String email, String tenantId, String link, String language) {
        sendVerifactuOpenedWithTrial(email, tenantId, link, language);
    }
    default void sendVerifactuOpenedWithTrial(String email, String tenantId, String link, String language) {
    }
    default void sendVerifactuOpenedWithoutTrial(String email, String tenantId, String link, String language) {
    }
    default void sendVerifactuReopened(String email, String tenantId, String link, String language) {
    }
    default void sendSandboxPruningNotice(String email, String tenantId, String purpose, String downloadLink, String language) {
    }
    default void sendSandboxPruningNotice(String email, String tenantId, String purpose, String downloadLink, String payload, String language) {
        sendSandboxPruningNotice(email, tenantId, purpose, downloadLink, language);
    }
    /**
     * Free-trial reminder ({@code TRIAL_REMINDER_7D} or {@code TRIAL_REMINDER_1D}) for a production location.
     * {@code payload} carries {@code days=<n>;date=<dd/MM/yyyy>}.
     */
    default void sendTrialReminder(String email, String tenantId, String purpose, String billingLink, String payload, String language) {
    }
    /**
     * One of Brasatech's own invoices for the location's subscription (J52), with its PDF attached.
     * A service email: sent whatever the owner's marketing choice.
     */
    default void sendBrasatechInvoice(String email, es.brasatech.fastbite.application.billing.BrasatechInvoiceDocuments.Document invoice,
            String billingLink, String language) {
    }
}

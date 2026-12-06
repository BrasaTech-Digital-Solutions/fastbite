package es.brasatech.fastbite.domain.tenant;

import java.util.Locale;
import java.util.Optional;

/**
 * Stripe API mode derived from the configured secret key prefix ({@code sk_test_}/{@code rk_test_}
 * vs {@code sk_live_}/{@code rk_live_}). Never logs or retains the key itself.
 */
public enum StripeMode {
    TEST,
    LIVE;

    /**
     * Determines the mode from a Stripe secret or restricted key prefix.
     * Returns empty when the key is null, blank, or does not have a recognised Stripe prefix.
     */
    public static Optional<StripeMode> fromSecretKey(String secretKey) {
        if (secretKey == null) {
            return Optional.empty();
        }
        String trimmed = secretKey.strip();
        if (trimmed.startsWith("sk_test_") || trimmed.startsWith("rk_test_")) {
            return Optional.of(TEST);
        }
        if (trimmed.startsWith("sk_live_") || trimmed.startsWith("rk_live_")) {
            return Optional.of(LIVE);
        }
        return Optional.empty();
    }

    /** Lower-case label suitable for idempotency keys and logs ({@code "test"} / {@code "live"}). */
    public String keyPart() {
        return name().toLowerCase(Locale.ROOT);
    }
}

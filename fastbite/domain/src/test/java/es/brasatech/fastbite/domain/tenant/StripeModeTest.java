package es.brasatech.fastbite.domain.tenant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class StripeModeTest {

    @Test
    void detectsTestAndLiveModesFromSecretAndRestrictedKeyPrefixes() {
        assertThat(StripeMode.fromSecretKey("sk_test_123")).contains(StripeMode.TEST);
        assertThat(StripeMode.fromSecretKey("rk_test_456")).contains(StripeMode.TEST);
        assertThat(StripeMode.fromSecretKey("sk_live_789")).contains(StripeMode.LIVE);
        assertThat(StripeMode.fromSecretKey("rk_live_012")).contains(StripeMode.LIVE);
        assertThat(StripeMode.fromSecretKey("  sk_live_trimmed  ")).contains(StripeMode.LIVE);
        assertThat(StripeMode.TEST.keyPart()).isEqualTo("test");
        assertThat(StripeMode.LIVE.keyPart()).isEqualTo("live");
    }

    @Test
    void returnsEmptyForNullBlankOrUnrecognisedKeys() {
        assertThat(StripeMode.fromSecretKey(null)).isEmpty();
        assertThat(StripeMode.fromSecretKey("")).isEmpty();
        assertThat(StripeMode.fromSecretKey("   ")).isEmpty();
        assertThat(StripeMode.fromSecretKey("pk_live_publishable")).isEmpty();
        assertThat(StripeMode.fromSecretKey("whsec_webhook")).isEmpty();
        assertThat(StripeMode.fromSecretKey("unit-key")).isEmpty();
    }
}

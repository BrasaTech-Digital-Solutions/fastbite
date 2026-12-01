package es.brasatech.fastbite.domain.fiscal;

import es.brasatech.fastbite.domain.exception.LocalizedRejection;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TicketRecipientTest {

    @Test
    void aSpanishCustomerHasNoDocumentTypeAndGoesAsNif() {
        var recipient = new TicketRecipient("b-12345674", "es", "Acme SL", "Calle Real 1", RecipientIdType.PASSPORT)
                .validated();

        assertThat(recipient.spanish()).isTrue();
        assertThat(recipient.idType()).as("a Spanish NIF is never sent as IDOtro").isNull();
        assertThat(recipient.idTypeCode()).isNull();
        assertThat(recipient.taxId()).isEqualTo("B12345674");
    }

    @Test
    void anEuCustomerDefaultsToTheirVatNumber() {
        var recipient = new TicketRecipient("FR12345678901", "fr", "Café de Paris SARL", null).validated();

        assertThat(recipient.idType()).isEqualTo(RecipientIdType.VAT_NUMBER);
        assertThat(recipient.idTypeCode()).isEqualTo("02");
    }

    @Test
    void anEuCustomerMayShowAnotherDocument() {
        var recipient = new TicketRecipient("X1234567", "DE", "Hans Müller", null, RecipientIdType.PASSPORT).validated();

        assertThat(recipient.idTypeCode()).isEqualTo("03");
    }

    @Test
    void aCustomerFromOutsideTheEuMustSayWhichDocumentItIs() {
        var withoutType = new TicketRecipient("123456789", "US", "John Smith", null);

        assertThat(withoutType.idType()).isNull();
        assertThatThrownBy(withoutType::validated)
                .isInstanceOfSatisfying(LocalizedRejection.class,
                        rejection -> assertThat(rejection.key()).isEqualTo("recipient.error.idType"))
                .hasMessage("Choose the type of the customer's identity document");

        var passport = new TicketRecipient("123456789", "US", "John Smith", null, RecipientIdType.PASSPORT).validated();
        assertThat(passport.idTypeCode()).isEqualTo("03");
    }

    @Test
    void everyAeatCodeIsKnownAndNothingElse() {
        assertThat(RecipientIdType.values()).extracting(RecipientIdType::code)
                .containsExactly("02", "03", "04", "05", "06", "07");
        assertThat(RecipientIdType.fromCode(" 07 ")).isEqualTo(RecipientIdType.NOT_REGISTERED);
        assertThat(RecipientIdType.fromCode("")).isNull();
        assertThat(RecipientIdType.fromCode(null)).isNull();
        for (String invalid : new String[]{"01", "08", "2", "XX"}) {
            assertThatThrownBy(() -> RecipientIdType.fromCode(invalid))
                    .isInstanceOfSatisfying(LocalizedRejection.class,
                            rejection -> assertThat(rejection.key()).isEqualTo("recipient.error.idTypeInvalid"));
        }
    }

    @Test
    void aTicketFromBeforeTheTypeWasRecordedKeepsTheCodeItWasSentWith() {
        // Read back from a row without recipient_id_type: what the AEAT request always sent
        assertThat(new TicketRecipient("FR12345678901", "FR", "Café de Paris SARL", null, null).idTypeCode()).isEqualTo("02");
        assertThat(new TicketRecipient("123456789", "US", "John Smith", null, null).idTypeCode()).isEqualTo("04");
    }

    @Test
    void theOtherChecksStillComeFirst() {
        assertThatThrownBy(() -> new TicketRecipient("12", "US", "", null).validated())
                .isInstanceOfSatisfying(LocalizedRejection.class,
                        rejection -> assertThat(rejection.key()).isEqualTo("recipient.error.name"));
        assertThatThrownBy(() -> new TicketRecipient("@@", "US", "John", null, RecipientIdType.PASSPORT).validated())
                .isInstanceOfSatisfying(LocalizedRejection.class,
                        rejection -> assertThat(rejection.key()).isEqualTo("recipient.error.taxIdInvalid"));
    }
}

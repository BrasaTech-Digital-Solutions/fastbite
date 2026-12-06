package es.brasatech.fastbite.domain.fiscal;

import es.brasatech.fastbite.domain.exception.LocalizedRejection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Valid numbers are published examples from python-stdnum's EU VAT test file (tests/test_eu_vat.doctest,
 * https://github.com/arthurdejong/python-stdnum), which collects numbers found in public company records; the
 * algorithms follow the national specifications documented in its modules (stdnum/at/uid.py, stdnum/be/vat.py,
 * ...). The invalid numbers are the same published numbers with only their check digit (or check letter) changed.
 * Formats follow the AEAT "Formato NIF-IVA" table of the EU member states.
 */
class EuVatNumberTest {

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "AT, ATU 142 43 102, ATU14243102",
            "AT, ATU 15159209, ATU15159209",
            "BE, BE 0202.239.951, BE0202239951",
            "BE, BE (0)468.561.072, BE0468561072",
            "DE, DE - 113866163, DE113866163",
            "DE, DE 231969187, DE231969187",
            "DK, DK 10 50 32 80, DK10503280",
            "DK, DK 11 97 56 58, DK11975658",
            "EE, EE 100 931 558, EE100931558",
            "EE, EE 100523487, EE100523487",
            "GR, EL 039868210, EL039868210",
            "GR, EL 044824428, EL044824428",
            "FI, FI 02459042, FI02459042",
            "FI, FI 0982651-1, FI09826511",
            "FR, FR 04409414364, FR04409414364",
            "FR, FR 114 248 728 36, FR11424872836",
            "HR, HR 33392005961, HR33392005961",
            "HU, HU -12509403, HU12509403",
            "HU, HU 10672101, HU10672101",
            "IE, IE 0005306C, IE0005306C",
            "IE, IE 632 3420 C, IE6323420C",
            "IE, IE 8Z49289F, IE8Z49289F",
            "IT, IT - 01404480202, IT01404480202",
            "IT, IT 0 0 6 1 8 2 8 0 4 9 9, IT00618280499",
            "LU, LU 10059929, LU10059929",
            "LU, LU 10590281, LU10590281",
            "MT, MT 1039-6417, MT10396417",
            "MT, MT 1167-9112, MT11679112",
            "NL, NL 001241 643 B01, NL001241643B01",
            "NL, NL 8067.53.742 b01, NL806753742B01",
            "PL, PL 5211355116, PL5211355116",
            "PL, PL 584-030-44-72, PL5840304472",
            "PT, PT 500 019 720, PT500019720",
            "PT, PT 501 507 930, PT501507930",
            "RO, RO 11358544, RO11358544",
            "RO, RO 13837330, RO13837330",
            "SE, SE 202 100-5000 01, SE202100500001",
            "SE, SE 556.383.740.901, SE556383740901",
            "SI, SI 26808498, SI26808498",
            "SI, SI 3609 7152, SI36097152",
            "SK, SK 1078449064, SK1078449064",
            "SK, SK 202 274 96 19, SK2022749619",
    })
    void publishedNumbersPassAndAreWrittenWithTheirCountryPrefix(String country, String written, String expected) {
        assertThat(EuVatNumber.normalised(country, written)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "AT, ATU14243103", "AT, ATU15159200",
            "BE, BE0202239952", "BE, BE0468561073",
            "DE, DE113866164", "DE, DE231969188",
            "DK, DK10503281", "DK, DK11975659",
            "EE, EE100931559", "EE, EE100523488",
            "GR, EL039868211", "GR, EL044824429",
            "FI, FI02459043", "FI, FI09826512",
            "FR, FR05409414364", "FR, FR12424872836", "FR, FR12345678901",
            "HR, HR33392005962",
            "HU, HU12509404", "HU, HU10672102",
            "IE, IE0005306D", "IE, IE6323420D", "IE, IE8Z49289G",
            "IT, IT01404480203", "IT, IT00618280490",
            "LU, LU10059920", "LU, LU10590282",
            "MT, MT10396418", "MT, MT11679113",
            "NL, NL001241644B01", "NL, NL806753743B01",
            "PL, PL5211355117", "PL, PL5840304473",
            "PT, PT500019721", "PT, PT501507931",
            "RO, RO11358545", "RO, RO13837331",
            "SE, SE202100500101", "SE, SE556383740001",
            "SI, SI26808499", "SI, SI36097153",
            "SK, SK1078449065", "SK, SK2022749610",
    })
    void aWrongCheckDigitIsRefusedForTheCashier(String country, String number) {
        assertThatThrownBy(() -> EuVatNumber.normalised(country, number))
                .isInstanceOfSatisfying(LocalizedRejection.class, rejection -> {
                    assertThat(rejection.key()).isEqualTo("recipient.error.vatInvalid");
                    assertThat(rejection.args()).containsExactly(Locale.of("", country));
                })
                .hasMessage("The EU VAT number is not valid for " + country + ". Check it with the customer.");
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "BG, BG 123456789, BG123456789",
            "BG, 1234567890, BG1234567890",
            "CY, CY 12345678X, CY12345678X",
            "CZ, CZ 12345678, CZ12345678",
            "CZ, CZ1234567890, CZ1234567890",
            "LT, LT 123456789, LT123456789",
            "LT, 123456789012, LT123456789012",
            "LV, LV 12345678901, LV12345678901",
            "XI, XI 123 4567 89, XI123456789",
            "XI, XI GD123, XIGD123",
            "FR, FR K7 399859412, FRK7399859412",
    })
    void countriesWithoutAVerifiedCheckDigitAreCheckedForShapeOnly(String country, String written, String expected) {
        assertThat(EuVatNumber.normalised(country, written)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "BG, BG12345678", "CY, CY123456789", "CZ, CZ1234567", "LT, LT1234567890", "LV, LV1234567890",
            "XI, XI1234567", "DE, DE12345678", "AT, AT14243102", "NL, NL001241643", "FR, FRIO409414364",
            "SE, SE202100500002", "BE, BE2202239951", "PT, ES500019720",
    })
    void aNumberOfTheWrongShapeIsRefused(String country, String number) {
        assertThatThrownBy(() -> EuVatNumber.normalised(country, number))
                .isInstanceOfSatisfying(LocalizedRejection.class,
                        rejection -> assertThat(rejection.key()).isEqualTo("recipient.error.vatInvalid"));
    }

    @Test
    void theAeatPrefixIsAddedWhenMissingAndGreeceIsWrittenEl() {
        assertThat(EuVatNumber.normalised("FR", "04 409 414 364")).isEqualTo("FR04409414364");
        assertThat(EuVatNumber.normalised("GR", "039868210")).isEqualTo("EL039868210");
        assertThat(EuVatNumber.normalised("GR", "GR039868210")).isEqualTo("EL039868210");
        assertThat(EuVatNumber.normalised("BE", "202.239.951")).as("old nine-digit Belgian number").isEqualTo("BE0202239951");
        assertThat(EuVatNumber.normalised("NL", "nl001241643b01")).isEqualTo("NL001241643B01");
    }

    @Test
    void onlyEuCountriesAndNorthernIrelandHaveVatNumbers() {
        for (String country : new String[]{"GB", "US", "CH", "ES"}) {
            assertThatThrownBy(() -> EuVatNumber.normalised(country, country + "123456789"))
                    .isInstanceOfSatisfying(LocalizedRejection.class,
                            rejection -> assertThat(rejection.key()).isEqualTo("recipient.error.vatInvalid"));
        }
        assertThat(RecipientIdType.EU_COUNTRIES).allMatch(EuVatNumber::covers);
    }

    @Test
    void theCheckDigitIsVerifiedForTheseCountriesAndOnlyTheShapeForTheRest() {
        assertThat(RecipientIdType.EU_COUNTRIES.stream().filter(EuVatNumber::checksDigit).sorted())
                .containsExactly("AT", "BE", "DE", "DK", "EE", "FI", "FR", "GR", "HR", "HU", "IE", "IT", "LU", "MT",
                        "NL", "PL", "PT", "RO", "SE", "SI", "SK");
        assertThat(RecipientIdType.EU_COUNTRIES.stream().filter(country -> !EuVatNumber.checksDigit(country)).sorted())
                .containsExactly("BG", "CY", "CZ", "LT", "LV", "XI");
    }
}

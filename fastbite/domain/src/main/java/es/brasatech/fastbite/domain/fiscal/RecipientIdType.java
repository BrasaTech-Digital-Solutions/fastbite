package es.brasatech.fastbite.domain.fiscal;

import es.brasatech.fastbite.domain.exception.LocalizedRejection;

import java.util.Locale;
import java.util.Set;

/**
 * How a customer without a Spanish NIF is identified on a full invoice: the AEAT's list L7, sent as
 * {@code IDOtro/IDType} in the VERI*FACTU record. Customers with a Spanish NIF are sent as {@code NIF}
 * and have no type.
 */
public enum RecipientIdType {
    /** NIF-IVA: the VAT number of another EU member state. */
    VAT_NUMBER("02"),
    /** Pasaporte. */
    PASSPORT("03"),
    /** Documento oficial de identificación expedido por el país o territorio de residencia. */
    OFFICIAL_ID("04"),
    /** Certificado de residencia. */
    RESIDENCE_CERTIFICATE("05"),
    /** Otro documento probatorio. */
    OTHER_DOCUMENT("06"),
    /** No censado. */
    NOT_REGISTERED("07");

    /**
     * EU member states, ISO codes as {@code CodigoPais} takes them (Greece is GR), plus Northern Ireland
     * (XI), whose customers have an EU VAT number for goods. Their customers default to {@link #VAT_NUMBER}.
     */
    public static final Set<String> EU_COUNTRIES = Set.of("AT", "BE", "BG", "CY", "CZ", "DE", "DK", "EE", "FI", "FR",
            "GR", "HR", "HU", "IE", "IT", "LT", "LU", "LV", "MT", "NL", "PL", "PT", "RO", "SE", "SI", "SK", "XI");

    private final String code;

    RecipientIdType(String code) {
        this.code = code;
    }

    /** The AEAT code (L7), as sent in {@code IDType}. */
    public String code() {
        return code;
    }

    /** The type for an AEAT code; null for none; throws for a code that is not in the list. */
    public static RecipientIdType fromCode(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        String wanted = code.strip().toUpperCase(Locale.ROOT);
        for (RecipientIdType type : values()) {
            if (type.code.equals(wanted) || type.name().equals(wanted)) {
                return type;
            }
        }
        throw new LocalizedRejection("recipient.error.idTypeInvalid", "The type of the customer's identity document is not valid");
    }

    /**
     * Whether AEAT allows this document type for a foreign customer ({@code CodigoPais != ES}).
     * AEAT VERI*FACTU Validaciones y errores 1126 and 1131 restrict {@link #NOT_REGISTERED} (07) to
     * {@code CodigoPais = ES} with a Spanish natural-person NIF.
     */
    public boolean allowedForForeign() {
        return this != NOT_REGISTERED;
    }

    public static boolean isEu(String country) {
        return country != null && EU_COUNTRIES.contains(country);
    }
}

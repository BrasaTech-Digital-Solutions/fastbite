package es.brasatech.fastbite.domain.fiscal;

import es.brasatech.fastbite.domain.exception.LocalizedRejection;

import java.util.Locale;

/**
 * The customer named on a full invoice.
 *
 * @param country ISO country of the tax ID; Spanish NIFs are checked, foreign ones only for their shape
 * @param idType  how a foreign customer is identified (AEAT list L7); none for a Spanish NIF. EU customers
 *                default to their VAT number (02); anyone else must say which document it is. Tickets
 *                issued before the type was recorded may have none: see {@link #idTypeCode()}.
 */
public record TicketRecipient(String taxId, String country, String name, String address, RecipientIdType idType) {

    public TicketRecipient {
        country = country == null || country.isBlank() ? "ES" : country.trim().toUpperCase(Locale.ROOT);
        taxId = taxId == null ? null : taxId.strip().toUpperCase(Locale.ROOT).replaceAll("[\\s.\\-/]", "");
        if ("ES".equals(country) && taxId != null) {
            taxId = SpanishTaxId.parse(taxId).map(SpanishTaxId::value).orElse(taxId);
        }
        name = name == null ? null : name.strip();
        address = address == null ? null : address.strip();
        if ("ES".equals(country)) {
            // A Spanish NIF is sent as NIF, never as IDOtro
            idType = null;
        } else if (idType == null && RecipientIdType.isEu(country)) {
            idType = RecipientIdType.VAT_NUMBER;
        }
    }

    /** A customer whose document type is not given: a Spanish NIF, or an EU VAT number. */
    public TicketRecipient(String taxId, String country, String name, String address) {
        this(taxId, country, name, address, null);
    }

    /** True when the customer is identified by a Spanish NIF ({@code NIF}), not by {@code IDOtro}. */
    public boolean spanish() {
        return "ES".equals(country);
    }

    /**
     * The AEAT IDType sent for a foreign customer; null for a Spanish NIF. Tickets issued before the type
     * was recorded (a non-EU customer with no type) keep the code they were always sent with, 04, so a
     * record sent again is the same record.
     */
    public String idTypeCode() {
        if (spanish()) {
            return null;
        }
        if (idType != null) {
            return idType.code();
        }
        return RecipientIdType.isEu(country) ? RecipientIdType.VAT_NUMBER.code() : RecipientIdType.OFFICIAL_ID.code();
    }

    /**
     * Checks the customer can be named on a new invoice; throws with a message for the cashier if not. Returns the
     * customer as the invoice names it: an EU VAT number gains its country prefix. Stored tickets are never
     * checked again, so their customers read back as they were issued.
     */
    public TicketRecipient validated() {
        if (name == null || name.isBlank()) {
            throw new LocalizedRejection("recipient.error.name", "Enter the customer's name or company name for the invoice");
        }
        if (taxId == null || taxId.isBlank()) {
            throw new LocalizedRejection("recipient.error.taxId", "Enter the customer's tax ID for the invoice");
        }
        if (!country.matches("[A-Z]{2}")) {
            throw new LocalizedRejection("recipient.error.country", "Choose the country of the customer's tax ID");
        }
        String checkedTaxId = taxId;
        if (!spanish() && idType == RecipientIdType.VAT_NUMBER) {
            // An EU VAT number is checked offline and written with its country prefix (EL for Greece)
            checkedTaxId = EuVatNumber.normalised(country, taxId);
        } else if (spanish() ? !SpanishTaxId.isValid(taxId) : !taxId.matches("[A-Z0-9]{2,20}")) {
            throw new LocalizedRejection("recipient.error.taxIdInvalid", "The customer's tax ID is not valid");
        }
        if (!spanish() && idType == null) {
            throw new LocalizedRejection("recipient.error.idType", "Choose the type of the customer's identity document");
        }
        if (!spanish() && !idType.allowedForForeign()) {
            throw new LocalizedRejection("recipient.error.idTypeNotRegistered",
                    "Not registered (07) is only valid for Spanish tax IDs. Choose another document type.");
        }
        if (name.length() > 120 || (address != null && address.length() > 200)) {
            throw new LocalizedRejection("recipient.error.length", "The customer's details are too long for the invoice");
        }
        return checkedTaxId.equals(taxId) ? this : new TicketRecipient(checkedTaxId, country, name, address, idType);
    }
}

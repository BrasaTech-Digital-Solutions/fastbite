package es.brasatech.fastbite.dto.counter;

import es.brasatech.fastbite.domain.fiscal.RecipientIdType;
import es.brasatech.fastbite.domain.fiscal.TicketRecipient;

/**
 * The customer a cashier names on a full invoice.
 *
 * @param idType AEAT code (L7, "02" to "07") of a foreign customer's document; ignored for Spain
 */
public record InvoiceDetails(String taxId, String country, String name, String address, String idType) {

    public InvoiceDetails(String taxId, String country, String name, String address) {
        this(taxId, country, name, address, null);
    }

    public TicketRecipient toRecipient() {
        TicketRecipient recipient = new TicketRecipient(taxId, country, name, address);
        // The document type only matters for a foreign customer; a stale choice for Spain is dropped
        return recipient.spanish() ? recipient
                : new TicketRecipient(taxId, country, name, address, RecipientIdType.fromCode(idType));
    }
}

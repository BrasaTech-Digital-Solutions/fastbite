package es.brasatech.fastbite.application.billing;

import java.util.Optional;

/** The PDF of one of Brasatech's invoices, for the email that sends it. */
public interface BrasatechInvoiceDocuments {

    /**
     * @param corrective a corrective invoice (refund or credit note)
     * @param totalText  the total as printed, such as "49,00 €"
     */
    record Document(String invoiceId, String fullNumber, String tenantId, boolean corrective, String fileName,
            String totalText, byte[] pdf) {
    }

    Optional<Document> document(String invoiceId, String language);
}

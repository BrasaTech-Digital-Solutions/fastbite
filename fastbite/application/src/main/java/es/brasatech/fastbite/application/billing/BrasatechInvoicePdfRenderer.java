package es.brasatech.fastbite.application.billing;

import es.brasatech.fastbite.domain.billing.BrasatechInvoice;

/** Draws one of Brasatech's invoices as a PDF, with its VERI*FACTU QR code. */
public interface BrasatechInvoicePdfRenderer {

    /**
     * @param qrUrl    the AEAT address of its VERI*FACTU record, printed as a QR code
     * @param language es, en or pt; the legal terms stay Spanish
     */
    byte[] render(BrasatechInvoice invoice, String qrUrl, String language);
}

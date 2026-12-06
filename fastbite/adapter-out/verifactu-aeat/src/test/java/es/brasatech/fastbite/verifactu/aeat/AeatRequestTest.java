package es.brasatech.fastbite.verifactu.aeat;

import es.brasatech.fastbite.domain.fiscal.FiscalTicket;
import es.brasatech.fastbite.domain.fiscal.RecipientIdType;
import es.brasatech.fastbite.domain.fiscal.TicketKind;
import es.brasatech.fastbite.domain.fiscal.TicketRecipient;
import es.brasatech.fastbite.domain.verifactu.Verifactu;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.ls.LSInput;
import org.w3c.dom.ls.LSResourceResolver;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.util.List;

import static es.brasatech.fastbite.verifactu.aeat.AeatFixtures.INSTALLATION;
import static es.brasatech.fastbite.verifactu.aeat.AeatFixtures.SYSTEM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AeatRequestTest {

    @Test
    void theMessageFollowsTheAeatSchemas() throws Exception {
        String xml = AeatRequest.envelope(SYSTEM, INSTALLATION, AeatFixtures.chain());

        Element message = body(parse(xml));
        // Throws with the line and reason if anything breaks the official schemas
        schema().newValidator().validate(new DOMSource(message));
        assertThat(message.getLocalName()).isEqualTo("RegFactuSistemaFacturacion");
    }

    @Test
    void theRecordsCarryWhatTheFingerprintWasComputedFrom() throws Exception {
        var chain = AeatFixtures.chain();
        Document doc = parse(AeatRequest.envelope(SYSTEM, INSTALLATION, chain));

        assertThat(texts(doc, "Huella")).containsSubsequence(chain.get(0).record().fingerprint(),
                chain.get(1).record().fingerprint());
        assertThat(texts(doc, "FechaHoraHusoGenRegistro")).containsOnly("2026-10-09T13:00:05+02:00");
        assertThat(texts(doc, "PrimerRegistro")).containsExactly("S");
        assertThat(texts(doc, "TipoFactura")).containsExactly("F2", "F1", "F1", "F3", "R5");
        assertThat(texts(doc, "ImporteTotal")).containsExactly("14.63", "22.00", "5.50", "14.63", "-11.00");
        assertThat(texts(doc, "TipoImpositivo")).startsWith("21.00", "10.00");
    }

    @Test
    void eachRecordNamesItsLocationsInstallation() throws Exception {
        Document single = parse(AeatRequest.envelope(SYSTEM, INSTALLATION, AeatFixtures.chain()));
        Document multiple = parse(AeatRequest.envelope(SYSTEM,
                new es.brasatech.fastbite.application.verifactu.VerifactuSubmitter.Installation("kebab-R-1", true),
                AeatFixtures.chain()));

        assertThat(texts(single, "NumeroInstalacion")).hasSize(5).containsOnly("kebab-R-20261009110000");
        assertThat(texts(single, "IndicadorMultiplesOT")).as("an owner with one location").containsOnly("N");
        assertThat(texts(multiple, "IndicadorMultiplesOT")).containsOnly("S");
        assertThat(texts(single, "TipoUsoPosibleMultiOT")).as("what FastBite can do").containsOnly("S");
    }

    @Test
    void correctionsAndReplacementsNameTheOriginalInvoice() throws Exception {
        Document doc = parse(AeatRequest.envelope(SYSTEM, INSTALLATION, AeatFixtures.chain()));

        assertThat(texts(doc, "TipoRectificativa")).containsExactly("I");
        Element rectified = (Element) doc.getElementsByTagNameNS("*", "IDFacturaRectificada").item(0);
        Element replaced = (Element) doc.getElementsByTagNameNS("*", "IDFacturaSustituida").item(0);
        assertThat(rectified.getTextContent()).contains("KH-T26-000001", "09-10-2026");
        assertThat(replaced.getTextContent()).contains("KH-T26-000001");
    }

    @Test
    void customersAreNamedOnFullInvoicesOnly() throws Exception {
        Document doc = parse(AeatRequest.envelope(SYSTEM, INSTALLATION, AeatFixtures.chain()));

        // F1, F1 and F3 name the customer; the simplified invoice and its correction do not
        assertThat(doc.getElementsByTagNameNS("*", "IDDestinatario").getLength()).isEqualTo(3);
        assertThat(texts(doc, "IDType")).containsExactly("02");
        assertThat(texts(doc, "CodigoPais")).containsExactly("FR");
    }

    @Test
    void eachCustomerGoesAsNifOrAsIDOtroWithTheirDocumentType() throws Exception {
        var spanish = AeatFixtures.ticket(TicketKind.FULL, "KH-F26-000020",
                new TicketRecipient("12345678Z", "ES", "Luis Pérez", null), null, "10.00", "10");
        var s1 = AeatFixtures.submission(spanish, "F1", null);
        var eu = AeatFixtures.ticket(TicketKind.FULL, "KH-F26-000021",
                new TicketRecipient("DE123456789", "DE", "Müller GmbH", null), null, "10.00", "10");
        var s2 = AeatFixtures.submission(eu, "F1", s1.record());
        var passport = AeatFixtures.ticket(TicketKind.FULL, "KH-F26-000022",
                new TicketRecipient("X1234567", "US", "John Smith", null, RecipientIdType.PASSPORT), null, "10.00", "10");
        var s3 = AeatFixtures.submission(passport, "F1", s2.record());
        // The refund names the original customer: the service copies the recipient, document type included
        var refund = AeatFixtures.ticket(TicketKind.RECTIFYING, "KH-R26-000020", passport.recipient(),
                new FiscalTicket.Correction(passport.id(), passport.fullNumber(), passport.issuedOn(), "Wrong"), "-10.00", "10");
        var s4 = AeatFixtures.submission(refund, "R1", s3.record());
        var sale = AeatFixtures.ticket(TicketKind.SIMPLIFIED, "KH-T26-000020", null, null, "10.00", "10");
        var s5 = AeatFixtures.submission(sale, "F2", s4.record());
        var replacement = AeatFixtures.ticket(TicketKind.REPLACEMENT, "KH-F26-000023",
                new TicketRecipient("RC-998877", "MA", "Karim Alaoui", null, RecipientIdType.RESIDENCE_CERTIFICATE),
                new FiscalTicket.Correction(sale.id(), sale.fullNumber(), sale.issuedOn(), null), "10.00", "10");
        var s6 = AeatFixtures.submission(replacement, "F3", s5.record());

        Document doc = parse(AeatRequest.envelope(SYSTEM, INSTALLATION, List.of(s1, s2, s3, s4, s5, s6)));

        schema().newValidator().validate(new DOMSource(body(doc)));
        assertThat(texts(doc, "TipoFactura")).containsExactly("F1", "F1", "F1", "R1", "F2", "F3");
        assertThat(texts(doc, "NIF")).as("the Spanish customer, besides the issuer and producer")
                .contains("12345678Z");
        assertThat(doc.getElementsByTagNameNS("*", "IDDestinatario").getLength()).isEqualTo(5);
        assertThat(texts(doc, "CodigoPais")).containsExactly("DE", "US", "US", "MA");
        assertThat(texts(doc, "IDType")).as("EU default, passport, the refund's passport, residence certificate")
                .containsExactly("02", "03", "03", "05");
        assertThat(texts(doc, "ID")).containsExactly("DE123456789", "X1234567", "X1234567", "RC998877");
    }

    @Test
    void northernIrelandRecipientProducesXsdValidXml() throws Exception {
        var vat = AeatFixtures.ticket(TicketKind.FULL, "KH-F26-000024",
                new TicketRecipient("XI123456789", "XI", "Belfast Goods Ltd", null, RecipientIdType.VAT_NUMBER),
                null, "10.00", "10");
        var s1 = AeatFixtures.submission(vat, "F1", null);
        var passport = AeatFixtures.ticket(TicketKind.FULL, "KH-F26-000025",
                new TicketRecipient("NI998877", "XI", "Jane Doe", null, RecipientIdType.PASSPORT),
                null, "10.00", "10");
        var s2 = AeatFixtures.submission(passport, "F1", s1.record());

        Document doc = parse(AeatRequest.envelope(SYSTEM, INSTALLATION, List.of(s1, s2)));

        schema().newValidator().validate(new DOMSource(body(doc)));
        assertThat(texts(doc, "CodigoPais"))
                .as("omitted for XI NIF-IVA (IDType=02) and GB for non-VAT documents")
                .containsExactly("GB");
        assertThat(texts(doc, "IDType")).containsExactly("02", "03");
        assertThat(texts(doc, "ID")).containsExactly("XI123456789", "NI998877");
    }

    @Test
    void aCustomerCorrectionIsAnR4BySubstitutionWithTheCorrectedCustomerAndTheRectifiedAmounts() throws Exception {
        var wrong = AeatFixtures.ticket(TicketKind.FULL, "KH-F26-000030",
                new TicketRecipient("12345678Z", "ES", "Luis Pérez", null), null, "11.00", "10", "3.63", "21");
        var s1 = AeatFixtures.submission(wrong, "F1", null);
        var corrective = AeatFixtures.ticket(TicketKind.CUSTOMER_CORRECTION, "KH-R26-000030",
                new TicketRecipient("B12345674", "ES", "Pérez Hostelería SL", "Calle Sol 2"),
                new FiscalTicket.Correction(wrong.id(), wrong.fullNumber(), wrong.issuedOn(), null), "11.00", "10", "3.63", "21");
        var s2 = AeatFixtures.submission(corrective, "R4", s1.record());
        var refund = AeatFixtures.ticket(TicketKind.RECTIFYING, "KH-R26-000031", corrective.recipient(),
                new FiscalTicket.Correction(corrective.id(), corrective.fullNumber(), corrective.issuedOn(), "Wrong"),
                "-11.00", "10", "-3.63", "21");
        var s3 = AeatFixtures.submission(refund, "R1", s2.record());

        Document doc = parse(AeatRequest.envelope(SYSTEM, INSTALLATION, List.of(s1, s2, s3)));

        schema().newValidator().validate(new DOMSource(body(doc)));
        assertThat(texts(doc, "TipoFactura")).containsExactly("F1", "R4", "R1");
        assertThat(texts(doc, "TipoRectificativa")).as("substitution for the customer, differences for the refund")
                .containsExactly("S", "I");
        assertThat(texts(doc, "BaseRectificada")).containsExactly(Verifactu.amount(corrective.vat().base()));
        assertThat(texts(doc, "CuotaRectificada")).containsExactly(Verifactu.amount(corrective.vat().vat()));
        assertThat(texts(doc, "ImporteTotal")).containsExactly("14.63", "14.63", "-14.63");
        assertThat(texts(doc, "NumSerieFactura")).contains("KH-F26-000030", "KH-R26-000030");
        var rectified = doc.getElementsByTagNameNS("*", "IDFacturaRectificada");
        assertThat(rectified.getLength()).isEqualTo(2);
        assertThat(rectified.item(0).getTextContent()).contains("KH-F26-000030");
        assertThat(rectified.item(1).getTextContent()).as("the refund corrects the invoice that stands")
                .contains("KH-R26-000030");
        assertThat(texts(doc, "NombreRazon")).contains("Luis Pérez", "Pérez Hostelería SL");
    }

    @Test
    void anAmendmentIsSentAsASubsanacion() throws Exception {
        var sale = AeatFixtures.chain().getFirst();
        var afterRejection = AeatFixtures.amendment(sale, true);
        var afterErrors = AeatFixtures.amendment(AeatFixtures.chain().get(1), false);

        Document doc = parse(AeatRequest.envelope(SYSTEM, INSTALLATION, List.of(afterRejection, afterErrors)));

        schema().newValidator().validate(new DOMSource(body(doc)));
        assertThat(texts(doc, "Subsanacion")).containsExactly("S", "S");
        assertThat(texts(doc, "RechazoPrevio")).as("only when the agency never had the invoice").containsExactly("X");
        assertThat(texts(doc, "NumSerieFactura")).contains(sale.record().invoiceNumber());
        assertThat(texts(doc, "NombreRazonEmisor")).containsOnly("Ana García e Hijos S.L.");
        assertThat(texts(doc, "Huella")).contains(afterRejection.record().fingerprint());
    }

    @Test
    void aCancellationIsSentAsARegistroDeAnulacion() throws Exception {
        var sale = AeatFixtures.chain().getFirst();
        var cancellation = AeatFixtures.cancellation(sale, false, false);
        var neverHad = AeatFixtures.cancellation(AeatFixtures.chain().get(1), true, false);
        var again = AeatFixtures.cancellation(AeatFixtures.chain().get(2), false, true);

        Document doc = parse(AeatRequest.envelope(SYSTEM, INSTALLATION, List.of(cancellation, neverHad, again)));

        schema().newValidator().validate(new DOMSource(body(doc)));
        assertThat(doc.getElementsByTagNameNS(AeatRequest.SF, "RegistroAnulacion").getLength()).isEqualTo(3);
        assertThat(doc.getElementsByTagNameNS(AeatRequest.SF, "RegistroAlta").getLength()).isZero();
        assertThat(texts(doc, "NumSerieFacturaAnulada")).containsExactly("KH-T26-000001", "KH-F26-000001", "KH-F26-000002");
        assertThat(texts(doc, "SinRegistroPrevio")).as("the agency never had the second invoice").containsExactly("S");
        assertThat(texts(doc, "RechazoPrevio")).as("the third cancellation was refused before").containsExactly("S");
        assertThat(texts(doc, "TipoFactura")).as("no invoice data in a cancellation").isEmpty();
        assertThat(texts(doc, "Huella")).contains(cancellation.record().fingerprint());
    }

    @Test
    void aFirstRecordIsNoSubsanacion() throws Exception {
        Document doc = parse(AeatRequest.envelope(SYSTEM, INSTALLATION, AeatFixtures.chain()));

        assertThat(texts(doc, "Subsanacion")).isEmpty();
        assertThat(texts(doc, "RechazoPrevio")).isEmpty();
    }

    @Test
    void oneSubmissionCarriesOneIssuer() {
        var other = AeatFixtures.submission(AeatFixtures.ticket(
                new FiscalTicket.Issuer("Ana García", null, "12345678Z", "Calle Mayor 1", "28013", "Madrid", "Madrid", null),
                TicketKind.SIMPLIFIED, "AG-T26-000001", null, null, "1.00", "10"), "F2", null);

        assertThatThrownBy(() -> AeatRequest.envelope(SYSTEM, INSTALLATION, List.of(AeatFixtures.chain().getFirst(), other)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    static Schema schema() throws Exception {
        SchemaFactory factory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
        factory.setResourceResolver(new LocalSchemas());
        return factory.newSchema(AeatRequestTest.class.getResource("/aeat/SuministroLR.xsd"));
    }

    static Document parse(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        return factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
    }

    private static Element body(Document doc) {
        Element body = (Element) doc.getElementsByTagNameNS(AeatRequest.SOAP, "Body").item(0);
        for (var node = body.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element) {
                return element;
            }
        }
        throw new AssertionError("Empty SOAP body");
    }

    static List<String> texts(Document doc, String name) {
        var nodes = doc.getElementsByTagNameNS("*", name);
        List<String> texts = new java.util.ArrayList<>();
        for (int i = 0; i < nodes.getLength(); i++) {
            texts.add(nodes.item(i).getTextContent());
        }
        return texts;
    }

    /** Serves the schemas from test resources, so the tests never go online. */
    static class LocalSchemas implements LSResourceResolver {
        @Override
        public LSInput resolveResource(String type, String namespace, String publicId, String systemId, String baseUri) {
            if (systemId == null) {
                return null;
            }
            String name = systemId.substring(systemId.lastIndexOf('/') + 1);
            InputStream in = name.endsWith(".dtd") ? new java.io.ByteArrayInputStream(new byte[0])
                    : AeatRequestTest.class.getResourceAsStream("/aeat/" + name);
            if (in == null) {
                return null;
            }
            return new Input(publicId, systemId, baseUri, in);
        }
    }

    record Input(String publicId, String systemId, String baseURI, InputStream byteStream) implements LSInput {
        public Reader getCharacterStream() { return null; }
        public void setCharacterStream(Reader characterStream) { }
        public InputStream getByteStream() { return byteStream; }
        public void setByteStream(InputStream byteStream) { }
        public String getStringData() { return null; }
        public void setStringData(String stringData) { }
        public String getSystemId() { return systemId; }
        public void setSystemId(String systemId) { }
        public String getPublicId() { return publicId; }
        public void setPublicId(String publicId) { }
        public String getBaseURI() { return baseURI; }
        public void setBaseURI(String baseURI) { }
        public String getEncoding() { return null; }
        public void setEncoding(String encoding) { }
        public boolean getCertifiedText() { return false; }
        public void setCertifiedText(boolean certifiedText) { }
    }
}

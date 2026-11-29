package es.brasatech.fastbite.email.service;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSender;
import java.util.Properties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class OwnerSetupMailAdapterTest {
    @Test void sendsLocalizedPlainTextAndHtmlWithoutUnescapedUserInput() throws Exception {
        var sender = mock(JavaMailSender.class);
        var message = new MimeMessage(Session.getInstance(new Properties()));
        when(sender.createMimeMessage()).thenReturn(message);
        new OwnerSetupMailAdapter(sender, "service@example.test", new AccountMailRenderer("BRASATECH", "Test address", "https://example.test")).sendSetupLink("owner@example.test", "<owner>", "https://example.test/set-password?token=abc", "es");
        verify(sender).send(message);
        message.saveChanges();
        assertThat(message.getSubject()).contains("contraseña");
        var mixed = (jakarta.mail.Multipart) message.getContent();
        var related = (jakarta.mail.Multipart) mixed.getBodyPart(0).getContent();
        var alternative = (jakarta.mail.Multipart) related.getBodyPart(0).getContent();
        assertThat(alternative.getBodyPart(0).getContentType()).contains("text/plain");
        assertThat(alternative.getBodyPart(1).getContentType()).contains("text/html");
        assertThat((String) alternative.getBodyPart(1).getContent()).contains("&lt;owner&gt;");
    }

    @Test void brasatechsInvoiceEmailAttachesThePdf() throws Exception {
        var sender = mock(JavaMailSender.class);
        var message = new MimeMessage(Session.getInstance(new Properties()));
        when(sender.createMimeMessage()).thenReturn(message);
        var document = new es.brasatech.fastbite.application.billing.BrasatechInvoiceDocuments.Document("inv-1",
                "FB-2026-000001", "bistro", false, "FB-2026-000001.pdf", "49,00 €", "%PDF-1.4 test".getBytes());
        new OwnerSetupMailAdapter(sender, "service@example.test", new AccountMailRenderer("BRASATECH", "Test address", "https://example.test"))
                .sendBrasatechInvoice("owner@example.test", document, "https://example.test/owner/billing/bistro", "es");
        verify(sender).send(message);
        message.saveChanges();
        assertThat(message.getSubject()).isEqualTo("FastBite — Factura FB-2026-000001 de bistro");
        var mixed = (jakarta.mail.Multipart) message.getContent();
        boolean attached = false;
        for (int i = 0; i < mixed.getCount(); i++) {
            var part = mixed.getBodyPart(i);
            if ("FB-2026-000001.pdf".equals(part.getFileName())) {
                attached = true;
                assertThat(part.getContentType()).contains("application/pdf");
            }
        }
        assertThat(attached).isTrue();
    }

    @Test void theTrialReminderHasItsTemplates() {
        var sender = mock(JavaMailSender.class);
        when(sender.createMimeMessage()).thenReturn(new MimeMessage(Session.getInstance(new Properties())));
        new OwnerSetupMailAdapter(sender, "service@example.test", new AccountMailRenderer("BRASATECH", "Test address", "https://example.test"))
                .sendTrialReminder("owner@example.test", "bistro", "TRIAL_REMINDER_7D", "https://example.test/owner/billing/bistro", "days=7;date=06/12/2026", "pt");
        verify(sender).send(any(MimeMessage.class));
    }
}

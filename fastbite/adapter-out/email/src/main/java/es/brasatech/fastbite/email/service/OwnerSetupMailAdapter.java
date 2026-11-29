package es.brasatech.fastbite.email.service;

import es.brasatech.fastbite.application.mail.OwnerSetupMailPort;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

import java.util.Locale;

@Component
public class OwnerSetupMailAdapter implements OwnerSetupMailPort {
    private final JavaMailSender sender;
    private final String from;
    private final AccountMailRenderer renderer;
    public OwnerSetupMailAdapter(JavaMailSender sender, @Value("${spring.mail.username}") String from, AccountMailRenderer renderer) {
        this.sender = sender; this.from = from; this.renderer = renderer;
    }
    @Override public void sendSetupLink(String email, String username, String link) {
        sendSetupLink(email, username, link, "en");
    }
    @Override public void sendSetupLink(String email, String username, String link, String language) {
        String subject, lead, usernameLabel, action, note;
        switch (language == null ? "en" : language) {
            case "es" -> { subject = "Configura tu contraseña de FastBite"; lead = "Tu cuenta de propietario de FastBite está lista."; usernameLabel = "Usuario"; action = "Elige tu contraseña con este enlace de un solo uso (caduca en 24 horas):"; note = "Si no solicitaste esta cuenta, ignora este correo."; }
            case "pt" -> { subject = "Defina a sua palavra-passe FastBite"; lead = "A sua conta de proprietário FastBite está pronta."; usernameLabel = "Utilizador"; action = "Escolha a palavra-passe com este link de utilização única (expira em 24 horas):"; note = "Se não pediu esta conta, ignore este email."; }
            default -> { subject = "Set your FastBite password"; lead = "Your FastBite owner account is ready."; usernameLabel = "Username"; action = "Choose your password using this single-use link (expires in 24 hours):"; note = "If you did not request this account, ignore this email."; }
        }
        String plain = lead + "\n\n" + usernameLabel + ": " + username + "\n\n" + action + "\n" + link + "\n\n" + note;
        String body = lead + "\n\n" + usernameLabel + ": " + username + "\n\n" + action + "\n\n" + note;
        send("owner-setup", email, subject, plain, body, link, actionLabel(language, "Set password", "Elegir contraseña", "Definir palavra-passe"), language);
    }
    @Override public void sendSignupVerification(String email, String username, String link, String language) {
        String subject, lead, action;
        switch (language == null ? "en" : language) {
            case "es" -> { subject = "Verifica tu correo de FastBite"; lead = "Confirma tu correo para crear tu restaurante."; action = "Verificar correo"; }
            case "pt" -> { subject = "Confirme o seu email FastBite"; lead = "Confirme o seu email para criar o seu restaurante."; action = "Confirmar email"; }
            default -> { subject = "Verify your FastBite email"; lead = "Verify your email to create your restaurant."; action = "Verify email"; }
        }
        send("signup-verification", email, subject, lead + "\n\n" + link, lead, link, action, language);
    }
    @Override public void sendOwnerVerification(String email, String username, String link, String language) {
        String text = switch (language == null ? "en" : language) {
            case "es" -> "Confirma tu correo para tu cuenta FastBite.";
            case "pt" -> "Confirme o email da sua conta FastBite.";
            default -> "Verify the email address for your FastBite account.";
        };
        send("owner-verification", email, "FastBite", text + "\n\n" + link, text, link, actionLabel(language, "Verify email", "Verificar correo", "Confirmar email"), language);
    }
    @Override public void sendOwnerEmailNotice(String email, String language) {
        String text = switch (language == null ? "en" : language) {
            case "es" -> "Se ha cambiado el correo de tu cuenta FastBite.";
            case "pt" -> "O email da sua conta FastBite foi alterado.";
            default -> "Your FastBite account email was changed.";
        };
        send("owner-email-notice", email, "FastBite", text, text, null, null, language);
    }
    @Override public void sendPasswordReset(String email, String username, String link, String language) {
        String subject, body;
        switch (language == null ? "en" : language) {
            case "es" -> { subject = "Restablece tu contraseña de FastBite"; body = "Usa este enlace para restablecer tu contraseña. Caduca en una hora. Si no lo solicitaste, ignora este correo."; }
            case "pt" -> { subject = "Redefina a sua palavra-passe FastBite"; body = "Use este link para redefinir a palavra-passe. Expira numa hora. Se não pediu, ignore este email."; }
            default -> { subject = "Reset your FastBite password"; body = "Use this link to reset your password. It expires in one hour. If you did not request it, ignore this email."; }
        }
        send("password-reset", email, subject, body + "\n\n" + link, body, link, actionLabel(language, "Reset password", "Restablecer contraseña", "Redefinir palavra-passe"), language);
    }
    @Override public void sendSignupNotice(String email, String language) {
        String subject, body;
        switch (language == null ? "en" : language) {
            case "es" -> { subject = "Intento de registro en FastBite"; body = "Alguien intentó registrarse con tu correo. Si no fuiste tú, puedes ignorar este mensaje."; }
            case "pt" -> { subject = "Tentativa de registo FastBite"; body = "Alguém tentou registar-se com o seu email. Se não foi você, pode ignorar esta mensagem."; }
            default -> { subject = "A FastBite signup attempt"; body = "Someone tried to sign up using your email. If this was not you, you can ignore this message."; }
        }
        send("signup-notice", email, subject, body, body, null, null, language);
    }
    @Override public void sendVerifactuOnHold(String email, String tenantId, String link, String language) {
        sendVerifactuOnHold(email, tenantId, link, language, null);
    }
    @Override public void sendVerifactuOnHold(String email, String tenantId, String link, String language, String holdReason) {
        String lang = language == null ? "en" : language;
        String code = holdReason == null ? "" : holdReason.strip().toUpperCase(Locale.ROOT);
        if ("FISCAL_INCOMPLETE".equals(code)) {
            String subject = actionLabel(lang, "FastBite — Business details needed for " + tenantId,
                    "FastBite — Faltan datos del negocio de " + tenantId, "FastBite — Faltam dados do negócio de " + tenantId);
            String body = actionLabel(lang,
                    "Your location \"" + tenantId + "\" cannot issue tickets yet because its business details are incomplete. Complete the legal name, NIF and address in your owner workspace.",
                    "Tu local \"" + tenantId + "\" aún no puede emitir tickets porque faltan datos del negocio. Completa la razón social, el NIF y la dirección en tu panel de propietario.",
                    "O seu local \"" + tenantId + "\" ainda não pode emitir recibos porque faltam dados do negócio. Complete a denominação social, o NIF e a morada no painel de proprietário.");
            String action = actionLabel(lang, "Complete business details", "Completar datos del negocio", "Completar dados do negócio");
            send("verifactu-on-hold", email, subject, body + "\n\n" + link, body, link, action, lang);
            return;
        }
        if ("COLLABORATION_INACTIVE".equals(code)) {
            String subject = actionLabel(lang, "FastBite — Ticket issuing is on hold for " + tenantId,
                    "FastBite — La emisión de tickets está en pausa para " + tenantId,
                    "FastBite — A emissão de recibos está suspensa para " + tenantId);
            String body = actionLabel(lang,
                    "Your location \"" + tenantId + "\" cannot issue tickets while AEAT collaboration is inactive. There is nothing you need to do. We will let you know when ticket issuing starts.",
                    "Tu local \"" + tenantId + "\" no puede emitir tickets mientras la colaboración con la AEAT esté inactiva. No tienes que hacer nada. Te avisaremos cuando comience la emisión de tickets.",
                    "O seu local \"" + tenantId + "\" não pode emitir recibos enquanto a colaboração com a AEAT estiver inativa. Não precisa de fazer nada. Avisaremos quando começar a emissão de recibos.");
            send("verifactu-on-hold", email, subject, body, body, null, null, lang);
            return;
        }
        String reasonLine = verifactuHoldReasonText(holdReason, lang);
        String subject, body, action;
        switch (lang) {
            case "es" -> {
                subject = "FastBite — " + tenantId + " está en pausa (autorización VERI*FACTU)";
                body = "Tu local \"" + tenantId + "\" no puede emitir tickets en este momento.\n\nMotivo: " + reasonLine
                        + "\n\nAbre el paso de VERI*FACTU en tu panel de propietario para revisarlo o completar la firma con tu certificado digital.";
                action = "Ir al paso de VERI*FACTU";
            }
            case "pt" -> {
                subject = "FastBite — " + tenantId + " está em pausa (autorização VERI*FACTU)";
                body = "O seu espaço \"" + tenantId + "\" não pode emitir talões neste momento.\n\nMotivo: " + reasonLine
                        + "\n\nAbra o passo VERI*FACTU no painel de proprietário para rever ou concluir a assinatura com o seu certificado digital.";
                action = "Ir para o passo VERI*FACTU";
            }
            default -> {
                subject = "FastBite — " + tenantId + " is on hold (VERI*FACTU authorisation)";
                body = "Your location \"" + tenantId + "\" cannot issue tickets right now.\n\nReason: " + reasonLine
                        + "\n\nOpen the VERI*FACTU step in your owner workspace to review it or complete signing with your digital certificate.";
                action = "Open VERI*FACTU step";
            }
        }
        send("verifactu-on-hold", email, subject, body + "\n\n" + link, body, link, action, lang);
    }
    private static String verifactuHoldReasonText(String holdReason, String language) {
        String code = holdReason == null ? "" : holdReason.strip().toUpperCase(Locale.ROOT);
        return switch (code) {
            case "COLLABORATION_INACTIVE" -> actionLabel(language,
                    "AEAT social collaboration is temporarily disabled.",
                    "La colaboración social con la AEAT está desactivada temporalmente.",
                    "A colaboração social com a AEAT está temporariamente desativada.");
            case "FISCAL_INCOMPLETE" -> actionLabel(language,
                    "Business details (legal name, NIF and address) are incomplete.",
                    "Faltan datos fiscales del negocio (razón social, NIF y dirección).",
                    "Faltam dados fiscais do negócio (denominação social, NIF e morada).");
            case "IN_PROGRESS" -> actionLabel(language,
                    "Waiting for the VERI*FACTU authorisation to be signed.",
                    "Esperando la firma de la autorización VERI*FACTU.",
                    "A aguardar a assinatura da autorização VERI*FACTU.");
            case "DOWNLOAD_FAILED" -> actionLabel(language,
                    "The signed VERI*FACTU documents have not been downloaded yet.",
                    "Aún no se han podido descargar los documentos firmados de VERI*FACTU.",
                    "Os documentos assinados de VERI*FACTU ainda não foram transferidos.");
            case "DECLINED" -> actionLabel(language,
                    "The VERI*FACTU signature request was declined.",
                    "La solicitud de firma VERI*FACTU fue rechazada.",
                    "O pedido de assinatura VERI*FACTU foi recusado.");
            case "EXPIRED" -> actionLabel(language,
                    "The VERI*FACTU signature request expired.",
                    "La solicitud de firma VERI*FACTU ha caducado.",
                    "O pedido de assinatura VERI*FACTU expirou.");
            case "CANCELLED" -> actionLabel(language,
                    "The VERI*FACTU signature request was cancelled.",
                    "La solicitud de firma VERI*FACTU fue cancelada.",
                    "O pedido de assinatura VERI*FACTU foi cancelado.");
            case "NIF_MISMATCH" -> actionLabel(language,
                    "The signing certificate NIF does not match the business NIF.",
                    "El NIF del certificado no coincide con el NIF del negocio.",
                    "O NIF do certificado não coincide com o NIF do negócio.");
            case "NIF_UNVERIFIED" -> actionLabel(language,
                    "Could not verify a Spanish NIF in the signing certificate.",
                    "No se pudo verificar un NIF español en el certificado utilizado.",
                    "Não foi possível verificar um NIF espanhol no certificado utilizado.");
            case "TEST_ENVIRONMENT" -> actionLabel(language,
                    "Signed in Digital Sign's test environment; not valid for production.",
                    "Firmada en el entorno de pruebas de Digital Sign; no vale para producción.",
                    "Assinada no ambiente de testes da Digital Sign; não é válida para produção.");
            case "DOCUMENTS_GONE" -> actionLabel(language,
                    "The signed documents are no longer available to download.",
                    "Los documentos firmados ya no están disponibles para descarga.",
                    "Os documentos assinados já não estão disponíveis para transferência.");
            case "REVOKED" -> actionLabel(language,
                    "The VERI*FACTU authorisation was revoked.",
                    "La autorización VERI*FACTU fue revocada.",
                    "A autorização VERI*FACTU foi revogada.");
            case "SIGNING_UNAVAILABLE" -> actionLabel(language,
                    "Electronic signing is not available yet.",
                    "La firma electrónica todavía no está disponible.",
                    "A assinatura eletrónica ainda não está disponível.");
            default -> actionLabel(language,
                    "The VERI*FACTU representation authorisation (Anexo I) is missing for the current NIF.",
                    "Falta una autorización de representación VERI*FACTU (Anexo I) válida para el NIF actual.",
                    "Falta uma autorização de representação VERI*FACTU (Anexo I) válida para o NIF atual.");
        };
    }
    @Override public void sendVerifactuOpenedWithTrial(String email, String tenantId, String link, String language) {
        String subject, body, action;
        switch (language == null ? "en" : language) {
            case "es" -> {
                subject = "FastBite — " + tenantId + " ya está abierto";
                body = "Tu local \"" + tenantId + "\" ya tiene su autorización VERI*FACTU válida y puede emitir tickets con normalidad. Tu periodo de prueba de 30 días ha comenzado.";
                action = "Abrir panel de propietario";
            }
            case "pt" -> {
                subject = "FastBite — " + tenantId + " já está aberto";
                body = "O seu espaço \"" + tenantId + "\" já tem a autorização VERI*FACTU válida e pode emitir talões normalmente. O seu período experimental de 30 dias começou.";
                action = "Abrir painel de proprietário";
            }
            default -> {
                subject = "FastBite — " + tenantId + " is now open";
                body = "Your location \"" + tenantId + "\" now has a valid VERI*FACTU authorisation and can issue tickets normally. Your 30-day free trial has started.";
                action = "Open owner workspace";
            }
        }
        send("verifactu-opened", email, subject, body + "\n\n" + link, body, link, action, language);
    }
    @Override public void sendVerifactuOpenedWithoutTrial(String email, String tenantId, String link, String language) {
        String subject, body, action;
        switch (language == null ? "en" : language) {
            case "es" -> {
                subject = "FastBite — " + tenantId + " ya está abierto";
                body = "Tu local \"" + tenantId + "\" ya tiene su autorización VERI*FACTU válida y puede emitir tickets con normalidad.";
                action = "Abrir panel de propietario";
            }
            case "pt" -> {
                subject = "FastBite — " + tenantId + " já está aberto";
                body = "O seu espaço \"" + tenantId + "\" já tem a autorização VERI*FACTU válida e pode emitir talões normalmente.";
                action = "Abrir painel de proprietário";
            }
            default -> {
                subject = "FastBite — " + tenantId + " is now open";
                body = "Your location \"" + tenantId + "\" now has a valid VERI*FACTU authorisation and can issue tickets normally.";
                action = "Open owner workspace";
            }
        }
        send("verifactu-opened", email, subject, body + "\n\n" + link, body, link, action, language);
    }
    @Override public void sendVerifactuReopened(String email, String tenantId, String link, String language) {
        String subject, body, action;
        switch (language == null ? "en" : language) {
            case "es" -> {
                subject = "FastBite — " + tenantId + " ya puede volver a emitir tickets";
                body = "Tu local \"" + tenantId + "\" vuelve a tener una autorización VERI*FACTU válida y ya puedes volver a emitir tickets con normalidad.";
                action = "Abrir panel de propietario";
            }
            case "pt" -> {
                subject = "FastBite — " + tenantId + " já pode voltar a emitir talões";
                body = "O seu espaço \"" + tenantId + "\" voltou a ter uma autorização VERI*FACTU válida e já pode voltar a emitir talões normalmente.";
                action = "Abrir painel de proprietário";
            }
            default -> {
                subject = "FastBite — " + tenantId + " can issue tickets again";
                body = "Your location \"" + tenantId + "\" has a valid VERI*FACTU authorisation again and you can issue tickets normally.";
                action = "Open owner workspace";
            }
        }
        send("verifactu-opened", email, subject, body + "\n\n" + link, body, link, action, language);
    }
    @Override public void sendTrialReminder(String email, String tenantId, String purpose, String billingLink, String payload, String language) {
        String lang = language == null ? "en" : language;
        boolean last = "TRIAL_REMINDER_1D".equals(purpose);
        String days = payloadParam(payload, "days", last ? "1" : "7");
        String date = payloadParam(payload, "date", "");
        String subject = last
                ? actionLabel(lang,
                        "FastBite — The free trial of " + tenantId + " ends tomorrow",
                        "FastBite — La prueba gratuita de " + tenantId + " termina mañana",
                        "FastBite — O período experimental de " + tenantId + " termina amanhã")
                : actionLabel(lang,
                        "FastBite — " + days + " days left in the free trial of " + tenantId,
                        "FastBite — Quedan " + days + " días de prueba gratuita en " + tenantId,
                        "FastBite — Faltam " + days + " dias do período experimental de " + tenantId);
        String body = actionLabel(lang,
                "The free trial of \"" + tenantId + "\" ends on " + date + ". To keep taking orders, activate the Restaurant plan in Billing: €49/month per location, excluding VAT. If the trial ends without a plan, new orders pause; your console, orders, fiscal records and backup stay available.",
                "La prueba gratuita de \"" + tenantId + "\" termina el " + date + ". Para seguir recibiendo pedidos, activa el plan Restaurante en Facturación: 49 €/mes por local, IVA no incluido. Si la prueba termina sin plan, se pausan los pedidos nuevos; tu panel, pedidos, registros fiscales y copia de seguridad siguen disponibles.",
                "O período experimental de \"" + tenantId + "\" termina em " + date + ". Para continuar a receber pedidos, ative o plano Restaurante em Faturação: 49 €/mês por espaço, IVA não incluído. Se o período terminar sem plano, os novos pedidos ficam em pausa; o painel, pedidos, registos fiscais e cópia de segurança continuam disponíveis.");
        String action = actionLabel(lang, "Open billing", "Abrir facturación", "Abrir faturação");
        send("trial-reminder", email, subject, body + "\n\n" + billingLink, body, billingLink, action, lang);
    }
    @Override public void sendBrasatechInvoice(String email,
            es.brasatech.fastbite.application.billing.BrasatechInvoiceDocuments.Document invoice, String billingLink,
            String language) {
        String lang = language == null ? "es" : language;
        String number = invoice.fullNumber();
        String subject = invoice.corrective()
                ? actionLabel(lang, "FastBite — Corrective invoice " + number + " for " + invoice.tenantId(),
                        "FastBite — Factura rectificativa " + number + " de " + invoice.tenantId(),
                        "FastBite — Fatura retificativa " + number + " de " + invoice.tenantId())
                : actionLabel(lang, "FastBite — Invoice " + number + " for " + invoice.tenantId(),
                        "FastBite — Factura " + number + " de " + invoice.tenantId(),
                        "FastBite — Fatura " + number + " de " + invoice.tenantId());
        String body = invoice.corrective()
                ? actionLabel(lang,
                        "Brasatech has issued corrective invoice " + number + " (" + invoice.totalText() + ") for the refund on your FastBite subscription for \"" + invoice.tenantId() + "\". The PDF is attached; you can also download it any time from Billing.",
                        "Brasatech ha emitido la factura rectificativa " + number + " (" + invoice.totalText() + ") por la devolución de tu suscripción FastBite de \"" + invoice.tenantId() + "\". El PDF va adjunto; también puedes descargarlo cuando quieras en Facturación.",
                        "A Brasatech emitiu a fatura retificativa " + number + " (" + invoice.totalText() + ") pelo reembolso da sua subscrição FastBite de \"" + invoice.tenantId() + "\". O PDF segue em anexo; também pode descarregá-lo a qualquer momento em Faturação.")
                : actionLabel(lang,
                        "Thank you for your payment. Brasatech has issued invoice " + number + " (" + invoice.totalText() + ") for your FastBite subscription for \"" + invoice.tenantId() + "\". The PDF is attached; you can also download it any time from Billing.",
                        "Gracias por tu pago. Brasatech ha emitido la factura " + number + " (" + invoice.totalText() + ") de tu suscripción FastBite de \"" + invoice.tenantId() + "\". El PDF va adjunto; también puedes descargarlo cuando quieras en Facturación.",
                        "Obrigado pelo seu pagamento. A Brasatech emitiu a fatura " + number + " (" + invoice.totalText() + ") da sua subscrição FastBite de \"" + invoice.tenantId() + "\". O PDF segue em anexo; também pode descarregá-lo a qualquer momento em Faturação.");
        String action = actionLabel(lang, "Open billing", "Abrir facturación", "Abrir faturação");
        renderer.sendWithAttachment(sender, from, email, "brasatech-invoice", lang, subject, null,
                body + "\n\n" + billingLink, body, billingLink, action, invoice.fileName(), invoice.pdf(), "application/pdf");
    }
    @Override public void sendSandboxPruningNotice(String email, String tenantId, String purpose, String downloadLink, String language) {
        sendSandboxPruningNotice(email, tenantId, purpose, downloadLink, null, language);
    }
    @Override public void sendSandboxPruningNotice(String email, String tenantId, String purpose, String downloadLink, String payload, String language) {
        String lang = language == null ? "en" : language;
        String action = actionLabel(lang, "Download configuration", "Descargar configuración", "Descarregar configuração");
        String days = payloadParam(payload, "days", "");
        String grace = payloadParam(payload, "grace", "");
        String undo = payloadParam(payload, "undo", "");
        String date = payloadParam(payload, "date", "");
        String months = payloadParam(payload, "months", "");
        String subject;
        String body;
        switch (purpose == null ? "" : purpose) {
            case "SANDBOX_PRUNE_IDLE_WARN" -> {
                subject = actionLabel(lang,
                        "FastBite Sandbox — Inactivity notice for " + tenantId,
                        "FastBite Sandbox — Aviso de inactividad para " + tenantId,
                        "FastBite Sandbox — Aviso de inatividade para " + tenantId);
                String whenEn = !date.isEmpty() ? " on " + date : (!grace.isEmpty() ? " in " + grace + " days" : " soon");
                String whenEs = !date.isEmpty() ? " el " + date : (!grace.isEmpty() ? " en " + grace + " días" : " pronto");
                String whenPt = !date.isEmpty() ? " em " + date : (!grace.isEmpty() ? " dentro de " + grace + " dias" : " em breve");
                String inactiveEn = !days.isEmpty() ? "for " + days + " days" : "recently";
                String inactiveEs = !days.isEmpty() ? "durante " + days + " días" : "recientemente";
                String inactivePt = !days.isEmpty() ? "há " + days + " dias" : "recentemente";
                body = actionLabel(lang,
                        "Your practice location \"" + tenantId + "\" has had no owner or staff sign-in " + inactiveEn + ". Sign in to keep it active, or download your configuration before it is hidden" + whenEn + ".",
                        "Tu local de pruebas \"" + tenantId + "\" no ha tenido accesos de propietario ni de personal " + inactiveEs + ". Inicia sesión para mantenerlo activo o descarga tu configuración antes de que se oculte" + whenEs + ".",
                        "O seu espaço de testes \"" + tenantId + "\" não teve acessos de proprietário nem de equipa " + inactivePt + ". Inicie sessão para o manter ativo ou descarregue a sua configuração antes de ser ocultado" + whenPt + ".");
            }
            case "SANDBOX_PRUNE_PROMOTE_WARN1" -> {
                subject = actionLabel(lang,
                        "FastBite Sandbox — Reminder to go to production for " + tenantId,
                        "FastBite Sandbox — Recordatorio para pasar a producción: " + tenantId,
                        "FastBite Sandbox — Lembrete para passar para produção: " + tenantId);
                String ageEn = !days.isEmpty() ? days + " days" : "a while";
                String ageEs = !days.isEmpty() ? days + " días" : "un tiempo";
                String agePt = !days.isEmpty() ? days + " dias" : "algum tempo";
                String deadlineEn = !date.isEmpty() ? " (choice date: " + date + ")" : "";
                String deadlineEs = !date.isEmpty() ? " (fecha límite: " + date + ")" : "";
                String deadlinePt = !date.isEmpty() ? " (data limite: " + date + ")" : "";
                body = actionLabel(lang,
                        "Your practice location \"" + tenantId + "\" has been in sandbox for " + ageEn + " without moving to production" + deadlineEn + ". Remember you can move to production at any time or download your configuration.",
                        "Tu local de pruebas \"" + tenantId + "\" lleva " + ageEs + " en el entorno de pruebas sin pasar a producción" + deadlineEs + ". Recuerda que puedes pasar a producción en cualquier momento o descargar tu configuración.",
                        "O seu espaço de testes \"" + tenantId + "\" está há " + agePt + " no ambiente de testes sem passar para produção" + deadlinePt + ". Lembre-se de que pode passar para produção a qualquer momento ou descarregar a sua configuração.");
            }
            case "SANDBOX_PRUNE_PROMOTE_WARN2" -> {
                subject = actionLabel(lang,
                        "FastBite Sandbox — Final reminder for " + tenantId,
                        "FastBite Sandbox — Último recordatorio para " + tenantId,
                        "FastBite Sandbox — Último lembrete para " + tenantId);
                String deadlineEn = !date.isEmpty() ? " on " + date : " soon";
                String deadlineEs = !date.isEmpty() ? " el " + date : " pronto";
                String deadlinePt = !date.isEmpty() ? " em " + date : " em breve";
                body = actionLabel(lang,
                        "Your practice location \"" + tenantId + "\" is approaching the sandbox time limit" + deadlineEn + " without moving to production. Choose \"Go to production\" soon or download your configuration.",
                        "Tu local de pruebas \"" + tenantId + "\" se acerca al límite de tiempo del entorno de pruebas" + deadlineEs + " sin pasar a producción. Elige «Pasar a producción» pronto o descarga tu configuración.",
                        "O seu espaço de testes \"" + tenantId + "\" aproxima-se do limite de tempo do ambiente de testes" + deadlinePt + " sem passar para produção. Escolha «Passar para produção» em breve ou descarregue a sua configuração.");
            }
            case "SANDBOX_PRUNE_HIDDEN" -> {
                subject = actionLabel(lang,
                        "FastBite Sandbox — Location hidden: " + tenantId,
                        "FastBite Sandbox — Local ocultado: " + tenantId,
                        "FastBite Sandbox — Local ocultado: " + tenantId);
                String undoUntilEn = !date.isEmpty() ? " until " + date : (!undo.isEmpty() ? " for " + undo + " days" : "");
                String undoUntilEs = !date.isEmpty() ? " hasta el " + date : (!undo.isEmpty() ? " durante " + undo + " días" : "");
                String undoUntilPt = !date.isEmpty() ? " até " + date : (!undo.isEmpty() ? " durante " + undo + " dias" : "");
                body = actionLabel(lang,
                        "Your practice location \"" + tenantId + "\" has been hidden for sandbox cleanup. You can still restore it from your owner console" + undoUntilEn + " before permanent deletion, or download your configuration after restoring.",
                        "Tu local de pruebas \"" + tenantId + "\" se ha ocultado por limpieza del entorno de pruebas. Todavía puedes restaurarlo desde tu panel de propietario" + undoUntilEs + " antes del borrado definitivo, o descargar tu configuración.",
                        "O seu espaço de testes \"" + tenantId + "\" foi ocultado para limpeza do ambiente de testes. Ainda pode restaurá-lo no painel de proprietário" + undoUntilPt + " antes da eliminação definitiva, ou descarregar a sua configuração.");
            }
            case "SANDBOX_PRUNE_LIVE_DROPPED" -> {
                action = actionLabel(lang, "Open sandbox", "Abrir sandbox", "Abrir sandbox");
                subject = actionLabel(lang,
                        "FastBite Sandbox — Practice copy put to sleep: " + tenantId,
                        "FastBite Sandbox — Copia de pruebas en reposo: " + tenantId,
                        "FastBite Sandbox — Cópia de testes em repouso: " + tenantId);
                String inactiveEn = !days.isEmpty() ? "for " + days + " days" : "for a while";
                String inactiveEs = !days.isEmpty() ? "durante " + days + " días" : "durante un tiempo";
                String inactivePt = !days.isEmpty() ? "há " + days + " dias" : "há algum tempo";
                body = actionLabel(lang,
                        "Your sandbox copy of \"" + tenantId + "\" had no activity " + inactiveEn + " and no unpromoted changes, so we freed its space. Your live production restaurant is untouched. The next time you open the sandbox, we will rebuild it automatically from your current production setup.",
                        "Tu copia de pruebas de \"" + tenantId + "\" no ha tenido actividad " + inactiveEs + " ni cambios pendientes de pasar a producción, por lo que hemos liberado su espacio. Tu restaurante en producción no se ha tocado. La próxima vez que abras el sandbox, lo reconstruiremos automáticamente a partir de tu configuración actual de producción.",
                        "A sua cópia de testes de \"" + tenantId + "\" não teve atividade " + inactivePt + " nem alterações pendentes para produção, pelo que libertámos o espaço. O seu restaurante em produção não foi alterado. Da próxima vez que abrir o sandbox, iremos reconstruí-lo automaticamente a partir da sua configuração atual de produção.");
            }
            case "SANDBOX_PRUNE_LIVE_ARCHIVED" -> {
                subject = actionLabel(lang,
                        "FastBite Sandbox — Practice copy archived: " + tenantId,
                        "FastBite Sandbox — Copia de pruebas archivada: " + tenantId,
                        "FastBite Sandbox — Cópia de testes arquivada: " + tenantId);
                String keepEn = !date.isEmpty() ? " until " + date : (!months.isEmpty() ? " for " + months + " months" : "");
                String keepEs = !date.isEmpty() ? " hasta el " + date : (!months.isEmpty() ? " durante " + months + " meses" : "");
                String keepPt = !date.isEmpty() ? " até " + date : (!months.isEmpty() ? " durante " + months + " meses" : "");
                body = actionLabel(lang,
                        "Your sandbox copy of \"" + tenantId + "\" was idle with unpromoted changes, so we archived it safely" + keepEn + ". Your live production restaurant is untouched. Opening the sandbox at any time brings it back just as you left it, or you can download your archived configuration below.",
                        "Tu copia de pruebas de \"" + tenantId + "\" llevaba tiempo inactiva con cambios pendientes de pasar a producción, así que la hemos archivado de forma segura" + keepEs + ". Tu restaurante en producción no se ha tocado. Al abrir el sandbox en cualquier momento volverá tal como lo dejaste, o puedes descargar tu configuración archivada más abajo.",
                        "A sua cópia de testes de \"" + tenantId + "\" esteve inativa com alterações pendentes para produção, pelo que a arquivámos em segurança" + keepPt + ". O seu restaurante em produção não foi alterado. Ao abrir o sandbox em qualquer momento, volta tal como o deixou, ou pode descarregar a configuração arquivada abaixo.");
            }
            default -> {
                subject = actionLabel(lang,
                        "FastBite Sandbox — Action required: Go to production for " + tenantId,
                        "FastBite Sandbox — Acción necesaria: Pasar a producción para " + tenantId,
                        "FastBite Sandbox — Ação necessária: Passar para produção para " + tenantId);
                String hideWhenEn = !date.isEmpty() ? " on " + date : (!grace.isEmpty() ? " in " + grace + " days" : " soon");
                String hideWhenEs = !date.isEmpty() ? " el " + date : (!grace.isEmpty() ? " en " + grace + " días" : " pronto");
                String hideWhenPt = !date.isEmpty() ? " em " + date : (!grace.isEmpty() ? " dentro de " + grace + " dias" : " em breve");
                String undoEn = !undo.isEmpty() ? " (with a " + undo + "-day undo window before permanent deletion)" : "";
                String undoEs = !undo.isEmpty() ? " (con " + undo + " días para deshacer antes del borrado definitivo)" : "";
                String undoPt = !undo.isEmpty() ? " (com " + undo + " dias para anular antes da eliminação definitiva)" : "";
                body = actionLabel(lang,
                        "Your practice location \"" + tenantId + "\" has reached the sandbox period limit. Choose \"Go to production\" (your trial starts then) or download your configuration; otherwise it will be hidden" + hideWhenEn + undoEn + ".",
                        "Tu local de pruebas \"" + tenantId + "\" ha alcanzado el límite del periodo de pruebas. Elige «Pasar a producción» (entonces comienza tu prueba) o descarga tu configuración; de lo contrario se ocultará" + hideWhenEs + undoEs + ".",
                        "O seu espaço de testes \"" + tenantId + "\" atingiu o limite do período de testes. Escolha «Passar para produção» (o seu período de experiência começa então) ou descarregue a sua configuração; caso contrário será ocultado" + hideWhenPt + undoPt + ".");
            }
        }
        send("sandbox-pruning", email, subject, body + "\n\n" + action + ":\n" + downloadLink, body, downloadLink, action, lang);
    }
    private static String payloadParam(String payload, String key, String fallback) {
        if (payload == null || payload.isBlank()) {
            return fallback;
        }
        String prefix = key + "=";
        for (String part : payload.split(";")) {
            if (part.startsWith(prefix)) {
                return part.substring(prefix.length()).strip();
            }
        }
        return fallback;
    }
    private void send(String kind, String email, String subject, String plain, String body, String link, String action, String language) {
        String heading = switch (kind) {
            case "owner-verification" -> actionLabel(language, "Verify your email", "Verifica tu correo", "Confirme o seu email");
            case "owner-email-notice" -> actionLabel(language, "Your email was changed", "Tu correo ha cambiado", "O seu email foi alterado");
            default -> null;
        };
        renderer.send(sender, from, email, kind, language, subject, heading, plain, body, link, action);
    }
    private static String actionLabel(String language, String en, String es, String pt) {
        return switch (language == null ? "en" : language) { case "es" -> es; case "pt" -> pt; default -> en; };
    }
}

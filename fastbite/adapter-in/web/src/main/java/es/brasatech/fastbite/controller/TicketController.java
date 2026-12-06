package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.application.fiscal.FiscalProfileService;
import es.brasatech.fastbite.application.fiscal.FiscalTicketService;
import es.brasatech.fastbite.config.RequiresVerifactuAuthorization;
import es.brasatech.fastbite.domain.exception.LocalizedRejection;
import es.brasatech.fastbite.domain.fiscal.CustomerCorrectionReason;
import es.brasatech.fastbite.domain.fiscal.FiscalTicket;
import es.brasatech.fastbite.domain.fiscal.PaymentMethod;
import es.brasatech.fastbite.dto.counter.InvoiceDetails;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tickets at the counter: taking payment (which issues the ticket), printing, the list of the
 * day's tickets, full invoices on request and refunds.
 */
@Controller
@RequiredArgsConstructor
public class TicketController {

    /** Roles that may refund: giving money back is a manager's decision. */
    private static final Set<String> REFUNDERS = Set.of("ROLE_ADMIN", "ROLE_MANAGER", "ROLE_OWNER");

    private final FiscalTicketService tickets;
    private final FiscalProfileService fiscalProfiles;
    private final es.brasatech.fastbite.application.verifactu.VerifactuService verifactu;
    private final org.springframework.context.MessageSource messageSource;

    /** Payment of one or more orders at the counter. */
    public record SettleRequest(List<String> orderIds, String paymentMethod, BigDecimal cashReceived,
            InvoiceDetails invoice) {
    }

    public record RefundRequest(String reason) {
    }

    public record CancelRequest(String reason) {
    }

    /**
     * The corrected customer, as on a full invoice, and why it is corrected.
     *
     * @param reason the {@link es.brasatech.fastbite.domain.fiscal.CustomerCorrectionReason.Code} chosen
     * @param note   what the manager adds; required for OTHER
     */
    public record CorrectRecipientRequest(String taxId, String country, String name, String address, String idType,
            String reason, String note) {

        InvoiceDetails invoice() {
            return new InvoiceDetails(taxId, country, name, address, idType);
        }
    }

    @ResponseBody
    @RequiresVerifactuAuthorization
    @PostMapping("/counter/api/settle")
    public Map<String, Object> settle(@RequestBody SettleRequest request, Authentication user) {
        FiscalTicket ticket = tickets.settle(request.orderIds(),
                FiscalTicketService.Payment.of(PaymentMethod.of(request.paymentMethod()), request.cashReceived()),
                request.invoice() == null ? null : request.invoice().toRecipient(), user.getName());
        return summary(ticket);
    }

    @ResponseBody
    @RequiresVerifactuAuthorization
    @PostMapping("/counter/api/tickets/{ticketId}/invoice")
    public Map<String, Object> invoice(@PathVariable String ticketId, @RequestBody InvoiceDetails request,
            Authentication user) {
        return summary(tickets.replace(ticketId, request.toRecipient(), user.getName()));
    }

    @ResponseBody
    @RequiresVerifactuAuthorization
    @PostMapping("/counter/api/tickets/{ticketId}/refund")
    public Map<String, Object> refund(@PathVariable String ticketId, @RequestBody RefundRequest request,
            Authentication user) {
        if (!mayRefund(user)) {
            throw new LocalizedRejection("ticket.error.refundRole", "Only a manager can refund tickets");
        }
        return summary(tickets.refund(ticketId, request.reason(), user.getName()));
    }

    /**
     * Corrects the customer of a full invoice with a corrective invoice by substitution. Like a refund,
     * it issues a corrective invoice, so it is a manager's decision.
     */
    @ResponseBody
    @RequiresVerifactuAuthorization
    @PostMapping("/counter/api/tickets/{ticketId}/correct-recipient")
    public Map<String, Object> correctRecipient(@PathVariable String ticketId, @RequestBody CorrectRecipientRequest request,
            Authentication user) {
        if (!mayRefund(user)) {
            throw new LocalizedRejection("ticket.error.correctRole", "Only a manager can correct an invoice");
        }
        return summary(tickets.correctRecipient(ticketId, request.invoice().toRecipient(), request.reason(),
                request.note(), user.getName()));
    }

    /**
     * Cancels a sale ticket issued by mistake, when there was no sale, on the day it was issued.
     * Like a refund, it is a manager's decision.
     */
    @ResponseBody
    @RequiresVerifactuAuthorization
    @PostMapping("/counter/api/tickets/{ticketId}/cancel")
    public Map<String, Object> cancel(@PathVariable String ticketId, @RequestBody CancelRequest request,
            Authentication user, java.util.Locale locale) {
        if (!mayRefund(user)) {
            throw new LocalizedRejection("ticket.error.cancelRole", "Only a manager can cancel tickets");
        }
        var result = tickets.cancel(ticketId, request.reason(), user.getName());
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ticketId", result.cancellation().ticketId());
        response.put("ordersMissing", result.ordersMissing());
        if (result.ordersMissing()) {
            String fullNumber = tickets.findById(ticketId).map(FiscalTicket::fullNumber).orElse(ticketId);
            response.put("notice", messageSource.getMessage("tickets.done.cancel.noOrders", new Object[]{fullNumber}, locale));
        }
        tickets.findById(ticketId).ifPresent(ticket -> response.put("fullNumber", ticket.fullNumber()));
        return response;
    }

    /** The ticket as printed; the counter loads it into a hidden frame and prints it. */
    @GetMapping({"/{tenantId}/counter/tickets/{ticketId}", "/counter/tickets/{ticketId}"})
    public String print(@PathVariable String ticketId, Model model) {
        if (!model.containsAttribute("guestTicket")) model.addAttribute("guestTicket", false);
        FiscalTicket ticket = tickets.findById(ticketId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        model.addAttribute("ticket", ticket);
        tickets.cancellation(ticket.id()).ifPresent(cancellation -> model.addAttribute("cancellation", cancellation));
        // Drawn here, not in the browser: the printed QR must not depend on a script or a network
        verifactu.findForTicket(ticket.id()).ifPresent(record -> {
            model.addAttribute("verifactu", record);
            model.addAttribute("qrSvg", es.brasatech.fastbite.service.QrSvg.of(record.qrUrl(), "QR tributario"));
        });
        return "fastfood/ticket";
    }

    /** The tickets of a day, with what can still be done with each. */
    @GetMapping({"/{tenantId}/counter/tickets", "/counter/tickets"})
    public String list(@PathVariable(required = false) String tenantId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) String correct, Authentication user, Model model) {
        LocalDate day = date != null ? date : tickets.today();
        List<FiscalTicket> issued = tickets.issuedOn(day);
        Map<String, String> correctedBy = new LinkedHashMap<>();
        issued.stream().filter(ticket -> ticket.corrects() != null)
                .forEach(ticket -> correctedBy.put(ticket.corrects().ticketId(), ticket.fullNumber()));
        // Invoices replaced by a customer correction show it, with its reason, who and when
        Map<String, FiscalTicket> substitutedBy = FiscalTicket.substitutions(issued);
        // Corrections issued on a later day still change what can be done with an earlier ticket
        issued.stream().filter(ticket -> !correctedBy.containsKey(ticket.id())).forEach(ticket -> {
            List<FiscalTicket> later = tickets.corrections(ticket.id());
            later.stream().findFirst().ifPresent(correction -> correctedBy.put(ticket.id(), correction.fullNumber()));
            later.stream().filter(FiscalTicket::customerCorrection).findFirst()
                    .ifPresent(correction -> substitutedBy.put(ticket.id(), correction));
        });

        Map<String, es.brasatech.fastbite.domain.fiscal.TicketCancellation> cancelled = new LinkedHashMap<>();
        issued.forEach(ticket -> tickets.cancellation(ticket.id()).ifPresent(c -> cancelled.put(ticket.id(), c)));

        // The same totals as the end-of-day report
        var report = tickets.dayReport(day);
        model.addAttribute("day", day);
        model.addAttribute("today", tickets.today());
        model.addAttribute("tickets", issued.reversed());
        model.addAttribute("correctedBy", correctedBy);
        model.addAttribute("substitutedBy", substitutedBy);
        model.addAttribute("cancelled", cancelled);
        model.addAttribute("methods", report.methods());
        model.addAttribute("net", report.net());
        model.addAttribute("tips", report.tips());
        model.addAttribute("training", tickets.training());
        model.addAttribute("mayRefund", mayRefund(user));
        model.addAttribute("correctionReasons", CustomerCorrectionReason.Code.values());
        model.addAttribute("correctionNoteMax", CustomerCorrectionReason.NOTE_MAX);
        // Opened from the owner console's refused records: the correction form opens by itself
        if (correct != null && mayRefund(user)) {
            model.addAttribute("correctTicket", correct);
        }
        model.addAttribute("handlesTill", DayReportController.handlesTill(user));
        model.addAttribute("tenantPrefix", tenantId != null ? "/" + tenantId : "");
        model.addAttribute(GuestPages.RESTAURANT_NAME, GuestPages.restaurantName(fiscalProfiles));
        return "fastfood/tickets";
    }

    private static boolean mayRefund(Authentication user) {
        return user != null && user.getAuthorities().stream().map(GrantedAuthority::getAuthority).anyMatch(REFUNDERS::contains);
    }

    static Map<String, Object> summary(FiscalTicket ticket) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ticketId", ticket.id());
        result.put("fullNumber", ticket.fullNumber());
        result.put("kind", ticket.kind().name());
        result.put("total", ticket.total());
        result.put("change", ticket.change());
        result.put("training", ticket.training());
        return result;
    }
}

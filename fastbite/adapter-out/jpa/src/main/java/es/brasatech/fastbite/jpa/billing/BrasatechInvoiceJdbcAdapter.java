package es.brasatech.fastbite.jpa.billing;

import es.brasatech.fastbite.application.billing.BrasatechInvoiceStore;
import es.brasatech.fastbite.application.verifactu.VerifactuRepository;
import es.brasatech.fastbite.application.verifactu.VerifactuSubmitter;
import es.brasatech.fastbite.domain.billing.BrasatechInvoice;
import es.brasatech.fastbite.domain.tenant.SubscriptionInvoicePaidEvent;
import es.brasatech.fastbite.domain.verifactu.VerifactuRecord;
import es.brasatech.fastbite.domain.verifactu.VerifactuStatus;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Brasatech's invoices and VERI*FACTU chain in the platform schema, with plain JDBC. Its
 * transactions are its own ({@link DataSourceTransactionManager}, not a bean, so the JPA
 * transaction manager stays the application's only one); every statement names the {@code public}
 * schema, so it is right on any pooled connection. Every parameter has a typed column to compare
 * with: no untyped bare {@code ?} (PostgreSQL 16 refuses them).
 */
@Component
public class BrasatechInvoiceJdbcAdapter implements BrasatechInvoiceStore {

    private static final String COLUMNS = "id, source_id, stripe_invoice_id, invoice_type, series, seq_number, full_number, "
            + "issued_local, issued_offset, tenant_id, owner_username, issuer_nif, issuer_name, issuer_address, "
            + "recipient_nif, recipient_name, recipient_address, simplified_reason, description, period_start, "
            + "period_end, base_cents, vat_cents, total_cents, vat_rate, vat_assumed, currency, corrects_id, "
            + "corrects_number, corrects_issue_date, corrects_type, correction_reason, test_environment";

    /** The answer to the invoice's latest record, read with the invoice. */
    private static final String STATUS = ", (SELECT r.status FROM public.brasatech_verifactu_records r WHERE r.invoice_id = i.id "
            + "ORDER BY r.sequence_number DESC FETCH FIRST 1 ROWS ONLY) AS aeat_status"
            + ", (SELECT r.last_error FROM public.brasatech_verifactu_records r WHERE r.invoice_id = i.id "
            + "ORDER BY r.sequence_number DESC FETCH FIRST 1 ROWS ONLY) AS aeat_error";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final Records records = new Records();

    public BrasatechInvoiceJdbcAdapter(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @Override
    public TransactionOperations transactions() {
        return transactions;
    }

    @Override
    public VerifactuRepository records() {
        return records;
    }

    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("This operation must run inside the store's transaction");
        }
    }

    // ----- invoices -----

    @Override
    public Optional<BrasatechInvoice> findById(String id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM public.brasatech_invoices i WHERE id = ?", INVOICE, id)
                .stream().findFirst();
    }

    @Override
    public Optional<BrasatechInvoice> findBySource(String sourceId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM public.brasatech_invoices i WHERE source_id = ?", INVOICE, sourceId)
                .stream().findFirst();
    }

    @Override
    public int nextNumber(String series) {
        requireTransaction();
        for (int attempt = 0; attempt < 3; attempt++) {
            // The update locks the series row until the transaction ends: numbers are taken one at a time
            if (jdbc.update("UPDATE public.brasatech_invoice_series SET last_number = last_number + 1 WHERE series = ?",
                    series) == 1) {
                Integer number = jdbc.queryForObject(
                        "SELECT last_number FROM public.brasatech_invoice_series WHERE series = ?", Integer.class, series);
                return number == null ? 1 : number;
            }
            // The series' first number; a concurrent first insert loses the race and updates instead. The
            // savepoint keeps the transaction usable on PostgreSQL after the duplicate key.
            Boolean inserted = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection -> {
                java.sql.Savepoint savepoint = connection.setSavepoint();
                try (var insert = connection.prepareStatement(
                        "INSERT INTO public.brasatech_invoice_series (series, last_number) VALUES (?, 1)")) {
                    insert.setString(1, series);
                    insert.executeUpdate();
                    connection.releaseSavepoint(savepoint);
                    return true;
                } catch (SQLException e) {
                    if (e.getSQLState() == null || !e.getSQLState().startsWith("23")) throw e;
                    connection.rollback(savepoint);
                    return false;
                }
            });
            if (Boolean.TRUE.equals(inserted)) {
                return 1;
            }
        }
        throw new IllegalStateException("Could not take a number of series " + series);
    }

    @Override
    public void insert(BrasatechInvoice invoice, Instant createdAt) {
        requireTransaction();
        BrasatechInvoice.Party to = invoice.recipient();
        BrasatechInvoice.Correction corrects = invoice.corrects();
        // A savepoint keeps the transaction usable after a duplicate key (PostgreSQL aborts it otherwise),
        // so the duplicate can be told apart: the same Stripe source again, or a real numbering fault
        jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
            java.sql.Savepoint savepoint = connection.setSavepoint();
            try {
                jdbc.update("INSERT INTO public.brasatech_invoices (" + COLUMNS + ", created_at) VALUES "
                                + "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        invoice.id(), invoice.sourceId(), invoice.stripeInvoiceId(), invoice.invoiceType(), invoice.series(),
                        invoice.number(), invoice.fullNumber(), Timestamp.valueOf(invoice.issuedAt().toLocalDateTime()),
                        invoice.issuedAt().getOffset().getId(), invoice.tenantId(), invoice.ownerUsername(),
                        invoice.issuer().nif(), invoice.issuer().name(), invoice.issuer().address(),
                        to == null ? null : to.nif(), to == null ? null : to.name(), to == null ? null : to.address(),
                        cut(invoice.simplifiedReason(), 200), cut(invoice.description(), 200), date(invoice.periodStart()),
                        date(invoice.periodEnd()), invoice.baseCents(), invoice.vatCents(), invoice.totalCents(),
                        invoice.vatRate(), invoice.vatAssumed(), invoice.currency(),
                        corrects == null ? null : corrects.invoiceId(), corrects == null ? null : corrects.fullNumber(),
                        corrects == null ? null : date(corrects.issuedOn()), corrects == null ? null : corrects.invoiceType(),
                        corrects == null ? null : cut(corrects.reason(), 200), invoice.testEnvironment(),
                        Timestamp.from(createdAt));
                connection.releaseSavepoint(savepoint);
            } catch (DuplicateKeyException duplicate) {
                connection.rollback(savepoint);
                if (findBySource(invoice.sourceId()).isPresent()) {
                    throw new AlreadyIssuedException(invoice.sourceId());
                }
                throw duplicate;
            }
            return null;
        });
    }

    @Override
    public void enqueueMail(BrasatechInvoice invoice, Instant now) {
        requireTransaction();
        List<String[]> owner = invoice.ownerUsername() == null ? List.of() : jdbc.query(
                "SELECT email, COALESCE(account_language, 'es') FROM public.users WHERE username = ? AND active = TRUE "
                        + "AND email IS NOT NULL AND email_verified_at IS NOT NULL",
                (rs, n) -> new String[]{rs.getString(1), rs.getString(2)}, invoice.ownerUsername());
        if (owner.isEmpty()) {
            return;
        }
        long time = now.toEpochMilli();
        jdbc.update("INSERT INTO public.account_email_outbox (id, purpose, subject_type, subject_id, tenant_id, language, "
                        + "recipient_email, payload, state, attempts, available_at, created_at) "
                        + "VALUES (?, 'BRASATECH_INVOICE', 'INVOICE', ?, ?, ?, ?, ?, 'PENDING', 0, ?, ?)",
                UUID.randomUUID().toString(), invoice.id(), invoice.tenantId(), owner.getFirst()[1], owner.getFirst()[0],
                invoice.fullNumber(), time, time);
    }

    @Override
    public Optional<RefundState> lockForCorrection(String stripeInvoiceId) {
        requireTransaction();
        List<String> ids = jdbc.queryForList("SELECT id FROM public.brasatech_invoices WHERE stripe_invoice_id = ? "
                + "AND corrects_id IS NULL FOR UPDATE", String.class, stripeInvoiceId);
        if (ids.isEmpty()) {
            return Optional.empty();
        }
        return jdbc.query("SELECT " + COLUMNS + ", charge_refunded_cents, credit_note_refund_cents, credit_note_total_cents "
                + "FROM public.brasatech_invoices i WHERE id = ?", (rs, n) -> new RefundState(INVOICE.mapRow(rs, n),
                rs.getLong("charge_refunded_cents"), rs.getLong("credit_note_refund_cents"),
                rs.getLong("credit_note_total_cents")), ids.getFirst()).stream().findFirst();
    }

    @Override
    public void saveRefundState(RefundState state) {
        requireTransaction();
        jdbc.update("UPDATE public.brasatech_invoices SET charge_refunded_cents = ?, credit_note_refund_cents = ?, "
                        + "credit_note_total_cents = ? WHERE id = ?", state.chargeRefundedCents(),
                state.creditNoteRefundCents(), state.creditNoteTotalCents(), state.invoice().id());
    }

    @Override
    public boolean addCreditNote(String creditNoteId, String invoiceId, long totalCents, long refundCents, Instant at) {
        requireTransaction();
        // Serialised by the invoice's row lock: a redelivered credit note finds its row here
        Integer seen = jdbc.queryForObject("SELECT COUNT(*) FROM public.brasatech_invoice_credit_notes WHERE credit_note_id = ?",
                Integer.class, creditNoteId);
        if (seen != null && seen > 0) {
            return false;
        }
        jdbc.update("INSERT INTO public.brasatech_invoice_credit_notes (credit_note_id, invoice_id, total_cents, refund_cents, "
                + "created_at) VALUES (?, ?, ?, ?, ?)", creditNoteId, invoiceId, totalCents, refundCents, Timestamp.from(at));
        return true;
    }

    @Override
    public List<BrasatechInvoice> correctionsOf(String invoiceId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM public.brasatech_invoices i WHERE corrects_id = ? "
                + "ORDER BY issued_local, seq_number", INVOICE, invoiceId);
    }

    @Override
    public List<Listed> list(int offset, int limit) {
        return jdbc.query("SELECT " + COLUMNS + STATUS + " FROM public.brasatech_invoices i "
                + "ORDER BY issued_local DESC, full_number DESC OFFSET ? ROWS FETCH NEXT ? ROWS ONLY", LISTED,
                Math.max(0, offset), Math.max(1, Math.min(limit, 200)));
    }

    @Override
    public int count() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM public.brasatech_invoices", Integer.class);
        return count == null ? 0 : count;
    }

    @Override
    public List<Listed> listForLocation(String tenantId) {
        return jdbc.query("SELECT " + COLUMNS + STATUS + " FROM public.brasatech_invoices i WHERE tenant_id = ? "
                + "ORDER BY issued_local DESC, full_number DESC FETCH FIRST 200 ROWS ONLY", LISTED, tenantId);
    }

    // ----- unmatched invoices -----

    private static final String UNMATCHED = "SELECT invoice_id, subscription_id, amount_paid_cents, currency, received_at, "
            + "reason, stripe_event_id, customer_id, customer_email, customer_name, tenant_hint, total_cents, tax_cents, "
            + "paid_at, period_start, period_end, description, assigned_tenant_id, assigned_by, assigned_at, "
            + "brasatech_invoice_id FROM public.stripe_unmatched_invoices";

    @Override
    public List<Unmatched> unmatched(int limit) {
        return jdbc.query(UNMATCHED + " ORDER BY CASE WHEN assigned_at IS NULL THEN 0 ELSE 1 END, received_at DESC "
                + "FETCH FIRST ? ROWS ONLY", UNMATCHED_ROW, Math.max(1, Math.min(limit, 500)));
    }

    @Override
    public Optional<Unmatched> findUnmatched(String stripeInvoiceId) {
        return jdbc.query(UNMATCHED + " WHERE invoice_id = ?", UNMATCHED_ROW, stripeInvoiceId).stream().findFirst();
    }

    @Override
    public Optional<Unmatched> lockUnmatched(String stripeInvoiceId) {
        requireTransaction();
        return jdbc.query(UNMATCHED + " WHERE invoice_id = ? FOR UPDATE", UNMATCHED_ROW, stripeInvoiceId).stream().findFirst();
    }

    @Override
    public boolean markUnmatchedAssigned(String stripeInvoiceId, String tenantId, String admin, String invoiceId,
            Instant at) {
        requireTransaction();
        return jdbc.update("UPDATE public.stripe_unmatched_invoices SET assigned_tenant_id = ?, assigned_by = ?, "
                        + "assigned_at = ?, brasatech_invoice_id = ? WHERE invoice_id = ? AND assigned_at IS NULL",
                tenantId, admin, Timestamp.from(at), invoiceId, stripeInvoiceId) == 1;
    }

    @Override
    public boolean addPendingCorrection(String stripeInvoiceId, PendingCorrection change, Instant at) {
        requireTransaction();
        Integer seen = jdbc.queryForObject("SELECT COUNT(*) FROM public.brasatech_pending_corrections WHERE source_id = ?",
                Integer.class, change.sourceId());
        if (seen != null && seen > 0) {
            return false;
        }
        jdbc.update("INSERT INTO public.brasatech_pending_corrections (source_id, stripe_invoice_id, kind, total_cents, "
                        + "refund_cents, created_at) VALUES (?, ?, ?, ?, ?, ?)", change.sourceId(), stripeInvoiceId,
                change.kind(), change.totalCents(), change.refundCents(), Timestamp.from(at));
        return true;
    }

    @Override
    public List<PendingCorrection> pendingCorrections(String stripeInvoiceId) {
        return jdbc.query("SELECT source_id, kind, total_cents, refund_cents FROM public.brasatech_pending_corrections "
                        + "WHERE stripe_invoice_id = ? AND applied_at IS NULL ORDER BY created_at, id",
                (rs, n) -> new PendingCorrection(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4)),
                stripeInvoiceId);
    }

    @Override
    public void markPendingApplied(String sourceId, Instant at) {
        requireTransaction();
        jdbc.update("UPDATE public.brasatech_pending_corrections SET applied_at = ? WHERE source_id = ?",
                Timestamp.from(at), sourceId);
    }

    @Override
    public void keepUnmatched(SubscriptionInvoicePaidEvent event, String reason, Instant at) {
        insertUnmatched(jdbc, event, reason, at);
    }

    /** Keeps a paid invoice for an admin once; a second call for the same invoice changes nothing. */
    public static void insertUnmatched(JdbcTemplate jdbc, SubscriptionInvoicePaidEvent event, String reason, Instant at) {
        if (event == null || event.invoiceId() == null || event.invoiceId().isBlank()) {
            return;
        }
        try {
            jdbc.update("INSERT INTO public.stripe_unmatched_invoices (invoice_id, subscription_id, amount_paid_cents, currency, "
                            + "stripe_event_id, received_at, reason, customer_id, customer_email, customer_name, tenant_hint, "
                            + "total_cents, tax_cents, paid_at, period_start, period_end, description) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    event.invoiceId().strip(), nz(event.subscriptionId()), event.amountPaidCents(), nz(event.currency()),
                    nz(event.stripeEventId()), Timestamp.from(at), reason, event.customerId(),
                    cut(event.customerEmail(), 254), cut(event.customerName(), 200), cut(event.tenantId(), 64),
                    event.totalCents(), event.taxCents(), timestamp(event.paidAt()), timestamp(event.periodStart()),
                    timestamp(event.periodEnd()), cut(event.description(), 200));
        } catch (DuplicateKeyException kept) {
            // Kept before: a redelivered event
        }
    }

    private static final RowMapper<Unmatched> UNMATCHED_ROW = (rs, n) -> {
        Instant received = instant(rs, "received_at");
        long amount = rs.getLong("amount_paid_cents");
        long total = rs.getObject("total_cents") == null ? amount : rs.getLong("total_cents");
        Instant paidAt = instant(rs, "paid_at");
        var event = new SubscriptionInvoicePaidEvent(rs.getString("stripe_event_id"), rs.getString("invoice_id"),
                rs.getString("subscription_id"), rs.getString("customer_id"), rs.getString("tenant_hint"), null, amount,
                total, rs.getLong("tax_cents"), rs.getString("currency"), paidAt == null ? received : paidAt, null, null,
                rs.getString("customer_email"), rs.getString("customer_name"), null, total, rs.getString("description"),
                instant(rs, "period_start"), instant(rs, "period_end"));
        String reason = rs.getString("reason");
        return new Unmatched(rs.getString("invoice_id"), rs.getString("subscription_id"), amount, rs.getString("currency"),
                received, reason == null ? "NO_LOCATION" : reason, event, rs.getString("assigned_tenant_id"),
                rs.getString("assigned_by"), instant(rs, "assigned_at"), rs.getString("brasatech_invoice_id"));
    };

    // ----- mapping -----

    private static final RowMapper<BrasatechInvoice> INVOICE = (rs, n) -> {
        ZoneOffset offset = ZoneOffset.of(rs.getString("issued_offset"));
        OffsetDateTime issuedAt = OffsetDateTime.of(rs.getTimestamp("issued_local").toLocalDateTime(), offset);
        String recipientNif = rs.getString("recipient_nif");
        String correctsId = rs.getString("corrects_id");
        return new BrasatechInvoice(rs.getString("id"), rs.getString("source_id"), rs.getString("stripe_invoice_id"),
                rs.getString("invoice_type"), rs.getString("series"), rs.getInt("seq_number"), rs.getString("full_number"),
                issuedAt, rs.getString("tenant_id"), rs.getString("owner_username"),
                new BrasatechInvoice.Party(rs.getString("issuer_nif"), rs.getString("issuer_name"),
                        rs.getString("issuer_address")),
                recipientNif == null ? null : new BrasatechInvoice.Party(recipientNif, rs.getString("recipient_name"),
                        rs.getString("recipient_address")),
                rs.getString("simplified_reason"), rs.getString("description"), localDate(rs, "period_start"),
                localDate(rs, "period_end"), rs.getLong("base_cents"), rs.getLong("vat_cents"), rs.getLong("total_cents"),
                rs.getBigDecimal("vat_rate").setScale(2), rs.getBoolean("vat_assumed"), rs.getString("currency"),
                correctsId == null ? null : new BrasatechInvoice.Correction(correctsId, rs.getString("corrects_number"),
                        localDate(rs, "corrects_issue_date"), rs.getString("corrects_type"),
                        rs.getString("correction_reason")),
                rs.getBoolean("test_environment"));
    };

    private static final RowMapper<Listed> LISTED = (rs, n) -> {
        String status = rs.getString("aeat_status");
        return new Listed(INVOICE.mapRow(rs, n), status == null ? null : VerifactuStatus.valueOf(status),
                rs.getString("aeat_error"));
    };

    private static Date date(LocalDate date) {
        return date == null ? null : Date.valueOf(date);
    }

    private static LocalDate localDate(ResultSet rs, String column) throws SQLException {
        Date date = rs.getDate(column);
        return date == null ? null : date.toLocalDate();
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    private static String cut(String value, int max) {
        return value == null ? null : value.length() <= max ? value : value.substring(0, max);
    }

    // ----- Brasatech's VERI*FACTU chain -----

    private static final String RECORD_COLUMNS = "id, invoice_id, chain, sequence_number, invoice_type, issuer_nif, "
            + "issuer_name, invoice_number, issue_date, generated_local, generated_offset, tax_total, amount_total, "
            + "previous_issuer_nif, previous_invoice_number, previous_issue_date, previous_fingerprint, fingerprint, qr_url, "
            + "corrected_issuer_nif, corrected_invoice_number, corrected_issue_date, amends_record_id, "
            + "amends_after_rejection, cancellation, cancellation_without_record, training, status, attempts, last_error, "
            + "csv, submitted_at";

    private static final RowMapper<VerifactuRecord> RECORD = (rs, n) -> {
        ZoneOffset offset = ZoneOffset.of(rs.getString("generated_offset"));
        String previousFingerprint = rs.getString("previous_fingerprint");
        var previous = previousFingerprint == null ? null : new VerifactuRecord.Link(rs.getString("previous_issuer_nif"),
                rs.getString("previous_invoice_number"), localDate(rs, "previous_issue_date"), previousFingerprint);
        String correctedNumber = rs.getString("corrected_invoice_number");
        var corrected = correctedNumber == null ? null : new VerifactuRecord.Link(rs.getString("corrected_issuer_nif"),
                correctedNumber, localDate(rs, "corrected_issue_date"), null);
        String amends = rs.getString("amends_record_id");
        var amendment = amends == null ? null : new VerifactuRecord.Amendment(amends, rs.getBoolean("amends_after_rejection"));
        var cancellation = rs.getBoolean("cancellation")
                ? new VerifactuRecord.Cancellation(rs.getBoolean("cancellation_without_record")) : null;
        Timestamp submitted = rs.getTimestamp("submitted_at");
        var submission = new VerifactuRecord.Submission(VerifactuStatus.valueOf(rs.getString("status")),
                rs.getInt("attempts"), rs.getString("last_error"), rs.getString("csv"),
                submitted == null ? null : OffsetDateTime.of(submitted.toLocalDateTime(), offset));
        BigDecimal tax = rs.getBigDecimal("tax_total");
        BigDecimal amount = rs.getBigDecimal("amount_total");
        return new VerifactuRecord(rs.getString("id"), rs.getString("invoice_id"), rs.getString("chain"),
                rs.getInt("sequence_number"), rs.getString("invoice_type"), rs.getString("issuer_nif"),
                rs.getString("issuer_name"), rs.getString("invoice_number"), localDate(rs, "issue_date"),
                OffsetDateTime.of(rs.getTimestamp("generated_local").toLocalDateTime(), offset),
                tax.setScale(2), amount.setScale(2), previous, rs.getString("fingerprint"), rs.getString("qr_url"),
                corrected, amendment, cancellation, rs.getBoolean("training"), submission);
    };

    /** Brasatech's chain, through the same JDBC transactions as its invoices. */
    private final class Records implements VerifactuRepository {

        @Override
        public Optional<VerifactuRecord> lockChain(String chain) {
            requireTransaction();
            if (jdbc.update("UPDATE public.brasatech_verifactu_chain SET records = records WHERE chain = ?", chain) == 0) {
                jdbc.update("INSERT INTO public.brasatech_verifactu_chain (chain, last_record_id, records) VALUES (?, NULL, 0)",
                        chain);
                return Optional.empty();
            }
            List<String> last = jdbc.query("SELECT last_record_id FROM public.brasatech_verifactu_chain WHERE chain = ?",
                    (rs, n) -> rs.getString(1), chain);
            return last.isEmpty() || last.getFirst() == null ? Optional.empty() : findById(last.getFirst());
        }

        @Override
        public VerifactuRecord append(VerifactuRecord record) {
            requireTransaction();
            var previous = record.previous();
            var corrected = record.corrected();
            var amends = record.amends();
            jdbc.update("INSERT INTO public.brasatech_verifactu_records (" + RECORD_COLUMNS + ") VALUES "
                            + "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    record.id(), record.ticketId(), record.chain(), record.sequence(), record.invoiceType(),
                    record.issuerNif(), record.issuerName(), record.invoiceNumber(), date(record.issueDate()),
                    Timestamp.valueOf(record.generatedAt().toLocalDateTime()), record.generatedAt().getOffset().getId(),
                    record.taxTotal(), record.amountTotal(),
                    previous == null ? null : previous.issuerNif(), previous == null ? null : previous.invoiceNumber(),
                    previous == null ? null : date(previous.issueDate()), previous == null ? null : previous.fingerprint(),
                    record.fingerprint(), record.qrUrl(),
                    corrected == null ? null : corrected.issuerNif(), corrected == null ? null : corrected.invoiceNumber(),
                    corrected == null ? null : date(corrected.issueDate()),
                    amends == null ? null : amends.recordId(), amends == null ? null : amends.afterRejection(),
                    record.cancels(), record.cancels() ? record.cancellation().withoutPreviousRecord() : null,
                    record.training(), record.submission().status().name(), record.submission().attempts(),
                    record.submission().error(), record.submission().csv(), null);
            int moved = jdbc.update("UPDATE public.brasatech_verifactu_chain SET last_record_id = ?, records = records + 1 "
                    + "WHERE chain = ? AND records = ?", record.id(), record.chain(), record.sequence() - 1);
            if (moved != 1) {
                throw new IllegalStateException("Billing record " + record.sequence() + " does not follow the end of "
                        + "Brasatech's chain " + record.chain());
            }
            return record;
        }

        @Override
        public Optional<VerifactuRecord> findById(String recordId) {
            return jdbc.query("SELECT " + RECORD_COLUMNS + " FROM public.brasatech_verifactu_records WHERE id = ?", RECORD,
                    recordId).stream().findFirst();
        }

        @Override
        public Optional<VerifactuRecord> findByTicketId(String ticketId) {
            return jdbc.query("SELECT " + RECORD_COLUMNS + " FROM public.brasatech_verifactu_records WHERE invoice_id = ? "
                    + "ORDER BY sequence_number DESC FETCH FIRST 1 ROWS ONLY", RECORD, ticketId).stream().findFirst();
        }

        @Override
        public Optional<VerifactuRecord> findInChain(String chain, int sequence) {
            return jdbc.query("SELECT " + RECORD_COLUMNS + " FROM public.brasatech_verifactu_records WHERE chain = ? "
                    + "AND sequence_number = ?", RECORD, chain, sequence).stream().findFirst();
        }

        @Override
        public Optional<VerifactuRecord> findLast(String chain) {
            return jdbc.query("SELECT " + RECORD_COLUMNS + " FROM public.brasatech_verifactu_records WHERE chain = ? "
                    + "ORDER BY sequence_number DESC FETCH FIRST 1 ROWS ONLY", RECORD, chain).stream().findFirst();
        }

        @Override
        public List<VerifactuRecord> findPending(String chain, int limit) {
            return jdbc.query("SELECT " + RECORD_COLUMNS + " FROM public.brasatech_verifactu_records WHERE chain = ? "
                    + "AND status = 'PENDING' ORDER BY sequence_number FETCH FIRST ? ROWS ONLY", RECORD, chain, limit);
        }

        @Override
        public List<VerifactuRecord> findToAmend(String chain, int limit) {
            return jdbc.query("SELECT " + RECORD_COLUMNS + " FROM public.brasatech_verifactu_records WHERE chain = ? "
                    + "AND (status = 'REJECTED' OR (status = 'ACCEPTED_WITH_ERRORS' AND cancellation = FALSE)) "
                    + "ORDER BY sequence_number DESC FETCH FIRST ? ROWS ONLY", RECORD, chain, limit);
        }

        @Override
        public List<VerifactuRecord> findAll(String chain) {
            return jdbc.query("SELECT " + RECORD_COLUMNS + " FROM public.brasatech_verifactu_records WHERE chain = ? "
                    + "ORDER BY sequence_number", RECORD, chain);
        }

        @Override
        public void updateSubmission(String recordId, VerifactuRecord.Submission submission) {
            requireTransaction();
            String error = submission.error() == null ? null : cut(submission.error(), 500);
            int updated = jdbc.update("UPDATE public.brasatech_verifactu_records SET status = ?, attempts = ?, last_error = ?, "
                            + "csv = ?, submitted_at = ? WHERE id = ?", submission.status().name(), submission.attempts(),
                    error, submission.csv(),
                    submission.at() == null ? null : Timestamp.valueOf(submission.at().toLocalDateTime()), recordId);
            if (updated != 1) {
                throw new IllegalArgumentException("Billing record " + recordId + " not found");
            }
        }

        @Override
        public Map<VerifactuStatus, Long> countByStatus(String chain) {
            Map<VerifactuStatus, Long> counts = new EnumMap<>(VerifactuStatus.class);
            jdbc.query("SELECT status, COUNT(*) FROM public.brasatech_verifactu_records WHERE chain = ? GROUP BY status",
                    rs -> {
                        counts.put(VerifactuStatus.valueOf(rs.getString(1)), rs.getLong(2));
                    }, chain);
            return counts;
        }

        @Override
        public VerifactuSubmitter.Installation installation(String chain, String newNumber, boolean multipleBillings) {
            requireTransaction();
            List<VerifactuSubmitter.Installation> rows = jdbc.query("SELECT installation_number, multiple_billings FROM "
                    + "public.brasatech_verifactu_installations WHERE chain = ?",
                    (rs, n) -> new VerifactuSubmitter.Installation(rs.getString(1), rs.getBoolean(2)), chain);
            if (rows.isEmpty()) {
                jdbc.update("INSERT INTO public.brasatech_verifactu_installations (chain, installation_number, "
                        + "multiple_billings) VALUES (?, ?, ?)", chain, newNumber, multipleBillings);
                return new VerifactuSubmitter.Installation(newNumber, multipleBillings);
            }
            return rows.getFirst();
        }

        @Override
        public boolean claimSubmission(String chain, Instant claimedAt) {
            requireTransaction();
            return jdbc.update("UPDATE public.brasatech_verifactu_chain SET claimed_at = ? WHERE chain = ? "
                            + "AND (claimed_at IS NULL OR claimed_at < ?)", claimedAt.toEpochMilli(), chain,
                    claimedAt.minus(CLAIM_LEASE).toEpochMilli()) == 1;
        }

        @Override
        public boolean holdsSubmissionLease(String chain, Instant claimedAt) {
            Integer held = jdbc.queryForObject("SELECT COUNT(*) FROM public.brasatech_verifactu_chain WHERE chain = ? "
                    + "AND claimed_at = ?", Integer.class, chain, claimedAt.toEpochMilli());
            return held != null && held > 0;
        }

        @Override
        public void releaseSubmission(String chain, Instant claimedAt) {
            jdbc.update("UPDATE public.brasatech_verifactu_chain SET claimed_at = NULL WHERE chain = ? AND claimed_at = ?",
                    chain, claimedAt.toEpochMilli());
        }
    }
}

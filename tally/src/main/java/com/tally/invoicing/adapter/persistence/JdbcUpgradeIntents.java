package com.tally.invoicing.adapter.persistence;

import com.tally.invoicing.domain.TaxQuote;
import com.tally.invoicing.domain.UpgradeIntent;
import com.tally.invoicing.domain.UpgradeIntents;
import com.tally.shared.Money;
import com.tally.shared.Ratio;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** {@link UpgradeIntents} over {@code invoicing.upgrade_intent} (V47). */
@Component
class JdbcUpgradeIntents implements UpgradeIntents {

    private final JdbcTemplate jdbc;

    JdbcUpgradeIntents(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean place(UpgradeIntent intent) {
        TaxQuote tax = intent.tax();
        boolean zero = tax.equals(TaxQuote.zero());
        try {
            jdbc.update("""
                    INSERT INTO invoicing.upgrade_intent (payment_reference, subscription_id, account_id, new_plan_id,
                        new_offer_version, period_invoice_id, quote, completed_at,
                        tax_rate_numerator, tax_rate_denominator, tax_description, credit_cap_minor)
                    VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, ?, ?)
                    """, intent.paymentReference(), intent.subscriptionId(), intent.accountId(), intent.newPlanId(),
                    intent.newOfferVersion(), intent.periodInvoiceId(), UpgradeQuoteJson.toJson(intent.quote()),
                    intent.completedAt() == null ? null : intent.completedAt().atOffset(ZoneOffset.UTC),
                    zero ? null : tax.rate().numerator(), zero ? null : tax.rate().denominator(),
                    zero ? null : tax.description(), intent.creditCapMinor());
            return true;
        } catch (DuplicateKeyException e) {
            String constraint = constraintName(e);
            if ("upgrade_intent_pkey".equals(constraint) || "upgrade_intent_one_open_per_period_invoice".equals(constraint)) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public boolean reopenDeclined(String paymentReference) {
        try {
            int rows = jdbc.update("""
                    UPDATE invoicing.upgrade_intent i SET closed_at = NULL, closed_reason = NULL
                    WHERE i.payment_reference = ? AND i.completed_at IS NULL AND i.closed_reason = 'DECLINED'
                      AND NOT EXISTS (SELECT 1 FROM invoicing.upgrade_intent o WHERE o.period_invoice_id = i.period_invoice_id
                                      AND o.completed_at IS NULL AND o.closed_at IS NULL)
                    """, paymentReference);
            return rows == 1;
        } catch (DuplicateKeyException e) {
            // A concurrent insert can still hit the index; the listener's transaction fails and resubmission retries it (ADR-016).
            if ("upgrade_intent_one_open_per_period_invoice".equals(constraintName(e))) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public void markDeclinedRefundDue(String paymentReference, Instant closedAt) {
        jdbc.update("""
                UPDATE invoicing.upgrade_intent SET closed_at = ?, closed_reason = 'REFUND_DUE'
                WHERE payment_reference = ? AND completed_at IS NULL AND closed_reason = 'DECLINED'
                """, closedAt.atOffset(ZoneOffset.UTC), paymentReference);
    }

    private static String constraintName(DuplicateKeyException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (!"org.postgresql.util.PSQLException".equals(t.getClass().getName())) {
                continue;
            }
            try {
                Object serverError = t.getClass().getMethod("getServerErrorMessage").invoke(t);
                if (serverError == null) {
                    break;
                }
                return (String) serverError.getClass().getMethod("getConstraint").invoke(serverError);
            } catch (ReflectiveOperationException ignored) {
                break;
            }
        }
        return null;
    }

    @Override
    public Optional<UpgradeIntent> forReference(String paymentReference) {
        var found = jdbc.query("""
                SELECT payment_reference, subscription_id, account_id, new_plan_id, new_offer_version,
                       period_invoice_id, quote::text, completed_at, closed_at, closed_reason,
                       tax_rate_numerator, tax_rate_denominator, tax_description, credit_cap_minor
                FROM invoicing.upgrade_intent
                WHERE payment_reference = ?
                """, this::mapRow, paymentReference);
        return found.stream().findFirst();
    }

    @Override
    public Optional<UpgradeIntent> openFor(UUID periodInvoiceId) {
        var found = jdbc.query("""
                SELECT payment_reference, subscription_id, account_id, new_plan_id, new_offer_version,
                       period_invoice_id, quote::text, completed_at, closed_at, closed_reason,
                       tax_rate_numerator, tax_rate_denominator, tax_description, credit_cap_minor
                FROM invoicing.upgrade_intent
                WHERE period_invoice_id = ? AND completed_at IS NULL AND closed_at IS NULL
                ORDER BY payment_reference
                """, this::mapRow, periodInvoiceId);
        return found.stream().findFirst();
    }

    @Override
    public void close(String paymentReference, UpgradeIntent.Closure closure, Instant closedAt) {
        jdbc.update("""
                UPDATE invoicing.upgrade_intent SET closed_at = ?, closed_reason = ?
                WHERE payment_reference = ? AND completed_at IS NULL AND closed_at IS NULL
                """, closedAt.atOffset(ZoneOffset.UTC), closure.name(), paymentReference);
    }

    @Override
    public void markCompleted(String paymentReference, Instant completedAt) {
        jdbc.update("""
                UPDATE invoicing.upgrade_intent SET completed_at = ?
                WHERE payment_reference = ? AND completed_at IS NULL
                """, completedAt.atOffset(ZoneOffset.UTC), paymentReference);
    }

    @Override
    public long refundsDue() {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM invoicing.upgrade_intent
                WHERE closed_reason = 'REFUND_DUE' AND refund_recorded_at IS NULL
                """, Long.class);
        return count == null ? 0 : count;
    }

    private UpgradeIntent mapRow(ResultSet rs, int rowNum) throws SQLException {
        Long taxNumerator = rs.getObject("tax_rate_numerator", Long.class);
        Long taxDenominator = rs.getObject("tax_rate_denominator", Long.class);
        String taxDescription = rs.getString("tax_description");
        TaxQuote tax = taxDescription == null
                ? TaxQuote.zero()
                : new TaxQuote(Ratio.of(taxNumerator, taxDenominator), taxDescription);
        UpgradeIntent intent = UpgradeIntent.place(rs.getString("payment_reference"),
                rs.getObject("subscription_id", UUID.class), rs.getObject("account_id", UUID.class),
                rs.getString("new_plan_id"), rs.getInt("new_offer_version"),
                rs.getObject("period_invoice_id", UUID.class), UpgradeQuoteJson.fromJson(rs.getString("quote")),
                tax);
        Long creditCapMinor = rs.getObject("credit_cap_minor", Long.class);
        if (creditCapMinor != null) {
            intent = intent.withCreditCap(new Money(creditCapMinor, intent.quote().total().currency()));
        }
        OffsetDateTime completed = rs.getObject("completed_at", OffsetDateTime.class);
        intent = completed == null ? intent : intent.completed(completed.toInstant());
        OffsetDateTime closed = rs.getObject("closed_at", OffsetDateTime.class);
        String closure = rs.getString("closed_reason");
        if (closed != null && closure != null) {
            intent = intent.closed(UpgradeIntent.Closure.valueOf(closure), closed.toInstant());
        }
        return intent;
    }
}

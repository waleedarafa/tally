package com.tally.invoicing;

import static org.assertj.core.api.Assertions.assertThat;

import com.tally.AbstractIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * ADR-062: the refunds-due gauge counts intents closed REFUND_DUE whose refund is not recorded. The rows are
 * inserted directly: the gauge reads the database when scraped, so the test needs no charge, no documents, no
 * intents in its own order.
 */
class RefundsDueMetricsIT extends AbstractIntegrationTest {

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MeterRegistry meters;

    UUID invoiceId;

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM invoicing.upgrade_intent WHERE payment_reference LIKE 'REFUNDS-DUE-%'");
        jdbc.update("DELETE FROM invoicing.invoice WHERE id = ?", invoiceId);
    }

    @Test
    void theGaugeCountsRefundsDueNotYetRecorded() {
        UUID accountId = UUID.randomUUID();
        UUID subscriptionId = UUID.randomUUID();
        invoiceId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO invoicing.invoice (id, account_id, subscription_id, plan_id, status, amount_minor,
                    currency, period_start, period_end, payment_reference, issued_at, period_number)
                VALUES (?, ?, ?, 'GOLDEN_BASIC', 'PAID', 1200, 'AED', DATE '2026-04-01', DATE '2026-05-01', ?, ?, 1)
                """, invoiceId, accountId, subscriptionId, "INV-" + invoiceId,
                clock.instant().atOffset(ZoneOffset.UTC));

        String quote = "{\"subscriptionId\":\"" + subscriptionId
                + "\",\"offerId\":\"GOLDEN_BASIC\",\"offerVersion\":1,\"periodNumber\":1,\"periodStart\":\"2026-04-01\","
                + "\"periodEnd\":\"2026-05-01\",\"lines\":[],\"totalMinor\":1200,\"currency\":\"AED\","
                + "\"reasonOfferId\":\"GOLDEN_BASIC\",\"reasonOfferVersion\":1,\"reasonKind\":\"fixed-price-phase\","
                + "\"flags\":{}}";
        String unrecorded = "REFUNDS-DUE-" + UUID.randomUUID();
        String recorded = "REFUNDS-DUE-" + UUID.randomUUID();
        String declined = "REFUNDS-DUE-" + UUID.randomUUID();
        insertIntent(unrecorded, quote, null, "REFUND_DUE");
        insertIntent(recorded, quote, clock.instant().atOffset(ZoneOffset.UTC), "REFUND_DUE");
        insertIntent(declined, quote, null, "DECLINED");

        assertThat(gauge()).isEqualTo(1.0);

        jdbc.update("UPDATE invoicing.upgrade_intent SET refund_recorded_at = ? WHERE payment_reference = ?",
                clock.instant().atOffset(ZoneOffset.UTC), unrecorded);

        assertThat(gauge()).isEqualTo(0.0);
    }

    void insertIntent(String reference, String quote, OffsetDateTime refundRecordedAt, String closedReason) {
        jdbc.update("""
                INSERT INTO invoicing.upgrade_intent (payment_reference, subscription_id, account_id, new_plan_id,
                    new_offer_version, period_invoice_id, quote, closed_at, closed_reason, refund_recorded_at)
                VALUES (?, ?, ?, 'GOLDEN_PREMIUM', 1, ?, CAST(? AS jsonb), ?, ?, ?)
                """, reference, UUID.randomUUID(), UUID.randomUUID(), invoiceId, quote,
                clock.instant().atOffset(ZoneOffset.UTC), closedReason, refundRecordedAt);
    }

    double gauge() {
        return meters.get("tally.invoicing.upgrade.refunds_due").gauge().value();
    }
}

package com.tally.invoicing;

import static org.assertj.core.api.Assertions.assertThat;

import com.tally.AbstractIntegrationTest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * ADR-058 (WAR-66): this release reads invoices the next release writes. Its V57 drops the status check and lets
 * issued_at be null; this test runs that DDL and reads a DRAFT row and one it does not know, rolled back.
 */
class DraftInvoiceReadIT extends AbstractIntegrationTest {

    @Autowired
    InvoicingApi invoicing;

    @Autowired
    JdbcTemplate jdbc;

    @Transactional
    @Test
    void invoicesWithStatusesOfTheNextReleaseReadWithoutThrowing() {
        jdbc.execute("ALTER TABLE invoicing.invoice DROP CONSTRAINT invoice_status_check");
        jdbc.execute("ALTER TABLE invoicing.invoice ALTER COLUMN issued_at DROP NOT NULL");

        UUID account = UUID.randomUUID();
        jdbc.update("INSERT INTO invoicing.invoice (id, account_id, subscription_id, plan_id, status,"
                        + " amount_minor, currency, period_start, period_end, payment_reference, issued_at)"
                        + " VALUES (?, ?, ?, 'BASIC', 'DRAFT', 100, 'USD', ?, ?, ?, ?)",
                UUID.randomUUID(), account, UUID.randomUUID(), LocalDate.parse("2026-01-15"),
                LocalDate.parse("2026-02-15"), "INV-" + UUID.randomUUID(), null);
        jdbc.update("INSERT INTO invoicing.invoice (id, account_id, subscription_id, plan_id, status,"
                        + " amount_minor, currency, period_start, period_end, payment_reference, issued_at)"
                        + " VALUES (?, ?, ?, 'BASIC', 'SOMETHING_NEW', 200, 'USD', ?, ?, ?, ?)",
                UUID.randomUUID(), account, UUID.randomUUID(), LocalDate.parse("2026-02-15"),
                LocalDate.parse("2026-03-15"), "INV-" + UUID.randomUUID(), Instant.parse("2026-02-01T10:00:00Z").atOffset(ZoneOffset.UTC));

        List<InvoiceView> views = invoicing.invoicesFor(account);
        assertThat(views).hasSize(2);
        assertThat(views).extracting(InvoiceView::status)
                .containsExactlyInAnyOrder(InvoiceStatus.DRAFT, InvoiceStatus.UNKNOWN);
    }
}

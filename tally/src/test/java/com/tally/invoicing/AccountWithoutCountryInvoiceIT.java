package com.tally.invoicing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.tally.account.AccountApi;
import com.tally.platform.TestClock;
import com.tally.subscription.SubscriptionApi;
import com.tally.support.AbstractProviderIntegrationTest;
import com.tally.support.FakeProvider;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * The previous release opens accounts without a country. Release 2 must still store the invoice as a DRAFT and queue
 * it on the tax-quote queue (ADR-064): the sign-up is not lost. When the account then gets a country, the queue
 * item is processed and the invoice is issued. Own context: it moves the clock.
 */
@TestPropertySource(properties = {
        "tally.platform.polling-enabled=true",
        "tally.platform.poll-interval=100ms",
        "tally.tax.retry-delay=2s",
        "tally.test.context=account-without-country-invoice"
})
class AccountWithoutCountryInvoiceIT extends AbstractProviderIntegrationTest {

    static final Instant NOW = Instant.parse("2026-01-15T10:00:00Z");

    @Autowired
    AccountApi accounts;

    @Autowired
    SubscriptionApi subscriptions;

    @Autowired
    InvoicingApi invoicing;

    @Autowired
    JdbcTemplate jdbc;

    @AfterEach
    void resetClock() {
        clock.set(TestClock.DEFAULT_START);
    }

    int queueCount(UUID invoice, String status) {
        return jdbc.queryForObject("SELECT count(*) FROM invoicing.tax_quote_queue WHERE queue_key = ? AND status = ?",
                Integer.class, invoice.toString(), status);
    }

    @Test
    void aSignUpWithoutACountryStoresADraftThenIsIssuedOnceTheCountryIsKnown() {
        UUID id = UUID.randomUUID();
        // The previous release writes no country (its Account constructors and POST /v1/accounts do not).
        jdbc.update("INSERT INTO account.account (id, currency, time_zone, created_at) VALUES (?, ?, ?, ?)",
                id, "AED", "Asia/Dubai", NOW.atOffset(ZoneOffset.UTC));
        accounts.recordPaymentToken(id, FakeProvider.token());

        subscriptions.subscribe(id, "BASIC");

        // The invoice exists at all: the listener did not throw on the missing country.
        await().atMost(Duration.ofSeconds(10)).until(() -> !invoicing.invoicesFor(id).isEmpty());
        InvoiceView draft = invoicing.invoicesFor(id).getFirst();
        assertThat(draft.status()).isEqualTo(InvoiceStatus.DRAFT);
        assertThat(draft.issuedAt()).isNull();
        assertThat(draft.lines()).hasSize(1);
        assertThat(invoicing.invoicesFor(id)).hasSize(1);
        assertThat(queueCount(draft.id(), "READY")).isEqualTo(1);

        // The country is recorded later; the item comes due and the invoice is issued.
        jdbc.update("UPDATE account.account SET country = 'US' WHERE id = ?", id);
        clock.advance(Duration.ofSeconds(3));
        await().atMost(Duration.ofSeconds(15)).until(() -> {
            List<InvoiceView> invoices = invoicing.invoicesFor(id);
            return !invoices.isEmpty() && invoices.getFirst().status() != InvoiceStatus.DRAFT;
        });
        InvoiceView issued = invoicing.invoicesFor(id).getFirst();
        assertThat(issued.issuedAt()).isNotNull();
        assertThat(invoicing.invoicesFor(id)).hasSize(1);
    }
}

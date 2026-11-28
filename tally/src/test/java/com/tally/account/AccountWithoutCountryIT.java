package com.tally.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tally.AbstractIntegrationTest;
import com.tally.flags.FlagsApi;
import com.tally.flags.domain.FlagCatalogue;
import com.tally.flags.domain.Flags;
import com.tally.offers.Period;
import com.tally.offers.PriceQuote;
import com.tally.offers.Pricing;
import com.tally.offers.QuoteRequest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * WAR-66, ADR-058: an account opened without a country (the previous release inserts without one) loads, quotes and
 * evaluates flags as a country this release does not know: country-assigned flags fall back to their default.
 */
class AccountWithoutCountryIT extends AbstractIntegrationTest {

    static final Instant NOW = Instant.parse("2026-01-15T10:00:00Z");
    static final Period PERIOD = new Period(1, LocalDate.parse("2026-01-01"), LocalDate.parse("2026-01-31"));

    @Autowired
    AccountApi accounts;

    @Autowired
    Pricing pricing;

    @Autowired
    FlagsApi flags;

    @Autowired
    FlagCatalogue catalogue;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM flags.flag");
    }

    @AfterEach
    void cleanAfter() {
        jdbc.update("DELETE FROM flags.flag");
    }

    UUID insertAccountWithoutCountry() {
        UUID id = UUID.randomUUID();
        // The previous release writes no country (its Account constructors and POST /v1/accounts do not).
        jdbc.update("INSERT INTO account.account (id, currency, time_zone, created_at) VALUES (?, ?, ?, ?)",
                id, "AED", "Asia/Dubai", NOW.atOffset(ZoneOffset.UTC));
        return id;
    }

    @Test
    void anAccountOpenedWithoutCountryLoadsQuotesAndUsesTheDefaultForFlags() {
        UUID id = insertAccountWithoutCountry();

        AccountView view = accounts.get(id).orElseThrow();
        assertThat(view.id()).isEqualTo(id);
        assertThat(view.country()).isNull();

        // A flag assigned on a country: with no country known, the account falls back to the default.
        Flags defined = new Flags();
        defined.define("family-bundle", NOW);
        defined.assignCountry("family-bundle", "AE", true, NOW);
        catalogue.save(defined);
        assertThat(flags.statesFor(id, view.country())).containsEntry("family-bundle", false);

        PriceQuote quote = pricing.quote(new QuoteRequest(UUID.randomUUID(), id, "BASIC", 1, PERIOD));
        assertThat(quote.reason().flags()).containsEntry("family-bundle", false);
    }

    @Test
    void aBadCountryIsRefusedByTheCheck() {
        assertThatThrownBy(() -> jdbc.update("INSERT INTO account.account (id, currency, time_zone, created_at,"
                        + " country) VALUES (?, ?, ?, ?, 'usa')",
                UUID.randomUUID(), "USD", "UTC", NOW.atOffset(ZoneOffset.UTC)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}

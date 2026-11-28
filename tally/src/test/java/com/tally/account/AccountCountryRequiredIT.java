package com.tally.account;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tally.AbstractIntegrationTest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * WAR-66, ADR-058: release 3 makes the account's country required; an insert without one is refused.
 */
class AccountCountryRequiredIT extends AbstractIntegrationTest {

    static final Instant NOW = Instant.parse("2026-01-15T10:00:00Z");

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void anAccountWithoutCountryIsRefused() {
        assertThatThrownBy(() -> jdbc.update("INSERT INTO account.account (id, currency, time_zone, created_at) VALUES (?, ?, ?, ?)",
                UUID.randomUUID(), "AED", "Asia/Dubai", NOW.atOffset(ZoneOffset.UTC)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void aBadCountryIsRefusedByTheCheck() {
        assertThatThrownBy(() -> jdbc.update("INSERT INTO account.account (id, currency, time_zone, created_at,"
                        + " country) VALUES (?, ?, ?, ?, 'usa')",
                UUID.randomUUID(), "USD", "UTC", NOW.atOffset(ZoneOffset.UTC)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}

package com.tally.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tally.AbstractIntegrationTest;
import com.tally.support.ChaosDatabase;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * V63_1 (ADR-065): a missing country stops the release 3 deploy, so V64 never backfills a guess.
 */
class AccountCountryGuardIT {

    static Flyway flyway(ChaosDatabase db, String target) {
        return Flyway.configure()
                .dataSource(db.url(), AbstractIntegrationTest.POSTGRES.getUsername(),
                        AbstractIntegrationTest.POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }

    static UUID insertAccountWithoutCountry(JdbcTemplate jdbc) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO account.account (id, currency, time_zone, created_at) VALUES (?, 'AED', 'Asia/Dubai', ?)",
                id, OffsetDateTime.parse("2026-01-15T10:00:00Z"));
        return id;
    }

    static String countryIsNullable(JdbcTemplate jdbc) {
        return jdbc.queryForObject("SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'account'"
                        + " AND table_name = 'account' AND column_name = 'country'",
                String.class);
    }

    @Test
    void aMissingCountryStopsTheMigrationAndNothingIsGuessed() {
        ChaosDatabase db = ChaosDatabase.create("countryguard1");
        flyway(db, "63").migrate();
        JdbcTemplate jdbc = db.jdbc();
        UUID account = insertAccountWithoutCountry(jdbc);

        assertThatThrownBy(() -> flyway(db, "64").migrate())
                .isInstanceOf(FlywayException.class)
                .hasMessageContaining("have no country (ADR-065)");

        assertThat(jdbc.queryForObject("SELECT country FROM account.account WHERE id = ?", String.class, account))
                .isNull();
        assertThat(countryIsNullable(jdbc)).isEqualTo("YES");
    }

    @Test
    void withEveryCountryRecordedV64AppliesAndKeepsIt() {
        ChaosDatabase db = ChaosDatabase.create("countryguard2");
        flyway(db, "63").migrate();
        JdbcTemplate jdbc = db.jdbc();
        UUID account = insertAccountWithoutCountry(jdbc);
        jdbc.update("UPDATE account.account SET country = 'AE' WHERE id = ?", account);

        flyway(db, "64").migrate();

        assertThat(jdbc.queryForObject("SELECT country FROM account.account WHERE id = ?", String.class, account))
                .isEqualTo("AE");
        assertThat(countryIsNullable(jdbc)).isEqualTo("NO");
    }
}

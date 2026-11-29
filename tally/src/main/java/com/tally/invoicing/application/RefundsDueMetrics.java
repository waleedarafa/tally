package com.tally.invoicing.application;

import com.tally.invoicing.domain.UpgradeIntents;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * ADR-062: a refund due is visible until it is recorded. The gauge is read from the database when scraped, so
 * every instance exports the same value (a person closes it, not the gauge); the alert asks for the max.
 */
@Component
class RefundsDueMetrics {

    RefundsDueMetrics(MeterRegistry meters, UpgradeIntents intents) {
        Gauge.builder("tally.invoicing.upgrade.refunds_due", intents, UpgradeIntents::refundsDue)
                .description("Upgrade charges due for a refund and not yet recorded as refunded (ADR-062)."
                        + " Runbook: docs/runbooks/upgrade-refund-due.md")
                .strongReference(true).register(meters);
    }
}

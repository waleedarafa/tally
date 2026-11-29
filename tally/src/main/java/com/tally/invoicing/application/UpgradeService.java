package com.tally.invoicing.application;

import com.tally.account.AccountApi;
import com.tally.account.AccountView;
import com.tally.account.UnknownAccountException;
import com.tally.invoicing.CreditNoteIssued;
import com.tally.invoicing.InvoiceIssued;
import com.tally.invoicing.InvoicePaid;
import com.tally.invoicing.PricingReason;
import com.tally.invoicing.UpgradeAlreadyInProgressException;
import com.tally.invoicing.domain.CreditNote;
import com.tally.invoicing.domain.CreditNotes;
import com.tally.invoicing.domain.Invoice;
import com.tally.invoicing.domain.InvoiceLine;
import com.tally.invoicing.domain.Invoices;
import com.tally.invoicing.domain.TaxQuote;
import com.tally.invoicing.domain.TaxRates;
import com.tally.invoicing.domain.TaxRequest;
import com.tally.invoicing.domain.TaxUnavailableException;
import com.tally.invoicing.domain.PeriodInvoicePaidGuard;
import com.tally.invoicing.domain.UpgradeIntent;
import com.tally.invoicing.domain.UpgradeIntents;
import com.tally.offers.ChangeRequest;
import com.tally.offers.Offers;
import com.tally.offers.Period;
import com.tally.offers.PriceQuote;
import com.tally.offers.Pricing;
import com.tally.offers.QuoteReason;
import com.tally.offers.UnknownPlanException;
import com.tally.payment.PaymentApi;
import com.tally.shared.Money;
import com.tally.subscription.SubscriptionApi;
import com.tally.subscription.SubscriptionSnapshot;
import java.time.Clock;
import java.util.ArrayList;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Charges a mid-period plan change and, after that charge succeeds, issues the credit note and
 * adjustment and moves the subscription onto the new plan (ADR-041, ADR-042). {@link #upgrade} calls
 * Payment, so it runs outside a transaction (CLAUDE.md rule 6). {@link #completeAfterCharge} is
 * transactional, forward-only, and idempotent (ADR-041); a success that arrives after the decline
 * closed the intent completes the upgrade or is due for a refund (ADR-061).
 */
@Service
class UpgradeService {

    private static final Logger log = LoggerFactory.getLogger(UpgradeService.class);

    private final SubscriptionApi subscriptions;
    private final Invoices invoices;
    private final AccountApi accounts;
    private final Offers offers;
    private final Pricing pricing;
    private final PaymentApi payments;
    private final UpgradeIntents intents;
    private final CreditNotes credits;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final TaxRates taxRates;

    UpgradeService(SubscriptionApi subscriptions, Invoices invoices, AccountApi accounts, Offers offers,
            Pricing pricing, PaymentApi payments, UpgradeIntents intents, CreditNotes credits,
            ApplicationEventPublisher events, Clock clock, TaxRates taxRates) {
        this.subscriptions = subscriptions;
        this.invoices = invoices;
        this.accounts = accounts;
        this.offers = offers;
        this.pricing = pricing;
        this.payments = payments;
        this.intents = intents;
        this.credits = credits;
        this.events = events;
        this.clock = clock;
        this.taxRates = taxRates;
    }

    /**
     * Charges {@code newPlanId} for the current period of the subscription, if it is ACTIVE and the period
     * invoice is paid. The reference is the next adjustment of that invoice, so a retry of the same
     * upgrade charges the same reference (D1). The quote is remembered as an intent; documents and the
     * plan change wait for the charge to succeed (ADR-041).
     */
    void upgrade(UUID subscriptionId, String newPlanId) {
        SubscriptionSnapshot subscription = subscriptions.get(subscriptionId).orElseThrow(() ->
                new IllegalArgumentException("No subscription " + subscriptionId));
        if (!subscription.active()) {
            throw new IllegalStateException("Subscription " + subscription.id() + " is not active; upgrade is ACTIVE only");
        }
        Invoice periodInvoice = PeriodInvoicePaidGuard.requirePaid(
                invoices.find(Invoice.idOf(subscription.id(), subscription.periodNumber())),
                subscription.id(), subscription.periodNumber());
        int newVersion = offers.currentVersion(newPlanId, subscription.accountId())
                .orElseThrow(() -> new UnknownPlanException(newPlanId, subscription.accountId()));
        AccountView account = accounts.get(subscription.accountId()).orElseThrow(
                () -> new UnknownAccountException(subscription.accountId()));
        LocalDate effectiveDate = LocalDate.ofInstant(clock.instant(), account.timeZone());
        PriceQuote quote = pricing.quoteChange(new ChangeRequest(subscription.id(), subscription.accountId(),
                subscription.planId(), subscription.offerVersion(), newPlanId, newVersion,
                new Period(subscription.periodNumber(), subscription.periodStart(), subscription.periodEnd()),
                effectiveDate));
        if (quote.total().minorUnits() <= 0) {
            throw new IllegalArgumentException("The upgrade of subscription " + subscription.id() + " is worth "
                    + quote.total() + ": nothing to collect (this command is an upgrade)");
        }
        String token = account.paymentToken().orElseThrow(() ->
                new IllegalStateException("Account " + subscription.accountId() + " has no payment token"));
        Optional<UpgradeIntent> open = intents.openFor(periodInvoice.id());
        if (open.isEmpty()) {
            if (account.country() == null) {
                throw new TaxUnavailableException("Account " + subscription.accountId() + " has no country; the upgrade cannot be taxed (ADR-064)");
            }
            int sequence = invoices.adjustmentsOf(periodInvoice.id()).size() + 1;
            String base = "INV-" + Invoice.idOfAdjustment(periodInvoice.id(), sequence);
            String reference = base;
            int attempt = 1;
            while (intents.forReference(reference).isPresent()) {
                attempt++;
                reference = base + "-retry-" + attempt;
            }
            TaxQuote tax = taxRates.quote(new TaxRequest(account.country(), quote.total().currency(),
                    UpgradeIntent.netChargeOf(quote), effectiveDate));
            UpgradeIntent placed = UpgradeIntent.place(reference, subscription.id(), subscription.accountId(), newPlanId,
                    newVersion, periodInvoice.id(), quote, tax);
            Money available = availableToCredit(periodInvoice, sequence);
            if (placed.netCredit().minorUnits() > available.minorUnits()) {
                throw new IllegalStateException("The upgrade of subscription " + subscription.id() + " would credit "
                        + placed.netCredit() + " but only " + available + " is left to credit; nothing was charged");
            }
            if (placed.netCredit().plus(placed.creditTax()).minorUnits() > available.minorUnits()) {
                placed = placed.withCreditCap(available);
            }
            if (placed.charge().minorUnits() <= 0) {
                throw new IllegalArgumentException("The upgrade of subscription " + subscription.id() + " would collect "
                        + placed.charge() + " after tax: nothing to collect");
            }
            if (intents.place(placed)) {
                payments.requestCollection(reference, subscription.accountId(), placed.charge(), token);
                return;
            }
            // Another caller placed the open intent first (index upgrade_intent_one_open_per_period_invoice).
            open = intents.openFor(periodInvoice.id());
            if (open.isEmpty()) {
                throw new IllegalStateException("Upgrade intent " + reference + " was not placed and period invoice " + periodInvoice.id() + " has no open intent");
            }
        }
        UpgradeIntent inFlight = open.get();
        if (!inFlight.newPlanId().equals(newPlanId)) {
            throw new UpgradeAlreadyInProgressException(subscription.id(), inFlight.newPlanId());
        }
        // A retry, or a caller that lost the race, charges the stored intent: its reference and its amount (D1).
        payments.requestCollection(inFlight.paymentReference(), subscription.accountId(), inFlight.charge(), token);
    }

    /**
     * Closes an intent after a decline, so a retry can charge a fresh reference (ADR-057).
     */
    @Transactional
    boolean closeAfterDecline(String paymentReference) {
        Optional<UpgradeIntent> found = intents.forReference(paymentReference);
        if (found.isEmpty()) {
            return false;
        }
        UpgradeIntent intent = found.get();
        if (intent.open()) {
            intents.close(paymentReference, UpgradeIntent.Closure.DECLINED, clock.instant());
        }
        return true;
    }

    /**
     * Finishes an upgrade after its charge has succeeded: issues the credit note and the already-paid
     * adjustment, changes the plan, and marks the intent completed. A second call with the same
     * reference changes nothing twice. A success arriving after the decline closed the intent is a
     * late success (ADR-061): it completes the upgrade, or is due for a refund.
     *
     * @return whether an intent for this reference was found
     */
    @Transactional
    boolean completeAfterCharge(String paymentReference) {
        Optional<UpgradeIntent> found = intents.forReference(paymentReference);
        if (found.isEmpty()) {
            return false;
        }
        UpgradeIntent intent = found.get();
        if (intent.completed()) {
            return true;
        }
        if (intent.closed() && intent.closure() == UpgradeIntent.Closure.REFUND_DUE) {
            return true;
        }
        Instant now = clock.instant();
        if (intent.closed()) {
            // A late success on a declined intent (ADR-061).
            Invoice periodInvoice = invoices.find(intent.periodInvoiceId()).orElseThrow(() ->
                    new IllegalStateException("Period invoice " + intent.periodInvoiceId() + " is missing for upgrade "
                            + paymentReference));
            int sequence = sequenceOf(periodInvoice, paymentReference);
            if (refundDue(periodInvoice, sequence, intent)) {
                intents.markDeclinedRefundDue(paymentReference, now);
                log.error("Upgrade {} was reported declined and then charged; the charge is due for a refund (ADR-061)",
                        paymentReference);
                return true;
            }
            if (!intents.reopenDeclined(paymentReference)) {
                Optional<UpgradeIntent> reRead = intents.forReference(paymentReference);
                if (reRead.isPresent() && reRead.get().closed()
                        && reRead.get().closure() == UpgradeIntent.Closure.DECLINED) {
                    intents.markDeclinedRefundDue(paymentReference, now);
                    log.error("Upgrade {} was reported declined and then charged; the charge is due for a refund (ADR-061)",
                            paymentReference);
                    return true;
                }
                if (reRead.isEmpty() || !reRead.get().open()) {
                    return true;
                }
            }
        }
        Invoice periodInvoice = invoices.find(intent.periodInvoiceId()).orElseThrow(() ->
                new IllegalStateException("Period invoice " + intent.periodInvoiceId() + " is missing for upgrade "
                        + paymentReference));
        if (!subscriptions.changePlan(intent.subscriptionId(), intent.newPlanId(), intent.newOfferVersion())) {
            intents.close(paymentReference, UpgradeIntent.Closure.REFUND_DUE, now);
            log.error("Upgrade {} was charged but subscription {} did not move to plan {}; no documents issued, the charge is due for a refund",
                    paymentReference, intent.subscriptionId(), intent.newPlanId());
            return true;
        }
        int sequence = sequenceOf(periodInvoice, paymentReference);
        Invoice adjustment = issuePaidAdjustment(intent, periodInvoice, sequence, now);
        issueCreditNote(intent, periodInvoice, sequence, adjustment.id(), now);
        intents.markCompleted(paymentReference, now);
        return true;
    }

    /**
     * Whether a late success on a declined intent is due for a refund (ADR-061): another charge already
     * covers the same change (the adjustment of the same sequence exists), or the change no longer applies
     * (the subscription is absent or is in a later period than the one the intent priced).
     */
    private boolean refundDue(Invoice periodInvoice, int sequence, UpgradeIntent intent) {
        if (invoices.find(Invoice.idOfAdjustment(periodInvoice.id(), sequence)).isPresent()) {
            return true;
        }
        Optional<SubscriptionSnapshot> subscription = subscriptions.get(intent.subscriptionId());
        return subscription.isEmpty()
                || !Invoice.idOf(subscription.get().id(), subscription.get().periodNumber())
                        .equals(intent.periodInvoiceId());
    }

    /**
     * The adjustment sequence the reference spells, by searching upward from 1 (D1). The search is bounded
     * above by the number of adjustments already issued for the period invoice plus one: the adjustment
     * being completed has not been issued yet, so the reference can only spell that one or a lower one.
     */
    private int sequenceOf(Invoice periodInvoice, String paymentReference) {
        int bound = invoices.adjustmentsOf(periodInvoice.id()).size() + 1;
        for (int sequence = 1; sequence <= bound; sequence++) {
            String base = "INV-" + Invoice.idOfAdjustment(periodInvoice.id(), sequence);
            if (paymentReference.equals(base) || paymentReference.startsWith(base + "-retry-")) {
                return sequence;
            }
        }
        throw new IllegalStateException("Payment reference " + paymentReference
                + " is not an adjustment of period invoice " + periodInvoice.id());
    }

    private void issueCreditNote(UpgradeIntent intent, Invoice periodInvoice, int sequence,
            UUID appliedToInvoiceId, Instant now) {
        List<InvoiceLine> creditLines = new ArrayList<>(intent.quote().lines().stream()
                .filter(line -> line.amount().minorUnits() < 0)
                .map(line -> InvoiceLine.of(line.description(),
                        new Money(-line.amount().minorUnits(), line.amount().currency())))
                .toList());
        if (creditLines.isEmpty()) {
            return;
        }
        if (intent.creditTax().minorUnits() > 0) {
            creditLines.add(InvoiceLine.of(intent.tax().description(), intent.creditTax()));
        }
        // The credit corrects the invoice that billed the plan being left: the period invoice on the
        // first upgrade of the period (ADR-042), the previous adjustment on a later upgrade (ADR-044).
        Invoice invoiceBeingLeft = sequence == 1 ? periodInvoice
                : invoices.find(Invoice.idOfAdjustment(periodInvoice.id(), sequence - 1)).orElseThrow(() ->
                        new IllegalStateException("Adjustment " + (sequence - 1) + " is missing for upgrade "
                                + intent.paymentReference()));
        UUID id = CreditNote.idOfUpgradeCredit(periodInvoice.id(), sequence);
        if (credits.find(id).isPresent()) {
            return;
        }
        Money available = availableToCredit(periodInvoice, sequence);
        CreditNote creditNote = CreditNote.issueWithId(id, invoiceBeingLeft.id(), invoiceBeingLeft.accountId(),
                creditLines, available, now, appliedToInvoiceId);
        credits.add(creditNote);
        events.publishEvent(new CreditNoteIssued(UUID.randomUUID(), now, creditNote.accountId(), creditNote.id(),
                creditNote.invoiceId(), creditNote.amount(), CreditNote.ISSUED_VERSION));
    }

    /** The invoice being left (the period invoice for the first upgrade of the period) less the credit notes already issued against it. */
    private Money availableToCredit(Invoice periodInvoice, int sequence) {
        Invoice invoiceBeingLeft = sequence == 1 ? periodInvoice
                : invoices.find(Invoice.idOfAdjustment(periodInvoice.id(), sequence - 1)).orElseThrow(() ->
                        new IllegalStateException("Adjustment " + (sequence - 1) + " is missing for upgrade of "
                                + periodInvoice.id()));
        Money available = invoiceBeingLeft.amount();
        for (CreditNote existing : credits.ofInvoice(invoiceBeingLeft.id())) {
            available = available.minus(existing.amount());
        }
        return available;
    }

    private Invoice issuePaidAdjustment(UpgradeIntent intent, Invoice periodInvoice, int sequence, Instant now) {
        PriceQuote quote = intent.quote();
        List<InvoiceLine> lines = quote.lines().stream()
                .filter(line -> line.amount().minorUnits() > 0)
                .map(line -> InvoiceLine.of(line.description(), line.amount()))
                .toList();
        if (lines.isEmpty()) {
            throw new IllegalStateException("The upgrade quote for " + intent.paymentReference()
                    + " has no charge line to put on the adjustment invoice");
        }
        PricingReason reason = reasonOf(quote.reason());
        Invoice adjustment = Invoice.draftAdjustment(periodInvoice, sequence, intent.newPlanId(), lines, reason, now);
        adjustment.quoteTax(intent.tax());
        adjustment.issue(now);
        adjustment.paid(now);
        if (invoices.addIfAbsent(adjustment)) {
            events.publishEvent(new InvoiceIssued(UUID.randomUUID(), now, adjustment.accountId(), adjustment.id(),
                    adjustment.paymentReference(), adjustment.amount(), Invoice.ISSUED_VERSION));
            events.publishEvent(new InvoicePaid(UUID.randomUUID(), now, adjustment.accountId(), adjustment.id(),
                    adjustment.paymentReference(), adjustment.version()));
        }
        return invoices.find(adjustment.id()).orElse(adjustment);
    }

    private static PricingReason reasonOf(QuoteReason reason) {
        return new PricingReason(reason.offerId(), reason.offerVersion(), reason.kind(), reason.flags());
    }
}

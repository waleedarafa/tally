package com.tally.invoicing;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;

/**
 * The invoice's status. This release writes {@code DRAFT} and {@code TAX_QUOTED} (ADR-050); the status converter still
 * reads a value this release does not know as {@code UNKNOWN}, which is never written (ADR-058, CLAUDE.md rule 7);
 * {@code UNKNOWN} keeps {@code @JsonEnumDefaultValue}.
 */
public enum InvoiceStatus {
    DRAFT, TAX_QUOTED, PAYMENT_PENDING, PAID, PAYMENT_FAILED,
    @JsonEnumDefaultValue
    UNKNOWN
}

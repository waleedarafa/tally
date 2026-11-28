package com.tally.invoicing;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;

/**
 * The invoice's status. This release never writes {@code DRAFT} or {@code TAX_QUOTED}; it reads them so the next
 * release can roll out (ADR-058). One release before anything writes them, this release adds the values and a
 * status converter that maps an unknown value to {@code UNKNOWN}, so a DRAFT or TAX_QUOTED row a newer release
 * stores is read without failing (CLAUDE.md rule 7). {@code UNKNOWN} keeps {@code @JsonEnumDefaultValue}.
 */
public enum InvoiceStatus {
    DRAFT, TAX_QUOTED, PAYMENT_PENDING, PAID, PAYMENT_FAILED,
    @JsonEnumDefaultValue
    UNKNOWN
}

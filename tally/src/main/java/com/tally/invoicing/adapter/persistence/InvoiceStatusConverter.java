package com.tally.invoicing.adapter.persistence;

import com.tally.invoicing.InvoiceStatus;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

/**
 * Stores {@link InvoiceStatus} as its name. This release never writes {@code DRAFT} or {@code TAX_QUOTED} (ADR-058):
 * those are written by a later release, which this release reads and converts. {@code UNKNOWN} is never written by
 * the code; if it ever were, the database status check refuses it.
 */
@Converter(autoApply = true)
public class InvoiceStatusConverter implements AttributeConverter<InvoiceStatus, String> {

    @Override
    public String convertToDatabaseColumn(InvoiceStatus status) {
        if (status == null) {
            return null;
        }
        return status.name();
    }

    @Override
    public InvoiceStatus convertToEntityAttribute(String value) {
        if (value == null) {
            return null;
        }
        try {
            return InvoiceStatus.valueOf(value);
        } catch (IllegalArgumentException unknown) {
            return InvoiceStatus.UNKNOWN;
        }
    }
}

package com.tally.invoicing.adapter.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.tally.invoicing.InvoiceStatus;
import org.junit.jupiter.api.Test;

class InvoiceStatusConverterTest {

    final InvoiceStatusConverter converter = new InvoiceStatusConverter();

    @Test
    void aDraftAndATaxQuotedStatusSurviveTheRoundTrip() {
        assertThat(converter.convertToDatabaseColumn(InvoiceStatus.DRAFT)).isEqualTo("DRAFT");
        assertThat(converter.convertToEntityAttribute("DRAFT")).isEqualTo(InvoiceStatus.DRAFT);
        assertThat(converter.convertToDatabaseColumn(InvoiceStatus.TAX_QUOTED)).isEqualTo("TAX_QUOTED");
        assertThat(converter.convertToEntityAttribute("TAX_QUOTED")).isEqualTo(InvoiceStatus.TAX_QUOTED);
    }

    @Test
    void anUnknownStatusReadsAsUnknown() {
        assertThat(converter.convertToEntityAttribute("SOMETHING_NEW")).isEqualTo(InvoiceStatus.UNKNOWN);
    }

    @Test
    void everyStatusValueConvertsToItsNameWithoutThrowing() {
        for (InvoiceStatus status : InvoiceStatus.values()) {
            assertThat(converter.convertToDatabaseColumn(status)).isEqualTo(status.name());
        }
    }

    @Test
    void aNullStatusReadsAndWritesAsNull() {
        assertThat(converter.convertToDatabaseColumn(null)).isNull();
        assertThat(converter.convertToEntityAttribute(null)).isNull();
    }
}

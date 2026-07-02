package com.varelma.salesforce.jdbc.bulk;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Regression tests for quote-aware failedResults CSV parsing (M3). */
@DisplayName("BulkApiClient.parseCsvErrors")
class BulkApiCsvErrorsTest {

    @Test
    @DisplayName("a quoted field containing a newline does not split into two records")
    void embeddedNewlineKeptInOneRecord() {
        // The original Description field echoed back contains an embedded newline inside quotes.
        String csv = "sf__Id,sf__Error,Description\n"
                + "001,\"REQUIRED_FIELD_MISSING: Name\",\"line one\nline two\"\n";
        List<String> errors = BulkApiClient.parseCsvErrors(csv);
        assertEquals(1, errors.size(), "the embedded newline must not create a phantom second row");
        assertTrue(errors.get(0).contains("REQUIRED_FIELD_MISSING: Name"));
    }

    @Test
    @DisplayName("splitCsvRecords handles \\r\\n and trailing newline")
    void crlfHandling() {
        List<String> recs = BulkApiClient.splitCsvRecords("a,b\r\nc,d\r\n");
        assertEquals(List.of("a,b", "c,d"), recs);
    }

    @Test
    @DisplayName("multiple failed rows are each reported")
    void multipleRows() {
        String csv = "sf__Id,sf__Error\n001,\"err A\"\n002,\"err B\"\n";
        List<String> errors = BulkApiClient.parseCsvErrors(csv);
        assertEquals(2, errors.size());
        assertTrue(errors.get(0).contains("err A"));
        assertTrue(errors.get(1).contains("err B"));
    }
}

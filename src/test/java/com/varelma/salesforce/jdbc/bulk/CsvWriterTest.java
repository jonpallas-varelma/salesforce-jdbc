package com.varelma.salesforce.jdbc.bulk;

import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

@DisplayName("CsvWriter")
class CsvWriterTest {

    @Nested
    @DisplayName("toCsv()")
    class ToCsvTests {

        @Test
        @DisplayName("basic header + one data row")
        void basicRow() {
            String csv = CsvWriter.toCsv(
                    List.of("Name", "Industry"),
                    List.of(List.of("Acme", "Tech")));
            assertEquals("Name,Industry\nAcme,Tech\n", csv);
        }

        @Test
        @DisplayName("multiple data rows")
        void multipleRows() {
            String csv = CsvWriter.toCsv(
                    List.of("Id", "Name"),
                    List.of(
                            List.of("001", "Alpha"),
                            List.of("002", "Beta"),
                            List.of("003", "Gamma")));
            assertEquals("Id,Name\n001,Alpha\n002,Beta\n003,Gamma\n", csv);
        }

        @Test
        @DisplayName("empty row list produces header only")
        void emptyRows() {
            String csv = CsvWriter.toCsv(List.of("Col1"), List.of());
            assertEquals("Col1\n", csv);
        }

        @Test
        @DisplayName("null headers throws IllegalArgumentException")
        void nullHeaders() {
            assertThrows(IllegalArgumentException.class,
                    () -> CsvWriter.toCsv(null, List.of()));
        }

        @Test
        @DisplayName("empty headers throws IllegalArgumentException")
        void emptyHeaders() {
            assertThrows(IllegalArgumentException.class,
                    () -> CsvWriter.toCsv(List.of(), List.of()));
        }

        @Test
        @DisplayName("single column")
        void singleColumn() {
            String csv = CsvWriter.toCsv(
                    List.of("Id"),
                    List.of(List.of("001"), List.of("002")));
            assertEquals("Id\n001\n002\n", csv);
        }
    }

    @Nested
    @DisplayName("Null and empty field handling")
    class NullHandlingTests {

        @Test
        @DisplayName("null field produces empty unquoted value")
        void nullField() {
            List<String> row = Arrays.asList("Acme", null, "Tech");
            String csv = CsvWriter.toCsv(List.of("Name", "Phone", "Industry"), List.of(row));
            assertEquals("Name,Phone,Industry\nAcme,,Tech\n", csv);
        }

        @Test
        @DisplayName("empty string field is quoted to distinguish from null")
        void emptyStringField() {
            String csv = CsvWriter.toCsv(
                    List.of("Name", "Value"),
                    List.of(List.of("test", "")));
            assertEquals("Name,Value\ntest,\"\"\n", csv);
        }

        @Test
        @DisplayName("all-null row")
        void allNullRow() {
            List<String> row = Arrays.asList(null, null, null);
            String csv = CsvWriter.toCsv(List.of("A", "B", "C"), List.of(row));
            assertEquals("A,B,C\n,,\n", csv);
        }
    }

    @Nested
    @DisplayName("RFC 4180 quoting")
    class QuotingTests {

        @Test
        @DisplayName("field with comma is quoted")
        void commaInField() {
            assertEquals("\"hello,world\"", CsvWriter.quoteField("hello,world"));
        }

        @Test
        @DisplayName("field with double-quote is quoted and escaped")
        void doubleQuoteInField() {
            assertEquals("\"say \"\"hi\"\"\"", CsvWriter.quoteField("say \"hi\""));
        }

        @Test
        @DisplayName("field with newline is quoted")
        void newlineInField() {
            assertEquals("\"line1\nline2\"", CsvWriter.quoteField("line1\nline2"));
        }

        @Test
        @DisplayName("field with carriage return is quoted")
        void carriageReturnInField() {
            assertEquals("\"line1\rline2\"", CsvWriter.quoteField("line1\rline2"));
        }

        @Test
        @DisplayName("field with multiple special chars")
        void multipleSpecialChars() {
            String csv = CsvWriter.toCsv(
                    List.of("Desc"),
                    List.of(List.of("He said, \"Hello\"\nBye")));
            assertEquals("Desc\n\"He said, \"\"Hello\"\"\nBye\"\n", csv);
        }

        @Test
        @DisplayName("plain field is not quoted")
        void plainField() {
            assertEquals("hello", CsvWriter.quoteField("hello"));
        }

        @Test
        @DisplayName("unicode field passes through unchanged")
        void unicodeField() {
            assertEquals("Tokyo", CsvWriter.quoteField("Tokyo"));
            // Unicode with special CSV chars
            assertEquals("\"Tokyo,Japan\"", CsvWriter.quoteField("Tokyo,Japan"));
        }

        @Test
        @DisplayName("large field value")
        void largeField() {
            String big = "x".repeat(10000);
            assertEquals(big, CsvWriter.quoteField(big));
        }
    }

    @Nested
    @DisplayName("toCsv(Appendable) streaming overload")
    class StreamingOverload {

        @Test
        @DisplayName("streaming to a Writer produces byte-for-byte identical output")
        void streamingMatchesString() throws java.io.IOException {
            List<String> headers = List.of("Id", "Name", "Note");
            List<List<String>> rows = List.of(
                    List.of("001", "Acme, Inc.", "line1\nline2"),
                    Arrays.asList("002", null, "\"quoted\""));
            java.io.StringWriter w = new java.io.StringWriter();
            CsvWriter.toCsv(headers, rows, w);
            assertEquals(CsvWriter.toCsv(headers, rows), w.toString());
        }

        @Test
        @DisplayName("streaming validates headers like the String overload")
        void streamingValidatesHeaders() {
            assertThrows(IllegalArgumentException.class,
                    () -> CsvWriter.toCsv(List.of(), List.of(), new StringBuilder()));
        }
    }
}

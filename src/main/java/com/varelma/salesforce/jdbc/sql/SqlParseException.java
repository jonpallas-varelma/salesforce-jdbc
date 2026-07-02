package com.varelma.salesforce.jdbc.sql;

/**
 * Thrown when the SQL tokenizer or parser encounters invalid input.
 */
public class SqlParseException extends RuntimeException {

    public SqlParseException(String message) {
        super(message);
    }

    public SqlParseException(String message, Throwable cause) {
        super(message, cause);
    }
}

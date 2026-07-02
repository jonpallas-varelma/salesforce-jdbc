package com.varelma.salesforce.jdbc;

/**
 * Constants class for Salesforce JDBC driver configuration and limits.
 */
public class SalesforceConstants {

    /** Salesforce REST API version */
    public static final String API_VERSION = "v62.0";

    /** Default fetch size for query results (maps to Salesforce batchSize header) */
    public static final int DEFAULT_FETCH_SIZE = 2000;

    /** Minimum batch size allowed by Salesforce (200 records) */
    public static final int MIN_BATCH_SIZE = 200;

    /** Maximum batch size allowed by Salesforce (2000 records) */
    public static final int MAX_BATCH_SIZE = 2000;

    /** Maximum number of composite requests per API call (25 requests) */
    public static final int COMPOSITE_CHUNK_SIZE = 25;

    // Private constructor to prevent instantiation
    private SalesforceConstants() {
        throw new AssertionError("Constants class should not be instantiated");
    }
}

package com.varelma.salesforce.jdbc;

import java.net.URI;
import java.net.http.HttpRequest;
import java.sql.SQLException;

/**
 * Helper for sending composite API requests in chunks.
 * <p>
 * Salesforce's {@code /composite} endpoint accepts at most 25 subrequests per call,
 * so any bulk operation must be chunked. This helper owns the chunking loop and the
 * {@code {"allOrNone":false,"compositeRequest":[...]}} envelope, leaving callers to
 * supply the per-subrequest JSON and handle each chunk's response.
 */
public final class CompositeApi {

    /** Salesforce composite API per-call subrequest limit. */
    public static final int CHUNK_SIZE = 25;

    private CompositeApi() {}

    /** Builds a single subrequest's JSON body at the given absolute index. */
    @FunctionalInterface
    public interface SubrequestBuilder {
        String build(int index) throws SQLException;
    }

    /**
     * Handles a chunk's response. Throw to abort remaining chunks; catch internally
     * to continue with fallbacks.
     */
    @FunctionalInterface
    public interface ChunkHandler {
        void handle(int chunkStart, int chunkEnd, SalesforceConnection.HttpResult result) throws SQLException;
    }

    /**
     * Executes {@code total} subrequests in chunks of {@link #CHUNK_SIZE}. For each chunk,
     * {@code builder} produces the per-index JSON body; {@code handler} is invoked with the
     * Salesforce response.
     */
    public static void executeInChunks(
            SalesforceConnection connection,
            String instanceUrl,
            String apiBase,
            int total,
            SubrequestBuilder builder,
            ChunkHandler handler) throws SQLException {

        String compositeUrl = instanceUrl + apiBase + "/composite";

        for (int chunkStart = 0; chunkStart < total; chunkStart += CHUNK_SIZE) {
            int chunkEnd = Math.min(chunkStart + CHUNK_SIZE, total);
            StringBuilder body = new StringBuilder("{\"allOrNone\":false,\"compositeRequest\":[");
            for (int i = chunkStart; i < chunkEnd; i++) {
                if (i > chunkStart) body.append(',');
                body.append(builder.build(i));
            }
            body.append("]}");

            HttpRequest.Builder req = HttpRequest.newBuilder()
                    .uri(URI.create(compositeUrl))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            handler.handle(chunkStart, chunkEnd, connection.sendRequest(req));
        }
    }
}

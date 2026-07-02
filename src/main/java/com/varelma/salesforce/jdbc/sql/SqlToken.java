package com.varelma.salesforce.jdbc.sql;

/**
 * A single token produced by {@link SqlTokenizer}.
 *
 * @param type     the token type (keyword, literal, operator, etc.)
 * @param value    the raw text of the token (for STRING_LITERAL this is the
 *                 unquoted content with '' escapes resolved)
 * @param position character offset in the original SQL string where this token starts
 */
public record SqlToken(SqlTokenType type, String value, int position) {

    @Override
    public String toString() {
        return type + "(" + value + ")@" + position;
    }
}

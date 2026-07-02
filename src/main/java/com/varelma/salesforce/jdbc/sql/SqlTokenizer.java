package com.varelma.salesforce.jdbc.sql;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * SQL lexer that converts a SQL string into a list of {@link SqlToken}s.
 * <p>
 * Handles:
 * <ul>
 *   <li>SQL keywords (case-insensitive)</li>
 *   <li>Identifiers including Salesforce custom fields ({@code __c}, {@code __r})</li>
 *   <li>Double-quoted identifiers</li>
 *   <li>Single-quoted string literals with {@code ''} escape</li>
 *   <li>Numeric literals (integer, decimal, scientific notation)</li>
 *   <li>Operators ({@code =, <>, !=, <, >, <=, >=, +, -, *, /, ||})</li>
 *   <li>{@code ?} parameter markers</li>
 * </ul>
 */
public class SqlTokenizer {

    private static final Map<String, SqlTokenType> KEYWORDS = new HashMap<>();

    static {
        KEYWORDS.put("SELECT", SqlTokenType.SELECT);
        KEYWORDS.put("FROM", SqlTokenType.FROM);
        KEYWORDS.put("WHERE", SqlTokenType.WHERE);
        KEYWORDS.put("AND", SqlTokenType.AND);
        KEYWORDS.put("OR", SqlTokenType.OR);
        KEYWORDS.put("NOT", SqlTokenType.NOT);
        KEYWORDS.put("IN", SqlTokenType.IN);
        KEYWORDS.put("LIKE", SqlTokenType.LIKE);
        KEYWORDS.put("BETWEEN", SqlTokenType.BETWEEN);
        KEYWORDS.put("EXISTS", SqlTokenType.EXISTS);
        KEYWORDS.put("IS", SqlTokenType.IS);
        KEYWORDS.put("NULL", SqlTokenType.NULL);
        KEYWORDS.put("TRUE", SqlTokenType.TRUE);
        KEYWORDS.put("FALSE", SqlTokenType.FALSE);
        KEYWORDS.put("AS", SqlTokenType.AS);
        KEYWORDS.put("ON", SqlTokenType.ON);
        KEYWORDS.put("JOIN", SqlTokenType.JOIN);
        KEYWORDS.put("INNER", SqlTokenType.INNER);
        KEYWORDS.put("LEFT", SqlTokenType.LEFT);
        KEYWORDS.put("RIGHT", SqlTokenType.RIGHT);
        KEYWORDS.put("FULL", SqlTokenType.FULL);
        KEYWORDS.put("OUTER", SqlTokenType.OUTER);
        KEYWORDS.put("CROSS", SqlTokenType.CROSS);
        KEYWORDS.put("INSERT", SqlTokenType.INSERT);
        KEYWORDS.put("INTO", SqlTokenType.INTO);
        KEYWORDS.put("VALUES", SqlTokenType.VALUES);
        KEYWORDS.put("UPDATE", SqlTokenType.UPDATE);
        KEYWORDS.put("SET", SqlTokenType.SET);
        KEYWORDS.put("DELETE", SqlTokenType.DELETE);
        KEYWORDS.put("GROUP", SqlTokenType.GROUP);
        KEYWORDS.put("BY", SqlTokenType.BY);
        KEYWORDS.put("HAVING", SqlTokenType.HAVING);
        KEYWORDS.put("ORDER", SqlTokenType.ORDER);
        KEYWORDS.put("ASC", SqlTokenType.ASC);
        KEYWORDS.put("DESC", SqlTokenType.DESC);
        KEYWORDS.put("NULLS", SqlTokenType.NULLS);
        KEYWORDS.put("FIRST", SqlTokenType.FIRST);
        KEYWORDS.put("LAST", SqlTokenType.LAST);
        KEYWORDS.put("LIMIT", SqlTokenType.LIMIT);
        KEYWORDS.put("OFFSET", SqlTokenType.OFFSET);
        KEYWORDS.put("UNION", SqlTokenType.UNION);
        KEYWORDS.put("ALL", SqlTokenType.ALL);
        KEYWORDS.put("INTERSECT", SqlTokenType.INTERSECT);
        KEYWORDS.put("EXCEPT", SqlTokenType.EXCEPT);
        KEYWORDS.put("DISTINCT", SqlTokenType.DISTINCT);
        KEYWORDS.put("CASE", SqlTokenType.CASE);
        KEYWORDS.put("WHEN", SqlTokenType.WHEN);
        KEYWORDS.put("THEN", SqlTokenType.THEN);
        KEYWORDS.put("ELSE", SqlTokenType.ELSE);
        KEYWORDS.put("END", SqlTokenType.END);
        KEYWORDS.put("CAST", SqlTokenType.CAST);
        KEYWORDS.put("COUNT", SqlTokenType.COUNT);
        KEYWORDS.put("SUM", SqlTokenType.SUM);
        KEYWORDS.put("AVG", SqlTokenType.AVG);
        KEYWORDS.put("MIN", SqlTokenType.MIN);
        KEYWORDS.put("MAX", SqlTokenType.MAX);

        // DDL keywords
        KEYWORDS.put("CREATE", SqlTokenType.CREATE);
        KEYWORDS.put("ALTER", SqlTokenType.ALTER);
        KEYWORDS.put("DROP", SqlTokenType.DROP);
        KEYWORDS.put("TABLE", SqlTokenType.TABLE);
        KEYWORDS.put("ADD", SqlTokenType.ADD);
        KEYWORDS.put("COLUMN", SqlTokenType.COLUMN);
        KEYWORDS.put("RENAME", SqlTokenType.RENAME);
        KEYWORDS.put("MODIFY", SqlTokenType.MODIFY);
        KEYWORDS.put("PRIMARY", SqlTokenType.PRIMARY);
        KEYWORDS.put("FOREIGN", SqlTokenType.FOREIGN);
        KEYWORDS.put("KEY", SqlTokenType.KEY);
        KEYWORDS.put("REFERENCES", SqlTokenType.REFERENCES);
        KEYWORDS.put("CONSTRAINT", SqlTokenType.CONSTRAINT);
        KEYWORDS.put("UNIQUE", SqlTokenType.UNIQUE);
        KEYWORDS.put("INDEX", SqlTokenType.INDEX);
        KEYWORDS.put("DEFAULT", SqlTokenType.DEFAULT);
        KEYWORDS.put("IF", SqlTokenType.IF);
        KEYWORDS.put("CASCADE", SqlTokenType.CASCADE);
        KEYWORDS.put("RESTRICT", SqlTokenType.RESTRICT);

        // MERGE / UPSERT keywords
        KEYWORDS.put("MERGE", SqlTokenType.MERGE);
        KEYWORDS.put("UPSERT", SqlTokenType.UPSERT);
        KEYWORDS.put("MATCHED", SqlTokenType.MATCHED);
        KEYWORDS.put("USING", SqlTokenType.USING);

        // Callable statement keywords
        KEYWORDS.put("CALL", SqlTokenType.CALL);
        KEYWORDS.put("PROCEDURE", SqlTokenType.PROCEDURE);

        // SQL type keywords
        KEYWORDS.put("VARCHAR", SqlTokenType.VARCHAR);
        KEYWORDS.put("INT", SqlTokenType.INT);
        KEYWORDS.put("INTEGER", SqlTokenType.INTEGER);
        KEYWORDS.put("BIGINT", SqlTokenType.BIGINT);
        KEYWORDS.put("SMALLINT", SqlTokenType.SMALLINT);
        KEYWORDS.put("FLOAT", SqlTokenType.FLOAT);
        KEYWORDS.put("DOUBLE", SqlTokenType.DOUBLE);
        KEYWORDS.put("DECIMAL", SqlTokenType.DECIMAL);
        KEYWORDS.put("NUMERIC", SqlTokenType.NUMERIC);
        KEYWORDS.put("BOOLEAN", SqlTokenType.BOOLEAN);
        KEYWORDS.put("DATE", SqlTokenType.DATE);
        KEYWORDS.put("TIMESTAMP", SqlTokenType.TIMESTAMP);
        KEYWORDS.put("DATETIME", SqlTokenType.DATETIME);
        KEYWORDS.put("TEXT", SqlTokenType.TEXT);
        KEYWORDS.put("CLOB", SqlTokenType.CLOB);
        KEYWORDS.put("BLOB", SqlTokenType.BLOB);
    }

    private final String sql;
    private int pos;
    private final List<SqlToken> tokens = new ArrayList<>();

    public SqlTokenizer(String sql) {
        this.sql = sql;
        this.pos = 0;
    }

    /**
     * Tokenizes the SQL string and returns the list of tokens.
     * The list always ends with an EOF token.
     *
     * @throws SqlParseException if the input contains an unterminated string or unrecognized character
     */
    public List<SqlToken> tokenize() {
        while (pos < sql.length()) {
            skipWhitespace();
            if (pos >= sql.length()) break;

            char c = sql.charAt(pos);

            if (c == '\'') {
                readStringLiteral();
            } else if (c == '"') {
                readQuotedIdentifier();
            } else if (c == '?') {
                tokens.add(new SqlToken(SqlTokenType.PARAMETER, "?", pos));
                pos++;
            } else if (Character.isDigit(c)) {
                readNumber();
            } else if (isIdentifierStart(c)) {
                readIdentifierOrKeyword();
            } else if (c == '(') {
                tokens.add(new SqlToken(SqlTokenType.LPAREN, "(", pos));
                pos++;
            } else if (c == ')') {
                tokens.add(new SqlToken(SqlTokenType.RPAREN, ")", pos));
                pos++;
            } else if (c == ',') {
                tokens.add(new SqlToken(SqlTokenType.COMMA, ",", pos));
                pos++;
            } else if (c == '.') {
                tokens.add(new SqlToken(SqlTokenType.DOT, ".", pos));
                pos++;
            } else if (c == ';') {
                tokens.add(new SqlToken(SqlTokenType.SEMICOLON, ";", pos));
                pos++;
            } else if (c == '+') {
                tokens.add(new SqlToken(SqlTokenType.PLUS, "+", pos));
                pos++;
            } else if (c == '-') {
                // '-' is always an operator token. Whether it is unary negation or binary
                // subtraction is decided by the parser (parseUnary), so the lexer carries no
                // context heuristic and NUMBER_LITERAL tokens are always non-negative.
                tokens.add(new SqlToken(SqlTokenType.MINUS, "-", pos));
                pos++;
            } else if (c == '*') {
                tokens.add(new SqlToken(SqlTokenType.STAR, "*", pos));
                pos++;
            } else if (c == '/') {
                // Check for -- or /* comments
                if (pos + 1 < sql.length() && sql.charAt(pos + 1) == '*') {
                    skipBlockComment();
                } else {
                    tokens.add(new SqlToken(SqlTokenType.SLASH, "/", pos));
                    pos++;
                }
            } else if (c == '=') {
                tokens.add(new SqlToken(SqlTokenType.EQ, "=", pos));
                pos++;
            } else if (c == '<') {
                if (pos + 1 < sql.length()) {
                    char next = sql.charAt(pos + 1);
                    if (next == '>') {
                        tokens.add(new SqlToken(SqlTokenType.NEQ, "<>", pos));
                        pos += 2;
                    } else if (next == '=') {
                        tokens.add(new SqlToken(SqlTokenType.LTE, "<=", pos));
                        pos += 2;
                    } else {
                        tokens.add(new SqlToken(SqlTokenType.LT, "<", pos));
                        pos++;
                    }
                } else {
                    tokens.add(new SqlToken(SqlTokenType.LT, "<", pos));
                    pos++;
                }
            } else if (c == '>') {
                if (pos + 1 < sql.length() && sql.charAt(pos + 1) == '=') {
                    tokens.add(new SqlToken(SqlTokenType.GTE, ">=", pos));
                    pos += 2;
                } else {
                    tokens.add(new SqlToken(SqlTokenType.GT, ">", pos));
                    pos++;
                }
            } else if (c == '!') {
                if (pos + 1 < sql.length() && sql.charAt(pos + 1) == '=') {
                    tokens.add(new SqlToken(SqlTokenType.NEQ, "!=", pos));
                    pos += 2;
                } else {
                    throw new SqlParseException("Unexpected character '!' at position " + pos);
                }
            } else if (c == '|') {
                if (pos + 1 < sql.length() && sql.charAt(pos + 1) == '|') {
                    tokens.add(new SqlToken(SqlTokenType.CONCAT, "||", pos));
                    pos += 2;
                } else {
                    throw new SqlParseException("Unexpected character '|' at position " + pos
                            + ". Did you mean '||' for concatenation?");
                }
            } else {
                throw new SqlParseException("Unexpected character '" + c + "' at position " + pos);
            }
        }

        tokens.add(new SqlToken(SqlTokenType.EOF, "", pos));
        return tokens;
    }

    // ─── Helper methods ────────────────────────────────────────────

    private void skipWhitespace() {
        while (pos < sql.length()) {
            char c = sql.charAt(pos);
            if (Character.isWhitespace(c)) {
                pos++;
            } else if (c == '-' && pos + 1 < sql.length() && sql.charAt(pos + 1) == '-') {
                // Skip line comment
                pos += 2;
                while (pos < sql.length() && sql.charAt(pos) != '\n') {
                    pos++;
                }
            } else {
                break;
            }
        }
    }

    private void skipBlockComment() {
        pos += 2; // skip /*
        while (pos + 1 < sql.length()) {
            if (sql.charAt(pos) == '*' && sql.charAt(pos + 1) == '/') {
                pos += 2;
                return;
            }
            pos++;
        }
        throw new SqlParseException("Unterminated block comment");
    }

    /**
     * Reads a single-quoted string literal. Handles '' escape sequences.
     * The token value contains the unescaped content (without surrounding quotes).
     */
    private void readStringLiteral() {
        int start = pos;
        pos++; // skip opening quote
        StringBuilder sb = new StringBuilder();

        while (pos < sql.length()) {
            char c = sql.charAt(pos);
            if (c == '\'') {
                if (pos + 1 < sql.length() && sql.charAt(pos + 1) == '\'') {
                    sb.append('\'');
                    pos += 2; // skip escaped quote
                } else {
                    pos++; // skip closing quote
                    tokens.add(new SqlToken(SqlTokenType.STRING_LITERAL, sb.toString(), start));
                    return;
                }
            } else {
                sb.append(c);
                pos++;
            }
        }

        throw new SqlParseException("Unterminated string literal starting at position " + start);
    }

    /**
     * Reads a double-quoted identifier. The token value is the content without quotes.
     */
    private void readQuotedIdentifier() {
        int start = pos;
        pos++; // skip opening quote
        StringBuilder sb = new StringBuilder();

        while (pos < sql.length()) {
            char c = sql.charAt(pos);
            if (c == '"') {
                if (pos + 1 < sql.length() && sql.charAt(pos + 1) == '"') {
                    sb.append('"');
                    pos += 2; // skip escaped double-quote
                } else {
                    pos++; // skip closing quote
                    tokens.add(new SqlToken(SqlTokenType.IDENTIFIER, sb.toString(), start));
                    return;
                }
            } else {
                sb.append(c);
                pos++;
            }
        }

        throw new SqlParseException("Unterminated quoted identifier starting at position " + start);
    }

    /**
     * Reads a non-negative numeric literal: integer, decimal, or scientific notation.
     * A leading sign is never consumed here — unary minus is a separate MINUS token resolved
     * by the parser. (The exponent's own sign, as in {@code 3e-10}, is handled below.)
     */
    private void readNumber() {
        int start = pos;

        // Integer part (readNumber is only entered on a digit, so there is no leading sign)
        while (pos < sql.length() && Character.isDigit(sql.charAt(pos))) {
            pos++;
        }

        // Decimal part
        if (pos < sql.length() && sql.charAt(pos) == '.') {
            pos++;
            while (pos < sql.length() && Character.isDigit(sql.charAt(pos))) {
                pos++;
            }
        }

        // Scientific notation (e.g., 1.5E2, 3e-10). Require at least one exponent digit;
        // the old code consumed 'e'/'e+' unconditionally, producing an invalid literal like
        // "1e" that only failed much later as a NumberFormatException in the parser.
        if (pos < sql.length() && (sql.charAt(pos) == 'e' || sql.charAt(pos) == 'E')) {
            int p = pos + 1;
            if (p < sql.length() && (sql.charAt(p) == '+' || sql.charAt(p) == '-')) p++;
            if (p >= sql.length() || !Character.isDigit(sql.charAt(p))) {
                throw new SqlParseException("Invalid numeric literal: malformed exponent at position " + pos);
            }
            pos = p;
            while (pos < sql.length() && Character.isDigit(sql.charAt(pos))) {
                pos++;
            }
        }

        tokens.add(new SqlToken(SqlTokenType.NUMBER_LITERAL, sql.substring(start, pos), start));
    }

    /**
     * Reads an identifier or keyword. Identifiers may contain letters, digits,
     * underscores, and Salesforce-style suffixes (__c, __r).
     */
    private void readIdentifierOrKeyword() {
        int start = pos;
        while (pos < sql.length() && isIdentifierPart(sql.charAt(pos))) {
            pos++;
        }

        String text = sql.substring(start, pos);
        // Locale.ROOT: the default-locale toUpperCase() maps ASCII 'i' to a dotted İ on a
        // Turkish/Azeri JVM, which would break keyword recognition for limit/in/is/join/...
        String upper = text.toUpperCase(java.util.Locale.ROOT);

        SqlTokenType kwType = KEYWORDS.get(upper);
        if (kwType != null) {
            tokens.add(new SqlToken(kwType, text, start));
        } else {
            tokens.add(new SqlToken(SqlTokenType.IDENTIFIER, text, start));
        }
    }

    private static boolean isIdentifierStart(char c) {
        return Character.isLetter(c) || c == '_';
    }

    private static boolean isIdentifierPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }
}

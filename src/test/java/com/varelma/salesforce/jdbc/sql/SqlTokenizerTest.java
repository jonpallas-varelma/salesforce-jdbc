package com.varelma.salesforce.jdbc.sql;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for the SQL tokenizer.
 */
class SqlTokenizerTest {

    private List<SqlToken> tokenize(String sql) {
        return new SqlTokenizer(sql).tokenize();
    }

    /** Returns token types from the list, excluding the trailing EOF. */
    private List<SqlTokenType> types(String sql) {
        List<SqlToken> tokens = tokenize(sql);
        return tokens.subList(0, tokens.size() - 1).stream()
                .map(SqlToken::type)
                .toList();
    }

    /** Returns token values from the list, excluding the trailing EOF. */
    private List<String> values(String sql) {
        List<SqlToken> tokens = tokenize(sql);
        return tokens.subList(0, tokens.size() - 1).stream()
                .map(SqlToken::value)
                .toList();
    }

    // ─── Basic SELECT ────────────────────────────────────────────────

    @Nested
    @DisplayName("Basic SELECT")
    class BasicSelect {

        @Test
        @DisplayName("simple SELECT * FROM table")
        void simpleSelectStar() {
            List<SqlTokenType> t = types("SELECT * FROM Account");
            assertEquals(List.of(
                    SqlTokenType.SELECT, SqlTokenType.STAR,
                    SqlTokenType.FROM, SqlTokenType.IDENTIFIER
            ), t);
        }

        @Test
        @DisplayName("SELECT with column list")
        void selectColumns() {
            List<SqlTokenType> t = types("SELECT Name, Industry FROM Account");
            assertEquals(List.of(
                    SqlTokenType.SELECT, SqlTokenType.IDENTIFIER, SqlTokenType.COMMA,
                    SqlTokenType.IDENTIFIER, SqlTokenType.FROM, SqlTokenType.IDENTIFIER
            ), t);
        }

        @Test
        @DisplayName("keywords are case-insensitive")
        void caseInsensitive() {
            List<SqlTokenType> t = types("select * from Account where Name = 'Acme'");
            assertEquals(SqlTokenType.SELECT, t.get(0));
            assertEquals(SqlTokenType.FROM, t.get(2));
            assertEquals(SqlTokenType.WHERE, t.get(4));
        }

        @Test
        @DisplayName("preserves original keyword casing in value")
        void preservesCase() {
            List<String> v = values("select Name FROM Account");
            assertEquals("select", v.get(0));
            assertEquals("FROM", v.get(2));
        }
    }

    // ─── String literals ─────────────────────────────────────────────

    @Nested
    @DisplayName("String literals")
    class StringLiterals {

        @Test
        @DisplayName("simple string")
        void simpleString() {
            List<SqlToken> tokens = tokenize("'hello'");
            assertEquals(SqlTokenType.STRING_LITERAL, tokens.get(0).type());
            assertEquals("hello", tokens.get(0).value());
        }

        @Test
        @DisplayName("string with escaped single quote")
        void escapedQuote() {
            List<SqlToken> tokens = tokenize("'O''Brien'");
            assertEquals("O'Brien", tokens.get(0).value());
        }

        @Test
        @DisplayName("empty string")
        void emptyString() {
            List<SqlToken> tokens = tokenize("''");
            assertEquals("", tokens.get(0).value());
        }

        @Test
        @DisplayName("string in WHERE clause")
        void stringInWhere() {
            List<SqlToken> tokens = tokenize("WHERE Name = 'Acme, Inc.'");
            assertEquals(SqlTokenType.STRING_LITERAL, tokens.get(3).type());
            assertEquals("Acme, Inc.", tokens.get(3).value());
        }

        @Test
        @DisplayName("unterminated string throws")
        void unterminatedString() {
            assertThrows(SqlParseException.class, () -> tokenize("'hello"));
        }
    }

    // ─── Number literals ─────────────────────────────────────────────

    @Nested
    @DisplayName("Number literals")
    class NumberLiterals {

        @Test
        @DisplayName("integer")
        void integer() {
            SqlToken token = tokenize("42").get(0);
            assertEquals(SqlTokenType.NUMBER_LITERAL, token.type());
            assertEquals("42", token.value());
        }

        @Test
        @DisplayName("decimal")
        void decimal() {
            SqlToken token = tokenize("3.14").get(0);
            assertEquals(SqlTokenType.NUMBER_LITERAL, token.type());
            assertEquals("3.14", token.value());
        }

        @Test
        @DisplayName("minus is a separate operator token, even in unary position")
        void negativeInUnary() {
            // The lexer no longer bakes the sign into the number: "-7" tokenizes as MINUS then a
            // non-negative NUMBER. The parser turns this into a UnaryExpr where appropriate.
            List<SqlToken> tokens = tokenize("WHERE x = -7");
            assertEquals(SqlTokenType.MINUS, tokens.get(3).type());
            assertEquals(SqlTokenType.NUMBER_LITERAL, tokens.get(4).type());
            assertEquals("7", tokens.get(4).value());
        }

        @Test
        @DisplayName("minus as binary operator")
        void minusAsBinary() {
            // After identifier, minus is binary subtraction
            List<SqlToken> tokens = tokenize("SELECT x - 5");
            assertEquals(SqlTokenType.IDENTIFIER, tokens.get(1).type());
            assertEquals(SqlTokenType.MINUS, tokens.get(2).type());
            assertEquals(SqlTokenType.NUMBER_LITERAL, tokens.get(3).type());
            assertEquals("5", tokens.get(3).value());
        }

        @Test
        @DisplayName("scientific notation")
        void scientificNotation() {
            SqlToken token = tokenize("1.5E2").get(0);
            assertEquals(SqlTokenType.NUMBER_LITERAL, token.type());
            assertEquals("1.5E2", token.value());
            assertEquals("3e-10", tokenize("3e-10").get(0).value());
        }

        @Test
        @DisplayName("malformed exponent is rejected at lex time")
        void malformedExponentRejected() {
            assertThrows(SqlParseException.class, () -> tokenize("1e"));
            assertThrows(SqlParseException.class, () -> tokenize("1e+"));
            assertThrows(SqlParseException.class, () -> tokenize("SELECT 2e FROM t"));
        }

        @Test
        @DisplayName("scientific notation with negative exponent")
        void scientificNegativeExponent() {
            SqlToken token = tokenize("3e-10").get(0);
            assertEquals(SqlTokenType.NUMBER_LITERAL, token.type());
            assertEquals("3e-10", token.value());
        }
    }

    // ─── Operators ───────────────────────────────────────────────────

    @Nested
    @DisplayName("Operators")
    class Operators {

        @Test
        @DisplayName("comparison operators")
        void comparisonOperators() {
            assertEquals(List.of(SqlTokenType.EQ), types("="));
            assertEquals(List.of(SqlTokenType.NEQ), types("<>"));
            assertEquals(List.of(SqlTokenType.NEQ), types("!="));
            assertEquals(List.of(SqlTokenType.LT), types("<"));
            assertEquals(List.of(SqlTokenType.GT), types(">"));
            assertEquals(List.of(SqlTokenType.LTE), types("<="));
            assertEquals(List.of(SqlTokenType.GTE), types(">="));
        }

        @Test
        @DisplayName("arithmetic operators")
        void arithmeticOperators() {
            assertEquals(List.of(SqlTokenType.PLUS), types("+"));
            assertEquals(List.of(SqlTokenType.SLASH), types("/"));
        }

        @Test
        @DisplayName("concatenation operator")
        void concatOperator() {
            List<SqlTokenType> t = types("'a' || 'b'");
            assertEquals(SqlTokenType.CONCAT, t.get(1));
        }

        @Test
        @DisplayName("standalone pipe throws")
        void standalonePipeThrows() {
            assertThrows(SqlParseException.class, () -> tokenize("|"));
        }
    }

    // ─── Identifiers ─────────────────────────────────────────────────

    @Nested
    @DisplayName("Identifiers")
    class Identifiers {

        @Test
        @DisplayName("simple identifier")
        void simpleIdentifier() {
            SqlToken token = tokenize("Account").get(0);
            assertEquals(SqlTokenType.IDENTIFIER, token.type());
            assertEquals("Account", token.value());
        }

        @Test
        @DisplayName("Salesforce custom field __c")
        void customField() {
            SqlToken token = tokenize("Custom_Field__c").get(0);
            assertEquals(SqlTokenType.IDENTIFIER, token.type());
            assertEquals("Custom_Field__c", token.value());
        }

        @Test
        @DisplayName("Salesforce relationship __r")
        void relationshipField() {
            SqlToken token = tokenize("Account__r").get(0);
            assertEquals(SqlTokenType.IDENTIFIER, token.type());
            assertEquals("Account__r", token.value());
        }

        @Test
        @DisplayName("double-quoted identifier")
        void quotedIdentifier() {
            SqlToken token = tokenize("\"Order\"").get(0);
            assertEquals(SqlTokenType.IDENTIFIER, token.type());
            assertEquals("Order", token.value());
        }

        @Test
        @DisplayName("double-quoted identifier with escaped quote")
        void quotedWithEscape() {
            SqlToken token = tokenize("\"say \"\"hi\"\"\"").get(0);
            assertEquals("say \"hi\"", token.value());
        }

        @Test
        @DisplayName("unterminated quoted identifier throws")
        void unterminatedQuoted() {
            assertThrows(SqlParseException.class, () -> tokenize("\"hello"));
        }
    }

    // ─── Parameters ──────────────────────────────────────────────────

    @Nested
    @DisplayName("Parameters")
    class Parameters {

        @Test
        @DisplayName("single parameter marker")
        void singleParameter() {
            SqlToken token = tokenize("?").get(0);
            assertEquals(SqlTokenType.PARAMETER, token.type());
        }

        @Test
        @DisplayName("multiple parameters in WHERE")
        void multipleParameters() {
            List<SqlToken> tokens = tokenize("WHERE Name = ? AND Age > ?");
            long paramCount = tokens.stream()
                    .filter(t -> t.type() == SqlTokenType.PARAMETER)
                    .count();
            assertEquals(2, paramCount);
        }
    }

    // ─── Comments ────────────────────────────────────────────────────

    @Nested
    @DisplayName("Comments")
    class Comments {

        @Test
        @DisplayName("line comment is skipped")
        void lineComment() {
            List<SqlTokenType> t = types("SELECT -- comment\nName");
            assertEquals(List.of(SqlTokenType.SELECT, SqlTokenType.IDENTIFIER), t);
        }

        @Test
        @DisplayName("block comment is skipped")
        void blockComment() {
            List<SqlTokenType> t = types("SELECT /* comment */ Name");
            assertEquals(List.of(SqlTokenType.SELECT, SqlTokenType.IDENTIFIER), t);
        }

        @Test
        @DisplayName("unterminated block comment throws")
        void unterminatedBlockComment() {
            assertThrows(SqlParseException.class, () -> tokenize("SELECT /* oops"));
        }
    }

    // ─── Punctuation ─────────────────────────────────────────────────

    @Nested
    @DisplayName("Punctuation")
    class Punctuation {

        @Test
        @DisplayName("dot-separated identifier")
        void dotSeparated() {
            List<SqlTokenType> t = types("a.Name");
            assertEquals(List.of(
                    SqlTokenType.IDENTIFIER, SqlTokenType.DOT, SqlTokenType.IDENTIFIER
            ), t);
        }

        @Test
        @DisplayName("parentheses")
        void parens() {
            List<SqlTokenType> t = types("COUNT(*)");
            assertEquals(List.of(
                    SqlTokenType.COUNT, SqlTokenType.LPAREN, SqlTokenType.STAR, SqlTokenType.RPAREN
            ), t);
        }

        @Test
        @DisplayName("semicolon")
        void semicolon() {
            List<SqlToken> tokens = tokenize("SELECT 1;");
            assertEquals(SqlTokenType.SEMICOLON, tokens.get(2).type());
        }
    }

    // ─── Full statements ─────────────────────────────────────────────

    @Nested
    @DisplayName("Full statements")
    class FullStatements {

        @Test
        @DisplayName("SELECT with WHERE and string literal")
        void selectWithWhere() {
            List<SqlTokenType> t = types("SELECT Name FROM Account WHERE Industry = 'Technology'");
            assertEquals(List.of(
                    SqlTokenType.SELECT, SqlTokenType.IDENTIFIER,
                    SqlTokenType.FROM, SqlTokenType.IDENTIFIER,
                    SqlTokenType.WHERE, SqlTokenType.IDENTIFIER,
                    SqlTokenType.EQ, SqlTokenType.STRING_LITERAL
            ), t);
        }

        @Test
        @DisplayName("INSERT with VALUES")
        void insertValues() {
            List<SqlTokenType> t = types("INSERT INTO Account (Name) VALUES ('Acme')");
            assertEquals(List.of(
                    SqlTokenType.INSERT, SqlTokenType.INTO, SqlTokenType.IDENTIFIER,
                    SqlTokenType.LPAREN, SqlTokenType.IDENTIFIER, SqlTokenType.RPAREN,
                    SqlTokenType.VALUES, SqlTokenType.LPAREN, SqlTokenType.STRING_LITERAL, SqlTokenType.RPAREN
            ), t);
        }

        @Test
        @DisplayName("UPDATE with SET and WHERE")
        void updateSetWhere() {
            List<SqlTokenType> t = types("UPDATE Account SET Name = 'New' WHERE Id = '001'");
            assertEquals(List.of(
                    SqlTokenType.UPDATE, SqlTokenType.IDENTIFIER,
                    SqlTokenType.SET, SqlTokenType.IDENTIFIER, SqlTokenType.EQ, SqlTokenType.STRING_LITERAL,
                    SqlTokenType.WHERE, SqlTokenType.IDENTIFIER, SqlTokenType.EQ, SqlTokenType.STRING_LITERAL
            ), t);
        }

        @Test
        @DisplayName("DELETE with WHERE")
        void deleteWhere() {
            List<SqlTokenType> t = types("DELETE FROM Account WHERE Id = '001'");
            assertEquals(List.of(
                    SqlTokenType.DELETE, SqlTokenType.FROM, SqlTokenType.IDENTIFIER,
                    SqlTokenType.WHERE, SqlTokenType.IDENTIFIER, SqlTokenType.EQ, SqlTokenType.STRING_LITERAL
            ), t);
        }

        @Test
        @DisplayName("SELECT with JOIN")
        void selectWithJoin() {
            List<SqlTokenType> t = types(
                    "SELECT a.Name, c.LastName FROM Account a INNER JOIN Contact c ON c.AccountId = a.Id");
            assertTrue(t.contains(SqlTokenType.INNER));
            assertTrue(t.contains(SqlTokenType.JOIN));
            assertTrue(t.contains(SqlTokenType.ON));
        }

        @Test
        @DisplayName("SELECT with aggregate and GROUP BY")
        void selectWithAggregate() {
            List<SqlTokenType> t = types(
                    "SELECT Industry, COUNT(Id) FROM Account GROUP BY Industry HAVING COUNT(Id) > 5");
            assertTrue(t.contains(SqlTokenType.COUNT));
            assertTrue(t.contains(SqlTokenType.GROUP));
            assertTrue(t.contains(SqlTokenType.BY));
            assertTrue(t.contains(SqlTokenType.HAVING));
        }

        @Test
        @DisplayName("SELECT with BETWEEN")
        void selectWithBetween() {
            List<SqlTokenType> t = types("SELECT Name FROM Account WHERE Amount BETWEEN 100 AND 500");
            assertTrue(t.contains(SqlTokenType.BETWEEN));
        }

        @Test
        @DisplayName("SELECT with UNION")
        void selectWithUnion() {
            List<SqlTokenType> t = types(
                    "SELECT Name FROM Account UNION SELECT LastName FROM Contact");
            assertTrue(t.contains(SqlTokenType.UNION));
        }

        @Test
        @DisplayName("empty SQL produces only EOF")
        void emptySQL() {
            List<SqlToken> tokens = tokenize("");
            assertEquals(1, tokens.size());
            assertEquals(SqlTokenType.EOF, tokens.get(0).type());
        }

        @Test
        @DisplayName("whitespace-only SQL produces only EOF")
        void whitespaceOnly() {
            List<SqlToken> tokens = tokenize("   \n  \t  ");
            assertEquals(1, tokens.size());
            assertEquals(SqlTokenType.EOF, tokens.get(0).type());
        }

        @Test
        @DisplayName("always ends with EOF")
        void endsWithEOF() {
            List<SqlToken> tokens = tokenize("SELECT 1");
            assertEquals(SqlTokenType.EOF, tokens.get(tokens.size() - 1).type());
        }
    }
}

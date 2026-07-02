package com.varelma.salesforce.jdbc.sql;

/**
 * Token types produced by the SQL lexer.
 */
public enum SqlTokenType {
    // ─── Keywords ────────────────────────────────────────────────────
    SELECT, FROM, WHERE, AND, OR, NOT, IN, LIKE, BETWEEN, EXISTS,
    IS, NULL, TRUE, FALSE, AS, ON, JOIN, INNER, LEFT, RIGHT, FULL, OUTER, CROSS,
    INSERT, INTO, VALUES, UPDATE, SET, DELETE,
    GROUP, BY, HAVING, ORDER, ASC, DESC, NULLS, FIRST, LAST,
    LIMIT, OFFSET, UNION, ALL, INTERSECT, EXCEPT, DISTINCT,
    CASE, WHEN, THEN, ELSE, END, CAST,
    COUNT, SUM, AVG, MIN, MAX,

    // ─── DDL keywords ─────────────────────────────────────────────────
    CREATE, ALTER, DROP, TABLE, ADD, COLUMN, RENAME, MODIFY,
    PRIMARY, FOREIGN, KEY, REFERENCES, CONSTRAINT, UNIQUE, INDEX,
    DEFAULT, IF, CASCADE, RESTRICT,

    // ─── MERGE / UPSERT keywords ─────────────────────────────────────
    MERGE, UPSERT, MATCHED, USING,

    // ─── Callable statement keywords ──────────────────────────────────
    CALL, PROCEDURE,

    // ─── SQL type keywords ────────────────────────────────────────────
    VARCHAR, INT, INTEGER, BIGINT, SMALLINT, FLOAT, DOUBLE, DECIMAL,
    NUMERIC, BOOLEAN, DATE, TIMESTAMP, DATETIME, TEXT, CLOB, BLOB,

    // ─── Literals & identifiers ──────────────────────────────────────
    IDENTIFIER,
    STRING_LITERAL,
    NUMBER_LITERAL,
    PARAMETER,          // ?

    // ─── Operators ───────────────────────────────────────────────────
    EQ,                 // =
    NEQ,                // <> or !=
    LT,                 // <
    GT,                 // >
    LTE,                // <=
    GTE,                // >=
    PLUS,               // +
    MINUS,              // -
    STAR,               // *
    SLASH,              // /
    CONCAT,             // ||

    // ─── Punctuation ─────────────────────────────────────────────────
    LPAREN,             // (
    RPAREN,             // )
    COMMA,              // ,
    DOT,                // .
    SEMICOLON,          // ;

    // ─── Special ─────────────────────────────────────────────────────
    EOF
}

<p align="center">
  <img src="https://avatars.githubusercontent.com/u/13972712?s=80&v=4" alt="Varelma" width="80" height="80" />
</p>

<h1 align="center">Salesforce JDBC Driver</h1>

<p align="center">
  A pure-Java JDBC driver that lets you query Salesforce using standard SQL.
  <br />
  No external dependencies &mdash; just drop in the JAR and connect.
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Java-17%2B-blue?logo=openjdk" alt="Java 17+" />
  <img src="https://img.shields.io/badge/Salesforce_API-v62.0-00A1E0?logo=salesforce" alt="Salesforce API v62.0" />
  <img src="https://img.shields.io/badge/dependencies-zero-brightgreen" alt="Zero Dependencies" />
  <img src="https://img.shields.io/badge/tests-818_passing-brightgreen" alt="818 Tests Passing" />
  <img src="https://img.shields.io/badge/license-Apache_2.0-orange" alt="Apache 2.0" />
</p>

<p align="center">
  <a href="https://varelma.com/docs/"><b>Setup &amp; Configuration Guide</b></a>
  &nbsp;&middot;&nbsp;
  <a href="https://varelma.com/">varelma.com</a>
  &nbsp;&middot;&nbsp;
  <a href="https://github.com/jonpallas-varelma/salesforce-jdbc/issues">Issues</a>
</p>

---

## Overview

`salesforce-jdbc` translates standard SQL into Salesforce Object Query Language (SOQL) and executes it against the Salesforce REST API. Simple 2-table JOINs are automatically translated to native SOQL relationship queries for optimal performance. More complex features &mdash; such as multi-table JOINs, UNIONs, CASE expressions, and CAST &mdash; are handled transparently by a built-in client-side query executor. For advanced SOQL features, a `/* soql */` prefix lets you bypass the SQL parser and send raw SOQL directly.

The driver works with any JDBC-compatible tool: **DBeaver**, **IntelliJ DataGrip**, **DbVisualizer**, **SQuirreL SQL**, or your own Java application.

### How It Works

```
SQL String
   │
   ├──── /* soql */ prefix? ──▶ Direct to Salesforce REST API v62.0
   │
   ▼
┌──────────────┐     ┌───────────┐     ┌────────────────┐     ┌──────────────────┐
│  SqlTokenizer │ ──▶ │ SqlParser │ ──▶ │ SoqlTranslator │ ──▶ │  Salesforce REST  │
│    (Lexer)    │     │   (AST)   │     │  (SQL → SOQL)  │     │    API v62.0      │
└──────────────┘     └───────────┘     └────────────────┘     └──────────────────┘
                                              │
                                    (if JOINs, UNION, etc.)
                                              │
                                     ┌────────────────┐
                                     │ JoinTranslator │── (simple 2-table JOIN)──▶ SOQL
                                     └────────────────┘
                                              │
                                     (if not translatable)
                                              │
                                              ▼
                                     ┌────────────────┐
                                     │ QueryExecutor  │
                                     │ (client-side)  │
                                     └────────────────┘
```

## Features

### SQL Support

| Category | Feature | Execution |
|----------|---------|-----------|
| **SELECT** | `WHERE`, `GROUP BY`, `HAVING`, `ORDER BY`, `LIMIT`, `OFFSET` | SOQL pass-through |
| **Expressions** | `BETWEEN`, `IN`, `LIKE`, `IS NULL`, `NOT` | SOQL pass-through |
| **Aggregates** | `COUNT`, `SUM`, `AVG`, `MIN`, `MAX` | SOQL pass-through |
| **JOINs** | Simple 2-table `INNER`/`LEFT` with FK = Id | SOQL relationship query |
| **JOINs** | `RIGHT`, `FULL`, `CROSS`, multi-table, complex ON | Client-side |
| **Set Operations** | `UNION`, `UNION ALL`, `INTERSECT`, `EXCEPT` | Client-side |
| **CASE** | `CASE WHEN ... THEN ... ELSE ... END` | Client-side |
| **CAST** | `CAST(expr AS type)` | Client-side |
| **DISTINCT** | Duplicate row elimination | Client-side |
| **String** | `\|\|` concatenation operator | Client-side |
| **Subqueries** | `IN (SELECT ...)` (simple subquery, no DISTINCT/GROUP BY/HAVING/LIMIT/OFFSET/JOIN) | SOQL pass-through (native semi-join) |
| **Subqueries** | `IN (SELECT ...)` (complex subquery), `EXISTS (SELECT ...)` | Client-side |
| **INSERT** | `INSERT INTO ... VALUES (...)` | Salesforce sObject API |
| **INSERT SELECT** | `INSERT INTO ... SELECT ...` | Client-side SELECT + batch insert |
| **UPDATE** | `UPDATE ... SET ... WHERE ...` | Query matching IDs + batch PATCH |
| **DELETE** | `DELETE FROM ... WHERE ...` | Query matching IDs + batch DELETE |
| **Batch DML** | `addBatch()` / `executeBatch()` via Composite API | Up to 25 per request |
| **Wildcard** | `SELECT *` auto-expanded from Describe API | SOQL pass-through |
| **PreparedStatement** | Parameterised queries with `?` placeholders | Supported |
| **CREATE TABLE** | `CREATE TABLE ... (columns, constraints)` | Tooling API |
| **ALTER TABLE** | `ADD`, `DROP`, `MODIFY COLUMN` | Tooling API |
| **DROP TABLE** | `DROP TABLE [IF EXISTS]` | Tooling API |
| **CALL** | `CALL procedure(args)` &rarr; Apex REST endpoints | Apex REST API |
| **CallableStatement** | JDBC `prepareCall()` with IN/OUT parameters | Apex REST API |
| **INFORMATION_SCHEMA** | `.TABLES` and `.COLUMNS` virtual views | Describe API |
| **MERGE INTO** | `MERGE INTO ... KEY (...) VALUES (...)` | Salesforce upsert API |
| **UPSERT INTO** | `UPSERT INTO ... VALUES (...) ON keyField` | Salesforce upsert API |
| **Streaming** | Memory-efficient lazy pagination for large result sets | Salesforce /query pagination |
| **Native SOQL** | `/* soql */` prefix bypasses SQL parser &mdash; send raw SOQL | Direct to REST API |

### Authentication Flows

| Flow | Use Case | Required Properties |
|------|----------|---------------------|
| **Username / Password** | Development & testing | `clientId`, `clientSecret`, `username`, `password`, `securityToken` |
| **JWT Bearer** | Server-to-server (no user interaction) | `clientId`, `username`, `privateKey` |
| **Client Credentials** | Server-to-server (no user credentials) | `clientId`, `clientSecret` |

### Performance Optimisations

- **HTTP/2** with gzip compression on every request
- **Describe API caching** &mdash; object metadata is fetched once and reused
- **DatabaseMetaData caching** &mdash; single instance per connection
- **Composite API batching** &mdash; up to 25 DML operations in a single HTTP round-trip
- **Bulk API 2.0** &mdash; async CSV-based ingest for large data volumes (configurable opt-in)
- **Automatic token refresh** &mdash; transparent 401 retry with re-authentication
- **Connection pooling** &mdash; `SalesforceDataSource` works with HikariCP, C3P0, and other pools

---

## Quick Start

### Requirements

- **Java 17** or later
- A Salesforce org with API access enabled
- A Connected App with OAuth credentials

### Build

```bash
git clone https://github.com/jonpallas-varelma/salesforce-jdbc.git
cd salesforce-jdbc
mvn clean package
```

The driver JAR is produced at `target/salesforce-jdbc-0.1.0-SNAPSHOT.jar`.

### Connect with Java

```java
import java.sql.*;
import java.util.Properties;

Properties props = new Properties();
props.setProperty("clientId",       "YOUR_CONNECTED_APP_CLIENT_ID");
props.setProperty("clientSecret",   "YOUR_CONNECTED_APP_CLIENT_SECRET");
props.setProperty("username",       "you@example.com");
props.setProperty("password",       "yourPassword");
props.setProperty("securityToken",  "yourSecurityToken");
props.setProperty("loginUrl",       "https://login.salesforce.com");
props.setProperty("authFlow",       "password");

try (Connection conn = DriverManager.getConnection("jdbc:salesforce:", props);
     Statement stmt = conn.createStatement();
     ResultSet rs = stmt.executeQuery("SELECT Id, Name FROM Account LIMIT 10")) {

    while (rs.next()) {
        System.out.println(rs.getString("Id") + " - " + rs.getString("Name"));
    }
}
```

### Connect with a Vault File

`VaultReader` decides the file format purely from the filename suffix: anything ending in **`.enc`** is treated as **AES-256-GCM encrypted** (12-byte IV prefix + ciphertext with a 128-bit trailing auth tag, key = `SHA-256(VAULT_KEY)`); any other name is read as plain UTF-8 JSON.

**Plaintext** (any name *without* a `.enc` suffix, e.g. `~/.vault/vault.json`):

```json
{
  "clientId": "YOUR_CLIENT_ID",
  "clientSecret": "YOUR_CLIENT_SECRET",
  "username": "you@example.com",
  "password": "yourPassword",
  "securityToken": "yourToken",
  "loginUrl": "https://login.salesforce.com",
  "authFlow": "password"
}
```

```java
VaultReader vault = VaultReader.load("/path/to/vault.json"); // no .enc suffix → read as plain JSON
```

**Encrypted** (name ending in `.enc`, e.g. the default `~/.vault/vault.json.enc`) — set `VAULT_KEY` in the environment first; the driver derives the AES-256 key as `SHA-256(VAULT_KEY)`:

```bash
export VAULT_KEY='a-long-random-passphrase-only-you-know'
```

```java
VaultReader vault = VaultReader.load(null); // defaults to ~/.vault/vault.json.enc
```

> **Note:** Writing plaintext JSON into a file named `vault.json.enc` will **not** work — the `.enc` suffix always triggers AES-256-GCM decryption, so plaintext bytes there fail with `Encrypted vault requires the VAULT_KEY environment variable...` or `Failed to decrypt vault (wrong VAULT_KEY or corrupt file)`. Use a non-`.enc` filename for plaintext vaults.

Either way, properties are read the same way:

```java
Properties props = new Properties();
props.setProperty("clientId",       vault.get("clientId"));
props.setProperty("clientSecret",   vault.get("clientSecret"));
props.setProperty("username",       vault.get("username"));
props.setProperty("password",       vault.get("password"));
props.setProperty("securityToken",  vault.get("securityToken"));
props.setProperty("loginUrl",       vault.get("loginUrl"));
props.setProperty("authFlow",       vault.get("authFlow"));

Connection conn = DriverManager.getConnection("jdbc:salesforce:", props);
```

---

## DBeaver Setup

1. Open **DBeaver** &rarr; **Database** &rarr; **Driver Manager** &rarr; **New**
2. Configure the driver:

   | Field | Value |
   |-------|-------|
   | Driver Name | `Salesforce` |
   | Class Name | `com.varelma.salesforce.jdbc.SalesforceDriver` |
   | URL Template | `jdbc:salesforce:` |

3. Under the **Libraries** tab, click **Add File** and select `salesforce-jdbc-0.1.0-SNAPSHOT.jar`
4. Click **OK**, then create a new connection using the Salesforce driver
5. In the connection properties, add each credential property (`clientId`, `clientSecret`, `username`, `password`, `securityToken`, `loginUrl`, `authFlow`)

---

## SQL Examples

### Basic Queries

```sql
-- Simple select with filter
SELECT Id, Name, Industry FROM Account WHERE Industry = 'Technology'

-- Aggregate with grouping
SELECT Industry, COUNT(Id) FROM Account GROUP BY Industry HAVING COUNT(Id) > 5

-- Ordering and pagination
SELECT Name, CreatedDate FROM Contact ORDER BY CreatedDate DESC LIMIT 50 OFFSET 10
```

### JOINs (Auto-Translated to SOQL)

Simple 2-table JOINs where the ON condition is `child.ForeignKey = parent.Id` are automatically translated to native SOQL relationship queries using dot notation. This eliminates the need to fetch both tables separately and join in memory.

```sql
-- Automatically translated to: SELECT Account.Name, FirstName, LastName FROM Contact
SELECT a.Name, c.FirstName, c.LastName
FROM Account a
JOIN Contact c ON c.AccountId = a.Id

-- LEFT JOIN also translated (parent fields are null when no match) —
-- note the child table (holding the FK) must be the FROM/primary table
SELECT o.Amount, a.Name
FROM Opportunity o
LEFT JOIN Account a ON o.AccountId = a.Id
WHERE o.StageName = 'Closed Won'
```

> **How it works:** The driver uses the Salesforce Describe API to discover relationship names (e.g., `AccountId` &rarr; relationship name `Account`), then rewrites `a.Name` to `Account.Name` in SOQL and queries from the child table. The nested JSON response is automatically flattened.

> **JOIN eligibility, precisely:** beyond the `child.FK = parent.Id` shape, translation also requires exactly one JOIN (a second JOIN always falls back), no `DISTINCT`/`GROUP BY`/`HAVING`, and every SELECT item to be a bare column or function call (no `*`, `CASE`, `CAST`, arithmetic, or subqueries anywhere in SELECT/WHERE/HAVING/ORDER BY). For `LEFT JOIN` specifically, **the child (FK-holding) table must be the `FROM`/primary table** — a "parent-driven" LEFT JOIN (parent as `FROM`, child in the `LEFT JOIN` clause, e.g. `FROM Account a LEFT JOIN Opportunity o ON o.AccountId = a.Id`) always falls back to client-side execution, even though the results are still correct.

JOINs that cannot be translated (RIGHT, FULL, CROSS, multi-table, complex ON conditions, or any of the gates above) automatically fall back to client-side execution.

### Set Operations (Client-Side)

```sql
-- Combine names from two objects
SELECT Name FROM Account
UNION
SELECT LastName FROM Contact

-- Find accounts that also appear as leads
SELECT Name FROM Account
INTERSECT
SELECT Company FROM Lead
```

### CASE and CAST (Client-Side)

```sql
-- Categorise accounts by size
SELECT Name,
       CASE
         WHEN NumberOfEmployees > 1000 THEN 'Enterprise'
         WHEN NumberOfEmployees > 100  THEN 'Mid-Market'
         ELSE 'SMB'
       END AS Segment
FROM Account

-- Type conversion
SELECT Name, CAST(AnnualRevenue AS VARCHAR) AS RevenueStr FROM Account
```

### DML Operations

```sql
-- Insert a record
INSERT INTO Account (Name, Industry) VALUES ('Acme Corp', 'Technology')

-- Update with complex filter
UPDATE Account SET Industry = 'Tech' WHERE Name LIKE '%Corp%'

-- Delete with subquery-style filter
DELETE FROM Contact WHERE AccountId = '001xx000003DGbYAAW'
```

### Prepared Statements

```java
PreparedStatement ps = conn.prepareStatement(
    "SELECT Id, Name FROM Account WHERE Industry = ? AND Name LIKE ?"
);
ps.setString(1, "Technology");
ps.setString(2, "%Corp%");
ResultSet rs = ps.executeQuery();
```

### Native SOQL Pass-Through

Prefix any query with `/* soql */` to bypass the SQL parser entirely and send raw SOQL directly to the Salesforce `/query` endpoint. This is useful for SOQL-specific features that don't have a SQL equivalent, such as parent-to-child subqueries, polymorphic fields, or `TYPEOF`.

```java
// Child-to-parent relationship subquery (SOQL-only syntax)
ResultSet rs = stmt.executeQuery(
    "/* soql */ SELECT Name, (SELECT FirstName, LastName FROM Contacts) FROM Account LIMIT 10"
);

// TYPEOF for polymorphic fields
ResultSet rs = stmt.executeQuery(
    "/* soql */ SELECT TYPEOF What WHEN Account THEN Name WHEN Opportunity THEN Amount END FROM Task"
);

// Any valid SOQL — passed as-is to the REST API
ResultSet rs = stmt.executeQuery(
    "/* soql */ SELECT Id, Name FROM Account WHERE CreatedDate = LAST_N_DAYS:30"
);
```

The prefix also works with `PreparedStatement` (parameters are resolved before the prefix is checked):

```java
PreparedStatement ps = conn.prepareStatement(
    "/* soql */ SELECT Id, Name FROM Account WHERE Industry = ?"
);
ps.setString(1, "Technology");
ResultSet rs = ps.executeQuery();
```

> **Note:** The `/* soql */` prefix is case-sensitive and must appear at the start of the SQL string (leading whitespace is allowed). The `/*soql*/` form (without spaces) is also accepted.

---

## Connection Properties

| Property | Required | Default | Description |
|----------|----------|---------|-------------|
| `clientId` | Yes | &mdash; | OAuth Connected App consumer key |
| `clientSecret` | Depends | &mdash; | OAuth consumer secret (not needed for JWT) |
| `username` | Depends | &mdash; | Salesforce username (not needed for client credentials) |
| `password` | Depends | &mdash; | Salesforce password (only for password flow) |
| `securityToken` | No | `""` | Appended to password for password flow |
| `privateKey` | Depends | &mdash; | PEM-encoded PKCS#8 private key (JWT flow only) |
| `loginUrl` | No | `https://login.salesforce.com` | Login endpoint (use `https://test.salesforce.com` for sandboxes) |
| `authFlow` | No | `password` | One of: `password`, `jwt`, `client_credentials`. An unrecognized value silently falls back to `password` rather than raising an error |
| `loginTimeout` | No | unset (no timeout) | Connect timeout in whole seconds, applied to the connection's shared HTTP client &mdash; bounds every request the connection makes, not just the initial login |
| `useBulkApi` | No | `false` | Set to `true` to enable Bulk API 2.0 for large DML operations |
| `bulkThreshold` | No | `200` | Row count strictly greater than which Bulk API is used (when `useBulkApi=true`) |
| `bulkPollIntervalMs` | No | `2000` | Milliseconds between Bulk API job status polls |
| `bulkMaxPollMs` | No | `300000` (5 min, built-in) | Overrides the ceiling on how long the driver polls a Bulk job before giving up with `SQLTimeoutException` |
| `streaming` | No | `false` | Set to `true` for memory-efficient streaming of large result sets |

---

## Bulk API 2.0

For large data volumes, the driver can use Salesforce's Bulk API 2.0 instead of the interactive REST APIs. Bulk API processes data asynchronously using CSV uploads and can handle up to 150 MB per job &mdash; that figure is a Salesforce platform limit, not something the driver itself validates, chunks, or truncates for; exceeding it surfaces as whatever HTTP error Salesforce's Bulk API returns.

### Enabling Bulk API

Set `useBulkApi` to `true` in your connection properties or vault file:

```json
{
  "clientId": "...",
  "useBulkApi": "true",
  "bulkThreshold": "200",
  "bulkPollIntervalMs": "2000",
  "bulkMaxPollMs": "600000"
}
```

### How It Works

The driver uses a **switch + threshold** routing strategy:

1. **`useBulkApi=false`** (default) &mdash; all DML uses the fast interactive APIs (sObject REST + Composite API). This is best for small to medium operations where low latency matters.

2. **`useBulkApi=true`** &mdash; when a DML operation affects more rows than `bulkThreshold` (default 200), the driver automatically routes to Bulk API 2.0. Below the threshold, interactive APIs are still used.

| Operation | Below Threshold | Above Threshold (Bulk) |
|-----------|----------------|------------------------|
| Multi-row INSERT | Individual POST per row | CSV upload &rarr; async job |
| INSERT ... SELECT | POST per selected row | CSV upload &rarr; async job |
| UPDATE (complex WHERE) | Composite API (25/batch) | CSV upload &rarr; async job |
| DELETE (complex WHERE) | Composite API (25/batch) | CSV upload &rarr; async job |

The Bulk API lifecycle is fully managed: create job &rarr; upload CSV &rarr; close job &rarr; poll until complete &rarr; collect results. Failed records are reported in the `SQLException` message. If a job doesn't reach a terminal state before `bulkMaxPollMs` elapses (5 minutes by default), the driver throws `SQLTimeoutException` and deliberately leaves the job running server-side rather than aborting it, since aborting at that point would commit whatever partial data had already loaded while discarding the rest.

> **Gotcha:** Bulk API 2.0 treats an *empty* CSV field on `UPDATE`/`UPSERT` as "leave unchanged," not "set to null." To actually null a field, the driver serializes it as the literal sentinel token `#N/A` &mdash; this happens automatically, but a raw CSV export you hand-craft yourself must follow the same convention to null a field via Bulk API.

---

## Connection Pooling

The driver provides a `SalesforceDataSource` class that implements `javax.sql.DataSource`, making it compatible with all major connection pool libraries.

### HikariCP

```java
HikariConfig config = new HikariConfig();
config.setDataSourceClassName("com.varelma.salesforce.jdbc.SalesforceDataSource");
config.addDataSourceProperty("clientId",       "YOUR_CLIENT_ID");
config.addDataSourceProperty("clientSecret",   "YOUR_CLIENT_SECRET");
config.addDataSourceProperty("username",       "you@example.com");
config.addDataSourceProperty("password",       "yourPassword");
config.addDataSourceProperty("securityToken",  "yourToken");
config.addDataSourceProperty("loginUrl",       "https://login.salesforce.com");
config.addDataSourceProperty("authFlow",       "password");
config.addDataSourceProperty("useBulkApi",     "false");
config.setMaximumPoolSize(10);

HikariDataSource ds = new HikariDataSource(config);

try (Connection conn = ds.getConnection();
     Statement stmt = conn.createStatement();
     ResultSet rs = stmt.executeQuery("SELECT Id, Name FROM Account LIMIT 5")) {
    while (rs.next()) {
        System.out.println(rs.getString("Name"));
    }
}
```

### C3P0

```java
ComboPooledDataSource cpds = new ComboPooledDataSource();
cpds.setDataSourceName("salesforce");
cpds.setDriverClass("com.varelma.salesforce.jdbc.SalesforceDriver");
cpds.setJdbcUrl("jdbc:salesforce:");
cpds.setUser("you@example.com");
cpds.setPassword("yourPassword");

// Additional properties via connection customiser
cpds.getProperties().setProperty("clientId",      "YOUR_CLIENT_ID");
cpds.getProperties().setProperty("clientSecret",  "YOUR_CLIENT_SECRET");
cpds.getProperties().setProperty("loginUrl",      "https://login.salesforce.com");
```

### Direct DataSource Usage

```java
SalesforceDataSource ds = new SalesforceDataSource();
ds.setClientId("YOUR_CLIENT_ID");
ds.setClientSecret("YOUR_CLIENT_SECRET");
ds.setUsername("you@example.com");
ds.setPassword("yourPassword");
ds.setLoginUrl("https://login.salesforce.com");

Connection conn = ds.getConnection();
```

### Connection Validation

The driver's `isValid(timeout)` method performs a lightweight `GET /limits` call to Salesforce, ensuring pool libraries like HikariCP can detect and evict stale connections.

---

## DDL Support

The driver supports `CREATE TABLE`, `ALTER TABLE`, and `DROP TABLE` via the Salesforce Tooling API. SQL DDL is mapped to Salesforce custom object and field operations.

### Salesforce Naming Convention

Custom objects and fields in Salesforce must end with `__c`. The driver auto-appends this suffix if not already present:

```sql
CREATE TABLE MyObject (...)     -- Creates MyObject__c
CREATE TABLE MyObject__c (...)  -- Keeps MyObject__c
```

### CREATE TABLE

```sql
CREATE TABLE Product (
    Name        VARCHAR(100) NOT NULL,
    Price       DECIMAL(18, 2),
    Quantity    INTEGER DEFAULT 0,
    IsActive    BOOLEAN DEFAULT TRUE,
    Description TEXT,
    CreatedAt   TIMESTAMP,
    PRIMARY KEY (Name)
)
```

**SQL Type &rarr; Salesforce Type Mapping:**

| SQL Type | Salesforce Type | Notes |
|----------|----------------|-------|
| `VARCHAR(n)` (n &le; 255) | Text | `length` = `max(1, n)` &mdash; `VARCHAR(0)` creates length 1, not 0 |
| `VARCHAR(n)` (n &gt; 255) | Long Text Area | `length` = `min(n, 131072)` &mdash; silently clamped to Salesforce's cap, not passed through as-is |
| `TEXT` / `CLOB` | Long Text Area | `length` = 32768, fixed regardless of any declared length |
| `INTEGER` / `INT` / `SMALLINT` / `BIGINT` | Number | precision=18, scale=0 (all four map identically) |
| `DECIMAL(p,s)` / `NUMERIC(p,s)` | Number | Missing precision/scale default to 18/0; precision clamped to max 18; scale clamped to max 17 and forced below precision. `DECIMAL(38,10)` silently becomes `Number(18,10)` &mdash; no error |
| `FLOAT` / `DOUBLE` | Number | precision=18, scale=2 |
| `BOOLEAN` | Checkbox | If no `DEFAULT` is given, the driver auto-injects `defaultValue: false` &mdash; Salesforce requires Checkbox fields to declare one |
| `DATE` | Date | |
| `TIMESTAMP` / `DATETIME` | DateTime | |
| `BLOB` | Long Text Area | `length` = 32768, fixed (same treatment as `TEXT`/`CLOB`) |
| *(unrecognized type)* | Text | Falls back to `length` = 255 |

### ALTER TABLE

```sql
-- Add a column
ALTER TABLE Product ADD COLUMN Category VARCHAR(50)

-- Drop a column
ALTER TABLE Product DROP COLUMN Category

-- Modify a column type
ALTER TABLE Product MODIFY COLUMN Name VARCHAR(200)
```

> **Note:** `RENAME COLUMN` is not supported by Salesforce. Drop and recreate the field instead.

### DROP TABLE

```sql
-- Drop a custom object
DROP TABLE Product

-- Drop only if it exists (no error if missing)
DROP TABLE IF EXISTS Product
```

---

## Callable Statements (Apex REST)

The driver maps SQL `CALL` statements to Salesforce Apex REST endpoints. This enables invoking custom Apex classes exposed via `@RestResource` as if they were stored procedures.

### SQL CALL Syntax

```sql
-- Call with no arguments
CALL MyService()

-- Call with literal arguments
CALL AccountService('updateStatus', 'Active')

-- Call with parameter markers (via PreparedStatement)
CALL MyService(?, ?)
```

### JDBC CallableStatement

```java
// Using JDBC CallableStatement
CallableStatement cs = conn.prepareCall("{call AccountService(?, ?)}");
cs.setString(1, "updateStatus");
cs.setString(2, "Active");
cs.execute();

// Read the response
String result = cs.getString(1);
```

### How It Works

| SQL | HTTP Request |
|-----|-------------|
| `CALL MyService()` | `POST /services/apexrest/MyService` with `{}` |
| `CALL MyService('arg1', 42)` | `POST /services/apexrest/MyService` with `{"args":["arg1",42]}` |

The Apex REST class must be annotated with `@RestResource(urlMapping='/MyService')` and have an `@HttpPost` method.

> **Gotcha:** `registerOutParameter(...)` is a no-op for every overload &mdash; the JDBC-declared OUT type/position is ignored entirely. OUT values come purely from parsing the Apex REST JSON response body: a bare scalar (e.g. `"OK"` or `42`) populates index 1 only; a JSON object populates each top-level *scalar* field by both name and sequential index in textual order (nested object/array fields are silently skipped and don't consume an index); a JSON array is **not** exposed via `getXxx(int)` at all &mdash; use `execute()`/`executeQuery()`'s `ResultSet` instead. `getDate`/`getTime`/`getTimestamp` OUT accessors always throw `SQLFeatureNotSupportedException`; retrieve date/time OUT values via `getString(...)` and parse manually.

---

## INFORMATION_SCHEMA Views

The driver provides virtual `INFORMATION_SCHEMA.TABLES` and `INFORMATION_SCHEMA.COLUMNS` views backed by the Salesforce Describe API. These views follow the SQL standard and work with database tools that query metadata.

### INFORMATION_SCHEMA.TABLES

```sql
-- List all tables
SELECT * FROM INFORMATION_SCHEMA.TABLES

-- Filter by table name
SELECT * FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'Account'
```

| Column | Description |
|--------|-------------|
| `TABLE_CATALOG` | Always `salesforce` |
| `TABLE_SCHEMA` | Always `public` |
| `TABLE_NAME` | sObject API name |
| `TABLE_TYPE` | `BASE TABLE` or `SYSTEM TABLE` |
| `REMARKS` | sObject label |

### INFORMATION_SCHEMA.COLUMNS

```sql
-- List all columns for a table
SELECT * FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME = 'Account'

-- List all columns across all tables
SELECT * FROM INFORMATION_SCHEMA.COLUMNS
```

| Column | Description |
|--------|-------------|
| `TABLE_CATALOG` | Always `salesforce` |
| `TABLE_SCHEMA` | Always `public` |
| `TABLE_NAME` | sObject API name |
| `COLUMN_NAME` | Field API name |
| `ORDINAL_POSITION` | 1-based field index |
| `COLUMN_DEFAULT` | Default value |
| `IS_NULLABLE` | `YES` or `NO` |
| `DATA_TYPE` | Salesforce field type |
| `CHARACTER_MAXIMUM_LENGTH` | Field length |
| `NUMERIC_PRECISION` | Numeric precision |
| `NUMERIC_SCALE` | Numeric scale |

---

## MERGE / UPSERT Statements

The driver supports `MERGE INTO` and `UPSERT INTO` statements, which map to Salesforce's native upsert endpoint. Upsert matches records by an external ID field: if a matching record exists, it is updated; otherwise, a new record is created.

### UPSERT INTO (Salesforce-Friendly Shorthand)

```sql
-- Upsert a single record using ExternalId__c
UPSERT INTO Account (ExternalId__c, Name, Industry)
    VALUES ('EXT001', 'Acme Corp', 'Technology')
    ON ExternalId__c

-- Upsert multiple records
UPSERT INTO Account (ExternalId__c, Name, Industry)
    VALUES ('EXT001', 'Acme', 'Tech'), ('EXT002', 'Globex', 'Finance')
    ON ExternalId__c

-- With PreparedStatement
UPSERT INTO Contact (Email, FirstName, LastName)
    VALUES (?, ?, ?)
    ON Email
```

### MERGE INTO (SQL-Standard Flavor)

```sql
-- MERGE with KEY clause
MERGE INTO Account (ExternalId__c, Name, Industry)
    KEY (ExternalId__c)
    VALUES ('EXT001', 'Acme Corp', 'Technology')

-- MERGE with USING/ON/WHEN syntax
MERGE INTO Account USING (VALUES ('EXT001', 'Acme')) AS src (ExtId, Name)
    ON ExternalId__c
    WHEN MATCHED THEN UPDATE SET Name = 'Acme'
    WHEN NOT MATCHED THEN INSERT (ExternalId__c, Name) VALUES ('EXT001', 'Acme')
```

### How It Works

| SQL | HTTP Request |
|-----|-------------|
| `UPSERT INTO Account (...) VALUES (...) ON ExtId__c` | `PATCH /sobjects/Account/ExtId__c/{value}` |
| Multi-row UPSERT (Bulk API enabled) | Bulk API 2.0 upsert job with `externalIdFieldName` |

For multi-row MERGE/UPSERT with `useBulkApi=true`, the driver automatically routes to Bulk API 2.0 when the row count exceeds `bulkThreshold`.

---

## Streaming Query Results

For large result sets, the driver supports memory-efficient streaming that keeps only one page of results (~2000 rows) in memory at a time, regardless of total result size.

### Enabling Streaming

Set `streaming=true` in your connection properties:

```java
props.setProperty("streaming", "true");
```

### How It Works

Salesforce paginates query results into pages (up to 2000 rows each). The driver offers two modes:

| Mode | Memory | Scrolling | Default |
|------|--------|-----------|---------|
| **Buffered** | All fetched pages kept in memory | Full | Yes |
| **Streaming** | Only current page in memory | Forward-only | No |

In **streaming mode**, previously consumed pages are discarded when the next page is fetched. This keeps memory usage proportional to one page, even for million-row result sets.

### Fetch Size

Control the page size (200&ndash;2000 rows) with `setFetchSize()`:

```java
Statement stmt = conn.createStatement();
stmt.setFetchSize(500);  // 500 rows per page (smaller pages = less memory)
ResultSet rs = stmt.executeQuery("SELECT Id, Name FROM Account");
```

### Progress Tracking

The streaming `ResultSet` exposes progress methods:

```java
SalesforceResultSet sfRs = (SalesforceResultSet) rs;
int total = sfRs.getTotalSize();        // Total records matching query
long consumed = sfRs.getRowsConsumed(); // Records consumed so far
boolean more = sfRs.hasMorePages();     // Are there more pages?
```

---

## Architecture

```
com.varelma.salesforce.jdbc
├── SalesforceDriver            JDBC Driver entry point (jdbc:salesforce:)
├── SalesforceDataSource        javax.sql.DataSource for connection pooling
├── SalesforceConnection        Connection lifecycle, HTTP/2 client, auth
├── SalesforceStatement         Statement execution, SOQL dispatch, DML, DDL
├── SalesforcePreparedStatement Parameterised queries (? substitution)
├── SalesforceCallableStatement CallableStatement → Apex REST invocation
├── SalesforceResultSet         Row iteration over Salesforce JSON responses
├── SalesforceResultSetMetaData Column names, SQL types, display sizes
├── SalesforceMetaData          DatabaseMetaData (tables, columns, capabilities)
├── SalesforceAuth              OAuth 2.0 (password, JWT, client_credentials)
├── VaultReader                 Credential loading from vault file
│
├── bulk/
│   ├── BulkApiClient           Bulk API 2.0 ingest lifecycle (create/upload/poll)
│   └── CsvWriter               RFC 4180 CSV generation for bulk uploads
│
├── ddl/
│   └── ToolingApiClient        DDL execution via Salesforce Tooling API
│
├── schema/
│   └── InformationSchemaHandler Virtual INFORMATION_SCHEMA views
│
└── sql/
    ├── SqlTokenizer            Lexer: SQL text → token stream
    ├── SqlToken                Token record (type, value, position)
    ├── SqlTokenType            Token type enum (118 types incl. DDL/type/MERGE keywords)
    ├── SqlParser               Recursive-descent parser → AST (DML + DDL + CALL + MERGE)
    ├── SqlAst                  Sealed interfaces & records for AST nodes
    ├── SoqlTranslator          AST → SOQL string (with client-side detection)
    ├── JoinTranslator          SQL JOIN → SOQL relationship query (dot notation)
    ├── QueryExecutor           Client-side execution (JOINs, UNION, CASE, etc.)
    └── SqlParseException       Parse error reporting
```

### Design Decisions

- **Zero runtime dependencies** &mdash; uses only `java.sql`, `java.net.http`, and `java.security` from the JDK
- **Hand-written recursive-descent parser** &mdash; no generated code, full control over error messages and Salesforce-specific quirks (e.g. allowing keywords as identifiers)
- **SOQL pass-through first** &mdash; the translator pushes as much work as possible to the Salesforce server; simple JOINs are translated to SOQL relationship queries; client-side execution is only used when the SQL feature has no SOQL equivalent
- **Sealed AST** &mdash; Java 17 sealed interfaces and records for type-safe, exhaustive pattern matching over SQL nodes

---

## Testing

```bash
# Run all tests
mvn test

# Run a specific test class
mvn test -Dtest=SqlParserTest

# Run a specific nested test class
mvn test -Dtest="QueryExecutorTest\$JoinTests"
```

### Test Breakdown

818 tests across 37 test classes. The main suites:

| Test Class | Tests | Covers |
|------------|-------|--------|
| `SqlTokenizerTest` | 45 | Lexer: keywords, strings, numbers, operators, edge cases |
| `SqlParserTest` | 78 | Parser: SELECT, INSERT, UPDATE, DELETE, JOINs, UNIONs, expressions |
| `SqlParserDdlTest` | 33 | Parser: CREATE TABLE, ALTER TABLE, DROP TABLE, CALL statement |
| `SoqlTranslatorTest` | 43 | SQL-to-SOQL translation, BETWEEN rewrite, client-side detection |
| `JoinTranslatorTest` | 42 | JOIN-to-SOQL translation, analysis, SOQL generation, JSON parsing |
| `QueryExecutorTest` | 57 | Expression evaluation, JOINs, set operations, GROUP BY, DISTINCT |
| `SalesforceStatementTest` | 36 | End-to-end statement execution, batch DML, wildcard expansion, native SOQL pass-through |
| `CsvWriterTest` | 19 | RFC 4180 CSV generation, quoting, null handling, special characters |
| `BulkApiClientTest` | 17 | Bulk API lifecycle, job creation, CSV upload, polling, error handling |
| `SalesforceDataSourceTest` | 17 | DataSource properties, connection building, wrapper interface |
| `ToolingApiClientTest` | 22 | DDL execution, type mapping, name normalisation, drop/alter flow |
| `SalesforceCallableStatementTest` | 10 | Procedure name extraction, JDBC/SQL CALL syntax parsing |
| `InformationSchemaHandlerTest` | 10 | Virtual views structure, result columns, multi-row output |
| `SqlParserMergeUpsertTest` | 27 | UPSERT INTO, MERGE INTO (KEY, USING/ON/WHEN), values, errors |
| `SalesforceResultSetStreamingTest` | 26 | Streaming mode, fetch size, progress, total size, navigation |
| `BulkApiUpsertTest` | 8 | Bulk API upsert lifecycle, job creation, error handling |
| `SecurityTest` | 45 | SOQL injection prevention, JSON string escaping, Apex endpoint name validation |

---

## Known Limitations

- **SOQL subset only** &mdash; the driver translates a subset of SQL to SOQL. Features like `WINDOW` functions, `WITH` (CTEs), correlated subqueries, and derived-table subqueries in `FROM` are not supported.
- **DDL is non-transactional** &mdash; `CREATE TABLE` creates the custom object first, then adds fields one by one. If a field fails, the driver best-effort auto-drops the just-created object before propagating the error, but this isn't atomic against concurrent readers. `ALTER TABLE` actions (when several are given in one statement) apply one at a time with no rollback.
- **RENAME COLUMN** &mdash; not supported by Salesforce. Drop and recreate the field instead.
- **No connection encryption configuration** &mdash; all connections use HTTPS (enforced), but TLS version and cipher suite selection is delegated to the JVM defaults.
- **No `refresh_token` grant support** &mdash; "refreshing" an expired/401'd token really means re-running the full configured auth flow (password/JWT/client_credentials) from scratch; the driver never requests or stores a `refresh_token`.
- **`SalesforceDataSource` is not `Serializable`/`Referenceable`** &mdash; JNDI providers that bind objects by serialization or by dereferencing a `javax.naming.Reference` cannot bind a live instance; only reflection-based bean-property container mechanisms work.
- **`jdbcCompliant()` returns `false`**, and `getJDBCMajorVersion()`/`getJDBCMinorVersion()` report `0`/`0` rather than a real JDBC spec version. `DatabaseMetaData.supportsGetGeneratedKeys()` also reports `false` even though `Statement.getGeneratedKeys()` is actually implemented and works &mdash; don't gate on the capability flag.
- **Thread safety** &mdash; `Connection` is thread-safe: pool maintenance threads may call `isValid()`, `close()`, or `abort()` concurrently with application threads. `Statement` and `ResultSet` are single-thread-use, except that `close()` and `cancel()` are safe from another thread. `DatabaseMetaData` is safe for concurrent metadata access.

---

## Roadmap

- [x] ~~Connection pooling integration (HikariCP, C3P0)~~ &mdash; `SalesforceDataSource` added
- [x] ~~Bulk API 2.0 support for large data volumes~~ &mdash; configurable via `useBulkApi`
- [x] ~~DDL support (`CREATE TABLE`, `ALTER TABLE`, `DROP TABLE`)~~ &mdash; via Salesforce Tooling API
- [x] ~~Stored procedure / callable statement support~~ &mdash; `CALL` mapped to Apex REST endpoints
- [x] ~~`INFORMATION_SCHEMA` views~~ &mdash; `TABLES` and `COLUMNS` virtual views via Describe API
- [x] ~~Streaming query results for large datasets~~ &mdash; memory-efficient lazy pagination with configurable fetch size
- [x] ~~`MERGE` / `UPSERT` statement support~~ &mdash; `MERGE INTO ... KEY (...)` and `UPSERT INTO ... ON keyField`
- [x] ~~JOIN-to-SOQL translation~~ &mdash; simple 2-table JOINs automatically translated to native SOQL relationship queries
- [x] ~~Native SOQL pass-through~~ &mdash; `/* soql */` prefix bypasses parser for advanced SOQL features
- [x] ~~Encrypted vault credential storage~~ &mdash; AES-256-GCM for any vault filename ending in `.enc`, keyed by `VAULT_KEY`
- [ ] Maven Central publication

---

## Documentation

- **[Setup &amp; Configuration Guide](https://varelma.com/docs/)** &mdash; every connection property, all three OAuth flows, the credential vault, pooling, Bulk API, streaming, DDL, and troubleshooting. Source: [`docs/setup.html`](docs/setup.html).
- **[varelma.com](https://varelma.com/)** &mdash; overview of how the translation pipeline works.
- **[SECURITY.md](SECURITY.md)** &mdash; how to report a vulnerability.

---

## Contributing

1. Fork the repository
2. Create a feature branch (`git checkout -b feature/my-feature`)
3. Commit your changes (`git commit -m 'Add my feature'`)
4. Push to the branch (`git push origin feature/my-feature`)
5. Open a Pull Request

---

## License

This project is licensed under the [Apache License 2.0](LICENSE).

---

<p align="center">
  Built with <img src="https://avatars.githubusercontent.com/u/13972712?s=16&v=4" alt="Varelma" width="16" height="16" /> by <a href="https://github.com/varelma">Varelma</a>
</p>

# Security Policy

## Reporting a vulnerability

Please do not open a public issue for a security problem.

Report it privately, either:

- through GitHub: **Security → Report a vulnerability** on this repository, or
- by email to jon@varelma.com.

Include the driver version or commit, what you observed, and the steps to reproduce it.

## Supported versions

Only the latest commit on `main` is supported. The driver is pre-1.0.

## Scope notes

- The driver runs entirely inside your JVM and talks directly to Salesforce over HTTPS.
  There is no Varelma service in the data path.
- Encrypted vault files (`*.enc`) use AES-256-GCM with a key derived as `SHA-256(VAULT_KEY)`.
  There is no salt or key stretching, so `VAULT_KEY` must be a high-entropy random value,
  not a memorable passphrase.

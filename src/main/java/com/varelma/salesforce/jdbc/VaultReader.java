package com.varelma.salesforce.jdbc;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Minimal vault reader for storing sensitive credentials.
 * <p>
 * Reads a flat JSON object from a vault file and provides key-value access.
 * </p>
 *
 * <h2>File Format</h2>
 * The vault file should contain a simple flat JSON object:
 * <pre>
 * {
 *   "clientId": "your_client_id",
 *   "clientSecret": "your_client_secret",
 *   "username": "your_username"
 * }
 * </pre>
 *
 * <h2>Encryption</h2>
 * When the vault path ends in {@code .enc} (including the default
 * {@code ~/.vault/vault.json.enc}), the file is treated as encrypted and is decrypted
 * with AES-256-GCM before parsing. The key is taken from the {@code VAULT_KEY}
 * environment variable: the 256-bit AES key is derived as {@code SHA-256(VAULT_KEY)},
 * and the file layout is a 12-byte random IV followed by the GCM ciphertext (with a
 * trailing 128-bit authentication tag). If {@code VAULT_KEY} is absent, loading an
 * {@code .enc} file fails loudly rather than silently returning null for every key.
 * A plaintext vault can be used by pointing at a path that does <em>not</em> end in
 * {@code .enc} (e.g. {@code ~/.vault/vault.json}).
 *
 * <h2>Usage</h2>
 * <pre>
 * VaultReader vault = VaultReader.load(null); // uses ~/.vault/vault.json.enc, decrypted with VAULT_KEY
 * String clientSecret = vault.get("clientSecret");
 * </pre>
 *
 * @see com.varelma.salesforce.jdbc.SalesforceAuth
 */
public class VaultReader {
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;

    private final Map<String, String> map = new HashMap<>();

    private VaultReader() {}

    /**
     * Loads vault credentials from a file. Encrypted ({@code .enc}) vaults are decrypted
     * using the {@code VAULT_KEY} environment variable.
     *
     * @param vaultPath path to the vault file; if null or empty, defaults to
     *                  {@code ~/.vault/vault.json.enc}
     * @return a VaultReader instance with credentials loaded
     * @throws IOException if the vault file does not exist, cannot be read, is encrypted
     *                     but {@code VAULT_KEY} is not set, or cannot be decrypted
     */
    public static VaultReader load(String vaultPath) throws IOException {
        return load(vaultPath, System.getenv("VAULT_KEY"));
    }

    /**
     * Loads vault credentials from a file using an explicitly supplied vault key.
     * Package-visible to allow decryption to be exercised without an environment variable.
     *
     * @param vaultPath path to the vault file; if null or empty, defaults to
     *                  {@code ~/.vault/vault.json.enc}
     * @param vaultKey  key material used to decrypt {@code .enc} vaults; ignored for
     *                  plaintext vaults
     * @return a VaultReader instance with credentials loaded
     * @throws IOException if the vault file does not exist, cannot be read, is encrypted
     *                     but no key was supplied, or cannot be decrypted
     */
    static VaultReader load(String vaultPath, String vaultKey) throws IOException {
        VaultReader vr = new VaultReader();
        Path p = (vaultPath == null || vaultPath.isEmpty()) ?
            Paths.get(System.getProperty("user.home"), ".vault", "vault.json.enc") :
            Paths.get(vaultPath);
        if (!Files.exists(p)) {
            throw new IOException("Vault file not found: " + p.toString());
        }
        byte[] raw = Files.readAllBytes(p);
        String content;
        if (p.getFileName() != null && p.getFileName().toString().endsWith(".enc")) {
            if (vaultKey == null || vaultKey.isBlank()) {
                throw new IOException("Encrypted vault requires the VAULT_KEY environment variable "
                        + "to be set for decryption: " + p);
            }
            content = decrypt(raw, vaultKey);
        } else {
            content = new String(raw, StandardCharsets.UTF_8);
        }
        vr.parseJson(content);
        return vr;
    }

    /**
     * Decrypts an AES-256-GCM vault blob laid out as [12-byte IV][ciphertext+tag].
     * The AES key is derived as {@code SHA-256(vaultKey)}.
     */
    private static String decrypt(byte[] blob, String vaultKey) throws IOException {
        if (blob.length < GCM_IV_BYTES + (GCM_TAG_BITS / 8)) {
            throw new IOException("Encrypted vault is too short to contain an IV and GCM tag");
        }
        try {
            SecretKeySpec keySpec = deriveKey(vaultKey);
            byte[] iv = Arrays.copyOfRange(blob, 0, GCM_IV_BYTES);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, keySpec, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] plain = cipher.doFinal(blob, GCM_IV_BYTES, blob.length - GCM_IV_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IOException("Failed to decrypt vault (wrong VAULT_KEY or corrupt file): "
                    + e.getMessage(), e);
        }
    }

    /**
     * Encrypts plaintext into the AES-256-GCM vault format understood by {@link #decrypt}.
     * Package-visible so encrypted vaults can be produced for testing without shipping a
     * separate tool.
     */
    static byte[] encrypt(String plaintext, String vaultKey) throws IOException {
        try {
            SecretKeySpec keySpec = deriveKey(vaultKey);
            byte[] iv = new byte[GCM_IV_BYTES];
            new SecureRandom().nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(ct, 0, out, iv.length, ct.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IOException("Failed to encrypt vault: " + e.getMessage(), e);
        }
    }

    private static SecretKeySpec deriveKey(String vaultKey) throws GeneralSecurityException {
        byte[] keyBytes = MessageDigest.getInstance("SHA-256")
                .digest(vaultKey.getBytes(StandardCharsets.UTF_8));
        return new SecretKeySpec(keyBytes, "AES");
    }

    private void parseJson(String json) {
        // Parse a flat JSON object using the shared, escape-aware parser so that values
        // containing commas, escaped quotes, or backslashes are handled correctly.
        if (json == null) return;
        int start = json.indexOf('{');
        if (start < 0) return;
        int end = JsonUtil.findMatchingBrace(json, start);
        if (end < 0) return;
        JsonUtil.parseObjectFields(json, start, end, map);
    }

    /**
     * Retrieves a credential value from the vault.
     *
     * @param key the credential key (e.g., "clientSecret")
     * @return the credential value, or null if not found
     */
    public String get(String key) {
        return map.get(key);
    }
}

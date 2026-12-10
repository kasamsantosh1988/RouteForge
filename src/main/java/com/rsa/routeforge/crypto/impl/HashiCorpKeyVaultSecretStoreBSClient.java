package com.rsa.routeforge.crypto.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rsa.routeforge.crypto.SecretStoreClient;
import com.rsa.routeforge.error.KeyNotFoundException;
import com.rsa.routeforge.error.SecretStoreException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.vault.authentication.AppRoleAuthentication;
import org.springframework.vault.authentication.AppRoleAuthenticationOptions;
import org.springframework.vault.authentication.AppRoleAuthenticationOptions.RoleId;
import org.springframework.vault.authentication.AppRoleAuthenticationOptions.SecretId;
import org.springframework.vault.authentication.LifecycleAwareSessionManager;
import org.springframework.vault.client.ClientHttpRequestFactoryFactory;
import org.springframework.vault.client.VaultClients;
import org.springframework.vault.client.VaultEndpoint;
import org.springframework.vault.core.VaultKeyValueOperations;
import org.springframework.vault.core.VaultKeyValueOperationsSupport.KeyValueBackend;
import org.springframework.vault.core.VaultTemplate;
import org.springframework.vault.support.ClientOptions;
import org.springframework.vault.support.SslConfiguration;
import org.springframework.vault.support.VaultResponse;
import org.springframework.web.client.RestOperations;

import java.net.URI;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.function.Supplier;

/**
 * {@link SecretStoreClient} on HashiCorp Vault, using Spring Vault.
 * <p>
 * All keys live as fields of one KV secret ({@code hashicorp.vault.bs.path}, e.g. {@code tstrskv/bimasugam_enc_keys_uat}).
 * The first path segment is the KV mount unless {@code hashicorp.vault.kv-mount} is set. KV version 2 is assumed,
 * as with the previous driver's default; set {@code hashicorp.vault.kv-version=1} for a version 1 mount.
 * <p>
 * Login is AppRole. {@link LifecycleAwareSessionManager} renews the token before it expires and logs in again when it
 * cannot be renewed. A call rejected with 403 (token revoked outside the application) logs in again and retries once.
 * <p>
 * Use an {@code https://} Vault URI: the AppRole secret-id and the token are sent on every login and call.
 */
@Slf4j
@Component
public class HashiCorpKeyVaultSecretStoreBSClient implements SecretStoreClient, DisposableBean {

    private static final String ACTIVE_RSKEY_POINTER = "RSTOBS-active-key-id";
    private static final String ACTIVE_BSKEY_POINTER = "BSTORS-active-key-id";

    private final String mount;
    private final String secretPath;
    private final KeyValueBackend backend;
    private final VaultEndpoint endpoint;
    private final ClientHttpRequestFactory requestFactory;
    private final RestOperations restOperations;
    private final AppRoleAuthenticationOptions appRole;
    private final ThreadPoolTaskScheduler scheduler;
    private final ObjectMapper objectMapper = new ObjectMapper();

    // Replaced when a revoked token forces a fresh login.
    private volatile LifecycleAwareSessionManager sessionManager;
    private volatile VaultKeyValueOperations kv;

    public HashiCorpKeyVaultSecretStoreBSClient(
            @Value("${hashicorp.vault.uri}") String vaultUri,
            @Value("${hashicorp.vault.roleid}") String roleId,
            @Value("${hashicorp.vault.secretid}") String secretId,
            @Value("${hashicorp.vault.bs.path}") String path,
            @Value("${hashicorp.vault.kv-mount:}") String kvMount,
            @Value("${hashicorp.vault.kv-version:2}") int kvVersion) {

        String trimmed = path.replaceAll("^/+|/+$", "");
        if (kvMount == null || kvMount.isBlank()) {
            int slash = trimmed.indexOf('/');
            if (slash < 0) {
                throw new SecretStoreException("hashicorp.vault.bs.path must be '<mount>/<secret>', got '" + path + "'", null);
            }
            this.mount = trimmed.substring(0, slash);
            this.secretPath = trimmed.substring(slash + 1);
        } else {
            this.mount = kvMount.replaceAll("^/+|/+$", "");
            this.secretPath = trimmed.startsWith(this.mount + "/") ? trimmed.substring(this.mount.length() + 1) : trimmed;
        }
        this.backend = kvVersion == 1 ? KeyValueBackend.KV_1 : KeyValueBackend.KV_2;

        if (vaultUri.startsWith("http://")) {
            log.warn("Vault URI is plain HTTP: the AppRole secret-id and Vault token travel unencrypted. Use https://");
        }
        this.endpoint = VaultEndpoint.from(URI.create(vaultUri));
        this.requestFactory = ClientHttpRequestFactoryFactory.create(new ClientOptions(), SslConfiguration.unconfigured());
        this.restOperations = VaultClients.createRestTemplate(endpoint, requestFactory);
        this.appRole = AppRoleAuthenticationOptions.builder()
                .roleId(RoleId.provided(roleId))
                .secretId(SecretId.provided(secretId))
                .build();

        this.scheduler = new ThreadPoolTaskScheduler();
        this.scheduler.setPoolSize(1);
        this.scheduler.setThreadNamePrefix("vault-session-");
        this.scheduler.setDaemon(true);
        this.scheduler.initialize();

        // Log in now, so a wrong role-id, secret-id or URI stops start-up instead of the first request.
        connect();
    }

    // ------------------------------------------------------------------
    // Session
    // ------------------------------------------------------------------

    private synchronized void connect() {
        try {
            LifecycleAwareSessionManager previous = this.sessionManager;
            LifecycleAwareSessionManager manager = new LifecycleAwareSessionManager(
                    new AppRoleAuthentication(appRole, restOperations), scheduler, restOperations);
            manager.getSessionToken();
            VaultTemplate template = new VaultTemplate(endpoint, requestFactory, manager);
            this.kv = template.opsForKeyValue(mount, backend);
            this.sessionManager = manager;
            if (previous != null) {
                try {
                    previous.destroy();
                } catch (Exception e) {
                    log.debug("Closing the previous Vault session failed: {}", e.getMessage());
                }
            }
            log.info("Vault session established (mount={}, kv={})", mount, backend);
        } catch (RuntimeException e) {
            throw new SecretStoreException("Failed to authenticate with Vault: " + e.getMessage(), e);
        }
    }

    // Retries ONCE after logging in again when Vault rejects the token (403: revoked or expired outside our renewal).
    private <T> T withVault(Supplier<T> vaultCall) {
        try {
            return vaultCall.get();
        } catch (RuntimeException e) {
            if (isAuthFailure(e)) {
                log.warn("Vault rejected the token, logging in again and retrying once: {}", e.getMessage());
                connect();
                return vaultCall.get();
            }
            throw e;
        }
    }

    private boolean isAuthFailure(RuntimeException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = String.valueOf(t.getMessage());
            if (message.contains("403") || message.contains("permission denied")
                    || message.contains("invalid token") || message.contains("expired token")) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void destroy() {
        LifecycleAwareSessionManager manager = this.sessionManager;
        if (manager != null) {
            try {
                manager.destroy();
            } catch (Exception e) {
                log.debug("Revoking the Vault token on shutdown failed: {}", e.getMessage());
            }
        }
        scheduler.shutdown();
    }

    // ------------------------------------------------------------------
    // Reads
    // ------------------------------------------------------------------

    @Override
    public byte[] fetchSecret(String keyId) {
        try {
            Map<String, Object> allFields = readAllFields();
            Object rawValue = allFields.get(keyId);
            if (rawValue == null) {
                throw new KeyNotFoundException(keyId);
            }
            KeyEntry entry = parseKeyEntry(rawValue);
            return Base64.getDecoder().decode(entry.secret);
        } catch (KeyNotFoundException knf) {
            throw knf; // genuine "key doesn't exist" — keep as-is, 400
        } catch (Exception e) {
            // anything else (Vault unreachable, malformed data, etc.) is a SERVICE problem, not a client one
            throw new SecretStoreException("Failed to fetch secret for key_id '" + keyId + "': " + e.getMessage(), e);
        }
    }

    @Override
    public String fetchSecretValue(String keyId) {
        try {
            Map<String, Object> allFields = readAllFields();
            Object rawValue = allFields.get(keyId);
            if (rawValue == null) {
                throw new KeyNotFoundException(keyId);
            }
            return rawValue.toString();
        } catch (KeyNotFoundException knf) {
            throw knf; // genuine "key doesn't exist" — keep as-is, 400
        } catch (Exception e) {
            throw new SecretStoreException("Failed to fetch secret for key_id '" + keyId + "': " + e.getMessage(), e);
        }
    }

    private KeyEntry parseKeyEntry(Object rawValue) {
        try {
            if (rawValue instanceof String json) {
                return objectMapper.readValue(json, KeyEntry.class);
            }
            return objectMapper.convertValue(rawValue, KeyEntry.class);
        } catch (Exception e) {
            throw new SecretStoreException("Failed to parse key entry", e);
        }
    }

    @Override
    public String getActiveKeyId() {
        return getActiveKeyId(ACTIVE_RSKEY_POINTER);
    }

    @Override
    public String getPartnerActiveKeyId() {
        return getActiveKeyId(ACTIVE_BSKEY_POINTER);
    }

    private String getActiveKeyId(String pointer) {
        try {
            Map<String, Object> allFields = readAllFields();
            Object active = allFields.get(pointer);
            if (active == null) {
                String message = "No active key_id configured under: " + pointer;
                log.error(message);
                throw new SecretStoreException(message, null);
            }
            return String.valueOf(active);
        } catch (SecretStoreException sse) {
            throw sse;
        } catch (Exception e) {
            log.error("Failed to read active key_id from pointer={}", pointer, e);
            throw new SecretStoreException("Failed to read active key_id from: " + pointer, e);
        }
    }

    // ------------------------------------------------------------------
    // Writes
    // ------------------------------------------------------------------

    @Override
    public void storeSecret(String keyId, byte[] secretValue) {
        try {
            Map<String, Object> allFields = readAllFields();

            KeyEntry entry = new KeyEntry();
            entry.secret = Base64.getEncoder().encodeToString(secretValue);
            entry.status = "active";
            entry.deprecatedOn = null;

            allFields.put(keyId, objectMapper.writeValueAsString(entry));
            writeAllFields(allFields);

            log.info("Secret '{}' stored successfully", keyId);
        } catch (Exception e) {
            throw new SecretStoreException("Failed to store secret for key_id '" + keyId + "': " + e.getMessage(), e);
        }
    }

    @Override
    public void setActiveKeyId(String keyId) {
        try {
            Map<String, Object> allFields = readAllFields();
            allFields.put(ACTIVE_RSKEY_POINTER, keyId);
            writeAllFields(allFields);
            log.info("Active key_id set to '{}'", keyId);
        } catch (Exception e) {
            throw new SecretStoreException("Failed to set active key_id to '" + keyId + "': " + e.getMessage(), e);
        }
    }

    @Override
    public void markDeprecated(String keyId, OffsetDateTime deprecatedOn) {
        try {
            Map<String, Object> allFields = readAllFields();
            Object rawValue = allFields.get(keyId);
            if (rawValue == null) {
                throw new KeyNotFoundException(keyId);
            }
            KeyEntry entry = parseKeyEntry(rawValue);
            entry.status = "deprecated";
            entry.deprecatedOn = deprecatedOn.toString();

            allFields.put(keyId, objectMapper.writeValueAsString(entry));
            writeAllFields(allFields);

            log.info("Key '{}' marked deprecated as of {}", keyId, deprecatedOn);
        } catch (KeyNotFoundException knf) {
            throw knf;
        } catch (Exception e) {
            throw new SecretStoreException("Failed to mark key '" + keyId + "' deprecated: " + e.getMessage(), e);
        }
    }

    @Override
    public List<String> listDeprecatedKeyIds(OffsetDateTime olderThan) {
        try {
            Map<String, Object> allFields = readAllFields();
            List<String> result = new ArrayList<>();

            for (Map.Entry<String, Object> field : allFields.entrySet()) {
                if (field.getKey().equals(ACTIVE_RSKEY_POINTER) || field.getKey().equals(ACTIVE_BSKEY_POINTER)) continue;

                try {
                    KeyEntry entry = parseKeyEntry(field.getValue());
                    if (!"deprecated".equals(entry.status) || entry.deprecatedOn == null) continue;

                    OffsetDateTime deprecatedOn = OffsetDateTime.parse(entry.deprecatedOn);
                    if (deprecatedOn.isBefore(olderThan)) {
                        result.add(field.getKey());
                    }
                } catch (Exception parseError) {
                    log.warn("Skipping malformed key entry '{}' during deprecation scan: {}", field.getKey(), parseError.getMessage());
                }
            }
            return result;
        } catch (Exception e) {
            throw new SecretStoreException("Failed to list deprecated keys: " + e.getMessage(), e);
        }
    }

    @Override
    public void deleteSecret(String keyId) {
        try {
            Map<String, Object> allFields = readAllFields();
            if (allFields.remove(keyId) == null) {
                throw new KeyNotFoundException(keyId);
            }
            writeAllFields(allFields);
            log.info("Secret '{}' deleted successfully", keyId);
        } catch (KeyNotFoundException knf) {
            throw knf;
        } catch (Exception e) {
            throw new SecretStoreException("Failed to delete secret for key_id '" + keyId + "': " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------
    // Vault read/write helpers — every field lives under one KV secret
    // ------------------------------------------------------------------

    private Map<String, Object> readAllFields() {
        return withVault(() -> {
            try {
                VaultResponse response = kv.get(secretPath);
                if (response == null || response.getData() == null) {
                    return new LinkedHashMap<>();
                }
                return new LinkedHashMap<>(response.getData());
            } catch (RuntimeException e) {
                throw new SecretStoreException("Failed to read from Vault path '" + mount + "/" + secretPath + "': " + e.getMessage(), e);
            }
        });
    }

    private void writeAllFields(Map<String, Object> allFields) {
        withVault(() -> {
            try {
                kv.put(secretPath, allFields);
                return null;
            } catch (RuntimeException e) {
                throw new SecretStoreException("Failed to write to Vault path '" + mount + "/" + secretPath + "': " + e.getMessage(), e);
            }
        });
    }

    // Small internal shape for per-key metadata stored as JSON in each field's value
    private static class KeyEntry {
        public String secret;
        public String status;
        public String deprecatedOn;
    }
}

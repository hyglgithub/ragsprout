package dev.pi.ai.auth;

import java.util.List;
import java.util.function.Function;

/**
 * App-owned credential storage, keyed by provider id (port of pi-ai
 * {@code CredentialStore}).
 */
public interface CredentialStore {

    record CredentialInfo(String providerId, String type) {
    }

    Credential read(String providerId);

    List<CredentialInfo> list();

    /**
     * Serialized read-modify-write per provider. Returning {@code null} leaves
     * the current credential unchanged.
     */
    Credential modify(String providerId, Function<Credential, Credential> fn);

    void delete(String providerId);
}

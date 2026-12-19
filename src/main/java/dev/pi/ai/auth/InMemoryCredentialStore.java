package dev.pi.ai.auth;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Default in-memory {@link CredentialStore} (port of pi-ai
 * {@code InMemoryCredentialStore}). Writes per provider are serialized with a
 * lock so refresh and login do not double-mutate the same entry.
 */
public final class InMemoryCredentialStore implements CredentialStore {

    private final Map<String, Credential> credentials = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    @Override
    public Credential read(String providerId) {
        return credentials.get(providerId);
    }

    @Override
    public List<CredentialInfo> list() {
        List<CredentialInfo> result = new ArrayList<>();
        credentials.forEach((providerId, credential) ->
                result.add(new CredentialInfo(providerId, Credential.type(credential))));
        result.sort(Comparator.comparing(CredentialInfo::providerId));
        return result;
    }

    @Override
    public Credential modify(String providerId, Function<Credential, Credential> fn) {
        ReentrantLock lock = locks.computeIfAbsent(providerId, ignored -> new ReentrantLock());
        lock.lock();
        try {
            Credential current = credentials.get(providerId);
            Credential next = fn.apply(current);
            if (next != null) {
                credentials.put(providerId, next);
                return next;
            }
            return current;
        } finally {
            lock.unlock();
            locks.remove(providerId, lock);
        }
    }

    @Override
    public void delete(String providerId) {
        ReentrantLock lock = locks.computeIfAbsent(providerId, ignored -> new ReentrantLock());
        lock.lock();
        try {
            credentials.remove(providerId);
        } finally {
            lock.unlock();
            locks.remove(providerId, lock);
        }
    }
}

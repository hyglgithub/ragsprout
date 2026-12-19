package dev.pi.agent.harness.session.search;

import dev.pi.agent.harness.session.Entry;
import dev.pi.agent.harness.session.SessionStorage;
import dev.pi.agent.harness.session.SessionTypes;
import dev.pi.ai.util.Json;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * In-memory session search over {@link SessionStorage} instances (port of
 * agent/src/search/scanning.ts). It pages through entries oldest-first,
 * projects searchable text from the entry plus its label, and returns
 * timestamped snippets.
 */
public final class ScanningSessionSearch {

    private ScanningSessionSearch() {
    }

    public record Readable(String sessionId, SessionStorage<?> storage) {
        public Readable {
            Objects.requireNonNull(sessionId, "sessionId");
            Objects.requireNonNull(storage, "storage");
        }
    }

    public record Candidate(String entryId, long seq, String type, long timestamp,
            String text, Map<String, Object> fields) {
    }

    public record Hit(String sessionId, String entryId, long timestamp, String snippet) {
    }

    public record Options(Integer limit, List<String> entryTypes, Integer pageSize) {
        public Options() {
            this(null, null, 100);
        }

        public static Options defaults() {
            return new Options();
        }
    }

    /** Enumerates searchable candidates for one readable session storage. */
    public static List<Candidate> scanningEntries(Readable readable, Options options) {
        Options effective = options == null ? Options.defaults() : options;
        int pageSize = effective.pageSize() == null || effective.pageSize() <= 0
                ? 100 : effective.pageSize();
        Set<String> entryTypes = effective.entryTypes() == null
                ? null : Set.copyOf(effective.entryTypes());
        List<Candidate> candidates = new ArrayList<>();
        long afterSeq = 0;
        while (true) {
            List<Entry> entries = readable.storage().findEntries(new SessionTypes.EntryQuery(
                    entryTypes != null && entryTypes.size() == 1 ? entryTypes.iterator().next() : null,
                    null,
                    SessionTypes.EntryOrder.OLDEST_FIRST,
                    pageSize,
                    new SessionTypes.EntryCursor(afterSeq)));
            if (entries.isEmpty()) {
                break;
            }
            for (Entry entry : entries) {
                if (entryTypes != null && !entryTypes.contains(entry.type())) {
                    continue;
                }
                String label = readable.storage().getLabel(entry.id());
                String text = label == null
                        ? Json.write(entry)
                        : Json.write(entry) + " " + label;
                candidates.add(new Candidate(entry.id(), entry.seq(), entry.type(),
                        entry.timestamp(), text, label == null ? null : Map.of("label", label)));
            }
            afterSeq = entries.get(entries.size() - 1).seq();
            if (entries.size() < pageSize) {
                break;
            }
        }
        return candidates;
    }

    /** Searches every readable session and returns up to {@code limit} hits. */
    public static List<Hit> search(List<Readable> readables, String text, Options options) {
        Options effective = options == null ? Options.defaults() : options;
        String query = text == null ? "" : text.trim().toLowerCase();
        if (query.isEmpty() || (effective.limit() != null && effective.limit() <= 0)) {
            return List.of();
        }
        if (effective.entryTypes() != null && effective.entryTypes().isEmpty()) {
            return List.of();
        }
        List<Hit> hits = new ArrayList<>();
        for (Readable readable : readables) {
            for (Candidate candidate : scanningEntries(readable, effective)) {
                if (!candidate.text().toLowerCase().contains(query)) {
                    continue;
                }
                hits.add(new Hit(readable.sessionId(), candidate.entryId(),
                        candidate.timestamp(), candidate.text()));
                if (effective.limit() != null && hits.size() >= effective.limit()) {
                    return List.copyOf(hits);
                }
            }
        }
        return List.copyOf(hits);
    }
}

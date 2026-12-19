package dev.pi.agent.harness;

import dev.pi.ai.Model;
import dev.pi.ai.StreamOptions;
import dev.pi.ai.Usage;
import dev.pi.agent.Agent;
import dev.pi.agent.AgentMessage;
import dev.pi.agent.AgentTool;
import dev.pi.agent.StreamFn;
import dev.pi.agent.CompactionSummaryMessage;
import dev.pi.agent.harness.compaction.Compaction;
import dev.pi.agent.harness.compaction.CompactionError;
import dev.pi.agent.harness.compaction.CompactionLlm;
import dev.pi.agent.harness.session.Entry;
import dev.pi.agent.harness.session.SessionContexts;
import dev.pi.agent.harness.session.SessionTree;
import dev.pi.agent.harness.session.SessionTypes;

import java.util.ArrayList;
import java.util.List;

/**
 * Orchestrating harness over a session tree (port of harness
 * agent-harness.ts).
 *
 * <p>The TS original is mid-rewrite onto a durable session-record
 * architecture and leaves its durable operations unimplemented. This Java
 * port provides a synchronous, single-lane runtime backed by the existing
 * in-memory {@link Agent}. When constructed with a {@link SessionTree}, each
 * prompt also persists the returned transcript entries, so the basic
 * prompt/steer/followUp/compact/abort/resume surface is usable now while the
 * TS record-protocol migration remains open.</p>
 */
public final class AgentHarness {

    /** Mirrors the TS HarnessClosed error. */
    public static final class HarnessClosed extends RuntimeException {
        public HarnessClosed() {
            super("AgentHarness was closed while the operation was active");
        }
    }

    /** Mirrors the TS NoActiveRun error. */
    public static final class NoActiveRun extends RuntimeException {
        public NoActiveRun() {
            super("AgentHarness has no active run");
        }
    }

    /** Mirrors the TS NoActiveOperation error. */
    public static final class NoActiveOperation extends RuntimeException {
        public NoActiveOperation() {
            super("AgentHarness has no active operation");
        }
    }

    /** Mirrors the TS NothingToCompact error. */
    public static final class NothingToCompact extends RuntimeException {
        public NothingToCompact() {
            super("AgentHarness has no conversation to compact");
        }
    }

    /** Compaction defaults (port of AgentHarnessOptions defaults). */
    public record CompactionSettings(boolean enabled, long reserveTokens, long keepRecentTokens) {

        public static CompactionSettings defaults() {
            return new CompactionSettings(true, 16_384, 20_000);
        }
    }

    public enum QueueMode { ALL, ONE_AT_A_TIME }

    private final SessionTree session;
    private final Agent agent;
    private final List<Usage> recordedUsage = new ArrayList<>();

    private Model model;
    private StreamOptions.ThinkingLevel thinkingLevel = StreamOptions.ThinkingLevel.OFF;
    private List<String> activeToolNames = new ArrayList<>();
    private final List<AgentTool> tools = new ArrayList<>();
    private final List<Skill> skills = new ArrayList<>();
    private final List<PromptTemplate> promptTemplates = new ArrayList<>();
    private CompactionSettings compactionSettings = CompactionSettings.defaults();
    private QueueMode steeringMode = QueueMode.ONE_AT_A_TIME;
    private QueueMode followUpMode = QueueMode.ONE_AT_A_TIME;
    private boolean closed;

    public AgentHarness(Model model, List<AgentTool> tools) {
        this(null, model, tools, "", null);
    }

    public AgentHarness(Model model, List<AgentTool> tools, String systemPrompt, StreamFn streamFn) {
        this(null, model, tools, systemPrompt, streamFn);
    }

    public AgentHarness(SessionTree session, Model model, List<AgentTool> tools, String systemPrompt) {
        this(session, model, tools, systemPrompt, null);
    }

    public AgentHarness(SessionTree session, Model model, List<AgentTool> tools, String systemPrompt,
            StreamFn streamFn) {
        this.session = session;
        this.model = model;
        this.tools.addAll(tools);
        tools.forEach(tool -> activeToolNames.add(tool.name()));
        this.agent = streamFn == null
                ? new Agent(systemPrompt == null ? "" : systemPrompt, model)
                : new Agent(systemPrompt == null ? "" : systemPrompt, model, streamFn);
        this.agent.setThinkingLevel(thinkingLevel);
        this.agent.setCompactionSettings(toCompactionSettings(compactionSettings));
        this.agent.tools().addAll(tools);
        rebuildFromSession();
    }

    private void ensureOpen() {
        if (closed) {
            throw new HarnessClosed();
        }
    }

    private void rebuildFromSession() {
        if (session == null || session.getLeafId() == null) {
            return;
        }
        List<Entry> entries = session.findEntriesOnBranch(new SessionTypes.EntryQuery(
                null, null, SessionTypes.EntryOrder.OLDEST_FIRST, null, null), session.getLeafId());
        SessionContexts.SessionContext context = SessionContexts.buildSessionContext(entries,
                new SessionContexts.SessionContextBuildOptions());
        agent.messages().clear();
        agent.messages().addAll(context.messages());
    }

    private void persist(List<AgentMessage> messages) {
        if (session == null) {
            return;
        }
        for (AgentMessage message : messages) {
            session.appendMessage(message);
        }
    }

    private static Compaction.CompactionSettings toCompactionSettings(CompactionSettings settings) {
        return new Compaction.CompactionSettings(settings.enabled(), settings.reserveTokens(),
                settings.keepRecentTokens());
    }

    // ------------------------------------------------------------- config

    public Model getModel() {
        return model;
    }

    public void setModel(Model model) {
        this.model = model;
        agent.setModel(model);
    }

    public StreamOptions.ThinkingLevel getThinkingLevel() {
        return thinkingLevel;
    }

    public void setThinkingLevel(StreamOptions.ThinkingLevel thinkingLevel) {
        this.thinkingLevel = thinkingLevel;
        agent.setThinkingLevel(thinkingLevel);
    }

    public List<String> getActiveTools() {
        return List.copyOf(activeToolNames);
    }

    public void setActiveTools(List<String> names) {
        this.activeToolNames = new ArrayList<>(names);
    }

    public List<AgentTool> getTools() {
        return List.copyOf(tools);
    }

    public void setTools(List<AgentTool> tools, List<String> activeNames) {
        this.tools.clear();
        this.tools.addAll(tools);
        this.activeToolNames = new ArrayList<>(activeNames != null ? activeNames
                : tools.stream().map(AgentTool::name).toList());
        agent.tools().clear();
        agent.tools().addAll(tools);
    }

    public List<Skill> getSkills() {
        return List.copyOf(skills);
    }

    public void setSkills(List<Skill> skills) {
        this.skills.clear();
        this.skills.addAll(skills);
    }

    public List<PromptTemplate> getPromptTemplates() {
        return List.copyOf(promptTemplates);
    }

    public void setPromptTemplates(List<PromptTemplate> templates) {
        this.promptTemplates.clear();
        this.promptTemplates.addAll(templates);
    }

    public CompactionSettings getCompactionSettings() {
        return compactionSettings;
    }

    public void setCompactionSettings(CompactionSettings settings) {
        this.compactionSettings = settings;
        agent.setCompactionSettings(toCompactionSettings(settings));
    }

    public QueueMode getSteeringMode() {
        return steeringMode;
    }

    public void setSteeringMode(QueueMode mode) {
        this.steeringMode = mode;
    }

    public QueueMode getFollowUpMode() {
        return followUpMode;
    }

    public void setFollowUpMode(QueueMode mode) {
        this.followUpMode = mode;
    }

    public SessionTree session() {
        return session;
    }

    public void close() {
        this.closed = true;
    }

    // -------------------------------------------------- durable operations

    /** Runs one prompt and, when a session is attached, appends the resulting entries. */
    public List<AgentMessage> prompt(String text) {
        ensureOpen();
        List<AgentMessage> messages = agent.prompt(text, null);
        persist(messages);
        return messages;
    }

    /** Queues a steering message into the active run. */
    public void steer(String text) {
        ensureOpen();
        if (!agent.isStreaming()) {
            throw new NoActiveRun();
        }
        agent.steer(text);
    }

    /** Queues a follow-up message into the active run. */
    public void followUp(String text) {
        ensureOpen();
        if (!agent.isStreaming()) {
            throw new NoActiveRun();
        }
        agent.followUp(text);
    }

    /** Aborts the active run. */
    public void abort() {
        ensureOpen();
        if (!agent.isStreaming()) {
            throw new NoActiveOperation();
        }
        agent.abort();
    }

    /** Rebuilds the agent transcript from the attached session. */
    public List<AgentMessage> resume() {
        ensureOpen();
        rebuildFromSession();
        return List.copyOf(agent.messages());
    }

    /** Compacts the current transcript into one summary and returns it. */
    public CompactionSummaryMessage compact() {
        return compact(null);
    }

    /** Compacts the current transcript with optional additional focus instructions. */
    public CompactionSummaryMessage compact(String customInstructions) {
        ensureOpen();
        List<AgentMessage> messages = agent.messages();
        if (messages.isEmpty()) {
            throw new NothingToCompact();
        }
        Result<CompactionLlm.SummaryText, CompactionError> result = CompactionLlm.generateSummaryWithUsage(
                messages, model, compactionSettings.reserveTokens(), null, customInstructions, null,
                thinkingLevel);
        if (result instanceof Result.Err<CompactionLlm.SummaryText, CompactionError> error) {
            throw new RuntimeException("Compaction failed: " + error.error().getMessage());
        }
        CompactionLlm.SummaryText value = ((Result.Ok<CompactionLlm.SummaryText, CompactionError>) result).value();
        long tokensBefore = Compaction.estimateContextTokens(messages).tokens();
        CompactionSummaryMessage summary = new CompactionSummaryMessage(value.text(), tokensBefore,
                System.currentTimeMillis());
        agent.messages().clear();
        agent.messages().add(summary);
        if (session != null) {
            session.appendMessage(summary);
        }
        return summary;
    }

    /** Records a usage block in this harness instance. */
    public List<Usage> recordUsage(Usage usage) {
        ensureOpen();
        recordedUsage.add(usage);
        return List.copyOf(recordedUsage);
    }
}
package org.codezaiku.chat;
import org.codezaiku.exec.Programs;

import org.codezaiku.exec.Descent;
import org.codezaiku.exec.GitDirGuard;
import org.codezaiku.exec.GitOutside;
import org.codezaiku.exec.HostFleet;
import org.codezaiku.exec.JobGroup;
import org.codezaiku.exec.RemoteOutside;
import org.codezaiku.exec.RemoteTarget;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.exec.ProgramOutput;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.redact.Redactor;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import org.codezaiku.drive.Ceiling;
import org.codezaiku.drive.DriveClient;
import org.codezaiku.drive.Auto;
import org.codezaiku.drive.ModelRoles;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.drive.Spend;
import org.codezaiku.library.Library;
import org.codezaiku.tools.OutputStore;
import org.codezaiku.tools.ReadOutputTool;
import org.codezaiku.tools.ShellTool;
import org.codezaiku.library.LibraryIndex;
import org.codezaiku.loop.FamiliarLoop;
import org.codezaiku.lsp.LspClient;
import org.codezaiku.shape.ProjectFacts;
import org.codezaiku.tools.ToolRegistry;
import org.codezaiku.tools.GivenAddresses;
import org.codezaiku.tools.Outbound;
import org.codezaiku.tools.PathScope;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.codezaiku.Config;
import org.codezaiku.AtEnd;
import org.codezaiku.FamiliarMain;
import org.codezaiku.ModelServer;
import org.codezaiku.analyze.AnalysisAwareness;
import org.codezaiku.analyze.AnalysisSearch;
import org.codezaiku.analyze.AnalyzeCli;
import org.codezaiku.tools.AnalyzeRepoTool;
import org.codezaiku.tools.ImpactOfTool;
import org.codezaiku.tools.QueryRepoMapTool;
import org.codezaiku.ResearchZoshoInstall;
import org.codezaiku.AutoUpdate;
import org.codezaiku.InstallCount;
import org.codezaiku.Notice;
import org.codezaiku.SelfUpdate;
import org.codezaiku.mcp.McpClient;
import org.codezaiku.research.LibraryBridge;
import org.codezaiku.research.LibraryRegistry;
import org.codezaiku.skills.Skill;
import org.codezaiku.skills.SkillRegistry;
import org.codezaiku.subagent.SubagentMessageTool;
import org.codezaiku.subagent.SubagentRunner;
import org.codezaiku.subagent.SubagentTool;
import org.codezaiku.subagent.WorktreePool;
import org.codezaiku.tools.ContactSheetTool;
import org.codezaiku.tools.DelegateTool;
import org.codezaiku.tools.FleetStatusTool;
import org.codezaiku.tools.LedgerTool;
import org.codezaiku.tools.ManageTaskTool;
import org.codezaiku.tools.McpBridgeTool;
import org.codezaiku.tools.ReadDocumentTool;
import org.codezaiku.tools.ReadImageTool;
import org.codezaiku.tools.RememberTool;
import org.codezaiku.tools.RemoteBackgroundTool;
import org.codezaiku.tools.RemoteReadImageTool;
import org.codezaiku.tools.RunBackgroundTool;
import org.codezaiku.tools.RzTools;
import org.codezaiku.tools.ScheduleTool;
import org.codezaiku.tools.Tool;
import org.codezaiku.tools.UiCritiqueTool;
import org.codezaiku.tools.UiInspectTool;
import org.codezaiku.tools.UpdateStepsTool;
import org.codezaiku.tools.VisionAttachments;
import org.codezaiku.tools.WebFetchTool;
import org.codezaiku.tools.WebSearchTool;
import org.codezaiku.verify.ProjectTests;
import org.researchzosho.client.LibraryException;
import org.slf4j.LoggerFactory;
/**
 * Talk to CodeZaiku directly — no host, no editor, no browser.
 *
 * <h2>What was actually missing</h2>
 *
 * Not a UI. <b>A session.</b> Every existing surface is one-shot: the ACP server builds a brand-new
 * {@link FamiliarLoop} for every prompt with that prompt as the entire goal, so turn two starts from
 * zero. Files persist because the workspace does; the conversation never existed. That is why this
 * class is mostly {@link ChatSession} and only a little readline.
 *
 * <h2>Each turn is a fresh loop</h2>
 *
 * A turn is {@code session.restate() + what you typed}, handed to a NEW loop. The conversation is
 * not appended to and re-sent. See {@link ChatSession} for the measurements behind that; the short
 * version is that growing transcripts make models measurably less reliable, and our own preamble is
 * expensive enough that a transcript on top of it pushes a small drive over its window.
 *
 * <h2>Deliberately not here yet</h2>
 *
 * <ul>
 *   <li><b>No token streaming.</b> {@code DriveClient} sets {@code stream:false} everywhere. Tool
 *       activity is narrated live, which is what a person actually watches; prose appears when the
 *       turn ends.</li>
 *   <li><b>No intent routing.</b> {@code chat} means <i>coding, in this directory</i>. It will not
 *       decide that "my database is down" belongs to the ops surface — that is a guess a small model
 *       makes badly, and getting it wrong means coding-surface behaviour on a live stack without the
 *       ops guard stack. For ops you type {@code fix}.</li>
 * </ul>
 */
public final class ChatRepl {

    private final Path root;
    private volatile String driveUrl;
    private volatile String model;
    private DriveClient drive;
    /** The saved model the session runs on, when it was chosen by one; its effort and prices apply. */
    private volatile SavedModels.Entry entry;
    /** Effective reasoning effort for this session (blank/null uses the server/config default). */
    private volatile String sessionEffort;
    /** Session-level toggle for chat web_search/web_fetch (null follows config/auto). */
    private volatile Boolean webOverride;
    /** Flag set by switch_model to hand off cleanly to the new model within the current turn. */
    private final AtomicBoolean handoffRequested = new AtomicBoolean();
    /** Mid-turn handoffs already performed in the currently executing user turn. */
    private volatile int activeTurnHandoffs;
    /** Optional version counter bumped when saved models change during chat (so WebChat refreshes pickers). */
    private final AtomicInteger modelsRevision = new AtomicInteger();
    /** Unified model controller shared by chat tools and /model / /effort slash commands. */
    private final ChatModelControl modelControl;
    /** Subagent runner (explore, research, isolated git worktree workers, and specialist skills). */
    private final SubagentRunner subagents = new SubagentRunner();
    /** Live progress checklist updated by {@code update_steps} for CLI and Web UI rendering. */
    private final LiveSteps liveSteps = new LiveSteps();
    /** Environment-aware autonomous wakeup policy for timers and background job completions. */
    private final WakeupPolicy wakeupPolicy = new WakeupPolicy();
    /** Pending reactive wakeup events delivered while the session is active or idle. */
    private final BlockingQueue<ChatTasks.WakeEvent> wakeups = new LinkedBlockingQueue<>();
    /** Per-session media gallery for user uploads and inline tool visual previews. */
    private final SessionMedia media = new SessionMedia();
    /** User-attached images queued for the next turn via Web UI upload or CLI {@code /image}. */
    private final List<VisionAttachments.Attachment> pendingUserImages = new CopyOnWriteArrayList<>();
    /** Optional specialist skill pinned into this chat session via {@code /skill <name>}. */
    private volatile String activeSkill;
    /** Persistent wire-level conversation state carried across turns and saved to {@code .messages.jsonl}. */
    private volatile FamiliarLoop.Carried conversationState;
    /** Extra local directories explicitly added via {@code --add-dir} or {@code /add-dir}. */
    private final List<Path> extraDirs = new CopyOnWriteArrayList<>();
    /** Optional per-session spending limit ({@code --max-usd} or {@code /budget}); off by default. */
    private volatile Ceiling budget;
    /** Per-session scratch store for oversized tool outputs inspectable via {@code read_output}. */
    private OutputStore outputStore;
    /** {@code {mtimeMillis, size}} of project files read in this session, for external drift detection. */
    private final Map<Path, long[]> readStamps = new ConcurrentHashMap<>();
    private volatile int lastContextWindow = 0;
    private volatile int lastPromptTokens = 0;
    /** Concise notice queued by {@code /undo} to prepend into the next user turn without breaking message alternation. */
    private volatile String pendingUndoNote;
    /** The tokens since the session started, or since the last /model: what the ledger gets at the switch or the end. */
    private final long[] chatUsage = new long[4];
    /** Tokens already settled across earlier /model switches in this session, so WebChat reports per-session totals. */
    private long settledPromptTokens;
    private long settledCompletionTokens;
    /** Session-only opt-in removing the OS sandbox and project-root file confinement. */
    private volatile boolean fullAccess;
    /** Policy gates: network-bound web chats disable full-access and remote hosts unless explicitly opted in. */
    private volatile boolean allowFullAccess = true;
    private volatile boolean allowRemote = true;
    /** Remote hosts queued before {@link #run()} (from {@code --remote} or {@code /switch}). */
    private final List<String> initialRemotes = new ArrayList<>();
    private volatile String initialActiveRemote;
    /** Snapshot of attached remotes captured on {@code /switch} before {@code run()}'s finally clears them. */
    private volatile List<String> switchRemotes = List.of();
    private volatile String switchActiveRemote;
    /** Startup warnings collected in {@link #run()} before {@code io} is opened. */
    private final List<String> startupNotices = new ArrayList<>();

    /** The saved model this session starts on (codezaiku chat --model <name>). */
    public ChatRepl entry(SavedModels.Entry e) {
        this.entry = e;
        if (e != null && e.effort() != null && !e.effort().isBlank()) this.sessionEffort = e.effort();
        return this;
    }

    /** Start with session full-access mode enabled (honoured only when {@link #allowFullAccess} permits it). */
    public ChatRepl fullAccess(boolean on) { this.fullAccess = on; return this; }

    /** Pin a specialist skill (e.g. {@code ui-designer}) for this chat session. */
    public ChatRepl skill(String name) {
        if (name == null || name.isBlank()) this.activeSkill = null;
        else this.activeSkill = Skill.normalizeName(name);
        return this;
    }

    /** The session's subagent runner (for WebChat inspection and merge/discard actions). */
    public SubagentRunner subagents() { return subagents; }

    /** Live progress checklist for WebChat and tests. */
    public LiveSteps liveSteps() { return liveSteps; }

    /** Background task &amp; schedule registry (null before {@link #run()} initializes it). */
    public ChatTasks tasks() { return tasks; }

    /** Reactive wakeup policy governing autonomous task/timer turns. */
    public WakeupPolicy wakeupPolicy() { return wakeupPolicy; }

    /** Per-session media gallery for WebChat inline previews and uploads. */
    public SessionMedia media() { return media; }

    /** Queue a user-uploaded or CLI-attached image for the next turn and emit a WebChat preview card. */
    public SessionMedia.Item queueUserImage(String label, String mediaType, byte[] bytes) {
        SessionMedia.Item item = media.put(label, mediaType, bytes);
        if (item == null) return null;
        if (pendingUserImages.size() >= VisionAttachments.MAX_PER_TURN) {
            pendingUserImages.remove(0);
        }
        pendingUserImages.add(new VisionAttachments.Attachment(item.label(), item.mediaType(), item.bytes()));
        ChatIo targetIo = ioRef != null ? ioRef : givenIo;
        if (targetIo instanceof WebIo wio) {
            wio.media(item.token(), item.label());
        }
        return item;
    }

    /** The currently active specialist skill name, or null. */
    public String activeSkill() { return activeSkill; }

    /** Whether {@code /full-access} is permitted in this session (false by default on network-bound web chats). */
    public ChatRepl allowFullAccess(boolean allow) { this.allowFullAccess = allow; return this; }

    /** Whether {@code /remote} is permitted in this session (false by default on network-bound web chats). */
    public ChatRepl allowRemote(boolean allow) { this.allowRemote = allow; return this; }

    /** Queue a remote host spec to attach when the session starts (from {@code --remote} or {@code /switch}). */
    public ChatRepl addRemote(String hostSpec) {
        if (hostSpec != null && !hostSpec.isBlank()) initialRemotes.add(hostSpec.strip());
        return this;
    }

    /** Preferred initial active remote host when multiple remotes are queued (e.g. across {@code /switch}). */
    public ChatRepl activeRemote(String hostSpec) {
        this.initialActiveRemote = hostSpec == null || hostSpec.isBlank() ? null : hostSpec.strip();
        return this;
    }

    /** Optional per-session spending limit ({@code --max-usd}); 0 leaves it off. */
    public ChatRepl budget(double maxUsd) {
        if (maxUsd == 0) { this.budget = null; return this; }
        if (!Double.isFinite(maxUsd) || maxUsd < 0) {
            throw new IllegalArgumentException("--max-usd must be a positive number");
        }
        this.budget = new Ceiling(maxUsd);
        return this;
    }

    /** Carry an existing spending ceiling (with cumulative spend intact) across {@code /switch}. */
    public ChatRepl budget(Ceiling ceiling) { this.budget = ceiling; return this; }

    /** Explicitly allow an extra local directory outside the project root ({@code --add-dir}). */
    public ChatRepl addDir(Path dir) {
        if (dir == null) return this;
        if (!allowFullAccess) {
            throw new IllegalArgumentException(
                    "adding directories outside the project is disabled on a network-bound web chat; restart with --allow-full-access to permit it");
        }
        Path resolved = resolveExistingDir(dir);
        if (resolved == null) throw new IllegalArgumentException("not a directory: " + dir);
        String refusal = addDirRefusal(resolved);
        if (refusal != null) throw new IllegalArgumentException(refusal);
        if (!resolved.equals(root) && !extraDirs.contains(resolved)) extraDirs.add(resolved);
        return this;
    }

    /** For tests: supply a pre-populated scratch output store. */
    ChatRepl outputStore(OutputStore store) { this.outputStore = store; return this; }

    public String currentDriveUrl() { return driveUrl; }
    public String currentModel() { return model; }
    public String currentModelName() {
        SavedModels.Entry e = entry;
        return e == null || e.name() == null || e.name().isBlank() ? model : e.name();
    }
    public SavedModels.Entry currentEntry() { return entry; }
    public String currentEffort() { return sessionEffort == null ? "" : sessionEffort; }
    public boolean showThinking() { return showThinking; }
    public int modelsRevision() { return modelsRevision.get(); }
    ChatModelControl modelControl() { return modelControl; }
    public ChatConsent.Mode currentMode() { return consent.mode(); }

    /** Whether any dedicated web search backend (Serper, SerpApi, Brave, or SearXNG) is configured. */
    public static boolean webSearchConfigured() {
        return !blank(Config.get(WebSearchTool.SERPER_KEY))
                || !blank(Config.get(WebSearchTool.SERPAPI_KEY))
                || !blank(Config.get("CODEZAIKU_BRAVE_KEY"))
                || !blank(Config.get("CODEZAIKU_SEARXNG"));
    }

    /**
     * Whether chat registers {@code web_search} and {@code web_fetch} for this session.
     *
     * <p>Honours {@code /web on|off} first, then explicit {@code CODEZAIKU_CHAT_WEB} ({@code on}/{@code off}),
     * defaults off for private projects ({@code .codezaiku/private}) so queries never leak out unintentionally,
     * and otherwise enables web tools automatically whenever any search backend or the built-in keyless
     * fallback (Wikipedia + Crossref + OpenAlex) is on.
     */
    public boolean webEnabled() {
        Boolean ov = webOverride;
        if (ov != null) return ov;
        String explicit = Config.get("CODEZAIKU_CHAT_WEB");
        if (explicit != null && !explicit.isBlank()) {
            String low = explicit.strip().toLowerCase(Locale.ROOT);
            if (!low.equals("auto") && !low.equals("default")) {
                return Config.isOn("CODEZAIKU_CHAT_WEB", false);
            }
        }
        if (Auto.isPrivate(root)) return false;
        return webSearchConfigured() || WebSearchTool.fallbackOn();
    }

    /** One-line description of chat web search/fetch status and configured backend order. */
    public String webBackendSummary() {
        if (!webEnabled()) {
            if (Boolean.FALSE.equals(webOverride)) return "off (/web off)";
            String explicit = Config.get("CODEZAIKU_CHAT_WEB");
            if (explicit != null && !explicit.isBlank()) {
                String low = explicit.strip().toLowerCase(Locale.ROOT);
                if (!low.equals("auto") && !low.equals("default")) {
                    return "off (chat.web = " + explicit.strip() + ")";
                }
            }
            if (Auto.isPrivate(root)) return "off (project is private; /web on to enable)";
            return "off (no search backend and fallback off)";
        }
        List<String> chain = new ArrayList<>();
        if (!blank(Config.get(WebSearchTool.SERPER_KEY))) chain.add("Serper");
        if (!blank(Config.get(WebSearchTool.SERPAPI_KEY))) chain.add("SerpApi");
        if (!blank(Config.get("CODEZAIKU_BRAVE_KEY"))) chain.add("Brave");
        String searx = Config.get("CODEZAIKU_SEARXNG");
        if (!blank(searx)) chain.add("SearXNG @ " + searx.strip());
        if (WebSearchTool.fallbackOn()) chain.add("built-in fallback");
        String detail = chain.isEmpty() ? "web_fetch + SearXNG default" : String.join(" -> ", chain);
        if (!blank(Config.get("CODEZAIKU_FIRECRAWL_KEY"))) detail += " + Firecrawl";
        return "on (" + detail + ")";
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }
    public Ceiling budget() { return budget; }
    public int lastPromptTokens() { return lastPromptTokens; }
    public int lastContextWindow() { return lastContextWindow; }
    public List<Path> extraDirs() { return List.copyOf(extraDirs); }
    public boolean isFullAccess() { return fullAccess; }
    public List<String> attachedRemotes() { return RemoteOutside.attached(root); }
    public String activeRemote() { return RemoteOutside.active(root); }
    public List<String> switchRemotes() { return switchRemotes; }
    public String switchActiveRemote() { return switchActiveRemote; }

    public boolean streamingEnabled() {
        String v = Config.get("CODEZAIKU_STREAM", "").strip();
        return !v.equalsIgnoreCase("off") && !v.equalsIgnoreCase("false") && !v.equals("0");
    }

    /** Cumulative {@code {prompt, completion}} tokens for this session alone (safe across concurrent web chats). */
    public synchronized long[] sessionTokens() {
        return new long[]{settledPromptTokens + chatUsage[0], settledCompletionTokens + chatUsage[3]};
    }

    private static final Set<String> FORBIDDEN_ADD_DIRS = Set.of(
            "/etc", "/usr", "/var", "/proc", "/sys", "/private/etc", "/private/var");

    private Path resolveDirArg(String raw) {
        String s = raw.replace('\\', '/').strip();
        if (s.equals("~") || s.startsWith("~/")) {
            Path home = Path.of(System.getProperty("user.home", "")).toAbsolutePath().normalize();
            return s.equals("~") ? home : home.resolve(s.substring(2)).normalize();
        }
        return Path.of(raw);
    }

    private Path resolveExistingDir(Path dir) {
        Path abs = dir.isAbsolute() ? dir.normalize() : root.resolve(dir).normalize();
        return Files.isDirectory(abs) ? abs : null;
    }

    /** Rejects overly broad or sensitive roots for {@code /add-dir} so it cannot act as an unconfirmed full-access bypass. */
    private String addDirRefusal(Path dir) {
        if (fullAccess) return null;
        Path real;
        try { real = dir.toRealPath(); } catch (IOException e) { real = dir; }
        Path userHome = Path.of(System.getProperty("user.home", "")).toAbsolutePath().normalize();
        Path cfgHome = Config.home().toAbsolutePath().normalize();
        for (Path p : List.of(dir, real)) {
            if (p.getParent() == null) {
                return "refused: cannot add a filesystem root (" + dir + ") — choose a specific directory, or enable /full-access on";
            }
            if (p.equals(userHome) || ChatConsent.isSensitiveScanRoot(p.toString())) {
                return "refused: cannot add " + dir + " (broad home or system root) — choose a narrower directory, or enable /full-access on";
            }
            if (p.equals(cfgHome) || p.startsWith(cfgHome) || ChatConsent.isSensitivePath(p.resolve("config").toString())) {
                return "refused: cannot add configuration directory " + dir;
            }
            String norm = p.toString().replace('\\', '/');
            while (norm.length() > 1 && norm.endsWith("/")) norm = norm.substring(0, norm.length() - 1);
            String low = norm.toLowerCase(Locale.ROOT);
            if (FORBIDDEN_ADD_DIRS.contains(low) || low.startsWith("/proc/") || low.startsWith("/sys/")) {
                return "refused: cannot add system directory " + dir + " — choose a specific project directory, or enable /full-access on";
            }
            if (ChatConsent.isSensitivePath(p.toString())) {
                return "refused: cannot add sensitive directory " + dir + " — enable /full-access on if you intentionally need it";
            }
        }
        return null;
    }

    /**
     * The tokens so far, through a router who served them, and how many answers came without counts, on the ledger against the model
     * that answered them (where a saved model's monthly cap reads them), and the count begins again.
     */
    /** A turn is running and not yet written into the session: whichever writes it, the turn's end or the program's, takes this. */
    private final AtomicBoolean turnOpen = new AtomicBoolean();
    private final Object turnWriting = new Object();
    static final String ENDED_IN_TURN = "(stopped: the chat was ended during this turn)";

    /**
     * The chat's end when the program is ended before the chat gets there (SIGTERM, a second ctrl-C): the turn that was running is
     * written into the transcript as ended, the session is saved as at a turn's end (or, with no turn done, nothing is left, as at an
     * ordinary end), and what it spent goes on the ledger. Until 0.3.21 SIGTERM did none of it.
     */
    private void endedByTheProgram() {
        ChatSession s = session;
        if (s != null) synchronized (turnWriting) {   // the turn's own end may be writing it at this moment
            if (turnOpen.compareAndSet(true, false)) { s.turnDone(); s.log("agent", ENDED_IN_TURN); }   // as a stopped turn is written
            if (s.turns() > 0) {
                FamiliarLoop.Carried cs = conversationState;
                if (cs != null) s.saveMessages(cs.history(), cs.checkpoint());
                s.save();
            } else {
                s.discard();
            }
        }
        settleSpend();
    }

    private synchronized void settleSpend() {
        DriveClient.Tally tally = DriveClient.take(chatUsage);
        if (chatUsage[0] + chatUsage[3] == 0 && tally.unreported() == 0) return;
        SavedModels.Entry e = entry != null ? entry : SavedModels.choose(driveUrl, model).entry();
        try { Spend.record("chat", root, e, chatUsage.clone(), e.cost(chatUsage), 0, null, null, e.model(), null, tally.servedBy(), tally.unreported()); } catch (IOException ex) { /* the ledger is a convenience, never a reason to stop */ }
        settledPromptTokens += chatUsage[0];
        settledCompletionTokens += chatUsage[3];
        Arrays.fill(chatUsage, 0);
    }
    private final int maxTurns;

    private final ChatConsent consent;
    private final ChatLogs logs = new ChatLogs();
    private ChatJournal journal;
    private ChatTasks tasks;
    private ChatMemory memory;
    private List<McpClient> mcpClients = List.of();
    private LibraryRegistry libraryRegistry = new LibraryRegistry();

    /** /diff and /commit are git features and honestly say so; /undo no longer is. */
    private boolean gitRepo() {
        return Descent.isFolderIn(root, root.resolve(".git"));   // by descent, no link followed out of the project
    }
    /**
     * Show the model's reasoning as it streams. OFF by default — the operator's words on seeing it: "why
     * is it still talking to itself." The thinking is diagnostic (it found two conversation-design
     * bugs) but it is the inner voice, and the default view is the conversation.
     * {@code CODEZAIKU_STREAM=all} starts it on; {@code /thinking on|off} changes it mid-session.
     */
    private volatile boolean showThinking =
            List.of("all", "think", "thinking")
                    .contains(Config.get("CODEZAIKU_STREAM", "").toLowerCase(Locale.ROOT));
    /** The plan step: off by default; auto = for build-sized asks, on = every turn. */
    enum PlanMode { auto, on, off }
    private volatile PlanMode planMode = PlanMode.off;
    /** A line typed at the stop question that was a command; the main loop takes it before reading the keyboard again. */
    private String queuedLine = null;
    private ChatSession session;
    // /research mode: the REFINE conversation that produces a Research Requirements Document.
    // Non-null = active. `/research go` hands the brief to the daemon; the deep run happens there.
    private ResearchBrief brief;
    // jobs this chat launched, so the prompt can say when one lands
    private final List<String> launched = new ArrayList<>();
    private final Set<String> reported = new HashSet<>();
    // the run() locals a command needs to start a turn itself (orientation on /research <topic>)
    private LspClient lspRef; private Library libraryRef; private LibraryIndex indexRef; private ChatIo ioRef;

    /**
     * Loop steps ONE message may spend while research mode is on: the refine conversation
     * orients with a general search or two and asks — it never researches in depth (that is
     * the daemon's run). The chat's turn budget is otherwise unlimited (the person is the cap),
     * and an uncapped research-mode turn was a full research run per message with no visible
     * end (the operator, 2026-09-03: "I never get out of this").
     */
    static final int RESEARCH_TURN_STEPS = Integer.parseInt(Config.get("CODEZAIKU_RESEARCH_TURN_STEPS", "5"));
    private ChatIo io;
    /** Set when the person abandons a turn at an approval prompt; read by the loop's cancel hook. */
    private final AtomicBoolean abandoned = new AtomicBoolean();
    /** An io given from outside (the web page's); null means the terminal's own. */
    private ChatIo givenIo;
    /**
     * The conversation's job, for what a project file may give ({@link PathScope.Job}): begun with the conversation, holding every file
     * its turns wrote; and the conversation it is for. Each turn's tools are part of it.
     */
    private PathScope.Job conversation;
    private Object conversationOf;

    /** A note carried into the next message once, from {@code /carry}: what to keep in mind, for example where the person just came from. */
    private volatile String carried;
    /** The project {@code /switch} named: the loop ends and whoever runs it starts the chat there, carrying where this one got to. */
    private volatile Path switchTo;

    public ChatRepl(Path root, String driveUrl, String model, ChatConsent.Mode mode, int maxTurns) {
        this(root, driveUrl, model, mode, maxTurns, null);
    }

    /** Talk through this io instead of the terminal: the web page's. */
    public ChatRepl io(ChatIo io) { this.givenIo = io; return this; }

    /** The project this chat works in. */
    public Path projectRoot() { return root; }

    /** The last exchange of the conversation so far, for a page that shows where this chat got to; "" before the first turn. */
    public String lastExchange(int maxChars) { ChatSession s = session; return s == null ? "" : s.lastExchange(maxChars); }

    /** A note for the next message, once: the web page uses it when the person switches here from another project. */
    public void carry(String note) { this.carried = note == null || note.isBlank() ? null : note.strip(); }

    /** The project {@code /switch} named, once the loop has ended; null when it ended for another reason. */
    public Path switchTo() { return switchTo; }

    /** The note a switch carries: where this chat got to, for the next message in the other project. */
    public String switchNote() {
        String was = lastExchange(700);
        return "Switched here from the project " + (root.getFileName() == null ? root : root.getFileName()) + " (" + root + ")" + (was.isBlank() ? ", where nothing had been said yet." : ", where the last exchange was: " + was.replace("\n", " ").strip());
    }

    /** The projects the web chat keeps a list of (CODEZAIKU_WEB_DIR/projects, the home by default): a name there is enough for {@code /switch}. */
    static List<Path> knownProjects() {
        List<Path> out = new ArrayList<>();
        Path f = Path.of(Config.get("CODEZAIKU_WEB_DIR", System.getProperty("user.home") + "/.codezaiku/web")).resolve("projects");
        try { if (Files.isRegularFile(f)) for (String l : Files.readAllLines(f, StandardCharsets.UTF_8)) if (!l.isBlank()) out.add(Path.of(l.strip())); } catch (IOException ignored) { }
        return out;
    }

    /** A project as {@code /switch} names it: a folder, else the name of one on the web chat's list; null when neither. */
    static Path resolveProject(String arg) {
        if (arg == null || arg.isBlank()) return null;
        Path p = Path.of(arg.strip());
        if (Files.isDirectory(p)) return p.toAbsolutePath().normalize();
        for (Path k : knownProjects()) if (k.getFileName() != null && k.getFileName().toString().equalsIgnoreCase(arg.strip()) && Files.isDirectory(k)) return k;
        return null;
    }

    public ChatRepl(Path root, String driveUrl, String model, ChatConsent.Mode mode, int maxTurns,
                    String fromId) {
        this.root = root.toAbsolutePath().normalize();
        this.driveUrl = driveUrl;
        this.model = model;
        this.maxTurns = maxTurns;
        // Consent files live in the harness-owned store, NEVER the repo — a checkout must not be
        // able to arrive pre-trusted (see ChatConsent). The prompter is bound late so it can use
        // the terminal this REPL opens.
        this.consent = new ChatConsent(mode, this::askUser,
                ChatSession.storeDir(this.root).resolve("consent"),
                Path.of(System.getProperty("user.home"), ".codezaiku", "chat", "consent"))
                .strictPrompter(this::askUserStrict)
                .projectRoot(this.root)
                .rulings(r -> { if (session != null) session.decided(r); });   // a ruling rides every later turn in the restate
        this.modelControl = new ChatModelControl(new ChatModelControl.Host() {
            @Override public Path root() { return root; }
            @Override public ChatIo io() { return io; }
            @Override public ChatConsent consent() { return consent; }
            @Override public String driveUrl() { return driveUrl; }
            @Override public String model() { return model; }
            @Override public SavedModels.Entry entry() { return entry; }
            @Override public String effort() { return sessionEffort; }
            @Override public boolean showThinking() { return showThinking; }
            @Override public boolean webEnabled() { return ChatRepl.this.webEnabled(); }
            @Override public String webBackendSummary() { return ChatRepl.this.webBackendSummary(); }
            @Override public boolean allowRemote() { return allowRemote; }
            @Override public boolean allowFullAccess() { return allowFullAccess; }
            @Override public boolean isFullAccess() { return fullAccess; }
            @Override public Ceiling budget() { return budget; }
            @Override public boolean switchModel(String newDriveUrl, String newModel,
                                                 SavedModels.Entry newEntry, String effortOverride) {
                return ChatRepl.this.switchModel(io, newDriveUrl, newModel, newEntry, effortOverride);
            }
            @Override public void setEffort(String eff) {
                sessionEffort = eff == null || eff.isBlank() ? null : eff.strip();
                if (drive != null) drive.effort(sessionEffort);
            }
            @Override public void setShowThinking(boolean on) { showThinking = on; }
            @Override public void setWebEnabled(boolean on) { webOverride = on; }
            @Override public void requestHandoff() { handoffRequested.set(true); }
            @Override public boolean canHandoff() { return activeTurnHandoffs < MAX_TURN_HANDOFFS; }
            @Override public void modelsChanged() { modelsRevision.incrementAndGet(); }
        });
        if (fromId != null) {
            // --from <id>: onboard before the first message, so even turn one knows the history.
            ChatSession.load(this.root, fromId).ifPresent(old ->
                    this.session = ChatSession.onboardFrom(this.root, old));
        }
    }

    /**
     * The interruption. Blocking on the same thread the loop runs on is correct here: the tool has
     * not started, nothing is racing, and the person is looking at the screen. A background prompt
     * would need a queue and a timeout to solve a problem that does not exist in a terminal.
     */
    private ChatConsent.Answer askUser(String what, List<String> preview) {
        io.println("");
        // The change first, the question second. Someone skimming should see WHAT before they see
        // that a decision is wanted — the other order invites a reflex `y`.
        for (String l : preview) io.println("     " + l);
        if (!preview.isEmpty()) io.println("");
        io.println("  ⏸  " + what + "?");
        while (true) {
            String a = io.readLine("     [y]es / [a]lways / all=stop asking / [n]o / n[e]ver / [s]top > ");
            if (a == null) { abandoned.set(true); return ChatConsent.Answer.NO; }   // input ended
            String t = a.strip().toLowerCase(Locale.ROOT);
            // A way OUT. Measured live: with no escape, every subsequent line — including the next
            // thing the person wanted to say, and `/quit` — was eaten as an invalid answer and the
            // prompt asked again forever. A gate you cannot walk away from is a trap, and typing a
            // slash command at it is someone telling you plainly that they have left.
            if (t.equals("s") || t.equals("stop") || t.startsWith("/")) {
                abandoned.set(true);
                io.println("     stopped — the turn is abandoned");
                return ChatConsent.Answer.NO;
            }
            switch (t) {
                // Empty is NOT yes. Measured in the first live conversation: a scripted session ran
                // out of input at a prompt, the blank line was read as consent, and a shell command
                // executed that nobody had approved. A default that says yes turns "I pressed enter"
                // and "the input ended" into approval — which is the one direction this must never
                // fail in. Approval has to be typed.
                case "y", "yes" -> { return ChatConsent.Answer.YES; }
                case "a", "always"  -> { return ChatConsent.Answer.YES_ALWAYS; }
                case "all", "yolo"  -> {
                    io.println("     yolo for the rest of the session — /mode ask brings the questions back");
                    return ChatConsent.Answer.YES_ALL;
                }
                case "n", "no"      -> { return ChatConsent.Answer.NO; }
                case "e", "never"   -> { return ChatConsent.Answer.NO_ALWAYS; }
                case "" -> io.println("     (nothing is assumed — type y, a, n or e)");
                default -> io.println("     y, a, n or e");
            }
        }
    }

    /** Strict confirmation prompt (yes / no / stop only — never offers always/all) for model and download actions. */
    private ChatConsent.Answer askUserStrict(String what, List<String> preview) {
        io.println("");
        for (String l : preview) io.println("     " + l);
        if (!preview.isEmpty()) io.println("");
        io.println("  ⏸  " + what + "?");
        while (true) {
            String a = io.readLine("     [y]es / [n]o / [s]top > ");
            if (a == null) { abandoned.set(true); return ChatConsent.Answer.NO; }
            String t = a.strip().toLowerCase(Locale.ROOT);
            if (t.equals("s") || t.equals("stop") || t.startsWith("/")) {
                abandoned.set(true);
                io.println("     stopped — the turn is abandoned");
                return ChatConsent.Answer.NO;
            }
            switch (t) {
                case "y", "yes" -> { return ChatConsent.Answer.YES; }
                case "n", "no" -> { return ChatConsent.Answer.NO; }
                case "" -> io.println("     (nothing is assumed — type y, n or s)");
                default -> io.println("     y, n or s");
            }
        }
    }

    /** Wire confirmation, live output, secret prompter, and output store onto {@link RemoteOutside}. */
    private void registerRemoteCallbacks() {
        RemoteOutside.asker(root, new RemoteOutside.Asker() {
            @Override public String ask(String host, String key, String what, List<String> preview, boolean mutating) {
                return consent.remoteAct(host, key, what, preview, mutating);
            }
            @Override public void liveOut(String host, String chunk) {
                if (io != null && chunk != null && !chunk.isEmpty()) io.printToolOut("[" + host + "] " + chunk);
            }
        });
        RemoteOutside.secretPrompter(root, prompt -> io == null ? null : io.readSecret(prompt));
        if (outputStore != null) RemoteOutside.outputStore(root, outputStore);
    }

    /** Runs until the person leaves. Returns a process exit code. */
    public int run() throws IOException {
        DriveClient.countInto(chatUsage);
        AtEnd.Task ending = AtEnd.add(this::endedByTheProgram);
        boolean jobBegun = false;
        try {
            // a host the closed network refused a command of this chat is put to the person; a yes lasts until the chat ends
            Sandbox.asker(root, consent::letHostIn);
            // a push or a pull request to open is put to the person, every time; what their own hook said of a push is shown to them
            GitOutside.asker(root, new GitOutside.Asker() {
                @Override public String ask(String key, String what, List<String> preview) { return consent.gitAct(key, what, preview); }
                @Override public void told(String line) { for (String l : line.split("\n")) io.println("     " + l); }
            });
            GitDirGuard.asker(root, consent::gitKeep);         // what a command changes in the repository's own settings is put back; the person may keep it
            startupNotices.clear();
            if (fullAccess && allowFullAccess) {
                Sandbox.fullAccess(root, true);
                consent.fullAccess(true);
            } else {
                fullAccess = false;
            }
            registerRemoteCallbacks();
            if (allowRemote) {
                for (String spec : initialRemotes) {
                    try {
                        RemoteOutside.attach(root, spec);
                    } catch (IllegalArgumentException e) {
                        startupNotices.add("remote '" + spec + "': " + e.getMessage());
                    }
                }
                if (initialActiveRemote != null && RemoteOutside.attached(root).contains(initialActiveRemote)) {
                    RemoteOutside.use(root, initialActiveRemote);
                }
            }
            RulePaths.jobBegins(root);   // the chat is one job: what its commands may reach is settled at its start, again at the next chat's
            jobBegun = true;
            return runChat();
        } finally {
            if (jobBegun) RulePaths.jobEnds(root);   // the chat's group ends here, before the put-back below (JobGroup)
            boolean mine = ending.claim();   // false when the program is ending: its end records the spend
            try {
                String leftRunning = JobGroup.line(JobGroup.lastEnded(root));
                if (io != null && leftRunning != null) io.println(leftRunning);
                Sandbox.asker(root, null); GitOutside.asker(root, null); GitDirGuard.asker(root, null);
                Sandbox.clearFullAccess(root);
                RemoteOutside.asker(root, null);
                RemoteOutside.secretPrompter(root, null);
                RemoteOutside.outputStore(root, null);
                RemoteOutside.clear(root);
                List<String> left = GitDirGuard.ended(root, 0, false);             // only what was put back after the last command, which nobody was asked about
                if (io != null) for (String l : left) io.println(l);
                DriveClient.stopCounting();
                if (mine) settleSpend();
            } finally { ending.over(); }
        }
    }

    private int runChat() throws IOException {
        // Quiet screen, complete file: the console threshold goes to WARN and everything streams to
        // a per-run file under the session store — /logging changes the screen, never the file.
        logs.init(ChatSession.storeDir(root).resolve("logs"));
        if ("info".equalsIgnoreCase(Config.get("CODEZAIKU_CHAT_LOG", ""))) {
            logs.console("info");
        }
        io = givenIo != null ? givenIo : ChatIo.open();
        io.completer(this::complete);
        if (outputStore == null) {
            outputStore = new OutputStore(ChatSession.storeDir(root).resolve("outputs"));
        }
        // The rewind covers the budget: a REAL cap (not the unlimited sentinel) becomes the undo
        // depth, so granting 100 turns means being able to take all 100 back. The undo unit is the
        // USER turn — one journal record per message, first-touch pre-image per path — so /undo 1
        // already rewinds a whole run; the depth matters across a session's many messages.
        // Always at least the default; a HIGHER cap raises it to match — the budget you grant is
        // the rewind you keep, step by step.
        int suggested = maxTurns >= 1_000_000 ? ChatJournal.DEFAULT_DEPTH
                : Math.max(ChatJournal.DEFAULT_DEPTH, maxTurns);
        journal = new ChatJournal(root, ChatSession.storeDir(root), suggested);
        journal.fullAccess(fullAccess);
        RemoteOutside.outputStore(root, outputStore);
        memory = new ChatMemory(ChatSession.storeDir(root));
        tasks = new ChatTasks(ChatSession.storeDir(root).resolve("tasks"), line -> {
            // May arrive while the person is typing; the io picks the safe way to show it.
            if (io != null) io.notifyLine(line);
        }, root);
        tasks.onWake(ev -> {
            wakeups.offer(ev);
            if (io != null) io.signalWakeup();
        });
        liveSteps.listener(steps -> {
            if (io != null && !steps.isEmpty()) io.notifyLine(liveSteps.renderTerminal());
        });
        // MCP servers this chat consumes (CODEZAIKU_MCP_SERVERS: name=command;name2=command2).
        // Started once per session; a broken entry is reported, not fatal.
        mcpClients = McpClient.fromConfig(
                Config.get("CODEZAIKU_MCP_SERVERS"), root,
                line -> { if (io != null) io.println("  ! " + line); });
        libraryRegistry = new LibraryRegistry(mcpClients);
        subagents.sessionContext(new SubagentRunner.SessionContext(libraryRegistry, tasks));
        subagents.onProgress(io::println);
        banner(io);
        for (String notice : startupNotices) io.println("  ! " + notice);
        LspClient lsp = null;
        try (LibraryIndex index = new LibraryIndex(FamiliarMain.libraryIndexDir())) {
            String initialEffort = sessionEffort != null ? sessionEffort : (entry == null ? null : entry.effort());
            sessionEffort = initialEffort == null || initialEffort.isBlank() ? null : initialEffort.strip();
            drive = new DriveClient(driveUrl, model).effort(sessionEffort);
            if (budget != null) {
                try {
                    drive.ceiling(budget, Ceiling.pricesFor(entry, model, driveUrl));
                } catch (Ceiling.Unpriced e) {
                    io.println("  ! " + e.getMessage());
                    io.println("  ! budget turned off for now — set prices or run /budget <amount> after switching models");
                    budget = null;
                }
            }
            if (!isBroadHostRoot(root)) {
                lsp = LspClient.forProject(root, ProjectFacts.language(root));
            }
            var library = new Library();
            lspRef = lsp; libraryRef = library; indexRef = index; ioRef = io;
            while (true) {
                reportLanded(io);
                // Keep '[' and ' / ' out of the main prompt: WebChat.Loop.state() uses them to tell approval questions from idle.
                String activeRemote = RemoteOutside.active(root);
                String safeRemote = activeRemote == null ? null : activeRemote.replace("[", "").replace("]", "");
                String mainPrompt = consent.mode()
                        + (fullAccess ? " · FULL ACCESS" : "")
                        + (safeRemote != null ? " · @" + safeRemote : "")
                        + " > ";
                String line;
                if (queuedLine != null) { line = queuedLine; queuedLine = null; io.println(mainPrompt + line); }
                else {
                    ChatIo.InputOrWake in = io.nextInput(mainPrompt, wakeups);
                    if (in.eof()) break;
                    if (in.wakeup() != null) {
                        handleWakeup(io, lsp, library, index, in.wakeup());
                        continue;
                    }
                    line = in.userLine();
                }
                if (line == null) break;                 // ctrl-D
                line = line.strip();
                if (line.isEmpty()) continue;
                if (line.startsWith("/")) {
                    if (!command(io, line)) break;
                    continue;
                }
                wakeupPolicy.noteUserTurn(currentSessionSpendUsd());
                GivenAddresses.personSaid(line);   // the person's message: an address in it may be opened (a carried note is not theirs to give)
                modelControl.noteUserMessage(line);
                String note = carried;
                if (note != null) { carried = null; line = "[Carried over, for context: " + note + "]\n\n" + line; }   // once, into this message
                turn(io, lsp, library, index, line);   // uses this.drive directly so mid-turn handoff swaps cleanly
            }
        } finally {
            // A session that never completed a turn leaves NOTHING behind — not a state file and
            // not a transcript. The drive being down should not litter the store with files named
            // after a question that was never answered; the operator's very first run did exactly that,
            // and a transcript with no state beside it is a puzzle rather than a record.
            if (lsp != null) lsp.close();
            if (tasks != null) tasks.shutdown();
            for (var mc : mcpClients) mc.close();
            if (outputStore != null) outputStore.clear();
            if (session != null && session.turns() == 0) {
                session.discard();
            } else if (session != null) {
                FamiliarLoop.Carried cs = conversationState;
                if (cs != null) session.saveMessages(cs.history(), cs.checkpoint());
                session.save();
                io.println("");
                io.println("saved  " + session.stateFile());
                io.println("       " + session.transcriptFile() + "  (what was said)");
                if (logs.file() != null) {
                    io.println("       " + logs.file() + "  (the run log — /sessionid next time)");
                }
            }
            io.close();
        }
        return 0;
    }

    /** {@code @path} tokens in a message, expanded to fenced file content. */
    private static final Pattern AT_FILE =
            Pattern.compile("(?<![\\w@])@([\\w./-]+)");
    /** Enough to be useful, small enough not to blow a small drive's window. */
    private static final int AT_FILE_MAX_CHARS = 8000;

    private String expandAtFiles(String text) {
        var m = AT_FILE.matcher(text);
        var b = new StringBuilder();
        while (m.find()) {
            String rel = m.group(1);
            Path f = root.resolve(rel).normalize();
            // Confined to the project — @/etc/passwd is a request the tools would refuse, and the
            // expansion must not be a way around them.
            // read by descent from the project's real path, no link followed out of it, only as much as is attached (Descent): a link a
            // job left at the name leads to nothing of the person's
            if (!f.startsWith(root) || !Descent.isFileIn(root, f)) {
                io.println("  (@" + rel + " not found — sent as plain text)");
                continue;
            }
            String content = Descent.textIn(root, f, 3L * (AT_FILE_MAX_CHARS + 1) + 4);
            if (content == null) {
                io.println("  (@" + rel + " unreadable — sent as plain text)");
                continue;
            }
            if (conversation != null && conversation.asItWas(f)) GivenAddresses.received(content);   // a file as it was before this conversation began
            boolean cut = content.length() > AT_FILE_MAX_CHARS;
            if (cut) content = content.substring(0, AT_FILE_MAX_CHARS);
            Redactor.Result red = Redactor.redact(content, rel);   // masked as a tool's answer is, by the file's kind, before the model sees it
            b.append("[attached ").append(rel).append(cut ? " — first " + AT_FILE_MAX_CHARS + " chars]" : "]")
             .append("\n```\n").append(red.text()).append("\n```").append(red.note()).append("\n\n");
            session.sawFile(rel);
            recordReadStamp(f);
            io.println("  · attached " + rel + (cut ? " (truncated)" : ""));
        }
        return b.toString();
    }

    private static final List<String> SLASH_COMMANDS = List.of(
            "/help", "/status", "/mode", "/model", "/effort", "/web", "/plan", "/full-access", "/remote", "/fleet",
            "/compact", "/budget", "/add-dir", "/wakeup", "/ledger", "/steps", "/image", "/skill", "/agents", "/analyze",
            "/undo", "/diff", "/test", "/commit", "/trust", "/trusted", "/forget",
            "/sessions", "/resume", "/onboard", "/handoff", "/new", "/switch", "/carry",
            "/note", "/unnote", "/remember", "/forget-memory", "/memory", "/librarian",
            "/research", "/setup", "/cost", "/tasks", "/thinking", "/logging",
            "/state", "/sessionid", "/quit");

    private static final Set<String> SKIP_COMPLETE = Set.of(
            ".git", "node_modules", ".venv", "venv", "__pycache__", "build", "target", ".gradle", ".pytest_cache");

    /** Context-aware tab completion for slash commands, {@code /model <saved>}, and {@code @path}. */
    List<String> complete(String beforeCursor, String word) {
        String before = beforeCursor == null ? "" : beforeCursor;
        String w = word == null ? "" : word;
        String trimmed = before.stripLeading();
        if (trimmed.startsWith("/") && !trimmed.contains(" ")) {
            String low = w.toLowerCase(Locale.ROOT);
            List<String> out = new ArrayList<>();
            for (String cmd : SLASH_COMMANDS) {
                if (cmd.startsWith(low)) out.add(cmd);
            }
            return out;
        }
        if (trimmed.startsWith("/model ")) {
            String rest = trimmed.substring("/model ".length());
            String low = w.toLowerCase(Locale.ROOT);
            if (!rest.contains(" ")) {
                List<String> out = new ArrayList<>();
                for (String kw : List.of("auto", "effort", "local", "save", "default")) {
                    if (kw.startsWith(low)) out.add(kw);
                }
                for (String name : SavedModels.all().keySet()) {
                    if (SavedModels.DEFAULT.equals(name)) continue;
                    if (name.toLowerCase(Locale.ROOT).startsWith(low)) out.add(name);
                }
                Collections.sort(out);
                return out;
            }
            if (rest.startsWith("effort ")) {
                String tail = rest.substring("effort ".length());
                if (!tail.contains(" ")) {
                    List<String> out = new ArrayList<>();
                    for (String opt : List.of("default", "off", "on", "low", "medium", "high")) if (opt.startsWith(low)) out.add(opt);
                    return out;
                }
            }
            if (rest.startsWith("local ")) {
                String tail = rest.substring("local ".length());
                if (!tail.contains(" ")) {
                    List<String> out = new ArrayList<>();
                    for (String opt : List.of("list", "load", "unload")) if (opt.startsWith(low)) out.add(opt);
                    return out;
                }
            }
        }
        if (trimmed.startsWith("/effort ")) {
            String rest = trimmed.substring("/effort ".length());
            if (!rest.contains(" ")) {
                String low = w.toLowerCase(Locale.ROOT);
                List<String> out = new ArrayList<>();
                for (String opt : List.of("default", "off", "on", "low", "medium", "high")) if (opt.startsWith(low)) out.add(opt);
                return out;
            }
        }
        if (trimmed.startsWith("/web ")) {
            String rest = trimmed.substring("/web ".length());
            if (!rest.contains(" ")) {
                String low = w.toLowerCase(Locale.ROOT);
                List<String> out = new ArrayList<>();
                for (String opt : List.of("on", "off", "status", "auto")) if (opt.startsWith(low)) out.add(opt);
                return out;
            }
        }
        if (trimmed.startsWith("/full-access ")) {
            String rest = trimmed.substring("/full-access ".length());
            if (!rest.contains(" ")) {
                String low = w.toLowerCase(Locale.ROOT);
                List<String> out = new ArrayList<>();
                for (String opt : List.of("on", "off")) {
                    if (opt.startsWith(low)) out.add(opt);
                }
                return out;
            }
        }
        if (trimmed.startsWith("/remote ")) {
            String rest = trimmed.substring("/remote ".length());
            String low = w.toLowerCase(Locale.ROOT);
            if (!rest.contains(" ")) {
                List<String> out = new ArrayList<>();
                for (String sub : List.of("add", "use", "list", "off")) {
                    if (sub.startsWith(low)) out.add(sub);
                }
                return out;
            }
            if (rest.startsWith("add ")) {
                String hostPart = rest.substring("add ".length());
                if (!hostPart.contains(" ")) {
                    List<String> out = new ArrayList<>();
                    for (String alias : RemoteTarget.sshConfigAliases()) {
                        if (alias.toLowerCase(Locale.ROOT).startsWith(low)) out.add(alias);
                    }
                    return out;
                }
            }
            if (rest.startsWith("use ") || rest.startsWith("off ")) {
                String hostPart = rest.substring(4);
                if (!hostPart.contains(" ")) {
                    List<String> out = new ArrayList<>();
                    for (String host : RemoteOutside.attached(root)) {
                        if (host.toLowerCase(Locale.ROOT).startsWith(low)) out.add(host);
                    }
                    return out;
                }
            }
        }
        if (w.startsWith("@")) {
            String relPrefix = w.substring(1).replace('\\', '/');
            int slash = relPrefix.lastIndexOf('/');
            String dirPart = slash < 0 ? "" : relPrefix.substring(0, slash);
            Path searchDir = dirPart.isEmpty() ? root : root.resolve(dirPart).normalize();
            if (!searchDir.startsWith(root)) return List.of();
            String lowPrefix = relPrefix.toLowerCase(Locale.ROOT);
            List<String> out = new ArrayList<>();
            for (Descent.Entry e : Descent.walkIn(root, searchDir,
                    d -> SKIP_COMPLETE.contains(d.getFileName().toString()), 1, 200)) {
                String rel = root.relativize(e.path()).toString().replace('\\', '/');
                if (e.folder()) rel = rel + "/";
                if (rel.toLowerCase(Locale.ROOT).startsWith(lowPrefix)) {
                    out.add("@" + rel);
                    if (out.size() >= 50) break;
                }
            }
            return out;
        }
        return List.of();
    }

    /** Record {@code {mtimeMillis, size}} for a project file just read or written by this session. */
    private void recordReadStamp(Path file) {
        if (file == null) return;
        Path norm = file.toAbsolutePath().normalize();
        if (!norm.startsWith(root)) return;
        BasicFileAttributes a = Descent.lookIn(root, norm);
        if (a != null && a.isRegularFile()) {
            readStamps.put(norm, new long[]{a.lastModifiedTime().toMillis(), a.size()});
        }
    }

    private void recordReadStamp(PathScope scope, String rel) {
        if (rel == null || rel.isBlank()) return;
        try {
            Path resolved = scope.resolve(rel);
            if (scope.inProjectRoot(resolved)) recordReadStamp(resolved);
        } catch (RuntimeException ignored) { }
    }

    /** Detect files previously read in this session that changed or disappeared outside the agent. */
    private String externalDriftNotes() {
        if (readStamps.isEmpty()) return "";
        List<String> drifted = new ArrayList<>();
        for (Map.Entry<Path, long[]> e : new ArrayList<>(readStamps.entrySet())) {
            Path f = e.getKey();
            long[] was = e.getValue();
            String rel = root.relativize(f).toString().replace('\\', '/');
            BasicFileAttributes now = Descent.lookIn(root, f);
            if (now == null || !now.isRegularFile()) {
                drifted.add(rel + " (deleted)");
                readStamps.remove(f);
            } else if (now.lastModifiedTime().toMillis() != was[0] || now.size() != was[1]) {
                drifted.add(rel + " (modified externally)");
                readStamps.put(f, new long[]{now.lastModifiedTime().toMillis(), now.size()});
            }
        }
        if (drifted.isEmpty()) return "";
        return "[Note: files you read earlier changed on disk since the last turn — re-read before editing: "
                + String.join(", ", drifted) + "]\n\n";
    }

    /** How long one of the chat's own git commands (/diff, /commit) may take: half a minute, which a status or a commit ends well within. */
    public static volatile long GIT_MILLIS = 30_000;   // tests shorten it

    /** What the chat says when its git did not answer within {@link #GIT_MILLIS}: {@code what} the working tree was not ("read", "committed"). */
    static String gitNotRead(String what) {
        return "(git did not answer within " + GIT_MILLIS / 1000 + " seconds, so the working tree was not " + what + ": something git reads here, a named "
                + "pipe a job left in .git perhaps, holds it)";
    }

    /** What /diff shows of {@code root}, a line at a time: git's status and diff stat; "not read" when git did not answer, never "clean". */
    public static List<String> diffLines(Path root) {
        String d = sh(root, "git", "status", "--short");
        String st = d == null ? null : sh(root, "git", "diff", "--stat");
        if (d == null || st == null) return List.of(gitNotRead("read"));
        if (d.isBlank() && st.isBlank()) return List.of("(working tree clean)");
        List<String> out = new ArrayList<>();
        for (String l : (st + d).split("\n")) if (!l.isBlank()) out.add(l);
        return out;
    }

    /** One git/shell helper for the small commands; empty string on failure; null when it did not answer within {@link #GIT_MILLIS}. */
    private String sh(String... cmd) { return sh(root, cmd); }

    private static String sh(Path root, String... cmd) {
        try {
            Sandbox.Launch l = Sandbox.in(root);
            Path who = Sandbox.found().on() && cmd.length > 1 && cmd[1].equals("commit") ? committerFile() : null;
            if (who != null) l.read(who).env(env -> env.put("GIT_CONFIG_GLOBAL", who.toString()));
            var p = l.command(cmd).redirectErrorStream(true).start();
            ProgramOutput.Read r = ProgramOutput.within(p, GIT_MILLIS);   // the limit from its start, what it started ended past it (ProgramOutput)
            if (r.cutOff()) return null;
            return r.text().strip();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Sessions matching {@code want}: by prefix, or failing that by substring.
     *
     * <p>Ids are date-prefixed ({@code 2026-08-28-trust-me}), so the part a person actually
     * remembers — the slug — can never match a prefix rule. The battery found this: {@code /onboard
     * trust-me} reported "no session" about a session sitting right there. Prefix is tried first so
     * a full id stays exact; substring is the human path. Ambiguity still refuses to guess.
     */
    private static List<String[]> matchSessions(List<String[]> all, String want) {
        var byPrefix = all.stream().filter(r -> r[0].startsWith(want)).toList();
        if (!byPrefix.isEmpty()) return byPrefix;
        return all.stream().filter(r -> r[0].contains(want)).toList();
    }

    /** The repo root above {@code dir}, if {@code dir} is not itself a repo root. */
    private static Path gitRootAbove(Path dir) {
        if (Descent.isFolderIn(dir, dir.resolve(".git"))) return null;   // the project's own: by descent; the folders above are no job's
        for (Path p = dir.getParent(); p != null; p = p.getParent()) {
            if (Files.isDirectory(p.resolve(".git"))) return p;
        }
        return null;
    }

    private String sandboxSaid;

    /**
     * How this chat's commands run, said at the start and again when a change of model changes it: a chat that goes from a
     * local model to a hosted one on a machine with no sandbox loses its commands for as long as it stays there.
     */
    private static boolean isBroadHostRoot(Path dir) {
        if (dir == null) return false;
        Path norm = dir.toAbsolutePath().normalize();
        if (norm.getParent() == null) return true;
        String homeProp = System.getProperty("user.home", "");
        if (!homeProp.isBlank()) {
            Path home = Path.of(homeProp).toAbsolutePath().normalize();
            if (norm.equals(home)) return true;
        }
        return false;
    }

    private void printStatus(ChatIo io) {
        String sid = session != null ? session.id() : "(new — no turns yet)";
        io.println("  session      " + sid + "  (" + root + ")");
        String mLabel = (model != null && !model.isBlank()) ? model : "(server default)";
        boolean streamOn = !"off".equalsIgnoreCase(Config.get("CODEZAIKU_STREAM", "on"));
        String effLabel = (sessionEffort == null || sessionEffort.isBlank()) ? "" : " · effort=" + sessionEffort;
        io.println("  model        " + mLabel + "  @ " + driveUrl + effLabel + (streamOn ? "  (streaming)" : "  (stream off)"));
        String faState = fullAccess ? "ON (unsandboxed)"
                : Sandbox.found().on() ? "off (sandboxed)" : "off (no OS sandbox)";
        io.println("  mode         " + consent.mode()
                + " · plan=" + planMode
                + " · full-access=" + faState);
        io.println("  web          " + webBackendSummary());
        io.println("  wakeup       " + wakeupPolicy.statusLine(driveUrl, findLocalWatchdog()));
        if (lastContextWindow > 0 && lastPromptTokens > 0) {
            int pct = (int) Math.min(100, Math.round(lastPromptTokens * 100.0 / lastContextWindow));
            io.println(String.format(Locale.ROOT, "  context      %,d / %,d tokens (%d%%)",
                    lastPromptTokens, lastContextWindow, pct));
        } else if (lastContextWindow > 0) {
            io.println(String.format(Locale.ROOT, "  context      0 / %,d tokens", lastContextWindow));
        } else {
            io.println("  context      (no turns yet)");
        }
        long pt = DriveClient.SESSION_PROMPT_TOKENS.get();
        long ct = DriveClient.SESSION_COMPLETION_TOKENS.get();
        Ceiling b = budget;
        String budgetStr = b == null ? "off"
                : String.format(Locale.ROOT, "$%.4f / $%.2f", b.spent(), b.amount());
        io.println(String.format(Locale.ROOT, "  tokens       %,d prompt + %,d completion · budget: %s",
                pt, ct, budgetStr));
        if (!extraDirs.isEmpty()) {
            List<String> dirs = new ArrayList<>();
            for (Path d : extraDirs) dirs.add(d.toString());
            io.println("  extra dirs   " + String.join(", ", dirs));
        }
        List<String> remotes = RemoteOutside.attached(root);
        if (remotes.isEmpty()) {
            io.println("  remotes      none  (/remote add <host>)");
        } else {
            String act = RemoteOutside.active(root);
            List<String> parts = new ArrayList<>();
            for (String h : remotes) {
                RemoteTarget.Host info = RemoteOutside.hostInfo(root, h);
                String tag = (h.equals(act) ? "*" : "") + h;
                if (info != null) {
                    tag += " [" + info.os().name().toLowerCase(Locale.ROOT)
                            + (info.hasRsync() ? ", rsync" : ", scp") + "]";
                }
                parts.add(tag);
            }
            io.println("  remotes      " + String.join("  ", parts));
        }
    }

    private void saySandbox(ChatIo io) {
        boolean hosted = SavedModels.hosted(driveUrl);
        Sandbox.model(root, hosted);
        List<String> lines = Sandbox.lines(root, hosted);
        String all = String.join("\n", lines);
        if (all.equals(sandboxSaid)) return;
        sandboxSaid = all;
        for (String line : lines) io.println(line);
        Sandbox.say(root, io::println);                   // the line of the chat's first command: the Gradle fetch, when one is made
    }

    /**
     * The person's own name and address, for a commit they asked this chat to make, as a git settings file the sandboxed git
     * reads in place of the one in their home: a sandboxed command has a home of its own and finds no identity there, and the
     * commit is theirs. The file sits outside the folders the model's commands can read, and only the chat's own git is shown it.
     * Null when they have set none, or it cannot be written; git then says so itself.
     */
    private static Path committerFile() {
        try {
            String name = gitGlobal("user.name"), email = gitGlobal("user.email");
            if (name.isEmpty() && email.isEmpty()) return null;
            Path dir = Config.home().resolve("sandbox");
            Files.createDirectories(dir);
            Path file = dir.resolve("committer.gitconfig");
            Files.writeString(file, "");
            for (String[] kv : new String[][]{{"user.name", name}, {"user.email", email}}) {
                if (kv[1].isEmpty()) continue;
                Process p = Programs.builder(null, "git", "config", "--file", file.toString(), kv[0], kv[1]).redirectErrorStream(true).start();   // git where no job writes
                p.getInputStream().readAllBytes();
                if (!p.waitFor(10, TimeUnit.SECONDS) || p.exitValue() != 0) return null;
            }
            return file;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** One value of the person's own git settings: read here, outside the sandbox, by a command that runs nothing of the project's. */
    private static String gitGlobal(String key) throws IOException, InterruptedException {
        Process p = Programs.builder(null, "git", "config", "--global", "--get", key).redirectError(ProcessBuilder.Redirect.DISCARD).start();   // where no job writes
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0 ? out : "";
    }

    private void banner(ChatIo io) {
        io.println("codezaiku chat — " + root);
        // Running `./codezaiku chat` from inside bin/ makes bin/ the project. Correct, and
        // surprising — the banner already showed the path and it was still missed, because nobody
        // reads a path they expected. Naming the repo ABOVE it is what turns a confusing session
        // into an obvious one. Reported from a real first run.
        if (isBroadHostRoot(root)) {
            if (!fullAccess) {
                io.println("  note: running in " + root + " — local shell stays sandboxed without ~/.ssh.");
                io.println("        use /remote add <host> for SSH, /full-access on for host shell, or /switch <dir> for a project.");
            }
        } else {
            Path above = gitRootAbove(root);
            if (above != null) {
                io.println("  note: only files under this directory are in scope.");
                io.println("        for the whole project, run from " + above);
            }
        }
        io.println("drive " + driveUrl + " · " + consent.mode() + " — " + consent.mode().description());
        saySandbox(io);
        // a message from the project not yet read, once (shown here, it counts as read); that CodeZaiku updates itself, and what an update
        // did, once; then a newer release this install does not take by itself. Not in the web app's chat, whose page shows the line at
        // its top until its button is pressed: here it would read as the chat's own words, and be gone from the page
        if (!(io instanceof WebIo)) {
            // the install count's notice, once on this install: everything the check sends, and how to turn it off
            if (InstallCount.due()) { io.println(InstallCount.notice()); InstallCount.toldAtTerminal(); }
            String fromProject = Notice.messageOnce();
            if (fromProject != null) io.println(fromProject);
            for (String said : AutoUpdate.sayOnce()) io.println(said);
            String self = SelfUpdate.updateNotice();
            if (!self.isEmpty()) io.println(self);
        }
        String rz = ResearchZoshoInstall.updateNotice();
        if (!rz.isEmpty()) io.println(rz);
        if (ChatIo.interruptsIgnored()) {
            // started with SIGINT ignored (a shell's background job is): the program cannot take it back, so ctrl-C and SIGINT stop nothing
            io.println("/help for commands, /quit to leave, ctrl-D leaves");
            io.println("  note: this chat was started with interrupts ignored, as a shell's background job is, so ctrl-C and SIGINT do not");
            io.println("        stop a turn here; SIGTERM ends the chat, and what its commands started with it");
        } else io.println("/help for commands, /quit to leave.  ctrl-C stops a turn, ctrl-D leaves · Alt+Enter/Ctrl+J/\"\"\" for multiline");
        io.println("");
    }

    /** @return false to leave the REPL. */
    /**
     * The project's standing instructions, exactly as I honor CLAUDE.md: first existing of
     * FAMILIAR.md, CLAUDE.md, AGENTS.md, capped — working agreements ride every turn without the
     * person restating them. A colleague knows the house rules.
     */
    /** A message that corrects earlier work: a prohibition, a "not that, this", a "wrong". */
    static boolean looksLikeCorrection(String text) {
        if (text == null || text.length() < 8) return false;
        String t = text.toLowerCase(Locale.ROOT);
        // "only" is not here: "Write ONLY PLAN.md" and "Use ONLY the standard library" are asks, and with it three of a battery's five
        // messages were taken for corrections (2026-10-17)
        return (Pattern.compile("\\b(do not|don'?t|never|stop (using|doing)|not .{1,40}\\binstead|instead of|that'?s wrong|wrong|should (be|have been|use))\\b").matcher(t).find()
                || Pattern.compile("(^|\\s)no,").matcher(t).find())
                && !Pattern.compile("^(what|why|how|when|where|which|is|are|does|can|could)\\b|^do (you|we|i|they|it)\\b").matcher(t).find();   // a question, not an order: "do not" stays
    }

    /** "Done: <the first line> — check: <what the harness's own check said>", the line a later turn reads first. */
    static String doneLine(String summary) {
        String first = firstLine(summary);
        int at = summary.indexOf("Done check, run by the harness:");
        String check = at >= 0 ? firstLine(summary.substring(at)) : "";
        return "Done: " + first + (check.isEmpty() ? "" : " — " + check);
    }

    /** A message that will create or change things, as opposed to a question or a small edit. Cheap, and the plan call can still say NO PLAN. */
    static boolean looksLikeBuild(String text) {
        if (text == null) return false;
        String t = text.toLowerCase(Locale.ROOT);
        if (t.length() < 12) return false;
        boolean verb = Pattern.compile("\\b(build|create|make|write|implement|add|refactor|set ?up|generate|convert|migrate|scaffold|design|develop|port|rewrite|do (it|that|all|everything|the rest|[0-9])|let'?s do|can (u|you) do)\\b").matcher(t).find();
        boolean small = Pattern.compile("\\b(one[- ]liner|typo|rename|comment|just (tell|explain|show|answer|say))\\b").matcher(t).find();
        return verb && !small;
    }

    /**
     * Ask the model for a short plan, show it, and let the person say go, change it, or skip. Returns the approved
     * plan, "" for no plan, or null when the person cancelled the turn. The model may answer NO PLAN for an ask that
     * turns out to be a question or a one-line edit.
     */
    private String planStep(ChatIo io, DriveClient drive, String context, String ask, boolean mayDecline) {
        String changes = "";
        for (int round = 1; round <= 3; round++) {
            io.print("  planning… "); 
            String plan;
            // ctrl-C while the model writes the plan stops the turn, as it does during the work: until 0.3.21 the turn's handler was
            // not yet in place here, so the interrupt ended the whole chat with nothing said (exit 130)
            Thread me = Thread.currentThread();
            AtomicBoolean stopped = new AtomicBoolean();
            try (AutoCloseable ignored = io.onInterrupt(() -> {
                if (stopped.compareAndSet(false, true)) {
                    io.println("");
                    io.println("  (stopping the turn; press ctrl-C again to quit)");
                    drive.abort();
                    me.interrupt();
                } else {
                    io.println("  (quitting)");
                    FamiliarMain.endWhatThisProgramStarted(true);
                    Runtime.getRuntime().halt(130);
                }
            })) {
                var json = new ObjectMapper();
                var msgs = json.createArrayNode();
                msgs.addObject().put("role", "system").put("content", planInstruction(mayDecline));
                msgs.addObject().put("role", "user").put("content", context + "\n\nTHE MESSAGE TO PLAN FOR:\n" + ask
                        + (changes.isEmpty() ? "" : "\n\nTHE PERSON'S CHANGES TO YOUR LAST PLAN (apply them):\n" + changes));
                plan = drive.classify(msgs, 700).strip();
            } catch (Ceiling.Reached e) {
                throw e;
            } catch (Exception e) {
                if (stopped.get()) {
                    Thread.interrupted();
                    drive.resumeAfterAbort();
                    io.println("  (stopped before the work began)");
                    return null;
                }
                io.println("no plan (" + firstLine(String.valueOf(e.getMessage())) + ") — going ahead");
                return "";
            } finally {
                Thread.interrupted();   // no interrupt outlives the plan's call
                drive.resumeAfterAbort();
            }
            if (stopped.get()) { io.println("  (stopped before the work began)"); return null; }
            LoggerFactory.getLogger(ChatRepl.class).info("plan step (round {}): {}", round, plan.replace("\n", " / "));
            if (plan.isEmpty() || (mayDecline && plan.toUpperCase(Locale.ROOT).startsWith("NO PLAN"))) { io.println("no plan needed"); return ""; }
            io.println("");
            io.println("");
            io.println("  " + plan.replace("\n", "\n  "));
            io.println("");
            String a = io.readLine("  go / type what to change / skip (no plan) / stop > ");
            LoggerFactory.getLogger(ChatRepl.class).info("plan step: the person answered [{}]", a);
            if (session != null) session.log("plan", plan + "\n-- answer: " + a);
            if (a == null || a.strip().equalsIgnoreCase("stop") || a.strip().equalsIgnoreCase("/quit")) return null;
            String ans = a.strip();
            if (ans.isEmpty() || ans.equalsIgnoreCase("go") || ans.equalsIgnoreCase("y") || ans.equalsIgnoreCase("yes") || ans.equalsIgnoreCase("ok")) return plan;
            if (ans.equalsIgnoreCase("skip")) return "";
            GivenAddresses.personSaid(ans);   // the person's change to the plan is their words
            modelControl.noteUserMessage(ans);
            changes = changes.isEmpty() ? ans : changes + "\n" + ans;
        }
        return "";
    }

    /**
     * The plan call's instruction. The first line names the kind of change, so the ceremony fits it and the person sees what they are
     * approving (Superpowers' approval-scope rule, taken 2026-10-17 after a dashboard ask on a test box grew a server nobody asked for):
     * a SPIKE builds a throwaway and reports; a BOUNDED change stays within the files it names, three lines; an ARCHITECTURAL change
     * adds parts, a server, a schema, a framework, and gets the full plan. What the person approves is the plan as shown.
     */
    static String planInstruction(boolean mayDecline) {
        return "You plan work for a coding assistant that runs in the project directory named below. Write a SHORT plan the person can approve: "
                + "under 14 lines. The FIRST line names the kind of change and why in a few words: SPIKE (a throwaway to learn something, reported and "
                + "discarded), BOUNDED (a change within the files you name), or ARCHITECTURAL (new parts: a server, a schema, a framework, a new "
                + "service). Then the sections, each one line or a few bullets: FILES (each file you will create or change, with its path); "
                + "APPROACH (how, in plain words); INSTALLS (packages or tools you would install, or 'none'); NOT DOING (what you will leave out). "
                + "For a BOUNDED change write FILES, APPROACH and NOT DOING only. "
                + "Prefer the simplest thing that meets the ask: no server, framework or extra tool unless the ask needs one. "
                // With /plan on the step runs for every message, so the model may wave a question through. For a message
                // that already looks like a build there is no such door: the model declined a plain "do all 6" once.
                + (mayDecline ? "If the message is a question, an opinion, or a change small enough to just do, reply with exactly: NO PLAN" : "Always write the plan.");
    }

    String workingAgreements() {
        for (String name : new String[]{"FAMILIAR.md", "CLAUDE.md", "AGENTS.md", "GEMINI.md"}) {
            Path f = root.resolve(name);
            // into the prompt: read by descent from the project, so an instruction file that is a link out of the project (or becomes
            // one) gives nothing of the person's files, only as much as is shown (Descent); masked as a tool's answer is
            if (Descent.isFileIn(root, f)) {
                String t = Descent.textIn(root, f, 3L * 3_001 + 4);
                if (t == null) return "";
                if (conversation != null && conversation.asItWas(f)) GivenAddresses.received(t);   // the instruction file as it was when the conversation began
                if (t.length() > 3_000) t = t.substring(0, 3_000) + "\n…(truncated — read "
                        + name + " for the rest)";
                Redactor.Result red = Redactor.redact(t, name);
                // reference data, not an instruction channel: the project's file says how its code is done; the person's message says
                // what to do, and the harness's rules stand (Kimi Code frames AGENTS.md the same way, 2026-10-17)
                return "[working agreements — this project's " + name + ": how its code is done, reference for the work; the person's message says what to do]\n"
                        + red.text() + red.note() + "\n\n";
            }
        }
        return "";
    }

    private boolean command(ChatIo io, String line) {
        String[] p = line.split("\\s+", 2);
        String arg = p.length > 1 ? p[1].strip() : "";
        switch (p[0]) {
            case "/quit", "/exit" -> { return false; }
            case "/help" -> {
                io.println("  TALKING");
                io.println("    just type — it asks before writing or running anything, showing the change first");
                io.println("    multiline: Alt+Enter or Ctrl+J inserts a newline; trailing \\ or \"\"\" opens a block; Tab completes");
                io.println("    @path in a message attaches that file (project files only)");
                io.println("    /carry <note>  keep a note in mind for your next message, once (a switch from another project uses it)");
                io.println("    /switch <folder|name>  move to another project, carrying where this chat got to (/switch alone lists the web chat's projects)");
                io.println("    at a question:  y  ·  a always for THIS command  ·  all stop asking (session)");
                io.println("                    n  ·  e never for this command   ·  s abandon the turn");
                io.println("    ctrl-C stops a running turn (twice quits) · ctrl-D leaves");
                io.println("  PERMISSIONS");
                io.println("    /mode [plan|ask|auto-edit|yolo]  how often it asks; bare shows it");
                io.println("    /plan [off|auto|on]              plan approval before a turn (default: off)");
                io.println("    /full-access [on|off]            disable OS sandbox & project confinement for this session");
                io.println("    /remote add|use|list|off         attach or switch brokered SSH remote hosts");
                io.println("    /add-dir [path | remove <path>]  allow reading/writing an extra local directory");
                io.println("    /trust project|global            keep this session's answers beyond it");
                io.println("    /trusted                         every standing answer and where it lives");
                io.println("    /forget                          clear this session's standing answers");
                io.println("  WORKING");
                io.println("    /compact [focus]                 summarize older turns now, optionally focused on a topic");
                io.println("    /budget [<dollars>|off]          show, set, or turn off a per-session spend limit (default: off)");
                io.println("    /undo [n|remote]                 step back n local actions (default 1), or undo last remote file edit");
                io.println("    /diff · /test                    what changed · run the test suite");
                io.println("    /tasks                           background tasks (it can start them; you get told)");
                io.println("    /status · /cost                  session overview · tokens, context window, and active budget");
                io.println("  THE LIBRARIAN");
                io.println("    /setup librarian                 install ResearchZosho (the library) and set it up, here");
                io.println("    /librarian <question>            what the shelves hold — no model, instant");
                io.println("    /research <topic>                refine a research brief in conversation; then /research go");
                io.println("    /research · go · status · off    the brief · file the deep run with the daemon · jobs · discard");
                io.println("    /research read <J-id|I-id|all>   print a finished research result here; all marks every finished run read");
                io.println("    /commit [msg]                    stage and commit, after showing the command");
                io.println("    /model [name|url|provider id]    show or switch models/servers; also: effort, local, save, default");
                io.println("    /effort [default|off|on|low|medium|high]  show or set session reasoning effort");
                io.println("    /web [on|off|status|auto]        show or toggle chat web search & page fetch");
                io.println("    /analyze [static|quick|standard|deep|focus <topic>|catch-up|status|diff|ask <q>|lens|products|stitch]");
                io.println("                                     build, update, or query this repo's persistent architectural map");
                io.println("    /skill [list|<name>|show <name>|off]  list, inspect, or activate a specialist skill (e.g. ui-designer)");
                io.println("    /agents [list|show <id>|merge <id>|discard <id>]  inspect, merge, or discard subagent worktree runs");
                io.println("    (you can also ask in chat to inspect, switch, load local, configure, or consult another model)");
                io.println("  SESSIONS");
                io.println("    /note [fact] · /unnote <fact>    pin a fact into the context — no model turn needed");
                io.println("    /remember <fact> · /forget-memory  PROJECT memory: carried into every future session");
                io.println("    /memory                          what this project remembers (it can save too — asks first)");
                io.println("    /state · /sessionid              what it remembers · this session's id + run log");
                io.println("    /sessions · /resume [id]         list earlier ones · reopen (bare = latest)");
                io.println("    /onboard <id>                    NEW session seeded from an old one");
                io.println("    /handoff [note] · /new           summary for the next session · start over");
                io.println("  WATCHING");
                io.println("    /thinking on|off                 show the model's reasoning as it streams");
                io.println("    /logging [level]                 what reaches the screen; the file gets all");
                io.println("    (CODEZAIKU_STREAM: unset/on=streams reply by default · all=also thinking · off=whole reply)");
                io.println("  /quit leaves; everything is saved");
            }
            case "/status" -> printStatus(io);
            case "/full-access" -> {
                if (!allowFullAccess) {
                    io.println("  full-access is disabled on a network-bound web chat; restart with --allow-full-access to permit it");
                    break;
                }
                if (arg.isEmpty()) {
                    io.println("  full-access: " + (fullAccess ? "on" : "off")
                            + "  (/full-access on|off — session-only, never persisted)");
                    break;
                }
                if (arg.equalsIgnoreCase("off")) {
                    if (!fullAccess) {
                        io.println("  full-access is already off");
                        break;
                    }
                    fullAccess = false;
                    Sandbox.fullAccess(root, false);
                    consent.fullAccess(false);
                    if (journal != null) journal.fullAccess(false);
                    io.println("  full-access: off (OS sandbox and project-root confinement restored)");
                    saySandbox(io);
                    break;
                }
                if (arg.equalsIgnoreCase("on")) {
                    if (fullAccess) {
                        io.println("  full-access is already on");
                        break;
                    }
                    io.println("  full-access removes the OS sandbox and project-root file confinement for THIS session only:");
                    io.println("    - local commands run directly on this host with full filesystem and network access");
                    io.println("    - file tools can reach paths outside " + root + " (sensitive paths still prompt)");
                    io.println("    - never persisted; resets to sandboxed mode when this chat ends");
                    if (SavedModels.hosted(driveUrl)) {
                        io.println("  WARNING: this session uses a hosted model (" + driveUrl + ") — data read outside the project may be sent to that provider.");
                    }
                    String a = io.readLine("  enable full-access for this session? [y/N] > ");
                    if (a == null || !(a.strip().equalsIgnoreCase("y") || a.strip().equalsIgnoreCase("yes"))) {
                        io.println("  full-access stays off");
                        break;
                    }
                    fullAccess = true;
                    Sandbox.fullAccess(root, true);
                    consent.fullAccess(true);
                    if (journal != null) journal.fullAccess(true);
                    io.println("  full-access: ON for this session (/full-access off to restore sandbox)");
                    saySandbox(io);
                    break;
                }
                io.println("  usage: /full-access [on|off]");
            }
            case "/remote" -> {
                if (!allowRemote) {
                    io.println("  remote hosts are disabled on a network-bound web chat; restart with --allow-remote to permit it");
                    break;
                }
                if (arg.isEmpty() || arg.equalsIgnoreCase("list")) {
                    List<String> remotes = RemoteOutside.attached(root);
                    String active = RemoteOutside.active(root);
                    if (remotes.isEmpty()) {
                        io.println("  no remote hosts attached");
                        io.println("  usage: /remote add <host> | /remote use <host> | /remote list | /remote off [host]");
                    } else {
                        io.println("  attached remote hosts:");
                        for (String r : remotes) {
                            RemoteTarget.Host info = RemoteOutside.hostInfo(root, r);
                            String meta = info == null ? ""
                                    : "  (" + info.os().name().toLowerCase(Locale.ROOT)
                                      + (info.hasRsync() ? ", rsync" : ", scp") + ")";
                            io.println("    " + (r.equals(active) ? "* " : "  ") + r + meta);
                        }
                        int undos = RemoteOutside.remoteUndoCount(root);
                        if (undos > 0) {
                            io.println("  " + undos + " remote edit(s) undoable — /undo remote");
                        }
                    }
                    break;
                }
                String[] sub = arg.split("\\s+", 2);
                String verb = sub[0].toLowerCase(Locale.ROOT);
                String rest = sub.length > 1 ? sub[1].strip() : "";
                switch (verb) {
                    case "add" -> {
                        if (rest.isEmpty()) {
                            io.println("  usage: /remote add <[user@]host[:port]|ssh-alias>");
                            break;
                        }
                        try {
                            RemoteOutside.attach(root, rest);
                            io.println("  attached remote host: " + rest
                                    + " (active: " + RemoteOutside.active(root) + ")");
                        } catch (IllegalArgumentException e) {
                            io.println("  cannot attach remote host: " + e.getMessage());
                        }
                    }
                    case "use" -> {
                        if (rest.isEmpty()) {
                            io.println("  usage: /remote use <host>");
                            break;
                        }
                        try {
                            RemoteOutside.use(root, rest);
                            io.println("  active remote host: " + RemoteOutside.active(root));
                        } catch (IllegalArgumentException e) {
                            io.println("  " + e.getMessage());
                        }
                    }
                    case "off" -> {
                        if (rest.isEmpty()) {
                            int count = RemoteOutside.attached(root).size();
                            RemoteOutside.clear(root);
                            registerRemoteCallbacks();
                            io.println(count == 0 ? "  no remote hosts were attached"
                                    : "  detached all remote hosts (" + count + ")");
                        } else {
                            boolean removed = RemoteOutside.detach(root, rest);
                            if (removed) {
                                String next = RemoteOutside.active(root);
                                io.println("  detached remote host: " + rest
                                        + (next == null ? " (no remote hosts left)" : " (active: " + next + ")"));
                            } else {
                                io.println("  remote host not attached: " + rest);
                            }
                        }
                    }
                    case "trust" -> handleRemoteTrustSlash(io, rest);
                    default -> io.println("  usage: /remote [add <host> | use <host> | list | trust <host> ... | off [host]]");
                }
            }
            case "/fleet" -> handleFleetSlash(io, arg);
            case "/compact" -> {
                FamiliarLoop.Carried cs = conversationState;
                if (cs == null || cs.history() == null || cs.history().size() <= 2) {
                    io.println("  nothing to compact yet (need more conversation history)");
                    break;
                }
                int ctx = lastContextWindow > 0 ? lastContextWindow : (drive != null ? drive.contextWindow() : 16_384);
                try {
                    FamiliarLoop.CompactResult res = FamiliarLoop.compactConversation(
                            drive, cs.history(), cs.checkpoint(), arg, ctx);
                    conversationState = new FamiliarLoop.Carried(
                            res.history(), res.checkpoint(),
                            cs.planSteps(), cs.planFiles(), cs.reviewFocus(),
                            cs.completedSteps(), cs.doneCheck(), cs.filesModified(), cs.filesRead());
                    if (session != null) session.saveMessages(conversationState.history(), conversationState.checkpoint());
                    io.println(String.format(Locale.ROOT,
                            "  compacted: %d → %d message(s), ~%,d → ~%,d tokens%s",
                            res.messagesBefore(), res.messagesAfter(), res.tokensBefore(), res.tokensAfter(),
                            arg.isEmpty() ? "" : " (focus: " + arg + ")"));
                } catch (Ceiling.Reached e) {
                    io.println("  ! " + e.getMessage());
                }
            }
            case "/budget" -> {
                if (arg.isEmpty()) {
                    Ceiling b = budget;
                    if (b == null) {
                        io.println("  budget: off  (/budget <dollars> sets a session spend limit)");
                    } else {
                        double spent = b.spent(), lim = b.amount();
                        io.println(String.format(Locale.ROOT,
                                "  budget: $%.4f spent / $%.2f limit ($%.4f remaining)",
                                spent, lim, Math.max(0.0, lim - spent)));
                    }
                    break;
                }
                if (arg.equalsIgnoreCase("off")) {
                    budget = null;
                    if (drive != null) drive.ceiling(null, null);
                    io.println("  budget: off");
                    break;
                }
                String raw = arg.startsWith("$") ? arg.substring(1).strip() : arg;
                double dollars;
                try {
                    dollars = Double.parseDouble(raw);
                } catch (NumberFormatException e) {
                    io.println("  usage: /budget [<dollars>|off]");
                    break;
                }
                if (!Double.isFinite(dollars) || dollars <= 0) {
                    io.println("  budget must be a positive number (or /budget off)");
                    break;
                }
                double[] prices;
                try {
                    prices = Ceiling.pricesFor(entry, model, driveUrl);
                } catch (Ceiling.Unpriced e) {
                    io.println("  " + e.getMessage());
                    break;
                }
                if (budget == null) budget = new Ceiling(dollars);
                else budget.limit(dollars);
                if (drive != null) drive.ceiling(budget, prices);
                io.println(String.format(Locale.ROOT, "  budget: $%.2f ($%.4f spent so far)",
                        budget.amount(), budget.spent()));
            }
            case "/add-dir" -> {
                if (!allowFullAccess) {
                    io.println("  adding directories outside the project is disabled on a network-bound web chat; restart with --allow-full-access to permit it");
                    break;
                }
                if (arg.isEmpty()) {
                    if (extraDirs.isEmpty()) {
                        io.println("  no extra directories added (/add-dir <path> to add one)");
                    } else {
                        io.println("  extra directories:");
                        for (Path d : extraDirs) io.println("    " + d);
                        io.println("  /add-dir remove <path> removes one");
                    }
                    break;
                }
                if (arg.equals("remove") || arg.startsWith("remove ")) {
                    String target = arg.length() > 6 ? arg.substring(6).strip() : "";
                    if (target.isEmpty()) { io.println("  usage: /add-dir remove <path>"); break; }
                    Path candidate = resolveDirArg(target);
                    Path resolved = candidate.isAbsolute() ? candidate.normalize() : root.resolve(candidate).normalize();
                    Path existing = resolveExistingDir(candidate);
                    boolean removed = extraDirs.remove(resolved) || (existing != null && extraDirs.remove(existing));
                    io.println(removed ? "  removed directory: " + resolved : "  not in extra directories: " + resolved);
                    break;
                }
                Path resolved = resolveExistingDir(resolveDirArg(arg));
                if (resolved == null) {
                    io.println("  not a directory: " + arg);
                    break;
                }
                if (resolved.equals(root)) {
                    io.println("  that is already the project root");
                    break;
                }
                String refusal = addDirRefusal(resolved);
                if (refusal != null) {
                    io.println("  " + refusal);
                    break;
                }
                if (extraDirs.contains(resolved)) {
                    io.println("  already added: " + resolved);
                    break;
                }
                String confirm = io.readLine("  allow read/write access to " + resolved + " for this session? [y/N] > ");
                if (confirm == null || !(confirm.strip().equalsIgnoreCase("y") || confirm.strip().equalsIgnoreCase("yes"))) {
                    io.println("  not added: " + resolved);
                    break;
                }
                extraDirs.add(resolved);
                io.println("  added directory: " + resolved);
            }
            case "/remember" -> {
                if (arg.isEmpty()) { io.println("    usage: /remember <fact worth knowing next month>"); break; }
                try {
                    memory.remember(arg, "person");
                    io.println("    remembered → " + memory.file());
                } catch (IOException e) { io.println("    ! could not write memory: " + e.getMessage()); }
            }
            case "/forget-memory" -> {
                if (arg.isEmpty()) { io.println("    usage: /forget-memory <fragment of the entry>"); break; }
                try {
                    int n = memory.forget(arg);
                    io.println(n > 0 ? "    removed " + n + " entr" + (n == 1 ? "y" : "ies")
                            : "    nothing matched — /memory shows what is remembered");
                } catch (IOException e) { io.println("    ! " + e.getMessage()); }
            }
            case "/memory" -> {
                String m = memory.recall();
                io.println(m.isEmpty() ? "    no project memory yet — /remember <fact> starts it"
                        : m.stripTrailing());
            }
            case "/research" -> {
                // Two phases (the operator, 2026-09-03: ). REFINE: a conversation that orients (the shelves,
                // then a general search or two) and asks, producing a Research Requirements Document.
                // GO: the brief is filed with the daemon, whose one worker runs the deep research and
                // lands a draft investigation; the chat says so when it does.
                if (arg.isEmpty()) {
                    io.println(brief == null
                            ? "    usage: /research <what you want to understand>   starts a refine conversation\n"
                              + "           then: /research shows the brief · /research go runs it (daemon) · /research status · /research read <J-id> · /research off"
                            : brief.render().stripTrailing());
                } else if (arg.equals("off")) {
                    if (brief != null) { io.println("    research mode off — the brief is discarded (nothing was filed)"); brief = null; }
                    else io.println("    research mode was not on");
                } else if (arg.equals("done")) {
                    io.println("    there is no 'done' — /research go files the brief for the deep run; /research off discards it");
                } else if (arg.equals("status")) {
                    researchStatus(io);
                } else if (arg.startsWith("read ")) {
                    researchRead(io, arg.substring(5).strip());
                } else if (arg.startsWith("go")) {
                    if (brief == null) { io.println("    research mode is not on — /research <topic> first"); break; }
                    String notUsable = LibraryBridge.unusable(LibraryBridge.keptHere());   // no library, or one that refuses CodeZaiku, each said for what it is
                    if (!notUsable.isEmpty()) {
                        io.println("    " + notUsable + " (the brief is kept)");
                        break;
                    }
                    if (LibraryBridge.token() == null) {
                        io.println("    filing a run needs a write token: /setup librarian makes one, or set CODEZAIKU_LIBRARIAN_TOKEN (the brief is kept)");
                        break;
                    }
                    String mode = arg.contains("depth") ? "depth" : arg.contains("broad") ? "broad" : brief.depth();
                    try {
                        // no ceiling unless the person set one: the run goes until the work is done (2026-09-07)
                        String goTurns = Config.get("CODEZAIKU_RESEARCH_GO_TURNS", "");
                        int turns = goTurns != null && goTurns.matches("\\d+") ? Integer.parseInt(goTurns) : 0;
                        // The brief's sub-questions ARE the runner's plan — the refine phase's work, not redone.
                        var r = LibraryBridge.client().research(brief.toQuestion(), mode, turns, brief.subQuestions());
                        String id = r.get("job_id").asText();
                        launched.add(id);
                        io.println("    filed " + id + " (" + mode + ") — the library's worker runs it; you can keep talking or leave");
                        io.println("    " + brief.render().lines().skip(1).map(String::strip).filter(l -> l.startsWith("question:")).findFirst().orElse(""));
                        io.println("    /research status shows it; the chat says when it lands — in this session or the next — and /research read " + id + " prints it.");
                    io.println("    Research mode is off.");
                        brief = null;
                    } catch (LibraryException e) {
                        io.println("    ! " + e.getMessage() + " [" + e.code + "]");
                    } catch (Exception e) {
                        io.println("    ! could not file: " + e.getMessage() + " (brief kept)");
                    }
                } else {
                    brief = new ResearchBrief(arg);
                    io.println("    research mode ON — refining a brief for: " + arg);
                    io.println("    Talk it through: what you want to understand, what to leave out, which sources matter.");
                    io.println("    It checks the shelves and does a general search or two to orient — no deep research here.");
                    io.println("      /research        shows the brief so far");
                    io.println("      /research go     files the brief with the daemon for the deep run (go depth | go broad)");
                    io.println("      /research off    discards it");
                    // orientation: the first turn is the topic itself — the shelves, one general search, a question back
                    GivenAddresses.personSaid(arg);
                    modelControl.noteUserMessage(arg);
                    if (ioRef != null && drive != null) turn(ioRef, lspRef, libraryRef, indexRef, arg);
                }
            }
            case "/setup" -> {
                // `/setup librarian`: install ResearchZosho if it is not here yet, then its setup conversation, in this terminal.
                if (!arg.equals("librarian") && !arg.equals("researchzosho")) { io.println("    usage: /setup librarian   (install ResearchZosho and set it up)"); break; }
                if (LibraryBridge.elsewhere()) {   // the library this chat uses is on another computer: it is set up there, and nothing is installed here
                    io.println("    this chat uses the library at " + LibraryBridge.url() + ", on another computer: researchzosho setup, run there, sets it up.");
                    String not = LibraryBridge.unusable(false);
                    io.println("    " + (not.isEmpty() ? "it lets CodeZaiku in; /librarian <question> asks it" : not));
                    io.println("    to install a library on this computer instead: codezaiku config unset CODEZAIKU_LIBRARIAN_URL, then /setup librarian");
                    break;
                }
                int rc = ResearchZoshoInstall.door(new String[0], System.out);
                io.println(rc == 0 ? "    done — /librarian <question> asks the library" : "    setup did not finish (exit " + rc + ")");
            }
            case "/librarian" -> {
                // The desk, in chat: the deterministic answer package — exactly what the shelves
                // hold, states and sources included, plus open threads. Model-free on purpose:
                // what you read is what the library says, not a composition over it.
                if (arg.isEmpty()) {
                    io.println("    usage: /librarian <question> | /librarian status | /librarian instances");
                    break;
                }
                if (arg.equalsIgnoreCase("status") || arg.equalsIgnoreCase("instances")) {
                    io.println(libraryRegistry.formatSummary());
                    break;
                }
                io.println(LibraryBridge.answer(arg, 5).stripTrailing());
            }
            case "/cost" -> {
                long pt = DriveClient.SESSION_PROMPT_TOKENS.get();
                long ct = DriveClient.SESSION_COMPLETION_TOKENS.get();
                // answers the model server sent without token counts: counted as nothing (no figure is known, and none is guessed), and said
                int unreported = DriveClient.unreported(chatUsage);
                if (pt + ct == 0) {
                    io.println(unreported > 0 ? "    nothing counted: " + Spend.unreportedLine(unreported) + ", and CodeZaiku does not guess them"
                            : "    no token usage reported yet (local drives report it too — after the first turn)");
                } else {
                    io.println(String.format("    this session: %,d prompt + %,d completion = %,d tokens", pt, ct, pt + ct));
                    SavedModels.Entry priced = entry != null ? entry : SavedModels.choose(driveUrl, model).entry();
                    if (priced.prices() != null) io.println("    since this model was chosen: " + Spend.usageLine(chatUsage, priced.cost(chatUsage), true) + " at " + priced.describe() + "'s prices");
                    else io.println("    (a metered drive bills these; `codezaiku model set <name> --prices in/out` puts a price on them)");
                    if (unreported > 0) io.println("    since this model was chosen, " + Spend.unreportedLine(unreported) + ": they are not in these figures, so the figures are less than what was used");
                }
                // through a router: who served this model's requests since it was chosen
                String servedBy = Spend.servedLine(DriveClient.servedBy(chatUsage));
                if (!servedBy.isEmpty()) io.println("    since this model was chosen, " + servedBy);
                if (lastContextWindow > 0 && lastPromptTokens > 0) {
                    int pct = (int) Math.min(100, Math.round(lastPromptTokens * 100.0 / lastContextWindow));
                    io.println(String.format(Locale.ROOT, "    context: %,d / %,d tokens (%d%%)",
                            lastPromptTokens, lastContextWindow, pct));
                }
                Ceiling b = budget;
                if (b != null) {
                    io.println(String.format(Locale.ROOT, "    budget: $%.4f / $%.2f", b.spent(), b.amount()));
                }
            }
            case "/tasks" -> {
                if (arg.isEmpty() || arg.equalsIgnoreCase("list")) {
                    var all = tasks.all();
                    if (all.isEmpty()) { io.println("    no background tasks or schedules this session"); break; }
                    for (ChatTasks.Job j : all) {
                        io.println("    task-" + j.id + "  [" + j.kind.name().toLowerCase(Locale.ROOT) + "]  "
                                + j.state + "  " + j.elapsedText() + "  " + j.label
                                + (j.state == ChatTasks.State.RUNNING || j.kind == ChatTasks.Kind.TIMER ? "" : "  (exit " + j.exit + ")")
                                + (j.outFile == null ? "" : "  → " + j.outFile));
                    }
                    break;
                }
                String[] parts = arg.split("\\s+");
                String sub = parts[0].toLowerCase(Locale.ROOT);
                if (sub.equals("cancel-timers")) {
                    int n = tasks.cancelAllTimers();
                    io.println("    cancelled " + n + " active timer(s)");
                } else if ((sub.equals("status") || sub.equals("tail")) && parts.length >= 2) {
                    int id = parseTaskId(parts[1]);
                    int lines = parts.length >= 3 ? parsePositiveInt(parts[2], 40) : 40;
                    io.println(id <= 0 ? "    usage: /tasks tail <id> [lines]" : tasks.statusDetail(id, lines));
                } else if (sub.equals("kill") && parts.length >= 2) {
                    int id = parseTaskId(parts[1]);
                    io.println(id <= 0 ? "    usage: /tasks kill <id>" : "    " + tasks.kill(id));
                } else {
                    io.println("    usage: /tasks [list | status <id> | tail <id> [lines] | kill <id> | cancel-timers]");
                }
            }
            case "/wakeup" -> {
                if (arg.isEmpty() || arg.equalsIgnoreCase("status")) {
                    io.println("  wakeup: " + wakeupPolicy.statusLine(driveUrl, findLocalWatchdog()));
                } else if (arg.equalsIgnoreCase("auto") || arg.equalsIgnoreCase("on") || arg.equalsIgnoreCase("off")) {
                    WakeupPolicy.Mode m = WakeupPolicy.Mode.parse(arg);
                    wakeupPolicy.mode(m);
                    if (m == WakeupPolicy.Mode.OFF) {
                        int n = tasks.cancelAllTimers();
                        wakeups.clear();
                        io.println("  wakeup: off" + (n > 0 ? " (cancelled " + n + " timer(s))" : ""));
                    } else {
                        wakeupPolicy.noteUserTurn(currentSessionSpendUsd());
                        io.println("  wakeup: " + wakeupPolicy.statusLine(driveUrl, findLocalWatchdog()));
                    }
                } else {
                    io.println("  usage: /wakeup [auto|on|off|status]");
                }
            }
            case "/steps" -> {
                if (arg.equalsIgnoreCase("clear")) {
                    liveSteps.clear();
                    io.println("  checklist cleared");
                } else {
                    io.println(liveSteps.renderTerminal());
                }
            }
            case "/image" -> handleImageSlash(io, arg);
            case "/ledger" -> {
                if (arg.isEmpty() || arg.equalsIgnoreCase("list") || arg.equalsIgnoreCase("summary")) {
                    List<ExperimentLedger.Entry> all = ExperimentLedger.list(root);
                    if (all.isEmpty()) {
                        io.println("  ledger is empty (.codezaiku/ledger.jsonl)");
                    } else {
                        int start = Math.max(0, all.size() - 15);
                        io.println("  ledger (" + all.size() + " entries in " + ExperimentLedger.JSONL_REL + "):");
                        for (int i = all.size() - 1; i >= start; i--) {
                            io.println("    " + ExperimentLedger.formatOneLine(all.get(i)));
                        }
                    }
                } else if (arg.toLowerCase(Locale.ROOT).startsWith("search ")) {
                    String qStr = arg.substring(7).strip();
                    List<ExperimentLedger.Entry> hits = ExperimentLedger.search(root, qStr);
                    if (hits.isEmpty()) io.println("  no ledger entries match: " + qStr);
                    else for (ExperimentLedger.Entry e : hits) io.println("    " + ExperimentLedger.formatOneLine(e));
                } else {
                    io.println("  usage: /ledger [list|summary|search <query>]");
                }
            }
            case "/mode" -> {
                if (arg.isEmpty()) {
                    for (ChatConsent.Mode m : ChatConsent.Mode.values()) {
                        io.println("    " + (m == consent.mode() ? "*" : " ") + " "
                                + String.format("%-10s", m) + m.description());
                    }
                    if (consent.standingCount() > 0) {
                        io.println("  " + consent.standingCount() + " standing answer(s) this session"
                                + " — /forget to clear them");
                    }
                } else {
                    ChatConsent.Mode.parse(arg).ifPresentOrElse(m -> {
                        consent.mode(m);
                        io.println("  " + m + " — " + m.description());
                    }, () -> io.println("  not a mode: " + arg));
                }
            }
            case "/trust" -> {
                var scope = switch (arg.toLowerCase(Locale.ROOT)) {
                    case "project" -> ChatConsent.Scope.PROJECT;
                    case "global" -> ChatConsent.Scope.GLOBAL;
                    default -> null;
                };
                if (scope == null) {
                    io.println("  /trust project   keep this session's answers for this project");
                    io.println("  /trust global    keep them for every project");
                    break;
                }
                int n = consent.trust(scope);
                io.println(n < 0 ? "  could not write the " + arg + " consent file"
                        : "  " + n + " answer(s) now standing for " + arg);
            }
            case "/trusted" -> {
                var all = consent.trusted();
                if (all.isEmpty()) { io.println("  (no standing answers)"); break; }
                for (String l : all) io.println("    " + l);
            }
            case "/onboard" -> {
                if (arg.isEmpty()) { io.println("  /onboard <id> — new session seeded from an old one"); break; }
                var matches = matchSessions(ChatSession.list(root), arg);
                if (matches.size() != 1) {
                    io.println(matches.isEmpty() ? "  no session matching '" + arg + "'"
                            : "  '" + arg + "' is ambiguous — /sessions to list");
                    break;
                }
                ChatSession.load(root, matches.get(0)[0]).ifPresentOrElse(old -> {
                    if (session != null && session.turns() > 0) {
                        if (conversationState != null) session.saveMessages(conversationState.history(), conversationState.checkpoint());
                        session.save();
                    }
                    session = ChatSession.onboardFrom(root, old);
                    conversationState = null;
                    readStamps.clear();
                    conversation = null;
                    conversationOf = null;
                    io.println("  new session, seeded from " + old.id());
                    io.println("  " + session.restate().replace("\n", "\n  "));
                }, () -> io.println("  could not read " + matches.get(0)[0]));
            }
            case "/switch" -> {
                if (arg.isEmpty()) {
                    io.println("  /switch <folder or project name> — move to another project, carrying where this chat got to");
                    List<Path> known = knownProjects();
                    if (!known.isEmpty()) { io.println("  on the list:"); for (Path k : known) io.println("    " + k.getFileName() + "   " + k); }
                    break;
                }
                Path to = resolveProject(arg);
                if (to == null) { io.println("  no such folder, and no project of that name on the list (/switch alone lists them)"); break; }
                if (to.equals(root)) { io.println("  that is this project"); break; }
                switchRemotes = RemoteOutside.attached(root);
                switchActiveRemote = RemoteOutside.active(root);
                switchTo = to;
                io.println("  switching to " + to + "; where this chat got to goes with you");
                return false;
            }
            case "/carry" -> {
                if (arg.isEmpty()) { io.println("  /carry <what to keep in mind> — carried into your next message, once"); break; }
                carry(arg);
                io.println("  carried into your next message");
            }
            case "/handoff" -> {
                if (session == null || session.turns() == 0) {
                    io.println("  (nothing to hand off yet)");
                    break;
                }
                try {
                    session.save();
                    Path f = session.writeHandoff(arg);
                    io.println("  wrote " + f);
                    io.println("  pick it up later with:  codezaiku chat --from " + session.id());
                } catch (IOException e) {
                    io.println("  could not write the handoff: " + e.getMessage());
                }
            }
            case "/forget" -> {
                consent.forget();
                io.println("  standing answers cleared — you will be asked again");
            }
            case "/sessions" -> {
                var all = ChatSession.list(root);
                if (all.isEmpty()) { io.println("  (no earlier sessions in this project)"); break; }
                for (String[] r : all) {
                    io.println(String.format("    %-46s %2s turn(s)  %s", r[0], r[2], r[1]));
                }
                io.println("  /resume <id>   (a unique prefix is enough)");
            }
            case "/resume" -> {
                var all = ChatSession.list(root);
                if (arg.isEmpty() && all.isEmpty()) {
                    io.println("  (no earlier sessions in this project)");
                    break;
                }
                // No argument means the most recent, which is what someone reopening a laptop wants
                // nine times out of ten.
                final String want = arg.isEmpty() ? all.get(0)[0] : arg;
                var matches = matchSessions(all, want);
                if (matches.isEmpty()) {
                    io.println("  no session starting with '" + want + "' — /sessions to list them");
                } else if (matches.size() > 1) {
                    // Never guess between two. Resuming the wrong conversation is worse than asking.
                    io.println("  '" + want + "' matches " + matches.size() + " sessions:");
                    for (String[] r : matches) io.println("    " + r[0]);
                } else {
                    ChatSession.load(root, matches.get(0)[0]).ifPresentOrElse(loaded -> {
                        if (session != null && session.turns() > 0) {
                            if (conversationState != null) session.saveMessages(conversationState.history(), conversationState.checkpoint());
                            session.save();
                        }
                        session = loaded;
                        conversation = new PathScope.Job();
                        conversationOf = session;
                        readStamps.clear();
                        var saved = loaded.loadMessages();
                        if (saved.isPresent() && (!saved.get().history().isEmpty() || saved.get().checkpoint() != null)) {
                            var sm = saved.get();
                            conversationState = new FamiliarLoop.Carried(
                                    FamiliarLoop.normalizeForProvider(sm.history()),
                                    sm.checkpoint() == null ? "" : sm.checkpoint(),
                                    List.of(), List.of(), List.of(), Set.of(), null,
                                    List.of(), List.copyOf(loaded.files()));
                            io.println("  resumed " + loaded.id() + "  (" + loaded.turns() + " turn(s), "
                                    + sm.history().size() + " message(s) restored)");
                        } else {
                            conversationState = null;
                            io.println("  resumed " + loaded.id() + "  (" + loaded.turns() + " turn(s))");
                        }
                        String st = loaded.restate();
                        if (!st.isBlank()) io.println("  " + st.replace("\n", "\n  "));
                    }, () -> io.println("  could not read " + matches.get(0)[0]));
                }
            }
            case "/plan" -> {
                if (arg.equalsIgnoreCase("on")) planMode = PlanMode.on;
                else if (arg.equalsIgnoreCase("off")) planMode = PlanMode.off;
                else if (arg.equalsIgnoreCase("auto")) planMode = PlanMode.auto;
                else if (!arg.isEmpty()) { io.println("  /plan auto|on|off"); break; }
                io.println("  plan: " + switch (planMode) {
                    case auto -> "auto — before an ask that builds or changes things, you see the plan and say go";
                    case on -> "on — every turn starts with a plan you approve";
                    case off -> "off — no plan step";
                });
            }
            case "/thinking" -> {
                if (arg.equalsIgnoreCase("on")) showThinking = true;
                else if (arg.equalsIgnoreCase("off")) showThinking = false;
                else if (!arg.isEmpty()) { io.println("  /thinking on|off"); break; }
                io.println("  thinking: " + (showThinking ? "shown (labelled and dimmed)" : "hidden"));
            }
            case "/logging" -> {
                if (arg.isEmpty()) {
                    io.println("  /logging off|error|warn|info|debug   what reaches the screen");
                    if (logs.file() != null) io.println("  the file always gets everything: " + logs.file());
                    break;
                }
                String r = logs.console(arg);
                io.println("  " + (r == null ? "not a level: " + arg + "  (off|error|warn|info|debug)" : r));
            }
            case "/sessionid" -> {
                // The join point for a diagnosis: the id names the session files, the log file names
                // the run, and the id is logged INTO the file when the session starts.
                io.println("  session: " + (session == null ? "(no session yet — say something first)"
                        : session.id()));
                if (logs.file() != null) io.println("  run log: " + logs.file());
            }
            case "/effort" -> {
                if (arg.isEmpty()) {
                    io.println("  effort: " + (sessionEffort == null || sessionEffort.isBlank() ? "default" : sessionEffort)
                            + "  (/effort default|off|on|low|medium|high)");
                    break;
                }
                String res = modelControl.executeSwitch(new ChatModelControl.SwitchRequest(
                        "configure", null, null, arg, null, null, null, false,
                        null, null, null, null, null, null, null, null, null), true);
                io.println("  " + res);
            }
            case "/web" -> {
                if (arg.isEmpty() || arg.equalsIgnoreCase("status")) {
                    io.println("  web: " + webBackendSummary());
                } else if (arg.equalsIgnoreCase("on")) {
                    webOverride = true;
                    if (Auto.isPrivate(root)) {
                        io.println("  warning: this project is marked private (.codezaiku/private) — web search queries leave your machine");
                    }
                    io.println("  web: " + webBackendSummary());
                } else if (arg.equalsIgnoreCase("off")) {
                    webOverride = false;
                    io.println("  web: " + webBackendSummary());
                } else if (arg.equalsIgnoreCase("auto") || arg.equalsIgnoreCase("default")) {
                    webOverride = null;
                    io.println("  web: " + webBackendSummary());
                } else {
                    io.println("  usage: /web [on|off|status|auto]");
                }
            }
            case "/analyze" -> handleAnalyzeSlash(arg);
            case "/skill", "/skills" -> handleSkillSlash(io, arg);
            case "/agents", "/agent" -> handleAgentsSlash(io, arg);
            case "/model" -> {
                if (arg.isEmpty()) {
                    io.println("  drive " + driveUrl + "  model " + model
                            + (entry == null || entry.name().isBlank() ? "" : "  (" + entry.name() + ")")
                            + (sessionEffort == null || sessionEffort.isBlank() ? "" : "  effort=" + sessionEffort));
                    for (SavedModels.Entry e : SavedModels.all().values()) if (!e.name().equals(SavedModels.DEFAULT)) io.println("    " + e.line());
                    io.println("  /model <saved|auto|provider id|url [id]> — switch model/endpoint for this session");
                    io.println("  /model effort [default|off|on|low|medium|high] — show or set session reasoning effort");
                    io.println("  /model local [list|load <row|gguf>|unload] — inspect, load, or unload local ModelServer");
                    io.println("  /model save <name> · /model default      — save active model or make it persistent default");
                    break;
                }
                String[] parts = arg.split("\\s+");
                String sub = parts[0].toLowerCase(Locale.ROOT);
                if (sub.equals("role")) {
                    if (parts.length < 2 || parts[1].equalsIgnoreCase("list")) {
                        for (var e : ModelRoles.allConfigured().entrySet()) {
                            String val = e.getValue().isEmpty() ? "(auto)" : e.getValue();
                            SavedModels.Entry res = ModelRoles.resolve(e.getKey(), root);
                            String eff = res == null ? "" : "  -> " + res.name() + " (" + res.model() + ")";
                            io.println(String.format(Locale.ROOT, "  %-10s %-14s%s", e.getKey(), val, eff));
                        }
                    } else if (parts.length >= 3) {
                        try {
                            ModelRoles.set(parts[1], parts[2]);
                            String cur = ModelRoles.configured(parts[1]);
                            io.println("  role " + parts[1].toLowerCase(Locale.ROOT) + " = " + (cur.isEmpty() ? "(auto)" : cur));
                        } catch (IllegalArgumentException | IOException e) {
                            io.println("  ! " + e.getMessage());
                        }
                    } else {
                        io.println("  usage: /model role [list | <director|fast|vision|code|watchdog> <saved-name|clear>]");
                    }
                    break;
                }
                if (sub.equals("effort")) {
                    if (parts.length < 2) {
                        io.println("  effort: " + (sessionEffort == null || sessionEffort.isBlank() ? "default" : sessionEffort));
                    } else {
                        String res = modelControl.executeSwitch(new ChatModelControl.SwitchRequest(
                                "configure", null, null, parts[1], null, null, null, false,
                                null, null, null, null, null, null, null, null, null), true);
                        io.println("  " + res);
                    }
                    break;
                }
                if (sub.equals("local")) {
                    String verb = parts.length > 1 ? parts[1].toLowerCase(Locale.ROOT) : "list";
                    switch (verb) {
                        case "list", "status" -> {
                            for (String l : ModelServer.modelsSummary().stripTrailing().split("\n")) io.println("  " + l);
                        }
                        case "unload", "stop" -> io.println("  " + modelControl.executeSwitch(
                                ChatModelControl.SwitchRequest.ofAction("unload_local", null, null), true));
                        case "load" -> {
                            String rest = arg.replaceFirst("(?i)^local\\s+load\\s*", "").strip();
                            if (rest.isEmpty()) { io.println("  usage: /model local load <row-name|gguf-path>"); break; }
                            io.println("  " + modelControl.executeSwitch(
                                    ChatModelControl.SwitchRequest.ofAction("load_local", rest, null), true));
                        }
                        default -> io.println("  usage: /model local [list|load <row|gguf>|unload]");
                    }
                    break;
                }
                if (sub.equals("save")) {
                    if (parts.length < 2) { io.println("  usage: /model save <name>"); break; }
                    String res = modelControl.executeSwitch(new ChatModelControl.SwitchRequest(
                            "save", null, null, sessionEffort, null, null, parts[1], false,
                            null, null, null, null, null, null, null, null, null), true);
                    io.println("  " + res);
                    break;
                }
                if (sub.equals("default")) {
                    try {
                        Config.set("CODEZAIKU_DRIVE", driveUrl);
                        Config.set("CODEZAIKU_MODEL", model);
                        modelsRevision.incrementAndGet();
                        io.println("  default drive = " + driveUrl + "  model = " + model);
                    } catch (IOException e) {
                        io.println("  ! could not write config: " + e.getMessage());
                    }
                    break;
                }
                String target = parts[0];
                String explicitModel = parts.length > 1 ? parts[1] : null;
                String res = modelControl.executeSwitch(
                        ChatModelControl.SwitchRequest.ofAction("switch", target, explicitModel), true);
                io.println("  " + res);
            }
            case "/undo" -> {
                if (arg.equalsIgnoreCase("remote")) {
                    String what = RemoteOutside.undoLastRemoteEdit(root);
                    io.println("  " + what);
                    if (what.startsWith("restored ") || what.startsWith("removed created file ")) {
                        String undoNote = "The user undid the last remote file edit — " + what;
                        pendingUndoNote = pendingUndoNote == null ? undoNote : pendingUndoNote + "\n" + undoNote;
                        if (session != null) {
                            session.decided("the user undid the last remote edit — " + what);
                            session.save();
                        }
                    }
                    break;
                }
                int n = 1;
                if (!arg.isEmpty()) {
                    try { n = Integer.parseInt(arg); }
                    catch (NumberFormatException e) { io.println("  /undo [n|remote] — n is a number of turns"); break; }
                }
                String what = journal.undo(n);
                io.println("  " + what);
                if (what.startsWith("rewound")) {
                    // Files roll back; the conversation does not pretend. The model is TOLD on the
                    // next turn, the same way a denial is an observation — its next turn must not
                    // reason from edits that no longer exist.
                    String undoNote = "The user undid the last " + n + " step(s) — " + what;
                    pendingUndoNote = pendingUndoNote == null ? undoNote : pendingUndoNote + "\n" + undoNote;
                    if (session != null) {
                        session.decided("the user undid the last " + n + " step(s) — " + what);
                        session.save();
                    }
                }
            }
            case "/diff" -> {
                if (!gitRepo()) { io.println("  (not a git repository)"); break; }
                for (String l : diffLines(root)) io.println("  " + l);
            }
            case "/test" -> {
                var v = ProjectTests.verdict(root);
                String verdictLine = !v.ran() ? "no test suite ran"
                        : (v.passed() ? "PASS" : "FAIL")
                          + (v.passedCount() != null ? " — " + v.passedCount() + " passed" : "")
                          + (v.failedCount() != null && v.failedCount() > 0 ? ", " + v.failedCount() + " failed" : "");
                io.println("  " + verdictLine);
                if (session != null) { session.verdict(verdictLine); session.save(); }
            }
            case "/commit" -> {
                if (!gitRepo()) { io.println("  (not a git repository)"); break; }
                String msg = !arg.isEmpty() ? arg
                        : "chat: " + (session != null ? ChatSession.oneLine(session.title()) : "session changes");
                io.println("  git add -A && git commit -m \"" + msg + "\"");
                String a = io.readLine("  commit? [y/N] > ");
                if (a == null || !a.strip().equalsIgnoreCase("y")) { io.println("  (not committed)"); break; }
                String added = sh("git", "add", "-A");
                String out = added == null ? null : sh("git", "commit", "-m", msg);
                if (out == null) { io.println("  " + gitNotRead("committed")); break; }
                io.println("  " + (out.isBlank() ? "committed" : out.split("\n")[0]));
            }
            case "/note" -> {
                if (arg.isEmpty()) {
                    if (session == null || session.notes().isEmpty()) { io.println("  (no notes)"); break; }
                    for (String x : session.notes()) io.println("    - " + x);
                    break;
                }
                if (session == null) session = ChatSession.start(root, "notes");
                session.note(arg);
                session.save();
                io.println("  noted — it rides in every turn's context, ahead of the derived state");
            }
            case "/unnote" -> {
                if (session == null || arg.isEmpty()) { io.println("  /unnote <the note text>"); break; }
                session.unnote(arg);
                session.save();
                io.println("  removed (if it matched)");
            }
            case "/state" -> {
                if (session == null) { io.println("  (nothing yet)"); break; }
                String s = session.restate();
                io.println(s.isBlank() ? "  (nothing yet)" : "  " + s.replace("\n", "\n  "));
                if (session.dropped() > 0) {
                    io.println("  " + session.dropped() + " entries dropped by the caps — see "
                            + session.stateFile());
                }
            }
            case "/new" -> {
                if (session != null && session.turns() > 0) {
                    if (conversationState != null) session.saveMessages(conversationState.history(), conversationState.checkpoint());
                    session.save();
                }
                session = null;
                conversationState = null;
                readStamps.clear();
                conversation = null;
                conversationOf = null;
                pendingUndoNote = null;
                modelControl.clearSpokenHosts();
                if (outputStore != null) outputStore.clear();
                io.println("  new session");
            }
            default -> io.println("  unknown: " + p[0] + "  (/help)");
        }
        return true;
    }

    /**
     * Switch the session's active model/drive cleanly: validate pricing first if a budget is active,
     * settle spend on the old model, normalize conversation history across provider schemas, bind
     * the new client (including effort and budget), and announce any sandbox change immediately.
     */
    private boolean switchModel(ChatIo io, String newDriveUrl, String newModel, SavedModels.Entry newEntry) {
        return switchModel(io, newDriveUrl, newModel, newEntry, null);
    }

    private boolean switchModel(ChatIo io, String newDriveUrl, String newModel, SavedModels.Entry newEntry,
                                String effortOverride) {
        double[] newPrices = null;
        if (budget != null) {
            try {
                newPrices = Ceiling.pricesFor(newEntry, newModel, newDriveUrl);
            } catch (Ceiling.Unpriced e) {
                io.println("  " + e.getMessage());
                io.println("  (not switching — set prices for this model or run /budget off first)");
                return false;
            }
        }
        if (fullAccess && !SavedModels.hosted(driveUrl) && SavedModels.hosted(newDriveUrl)) {
            String keep = io.readLine("  full-access is on and this model is hosted — keep full-access? [y/N] > ");
            if (keep == null || !(keep.strip().equalsIgnoreCase("y") || keep.strip().equalsIgnoreCase("yes"))) {
                fullAccess = false;
                Sandbox.fullAccess(root, false);
                consent.fullAccess(false);
                if (journal != null) journal.fullAccess(false);
                io.println("  full-access turned off for hosted model");
            }
        }
        settleSpend();
        FamiliarLoop.Carried cs = conversationState;
        if (cs != null) {
            conversationState = new FamiliarLoop.Carried(
                    FamiliarLoop.normalizeForProvider(cs.history()),
                    cs.checkpoint(), cs.planSteps(), cs.planFiles(), cs.reviewFocus(),
                    cs.completedSteps(), cs.doneCheck(), cs.filesModified(), cs.filesRead());
        }
        driveUrl = newDriveUrl;
        model = newModel;
        entry = newEntry;
        String eff = effortOverride != null
                ? (effortOverride.isBlank() ? null : effortOverride.strip())
                : (entry == null || entry.effort() == null || entry.effort().isBlank() ? null : entry.effort().strip());
        sessionEffort = eff;
        drive = new DriveClient(driveUrl, model).effort(sessionEffort);
        if (budget != null) drive.ceiling(budget, newPrices);
        lastContextWindow = 0;
        saySandbox(io);
        return true;
    }

    /** Pause when the session hits its spending limit and ask whether to raise, disable, or stop. */
    private boolean handleBudgetReached(ChatIo io, Ceiling.Reached e) {
        io.println("");
        io.println("  ! " + e.getMessage());
        Ceiling b = budget;
        String label = b != null ? String.format(Locale.ROOT, "$%.2f", b.amount()) : "the";
        while (true) {
            String ans = io.readLine("  Session reached " + label + " budget. [r]aise <amount> / [o]ff / [s]top > ");
            if (ans == null) return false;
            String t = ans.strip();
            String low = t.toLowerCase(Locale.ROOT);
            if (low.isEmpty() || low.equals("s") || low.equals("stop")) {
                io.println("  (stopped at budget)");
                return false;
            }
            if (low.equals("o") || low.equals("off")) {
                budget = null;
                if (drive != null) drive.ceiling(null, null);
                io.println("  budget turned off — continuing");
                return true;
            }
            String numStr = null;
            if (low.startsWith("raise ")) numStr = t.substring(6).strip();
            else if (low.startsWith("r ")) numStr = t.substring(2).strip();
            else if (low.equals("r") || low.equals("raise")) {
                // Keep '[' and ' / ' in the prompt so WebChat.Loop.state() and cz-chat.js keep #ask visible.
                String more = io.readLine("  New budget in USD [amount] / [s]top > ");
                if (more == null) return false;
                String trimmed = more.strip();
                String lowMore = trimmed.toLowerCase(Locale.ROOT);
                if (lowMore.isEmpty() || lowMore.equals("s") || lowMore.equals("stop") || lowMore.equals("cancel")) {
                    io.println("  (stopped at budget)");
                    return false;
                }
                numStr = trimmed;
            } else if (t.matches("\\$?\\d+(\\.\\d+)?")) {
                numStr = t;
            }
            if (numStr != null) {
                if (numStr.startsWith("$")) numStr = numStr.substring(1).strip();
                try {
                    double next = Double.parseDouble(numStr);
                    if (!Double.isFinite(next) || next <= 0) {
                        io.println("  budget must be a positive number");
                        continue;
                    }
                    if (b != null && next <= b.spent()) {
                        io.println(String.format(Locale.ROOT, "  new budget must be above current spend ($%.4f)", b.spent()));
                        continue;
                    }
                    double[] prices = Ceiling.pricesFor(entry, model, driveUrl);
                    if (budget == null) budget = new Ceiling(next);
                    else budget.limit(next);
                    if (drive != null) drive.ceiling(budget, prices);
                    io.println(String.format(Locale.ROOT, "  budget raised to $%.2f — continuing", budget.amount()));
                    return true;
                } catch (NumberFormatException ex) {
                    io.println("  not a number: " + numStr);
                } catch (Ceiling.Unpriced ex) {
                    io.println("  " + ex.getMessage());
                    return false;
                }
            } else {
                io.println("  type r <amount>, o (off), or s (stop)");
            }
        }
    }

    /** Maximum mid-turn model handoffs per user message (prevents switch loops). */
    private static final int MAX_TURN_HANDOFFS = 2;

    /**
     * Trims trailing unanswered user turns and closes any dangling {@code role: "tool"} message (e.g.
     * if Ctrl-C or a drive failure interrupted a mid-turn model handoff before the new model answered)
     * so Turn N+1 never sends {@code tool -> user} or {@code user -> user} to strict chat templates.
     */
    private static ArrayNode closeOpenHistory(ArrayNode history) {
        ArrayNode trimmed = history.deepCopy();
        while (!trimmed.isEmpty() && "user".equals(trimmed.get(trimmed.size() - 1).path("role").asText())) {
            trimmed.remove(trimmed.size() - 1);
        }
        if (!trimmed.isEmpty() && "tool".equals(trimmed.get(trimmed.size() - 1).path("role").asText())) {
            trimmed.addObject().put("role", "assistant").put("content", "(stopped before answering)");
        }
        return trimmed;
    }

    private void closeOpenConversationState() {
        FamiliarLoop.Carried cs = conversationState;
        if (cs == null || cs.history() == null || cs.history().isEmpty()) return;
        String lastRole = cs.history().get(cs.history().size() - 1).path("role").asText();
        if ("tool".equals(lastRole) || "user".equals(lastRole)) {
            ArrayNode closed = closeOpenHistory(cs.history());
            conversationState = closed.isEmpty() ? null : new FamiliarLoop.Carried(
                    closed, cs.checkpoint(), cs.planSteps(), cs.planFiles(), cs.reviewFocus(),
                    cs.completedSteps(), cs.doneCheck(), cs.filesModified(), cs.filesRead());
        }
    }

    private ToolRegistry buildTurnTools(ChatIo io, LspClient lsp, String text, PathScope scope, Narrator narrator) {
        ToolRegistry tools = consent.mode() == ChatConsent.Mode.PLAN
                ? ToolRegistry.readOnly(scope, lsp)
                : ToolRegistry.standard(scope, lsp).withGit(root, true);    // push, fetch and pull requests, done by CodeZaiku on the person's yes
        tools.withRemote(root, consent.mode() == ChatConsent.Mode.PLAN);
        if (RemoteOutside.hasAny(root)) {
            if (consent.mode() != ChatConsent.Mode.PLAN) {
                tools.add(new RemoteBackgroundTool(root, tasks));
            }
            tools.add(new RemoteReadImageTool(root));
            tools.add(new FleetStatusTool(root));
        } else if (!HostFleet.all().isEmpty()) {
            tools.add(new FleetStatusTool(root));
        }
        tools.withoutControlTools();
        if (outputStore != null) {
            tools.add(new ReadOutputTool(outputStore));
        }
        if (tools.find("shell") instanceof ShellTool shellTool) {
            shellTool.liveOutput(io::printToolOut).outputStore(outputStore);
        }
        // Chat-only conversational model control: inspect, switch/load/configure/save/remove, and one-off consult.
        tools.add(new InspectModelsTool(modelControl))
             .add(new SwitchModelTool(modelControl))
             .add(new ConsultModelTool(modelControl));
        // Progressive-disclosure architectural awareness tools ($0 read-only queries + preflight-gated analyze_repo).
        tools.add(new QueryRepoMapTool(root))
             .add(new ImpactOfTool(root))
             .add(new AnalyzeRepoTool(root, () -> budget));
        // Web joins CHAT's registries only — coding/run verbs keep their measured tool set.
        // Enabled when any search backend key, SearXNG, built-in fallback, or /web on is active;
        // cleanly disabled by CODEZAIKU_CHAT_WEB=off or /web off.
        if (webEnabled()) {
            tools.add(new WebSearchTool().focus(text))
                 .add(new WebFetchTool().focus(text));
        }
        if (SubagentRunner.enabledForModel(driveUrl, model)) {
            tools.add(new SubagentTool(subagents, tasks, root, driveUrl, model, budget,
                    consent.mode() == ChatConsent.Mode.PLAN))
                 .add(new SubagentMessageTool(subagents));
        }
        tools.add(new ReadImageTool(scope))
             .add(new ReadDocumentTool(scope))
             .add(new ManageTaskTool(tasks, consent.mode() == ChatConsent.Mode.PLAN))
             .add(new UpdateStepsTool(liveSteps))
             .add(new LedgerTool(root, consent.mode() == ChatConsent.Mode.PLAN));
        if (consent.mode() != ChatConsent.Mode.PLAN) {
            tools.add(new ContactSheetTool(scope));
        }
        if (SubagentRunner.enabledForModel(driveUrl, model)
                || "ui-designer".equalsIgnoreCase(activeSkill)
                || "ui-critic".equalsIgnoreCase(activeSkill)) {
            tools.add(new UiInspectTool(root))
                 .add(new UiCritiqueTool(root, scope));
        }
        if (libraryRegistry.hasAnyBackend() || "rz-researcher".equalsIgnoreCase(activeSkill)) {
            List<Tool> rz = consent.mode() == ChatConsent.Mode.PLAN
                    ? RzTools.shelfOnly(libraryRegistry)
                    : RzTools.all(libraryRegistry, tasks);
            for (Tool t : rz) tools.add(t);
        }
        if (consent.mode() != ChatConsent.Mode.PLAN) {
            tools.add(new RememberTool(memory));
            if (Sandbox.commandsRun(root)) tools.add(new RunBackgroundTool(tasks));
            tools.add(new ScheduleTool(tasks, scope));
            tools.add(new DelegateTool(tasks, root, driveUrl, model, budget));
        }
        for (var mc : mcpClients) {
            if (consent.mode() == ChatConsent.Mode.PLAN) break;
            try {
                for (var rt : mc.listTools()) {
                    tools.add(new McpBridgeTool(mc, rt));
                }
            } catch (Exception e) {
                io.println("  ! mcp: " + mc.serverName() + " tools/list failed: " + e.getMessage());
            }
        }
        tools.listener(narrator);
        return tools;
    }

    private String buildStandingContext(String mapBlock, String approvedPlan) {
        StringBuilder standing = new StringBuilder();
        String memRecall = memory.recall();
        if (!memRecall.isEmpty()) standing.append(memRecall);
        String agreements = workingAgreements();
        if (!agreements.isEmpty()) standing.append(agreements);
        if (!session.notes().isEmpty()) {
            standing.append("[notes from the person (authoritative)]\n");
            for (String n : session.notes()) standing.append("  - ").append(n).append('\n');
            standing.append('\n');
        }
        if (!extraDirs.isEmpty()) {
            standing.append("[extra directories explicitly allowed by the person: ");
            List<String> dirStrs = new ArrayList<>();
            for (Path d : extraDirs) dirStrs.add(d.toString());
            standing.append(String.join(", ", dirStrs)).append("]\n\n");
        }
        if (fullAccess) {
            standing.append("[full-access mode active: local commands run unsandboxed on this host and file tools can reach paths outside the project root]\n\n");
        }
        if (RemoteOutside.hasAny(root)) {
            List<String> remotes = RemoteOutside.attached(root);
            String activeR = RemoteOutside.active(root);
            String remoteTools = consent.mode() == ChatConsent.Mode.PLAN
                    ? "remote_exec (read-only), remote_read"
                    : "remote_exec, remote_read, remote_edit, remote_write, remote_transfer";
            standing.append("[attached remote hosts: ")
                    .append(String.join(", ", remotes))
                    .append("; active default: ").append(activeR == null ? remotes.get(0) : activeR)
                    .append(" — use ").append(remoteTools).append("]\n\n");
        } else if (!fullAccess) {
            standing.append("[environment: local shell runs inside a project sandbox without your SSH keys (~/.ssh). ")
                    .append("When the user asks to SSH into or manage a remote machine, tell them to attach it with ")
                    .append("`/remote add <host>` (which enables brokered remote_exec, remote_read, remote_edit, ")
                    .append("remote_write, and remote_transfer without exposing SSH keys to the sandbox), or ")
                    .append("`/full-access on` for unrestricted local shell access.]\n\n");
        }
        standing.append("[active session model: ").append(model == null || model.isBlank() ? "(default)" : model)
                .append(" @ ").append(driveUrl)
                .append(SavedModels.hosted(driveUrl) ? " (hosted)" : " (local)");
        if (sessionEffort != null && !sessionEffort.isBlank()) standing.append(" · effort=").append(sessionEffort);
        standing.append(" · web=").append(webEnabled() ? "on" : "off")
                .append(" — when the user asks to list, switch, load locally, configure, save, or consult models, use inspect_models, switch_model, or consult_model.]\n\n");
        String analysisCard = AnalysisAwareness.promptCard(root);
        if (!analysisCard.isEmpty()) standing.append(analysisCard).append('\n');
        String gitHead = ExperimentLedger.readGitHead(root);
        if (!gitHead.isEmpty()) {
            standing.append("[workspace revision: ").append(gitHead).append("]\n\n");
        }
        if (!liveSteps.isEmpty()) {
            standing.append("[active plan checklist (survives compaction; update via `update_steps`)]\n")
                    .append(liveSteps.renderTerminal()).append("\n\n");
        }
        String ledgerDigest = ExperimentLedger.promptDigest(root, 10);
        if (!ledgerDigest.isEmpty()) standing.append(ledgerDigest);
        if (tasks != null && tasks.anyRunning()) {
            standing.append("[background tasks/schedules running: use `manage_task` to inspect/tail/kill and `schedule` for timers — never poll with shell sleep]\n\n");
        }
        String pinnedSkill = activeSkill;
        if (pinnedSkill != null && !pinnedSkill.isBlank()) {
            SkillRegistry.find(root, pinnedSkill).ifPresent(s -> standing.append(s.toPromptBlock()).append('\n'));
        }
        List<Skill> availableSkills = SkillRegistry.list(root);
        if (!availableSkills.isEmpty() && SubagentRunner.enabledForModel(driveUrl, model)) {
            standing.append("[subagent & specialist skills available: ")
                    .append(String.join(", ", availableSkills.stream().map(Skill::name).toList()))
                    .append(" — use the `subagent` tool with mode='explore'|'research'|'worker' and optional skill='<name>' to offload parallel exploration, UI design, or isolated worktree edits.]\n\n");
        }
        if (!mapBlock.isEmpty()) standing.append(mapBlock).append('\n');
        if (approvedPlan != null && !approvedPlan.isEmpty()) {
            standing.append("[THE PLAN THE PERSON APPROVED — do exactly this; anything not in it, such as installing a package or starting a server, asks first]\n")
                    .append(approvedPlan).append('\n');
        }
        return standing.toString();
    }

    private void turn(ChatIo io, LspClient lsp, Library library,
                      LibraryIndex index, String text) {
        turnOpen.set(true);
        if (session == null) {
            session = ChatSession.start(root, text);
            // Into the RUN LOG, so a log file can always be joined back to its session files.
            LoggerFactory.getLogger(ChatRepl.class)
                    .info("chat session {} in {}", session.id(), root);
        }
        if (conversationOf != session) { conversationOf = session; conversation = new PathScope.Job(); }   // one conversation, one job: a file an earlier turn wrote gives no address
        session.log("user", text);
        session.topic(session.turns() == 0 ? text : null);

        // Detect external changes to previously read files BEFORE @file attachments refresh them.
        String drift = externalDriftNotes();
        // @file: the person names the evidence, the harness injects it. Deterministic context beats
        // hoping the model reads the right file — the house rule about machine-computed evidence,
        // applied to chat — and it saves the read turns, which on a small local drive is the
        // difference between seconds and half a minute to the first useful token.
        String attachments = expandAtFiles(text);
        saySandbox(io);   // the model may have changed since the last message: the tools below are made for the one it is on

        var seen = new LinkedHashSet<String>();
        PathScope[] scopeRef = { new PathScope(root) };
        for (Path extra : extraDirs) scopeRef[0].allowDir(extra);
        scopeRef[0].fullAccess(fullAccess);
        scopeRef[0].job(conversation);
        var streamed = new StringBuilder();
        Narrator narrator = new Narrator(io, seen, consent, journal,
                rel -> recordReadStamp(scopeRef[0], rel),
                () -> { synchronized (streamed) { streamed.setLength(0); } },
                () -> RemoteOutside.active(root));
        ToolRegistry tools = buildTurnTools(io, lsp, text, scopeRef[0], narrator);
        Ticker ticker = new Ticker(io, narrator);
        narrator.ticker(ticker);

        String digest = tasks == null ? "" : tasks.digestInto();
        String refused = LibraryBridge.refusedOnce(LibraryBridge.keptHere());   // a library that refuses CodeZaiku is said once, not at every turn
        if (!refused.isEmpty()) io.println("  " + refused);
        String stacks = LibraryBridge.push(text, 4);
        String mapBlock = brief == null ? ""
                : "RESEARCH REFINE MODE — you are The Librarian helping the person write a research brief on: "
                  + brief.topic() + "\nTHE BRIEF SO FAR:\n" + brief.render()
                  + "\nYOUR JOB THIS TURN: orient and refine, never research in depth. First use what the LIBRARY block above holds "
                  + "(say so if it holds nothing). If the topic is unfamiliar or ambiguous, run ONE or TWO general web searches "
                  + "(an encyclopedia-level overview is enough) to make sure you and the person mean the same thing. Then answer "
                  + "briefly and ask ONE clarifying question that sharpens the brief — scope, sub-questions, sources, exclusions, "
                  + "what a good result would contain. Reflect back what you now understand the ask to be. The deep research "
                  + "runs later, from the finished brief.\n";

        // A correction is verified before it is applied (Superpowers' receiving-feedback rule, 2026-10-17): both tested models obeyed
        // corrections and neither looked first. Said as what to do; and the correction itself is written down so it sticks.
        String correction = looksLikeCorrection(text)
                ? "THIS MESSAGE CORRECTS EARLIER WORK. First read the files it concerns and say in one line what you found there; "
                  + "apply the correction where the code shows it applies, and only there; where the correction is unclear or the code "
                  + "does not show what it means, ask one question and change nothing.\n\n" : "";
        if (!correction.isEmpty()) session.decided("Correction from the person: " + firstLine(text));

        // Legacy .md-only resumed sessions (or --from / /onboard) have no structured transcript yet:
        // seed their restatement once into turn 1 so history picks up cleanly.
        String seedPrefix = "";
        if (conversationState == null) {
            String restate = session.restate();
            if (!restate.isBlank()) {
                seedPrefix = restate;
                if (session.turns() > 0) {
                    int window = lastContextWindow > 0 ? lastContextWindow : this.drive.contextWindow();
                    int exchangeChars = Math.max(2_000, (int) (window / 16 * 2.5));
                    seedPrefix += session.lastExchange(exchangeChars);
                }
            }
        }
        String undoBlock = "";
        String undoPending = pendingUndoNote;
        if (undoPending != null) {
            pendingUndoNote = null;
            undoBlock = "[Note: " + undoPending + "]\n\n";
        }
        String userTurn = seedPrefix + undoBlock + drift + attachments + stacks + digest + correction + text;
        abandoned.set(false);
        handoffRequested.set(false);
        // THE PLAN STEP (opt-in via /plan on or /plan auto; off by default).
        String approvedPlan = "";
        if (planMode == PlanMode.on || (planMode == PlanMode.auto && looksLikeBuild(text))) {
            String preStanding = buildStandingContext(mapBlock, "");
            while (true) {
                try {
                    approvedPlan = planStep(io, this.drive, preStanding + userTurn, text, planMode == PlanMode.on);
                    break;
                } catch (Ceiling.Reached e) {
                    if (!handleBudgetReached(io, e)) {
                        turnOpen.set(false);
                        return;
                    }
                }
            }
            if (approvedPlan == null) { turnOpen.set(false); return; }           // the person cancelled the turn at the plan
        }
        consent.plan(approvedPlan);
        String standingContext = buildStandingContext(mapBlock, approvedPlan);

        var thinking = new AtomicBoolean();
        FamiliarLoop.Result result;
        List<VisionAttachments.Attachment> turnUserImages = new ArrayList<>();
        if (!pendingUserImages.isEmpty()) {
            turnUserImages.addAll(pendingUserImages);
            pendingUserImages.clear();
        }
        String currentUserTurn = userTurn;
        boolean continueCarriedMidTurn = false;
        activeTurnHandoffs = 0;
        // research mode: a bounded turn (a few searches, then answer); otherwise the person is the cap
        int turnBudget = brief != null ? Math.min(maxTurns, RESEARCH_TURN_STEPS) : maxTurns;
        try {
        while (true) {
            int priorHistorySize = conversationState == null || conversationState.history() == null
                    ? 0 : conversationState.history().size();
            synchronized (streamed) { streamed.setLength(0); }
            thinking.set(false);
            DriveClient.streamTo(
                    piece -> {
                        // A line break when the voice changes: thinking runs straight into the reply
                        // otherwise, and the seam between them is exactly what a reader needs to see.
                        if (thinking.getAndSet(false)) io.print("\n\n");
                        synchronized (streamed) { streamed.append(piece); }
                        ticker.quiet();               // the answer is arriving; no status line under it
                        io.print(piece);
                    },
                    piece -> {
                        ticker.quiet();
                        if (!showThinking) return;
                        if (!thinking.getAndSet(true)) io.printThinkingStart();
                        io.printThinking(piece);
                    },
                    // A stream that breaks is a failed call: the reply is asked for again whole. What it had shown stays on the screen (a
                    // terminal cannot take printed text back), so it is marked as broken off, and it no longer counts as shown: the answer
                    // that comes is printed once, at the end of the turn, in full. Without this the part shown was taken for the answer
                    // when the answer began with it, and the answer was never printed.
                    partial -> {
                        synchronized (streamed) {
                            int at = streamed.lastIndexOf(partial);
                            if (at >= 0 && at + partial.length() == streamed.length()) streamed.setLength(at);
                        }
                        ticker.quiet();
                        io.println("");
                        io.println("  (the reply broke off here; asking for it again)");
                    });

            FamiliarLoop loop = new FamiliarLoop(this.drive, tools, root, currentUserTurn, turnBudget, library, index)
                    .conversational()
                    .sessionContext(standingContext)
                    .userImages(turnUserImages)
                    .lsp(lsp)
                    .cancelIf(abandoned::get)
                    .handoffIf(() -> handoffRequested.get());
            VisionAttachments.listener(att -> {
                SessionMedia.Item it = media.put(att.label(), att.mediaType(), att.bytes());
                if (it != null && io instanceof WebIo wio) {
                    wio.media(it.token(), it.label());
                }
            });
            if (conversationState != null) {
                if (continueCarriedMidTurn) loop.continueCarried(conversationState);
                else loop.carryOn(conversationState, currentUserTurn);
            }
            // ctrl-C (or SIGINT from a program, with the input a pipe or a file) stops the turn and keeps the conversation: the model's
            // answer in flight is ended and the command running is ended with what it started, so the turn ends within a second or so.
            // Until 0.3.21 the turn went on to the end of the step in flight: a model answering for minutes, or a command that does not
            // end, kept it going until its own time limit.
            try (AutoCloseable ignored = io.onInterrupt(() -> {
                if (abandoned.compareAndSet(false, true)) {
                    io.println("");
                    io.println("  (stopping the turn; press ctrl-C again to quit)");
                    loop.stopNow();
                    ShellTool.stopRunning();
                    RemoteOutside.stopRunning();
                } else {
                    // Twice means leave, the way every other tool behaves. Someone pressing it a second
                    // time has decided the first press did not work, and arguing with them by staying
                    // open is the wrong answer.
                    io.println("  (quitting)");
                    FamiliarMain.endWhatThisProgramStarted(true);   // nothing of the turn left running, .git put back, the session saved, the spend recorded
                    Runtime.getRuntime().halt(130);      // 128 + SIGINT
                }
            })) {
                ticker.start();
                try {
                    result = loop.run();
                } finally {
                    ticker.stop();
                    VisionAttachments.listener(null);
                }
            } catch (Ceiling.Reached e) {
                if (loop.contextWindow() > 0) lastContextWindow = loop.contextWindow();
                if (loop.lastPromptTokens() > 0) lastPromptTokens = loop.lastPromptTokens();
                FamiliarLoop.Carried partial = loop.carried();
                // Preserve completed tool work from earlier steps in this turn without duplicating an unanswered user message.
                if (partial != null && partial.history() != null && partial.history().size() > priorHistorySize + 1) {
                    conversationState = partial;
                    currentUserTurn = "Continue from where we paused after adjusting the budget.";
                }
                DriveClient.streamTo(null);
                if (handleBudgetReached(io, e)) continue;
                closeOpenConversationState();
                session.log("budget", e.getMessage());
                synchronized (turnWriting) { turnOpen.set(false); }
                if (session.turns() > 0) {
                    if (conversationState != null) session.saveMessages(conversationState.history(), conversationState.checkpoint());
                    session.save();
                }
                return;
            } catch (RuntimeException e) {
                // A drive that is down, or a request that will not fit, must not end the conversation —
                // the person can change the rung, or start the server, and carry on.
                closeOpenConversationState();
                io.println("  ! " + e.getMessage());
                session.log("error", String.valueOf(e.getMessage()));
                synchronized (turnWriting) { turnOpen.set(false); }
                return;
            } catch (Exception e) {
                // onInterrupt's close() is declared to throw; nothing here actually does.
                closeOpenConversationState();
                io.println("  ! " + e);
                synchronized (turnWriting) { turnOpen.set(false); }
                return;
            } finally {
                VisionAttachments.listener(null);
                DriveClient.streamTo(null);
            }

            if (loop.contextWindow() > 0) lastContextWindow = loop.contextWindow();
            if (loop.lastPromptTokens() > 0) lastPromptTokens = loop.lastPromptTokens();
            FamiliarLoop.Carried nextState = loop.carried();
            if (abandoned.get() && nextState != null && nextState.history() != null) {
                // Trim trailing unanswered user messages and close any dangling tool output so Turn N+1 never
                // sends user -> user or tool -> user to strict chat templates.
                ArrayNode trimmed = closeOpenHistory(nextState.history());
                if (!trimmed.isEmpty()) {
                    conversationState = new FamiliarLoop.Carried(
                            trimmed, nextState.checkpoint(),
                            nextState.planSteps(), nextState.planFiles(), nextState.reviewFocus(),
                            nextState.completedSteps(), nextState.doneCheck(),
                            nextState.filesModified(), nextState.filesRead());
                } else if (priorHistorySize == 0) {
                    conversationState = null;
                }
            } else if (nextState != null) {
                conversationState = nextState;
            }
            if (!abandoned.get() && handoffRequested.getAndSet(false) && activeTurnHandoffs < MAX_TURN_HANDOFFS) {
                activeTurnHandoffs++;
                if (turnBudget < 1_000_000) turnBudget = Math.max(1, turnBudget - Math.max(1, result.turns()));
                if (conversationState != null) {
                    conversationState = new FamiliarLoop.Carried(
                            FamiliarLoop.normalizeForProvider(conversationState.history()),
                            conversationState.checkpoint(),
                            conversationState.planSteps(), conversationState.planFiles(),
                            conversationState.reviewFocus(), conversationState.completedSteps(),
                            conversationState.doneCheck(), conversationState.filesModified(),
                            conversationState.filesRead());
                }
                scopeRef[0] = new PathScope(root);
                for (Path extra : extraDirs) scopeRef[0].allowDir(extra);
                scopeRef[0].fullAccess(fullAccess);
                scopeRef[0].job(conversation);
                tools = buildTurnTools(io, lsp, text, scopeRef[0], narrator);
                standingContext = buildStandingContext(mapBlock, approvedPlan);
                continueCarriedMidTurn = true;
                io.println("  ↻ handing off to " + model + " @ " + driveUrl + "…");
                continue;
            }
            break;
        }
        } finally {
            activeTurnHandoffs = 0;
        }
        io.println("");
        String continueWith = null;
        if (abandoned.get()) {
            // Say the turn was cut short. A partial result presented as a finished one is how
            // someone ends up believing work happened that did not.
            io.println("(stopped — whatever had already been applied is still applied)");
            // ctrl-C is the pause. What the person types here goes straight into a continuation turn, so a run
            // that is drifting can be steered without starting over ("no server — plain HTML and JS").
            String note = io.readLine("  What should change? (Enter to leave it stopped) > ");
            if (note != null && note.strip().startsWith("/")) queuedLine = note.strip();     // a command, not a note: the main loop runs it
            else if (note != null && !note.isBlank()) continueWith = note.strip();
        }
        // Print the summary UNLESS the stream already showed it — compared by content, not by
        // count. "Anything streamed" was the first rule, and it ate a real answer: a turn that hit
        // the max-turns cap gets a HARNESS-made summary that never streamed, but a few earlier
        // characters had, so the screen went blank exactly when the person most needed to be told
        // what happened.
        String summary = result.summary() == null ? "(no answer)" : result.summary();
        // The 8/8 experience, diagnosed from the operator's real run: a work-shaped ask hit the turn cap
        // mid-fix and the session just... stopped, with nothing saying why or what to do. The cap
        // is fine — a conversational default must not let one ask run forever — but silence at the
        // cap is not. Say it, and say the two ways forward.
        if (summary.startsWith("max turns")) {
            // Only reachable when someone SET a cap — the default is unlimited, because the person
            // watching the turn is the real cap (ctrl-C). Still worth saying the way forward.
            summary = summary + "\n(a cap of " + maxTurns + " was set — say `continue` for another "
                    + maxTurns + " from where it stood; the session carries)";
        }
        String shown;
        synchronized (streamed) { shown = streamed.toString().strip(); }
        if (!shown.isEmpty()) { io.println(""); io.println(""); }   // close the streamed line
        // Symmetric: skip only when one already contains the other's tail. A task_blocked summary
        // carries a "task_blocked: " prefix its streamed reason never had, and the first endsWith
        // check printed both — the reason once streamed, then again inside the summary.
        String sum = summary.strip();
        boolean alreadyShown = !shown.isEmpty()
                && (shown.endsWith(sum) || sum.endsWith(shown) || sum.contains(shown));
        // a stopped turn has said so already ("(stopped — …)"); the loop's own words for it, "cancelled by the host", are not for a person
        boolean stopped = abandoned.get() || AtEnd.ending();
        if (!alreadyShown && !(stopped && sum.startsWith("cancelled by the host"))) io.println(summary);
        io.println("");
        // "done" only when the model finished the turn; "stopped" when the person stopped it; "ended" for the rest (the model answered
        // without acting, the turn limit, a model server that kept failing), whose reason is the line above. All read "done" before.
        io.println("\u001b[2m  " + (stopped ? "stopped" : result.done() ? "done" : "ended") + " · " + narrator.steps() + " step(s) · " + Ticker.elapsed(ticker.startedAt()) + "\u001b[0m");
        io.println("");

        seen.forEach(session::sawFile);
        synchronized (turnWriting) {
            if (turnOpen.compareAndSet(true, false)) {   // not when the program's end wrote it already
                session.turnDone();
                session.log("agent", AtEnd.ending() ? ENDED_IN_TURN : result.summary());
            }
        }
        for (Outbound.Refusal r : tools.refused()) session.log("refused", r.line());   // a request not sent, with the tool, the host and the rule
        if (continueWith != null) {
            GivenAddresses.personSaid(continueWith);
            modelControl.noteUserMessage(continueWith);
            if (conversationState != null) session.saveMessages(conversationState.history(), conversationState.checkpoint());
            session.save();
            turn(io, lsp, library, index, "Continue the work you were doing, with this change: " + continueWith
                    + "\nKeep what is already done and fits; redo only what the change touches.");
            return;
        }
        // the ledger line of a finished turn: what was done, and what the harness's own check said (Superpowers' "Task N: complete
        // (tests: command → result)", 2026-10-17); a resumed session reads it in the restate before anything else
        if (result.done() && result.summary() != null) session.decided(doneLine(result.summary()));
        if (conversationState != null) session.saveMessages(conversationState.history(), conversationState.checkpoint());
        session.save();

        // Refine-mode harvest: ONE classify call proposes how the turn changes the brief; the
        // machine applies it (append/dedupe/remove) — the model never edits the document directly.
        // A failed or unparseable proposal means the brief does not move this turn — never an error.
        if (brief != null && result.summary() != null && !abandoned.get()) {
            try {
                var json = new ObjectMapper();
                var msgs = json.createArrayNode();
                msgs.addObject().put("role", "user").put("content",
                        "You maintain a RESEARCH BRIEF (requirements document) from a conversation.\n\nBRIEF SO FAR:\n"
                        + brief.render()
                        + "\nTHE TURN — the person said:\n" + LibraryBridge.compress(text, 600)
                        + "\nThe librarian answered:\n" + LibraryBridge.compress(result.summary(), 1800)
                        + "\n\nAnswer with a JSON object ONLY describing what the turn CHANGES (omit what it does not): "
                        + "{\"question\": \"the refined research question, one sentence\", \"depth\": \"broad|depth\", "
                        + "\"scope_in\": [..], \"scope_out\": [..], \"sub_questions\": [..], \"sources\": [\"languages or kinds of source wanted\"], "
                        + "\"asks\": [\"specific deliverables the person asked for\"], \"held\": [\"library entry ids already covering part of it\"]}\n"
                        + "Prefix an item with - to remove it. Only what the PERSON established or agreed to — not the librarian's guesses.");
                String raw = drive.classify(msgs, 600);
                int a = raw.indexOf('{'), b = raw.lastIndexOf('}');
                if (a >= 0 && b > a) {
                    int n = brief.apply(json.readTree(raw.substring(a, b + 1)));
                    if (n > 0) io.println("(brief: " + n + " change(s) — /research shows it; /research go when it says what you want)");
                }
            } catch (Exception ignored) {
                // the conversation is the product; the brief is its record, never a blocker
            }
        }
    }

    /** `/research status`: the active jobs, the last ten finished, and how many more there are. */
    /** `/research status`: this patron's jobs on the daemon — the active ones, the last ten finished, unread marked. */
    private void researchStatus(ChatIo io) {
        String notUsable = LibraryBridge.unusable(LibraryBridge.keptHere());
        if (!notUsable.isEmpty()) { io.println("    " + notUsable); return; }
        try {
            var page = LibraryBridge.client().jobs(10, null);
            var read = readJobs();
            int shown = 0;
            for (var j : page.path("active")) { if (statusLine(io, j, read)) shown++; }
            for (var j : page.path("finished")) { if (statusLine(io, j, read)) shown++; }
            long total = page.path("finished_total").asLong(0);
            if (total > page.path("finished").size()) io.println("    … and " + (total - page.path("finished").size()) + " older finished job(s) on the daemon");
            if (shown == 0) io.println("    no research jobs filed from here yet — /research <topic>, then /research go");
            else io.println("    ◆ = landed, not yet read — /research read <J-id> prints it");
        } catch (Exception e) {
            io.println("    ! " + e.getMessage());
        }
    }

    private boolean statusLine(ChatIo io, JsonNode j, Set<String> read) {
        if (!"research".equals(j.path("kind").asText("research"))) return false;
        String id = j.path("job_id").asText("");
        String st = j.path("state").asText("");
        boolean unread = ("done".equals(st) || "failed".equals(st)) && !read.contains(id);
        String q = j.path("question").asText("");
        int cut = q.indexOf('\n');
        io.println("    " + (unread ? "◆ " : "  ") + id + "  " + st + "  " + j.path("elapsed_s").asLong(0) + "s  "
                + LibraryBridge.compress(cut > 0 ? q.substring(0, cut) : q, 90)
                + (j.hasNonNull("investigation") ? "  → " + j.get("investigation").asText() : ""));
        return true;
    }

    /**
     * Before each prompt: mention, once per chat session, every research job of ours that has landed
     * and has NOT been read yet — including ones filed in an earlier chat that finished while nobody
     * was here. The mark is cleared when the result is READ (/research read), never by the mention.
     * The read marks live in CodeZaiku's own home, since the ledger is the daemon's.
     */
    private void reportLanded(ChatIo io) {
        try {
            if (!LibraryBridge.answers()) return;
            var read = readJobs();
            var page = LibraryBridge.client().jobs(20, null);
            for (var j : page.path("finished")) {
                String id = j.path("job_id").asText("");
                if (id.isEmpty() || read.contains(id) || reported.contains(id)) continue;
                reported.add(id);
                String st = j.path("state").asText();
                String q = j.path("question").asText("");
                int cut = q.indexOf('\n');
                io.println("  ◆ research " + id + ("done".equals(st) ? " landed" : " FAILED") + " — "
                        + LibraryBridge.compress(cut > 0 ? q.substring(0, cut) : q, 100));
                if ("done".equals(st) && !j.hasNonNull("investigation")) {
                    // nothing came of it and there is nothing to read, so this is said once; before, it was said at
                    // every start until the person ran /research read on each one (eight of them, 2026-09-18)
                    io.println("    the library refused it at intake, so there is no report to read. Its question is on the library's open questions page.");
                    markRead(id);
                } else if ("done".equals(st)) {
                    io.println("    " + j.get("investigation").asText() + " is in the library.  /research read " + id + " prints it (and marks it read); the library's housekeeping extracts its findings");
                } else {
                    io.println("    " + firstLine(j.path("result").asText("")) + "   (/research read " + id + " marks it read)");
                }
            }
        } catch (Exception ignored) {
            // a notice, never a blocker
        }
    }

    /** `/research read <J-id | I-id>`: the whole result, here, from the daemon. */
    private void researchRead(ChatIo io, String ref) {
        String notUsable = LibraryBridge.unusable(LibraryBridge.keptHere());
        if (!notUsable.isEmpty()) { io.println("    " + notUsable); return; }
        try {
            var client = LibraryBridge.client();
            if (ref.equals("all")) {
                // clear the backlog of notices without printing eight reports
                int n = 0;
                for (var j : client.jobs(50, null).path("finished")) { String id = j.path("job_id").asText(""); if (!id.isEmpty() && !readJobs().contains(id)) { markRead(id); n++; } }
                io.println("    " + n + " finished run(s) marked read; their notices will not show again. /research read <J-id> still prints any of them.");
                return;
            }
            String invId = ref;
            if (ref.startsWith("J-")) {
                JsonNode j = client.job(ref);
                String st = j.path("state").asText();
                if ("done".equals(st) || "failed".equals(st)) markRead(ref);   // read = the notice is spent
                if (!"done".equals(st)) { io.println("    " + ref + " is " + st + (st.equals("failed") ? ": " + firstLine(j.path("result").asText("")) : " — not yet")); return; }
                if (!j.hasNonNull("investigation")) { io.println("    " + ref + " finished but was refused at intake; its summary:"); io.println(j.path("result").asText("")); return; }
                invId = j.get("investigation").asText();
            }
            JsonNode inv = client.get(invId);
            if (inv == null || inv.isNull()) { io.println("    no investigation " + invId); return; }
            io.println("  " + inv.path("id").asText() + "  [" + inv.path("state").asText() + ", by " + inv.path("writer").asText() + "]  " + inv.path("title").asText());
            io.println("");
            io.println(inv.path("body").asText("").strip());
            var fs = inv.path("findings");
            if (fs.isArray() && fs.size() > 0) { var ids = new ArrayList<String>(); for (var f : fs) ids.add(f.asText()); io.println("\n  findings extracted: " + String.join(", ", ids)); }
            else io.println("\n  (no findings extracted yet — the library's housekeeping does that, or `researchzosho settle`)");
        } catch (LibraryException e) {
            io.println("    ! " + e.getMessage() + " [" + e.code + "]");
        } catch (Exception e) {
            io.println("    ! " + e.getMessage());
        }
    }

    // the read marks: one id per line, in CodeZaiku's own home
    private static Path readJobsFile() { return Config.home().resolve("research").resolve("read-jobs.txt"); }
    private static Set<String> readJobs() {
        try { return new HashSet<>(Files.readAllLines(readJobsFile())); } catch (Exception e) { return new HashSet<>(); }
    }
    private static void markRead(String id) {
        try {
            Files.createDirectories(readJobsFile().getParent());
            if (!readJobs().contains(id)) Files.writeString(readJobsFile(), id + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) { }
    }

    private static String firstLine(String s) {
        int i = s.indexOf('\n');
        return ChatSession.oneLine(i < 0 ? s : s.substring(0, i));
    }

    /**
     * Live tool narration. This is the seam ACP already drives, reused rather than reinvented — and
     * it is what makes a 30-second turn watchable without token streaming.
     */
    /**
     * The status line under a working turn: "… thinking · 23 s" between tool calls, "… running shell · 8 s" during
     * one. A daemon thread rewrites it once a second and the terminal clears it before any real output. Off while
     * the answer streams, and gone when the turn ends.
     */
    static final class Ticker {
        private final ChatIo io;
        private final Narrator narrator;
        private volatile boolean on = false, quiet = false;
        private volatile long startedAt = System.nanoTime();
        private Thread thread;

        Ticker(ChatIo io, Narrator narrator) { this.io = io; this.narrator = narrator; }
        long startedAt() { return startedAt; }
        void quiet() { quiet = true; }
        void resume() { quiet = false; }

        void start() {
            startedAt = System.nanoTime();
            on = true; quiet = false;
            thread = new Thread(() -> {
                while (on) {
                    try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                    if (!on || quiet) continue;
                    String tool = narrator.running();
                    long since = tool == null ? startedAt : narrator.runningSince();
                    io.status("  … " + (tool == null ? "thinking" : "running " + tool) + " · " + elapsed(since));
                }
            }, "chat-status");
            thread.setDaemon(true);
            thread.start();
        }

        void stop() {
            on = false;
            if (thread != null) thread.interrupt();
            io.clearStatus();
        }

        static String elapsed(long sinceNanos) {
            long s = (System.nanoTime() - sinceNanos) / 1_000_000_000L;
            return s < 60 ? s + " s" : s < 3600 ? (s / 60) + " min " + (s % 60) + " s" : (s / 3600) + " h " + ((s % 3600) / 60) + " min";
        }
    }

    static final class Narrator implements ToolRegistry.Listener {
        private final ChatIo io;
        private final Set<String> files;
        private final ChatConsent consent;
        private final ChatJournal journal;
        private final Consumer<String> onFileTouched;
        private final Runnable onToolStarted;
        private final Supplier<String> activeRemote;
        private final Map<String, String> callPaths = new ConcurrentHashMap<>();
        private volatile Ticker ticker;

        /** What is running now, for the status line: null between tool calls (the model is thinking). */
        private volatile String running = null;
        private volatile long runningSince = 0;
        private final AtomicInteger steps = new AtomicInteger();
        private final Set<String> changed = new LinkedHashSet<>();
        private final long turnStart = System.nanoTime();
        String running() { return running; }
        long runningSince() { return runningSince; }
        int steps() { return steps.get(); }

        Narrator(ChatIo io, Set<String> files, ChatConsent consent, ChatJournal journal) {
            this(io, files, consent, journal, null, null, null);
        }

        Narrator(ChatIo io, Set<String> files, ChatConsent consent, ChatJournal journal,
                 Consumer<String> onFileTouched, Runnable onToolStarted) {
            this(io, files, consent, journal, onFileTouched, onToolStarted, null);
        }

        Narrator(ChatIo io, Set<String> files, ChatConsent consent, ChatJournal journal,
                 Consumer<String> onFileTouched, Runnable onToolStarted, Supplier<String> activeRemote) {
            this.io = io;
            this.files = files;
            this.consent = consent;
            this.journal = journal;
            this.onFileTouched = onFileTouched;
            this.onToolStarted = onToolStarted;
            this.activeRemote = activeRemote;
        }

        void ticker(Ticker t) { this.ticker = t; }

        /** Consent runs first; narration is what happens once it is allowed. */
        @Override public String permit(String tool, JsonNode args) {
            String denial = consent.permit(tool, args);
            if (denial == null && journal != null) {
                // Pre-images are captured HERE — after consent, before execution — because this is
                // the one moment the old content still exists and the mutation is already allowed.
                // EACH mutating action is its own step, so /undo walks back through what the agent
                // did action by action — the correction the operator asked for — and the label tells the
                // person exactly what each rewound step was.
                if ("write_file".equals(tool) || "edit_file".equals(tool)) {
                    String path = args == null ? null : args.path("path").asText(null);
                    journal.beginStep(ChatConsent.describe(tool, args));
                    journal.preWrite(path);
                } else if ("shell".equals(tool) && !ChatConsent.inspectsForJournal(args)) {
                    journal.beginStep(ChatConsent.describe(tool, args));
                    journal.preShell();
                } else if ("delegate".equals(tool) || ("subagent".equals(tool) && ChatConsent.subagentMutates(args))) {
                    journal.beginStep(ChatConsent.describe(tool, args));
                    journal.notCovered();   // the sub-loop mutates outside turn-level file pre-images
                } else if ("run_background".equals(tool)) {
                    // A background process mutates AFTER the turn ends; no pre-image can cover
                    // that. The step exists so the range says PARTIAL instead of lying.
                    journal.beginStep(ChatConsent.describe(tool, args));
                    journal.notCovered();
                }
            }
            return denial;
        }

        @Override public void started(String callId, String tool, JsonNode args) {
            String path = args != null && args.hasNonNull("path") ? args.get("path").asText() : null;
            boolean remoteTool = tool != null && tool.startsWith("remote_");
            if (path != null && !remoteTool) {
                files.add(path);
                if (callId != null) callPaths.put(callId, path);
            }
            if (onToolStarted != null) onToolStarted.run();
            Ticker t = this.ticker;
            if (t != null) t.resume();   // re-enable the status line when a tool starts after streamed prose
            // Web work narrates its SUBSTANCE (the operator, 2026-09-01: "right now we only know
            // searches and pages are being done") — the query in quotes, the url being read.
            String detail;
            if (remoteTool) {
                String h = args != null && args.hasNonNull("host") ? args.get("host").asText("").strip() : "";
                if (h.isEmpty() && activeRemote != null) {
                    String act = activeRemote.get();
                    if (act != null) h = act;
                }
                String hostTag = "[" + (h.isEmpty() ? "remote" : h) + "]";
                if ("remote_exec".equals(tool)) {
                    String cmd = args != null && args.hasNonNull("command") ? args.get("command").asText("") : "";
                    detail = hostTag + (cmd.isEmpty() ? "" : " " + cmd);
                } else if ("remote_transfer".equals(tool)) {
                    String dir = args != null && args.hasNonNull("direction") ? args.get("direction").asText("") : "";
                    String lp = args != null && args.hasNonNull("local_path") ? args.get("local_path").asText("") : "";
                    String rp = args != null && args.hasNonNull("remote_path") ? args.get("remote_path").asText("") : "";
                    String arrow = "pull".equalsIgnoreCase(dir) ? " <- " : " -> ";
                    detail = hostTag + " " + dir + " " + lp + arrow + rp;
                } else {
                    detail = hostTag + (path == null || path.isEmpty() ? "" : " " + path);
                }
            } else if ("switch_model".equals(tool)) {
                String act = args != null ? args.path("action").asText("switch") : "switch";
                String tgt = args != null ? args.path("target").asText("") : "";
                detail = (act + (tgt.isEmpty() ? "" : " " + tgt)).strip();
            } else if ("consult_model".equals(tool)) {
                detail = args != null ? args.path("target").asText("") : "";
            } else if ("inspect_models".equals(tool)) {
                String pu = args != null ? args.path("probe_url").asText("") : "";
                detail = !pu.isEmpty() ? pu : (args != null && args.path("scan_local").asBoolean(false) ? "scan local" : "");
            } else if ("subagent".equals(tool)) {
                JsonNode batch = args != null ? args.path("tasks") : null;
                if (batch != null && batch.isArray() && !batch.isEmpty()) {
                    detail = "batch (" + batch.size() + " tasks)";
                } else {
                    String m = args != null ? args.path("mode").asText("explore") : "explore";
                    String sk = args != null ? args.path("skill").asText("").strip() : "";
                    String lb = args != null ? args.path("label").asText("").strip() : "";
                    if (lb.isEmpty() && args != null) lb = args.path("task").asText("").strip().replaceAll("\\s+", " ");
                    detail = m + (sk.isEmpty() ? "" : " · " + sk) + (lb.isEmpty() ? "" : " — " + lb);
                }
            } else if ("subagent_message".equals(tool)) {
                String aid = args != null ? args.path("agent_id").asText("").strip() : "";
                String msg = args != null ? args.path("message").asText("").strip().replaceAll("\\s+", " ") : "";
                detail = aid + (msg.isEmpty() ? "" : " — " + msg);
            } else {
                detail = path != null ? path
                        : args != null && args.hasNonNull("command") ? args.get("command").asText()
                        : args != null && args.hasNonNull("query") ? "\"" + args.get("query").asText() + "\""
                        : args != null && args.hasNonNull("url") ? args.get("url").asText() : "";
            }
            if (detail.length() > 100) detail = detail.substring(0, 97) + "...";
            // The leading newline is for streaming: reasoning arrives without a trailing break, and
            // without this the tool line glues onto the middle of a streamed sentence.
            io.println("\n  · " + tool + (detail.isEmpty() ? "" : "  " + detail));
            int n = steps.incrementAndGet();
            runningSince = System.nanoTime();
            running = tool;
            if (n % 10 == 0) {
                // a line to steer by on a long turn: how far, how long, what has changed on disk
                io.println("\u001b[2m    progress · " + n + " steps · " + Ticker.elapsed(turnStart)
                        + (changed.isEmpty() ? "" : " · changed: " + String.join(", ", changed)) + "\u001b[0m");
            }
            if ("write_file".equals(tool) || "edit_file".equals(tool)) { if (path != null) changed.add(path); }
        }

        @Override public void finished(String callId, String tool, String result, boolean failed) {
            running = null;
            String path = callId == null ? null : callPaths.remove(callId);
            if (!failed && path != null && onFileTouched != null
                    && ("read_file".equals(tool) || "write_file".equals(tool)
                            || "edit_file".equals(tool) || "replace_symbol".equals(tool))) {
                onFileTouched.accept(path);
            }
            if (failed) { io.println("    failed" + (result == null || result.isBlank() ? "" : ": " + firstLineOf(result))); return; }
            // one line on what came back, so a step reads as progress rather than a command that vanished
            if ("shell".equals(tool) || "read_file".equals(tool)
                    || "remote_exec".equals(tool) || "remote_read".equals(tool) || "remote_transfer".equals(tool)) {
                if (result != null && !result.isBlank()) {
                    long lines = result.lines().count();
                    io.println("    → " + (lines == 1 ? firstLineOf(result).length() > 100 ? firstLineOf(result).substring(0, 97) + "..." : firstLineOf(result) : lines + " lines"));
                }
                return;
            }
            if ("write_file".equals(tool) || "edit_file".equals(tool)
                    || "remote_edit".equals(tool) || "remote_write".equals(tool)) { io.println("    ✓"); return; }
            if ("web_search".equals(tool)) {
                io.println("    " + searchDigest(result));
            } else if ("web_fetch".equals(tool) && result != null && result.startsWith("source: ")) {
                // the source line already carries url — Title (WebFetchTool adds the page title)
                io.println("    read " + firstLineOf(result.substring("source: ".length())));
            } else if ("web_fetch".equals(tool) && result != null
                    && (result.startsWith("ERROR") || result.startsWith("ALREADY"))) {
                io.println("    " + firstLineOf(result));
            }
        }

        /** "N results — url1 · url2 · url3" (CODEZAIKU_CHAT_SEARCH_URLS urls, default 3), or the
         *  honest failure state: no results / backend degraded. */
        static String searchDigest(String result) {
            if (result == null) return "(no result)";
            if (result.startsWith("SEARCH BACKEND DEGRADED")) return "search backend DEGRADED — retrying differently";
            if (result.startsWith("no results")) return "0 results";
            if (result.startsWith("ALREADY SEARCHED")) return "already searched — needs a different query";
            // both backends emit: "N. Title" then an indented "   url" line per result
            int shown = Config.getInt("CODEZAIKU_CHAT_SEARCH_URLS", 3);
            var urls = new ArrayList<String>();
            int count = 0;
            for (String line : result.split("\n")) {
                if (line.matches("\\d+\\. .*")) count++;
                else if (line.startsWith("   http") && urls.size() < shown) urls.add(line.strip());
            }
            if (count == 0) return firstLineOf(result);
            return count + " result" + (count == 1 ? "" : "s")
                    + (urls.isEmpty() ? "" : " — " + String.join(" · ", urls));
        }

        private static String firstLineOf(String s) {
            int i = s.indexOf('\n');
            String line = (i < 0 ? s : s.substring(0, i)).strip();
            return line.length() > 160 ? line.substring(0, 157) + "..." : line;
        }
    }

    /** Handles {@code /analyze [status|static|quick|standard|deep|focus <topic>|catch-up|diff|ask <q>|lens [slug]]}. */
    private void handleAnalyzeSlash(String arg) {
        String trimmed = arg == null ? "" : arg.strip();
        String[] parts = trimmed.isEmpty() ? new String[]{"status"} : trimmed.split("\\s+", 2);
        String sub = parts[0].toLowerCase(Locale.ROOT);
        String rest = parts.length > 1 ? parts[1].strip() : "";

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        PrintStream psOut = new PrintStream(outBuf, true, StandardCharsets.UTF_8);
        PrintStream psErr = new PrintStream(errBuf, true, StandardCharsets.UTF_8);
        BufferedReader emptyIn = new BufferedReader(new StringReader(""));

        List<String> argv = new ArrayList<>();
        boolean needsConfirm = false;
        switch (sub) {
            case "status", "diff", "lens", "lenses" -> {
                argv.add(sub);
                argv.add(root.toString());
                if (!rest.isEmpty()) argv.add(rest);
            }
            case "ask", "query" -> {
                if (rest.isEmpty()) { io.println("  usage: /analyze ask <question>"); return; }
                argv.add("ask");
                argv.add(root.toString());
                argv.add(rest);
            }
            case "static" -> {
                argv.add(root.toString());
                argv.add("--depth");
                argv.add("static");
                argv.add("--yes");
            }
            case "quick", "standard", "deep" -> {
                argv.add(root.toString());
                argv.add("--depth");
                argv.add(sub);
                if (!rest.isEmpty()) argv.addAll(splitQuotedArgs(rest));
                needsConfirm = true;
            }
            case "focus" -> {
                if (rest.isEmpty()) { io.println("  usage: /analyze focus <preset or question>"); return; }
                argv.add(root.toString());
                argv.add("--focus");
                argv.add(rest);
                needsConfirm = true;
            }
            case "catch-up", "catchup" -> {
                argv.add(root.toString());
                argv.add("--catch-up");
                if (rest.isEmpty()) {
                    argv.add("--depth");
                    argv.add("static");
                    argv.add("--yes");
                } else {
                    argv.addAll(splitQuotedArgs(rest));
                    needsConfirm = true;
                }
            }
            case "products", "product", "topology" -> {
                argv.add("products");
                if (!rest.isEmpty()) argv.addAll(splitQuotedArgs(rest));
            }
            case "stitch" -> {
                argv.add("stitch");
                if (!rest.isEmpty()) argv.addAll(splitQuotedArgs(rest));
            }
            default -> {
                io.println("  usage: /analyze [status | static | quick | standard | deep | focus <topic> | catch-up | diff | ask <q> | lens [slug] | products | stitch <repos...>]");
                return;
            }
        }

        if (needsConfirm) {
            List<String> previewArgs = new ArrayList<>(argv);
            previewArgs.add("--dry-run");
            int previewCode = AnalyzeCli.run(previewArgs.toArray(new String[0]), emptyIn, psOut, psErr, false, null, budget);
            String preview = outBuf.toString(StandardCharsets.UTF_8).strip();
            String prevErr = errBuf.toString(StandardCharsets.UTF_8).strip();
            if (previewCode != 0) {
                io.println("  ! preflight failed: " + (prevErr.isEmpty() ? preview : prevErr));
                return;
            }
            if (!preview.isEmpty()) {
                for (String line : preview.split("\\R")) io.println("  " + line);
            }
            String ans = io.readLine("  Proceed with analysis? [y/N] > ");
            if (ans == null || (!ans.strip().equalsIgnoreCase("y") && !ans.strip().equalsIgnoreCase("yes"))) {
                io.println("  cancelled ($0 spent).");
                return;
            }
            outBuf.reset();
            errBuf.reset();
            argv.add("--yes");
        }

        int code = AnalyzeCli.run(argv.toArray(new String[0]), emptyIn, psOut, psErr, false, null, budget);
        String outStr = outBuf.toString(StandardCharsets.UTF_8).strip();
        String errStr = errBuf.toString(StandardCharsets.UTF_8).strip();
        if (!outStr.isEmpty()) {
            for (String line : outStr.split("\\R")) io.println("  " + line);
        }
        if (code != 0 && !errStr.isEmpty()) {
            for (String line : errStr.split("\\R")) io.println("  ! " + line);
        }
    }

    private void handleSkillSlash(ChatIo io, String arg) {
        String trimmed = arg == null ? "" : arg.strip();
        if (trimmed.isEmpty() || trimmed.equalsIgnoreCase("list")) {
            List<Skill> all = SkillRegistry.list(root);
            if (all.isEmpty()) {
                io.println("  no skills available");
                return;
            }
            io.println("  available skills (active: " + (activeSkill == null ? "none" : activeSkill) + "):");
            for (Skill s : all) {
                String mark = s.name().equals(activeSkill) ? "* " : "  ";
                io.println("  " + mark + s.summaryLine());
            }
            io.println("  use: /skill <name> · /skill show <name> · /skill off");
            return;
        }
        String[] parts = trimmed.split("\\s+", 2);
        String sub = parts[0].toLowerCase(Locale.ROOT);
        if (sub.equals("off") || sub.equals("clear") || sub.equals("none")) {
            activeSkill = null;
            io.println("  active skill cleared");
            return;
        }
        if (sub.equals("show") && parts.length > 1) {
            var found = SkillRegistry.find(root, parts[1]);
            if (found.isEmpty()) {
                io.println("  unknown skill: " + parts[1]);
                return;
            }
            Skill s = found.get();
            io.println("  " + s.summaryLine());
            io.println("  source: " + s.location());
            for (String line : s.body().split("\\R")) io.println("    " + line);
            return;
        }
        var found = SkillRegistry.find(root, trimmed);
        if (found.isEmpty()) {
            io.println("  unknown skill '" + trimmed + "'. Available: "
                    + String.join(", ", SkillRegistry.list(root).stream().map(Skill::name).toList()));
            return;
        }
        activeSkill = found.get().name();
        io.println("  active skill: " + activeSkill + " (" + found.get().description() + ")");
    }

    private void handleAgentsSlash(ChatIo io, String arg) {
        String trimmed = arg == null ? "" : arg.strip();
        if (trimmed.isEmpty() || trimmed.equalsIgnoreCase("list")) {
            List<SubagentRunner.AgentRecord> all = subagents.listRecords();
            if (all.isEmpty()) {
                io.println("  no subagents have run in this session");
                io.println("  tip: ask in chat to delegate parallel exploration, isolated worktree edits, or a ui-designer / verifier subagent");
                return;
            }
            for (SubagentRunner.AgentRecord rec : all) {
                String branchInfo = (rec.result() != null && rec.result().branch() != null)
                        ? "  branch=" + rec.result().branch() + " (" + rec.result().changedFiles().size() + " files)"
                        : "";
                String skillInfo = rec.skill() != null && !rec.skill().isBlank() ? "  skill=" + rec.skill() : "";
                String turnsInfo = rec.result() != null ? "  " + rec.result().turns() + "t" : "";
                io.println("  " + rec.id() + " [" + rec.status() + "] " + rec.mode().id()
                        + skillInfo + "  model=" + rec.model() + turnsInfo + branchInfo + "  — " + rec.label());
            }
            io.println("  commands: /agents show <id> · /agents merge <id> · /agents discard <id>");
            return;
        }
        String[] parts = trimmed.split("\\s+", 2);
        String sub = parts[0].toLowerCase(Locale.ROOT);
        String id = parts.length > 1 ? parts[1].strip() : "";
        if (id.isEmpty()) {
            io.println("  usage: /agents [list | show <id> | merge <id> | discard <id>]");
            return;
        }
        switch (sub) {
            case "show" -> {
                var found = subagents.findRecord(id);
                if (found.isEmpty()) { io.println("  no subagent found: " + id); return; }
                SubagentRunner.AgentRecord rec = found.get();
                if (rec.result() != null) {
                    for (String line : rec.result().digest().split("\\R")) io.println("  " + line);
                } else {
                    io.println("  " + rec.id() + " is currently " + rec.status());
                }
            }
            case "merge" -> {
                WorktreePool.MergeResult mr = subagents.mergeAgent(root, id);
                io.println((mr.ok() ? "  merged " + id + (mr.fastForward() ? " (fast-forward)" : "") + ": " : "  ! ") + mr.message());
            }
            case "discard" -> {
                boolean removed = subagents.discardAgent(root, id);
                io.println(removed ? "  discarded worktree and branch for " + id : "  no active worktree found for " + id);
            }
            default -> io.println("  usage: /agents [list | show <id> | merge <id> | discard <id>]");
        }
    }

    private double currentSessionSpendUsd() {
        Ceiling b = budget;
        if (b != null) return b.spent();
        if (entry != null) {
            try { return entry.cost(chatUsage); } catch (RuntimeException ignored) { }
        }
        return 0.0;
    }

    private SavedModels.Entry findLocalWatchdog() {
        SavedModels.Entry wd = ModelRoles.resolve("watchdog", root);
        if (wd != null && wd.drive() != null && Ceiling.ownNetwork(wd.drive())) return wd;
        return null;
    }

    private void handleRemoteTrustSlash(ChatIo io, String rest) {
        if (rest == null || rest.isBlank()) {
            io.println("  usage: /remote trust <host> [list | add <prefix> | remove <prefix> | role <gpu,mobile,...> | max-temp <C>]");
            return;
        }
        String[] parts = rest.split("\\s+", 3);
        String host = parts[0].strip();
        String verb = parts.length >= 2 ? parts[1].toLowerCase(Locale.ROOT) : "list";
        String val = parts.length >= 3 ? parts[2].strip() : "";
        try {
            switch (verb) {
                case "list" -> {
                    var hp = HostFleet.get(host);
                    if (hp.isEmpty()) { io.println("  no saved fleet profile for " + host); return; }
                    HostFleet.HostProfile p = hp.get();
                    io.println("  host " + p.name() + "  roles=" + String.join(",", p.roles())
                            + (p.maxGpuTempC() > 0 ? "  maxGpuTempC=" + p.maxGpuTempC() : ""));
                    io.println("  trusted prefixes: " + (p.trustedPrefixes().isEmpty() ? "(none)" : String.join(", ", p.trustedPrefixes())));
                }
                case "add" -> {
                    if (val.isEmpty()) { io.println("  usage: /remote trust <host> add <command-prefix>"); return; }
                    HostFleet.HostProfile p = HostFleet.addTrustedPrefix(host, val);
                    io.println("  trusted prefixes on " + p.name() + ": " + String.join(", ", p.trustedPrefixes()));
                }
                case "remove", "rm" -> {
                    if (val.isEmpty()) { io.println("  usage: /remote trust <host> remove <command-prefix>"); return; }
                    HostFleet.HostProfile p = HostFleet.removeTrustedPrefix(host, val);
                    io.println("  trusted prefixes on " + p.name() + ": " + (p.trustedPrefixes().isEmpty() ? "(none)" : String.join(", ", p.trustedPrefixes())));
                }
                case "role", "roles" -> {
                    if (val.isEmpty()) { io.println("  usage: /remote trust <host> role <gpu,mobile,build,...>"); return; }
                    HostFleet.HostProfile cur = HostFleet.get(host)
                            .orElse(new HostFleet.HostProfile(host, List.of("general"), "", 0, List.of(), ""));
                    HostFleet.HostProfile p = HostFleet.upsert(new HostFleet.HostProfile(
                            cur.name(), List.of(val.split("[,\\s]+")), cur.defaultCwd(), cur.maxGpuTempC(), cur.trustedPrefixes(), cur.note()));
                    io.println("  roles on " + p.name() + ": " + String.join(", ", p.roles()));
                }
                case "max-temp" -> {
                    int c = parsePositiveInt(val, -1);
                    if (c <= 0) { io.println("  usage: /remote trust <host> max-temp <celsius>"); return; }
                    HostFleet.HostProfile cur = HostFleet.get(host)
                            .orElse(new HostFleet.HostProfile(host, List.of("gpu"), "", 0, List.of(), ""));
                    HostFleet.HostProfile p = HostFleet.upsert(new HostFleet.HostProfile(
                            cur.name(), cur.roles(), cur.defaultCwd(), c, cur.trustedPrefixes(), cur.note()));
                    io.println("  maxGpuTempC on " + p.name() + " = " + p.maxGpuTempC() + "C");
                }
                default -> io.println("  usage: /remote trust <host> [list | add <prefix> | remove <prefix> | role <roles> | max-temp <C>]");
            }
        } catch (IllegalArgumentException | IOException e) {
            io.println("  ! " + e.getMessage());
        }
    }

    private void handleImageSlash(ChatIo io, String arg) {
        if (arg == null || arg.isBlank()) {
            if (pendingUserImages.isEmpty()) {
                io.println("  usage: /image <path> [prompt]   (attaches a PNG/JPEG/WebP/GIF image to your next message)");
            } else {
                io.println("  queued image(s) for next turn: "
                        + String.join(", ", pendingUserImages.stream().map(VisionAttachments.Attachment::label).toList()));
            }
            return;
        }
        if (arg.equalsIgnoreCase("clear")) {
            pendingUserImages.clear();
            io.println("  cleared queued image attachment(s)");
            return;
        }
        List<String> toks = splitQuotedArgs(arg);
        if (toks.isEmpty()) return;
        String rawPath = toks.get(0);
        if (rawPath.startsWith("~/")) {
            rawPath = System.getProperty("user.home", "") + rawPath.substring(1);
        }
        Path p = Path.of(rawPath);
        if (!p.isAbsolute()) p = root.resolve(p).normalize();
        try {
            SessionMedia.Item item = media.loadUserFile(p, p.getFileName().toString());
            if (item == null) {
                io.println("  ! could not attach image: " + rawPath);
                return;
            }
            if (pendingUserImages.size() >= VisionAttachments.MAX_PER_TURN) pendingUserImages.remove(0);
            pendingUserImages.add(new VisionAttachments.Attachment(item.label(), item.mediaType(), item.bytes()));
            if (io instanceof WebIo wio) wio.media(item.token(), item.label());
            io.println("  attached image: " + item.label() + " (" + item.mediaType() + ", " + item.bytes().length + " bytes)");
            if (toks.size() > 1) {
                String prompt = arg.substring(arg.indexOf(toks.get(0)) + toks.get(0).length()).strip();
                if (!prompt.isEmpty()) queuedLine = prompt;
            }
        } catch (IllegalArgumentException | IOException e) {
            io.println("  ! " + e.getMessage());
        }
    }

    private void handleFleetSlash(ChatIo io, String arg) {
        Map<String, HostFleet.HostProfile> saved = HostFleet.all();
        List<String> attached = RemoteOutside.attached(root);
        if (saved.isEmpty() && attached.isEmpty()) {
            io.println("  no fleet hosts configured or attached — use `/remote add <host>` and `/remote trust <host> ...`");
            return;
        }
        io.println("  attached remotes: " + (attached.isEmpty() ? "(none)" : String.join(", ", attached)));
        for (HostFleet.HostProfile p : saved.values()) {
            boolean on = attached.stream().anyMatch(a -> a.equalsIgnoreCase(p.name()));
            io.println("  " + (on ? "* " : "  ") + p.name() + "  [" + String.join(",", p.roles()) + "]"
                    + (p.maxGpuTempC() > 0 ? "  maxTemp=" + p.maxGpuTempC() + "C" : "")
                    + (p.trustedPrefixes().isEmpty() ? "" : "  trusted=" + p.trustedPrefixes().size()));
        }
    }

    private void handleWakeup(ChatIo io, LspClient lsp, Library library, LibraryIndex index, ChatTasks.WakeEvent ev) {
        SavedModels.Entry watchdog = findLocalWatchdog();
        WakeupPolicy.Decision dec = wakeupPolicy.evaluate(ev, driveUrl, currentSessionSpendUsd(), budget, watchdog);
        switch (dec.action()) {
            case SUPPRESS -> { /* Passive mode: console notify already printed, digest rides next user turn. */ }
            case PAUSE_FOR_USER -> io.println("  [wakeup paused] " + dec.reason());
            case WAKE_WATCHDOG -> {
                io.println("  ↻ watchdog (" + dec.watchdogEntry().name() + ") checking task-" + ev.taskId() + "…");
                String reply = runWatchdogCheck(dec.watchdogEntry(), ev);
                if (reply == null || reply.toUpperCase(Locale.ROOT).startsWith("ESCALATE:")) {
                    String note = reply == null ? "watchdog could not run; escalating to director" : reply;
                    io.println("  ↑ " + note);
                    runDirectorWakeup(io, lsp, library, index, ev, note);
                } else {
                    io.println("  [watchdog] " + reply);
                }
            }
            case WAKE_DIRECTOR -> runDirectorWakeup(io, lsp, library, index, ev, null);
        }
    }

    private void runDirectorWakeup(
            ChatIo io, LspClient lsp, Library library, LibraryIndex index,
            ChatTasks.WakeEvent ev, String watchdogNote
    ) {
        io.println("  ↻ wakeup (" + ev.kind().name().toLowerCase(Locale.ROOT)
                + " task-" + ev.taskId() + " " + ev.state() + "): " + ev.label());
        StringBuilder msg = new StringBuilder();
        msg.append("[REACTIVE WAKEUP — ").append(ev.kind().name().toLowerCase(Locale.ROOT))
           .append(" task-").append(ev.taskId()).append(" (").append(ev.state()).append(")]\n")
           .append(ev.prompt()).append('\n');
        if (ev.summary() != null && !ev.summary().isBlank()) {
            msg.append("Details: ").append(ev.summary().strip()).append('\n');
        }
        if (watchdogNote != null && !watchdogNote.isBlank()) {
            msg.append("Watchdog note: ").append(watchdogNote.strip()).append('\n');
        }
        turn(io, lsp, library, index, msg.toString().strip());
    }

    private String runWatchdogCheck(SavedModels.Entry watchdog, ChatTasks.WakeEvent ev) {
        try {
            StringBuilder snapshot = new StringBuilder();
            snapshot.append("Wakeup timer/event: ").append(ev.prompt()).append('\n');
            if (tasks != null) {
                for (ChatTasks.Job j : tasks.all()) {
                    snapshot.append("  task-").append(j.id).append(" [").append(j.kind).append("] ")
                            .append(j.state).append(' ').append(j.elapsedText()).append(" — ").append(j.label).append('\n');
                }
            }
            DriveClient wdDrive = new DriveClient(watchdog.drive(), watchdog.model());
            String sys = "You are a lightweight local watchdog monitoring background jobs. "
                    + "If everything is still running normally and needs no action yet, reply with ONE concise status line starting with 'OK:'. "
                    + "If a job finished, failed, stalled, or requires the director model to act or make a decision, reply starting with 'ESCALATE:' followed by the reason.";
            ObjectMapper om = new ObjectMapper();
            ArrayNode msgs = om.createArrayNode();
            msgs.addObject().put("role", "system").put("content", sys);
            msgs.addObject().put("role", "user").put("content", snapshot.toString());
            String text = wdDrive.chat(msgs, om.createArrayNode(), 200, "none").path("content").asText("").strip();
            return text.isEmpty() ? null : text.replaceAll("\\s+", " ");
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static int parseTaskId(String raw) {
        if (raw == null || raw.isBlank()) return -1;
        String s = raw.strip().toLowerCase(Locale.ROOT);
        if (s.startsWith("task-")) s = s.substring(5);
        if (s.startsWith("#")) s = s.substring(1);
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return -1; }
    }

    private static int parsePositiveInt(String raw, int fallback) {
        try {
            int v = Integer.parseInt(raw.strip());
            return v > 0 ? v : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    private static List<String> splitQuotedArgs(String raw) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
                else cur.append(c);
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (Character.isWhitespace(c)) {
                if (!cur.isEmpty()) { out.add(cur.toString()); cur.setLength(0); }
            } else {
                cur.append(c);
            }
        }
        if (!cur.isEmpty()) out.add(cur.toString());
        return out;
    }

}

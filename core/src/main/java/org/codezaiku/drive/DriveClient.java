package org.codezaiku.drive;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.codezaiku.AtEnd;
import org.codezaiku.Config;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import org.codezaiku.drive.aws.AwsCredentials;
import org.codezaiku.drive.anthropic.Claude;
import org.codezaiku.drive.aws.Bedrock;
import org.codezaiku.drive.openai.OpenAI;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
/**
 * Thin client over the llama.cpp drive at :8200 (OpenAI-compatible).
 *
 * <p>When {@code tools} are present we set
 * {@code tool_choice="required"}, which (with {@code --jinja}) structurally forbids prose
 * runaways — the model can only act. The per-turn {@code max_tokens} cap is derived from the
 * live {@code /props} {@code n_ctx} so the output can never overflow the window.
 *
 * <p>The client transforms nothing on the way in or out beyond JSON framing — the loop owns
 * the raw conversation. (RESET §2/§3: do not pre-digest what the model sees.) The ONE exception is
 * malformed-tool-call RECOVERY: when {@code --jinja} 500s on the model's own bad tool-call JSON (a known
 * llama.cpp bug, ggml-org #20359), we re-request the same turn in text mode and salvage the call so a
 * sampling artifact can't spin the run to its turn cap. The recovered message has the normal shape the
 * loop already executes — no downstream change.
 */
public final class DriveClient {
    private static final Logger log = LoggerFactory.getLogger(DriveClient.class);

    private final String baseUrl;
    private final String model;
    /** One HTTP client for every DriveClient: each owns a selector thread and an executor, and a client per instance
     *  leaked threads until a small macOS runner failed with "pthread_create failed (EAGAIN)" (ResearchZosho, 2026-09-14). */
    static { HttpSettings.apply(); }   // before the first client: the pool's idle limit is read once, JVM-wide
    private static final HttpClient SHARED_HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final HttpClient http;
    private final ObjectMapper json = new ObjectMapper();
    /** Requests sent again because the pooled connection they first went down was dead (tests read it). */
    static final AtomicLong STALE_RETRIES = new AtomicLong();

    /**
     * A request that failed because the server had closed the pooled connection while it was idle: nothing of it was answered, so it is
     * sent once more, on a fresh connection. A request the server took and is slow on (a timeout) is not this, and is never sent twice.
     */
    static boolean staleConnection(IOException e) {
        if (e instanceof HttpTimeoutException) return false;
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t.getClass().getSimpleName().equals("ConnectionExpiredException")) return true;
            String m = t.getMessage() == null ? "" : t.getMessage();
            if (m.contains("header parser received no bytes") || m.contains("connection closed locally") || m.contains("Connection reset")
                    || m.contains("Broken pipe") || m.contains("EOF reached while reading")) return true;
        }
        return false;
    }

    /** A model call that was stopped (FamiliarLoop.stopNow): nothing of it is sent again. */
    public static final class Aborted extends RuntimeException {
        public Aborted() { super("the model call was stopped"); }
    }

    /** Set by {@link #abort} for the call in flight; cleared when it is over ({@link #resumeAfterAbort}). */
    private volatile boolean aborted;
    /** The body of the stream being read, which {@link #abort} closes: a read in progress does not notice an interrupt. */
    private volatile InputStream streamInFlight;

    /** Ends the call in flight: the stream being read is closed, and no stream or retry sends the request again. */
    public void abort() {
        aborted = true;
        InputStream s = streamInFlight;
        if (s != null) { try { s.close(); } catch (IOException ignored) { } }
        if (claude != null) claude.abort();
        if (openai != null) openai.abort();
        if (bedrock != null) bedrock.abort();
    }

    /** The next call may go: after a stopped one is over. */
    public void resumeAfterAbort() {
        aborted = false;
        if (claude != null) claude.resumeAfterAbort();
        if (openai != null) openai.resumeAfterAbort();
        if (bedrock != null) bedrock.resumeAfterAbort();
    }

    private void stopIfAborted() { if (aborted || Thread.currentThread().isInterrupted()) throw new Aborted(); }

    private HttpResponse<String> send(HttpRequest req) throws IOException, InterruptedException {
        boolean writes = req.method().equals("POST") && req.uri().getPath().endsWith("/chat/completions");   // a request that makes the model write
        for (int attempt = 1; ; attempt++) {
            Ceiling.Entry entry = inFlight.get();
            long t0 = System.nanoTime();
            boolean[] answered = new boolean[1];
            try {
                return http.send(req, info -> { answered[0] = true; return HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8); });
            } catch (IOException e) {
                if (!answered[0]) SendGate.noAnswer(e, (System.nanoTime() - t0) / 1_000_000);
                // under a ceiling, the send is settled now: nothing when it never reached a server, else at its most
                if (writes) settleOpen(SendGate.neverReached(e) ? Ceiling.Ended.NOTHING_GENERATED : Ceiling.Ended.UNKNOWN);
                if (attempt > 1 || !staleConnection(e)) throw e;
                STALE_RETRIES.incrementAndGet();
                log.info("the connection to {} had been closed while idle, so the request is sent again on a new one ({})", baseUrl, e.getMessage());
                if (writes) sentAgain(entry);
            }
        }
    }

    /** Under a ceiling, a request sent again on a new connection: an entry of its own at the first's most, or not sent ({@link Ceiling.Reached}). */
    private void sentAgain(Ceiling.Entry first) {
        Ceiling c = ceiling;
        if (c == null || first == null) return;
        inFlight.set(c.again(first));
    }
    // Tolerant reader for SALVAGED tool calls (text-mode recovery, below): the re-emitted JSON can still
    // carry single quotes / unescaped control chars / a trailing comma. Mirrors the loop's parseArgs reader.
    private static final ObjectMapper LENIENT = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
            .enable(JsonReadFeature.ALLOW_TRAILING_COMMA)
            .enable(JsonReadFeature.ALLOW_SINGLE_QUOTES)
            .enable(JsonReadFeature.ALLOW_BACKSLASH_ESCAPING_ANY_CHARACTER)
            .build();

    public DriveClient(String baseUrl, String model) {
        this.baseUrl = Config.driveBase(baseUrl);   // a --drive flag gets the same treatment as the setting
        this.model = model;
        this.http = SHARED_HTTP;
        // drive = bedrock: the person's own AWS account, through Converse, instead of an OpenAI-style server
        this.bedrock = Bedrock.is(this.baseUrl)
                ? new Bedrock(Bedrock.settings(this.baseUrl, Config::get, System.getenv())).gate(gate) : null;
        // drive = https://api.anthropic.com: the Claude API in its own format, which has the effort setting and prompt caching
        final String here = this.baseUrl;
        this.claude = Claude.is(this.baseUrl) ? new Claude(this.baseUrl, () -> keyFor(here)).gate(gate) : null;
        // drive = https://api.openai.com: OpenAI's Responses API, the way to its current models (chat completions refuses them tools)
        this.openai = OpenAI.is(this.baseUrl) ? new OpenAI(this.baseUrl, () -> keyFor(here)).gate(gate) : null;
    }

    /** Amazon Bedrock behind this client, or null for every other drive. */
    private final Bedrock bedrock;
    /** The Claude API behind this client, or null for every other drive. */
    private final Claude claude;
    /** OpenAI's own API behind this client, or null for every other drive. */
    private final OpenAI openai;

    /** The effort for this client's working replies when a saved model names one; null reads CODEZAIKU_REASONING_EFFORT. */
    private volatile String effort;
    /** A saved model's own effort, which wins over the setting. Blank or null: the setting. */
    public DriveClient effort(String e) { this.effort = e == null || e.isBlank() ? null : e.strip(); return this; }

    /** OpenRouter provider sort preference ("price", "throughput", "latency"); null reads CODEZAIKU_OPENROUTER_SORT. */
    private volatile String providerSort;
    /** Whether to request OpenRouter Zero Data Retention ({@code provider.zdr=true, data_collection="deny"}). */
    private volatile boolean openRouterZdr;

    public DriveClient providerSort(String s) { this.providerSort = s == null || s.isBlank() ? null : s.strip().toLowerCase(Locale.ROOT); return this; }
    public DriveClient openRouterZdr(boolean on) { this.openRouterZdr = on; return this; }

    /** The run's ceiling on spend ({@code run --max-usd}) and this model's prices for it ({@link Ceiling#FREE} when its calls cost nothing); null: none. */
    private volatile Ceiling ceiling;
    private volatile double[] ceilingPrices;
    /** Characters per prompt token, as the server counted the last request of this drive; 0 until one was counted. */
    private volatile double countedCharsPerToken;
    private volatile int lastRequestChars;

    /** Every call of this drive is held to {@code c}, at {@code prices} per million tokens (in, out, cache read). */
    public DriveClient ceiling(Ceiling c, double[] prices) { this.ceiling = c; this.ceilingPrices = prices; return this; }

    public Ceiling ceiling() { return ceiling; }
    public double[] ceilingPrices() { return ceilingPrices; }

    /** The calls of this drive from now until {@link #lastCallOver} are the run's last, asked for after its end: each request held to what is left of the ceiling, made if it fits. */
    public void lastCallUnderCeiling() { Ceiling c = ceiling; if (c != null) c.lastCall(); }

    /** The run's last call is over ({@link #lastCallUnderCeiling}). */
    public void lastCallOver() { Ceiling c = ceiling; if (c != null) c.lastCallOver(); }

    /** The request of this drive in flight on each thread under a ceiling, until what it cost is settled. */
    private final ThreadLocal<Ceiling.Entry> inFlight = new ThreadLocal<>();

    /**
     * The one place a request of this drive meets the run's ceiling, whichever path made it (a turn, its stream, a decision, the recovery
     * of a malformed call, the one token that loads a model) and whichever API it goes to (this client's own requests, and those of the
     * Claude, OpenAI and Bedrock clients, which call it through {@link #gate}): the body as it is about to be sent, after everything
     * that shapes it (a hosted API's shape, the Messages, Responses or Converse form, a template's own switch from
     * {@code CODEZAIKU_DRIVE_TEMPLATE_KWARGS}), once for every request that goes out, a resend too. The completion limit is read from
     * the body itself ({@code max_tokens}, {@code max_completion_tokens}, {@code max_output_tokens}, {@code inferenceConfig.maxTokens}),
     * the prompt is counted from the body itself ({@link #promptTokensAsCounted}), and a limit the ceiling does not allow is lowered in
     * the body, or the request is not sent ({@link Ceiling.Reached}). So no shaping after this point exists to raise a limit past what
     * was allowed. A request of this thread still open (it went out and its cost never came back) is counted at its most first.
     */
    String sending(String body) {
        Ceiling c = ceiling;
        if (c == null) return body;
        settleOpen(Ceiling.Ended.UNKNOWN);
        ObjectNode read;
        try {
            JsonNode n = json.readTree(body);
            if (!(n instanceof ObjectNode o)) throw new IllegalStateException("a request that is no JSON object cannot be held to the run's ceiling");
            read = o;
        } catch (IOException e) { throw new IllegalStateException("a request that is no JSON object cannot be held to the run's ceiling", e); }
        int asked = limitIn(read);
        if (asked < 0) throw new IllegalStateException("a request without a completion limit cannot be held to the run's ceiling");
        lastRequestChars = nonMediaTextLength(body);
        int floor = Math.max(1, Config.getInt("CODEZAIKU_RUN_CEILING_FLOOR", 4096));
        Ceiling.Entry e = c.open(boundPrices(), promptTokensAsCounted(body, countedCharsPerToken), asked, floor);
        inFlight.set(e);
        lastMaxTokens = e.allowed();
        if (e.allowed() >= asked) return body;
        limitTo(read, e.allowed());
        if (c.firstLowering())
            log.info("the run's ceiling: a call's completion limit is lowered from {} to {} tokens so that its most cost fits what is left "
                    + "(${} of ${} spent); calls go on so while at least {} tokens are left for an answer", asked, e.allowed(),
                    String.format(Locale.ROOT, "%.4f", c.spent()), String.format(Locale.ROOT, "%.4f", c.amount()), Math.min(floor, asked));
        try { return json.writeValueAsString(read); }
        catch (IOException x) { throw new IllegalStateException(x); }
    }

    /** The completion limits a request can carry, in each API's own field. */
    private static final String[] LIMITS = {"max_tokens", "max_completion_tokens", "max_output_tokens"};

    /** The largest completion limit a request carries, in any of the fields an API reads it from; -1 when it carries none. */
    static int limitIn(ObjectNode body) {
        int most = -1;
        for (String f : LIMITS) if (body.path(f).isNumber()) most = Math.max(most, body.path(f).asInt());
        JsonNode converse = body.path("inferenceConfig").path("maxTokens");
        if (converse.isNumber()) most = Math.max(most, converse.asInt());
        return most;
    }

    /** Every completion limit the request carries, held to {@code allowed}. */
    static void limitTo(ObjectNode body, int allowed) {
        for (String f : LIMITS) if (body.path(f).isNumber() && body.path(f).asInt() > allowed) body.put(f, allowed);
        if (body.path("inferenceConfig").path("maxTokens").isNumber() && body.path("inferenceConfig").path("maxTokens").asInt() > allowed)
            ((ObjectNode) body.get("inferenceConfig")).put("maxTokens", allowed);
    }

    /**
     * The request of this thread in flight ends {@code how}: for {@link Ceiling.Ended#UNKNOWN} (it went out and nothing said what it
     * cost: no answer, a broken connection, an answer without usage, an error after generation began) counted at its most.
     */
    private void settleOpen(Ceiling.Ended how) {
        Ceiling.Entry e = inFlight.get();
        if (e == null) return;
        inFlight.remove();
        Ceiling c = ceiling;
        if (c == null || e.settled()) return;
        c.settle(e, how, 0);
        if (how == Ceiling.Ended.UNKNOWN && e.most() > 0)
            log.info("the run's ceiling: a call's cost did not come back; its worst case, ${}, is counted as spent", String.format(Locale.ROOT, "%.4f", e.most()));
    }

    /** The answer to the request of this thread in flight says nothing was generated: it is not counted. */
    private void generatedNothing() { settleOpen(Ceiling.Ended.NOTHING_GENERATED); }

    /**
     * Whether an answer says nothing was generated: any status but a 2xx, except a server error whose body says the model's own output
     * would not parse (llama.cpp's 500 on a malformed tool call), which comes after the model wrote.
     */
    static boolean nothingGenerated(int status, String body) {
        if (status / 100 == 2) return false;
        return !(status >= 500 && looksLikeToolCallParseError(body));
    }

    /** The gate the Claude, OpenAI and Bedrock clients send each request of this drive through: {@link #sending}. */
    private final SendGate gate = new SendGate() {
        @Override public String sending(String body) { return DriveClient.this.sending(body); }
        @Override public void generatedNothing() { DriveClient.this.generatedNothing(); }
    };

    /**
     * The prices the ceiling bounds a call by: every prompt token at the dearer of input and a cache write (a write can be billed above
     * input: the fourth saved price; on the Claude API with none saved, twice the input price, an over-count that keeps the bound true),
     * and the output price. Null for a model whose calls cost nothing.
     */
    private double[] boundPrices() {
        double[] p = ceilingPrices;
        if (p == null) return null;
        return new double[]{Math.max(p[0], writePrice(p)), p[1]};
    }

    /** What a token written to the host's prompt cache costs: the fourth saved price; on the Claude API with none, twice the input price. */
    private double writePrice(double[] p) { return writePrice(p, claude != null); }

    static double writePrice(double[] p, boolean claudeApi) { return p.length > 3 ? p[3] : claudeApi ? 2 * p[0] : p[0]; }

    /** The completion limit the last call of this drive was sent with: the one asked for, or lower under a ceiling. */
    private volatile int lastMaxTokens;
    public int lastMaxTokens() { return lastMaxTokens; }

    /** Inline base64 media payloads (OpenAI data URIs, Anthropic image.source.data, Bedrock bytes). */
    private static final Pattern INLINE_BASE64_MEDIA = Pattern.compile(
            "data:(?:image|audio|video)/[A-Za-z0-9.+_-]+;base64,[A-Za-z0-9+/=\\r\\n]+"
            + "|\"(?:data|bytes)\"\\s*:\\s*\"[A-Za-z0-9+/=]{1024,}\"");

    /** Conservative prompt-token budget per inline image (real vision models bill ~1k–3k tokens, never base64-chars/3). */
    static final long VISION_TOKENS_PER_IMAGE = 4096L;

    /** Character count of {@code text} excluding raw base64 media blobs so vision turns never skew {@code countedCharsPerToken}. */
    static int nonMediaTextLength(String text) {
        if (text == null || text.isEmpty()) return 0;
        Matcher m = INLINE_BASE64_MEDIA.matcher(text);
        int len = text.length();
        while (m.find()) {
            len -= (m.end() - m.start());
        }
        return Math.max(0, len);
    }

    /**
     * The prompt's tokens as counted before a call, on the safe side: three ASCII characters to a token (code and paths are denser than
     * prose, so three is the safe side of the usual four) and two tokens for every other character (a character of Japanese, Chinese or
     * Korean is about one token or more); once this server has counted a request, also its own ratio of characters to tokens with a
     * tenth more; the larger of the two. Inline base64 media payloads are counted at {@link #VISION_TOKENS_PER_IMAGE} per media block
     * rather than as raw base64 text (a 3.5 MB PNG is ~4.7M base64 chars, which previously inflated estimates to 1.7M tokens).
     */
    static long promptTokensAsCounted(String text, double countedCharsPerToken) {
        if (text == null || text.isEmpty()) return 0;
        long ascii = 0, other = 0, textLen = 0, mediaBlocks = 0;
        Matcher m = INLINE_BASE64_MEDIA.matcher(text);
        int pos = 0;
        while (m.find()) {
            int end = m.start();
            for (int i = pos; i < end; ) {
                int cp = text.codePointAt(i);
                if (cp < 128) ascii++; else other++;
                i += Character.charCount(cp);
            }
            textLen += (end - pos);
            mediaBlocks++;
            pos = m.end();
        }
        for (int i = pos; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (cp < 128) ascii++; else other++;
            i += Character.charCount(cp);
        }
        textLen += (text.length() - pos);
        long tokens = (long) Math.ceil(ascii / 3.0) + 2 * other;
        if (countedCharsPerToken > 0 && textLen > 0) {
            tokens = Math.max(tokens, (long) Math.ceil(textLen / countedCharsPerToken * 1.1));
        }
        return tokens + mediaBlocks * VISION_TOKENS_PER_IMAGE;
    }

    /** After a call: what it cost, the host's own figure where the answer carries one, else its tokens at the prices. */
    private void spentUnderCeiling(JsonNode u) {
        Ceiling c = ceiling;
        if (c == null || u == null || !u.isObject()) return;   // no usage: the request stays open, and is counted at its most when it closes
        long prompt = u.path("prompt_tokens").asLong(0);
        if (prompt > 0 && lastRequestChars > 0) countedCharsPerToken = (double) lastRequestChars / prompt;
        double[] p = ceilingPrices;
        double dollars;
        if (p == null) dollars = 0;
        else if (u.path("cost").isNumber()) dollars = u.path("cost").asDouble();
        else {
            long cached = Math.max(u.path("cache_read_input_tokens").asLong(0), u.path("prompt_tokens_details").path("cached_tokens").asLong(0));
            long written = Math.max(0, u.path("cache_creation_input_tokens").asLong(0));   // within prompt_tokens, as the Claude client counts them
            double cacheRead = p.length > 2 ? p[2] : p[0];
            dollars = (Math.max(0, prompt - cached - written) * p[0] + cached * cacheRead + written * writePrice(p)
                    + Math.max(0, u.path("completion_tokens").asLong(0)) * p[1]) / 1e6;
        }
        Ceiling.Entry e = inFlight.get();
        if (e == null) { c.spend(dollars); return; }   // an answer of no request this drive sent under the ceiling: counted all the same
        inFlight.remove();
        c.settle(e, Ceiling.Ended.COUNTED, dollars);
    }
    /** The effort this drive sends, or null when the model's own default is left alone. */
    public String effort() { return effort; }
    /** Tests set this to say whether the drive has a thinking switch; null asks the host. */
    public static volatile Boolean THINKING_SWITCH_FOR_TESTS;
    /**
     * Whether this drive's model has a thinking switch the harness may turn on: through OpenRouter, a model whose list entry takes
     * {@code reasoning} (measured 2026-10-17 on GLM-5.3 and Kimi K3: the switch is the one setting that adds thinking there). Other
     * hosts take an effort level, which is not the same lever, so the answer is no until measured.
     */
    public boolean hasThinkingSwitch() {
        if (THINKING_SWITCH_FOR_TESTS != null) return THINKING_SWITCH_FOR_TESTS;
        if (!openRouter()) return false;
        Set<String> ok = OpenRouterModels.supportedParameters(model);
        return ok == null || ok.contains("reasoning");
    }

    /**
     * Bearer credential for the endpoint, or null when none is configured.
     *
     * <p>Hosted OpenAI-compatible endpoints need one; a local llama.cpp or Ollama does not, and
     * sending an empty header to those is worse than sending nothing. Read per request rather than
     * cached so a key rotated in the environment takes effect without a restart.
     */
    private static String apiKey() {
        String k = Config.get("CODEZAIKU_API_KEY");
        return (k == null || k.isBlank()) ? null : k.trim();
    }

    /**
     * The credential for an endpoint: the key kept for its host ({@code codezaiku model key <host> …}, the setting {@code key.<host>})
     * when there is one; else the one key setting (CODEZAIKU_API_KEY), and only when the endpoint's host is the host of the model server
     * the settings name (CODEZAIKU_DRIVE). Null otherwise. Every key this program sends a model server, a router or a hosted API comes
     * from here. Round 13: the one key went to any address with no key of its own (a saved model, an overseer, a fallback, a drive given
     * with --drive or by an MCP caller), the rule ResearchZosho has had since 2026-09-07.
     */
    public static String keyFor(String endpoint) {
        String resolved = endpoint == null ? null : SavedModels.hostAddress(endpoint);
        // Never hand a hosted API key to a plaintext http:// request (blocks downgrade key theft).
        if (resolved != null && resolved.toLowerCase(Locale.ROOT).startsWith("http://") && SavedModels.hosted(resolved)) {
            return null;
        }
        String host = hostOf(resolved);   // a host word (openai) is its address's host
        if (host == null) return null;
        String own = hostKey(host);
        if (own != null) return own;
        String drive = Config.get("CODEZAIKU_DRIVE");
        if (drive != null && host.equals(hostOf(SavedModels.hostAddress(drive)))) {
            String driveAddr = SavedModels.hostAddress(drive).toLowerCase(Locale.ROOT);
            if (driveAddr.startsWith("https://") && resolved != null && resolved.toLowerCase(Locale.ROOT).startsWith("http://")) {
                return null;
            }
            return apiKey();
        }
        return null;
    }

    /** The key kept for one host, from the setting {@code key.<host>} (dots as in the host name); null when none is kept. */
    public static String hostKey(String host) {
        if (host == null || host.isBlank()) return null;
        String k = Config.get(hostKeySetting(host));
        return k == null || k.isBlank() ? null : k.trim();
    }

    /** The setting that keeps a host's key: {@code CODEZAIKU_KEY_OPENROUTER_AI} for openrouter.ai, written as {@code key.openrouter.ai}. */
    public static String hostKeySetting(String host) { return "CODEZAIKU_KEY_" + host.strip().toLowerCase(Locale.ROOT).replace('.', '_').replace('-', '_').toUpperCase(Locale.ROOT); }

    /** The host of an address, lower case; null for anything that is not one. */
    public static String hostOf(String url) {
        if (url == null) return null;
        try {
            String h = URI.create(url.strip()).getHost();
            return h == null ? null : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    /** Apply the credential, if there is one. Every request to the drive goes through here —
     *  including doctor's health probe and endpoint detection, which live outside this package. */
    public static HttpRequest.Builder auth(HttpRequest.Builder b) {
        return auth(b, keyFor(address(b)));
    }

    /** The decision itself, separated so it can be exercised without the process environment. */
    static HttpRequest.Builder auth(HttpRequest.Builder b, String key) {
        if (key == null || key.isBlank()) return b;          // a local server wants no header at all
        String addr = address(b);
        if (addr.toLowerCase(Locale.ROOT).startsWith("http://") && SavedModels.hosted(addr)) {
            return b;   // never send a hosted API credential over plaintext HTTP
        }
        String k = key.trim();
        if (Claude.is(addr)) return Claude.auth(b, k);  // the Claude API takes its key in a header of its own
        // Accept a key given either bare or already prefixed, because both are in circulation and a
        // doubled "Bearer Bearer sk-..." fails in a way that looks like a bad key rather than a typo.
        return b.header("Authorization", k.regionMatches(true, 0, "Bearer ", 0, 7) ? k : "Bearer " + k);
    }

    /** Where a request is going, read off the request being built; "" when it has no address yet. */
    private static String address(HttpRequest.Builder b) {
        try { return b.copy().build().uri().toString(); } catch (RuntimeException e) { return ""; }
    }

    public ObjectMapper json() {
        return json;
    }

    /** Process-lifetime token counters, for /cost on metered drives. Static on purpose: a chat
     *  session swaps DriveClient instances on /model, and the person's question is "what has this
     *  SESSION spent", not "this client object". */
    public static final AtomicLong SESSION_PROMPT_TOKENS =
            new AtomicLong();
    /**
     * Who wants to know how full the context is after each model call: prompt plus completion tokens of the call
     * just made. Per thread, because an ACP server runs several sessions at once and each one's loop makes its
     * calls on its own thread; a static sink would report one session's usage to another.
     */
    public static final ThreadLocal<IntConsumer> USAGE_SINK = new ThreadLocal<>();

    /** The server's own count of the last request's prompt tokens, 0 until a reply carried one. The loop calibrates its estimate on it. */
    private volatile int lastPromptTokens = 0;
    public int lastPromptTokens() { return lastPromptTokens; }
    /** The last reply's completion tokens and finish reason ("stop", "tool_calls", "length"…): "length" means the reply was cut off at max_tokens. */
    private volatile int lastCompletionTokens = 0;
    private volatile String lastFinishReason = "";
    public int lastCompletionTokens() { return lastCompletionTokens; }
    public String lastFinishReason() { return lastFinishReason; }

    public static final AtomicLong SESSION_COMPLETION_TOKENS =
            new AtomicLong();
    /** Of the prompt tokens, those a server with a prompt cache read from it and wrote to it: they are priced differently. */
    public static final AtomicLong SESSION_CACHE_READ_TOKENS = new AtomicLong(), SESSION_CACHE_WRITTEN_TOKENS = new AtomicLong();

    /** The job this thread works for counts its tokens here: {prompt, cached, written, completion}. Per thread, like the usage sink. */
    private static final ThreadLocal<long[]> COUNT = new ThreadLocal<>();
    public static void countInto(long[] acc) { if (acc == null) COUNT.remove(); else COUNT.set(acc); }
    public static void stopCounting() { COUNT.remove(); }
    /** The array this thread's tokens are counted into now, or null: for a caller that counts a second drive's calls apart and then restores this. */
    public static long[] counting() { return COUNT.get(); }

    /**
     * What a job's token count cannot hold, kept beside it ({@link #countInto}) and found by it, so every job that counts its tokens has
     * this too, an overseer's calls counted apart have theirs, and it goes when the count does: who served each request through a router
     * (provider → requests; through OpenRouter a model is served by one of several providers and the router picks), and how many answers
     * came without token counts from the server, which are counted as nothing rather than guessed.
     */
    private static final class JobTally {
        final Map<String, Integer> servedBy = new LinkedHashMap<>();
        int unreported;
        final List<Call> open = new ArrayList<>();   // calls with the server now, read when the job is settled before they end
    }
    private static final Map<long[], JobTally> TALLY = new WeakHashMap<>();

    /** Who served the requests counted into {@code usage} through a router: provider → requests, the most first; empty when no answer named one. */
    public static Map<String, Integer> servedBy(long[] usage) {
        if (usage == null) return Map.of();
        synchronized (TALLY) { JobTally t = TALLY.get(usage); return t == null ? Map.of() : mostFirst(t.servedBy); }
    }

    /** How many answers counted into {@code usage} came without token counts from the server: their tokens are in no figure. */
    public static int unreported(long[] usage) {
        if (usage == null) return 0;
        synchronized (TALLY) { JobTally t = TALLY.get(usage); return t == null ? 0 : t.unreported + unanswered(t); }
    }

    /** Both, for a record. */
    public record Tally(Map<String, Integer> servedBy, int unreported) { }

    /** Both, and they begin again: for a count that goes on after its record is written (the chat's, at a change of model). */
    public static Tally take(long[] usage) {
        if (usage == null) return new Tally(Map.of(), 0);
        synchronized (TALLY) { JobTally t = TALLY.remove(usage); return t == null ? new Tally(Map.of(), 0) : new Tally(mostFirst(t.servedBy), t.unreported + unanswered(t)); }
    }

    /**
     * A request of a job that is with the model server and whose answer has not been counted. A call stopped by the person before its
     * answer came, and a call still waiting when the program is ended, count as an answer without token counts: the server reported
     * none, so its tokens are in no figure, and the job's record says one is missing. A hosted API bills what it generated before the
     * cut; that number never reaches CodeZaiku.
     */
    private static final class Call {
        final long[] job;
        volatile boolean answered;
        Call(long[] job) { this.job = job; }
    }
    private static final ThreadLocal<Call> CALL = new ThreadLocal<>();

    private static Call callOpens() {
        if (CALL.get() != null) return null;   // a call within a call (the same turn asked again another way): the outer one stands for both
        long[] job = COUNT.get();
        if (job == null) return null;
        Call c = new Call(job);
        CALL.set(c);
        synchronized (TALLY) { TALLY.computeIfAbsent(job, k -> new JobTally()).open.add(c); }
        return c;
    }

    private void callCloses(Call c) {
        if (c == null) return;
        CALL.remove();
        boolean cut = !c.answered && (aborted || Thread.currentThread().isInterrupted());
        synchronized (TALLY) {
            JobTally t = TALLY.get(c.job);
            if (t != null) t.open.remove(c);
            if (cut) TALLY.computeIfAbsent(c.job, k -> new JobTally()).unreported++;
        }
    }

    /** The answer of this thread's call came: counted, with figures or without. */
    private static void answered() { Call c = CALL.get(); if (c != null) c.answered = true; }

    private static int unanswered(JobTally t) { int n = 0; for (Call c : t.open) if (!c.answered) n++; return n; }

    /** This thread's job had an answer without token counts. */
    private static void unreportedForJob() {
        long[] job = COUNT.get();
        if (job != null) synchronized (TALLY) { TALLY.computeIfAbsent(job, k -> new JobTally()).unreported++; }
    }

    private static Map<String, Integer> mostFirst(Map<String, Integer> tally) {
        if (tally == null || tally.isEmpty()) return Map.of();
        List<Map.Entry<String, Integer>> all = new ArrayList<>(tally.entrySet());
        all.sort(Map.Entry.<String, Integer>comparingByValue().reversed());   // a stable sort: providers with as many requests stay in the order they first served
        Map<String, Integer> out = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> e : all) out.put(e.getKey(), e.getValue());
        return Collections.unmodifiableMap(out);
    }

    /**
     * The request header that asks OpenRouter to say how it routed a request. Its documentation ("Router metadata",
     * openrouter.ai/docs/guides/features/router-metadata, and the API reference of a chat completion, read 2026-11-24): with
     * {@code X-OpenRouter-Metadata: enabled} the answer carries {@code openrouter_metadata}, and on a stream it comes on the final chunk
     * before {@code data: [DONE]}; the default is disabled. Without it the documented answer names no provider.
     */
    static final String ROUTER_METADATA = "X-OpenRouter-Metadata";

    /** A request bound for the router asks it to say who served it; a request to any other host is left as it is. */
    private HttpRequest.Builder askWhoServes(HttpRequest.Builder b) { return openRouter() ? b.header(ROUTER_METADATA, "enabled") : b; }

    /**
     * The provider that served a completion, as the router names it in its answer: the endpoint marked selected among
     * {@code openrouter_metadata.endpoints.available} (the same page: "The entry with selected: true is the one that served the
     * request"; its API reference defines {@code EndpointInfo} as provider, model, selected). Null when the answer names none: the
     * reference's schema of an answer and of a stream's chunk has no other field that names a provider (a {@code provider} at the top
     * appears only in the streaming page's example of an error), and an answer replayed from the router's cache carries no metadata.
     * The name is the router's text: kept to one short line of printable characters before it is written anywhere.
     */
    static String whoServed(JsonNode answer) {
        if (answer == null) return null;
        for (JsonNode e : answer.path("openrouter_metadata").path("endpoints").path("available")) {
            if (e.path("selected").asBoolean(false)) { String who = providerName(e.path("provider")); if (who != null) return who; }
        }
        return null;
    }

    private static String providerName(JsonNode n) {
        if (n == null || !n.isTextual()) return null;
        String s = n.asText().replaceAll("[\\p{Cntrl}\\p{Cf}\\p{Zl}\\p{Zp}]+", " ").replaceAll("\\s+", " ").strip();
        if (s.length() > 60) s = s.substring(0, 60).strip();
        return s.isEmpty() ? null : s;
    }

    /** A request this drive sent to the router was served by {@code who}: counted for the job this thread works for. Nothing for any other host, or no name. */
    private String served(String who) {
        if (who == null || !openRouter()) return null;
        long[] job = COUNT.get();
        if (job != null) synchronized (TALLY) { TALLY.computeIfAbsent(job, k -> new JobTally()).servedBy.merge(who, 1, Integer::sum); }
        return who;
    }

    /** Per-request HTTP timeout. Five minutes suits every drive we had — until a 744B with
     *  CPU-resident experts needed 10-20 min per long generation and every call "failed" at
     *  exactly 300s (measured 2026-08-31: 8 identical 5-minute-spaced failures ended the run).
     *  CODEZAIKU_DRIVE_TIMEOUT (seconds) raises it for slow drives. */
    private static Duration driveTimeout() {
        int s = Config.getInt("CODEZAIKU_DRIVE_TIMEOUT", 300);
        return Duration.ofSeconds(Math.max(30, s));
    }

    /** The longest one call may wait, however slow the server: CODEZAIKU_DRIVE_TIMEOUT_MAX (seconds), 30 minutes by default. */
    private static Duration driveTimeoutMax() {
        return Duration.ofSeconds(Math.max(driveTimeout().toSeconds(), Config.getInt("CODEZAIKU_DRIVE_TIMEOUT_MAX", 1800)));
    }

    /** Tokens a second this server generated and read prompt at, from the answers that finished (0 until one has). */
    private volatile double generatedPerSecond = 0, promptPerSecond = 0;
    /** Calls in a row that ran out of time; the next call waits longer. */
    private volatile int timeoutsInARow = 0;
    private volatile Duration lastCallLimit = null;

    public double generatedPerSecond() { return generatedPerSecond; }
    public String baseUrl() { return baseUrl; }
    public Duration lastCallLimit() { return lastCallLimit; }

    /**
     * How long one call may wait. A server that works but slowly (a power-capped GPU, a model on the CPU) needs longer than the default
     * for a long answer: measured 2026-09-29, a 27B on a GPU capped at 130 W made 7.8 tokens a second, every long answer ran past five
     * minutes, and the same request was sent again with the same limit eight times until the run stopped. So the limit is the time
     * this server needs for {@code maxTokens} at the speed it has shown, with room to spare, never less than CODEZAIKU_DRIVE_TIMEOUT;
     * after a call that ran out of time the next one waits twice as long; and none waits longer than CODEZAIKU_DRIVE_TIMEOUT_MAX.
     */
    static Duration callLimit(Duration base, Duration max, double genPerSec, double promptPerSec, int maxTokens, int promptTokens,
                              int timeoutsInARow) {
        double s = base.toSeconds();
        if (genPerSec > 0) {
            double need = maxTokens / genPerSec + (promptPerSec > 0 ? promptTokens / promptPerSec : 0);
            s = Math.max(s, need * 1.25 + 15);
        }
        if (timeoutsInARow > 0) s = Math.max(s, base.toSeconds() * Math.pow(2, Math.min(timeoutsInARow, 10)));
        return Duration.ofSeconds((long) Math.min(Math.max(s, base.toSeconds()), max.toSeconds()));
    }

    /** A picture as a call's time limit and context budget count it: ~1,500 tokens (~4,500 chars), never its raw base64 length. */
    public static final int PICTURE_CHARS = 4_500;

    /** Whether a request's messages carry at least one {@code image_url} content part. */
    public static boolean carriesPicture(JsonNode messages) {
        if (messages == null || !messages.isArray()) return false;
        for (JsonNode m : messages) {
            JsonNode content = m.path("content");
            if (!content.isArray()) continue;
            for (JsonNode part : content) {
                if ("image_url".equals(part.path("type").asText(""))) return true;
            }
        }
        return false;
    }

    /**
     * Effective character count of {@code messages} for context and timeout math: each embedded
     * {@code image_url} counts as {@link #PICTURE_CHARS} instead of its base64 string length
     * (measured in ResearchZosho 2026-11-04: counting raw base64 inflated call timeouts to 15-25 min
     * and caused premature history compaction).
     */
    public static int messagesChars(JsonNode messages) {
        if (messages == null) return 0;
        long chars = 0;
        for (JsonNode m : messages) {
            chars += m.toString().length();
            JsonNode content = m.path("content");
            if (!content.isArray()) continue;
            for (JsonNode part : content) {
                if ("image_url".equals(part.path("type").asText(""))) {
                    chars += PICTURE_CHARS - part.path("image_url").path("url").asText("").length();
                }
            }
        }
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, chars));
    }

    /** Effective request character count for HTTP timeout math (images counted as {@link #PICTURE_CHARS}). */
    static int promptChars(ObjectNode body, int rawPayloadLength) {
        long chars = rawPayloadLength;
        for (JsonNode m : body.path("messages")) {
            JsonNode content = m.path("content");
            if (!content.isArray()) continue;
            for (JsonNode part : content) {
                if ("image_url".equals(part.path("type").asText(""))) {
                    chars += PICTURE_CHARS - part.path("image_url").path("url").asText("").length();
                }
            }
        }
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, chars));
    }

    /** Builds a standard OpenAI-compatible {@code image_url} content block accepted by every CodeZaiku drive adapter. */
    public static ObjectNode imageUrlPart(ObjectMapper j, String mediaType, byte[] bytes) {
        ObjectNode part = j.createObjectNode();
        part.put("type", "image_url");
        String dataUrl = "data:" + mediaType + ";base64," + Base64.getEncoder().encodeToString(bytes);
        part.putObject("image_url").put("url", dataUrl);
        return part;
    }

    private Duration callLimit(int maxTokens, int requestChars) {
        Duration d = callLimit(driveTimeout(), driveTimeoutMax(), generatedPerSecond, promptPerSecond, maxTokens,
                requestChars / 3, timeoutsInARow);
        lastCallLimit = d;
        return d;
    }

    /** One finished answer: what it shows of the server's speed. llama.cpp reports it; otherwise the answer's tokens over the wait. */
    private void noteSpeed(JsonNode parsed, long nanos) {
        JsonNode t = parsed.path("timings");
        double gen = t.path("predicted_per_second").asDouble(0), prompt = t.path("prompt_per_second").asDouble(0);
        if (gen <= 0 && nanos > 0 && lastCompletionTokens > 0) gen = lastCompletionTokens / (nanos / 1e9);
        if (gen > 0) generatedPerSecond = generatedPerSecond <= 0 ? gen : 0.5 * generatedPerSecond + 0.5 * gen;
        if (prompt > 0) promptPerSecond = promptPerSecond <= 0 ? prompt : 0.5 * promptPerSecond + 0.5 * prompt;
        timeoutsInARow = 0;
    }

    /** Context window from the live server: /props → default_generation_settings.n_ctx. */
    /** Used when no server will tell us. Deliberately small: guessing LOW costs an early compaction,
     *  guessing HIGH overflows the window mid-run, and only one of those is recoverable. */
    private static final int FALLBACK_CTX = 8192;

    /** Whether the last {@link #contextWindow} was the fallback, assumed because no server reported one: a later ask may learn it. */
    private volatile boolean windowAssumed;
    public boolean contextWindowAssumed() { return windowAssumed; }

    /** Tests: CODEZAIKU_CTX is not read, so that a window is asked of the stand-in (the test task sets the setting for every test). */
    public static volatile boolean WINDOW_SETTING_IGNORED_FOR_TESTS;

    /** How long one probe of a /props page waits. Tests shorten it. */
    static volatile Duration PROPS_LIMIT = Duration.ofSeconds(10);

    /** True while the window is asked on the way into a job that calls the model anyway: a probe may then load the model. */
    private volatile boolean loadingForJob;

    /** The window, asked on the way into a job (the work loop): as {@link #contextWindow}, and a server that loads its model on demand may be made to load it. */
    public int contextWindowForJob() {
        loadingForJob = true;
        try { return contextWindow(); } finally { loadingForJob = false; }
    }

    /**
     * How many requests at once the server says it serves (llama.cpp's {@code /props}: {@code total_slots}), as read when its properties
     * were asked; null when it said nothing, or was not asked.
     */
    private volatile Integer servesAtOnce;

    /** The window read ahead of the job's loop ({@link #readServer}), taken once by the next ask of the window: the same request, earlier. */
    private volatile Integer readAhead;
    private volatile boolean readAheadAssumed;

    /**
     * How many requests at once the server says it serves, asked in a way that loads no model: its {@code /props} page, which a llama.cpp
     * server answers and a server that loads models on demand refuses without loading one. Only for a job that asked for the server's own
     * number ({@code auto}); null where it does not say, and for the APIs that have no such page.
     */
    public Integer serverSaysAtOnce() {
        if (bedrock != null || claude != null || openai != null) return null;
        if (servesAtOnce == null) propsAt(baseUrl + "/props", null, null, null);
        return servesAtOnce;
    }

    /**
     * For a job that holds every place of its server's count while its number is not known: what the server says once the job's model is
     * loaded. The window is read ahead as the job's loop reads it first ({@link #readServer}: no request more); where the window is the
     * setting's, which asks the server nothing, its properties are asked the way the loop would ask them, which may load the model.
     */
    public Integer learnAtOnce() {
        if (servesAtOnce != null || bedrock != null || claude != null || openai != null) return servesAtOnce;
        boolean set = !WINDOW_SETTING_IGNORED_FOR_TESTS && Config.getInt("CODEZAIKU_CTX", 0) > 0;
        if (!set) readServer();
        else {
            loadingForJob = true;
            try { fromLlamaCppProps(); } catch (RuntimeException e) { /* it does not say */ } finally { loadingForJob = false; }
        }
        return servesAtOnce;
    }

    /**
     * Asks the server what the job's loop would ask it first (its window, and with it how many requests at once it serves), now: for a job
     * that holds every place of its server's count and learns the server's number. The loop's own ask then takes this answer, so the
     * server is asked nothing it would not have been asked, in the same order. A server that cannot be asked now is left to the loop, which
     * says so as before.
     */
    public void readServer() {
        if (readAhead != null) return;
        try {
            int n = contextWindowForJob();
            readAheadAssumed = windowAssumed;
            readAhead = n;
        } catch (RuntimeException e) {
            // the loop asks again, and fails as it always did
        }
    }

    /** How many requests at once the server said it serves; null when it said nothing. */
    public Integer servesAtOnce() { return servesAtOnce; }

    public int contextWindow() {
        Integer ahead = readAhead;
        if (ahead != null) { readAhead = null; windowAssumed = readAheadAssumed; return ahead; }
        windowAssumed = false;
        // An explicit setting wins: the operator knows what they launched the server with, and a
        // server's self-report can be the model's maximum rather than the context it was started with.
        int forced = WINDOW_SETTING_IGNORED_FOR_TESTS ? 0 : Config.getInt("CODEZAIKU_CTX", 0);
        if (forced > 0) return forced;
        // Bedrock has no way to ask a model for its window: a setting, or what is known of the model's family
        if (bedrock != null) return Bedrock.contextWindow(model, Config.getInt("CODEZAIKU_BEDROCK_CONTEXT", 0));
        // The Claude API lists each model's window. The current models read a million tokens; without a setting 200,000 are used
        if (claude != null) return claude.contextWindow(model, 0);
        // OpenAI's models list does not say: the standard-price tier
        if (openai != null) return openai.contextWindow(model);

        Integer n = fromLlamaCppProps();
        if (n != null) return n;

        n = fromOllamaShow();
        if (n != null) {
            log.info("context window {} (from ollama /api/show; llama.cpp /props not served here)", n);
            return n;
        }

        n = fromModelsContextLength();
        if (n != null) {
            log.info("context window {} (from /v1/models context_length — FreeToken/vLLM style)", n);
            return n;
        }

        // A hosted API that does not say (Nebius, Hugging Face's router, DeepSeek): the window the current models have at least
        if (hostedApi()) {
            log.info("context window {} assumed for a hosted API that does not report one ({}); set CODEZAIKU_CTX to the model's", HOSTED_CTX, baseUrl);
            return HOSTED_CTX;
        }
        // Only degrade when a server ANSWERED but does not serve these endpoints. An unreachable
        // drive must still fail here, immediately and by name.
        //
        // My first version of this fallback did not make that distinction, and it turned a clear
        // instant failure into a slow confusing one: with no drive at all the run proceeded on the
        // assumed window and burned its whole turn budget on chat calls that could never succeed,
        // ending in "max turns reached without task_done" with the real cause nowhere in sight.
        // Measured while verifying WSL2. Degrading is right for a DIFFERENT api; it is wrong for a
        // dead endpoint.
        if (!reachable()) {
            throw new RuntimeException("no model server is answering at " + baseUrl
                    + " — check CODEZAIKU_DRIVE, or start one (`codezaiku doctor` names the fix)");
        }
        log.warn("no server reported a context window at {} — assuming {}. Set CODEZAIKU_CTX if your "
                + "server's window differs; too small only costs an early compaction.", baseUrl, FALLBACK_CTX);
        windowAssumed = true;
        return FALLBACK_CTX;
    }

    /**
     * FreeToken/vLLM-family servers put the window in {@code /v1/models} as {@code context_length}
     * (or {@code max_model_len}). NOTE the caveat from {@link #contextWindow}: this is the MODEL's
     * maximum, which for a long-context model can be far beyond what the KV cache actually holds —
     * so it is capped at 131072 here, and CODEZAIKU_CTX remains the operator override. Added
     * 2026-08-29 after FreeToken fell through to the 8192 fallback and strangled a whole battery
     * run (out_budget 553, compaction every turn) while serving a 262k model.
     */
    private Integer fromModelsContextLength() {
        try {
            HttpRequest req = auth(HttpRequest.newBuilder(URI.create(baseUrl + "/v1/models")))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            HttpResponse<String> resp = send(req);
            if (resp.statusCode() != 200) return null;
            JsonNode data = json.readTree(resp.body()).path("data");
            JsonNode m = data.path(0);
            for (JsonNode x : data) if (x.path("id").asText("").equals(model)) { m = x; break; }   // a hosted list has many models: this one's
            int n = m.path("context_length").asInt(m.path("max_model_len").asInt(0));
            return n > 0 ? Math.min(n, hostedApi() ? 1_000_000 : 131072) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Did anything answer at all? Any HTTP status counts — a 404 is a live server with another API. */
    private boolean reachable() {
        if (bedrock != null) { try { AwsCredentials.get(bedrock.settings().profile()); return true; } catch (RuntimeException e) { return false; } }
        if (claude != null) return claude.answers();
        if (openai != null) return openai.reachable();
        for (String path : new String[]{"/v1/models", "/"}) {
            try {
                HttpRequest req = auth(HttpRequest.newBuilder(URI.create(baseUrl + path)))
                        .timeout(Duration.ofSeconds(8)).GET().build();
                send(req);
                return true;
            } catch (Exception ignored) {
                // try the next probe
            }
        }
        return false;
    }

    /** llama.cpp: {@code /props → default_generation_settings.n_ctx}. The most accurate source. */
    Integer fromLlamaCppProps() {
        String[] said = new String[1];
        boolean[] ended = new boolean[1];
        Integer n = propsAt(baseUrl + "/props", said, null, ended);
        if (n != null) return n;
        // where dev's look ended, this one ends: a server that did not answer at all (nothing listens, the address is blackholed, it did
        // not answer in time), a 200 page that is not the server's properties, an address that is no URI. One probe, nothing after it
        if (ended[0]) return null;
        // llama-swap routes by model name and answers /props with "no model id could be identified"; the upstream
        // server's own properties are at /upstream/<model>/props (every `model serve install` sits behind llama-swap,
        // and the fallback of 8192 had the loop compacting at a quarter of the real window, 2026-09-14)
        if (model == null || model.isBlank()) return null;
        String upstream = baseUrl + "/upstream/" + URLEncoder.encode(model, StandardCharsets.UTF_8).replace("+", "%20") + "/props";
        boolean[] timedOut = new boolean[1], upstreamEnded = new boolean[1];
        n = propsAt(upstream, null, timedOut, upstreamEnded);
        if (n != null) { log.info("context window {} (from llama-swap's upstream /props for {})", n, model); return n; }
        // llama-swap loads a model on its first request: before that the upstream has no /props (2026-10-04), or its /upstream route
        // starts the model and holds the request while it loads, past this probe's limit. One request of one token loads the model,
        // and waits as long as a load takes. Dev's way, kept as dev has it: an upstream page that answered without a window, and a
        // server that shows itself to be llama-swap by its /running page, is loaded at any address (a person's own server reached by a
        // public name is theirs). The two ways added since (an upstream probe that ran out of time, which used to end the look and
        // assume 8192 for a 98,304-token window, a 27B on 2026-12-05; a proxy known by its /props page alone) load only a server on this
        // machine or its own network, and only on the way into a job that calls the model anyway (contextWindowForJob): doctor and the
        // other commands that only look load nothing those ways.
        boolean devWay = !upstreamEnded[0] && looksLikeLlamaSwap(null, true);
        boolean newWay = !devWay && loadingForJob && ownNetwork() && (timedOut[0] || looksLikeLlamaSwap(said[0], false));
        if ((devWay || newWay) && warmUp()) {
            n = propsAt(upstream, null, null, null);
            if (n != null) { log.info("context window {} (from llama-swap's upstream /props for {}, after loading it)", n, model); return n; }
        }
        return null;
    }

    /** Tests: whether the drive's address is taken for this machine or its own network; null reads the address. */
    static volatile Boolean OWN_NETWORK_FOR_TESTS;

    /** Whether the drive is on this machine or its own network, and none of the metered APIs. */
    private boolean ownNetwork() {
        Boolean forced = OWN_NETWORK_FOR_TESTS;
        return forced != null ? forced : Ceiling.ownNetwork(baseUrl) && !SavedModels.hosted(baseUrl);
    }

    /**
     * Whether the server is llama-swap: it serves /running, or its own /props answers in its words ({@code said}, the base /props
     * body: "no model id could be identified", or its name).
     */
    private boolean looksLikeLlamaSwap(String said, boolean askRunning) {
        if (said != null && (said.contains("llama-swap") || said.contains("no model id could be identified"))) return true;
        if (!askRunning) return false;
        try {
            HttpRequest req = auth(HttpRequest.newBuilder(URI.create(baseUrl + "/running"))).timeout(Duration.ofSeconds(10)).GET().build();
            HttpResponse<String> resp = send(req);
            return resp.statusCode() == 200 && resp.body().contains("\"running\"");
        } catch (Exception e) { return false; }
    }

    /** One request of one token, so that a server which loads models on demand loads this one; true when it answered. */
    private boolean warmUp() {
        long t0 = System.currentTimeMillis();
        try {
            ObjectNode one = json.createObjectNode().put("model", model);
            one.putArray("messages").addObject().put("role", "user").put("content", "hi");
            one.put("max_tokens", 1);
            try {
            String body = routed(json.writeValueAsString(one));   // a router is told which providers to leave out, on this one token too; held to a ceiling as any call
            HttpRequest req = auth(HttpRequest.newBuilder(URI.create(baseUrl + "/v1/chat/completions"))).timeout(Duration.ofMinutes(10))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
            HttpResponse<String> resp = send(req);
            if (nothingGenerated(resp.statusCode(), resp.body())) generatedNothing();
            boolean ok = resp.statusCode() == 200 && resp.body().contains("\"choices\"");
            if (ok) {
                try {
                    JsonNode u = json.readTree(resp.body()).path("usage");
                    spentUnderCeiling(u);
                    long[] acc = COUNT.get();   // the job's tokens too, as its spend is: the one token that loaded its model
                    if (acc != null && u.isObject()) { acc[0] += u.path("prompt_tokens").asLong(0); acc[3] += u.path("completion_tokens").asLong(0); }
                } catch (Exception unread) { /* no usage to count */ }
            }
            log.info("the model server loads {} on demand: a one-token request {} in {} s", model, ok ? "loaded it" : "did not load it (" + resp.statusCode() + ")", (System.currentTimeMillis() - t0) / 1000);
            return ok;
            } finally { settleOpen(Ceiling.Ended.UNKNOWN); }
        } catch (Exception e) {
            log.info("the model server loads {} on demand: the one-token request failed ({})", model, e.getMessage());
            return false;
        }
    }

    /**
     * {@code default_generation_settings.n_ctx} from a llama.cpp /props page at {@code url}, or null: for any answer without it, and when
     * the page could not be asked. {@code said}: where the body of a page that gave none is put, when not null; {@code timedOut}: set when
     * the probe ran out of time; {@code ended}: set where dev's look ended (its probe threw): nothing answered at all (no answer in time,
     * or no connection), the address is no URI, or a 200 page could not be read as the server's properties.
     */
    private Integer propsAt(String url, String[] said, boolean[] timedOut, boolean[] ended) {
        HttpResponse<String> resp;
        try {
            resp = send(auth(HttpRequest.newBuilder(URI.create(url))).timeout(PROPS_LIMIT).GET().build());
        } catch (HttpTimeoutException e) {
            if (timedOut != null) timedOut[0] = true;
            if (ended != null) ended[0] = true;
            return null;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            if (ended != null) ended[0] = true;
            return null;
        } catch (RuntimeException e) {
            if (ended != null) ended[0] = true;   // an address that is no URI: not fatal, and the request that follows says what failed
            return null;
        }
        if (resp.statusCode() != 200) { if (said != null) said[0] = resp.body(); return null; }
        try {
            JsonNode props = json.readTree(resp.body());
            JsonNode slots = props.path("total_slots");
            if (slots.isInt() && slots.asInt() > 0) servesAtOnce = slots.asInt();   // how many requests at once it serves
            JsonNode n = props.path("default_generation_settings").path("n_ctx");
            return n.isInt() ? n.asInt() : null;   // the server's properties, with or without a window
        } catch (IOException | RuntimeException e) {
            if (ended != null) ended[0] = true;   // a 200 page that is not the server's properties
            return null;
        }
    }

    /** Ollama: {@code /api/show → model_info["<family>.context_length"]}, keyed by model family. */
    private Integer fromOllamaShow() {
        try {
            String body = "{\"model\":\"" + model + "\"}";
            HttpRequest req = auth(HttpRequest.newBuilder(URI.create(baseUrl + "/api/show")))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            HttpResponse<String> resp = send(req);
            if (resp.statusCode() != 200) return null;
            JsonNode info = json.readTree(resp.body()).path("model_info");
            var fields = info.fields();
            while (fields.hasNext()) {
                var e = fields.next();
                if (e.getKey().endsWith(".context_length") && e.getValue().isInt()) {
                    return e.getValue().asInt();
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * One chat turn. Returns {@code choices[0].message} (the assistant message, which carries
     * {@code tool_calls} when tools were offered). The caller appends it to the conversation
     * verbatim and executes the tool calls.
     */
    /**
     * Where streamed prose goes, when streaming is on. Per-thread so concurrent multi-project web
     * sessions running on separate threads never overwrite each other's stream sinks; null (the
     * default on a thread) means nobody is watching and requests stay non-streaming, leaving
     * {@code run}, {@code code}, {@code mcp}, {@code acp} and {@code classify} unaffected.
     */
    private static final ThreadLocal<Consumer<String>> onDelta = new ThreadLocal<>();
    private static final ThreadLocal<Consumer<String>> onThink = new ThreadLocal<>();
    private static final ThreadLocal<Consumer<String>> onBroken = new ThreadLocal<>();

    public static void streamTo(Consumer<String> sink) { streamTo(sink, sink); }

    /**
     * Separate channels for the reply and the thinking. They are different voices: the reply is the
     * model talking TO the person, the reasoning is it talking to itself — and the operator, watching
     * both arrive in identical text, read the second as the injected-prompt bug all over again. The
     * renderer decides how the inner voice looks (dimmed, in a terminal); this layer only keeps the
     * two from arriving indistinguishable.
     */
    public static void streamTo(Consumer<String> sink,
                                Consumer<String> thinking) {
        streamTo(sink, thinking, null);
    }

    /**
     * As above, with who is told when a stream breaks after part of the reply was shown ({@code broken} gets that part): the stream is
     * a failed call, the reply is asked for again whole, and the part already on the screen is not the answer. Without it nothing is
     * told, and the part stays as it was shown.
     */
    public static void streamTo(Consumer<String> sink, Consumer<String> thinking, Consumer<String> broken) {
        if (sink == null) {
            onDelta.remove();
            onThink.remove();
            onBroken.remove();
            return;
        }
        onDelta.set(sink);
        if (thinking == null) onThink.remove(); else onThink.set(thinking);
        if (broken == null) onBroken.remove(); else onBroken.set(broken);
    }

    /**
     * Temporarily suspend thread-local streaming callbacks (e.g. for an isolated secondary call like
     * {@code consult_model} running inside a streaming chat turn) and restore them on close.
     */
    public static AutoCloseable suspendStreaming() {
        Consumer<String> prevDelta = onDelta.get();
        Consumer<String> prevThink = onThink.get();
        Consumer<String> prevBroken = onBroken.get();
        onDelta.remove();
        onThink.remove();
        onBroken.remove();
        return () -> streamTo(prevDelta, prevThink, prevBroken);
    }

    /**
     * Enables SSE streaming on the current thread with silent no-op sinks so long hosted reasoning
     * calls keep TCP sockets alive across thinking deltas without printing raw JSON to stdout,
     * restoring any outer callbacks on close.
     */
    public static AutoCloseable silentStreaming() {
        Consumer<String> prevDelta = onDelta.get();
        Consumer<String> prevThink = onThink.get();
        Consumer<String> prevBroken = onBroken.get();
        Consumer<String> noop = s -> { };
        onDelta.set(noop);
        onThink.set(noop);
        onBroken.remove();
        return () -> streamTo(prevDelta, prevThink, prevBroken);
    }

    /**
     * The server would not take {@code stream_options} (a 4xx that names it): from here this drive's streams go without it, and their
     * token counts are whatever the server sends of its own accord.
     */
    private volatile boolean streamUsageRefused = false;

    private static boolean streamingOn() {
        // On by default whenever a caller registered a stream sink on this thread (interactive chat / web),
        // unless explicitly turned off. Non-interactive callers never register a sink, so they stay non-streaming.
        if (onDelta.get() == null) return false;
        String v = Config.get("CODEZAIKU_STREAM", "").strip();
        return !v.equalsIgnoreCase("off") && !v.equalsIgnoreCase("false") && !v.equals("0");
    }

    // Whether thinking is SHOWN is the renderer's decision, not this layer's: it owns the screen
    // and can change its mind mid-session (/thinking). This layer only keeps the channels apart.

    public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens) {
        return chat(messages, tools, maxTokens, "required");
    }

    /**
     * One chat turn with an explicit {@code wantToolChoice} so the LOOP can control prose-vs-act per turn:
     * "none" forces prose-only (the turn whose text is the final answer, which `required` would forbid),
     * "required" forces a tool call (the work-turn default — no prose runaways, the original reason for
     * `required`). This is the hybrid: force prose only when we want it, require tools the rest of the time.
     */
    public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String wantToolChoice) {
        return chat(messages, tools, maxTokens, wantToolChoice, 0.7, false);
    }

    /**
     * DETERMINISTIC tool-calling turn for OPS remediation — temperature 0 + {@code enable_thinking:false}.
     * The coding loop wants temp 0.7 (greedy degrades creative code gen, RESET §10.4), but ops remediation
     * is the opposite task: FOLLOW a matched fix procedure exactly. At 0.7 the 9B improvised its own SQL and
     * ignored the card (postgres read-only fixed 0/3); the measured refstack driver ran remediation at temp 0
     * and followed the card (5/5). Same shape as {@link #chat}, only the sampling differs.
     */
    public ObjectNode chatOps(ArrayNode messages, ArrayNode tools, int maxTokens, String wantToolChoice) {
        return chat(messages, tools, maxTokens, wantToolChoice, 0.0, true);
    }

    private volatile boolean forcedToolChoiceRefused = false;

    /**
     * Whether a working turn can be sent with {@code tool_choice: required}. Some hosted models refuse a forced tool call — Claude
     * Opus 5.5, Claude Fable 5.1 and Claude Sonnet 5.5 answer it with a 400 — and CodeZaiku asked for one on every working turn, so
     * it could not drive them at all. The first such refusal switches this drive to {@code auto} for the rest of the process;
     * CODEZAIKU_TOOL_CHOICE=auto says so up front and saves the refused request.
     */
    public boolean forcesToolCalls() {
        // the Claude API is always asked with "auto": its current models refuse a forced call, and no model there takes one while it thinks
        return claude == null && !forcedToolChoiceRefused && !"auto".equalsIgnoreCase(Config.get("CODEZAIKU_TOOL_CHOICE"));
    }

    /**
     * A frontier-class model behind this drive: the Claude API, or a model whose family name says so wherever it runs, unless the
     * settings say otherwise ({@link ModelClass}). It decides whether the harness researches before a coding task.
     */
    public boolean frontier() { return ModelClass.frontier(model, claude != null); }

    /**
     * Whether the server keeps what repeats from one request to the next and reads it back at a lower price (the Claude API's
     * prompt cache). It can only do so up to the first thing that changed, so the loop puts what changes every turn last.
     */
    public boolean cachesPrompts() {
        return claude != null;
    }

    /**
     * The drives (address and model) whose chat template takes thinking off only with its own level "off" beside
     * {@code enable_thinking: false}, and raises on any other level there, the server's own included. A model released on 2026-12-04
     * has such a template: llama.cpp answers HTTP 500 "Conflicting thinking settings: enable_thinking=false with reasoning_effort=low"
     * to every no-thinking request when the server was started with a level (as the 27B's servers are started), and CodeZaiku sent
     * {@code enable_thinking: false} alone. Learnt from that refusal, once for a drive in this process: the request is sent again
     * with the level "off", and every later request of the drive that switches thinking off says it. The template's text is not
     * read for it: words that name "off" cannot tell a template that takes it from one that names it to refuse it.
     */
    private static final Set<String> OFF_LEVEL = ConcurrentHashMap.newKeySet();

    /** Tests: forget which drives take thinking off only with the level "off". */
    public static void forgetOffLevel() { OFF_LEVEL.clear(); }

    private String offLevelKey() { return baseUrl + "\n" + model; }

    /** Whether a model server's error is a chat template refusing thinking off beside a level other than "off" (llama.cpp's HTTP 500). */
    public static boolean refusesThinkingOffAtThatLevel(int status, String said) {
        return status == 500 && said != null && said.contains("Conflicting thinking settings") && said.contains("enable_thinking=false");
    }

    /** Whether a request switches the thinking off: its template settings say {@code enable_thinking: false}. */
    private static boolean switchesThinkingOff(JsonNode body) {
        JsonNode on = body.path("chat_template_kwargs").path("enable_thinking");
        return on.isBoolean() && !on.asBoolean();
    }

    /**
     * A request that switches thinking off, of a drive whose template takes that only with the level "off" ({@link #OFF_LEVEL}): it
     * says "off", in place of a level set for the drive in CODEZAIKU_DRIVE_TEMPLATE_KWARGS too (such a template refuses that level
     * beside thinking off; the drive's turns that think keep it). Any other request, of any other drive, is left as it is.
     */
    private boolean offLevel(ObjectNode body) {
        if (!OFF_LEVEL.contains(offLevelKey()) || !switchesThinkingOff(body)) return false;
        ((ObjectNode) body.get("chat_template_kwargs")).put("reasoning_effort", "off");
        return true;
    }

    /**
     * The model server refused a request that switches thinking off because its chat template takes that only with its level "off"
     * ({@link #refusesThinkingOffAtThatLevel}): remembered for the drive. True: ask again, once; the request then says "off". A
     * hosted API, a request that said "off" already and any other error are left as they were.
     */
    private boolean learnOffLevel(ObjectNode body, int status, String said) {
        if (!refusesThinkingOffAtThatLevel(status, said) || !switchesThinkingOff(body)) return false;
        if (bedrock != null || claude != null || openai != null || hostedApi()) return false;
        String level = body.path("chat_template_kwargs").path("reasoning_effort").asText("");
        if (level.equals("off")) return false;
        if (OFF_LEVEL.add(offLevelKey()))
            log.info("the model at {} ({}) refused thinking off beside {}: its chat template takes thinking off only with its level \"off\"; every request of it that switches thinking off says \"off\" from now on",
                    baseUrl, model, level.isEmpty() ? "the server's own reasoning_effort" : "reasoning_effort \"" + level + "\"");
        return true;
    }

    /** A 400 that is about tool_choice: the server's own statement that it will not force a tool call. */
    public static boolean refusesForcedToolChoice(String body) {
        if (body == null) return false;
        String b = body.toLowerCase(Locale.ROOT);
        return b.contains("tool_choice") && (b.contains("not supported") || b.contains("unsupported") || b.contains("not allowed")
                || b.contains("invalid") || b.contains("must be"));
    }

    /** CODEZAIKU_REASONING_EFFORT as the value to send; null when it is unset or blank. */
    public static String reasoningEffort(String configured) {
        if (configured == null || configured.isBlank()) return null;
        return configured.strip().toLowerCase(Locale.ROOT);
    }

    /** CODEZAIKU_THINKING_BUDGET as a number of tokens; 0 (no limit) when it is unset, not a number, or not positive. */
    static int thinkingBudget(String configured) {
        if (configured == null || configured.isBlank()) return 0;
        try {
            return Math.max(0, Integer.parseInt(configured.strip()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String wantToolChoice,
                            double temperature, boolean noThink) {
        if (AtEnd.ending()) throw new Aborted();   // the program is ending: a call now would never be answered nor counted
        lastMaxTokens = maxTokens;   // the limit asked for; under a ceiling, the one each request went with (sending)
        Call c = callOpens();
        try { return chatCall(messages, tools, maxTokens, wantToolChoice, temperature, noThink); }
        finally { callCloses(c); settleOpen(Ceiling.Ended.UNKNOWN); }   // a request whose cost never came back: counted at its most
    }

    private ObjectNode chatCall(ArrayNode messages, ArrayNode tools, int maxTokens, String wantToolChoice,
                                double temperature, boolean noThink) {
        // SANITIZE history before every send: llama.cpp --jinja re-parses EVERY historical tool_call's
        // `arguments` while rendering the chat template, so a single malformed one (the model emitted bad
        // JSON that the output parser let through, or compaction rewrote args into invalid JSON) makes EVERY
        // subsequent request 500 with "Failed to parse tool call arguments" — poisoning the whole run into a
        // spin to the turn cap (battery56 py-n1-pass2: 792 such 500s). Repairing the args to valid JSON
        // prevents the 500 at the source (proven against the live drive: malformed history → 500, repaired
        // history → 200). Mutates in place, which also heals the loop's own history for later turns.
        sanitizeToolCallArgs(messages);
        ObjectNode body = json.createObjectNode();
        body.put("model", model);
        body.set("messages", messages);
        String toolChoice = "none";
        if (tools != null && !tools.isEmpty()) {
            body.set("tools", tools);
            toolChoice = "required".equals(wantToolChoice) && !forcesToolCalls() ? "auto" : wantToolChoice;
            body.put("tool_choice", toolChoice);
        }
        body.put("max_tokens", maxTokens);
        // CODEZAIKU_TEMP=none omits the field entirely — claude-fable-5 400s on ANY temperature
        // ("deprecated for this model", measured 2026-08-29); a number overrides the caller's
        // choice for engines whose default sampling is better left alone.
        String tempCfg = Config.get("CODEZAIKU_TEMP");
        if ("none".equalsIgnoreCase(tempCfg)) {
            // omitted
        } else if (tempCfg != null && !tempCfg.isBlank()) {
            body.put("temperature", Double.parseDouble(tempCfg));
        } else {
            body.put("temperature", temperature); // 0.7 for the coding loop (greedy degrades it, RESET §10.4);
                                                  // ops remediation passes 0.0 to follow a fix procedure exactly
        }
        // Operator-set template kwargs, merged into every request. This is the per-drive twin of
        // llama.cpp's --chat-template-kwargs: cz-chat runs the 27B with reasoning_effort=low at the
        // CONTAINER, but an engine with no such flag (FreeToken 0.1.2) leaves a reasoning model
        // thinking at full length through every loop turn — measured 2026-08-29: the same weights
        // spent a 25-turn budget mid-write. An explicit noThink turn still wins the merge.
        String tk = Config.get("CODEZAIKU_DRIVE_TEMPLATE_KWARGS");
        if (tk != null && !tk.isBlank()) {
            try {
                JsonNode kw = json.readTree(tk);
                if (kw.isObject()) body.set("chat_template_kwargs", kw.deepCopy());
            } catch (Exception e) {
                throw new IllegalStateException(
                        "CODEZAIKU_DRIVE_TEMPLATE_KWARGS is not a JSON object: " + tk);
            }
        }
        // How hard the model thinks before a working reply, where the server has such a setting: the OpenAI-style
        // `reasoning_effort` field. llama.cpp hands it to the model's chat template (checked: a value the template does not know
        // comes back as the template's own error) and OpenAI-style hosted APIs read it. On the Claude API it becomes Claude's own
        // effort setting (output_config.effort).
        String effort = reasoningEffort(this.effort != null ? this.effort : Config.get("CODEZAIKU_REASONING_EFFORT"));
        if (effort != null && !noThink && bedrock == null) body.put("reasoning_effort", effort);
        // A limit on the thinking of one reply, for a server that takes one (llama.cpp's thinking_budget_tokens: the thinking
        // is ended at that many tokens and the reply goes on). Sent only when set: a hosted API may refuse a field it does not know.
        int thinkingBudget = thinkingBudget(Config.get("CODEZAIKU_THINKING_BUDGET"));
        if (thinkingBudget > 0 && !noThink && bedrock == null) body.put("thinking_budget_tokens", thinkingBudget);
        if (noThink) {
            ObjectNode kw = body.has("chat_template_kwargs")
                    ? (ObjectNode) body.get("chat_template_kwargs")
                    : body.putObject("chat_template_kwargs");
            kw.put("enable_thinking", false);
        }
        offLevel(body);   // thinking off, to a template that takes that only with its level "off"
        if (bedrock != null) {
            log.info("drive → bedrock {} in {}: {} msgs, max_tokens={}, tools={}, tool_choice={}", model, bedrock.settings().region(), messages.size(), maxTokens, tools == null ? 0 : tools.size(), toolChoice);
            try { return accept(bedrock.chat(model, body, driveTimeout(), streamingOn() ? onDelta.get() : null, streamingOn() ? onThink.get() : null), "bedrock"); }
            catch (Bedrock.Refused | AwsCredentials.Unavailable e) { throw new IllegalStateException(e.getMessage(), e); }
        }
        if (claude != null) {
            log.info("drive → claude {}: {} msgs, max_tokens={}, tools={}, tool_choice={}{}", model, messages.size(), maxTokens, tools == null ? 0 : tools.size(), toolChoice, effort == null || noThink ? "" : ", effort=" + effort);
            try { return accept(claude.chat(model, body, driveTimeout(), streamingOn() ? onDelta.get() : null, streamingOn() ? onThink.get() : null), "claude"); }
            catch (Claude.Refused e) { throw new IllegalStateException(e.getMessage(), e); }
        }
        if (openai != null) {
            log.info("drive → openai {}: {} msgs, max_tokens={}, tools={}, tool_choice={}{}", model, messages.size(), maxTokens, tools == null ? 0 : tools.size(), toolChoice, effort == null ? "" : ", effort " + effort);
            try { return accept(openai.chat(model, body, driveTimeout(), streamingOn() ? onDelta.get() : null, streamingOn() ? onThink.get() : null), "openai"); }
            catch (OpenAI.Refused e) { throw new IllegalStateException(e.getMessage(), e); }
        }
        if (hostedApi()) {
            // a hosted API takes no template field of llama.cpp's, and some fields only where its models list says so
            hostedShape(body, baseUrl);
            // OpenRouter routes a request among providers: only one that takes every field sent (the tools) may get it
            if (openRouter() && tools != null && !tools.isEmpty()) body.putObject("provider").put("require_parameters", true);
        }
        // the providers a router is to leave out are added where the body is sent (routed), on the plain request and on the stream alike
        body.put("stream", streamingOn());
        try {
            String payload = json.writeValueAsString(body);
            if (streamingOn()) {
                // A stream is asked for its token counts the way OpenAI's API documents it (stream_options.include_usage: one more
                // chunk before [DONE] with the usage of the whole request), which llama.cpp's server, Ollama, DeepSeek, Gemini and Groq
                // take as well; OpenRouter takes the field and sends the counts on its last chunk either way. A server that refuses the
                // field is asked once more without it.
                if (!streamUsageRefused) body.putObject("stream_options").put("include_usage", true);
                ObjectNode streamed = chatStreaming(json.writeValueAsString(body));
                if (streamed == null && streamUsageRefused && body.has("stream_options")) {
                    body.remove("stream_options");
                    streamed = chatStreaming(json.writeValueAsString(body));
                }
                if (streamed != null) return streamed;
                stopIfAborted();   // a stream closed because the turn was stopped is not followed by the plain request
                // A failed stream falls through to the plain request rather than failing the turn:
                // streaming is presentation, and presentation must never cost an answer.
                body.put("stream", false);
                body.remove("stream_options");
                payload = json.writeValueAsString(body);
            }
            int effectiveChars = promptChars(body, payload.length());
            // Log the REAL outgoing request shape so we never have to infer which knob applied (L11).
            log.info("drive → {} msgs, {} req-chars, max_tokens={}, tools={}, tool_choice={}",
                    messages.size(), effectiveChars, maxTokens,
                    tools == null ? 0 : tools.size(), toolChoice);
            Duration limit = callLimit(maxTokens, effectiveChars);
            HttpRequest req = chatRequest(limit, payload);
            long sentAt = System.nanoTime();
            // Retry a 5xx: llama.cpp (--jinja) returns HTTP 500 when the MODEL emits a malformed tool call
            // (bad JSON args — an unescaped quote/newline), and that's the model's sampling, not a real
            // server fault. At temp 0.7 a re-send re-samples and usually produces valid JSON. (A single bad
            // tool call must NOT abort the run — the loop also catches, as a backstop.)
            // A 429 is waited out for as long as retry-after says (a hosted API's rate limit), up to six times.
            HttpResponse<String> resp = send(req);
            if (nothingGenerated(resp.statusCode(), resp.body())) generatedNothing();
            // the template refused thinking off beside a level other than its "off": asked again at once with it, never retried as it was
            if (learnOffLevel(body, resp.statusCode(), resp.body())) return chat(messages, tools, maxTokens, wantToolChoice, temperature, noThink);
            for (int attempt = 2, waited = 0; (attempt <= 4 && resp.statusCode() >= 500) || (waited < 6 && limited(resp)); attempt++) {
                String b = resp.body();
                long ms = 300L;
                if (limited(resp)) { waited++; long after = retryAfterSeconds(resp); ms = after > 0 ? Math.min(after, 120) * 1000 : Math.min(5_000L * waited, 60_000); attempt--; }
                log.warn("drive HTTP {} ({}), waiting {} ms: {}", resp.statusCode(), limited(resp) ? "rate limit, wait " + waited + "/6" : "retry " + attempt + "/4", ms,
                        b.length() > 200 ? b.substring(0, 200) : b);
                try { Thread.sleep(ms); } catch (InterruptedException stopped) { throw new Aborted(); }
                stopIfAborted();
                req = chatRequest(limit, payload);   // a request of its own: held to the ceiling and counted on its own
                sentAt = System.nanoTime();
                resp = send(req);
                if (nothingGenerated(resp.statusCode(), resp.body())) generatedNothing();
            }
            if (resp.statusCode() == 400 && "required".equals(toolChoice) && refusesForcedToolChoice(resp.body())) {
                // The server will not force a tool call for this model. It said so; from here every request asks with "auto",
                // and the loop takes a reply without a tool call as the model ending its turn.
                forcedToolChoiceRefused = true;
                log.info("the model server does not force tool calls for {} ({}); asking with tool_choice=auto from here on",
                        model, resp.body().length() > 160 ? resp.body().substring(0, 160) : resp.body());
                return chat(messages, tools, maxTokens, wantToolChoice, temperature, noThink);
            }
            if (resp.statusCode() != 200) {
                notServedAtThePrice(resp.statusCode(), resp.body());   // nobody at or under the ceiling's prices
                notServed(resp.statusCode(), resp.body());   // the router's own word that nobody it may use is left, said in CodeZaiku's words
                // RECOVERY (A): a 5xx whose body says the MODEL's tool call wouldn't parse is a known
                // llama.cpp --jinja bug (ggml-org #20359/#22948): the grammar tool-call parser emits/rejects
                // invalid JSON args for code-ish payloads (mixed quote escaping, unterminated strings),
                // amplified at sub-Q5 quants. Re-sampling deterministically re-fails (it re-emits the same
                // payload), so the run spins to its turn cap. The fix is to re-request the SAME turn in
                // TEXT mode (tool_choice="none" → no grammar parse → no 500) and SALVAGE the intended call
                // from the prose. parseArgs downstream is already lenient; we only need name + args here.
                if (looksLikeToolCallParseError(resp.body())) {
                    ObjectNode recovered = recoverMalformedToolCall(messages, tools, maxTokens);
                    if (recovered != null) return recovered;
                }
                throw new IllegalStateException("drive HTTP " + resp.statusCode() + ": " + resp.body());
            }
            JsonNode parsedBody = json.readTree(resp.body());
            // OpenRouter answers 200 as soon as a provider takes the request; a provider's failure after that is an error object in the body, with no choices
            if (parsedBody.path("error").isObject() && !parsedBody.has("choices")) throw new IllegalStateException("drive answered an error: " + parsedBody.path("error").path("message").asText(resp.body()));
            ObjectNode answer = accept(parsedBody, resp.body());
            noteSpeed(parsedBody, System.nanoTime() - sentAt);
            return answer;
        } catch (RuntimeException e) {
            throw e;
        } catch (HttpTimeoutException e) {
            timeoutsInARow++;
            log.warn("the model server did not finish within {} s{}; the next call waits up to {} s", lastCallLimit == null ? "?" : lastCallLimit.toSeconds(),
                    generatedPerSecond > 0 ? String.format(" (it has been making about %.1f tokens a second)", generatedPerSecond) : "",
                    callLimit(driveTimeout(), driveTimeoutMax(), generatedPerSecond, promptPerSecond, maxTokens, 0, timeoutsInARow).toSeconds());
            throw new RuntimeException("chat() failed against " + baseUrl, e);
        } catch (Exception e) {
            throw new RuntimeException("chat() failed against " + baseUrl, e);
        }
    }

    /** A chat completion taken in: its message handed back, how it ended kept, what it cost counted, and who served it through a router. */
    private ObjectNode accept(JsonNode parsed, String raw) {
        {
            JsonNode msg = parsed.path("choices").path(0).path("message");
            lastFinishReason = parsed.path("choices").path(0).path("finish_reason").asText("");
            if (!msg.isObject()) {
                throw new IllegalStateException("no choices[0].message in response: " + raw);
            }
            // through a router, the provider that answered: counted for the job, and said on the call's line
            counted(parsed.path("usage"), served(whoServed(parsed)), "answer");
            return (ObjectNode) msg;
        }
    }

    /**
     * One answer's tokens, counted the same way whichever path brought the answer (a plain turn, a stream, the recovery of a malformed
     * call): the log line that is the meter, the session's count (/cost), the job's count (its model line, the ledger, and through the
     * ledger a saved model's monthly cap), the last call's figures the loop calibrates on, and how full the context is. {@code u}: the
     * answer's usage object, missing or null when the server sent none. Then nothing is counted for that answer, because no figure is
     * known and none is guessed: the log line says so, and the job keeps how many such answers it had ({@link #unreported}) so what is
     * said of its tokens can say they are not all there. {@code who}: the provider that served it through a router, or null.
     */
    private void counted(JsonNode u, String who, String what) {
        answered();
        String by = who == null ? "" : ", served by " + who;
        if (u == null || !u.isObject()) {
            unreportedForJob();
            log.info("{} ← the model server sent no token counts{}; this answer's tokens are not counted", what, by);
            return;
        }
        // On a metered drive this line IS the meter: grep 'usage ←' over a run log and sum. Local llama.cpp reports it too — harmless.
        // A server with a prompt cache (the Claude API) says how much of the prompt it read from the cache and how much it wrote to it.
        long cacheRead = u.path("cache_read_input_tokens").asLong(0), cacheWritten = u.path("cache_creation_input_tokens").asLong(0);
        log.info("usage ← prompt {} completion {} total {}{}{}",
                u.path("prompt_tokens").asInt(), u.path("completion_tokens").asInt(),
                u.path("total_tokens").asInt(),
                cacheRead + cacheWritten > 0 ? " (of the prompt: " + cacheRead + " read from the cache, " + cacheWritten + " written to it)" : "", by);
        SESSION_CACHE_READ_TOKENS.addAndGet(cacheRead);
        SESSION_CACHE_WRITTEN_TOKENS.addAndGet(cacheWritten);
        SESSION_PROMPT_TOKENS.addAndGet(u.path("prompt_tokens").asLong(0));
        spentUnderCeiling(u);
        long[] acc = COUNT.get();
        if (acc != null) {
            // an OpenAI-style server says what it read from its cache under prompt_tokens_details
            long cached = cacheRead > 0 ? cacheRead : u.path("prompt_tokens_details").path("cached_tokens").asLong(0);
            acc[0] += u.path("prompt_tokens").asLong(0); acc[1] += cached; acc[2] += cacheWritten; acc[3] += u.path("completion_tokens").asLong(0);
        }
        lastPromptTokens = u.path("prompt_tokens").asInt(0);
        lastCompletionTokens = u.path("completion_tokens").asInt(0);
        SESSION_COMPLETION_TOKENS.addAndGet(u.path("completion_tokens").asLong(0));
        var usageSink = USAGE_SINK.get();
        if (usageSink != null) {
            int total = u.path("total_tokens").asInt(u.path("prompt_tokens").asInt(0) + u.path("completion_tokens").asInt(0));
            try { usageSink.accept(total); } catch (RuntimeException e) { log.debug("usage sink failed: {}", e.toString()); }
        }
    }

    /**
     * The providers of OpenRouter that get no request of this program: the person's list in {@code CODEZAIKU_OPENROUTER_IGNORE}
     * (OpenRouter's own provider slugs, commas or spaces between). OpenRouter hands each request to one of the providers that serve the
     * model, and without a list any of them may get it: the code a job reads goes where the router sends it. Unset: none is left out.
     */
    static List<String> openRouterIgnored() { return slugs(Config.get(IGNORE)); }

    /** The person's own list of providers to leave out, as the setting and as a person writes it in {@code codezaiku config set}. */
    static final String IGNORE = "CODEZAIKU_OPENROUTER_IGNORE", IGNORE_NAME = "openrouter_ignore";

    /** A list of provider slugs as a person writes it: split at commas and spaces, in small letters, each once; what is no slug is left out. */
    static List<String> slugs(String written) {
        List<String> out = new ArrayList<>();
        if (written == null) return out;
        for (String s : written.toLowerCase(Locale.ROOT).split("[,\\s]+")) if (s.matches("[a-z0-9][a-z0-9._/-]*") && !out.contains(s)) out.add(s);
        return out;
    }

    /**
     * Writes the left-out providers into a body bound for OpenRouter as {@code provider.ignore}, beside what its provider object already
     * says: the request's own choices stay, and the providers it already named to leave out stay named after these. A provider field
     * that is no object (a word, a list, a number: no form the router takes) is replaced, so a request never goes without the list.
     */
    static void leaveOut(ObjectNode body, List<String> slugs) {
        if (slugs.isEmpty()) return;
        ObjectNode provider = body.path("provider").isObject() ? (ObjectNode) body.get("provider") : body.putObject("provider");
        Set<String> all = new LinkedHashSet<>(slugs);
        for (JsonNode had : provider.path("ignore")) if (had.isTextual()) all.add(had.asText());
        ArrayNode ignore = provider.putArray("ignore");
        all.forEach(ignore::add);
    }

    /**
     * Whether a host is the one named: the name itself or a name under it, read without the dot that may end a full name and in small
     * letters. A name that only ends in the same letters is another host (notopenrouter.ai, my-openrouter.ai). Until this was ported
     * from ResearchZosho 0.8.1 the test was on the end of the name: a look-alike was taken for the router, and the router written with
     * its dot (openrouter.ai.) for another host, whose requests then went without the list of providers to leave out.
     */
    public static boolean hostIs(String host, String name) {
        if (host == null || name == null) return false;
        String h = host.strip().toLowerCase(Locale.ROOT);
        while (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        return h.equals(name) || h.endsWith("." + name);
    }

    /** An address the tests stand in for OpenRouter's (a server on the loopback, taken for the router); null in use. */
    static volatile String ROUTER_FOR_TESTS;

    /** Whether an address is OpenRouter's, however its host is written. */
    public static boolean openRouter(String url) {
        String standIn = ROUTER_FOR_TESTS;
        if (standIn != null && url != null && url.strip().startsWith(standIn)) return true;
        return hostIs(hostOf(url), "openrouter.ai");
    }

    /**
     * A request's body as it goes to OpenRouter: with the providers left out that are based or running in a place CodeZaiku avoids, or
     * owned from one ({@link OpenRouterProviders#ignored}), and those the person named ({@code CODEZAIKU_OPENROUTER_IGNORE}), in the
     * field {@code provider.ignore} (a provider's slug covers each of its variants and regions). Every body this client sends for a
     * completion passes here, whichever path made it (a turn, its stream, a decision, the recovery of a malformed call, the one token
     * that loads a model), so no request reaches the router without it. When the router's own list says that nobody else serves the
     * model, the request is not sent at all ({@link NotServed}). Any other host's body is not read. Last, under a ceiling, the body
     * as it now goes is held to it ({@link #sending}): every caller sends what this gives at once.
     */
    String routed(String payload) throws IOException {
        return sending(withOpenRouterOptions(withMaxPrice(routed(baseUrl, payload, model))));
    }

    private String withOpenRouterOptions(String payload) throws IOException {
        if (!openRouter()) return payload;
        String sort = this.providerSort != null ? this.providerSort : Config.get("CODEZAIKU_OPENROUTER_SORT", "").strip().toLowerCase(Locale.ROOT);
        boolean zdr = this.openRouterZdr || Config.isOn("CODEZAIKU_OPENROUTER_ZDR", false);
        if (sort.isEmpty() && !zdr) return payload;
        JsonNode read;
        try { read = JSON.readTree(payload); } catch (IOException notJson) { return payload; }
        if (read == null || !read.isObject()) return payload;
        ObjectNode body = (ObjectNode) read;
        applyOpenRouterRouting(body, sort, zdr);
        return JSON.writeValueAsString(body);
    }

    /** Applies optional OpenRouter {@code provider.sort} and ZDR flags without clobbering {@code ignore}/{@code max_price}. */
    public static ObjectNode applyOpenRouterRouting(ObjectNode body, String sort, boolean zdr) {
        if (body == null) return null;
        boolean validSort = sort != null && Set.of("price", "throughput", "latency").contains(sort.strip().toLowerCase(Locale.ROOT));
        if (!validSort && !zdr) return body;
        ObjectNode provider = body.path("provider").isObject() ? (ObjectNode) body.get("provider") : body.putObject("provider");
        if (validSort) provider.put("sort", sort.strip().toLowerCase(Locale.ROOT));
        if (zdr) {
            provider.put("zdr", true);
            provider.put("data_collection", "deny");
        }
        return body;
    }

    /**
     * A run with a ceiling, through OpenRouter: the request carries the saved prices as {@code provider.max_price} (dollars per million
     * prompt and completion tokens), beside what the provider object already says. The router serves a model through several providers
     * at different prices, and one that charges more than the saved prices would make the most a call can cost, as worked out before
     * it, too low; with the field the router sends the request to a provider at those prices or under, or to none ("Max Price", OpenRouter's
     * provider-routing page). Any other host, and a run without a ceiling, is sent the body as it was.
     */
    private String withMaxPrice(String payload) throws IOException {
        Ceiling c = ceiling;
        double[] p = ceilingPrices;
        if (c == null || p == null || !openRouter()) return payload;
        JsonNode read;
        try { read = JSON.readTree(payload); } catch (IOException notJson) { return payload; }
        if (read == null || !read.isObject()) return payload;
        ObjectNode body = (ObjectNode) read;
        ObjectNode provider = body.path("provider").isObject() ? (ObjectNode) body.get("provider") : body.putObject("provider");
        provider.putObject("max_price").put("prompt", p[0]).put("completion", p[1]);
        return JSON.writeValueAsString(body);
    }

    /**
     * The router's refusal of a request that carried {@code max_price}: no provider at or under the saved prices took it. Said as that
     * ({@link NotServed}); nothing for any other answer, or a request that carried no such price.
     */
    void notServedAtThePrice(int status, String body) {
        if (ceiling == null || ceilingPrices == null || !openRouter() || (status != 400 && status != 404) || body == null) return;
        String said = body;
        try { JsonNode m = JSON.readTree(body).path("error").path("message"); if (m.isTextual()) said = m.asText(); } catch (IOException | RuntimeException notJson) { /* as it came */ }
        // only an answer that speaks of the price is the price's refusal: every other 400 or 404 (a context too long among them, which
        // the loop sends again smaller) goes where it went before there was a ceiling
        if (!said.toLowerCase(Locale.ROOT).contains("price")) return;
        throw new NotServed("no provider at or under the saved prices served this call ($" + SavedModels.Entry.trim(ceilingPrices[0]) + " in, $"
                + SavedModels.Entry.trim(ceilingPrices[1]) + " out per million tokens; the router said: " + (said.length() > 300 ? said.substring(0, 300) + "…" : said.strip()) + ")");
    }

    /** The same for a body a caller writes as text and sends itself, to {@code url}; {@code model} when the body names none. */
    public static String routed(String url, String payload, String model) throws IOException {
        if (!openRouter(url)) return payload;
        JsonNode read;
        try { read = JSON.readTree(payload); } catch (IOException notJson) { return payload; }
        if (read == null || !read.isObject()) return payload;   // no request in it (nothing, a list, a word): nothing to add the list to, and this is not the place to fail
        ObjectNode body = (ObjectNode) read;
        if (routed(body, url).isEmpty()) return payload;
        String nobody = nobodyServes(url, body.path("model").asText(model));
        if (nobody != null) throw new NotServed(nobody);
        return JSON.writeValueAsString(body);
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    /** The same on a body about to be written, for a router's address: what was left out, by slug (the places' first, then the person's own). */
    public static List<String> routed(ObjectNode body, String url) {
        if (!openRouter(url)) return List.of();
        Set<String> ignore = new LinkedHashSet<>(OpenRouterProviders.ignored());
        ignore.addAll(openRouterIgnored());
        if (ignore.isEmpty()) return List.of();
        List<String> out = List.copyOf(ignore);
        leaveOut(body, out);
        return out;
    }

    /**
     * The sentence a person reads when every provider that serves {@code model} through the router at {@code url} is left out for the
     * places avoided, known from the router's own list before anything is sent; null when somebody is left, when who serves it cannot
     * be read, when no place is avoided, or when the address is no router's.
     */
    public static String nobodyServes(String url, String model) {
        if (!openRouter(url) || OpenRouterProviders.ignored().isEmpty()) return null;
        OpenRouterProviders.Served served = OpenRouterProviders.served(model);
        return served.none() ? OpenRouterProviders.noneLeft(served) : null;
    }

    /**
     * The same from the router's own answer, when its list could not be read first: its 404 whose words name endpoints or providers
     * ("All providers have been ignored", pointing at its own settings page), while CodeZaiku asked it to leave some out for the places
     * avoided. Null for any other answer. The words read are the error's message when the answer has one: a request that asks who
     * served it ({@link #ROUTER_METADATA}) gets the routing metadata on its errors too, which names endpoints and providers whatever
     * the error was.
     */
    public static String nobodyServes(String url, String model, int status, String body) {
        if (status != 404 || !openRouter(url) || OpenRouterProviders.ignored().isEmpty() || body == null) return null;
        String said = body;
        try { JsonNode m = JSON.readTree(body).path("error").path("message"); if (m.isTextual()) said = m.asText(); } catch (IOException | RuntimeException notJson) { /* the words as they came */ }
        said = said.toLowerCase(Locale.ROOT);
        return said.contains("endpoint") || said.contains("provider") ? OpenRouterProviders.noneLeft(new OpenRouterProviders.Served(model, 0, List.of(), 0, false)) : null;
    }

    /**
     * The router has nobody to send a request to: every provider that serves the model is in a place CodeZaiku avoids, or owned from
     * one. The sentence is the person's to read (the chat's reply, a job's end, the result of {@code codezaiku run}), and the request is
     * never tried again as it is.
     */
    public static final class NotServed extends IllegalStateException {
        public NotServed(String said) { super(said); }
    }

    /** The router's answer that no provider is left for the request, said as what it is, with the way to allow them. Nothing for any other answer. */
    void notServed(int status, String body) {
        String nobody = nobodyServes(baseUrl, model, status, body);
        if (nobody != null) throw new NotServed(nobody);
    }

    /**
     * The chat request: the endpoint under the drive's root, the credential, OpenRouter's own headers, and the body as the router is to
     * have it, with the providers to leave out ({@link #routed(String)}; {@link NotServed} when nobody is left, and nothing is sent).
     */
    private HttpRequest chatRequest(Duration timeout, String payload) throws IOException {
        HttpRequest.Builder rb = auth(HttpRequest.newBuilder(URI.create(Config.v1(baseUrl) + "/chat/completions")))
                .timeout(timeout)
                .header("Content-Type", "application/json");
        if (openRouter()) rb.header("HTTP-Referer", "https://codezaiku.org").header("X-Title", "CodeZaiku");
        return askWhoServes(rb).POST(HttpRequest.BodyPublishers.ofString(routed(payload))).build();
    }

    /** The window assumed for a hosted API that reports none. */
    static final int HOSTED_CTX = 128_000;
    /** A quick ask's output budget on a hosted API: room for the least thinking the model does and the answer after it. */
    static final int QUICK_FLOOR = 4096;

    /** Whether this drive is OpenRouter, which has its own headers and routing fields. */
    boolean openRouter() { return openRouter(baseUrl); }

    /** Whether this drive is a hosted API on the OpenAI-style path (not Claude's, OpenAI's own or Bedrock, which have clients of their own). */
    /** Tests set this; null reads the address. */
    public static volatile Boolean HOSTED_FOR_TESTS;
    /** Whether this drive is a hosted API: a model's reasoning is not sent back there (FamiliarLoop), and the request takes the host's shape. */
    public boolean hostedApi() { return HOSTED_FOR_TESTS != null ? HOSTED_FOR_TESTS : hostedApi(baseUrl); }

    /** OpenRouter, Gemini, Nebius, Hugging Face's router, DeepSeek, Mistral, Groq, xAI, Together, Fireworks, Moonshot: metered APIs that speak the OpenAI chat format. */
    public static boolean hostedApi(String url) {
        String h = hostOf(url);
        if (h == null) return false;
        for (String suffix : new String[]{"openrouter.ai", "googleapis.com", "nebius.com", "huggingface.co", "api.deepseek.com", "api.mistral.ai", "api.groq.com", "api.x.ai",
                "api.together.xyz", "api.fireworks.ai", "api.moonshot.ai", "api.cerebras.ai", "api.sambanova.ai"})
            if (h.endsWith(suffix)) return true;
        return false;
    }

    /**
     * The request as a hosted API takes it: llama.cpp's template and thinking-budget fields are dropped (OpenAI-style APIs refuse or
     * ignore an unknown field), on OpenRouter only the fields the model's endpoints take are sent (its models list says; a request
     * naming one they do not take is routed to no endpoint) and the effort goes in its own field, and a call marked as needing no
     * thinking asks instead for little of it, in each API's own word — a reasoning model that thinks through the whole answer budget
     * gives an empty one-word answer.
     */
    public static ObjectNode hostedShape(ObjectNode body, String url) {
        JsonNode kw = body.remove("chat_template_kwargs");
        body.remove("thinking_budget_tokens");
        boolean quick = kw != null && kw.path("enable_thinking").isBoolean() && !kw.path("enable_thinking").asBoolean();
        String h = hostOf(url);
        if (h == null) return body;
        boolean router = openRouter(url);
        routed(body, url);   // a router is told which providers to leave out, on a body shaped here for a probe too
        if (quick && templateHost(h)) {
            // a host that runs vLLM hands the field to the model's own template, whose word for no thinking differs by model (DeepSeek's is
            // "thinking"): both are said. Without it a decision through Nebius thought through its whole budget and came back cut (2026-10-16).
            ObjectNode t = body.putObject("chat_template_kwargs"); t.put("enable_thinking", false); t.put("thinking", false);
        }
        if (quick && h.endsWith("api.deepseek.com")) body.putObject("thinking").put("type", "disabled");   // DeepSeek's own API has its own field
        if (!router && body.has("reasoning_effort")) {
            String e = body.path("reasoning_effort").asText("");
            if (e.equals("on") || e.equals("off")) body.remove("reasoning_effort");   // the switch is OpenRouter's reasoning.enabled; other hosts take an effort only
        }
        if (router) {
            Set<String> ok = OpenRouterModels.supportedParameters(body.path("model").asText(""));
            // OpenRouter's word for the effort is reasoning.effort; reasoning_effort is dropped where the model takes neither
            if (body.has("reasoning_effort")) {
                String e = body.remove("reasoning_effort").asText("");
                // "on" and "off" are the switch (Kimi Code's words): through OpenRouter, reasoning.enabled. Measured 2026-10-17 on a
                // question that needs thought: GLM-5.3 reasoned 1,824 tokens with no field, 229 at effort high, 3,420 enabled;
                // Kimi K3 735, 502, 1,167. An effort is not more thinking on this wire; enabled is.
                if (ok == null || ok.contains("reasoning")) {
                    if (e.equals("on")) body.putObject("reasoning").put("enabled", true);
                    else if (e.equals("off")) { if (OpenRouterModels.reasoningMandatory(body.path("model").asText(""))) body.putObject("reasoning").put("effort", "low"); else body.putObject("reasoning").put("enabled", false); }
                    else if (!e.isBlank()) body.putObject("reasoning").put("effort", e);
                }
            }
            if (ok != null) for (String f : new String[]{"temperature", "top_p", "stop", "parallel_tool_calls", "seed", "frequency_penalty", "presence_penalty", "logit_bias", "logprobs", "response_format", "min_p", "top_k", "repetition_penalty"})
                if (body.has(f) && !ok.contains(f)) body.remove(f);
        }
        if (quick) {
            // the thinking counts against the answer's budget on every hosted API, and a model that will not stop thinking (MiniMax M3 through
            // OpenRouter, 2026-10-16: a 1,200-token decision all thinking, the answer cut) must still get its answer out
            if (body.path("max_tokens").asInt(0) < QUICK_FLOOR) body.put("max_tokens", QUICK_FLOOR);
            if (router) {
                // off where the model allows it (OpenRouter's models list says), else as little as it allows
                if (OpenRouterModels.reasoningMandatory(body.path("model").asText(""))) body.putObject("reasoning").put("effort", "low");
                else body.putObject("reasoning").put("enabled", false);
            }
            else if (h.endsWith("googleapis.com")) body.put("reasoning_effort", "low");
        }
        return body;
    }

    /** Hosts that run vLLM and hand {@code chat_template_kwargs} to the model's template: Nebius (measured), Hugging Face's router, Together, Fireworks. */
    static boolean templateHost(String h) {
        for (String s : new String[]{"nebius.com", "huggingface.co", "api.together.xyz", "api.fireworks.ai"}) if (h.endsWith(s)) return true;
        return false;
    }

    /** OpenRouter's models list, read once (no key needed): whether a model's reasoning can be turned off, and which request fields it takes. */
    static final class OpenRouterModels {
        record Entry(boolean reasoningMandatory, Set<String> parameters) { }
        private static volatile Map<String, Entry> entries;
        /** Tests set this; null reads the list. */
        static volatile Map<String, Entry> OVERRIDE;
        private static Map<String, Entry> list() {
            Map<String, Entry> m = OVERRIDE != null ? OVERRIDE : entries;
            if (m != null) return m;
            m = new HashMap<>();
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create("https://openrouter.ai/api/v1/models")).timeout(Duration.ofSeconds(20)).GET().build();
                HttpResponse<String> r = SHARED_HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 200) for (JsonNode x : new ObjectMapper().readTree(r.body()).path("data")) {
                    Set<String> p = new HashSet<>();
                    for (JsonNode q : x.path("supported_parameters")) p.add(q.asText());
                    m.put(x.path("id").asText(""), new Entry(x.path("reasoning").path("mandatory").asBoolean(false), p));
                }
            } catch (Exception e) { log.warn("OpenRouter's models list could not be read ({}); decisions ask for little reasoning rather than none, and every field is sent", e.getMessage()); }
            entries = m;
            return m;
        }
        /** Whether the list carries this id at all: a model's free twin is {@code <id>:free}, listed beside it when the provider offers one. */
        public static boolean knows(String model) { return model != null && list().containsKey(model); }
        /** Unknown: ask for little, which every model takes. */
        static boolean reasoningMandatory(String model) { Entry e = list().get(model); return e == null || e.reasoningMandatory(); }
        /** The request fields the model's endpoints take, or null for a model the list does not know. */
        static Set<String> supportedParameters(String model) { Entry e = list().get(model); return e == null ? null : e.parameters(); }
    }

    /** A 429: the server's rate limit, to be waited out. */
    static boolean limited(HttpResponse<String> resp) { return resp.statusCode() == 429; }

    /** The seconds the server asks us to wait, from its retry-after header; 0 when it names none. */
    static long retryAfterSeconds(HttpResponse<String> resp) {
        return resp.headers().firstValue("retry-after").map(v -> { try { return Long.parseLong(v.strip()); } catch (NumberFormatException e) { return 0L; } }).orElse(0L);
    }

    /**
     * A DETERMINISTIC, no-thinking prose completion for classification/localization steps — temperature 0
     * and {@code enable_thinking:false}. This 9B is a reasoning model: left thinking-on it fills
     * {@code reasoning_content} and varies its surface answer run-to-run, so a "name the single root-cause
     * service" step misses intermittently (measured ~1 in 3 on the refstack localizer). A classifier wants
     * the SAME answer for the same evidence — unlike the creative loop path, which stays temp 0.7. Returns
     * the message content (falling back to reasoning_content), or "" on any failure.
     */
    public String classify(ArrayNode messages, int maxTokens) {
        if (AtEnd.ending()) return "";   // as a decision that failed
        lastMaxTokens = maxTokens;   // the limit asked for; under a ceiling, the one each request went with (sending)
        Call c = callOpens();
        try { return classifyCall(messages, maxTokens); } finally { callCloses(c); settleOpen(Ceiling.Ended.UNKNOWN); }
    }

    private String classifyCall(ArrayNode messages, int maxTokens) {
        ObjectNode body = json.createObjectNode();
        body.put("model", model);
        body.set("messages", messages);
        body.put("max_tokens", maxTokens);
        // CODEZAIKU_TEMP=none: the model rejects any temperature (the hosted Claude models do), here as in chat()
        if (!"none".equalsIgnoreCase(Config.get("CODEZAIKU_TEMP"))) body.put("temperature", 0.0);
        body.putObject("chat_template_kwargs").put("enable_thinking", false);
        offLevel(body);   // to a template that takes thinking off only with its level "off"
        body.put("stream", false);
        if (bedrock != null) {
            try {
                ObjectNode msg = accept(bedrock.chat(model, body, driveTimeout()), "bedrock");
                String content = msg.path("content").asText("");
                return content.isBlank() ? msg.path("reasoning_content").asText("") : content;
            } catch (Ceiling.Reached e) { throw e; }   // not made: the run ends at its ceiling
            catch (RuntimeException e) { log.warn("classify() failed against bedrock: {}", e.getMessage()); return ""; }
        }
        if (openai != null) {
            try { return accept(openai.chat(model, body, driveTimeout()), "openai").path("content").asText(""); }
            catch (Ceiling.Reached e) { throw e; }   // not made: the run ends at its ceiling
            catch (RuntimeException e) { log.warn("classify() failed against openai: {}", e.getMessage()); return ""; }
        }
        if (hostedApi()) hostedShape(body, baseUrl);
        if (claude != null) {
            try {
                ObjectNode msg = accept(claude.chat(model, body, driveTimeout(), null, null), "claude");
                return msg.path("content").asText("");
            } catch (Ceiling.Reached e) { throw e; }   // not made: the run ends at its ceiling
            catch (RuntimeException e) { log.warn("classify() failed against the Claude API: {}", e.getMessage()); return ""; }
        }
        try {
            String payload = json.writeValueAsString(body);
            // the same limit as a working call: on a slow or busy server a long no-thinking answer (a plan) needs more than the
            // fixed five minutes, and a call that ran out of time makes the next one wait twice as long
            HttpRequest req = askWhoServes(auth(HttpRequest.newBuilder(URI.create(baseUrl + "/v1/chat/completions"))))
                    .timeout(callLimit(maxTokens, promptChars(body, payload.length()))).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(routed(payload))).build();
            long sentAt = System.nanoTime();
            HttpResponse<String> resp = send(req);
            if (nothingGenerated(resp.statusCode(), resp.body())) generatedNothing();
            if (learnOffLevel(body, resp.statusCode(), resp.body())) return classifyCall(messages, maxTokens);   // asked again at once with the level "off"
            if (resp.statusCode() != 200) {
                String nobody = nobodyServes(baseUrl, model, resp.statusCode(), resp.body());
                if (nobody != null) { log.warn("classify: {}", nobody); return ""; }
                log.warn("classify HTTP {}: {}", resp.statusCode(),
                        resp.body().length() > 200 ? resp.body().substring(0, 200) : resp.body());
                return "";
            }
            JsonNode parsed = json.readTree(resp.body());
            JsonNode msg = parsed.path("choices").path(0).path("message");
            lastCompletionTokens = parsed.path("usage").path("completion_tokens").asInt(0);
            // A decision's tokens are the job's tokens too: counted like a turn's (they were not, so an overseer's plan and reviews, all
            // decisions, had no cost on the model line or in the ledger, 2026-10-18)
            answered();
            spentUnderCeiling(parsed.path("usage"));
            { JsonNode u = parsed.path("usage"); long[] acc = COUNT.get();
              if (acc != null && u.isObject()) { acc[0] += u.path("prompt_tokens").asLong(0); acc[1] += u.path("prompt_tokens_details").path("cached_tokens").asLong(0); acc[3] += u.path("completion_tokens").asLong(0); }
              if (!u.isObject()) unreportedForJob(); }   // no figure from the server: nothing counted, and the job knows one is missing
            // and who served it, through a router: the job's record names the provider of a decision too
            String who = served(whoServed(parsed));
            if (who != null) log.info("decision ← served by {}", who);
            noteSpeed(parsed, System.nanoTime() - sentAt);
            String content = msg.path("content").asText("");
            if (content.isBlank()) content = msg.path("reasoning_content").asText("");
            return content;
        } catch (HttpTimeoutException e) {
            timeoutsInARow++;
            log.warn("the model server did not finish a no-thinking call within {} s; the next call waits up to {} s", lastCallLimit == null ? "?" : lastCallLimit.toSeconds(),
                    callLimit(driveTimeout(), driveTimeoutMax(), generatedPerSecond, promptPerSecond, maxTokens, 0, timeoutsInARow).toSeconds());
            return "";
        } catch (Ceiling.Reached e) {
            throw e;   // not made: the run ends at its ceiling
        } catch (NotServed e) {
            // nothing was sent: a decision has no answer, and the job's next turn says why in the person's words
            log.warn("classify: {}", e.getMessage());
            return "";
        } catch (Exception e) {
            if (!aborted) log.warn("classify() failed against {}: {}", baseUrl, e.toString());   // a call the person stopped is no failure
            return "";
        }
    }

    /**
     * Ensure every tool_call's {@code function.arguments} in the history is VALID JSON, so the --jinja
     * template can re-render it without 500ing. Empty → "{}"; malformed → lenient-parse-and-reserialize,
     * else a valid placeholder that preserves a slice of the raw for debuggability. Mutates in place.
     */
    private void sanitizeToolCallArgs(ArrayNode messages) {
        if (messages == null) return;
        for (JsonNode m : messages) {
            JsonNode tcs = m.path("tool_calls");
            if (!tcs.isArray()) continue;
            for (JsonNode tc : tcs) {
                JsonNode fn = tc.path("function");
                if (!fn.isObject() || !fn.path("arguments").isTextual()) continue;
                String args = fn.path("arguments").asText();
                if (args.isBlank()) { ((ObjectNode) fn).put("arguments", "{}"); continue; }
                try { json.readTree(args); continue; } catch (Exception malformed) { /* repair below */ }
                ((ObjectNode) fn).put("arguments", repairJson(args));
                log.warn("sanitized malformed tool_call args in history ({} chars) — prevented --jinja 500",
                        args.length());
            }
        }
    }

    /** Best-effort: lenient-parse then re-serialize to strict JSON; else a valid placeholder. Never throws. */
    private String repairJson(String raw) {
        try {
            JsonNode n = LENIENT.readTree(raw);
            if (n.isObject() || n.isArray()) return json.writeValueAsString(n);
        } catch (Exception ignored) { }
        try {
            return json.writeValueAsString(json.createObjectNode()
                    .put("_unparsed", raw.length() > 200 ? raw.substring(0, 200) : raw));
        } catch (Exception e) {
            return "{}";
        }
    }

    /** Does this 5xx body signal that the MODEL's emitted tool call failed to parse (vs a real fault)? */
    private static boolean looksLikeToolCallParseError(String body) {
        if (body == null) return false;
        String b = body.toLowerCase();
        return b.contains("tool call") || b.contains("tool_call")
                || (b.contains("parse") && b.contains("arguments"));
    }

    /**
     * RECOVERY for the --jinja malformed-tool-call 500: re-request the same turn in TEXT mode
     * (tool_choice="none", so the server does NO grammar tool parse and cannot 500) with a nudge to
     * re-emit the intended action as one fenced json block, then salvage it into a normal tool_calls
     * message the loop executes unchanged. Returns null on any failure (caller then throws as before).
     */
    private ObjectNode recoverMalformedToolCall(ArrayNode messages, ArrayNode tools, int maxTokens) {
        try {
            log.info("drive 500 on tool-call parse — attempting text-mode recovery (tools omitted)");
            ArrayNode recov = messages.deepCopy();
            recov.addObject().put("role", "user").put("content",
                    "Your previous tool call could not be parsed (malformed JSON arguments). Re-emit your "
                    + "intended action as ONE fenced json block and nothing else:\n```json\n"
                    + "{\"name\": \"<tool_name>\", \"arguments\": { ... }}\n```\n"
                    + "Every string value MUST be valid JSON: escape each embedded double-quote as \\\" and "
                    + "each newline as \\n. If the action writes a large file, write a SMALLER piece now "
                    + "(you can append the rest with follow-up edits).");
            ObjectNode body = json.createObjectNode();
            body.put("model", model);
            body.set("messages", recov);
            // Deliberately send NO `tools` and NO `tool_choice`: with `tools` present, llama.cpp --jinja keeps
            // the tool grammar active and 500s AGAIN on the model's output (even at tool_choice="none") — which
            // silently re-failed the whole recovery (battery55 py-n2: 20 parse-500s, 0 recoveries). Without
            // tools there is no grammar to trip, so the server returns plain prose we salvage the call from.
            body.put("max_tokens", maxTokens);
            body.put("temperature", 0.7);
            body.put("stream", false);
            HttpRequest req = askWhoServes(auth(HttpRequest.newBuilder(URI.create(baseUrl + "/v1/chat/completions"))))
                    .timeout(driveTimeout()).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(routed(json.writeValueAsString(body)))).build();   // with the router's list too: this request went without one before; a request of its own under a ceiling
            HttpResponse<String> resp = send(req);
            if (nothingGenerated(resp.statusCode(), resp.body())) generatedNothing();
            if (resp.statusCode() != 200) {
                log.warn("recovery re-request returned HTTP {} — cannot salvage", resp.statusCode());
                return null;
            }
            JsonNode answer = json.readTree(resp.body());
            // an answer like any other, whether or not a call is salvaged from it: its tokens counted, and through a router who served it
            counted(answer.path("usage"), served(whoServed(answer)), "recovery");
            JsonNode msg = answer.path("choices").path(0).path("message");
            String content = msg.path("content").asText("");
            if (content.isBlank()) content = msg.path("reasoning_content").asText("");
            ObjectNode synth = salvageToolCall(content);
            if (synth != null) log.info("recovered malformed tool call via text-mode re-request");
            else log.warn("recovery re-request succeeded (HTTP 200) but no tool call salvaged from prose");
            return synth;
        } catch (Ceiling.Reached e) {
            throw e;   // not made: the run ends at its ceiling
        } catch (Exception e) {
            log.warn("tool-call recovery attempt failed: {}", e.toString());
            return null;
        }
    }

    /**
     * Turn re-emitted prose ({@code {"name":..,"arguments":{..}}}, possibly fenced) into an assistant
     * message carrying a single {@code tool_calls} entry — the exact shape the loop consumes. Args are
     * stringified (the loop's parseArgs re-parses them, leniently). Null if no usable call is present.
     */
    private ObjectNode salvageToolCall(String content) {
        if (content == null || content.isBlank()) return null;
        String s = content.strip();
        int fence = s.indexOf("```");
        if (fence >= 0) {                              // strip a leading ```json fence + its closer
            int nl = s.indexOf('\n', fence);
            if (nl > 0) s = s.substring(nl + 1);
            int close = s.lastIndexOf("```");
            if (close >= 0) s = s.substring(0, close);
        }
        int a = s.indexOf('{'), b = s.lastIndexOf('}');
        if (a < 0 || b <= a) return null;
        s = s.substring(a, b + 1);
        JsonNode node;
        try { node = json.readTree(s); }
        catch (Exception e) { try { node = LENIENT.readTree(s); } catch (Exception e2) { return null; } }
        String name = node.path("name").asText("");
        if (name.isBlank()) return null;
        JsonNode argsNode = node.path("arguments");
        String argsStr = (argsNode.isObject() || argsNode.isArray()) ? argsNode.toString()
                : argsNode.isTextual() ? argsNode.asText() : "{}";
        ObjectNode out = json.createObjectNode();
        out.put("role", "assistant");
        out.putNull("content");
        ObjectNode call = out.putArray("tool_calls").addObject();
        call.put("id", "recovered_1");
        call.put("type", "function");
        ObjectNode fn = call.putObject("function");
        fn.put("name", name);
        fn.put("arguments", argsStr);
        return out;
    }

    /**
     * One streamed chat request, reassembled into the same {@code choices[0].message} object the
     * non-streaming path returns. Null on any failure — the caller falls back to a plain request.
     *
     * <p>The fiddly part is tool calls: the OpenAI stream format delivers them as DELTAS — a first
     * chunk carrying {@code index}, {@code id} and the function {@code name}, then chunks each
     * carrying a fragment of {@code arguments} — and the fragments are raw string pieces of a JSON
     * document, split anywhere. They are concatenated per index and only parsed by whoever consumes
     * the final message, exactly as with the non-streamed shape. Prose deltas go to the sink as they
     * arrive; tool-call deltas do not, because half a JSON argument is noise on a screen.
     */
    private ObjectNode chatStreaming(String payload) { return chatStreaming(payload, driveTimeout()); }

    /** {@code idle}: how long the stream may send nothing before it is given up. */
    ObjectNode chatStreaming(String payload, Duration idle) {
        var screen = onDelta.get();
        if (screen == null) return null;
        // what this stream put on the screen, so that a stream that breaks can say which part is not the answer
        StringBuilder shown = new StringBuilder();
        Consumer<String> sink = piece -> { shown.append(piece); screen.accept(piece); };
        try {
            HttpRequest req = chatRequest(driveTimeout(), payload);
            HttpResponse<InputStream> resp;
            long t0 = System.nanoTime();
            try { resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream()); }   // it returns once the answer's headers are in
            catch (IOException e) {
                SendGate.noAnswer(e, (System.nanoTime() - t0) / 1_000_000);
                settleOpen(SendGate.neverReached(e) ? Ceiling.Ended.NOTHING_GENERATED : Ceiling.Ended.UNKNOWN);   // under a ceiling: settled now
                throw e;
            }
            if (resp.statusCode() != 200) {
                String said;
                try (InputStream in = resp.body()) { said = new String(in.readNBytes(4096), StandardCharsets.UTF_8); }
                if (nothingGenerated(resp.statusCode(), said)) generatedNothing();
                if (resp.statusCode() / 100 == 4 && payload.contains("\"stream_options\"") && said.contains("stream_options")) {
                    streamUsageRefused = true;
                    log.info("the model server does not take stream_options (HTTP {}: {}); its streams are asked for without it", resp.statusCode(), said.length() > 160 ? said.substring(0, 160) : said);
                }
                return null;
            }
            // The request timeout ends when the headers arrive; after that a body read waits forever. A stream or
            // JSON body that sends nothing for a whole drive timeout is dead: the watchdog closes it, the read throws,
            // and the turn falls back to the plain request.
            final InputStream body = resp.body();
            streamInFlight = body;
            if (aborted) {
                try { body.close(); } catch (IOException ignored) { }
                streamInFlight = null;
                return null;
            }   // stopped between the headers and the first read
            final long idleNanos = idle.toNanos();
            final AtomicLong lastEvent = new AtomicLong(System.nanoTime());
            final AtomicBoolean over = new AtomicBoolean(false);
            Thread watchdog = new Thread(() -> {
                while (!over.get()) {
                    try { Thread.sleep(Math.min(1000L, Math.max(50L, idleNanos / 4_000_000L))); } catch (InterruptedException e) { return; }
                    if (!over.get() && System.nanoTime() - lastEvent.get() > idleNanos) {
                        log.warn("stream idle for {} ms, closing it", idle.toMillis());
                        try { body.close(); } catch (IOException ignored) { }
                        return;
                    }
                }
            }, "drive-stream-watchdog");
            watchdog.setDaemon(true);
            watchdog.start();
            // Non-streaming proxies and test stubs answer HTTP 200 with application/json even when stream=true was
            // requested: parse and emit directly so we do not waste a second round-trip falling back to a plain request.
            String contentType = resp.headers().firstValue("Content-Type").orElse("").strip().toLowerCase(Locale.ROOT);
            if (contentType.startsWith("application/json")) {
                try (body) {
                    ByteArrayOutputStream buf = new ByteArrayOutputStream();
                    byte[] chunk = new byte[8192];
                    int n;
                    while ((n = body.read(chunk)) != -1) {
                        if (n > 0) {
                            lastEvent.set(System.nanoTime());
                            buf.write(chunk, 0, n);
                        }
                    }
                    String raw = buf.toString(StandardCharsets.UTF_8);
                    JsonNode parsed = json.readTree(raw);
                    if (parsed.path("error").isObject() && !parsed.has("choices")) {
                        throw new IllegalStateException("drive answered an error: " + parsed.path("error").path("message").asText(raw));
                    }
                    ObjectNode msg = accept(parsed, raw);
                    noteSpeed(parsed, System.nanoTime() - t0);
                    try {
                        emitNonStreamed(msg, sink, onThink.get());
                    } catch (RuntimeException ignored) {
                        // Response is already billed and accepted; a UI callback failure must never trigger a duplicate retry.
                    }
                    return msg;
                } finally {
                    over.set(true);
                    watchdog.interrupt();
                    streamInFlight = null;
                }
            }
            boolean finished = false;
            try (var reader = new BufferedReader(
                    new InputStreamReader(body, StandardCharsets.UTF_8))) {
                var content = new StringBuilder();
                var toolNames = new TreeMap<Integer, String>();
                var toolIds = new TreeMap<Integer, String>();
                var toolArgs = new TreeMap<Integer, StringBuilder>();
                var summaries = new TreeMap<Integer, SummaryStream>();
                String streamedBy = null;   // the provider the router names, on its final chunk
                JsonNode usage = null;      // the token counts, on the last chunk that carries them
                String finish = "";
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data:")) continue;
                    String data = line.substring(5).strip();
                    lastEvent.set(System.nanoTime());
                    if (data.equals("[DONE]")) { finished = true; break; }
                    JsonNode chunk = json.readTree(data);
                    JsonNode choice = chunk.path("choices").path(0);
                    // A provider that fails after the reply began cannot change the 200 already sent: the error comes as a chunk, with an
                    // error object at the top and finish_reason "error" (OpenRouter's streaming page). The call failed, as a plain answer
                    // that carries an error is a failed call; and as every failed stream, it falls back to the plain request.
                    if (chunk.path("error").isObject() || "error".equals(choice.path("finish_reason").asText("")))
                        throw new IOException("the model server reported an error in the middle of the reply: " + chunk.path("error").path("message").asText("(no message)"));
                    String named = whoServed(chunk);
                    if (named != null) streamedBy = named;
                    if (chunk.path("usage").isObject()) usage = chunk.path("usage");   // every chunk may carry the field, null until the last
                    if (choice.hasNonNull("finish_reason")) { finished = true; finish = choice.path("finish_reason").asText(""); }
                    JsonNode delta = choice.path("delta");
                    String piece = delta.path("content").asText(null);
                    if (piece != null && !piece.isEmpty()) {
                        content.append(piece);
                        sink.accept(piece);
                    }
                    // Reasoning models (gemma under --jinja, the 27B) think out loud in
                    // reasoning_content before the tool call — verified against the live server,
                    // where an entire turn's visible streaming WAS the reasoning. It goes to the
                    // sink so the person watches the model think, but never into the message:
                    // downstream must see exactly the non-streamed shape, which drops reasoning.
                    String think = delta.path("reasoning_content").asText(null);
                    if (think != null && !think.isEmpty()) {
                        var t = onThink.get();
                        (t != null ? t : sink).accept(think);
                    }
                    for (JsonNode tc : delta.path("tool_calls")) {
                        int idx = tc.path("index").asInt(0);
                        if (tc.hasNonNull("id")) toolIds.put(idx, tc.get("id").asText());
                        JsonNode fn = tc.path("function");
                        if (fn.hasNonNull("name")) toolNames.put(idx, fn.get("name").asText());
                        if (fn.hasNonNull("arguments")) {
                            String frag = fn.get("arguments").asText();
                            toolArgs.computeIfAbsent(idx, k -> new StringBuilder()).append(frag);
                            // The loop runs with tool_choice=required, so the model NEVER produces
                            // plain content — measured on the first live streaming run, where a
                            // whole turn streamed and the screen showed nothing. The prose a person
                            // actually reads is the summary argument of the finishing tool, so THAT
                            // is what streams: decoded incrementally out of the JSON fragments,
                            // which split anywhere, including mid-escape.
                            String name = toolNames.get(idx);
                            if ("task_done".equals(name) || "task_blocked".equals(name)) {
                                summaries.computeIfAbsent(idx,
                                                k -> new SummaryStream("task_done".equals(name)
                                                        ? "summary" : "reason", sink))
                                        .feed(frag);
                            }
                        }
                    }
                }
                // A connection that drops mid-answer ends the read the same way a finished stream does. Without this
                // check half a tool call came back as a whole message, and its cut-off arguments went to the tool.
                if (!finished) throw new IOException("the stream ended with no finish_reason and no [DONE] after " + content.length() + " chars");
                ObjectNode msg = json.createObjectNode();
                msg.put("role", "assistant");
                msg.put("content", content.toString());
                if (!toolNames.isEmpty()) {
                    var arr = msg.putArray("tool_calls");
                    toolNames.forEach((idx, name) -> {
                        var one = arr.addObject();
                        one.put("id", toolIds.getOrDefault(idx, "call_" + idx));
                        one.put("type", "function");
                        var fn = one.putObject("function");
                        fn.put("name", name);
                        fn.put("arguments", toolArgs.getOrDefault(idx, new StringBuilder()).toString());
                    });
                }
                // taken in once the stream has ended whole, as a plain answer is: how it ended, its tokens counted, who served it. A
                // stream that fails falls back to a plain request, which is the one counted and served.
                lastFinishReason = finish;
                counted(usage, served(streamedBy), "stream");
                return msg;
            } finally {
                over.set(true);
                watchdog.interrupt();
                streamInFlight = null;
            }
        } catch (Ceiling.Reached | IllegalStateException e) {
            throw e;   // nothing was sent (NotServed), ceiling hit, or explicit server error: do not retry as a duplicate request
        } catch (Exception e) {
            if (aborted || Thread.currentThread().isInterrupted()) return null;   // stopped by the person: the caller ends the call
            log.warn("streaming failed ({}), falling back to a plain request", e.toString());
            // part of the reply is on the screen and it is not the answer: whoever shows it is told, before the reply is asked for again
            var broken = onBroken.get();
            if (broken != null && shown.length() > 0) { try { broken.accept(shown.toString()); } catch (RuntimeException ignored) { } }
            return null;
        }
    }

    private static void emitNonStreamed(ObjectNode msg, Consumer<String> sink, Consumer<String> thinkSink) {
        String think = msg.path("reasoning_content").asText(null);
        if (think != null && !think.isEmpty() && thinkSink != null) thinkSink.accept(think);
        String content = msg.path("content").asText(null);
        if (content != null && !content.isEmpty()) sink.accept(content);
        for (JsonNode tc : msg.path("tool_calls")) {
            String name = tc.path("function").path("name").asText("");
            if ("task_done".equals(name) || "task_blocked".equals(name)) {
                String argsText = tc.path("function").path("arguments").asText("");
                if (!argsText.isEmpty()) {
                    new SummaryStream("task_done".equals(name) ? "summary" : "reason", sink).feed(argsText);
                }
            }
        }
    }

    /**
     * Streams ONE string field's value out of a JSON object that arrives in arbitrary fragments.
     *
     * <p>Looks for {@code "<field>"}, then the colon, then the opening quote, then emits decoded
     * characters until the unescaped closing quote. Fragments split anywhere — inside the key,
     * inside an escape, inside a {@code \\u} sequence — because that is how tool-call deltas
     * actually arrive. Unknown escapes pass through as their literal character; a malformed tail is
     * simply not emitted, since the fully reassembled arguments are parsed downstream anyway and
     * this exists only so a person watches the answer appear instead of a silent turn.
     */
    public static final class SummaryStream {
        private final String needle;
        private final Consumer<String> sink;
        private final StringBuilder window = new StringBuilder();
        private int state = 0;         // 0=looking for key, 1=looking for opening quote, 2=in value, 3=done
        private boolean escaping = false;
        private int uLeft = 0;
        private final StringBuilder uHex = new StringBuilder();

        public SummaryStream(String field, Consumer<String> sink) {
            this.needle = "\"" + field + "\"";
            this.sink = sink;
        }

        public void feed(String fragment) {
            for (int i = 0; i < fragment.length() && state != 3; i++) {
                char c = fragment.charAt(i);
                switch (state) {
                    case 0 -> {
                        window.append(c);
                        if (window.length() > needle.length()) window.deleteCharAt(0);
                        if (window.toString().equals(needle)) state = 1;
                    }
                    case 1 -> { if (c == '"') state = 2; }
                    case 2 -> {
                        if (uLeft > 0) {
                            uHex.append(c);
                            if (--uLeft == 0) {
                                try { sink.accept(String.valueOf((char) Integer.parseInt(uHex.toString(), 16))); }
                                catch (NumberFormatException ignored) { }
                                uHex.setLength(0);
                            }
                        } else if (escaping) {
                            escaping = false;
                            switch (c) {
                                case 'n' -> sink.accept("\n");
                                case 't' -> sink.accept("\t");
                                case 'r' -> { }
                                case 'u' -> uLeft = 4;
                                default -> sink.accept(String.valueOf(c));
                            }
                        } else if (c == '\\') {
                            escaping = true;
                        } else if (c == '"') {
                            state = 3;
                        } else {
                            sink.accept(String.valueOf(c));
                        }
                    }
                    default -> { }
                }
            }
        }
    }
}
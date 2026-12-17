package org.codezaiku;

import org.codezaiku.exec.Programs;
import org.codezaiku.research.LibraryBridge;
import org.codezaiku.tools.WebSearchTool;

import org.codezaiku.drive.DriveClient;
import org.codezaiku.drive.SavedModels;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * `codezaiku setup`: the first ten minutes, as questions with defaults. Which model server (one that is
 * running, one this machine serves on demand, or a hosted API with a key), a web search backend, the
 * programs that should reach CodeZaiku over MCP, and ResearchZosho if wanted. Every step is skippable and
 * every answer lands in the settings file, so the same questions can be answered later by hand.
 *
 * <p>Probing and acting are behind {@link Probe} and {@link Acts}, so a test scripts the whole wizard
 * without a network, a model or a program to register with.
 */
public final class Setup {

    private static final ObjectMapper J = new ObjectMapper();

    /** What setup asks of the outside world. */
    /** The hello test's reading of a 200 reply: the words; else a reply that thought and ran out of room still answered; else an empty reply, said as the server's. */
    static String helloReply(String responseBody) {
        try {
            JsonNode j = J.readTree(responseBody);
            JsonNode msg = j.path("choices").path(0).path("message");
            String text = msg.path("content").asText("").strip();
            if (!text.isEmpty()) return text;
            String thought = msg.path("reasoning_content").asText(msg.path("reasoning").asText("")).strip();
            if (!thought.isEmpty()) return "(it answered; it thinks before it speaks, and the test's room went to the thinking)";
            return "(an empty reply, but it answered; the address works — check the model name if it keeps saying nothing)";
        } catch (Exception e) { return "!the server answered, but not with a chat completion"; }
    }

    public interface Probe {
        /** Model ids a server offers at {@code base}, or null when nothing answers there. */
        List<String> models(String base, String key);
        /** One short chat with {@code model}; the reply text, or a one-line reason it failed prefixed with "!". */
        String chat(String base, String model, String key);
        /** Whether a SearXNG at {@code base} answers a JSON search. */
        default boolean searxng(String base) { return false; }
        /** Whether the Brave Search API accepts {@code key}. */
        default boolean brave(String key) { return false; }
    }

    /** What setup does to the machine. */
    public interface Acts {
        /** Whether a command (claude, codex, gemini…) is on this machine. */
        default boolean have(String command) { return false; }
        /** Run a host's own registration command; "connected" or its output, "!reason" on failure. */
        default String register(String command, List<String> args) throws Exception { return "!" + command + " is not available"; }
        /** The codezaiku launcher a program should be given. */
        default String launcher() { return "codezaiku"; }
        /** One sentence on serving a model on this machine on demand, or null when it cannot (ModelServer.offer). */
        default String modelOffer() { return null; }
        /** Set the model server on demand up; the model's name, or "!reason". */
        default String modelServe(PrintStream out) { return "!not on this machine"; }
        /** Whether ResearchZosho is installed here. */
        default boolean libraryInstalled() { return true; }
        /** Install ResearchZosho and run its setup; 0 when done. */
        default int installLibrary(PrintStream out) { return 1; }
    }

    record Host(String command, String name) { }
    static final List<Host> HOSTS = List.of(new Host("claude", "Claude Code"), new Host("codex", "Codex"), new Host("gemini", "Gemini CLI"));
    /** Where a local model server usually is, in the order worth trying; the on-demand proxy first. */
    static final String[] USUAL = {ModelServer.URL, "http://localhost:8200", "http://localhost:11434", "http://localhost:8080", "http://localhost:1234"};

    private final BufferedReader in;
    private final PrintStream out;
    private final Probe probe;
    private final Acts acts;
    private final boolean yes;

    public Setup(BufferedReader in, PrintStream out, Probe probe, Acts acts, boolean yes) {
        this.in = in; this.out = out; this.probe = probe; this.acts = acts; this.yes = yes;
    }

    public static Probe liveProbe() {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
        return new Probe() {
            @Override public List<String> models(String base, String key) {
                try {
                    var b = HttpRequest.newBuilder(URI.create(Config.driveBase(base) + "/v1/models")).timeout(Duration.ofSeconds(6)).GET();
                    if (key != null && !key.isBlank()) b.header("Authorization", "Bearer " + key.strip());
                    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
                    if (r.statusCode() != 200) return null;
                    List<String> ids = new ArrayList<>();
                    for (JsonNode m : J.readTree(r.body()).path("data")) if (m.hasNonNull("id")) ids.add(m.get("id").asText());
                    return ids;
                } catch (Exception e) { return null; }
            }
            @Override public String chat(String base, String model, String key) {
                try {
                    ObjectNode body = J.createObjectNode();
                    body.put("model", model); body.put("max_tokens", 400);   // a reasoning model thinks first; 64 tokens left no room for the word
                    body.putArray("messages").addObject().put("role", "user").put("content", "Reply with the single word ready.");
                    DriveClient.routed(body, base);   // a router is told which providers to leave out, on this hello as on every request of a job
                    // and when nobody is left to serve the model, the hello is not sent: the person reads which setting allows them, as a job says it
                    String nobody = DriveClient.nobodyServes(base, model);
                    if (nobody != null) return "!" + nobody.replaceFirst("\\.$", "");
                    var b = HttpRequest.newBuilder(URI.create(Config.driveBase(base) + "/v1/chat/completions")).timeout(Duration.ofSeconds(120))
                            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(J.writeValueAsString(body)));
                    if (key != null && !key.isBlank()) b.header("Authorization", "Bearer " + key.strip());
                    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
                    if (r.statusCode() != 200) {
                        String refused = DriveClient.nobodyServes(base, model, r.statusCode(), r.body());   // the router's own word that nobody is left, said as a job says it
                        if (refused != null) return "!" + refused.replaceFirst("\\.$", "");
                        String said = r.body() == null ? "" : r.body().replaceAll("\\s+", " ").strip();
                        if (said.length() > 160) said = said.substring(0, 160) + "…";
                        return "!the server answered HTTP " + r.statusCode() + (said.isEmpty() ? (r.statusCode() == 404 ? ": it has no chat for this model" : "") : ": " + said);
                    }
                    return helloReply(r.body());
                } catch (Exception e) { return "!" + e.getMessage(); }
            }
            // without a search: a search for "test" was passed on by the SearXNG to every engine it has (WebSearchTool.searxngCheck)
            @Override public boolean searxng(String base) { return WebSearchTool.searxngCheck(base).ready(); }
            @Override public boolean brave(String key) {
                try {
                    HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("https://api.search.brave.com/res/v1/web/search?q=test&count=1"))
                            .timeout(Duration.ofSeconds(15)).header("Accept", "application/json").header("X-Subscription-Token", key.strip()).GET().build(), HttpResponse.BodyHandlers.ofString());
                    return r.statusCode() == 200;
                } catch (Exception e) { return false; }
            }
        };
    }

    public static Acts liveActs() {
        return new Acts() {
            @Override public boolean have(String command) {
                return Programs.find(null, command).found();   // on the PATH where no job writes: the one that would be run
            }
            @Override public String register(String command, List<String> args) throws Exception {
                List<String> cmd = new ArrayList<>(); cmd.add(command); cmd.addAll(args);
                Process p = Programs.builder(null, cmd).redirectErrorStream(true).start();
                String o = new String(p.getInputStream().readAllBytes());
                return p.waitFor() == 0 ? "connected" : "!" + o.strip();
            }
            @Override public String launcher() {
                Path root = SelfUpdate.root();
                if (root != null) {
                    Path bin = root.resolve("bin").resolve(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "codezaiku.bat" : "codezaiku");
                    if (Files.exists(bin)) return bin.toAbsolutePath().toString();
                }
                return "codezaiku";
            }
            @Override public String modelOffer() { return ModelServer.offer(); }
            @Override public String modelServe(PrintStream out) { return ModelServer.install(null, "all", ModelServer.DEFAULT_IDLE_MINUTES, false, out); }
            @Override public boolean libraryInstalled() { return ResearchZoshoInstall.installedVersion() != null; }
            @Override public int installLibrary(PrintStream out) { return ResearchZoshoInstall.door(new String[0], out); }
        };
    }

    /** How this install is updated, in the words setup ends with: by itself (and the command that turns it off), or how else. */
    static String updatesSaid() {
        String mode = SelfUpdate.mode(), notHere = SelfUpdate.notHere();
        if (notHere != null) return "Updates: " + notHere;
        if (mode.equals("auto")) { AutoUpdate.markTold(); return SelfUpdate.AUTO_SAID; }
        if (mode.equals("off")) return "Updates: automatic updates and the check for new releases are off (your setting). codezaiku update now updates by hand.";
        return "Updates: CodeZaiku says when a new release is out, and codezaiku update now installs it (codezaiku update auto on lets it do so by itself).";
    }

    String ask(String question, String dflt) throws IOException {
        String shown = dflt == null || dflt.isEmpty() ? "" : " [" + dflt + "]";
        out.print(question + shown + " ");
        out.flush();
        if (yes) { out.println(dflt == null ? "" : dflt); return dflt == null ? "" : dflt; }
        String line = in.readLine();
        if (line == null) return dflt == null ? "" : dflt;
        line = line.strip();
        return line.isEmpty() ? (dflt == null ? "" : dflt) : line;
    }

    boolean yesNo(String question, boolean dflt) throws IOException {
        String a = ask(question, dflt ? "Y/n" : "y/N");
        if (a.equals("Y/n")) return true;
        if (a.equals("y/N")) return false;
        a = a.toLowerCase(Locale.ROOT);
        return a.startsWith("y") || a.equals("yes") ? true : a.startsWith("n") ? false : dflt;
    }

    static boolean local(String base) {
        String b = base.toLowerCase(Locale.ROOT);
        return b.contains("localhost") || b.contains("127.0.0.1") || b.contains("://[::1]") || b.contains("://10.") || b.contains("://192.168.") || b.contains("://172.");
    }

    /**
     * Which of the server's models to use, settled by asking it for one word. With one model, or a model the machine
     * just started itself ({@code preset}), there is nothing to choose. With several the person is told what the choice
     * is, sees them numbered with the ones that cannot chat marked, and gets the model already in the settings as the
     * default. A choice that does not answer is not saved while another is left to try: the person is told why and asked
     * again. When nothing answers, the first choice is saved and said to be unchecked, so setup can still finish while
     * a model is loading.
     */
    String settleModel(String base, String key, List<String> offeredIds, String preset) throws IOException {
        List<String> ids = offeredIds == null ? List.of() : offeredIds;
        String configured = Config.get("CODEZAIKU_MODEL");
        String wait = base.equals(ModelServer.URL) ? " (the first request starts the model; a moment)" : "";
        if (preset != null || ids.size() <= 1) {
            String only = preset != null ? preset : ids.isEmpty()
                    // a server that lists nothing (some hosted APIs): the name has to come from the person
                    ? ask("   The server did not list its models. Which model should CodeZaiku use? (its name, as the provider writes it)", configured == null || configured.isBlank() ? "local-model" : configured)
                    : ids.get(0);
            out.print("   Asking " + only + " for one word" + wait + "… ");
            out.flush();
            String reply = probe.chat(base, only, key);
            out.println(reply.startsWith("!") ? "no: " + reply.substring(1) + "\n   Saved anyway; `codezaiku doctor` re-checks it." : "it answered: \"" + reply + "\"");
            return only;
        }
        out.println("   This server has " + ids.size() + " models. Pick the one CodeZaiku should work with. It has to be a chat model:");
        out.println("   one that answers questions, not one that only turns text into numbers for search.");
        int width = 0;
        for (String id : ids.subList(0, Math.min(20, ids.size()))) width = Math.max(width, id.length());
        for (int i = 0; i < Math.min(20, ids.size()); i++) {
            String id = ids.get(i);
            String note = ModelChoice.looksUnableToChat(id) ? "looks like an embedding or ranking model: it cannot chat" : id.equals(configured) ? "in your settings" : "";
            out.println(String.format("     %2d. %-" + width + "s%s", i + 1, id, note.isEmpty() ? "" : "   (" + note + ")"));
        }
        if (ids.size() > 20) out.println("     … and " + (ids.size() - 20) + " more; type a name to use one of them.");
        List<String> left = new ArrayList<>(ids);
        String firstChoice = null;
        int asked = 0;
        while (!left.isEmpty() && asked++ < ids.size() + 5) {      // the cap is for a person who keeps typing names the server does not have
            String dflt = ModelChoice.preferred(left, configured);
            String answer = ask("   Which one? (number or name)", dflt);
            String choice = answer;
            if (answer.matches("\\d{1,3}")) {
                int n = Integer.parseInt(answer);
                if (n < 1 || n > ids.size()) { out.println("   There is no number " + n + " in the list."); continue; }
                choice = ids.get(n - 1);
            }
            if (firstChoice == null) firstChoice = choice;
            out.print("   Asking " + choice + " for one word" + wait + "… ");
            out.flush();
            String reply = probe.chat(base, choice, key);
            if (!reply.startsWith("!")) {
                out.println("it answered: \"" + reply + "\"");
                return choice;
            }
            out.println("no: " + reply.substring(1));
            left.remove(choice);
            if (!left.isEmpty()) out.println("   " + choice + " did not answer a chat request, so it is not saved. Pick another.");
        }
        out.println("   None of them answered. Saved " + firstChoice + " unchecked; if the model is still loading, `codezaiku doctor` re-checks it.");
        return firstChoice;
    }

    /** The wizard. {@code offerPrograms}: the MCP registration step; {@code offerLibrary}: the ResearchZosho step. */
    public int run(boolean offerPrograms, boolean offerLibrary) throws Exception {
        out.println("CodeZaiku setup. Your settings go in " + Config.userConfigPath() + "; every question has a default, Enter takes it.");
        out.println();

        // 1. the model server
        out.println("1. The model. CodeZaiku drives a model that speaks the OpenAI chat API: a local server (llama.cpp, Ollama, LM Studio)");
        out.println("   or a hosted API with a key (OpenAI, DeepSeek, Gemini, OpenRouter and others).");
        // a key is sent where the rule of every request sends it (DriveClient.keyFor): the key kept for the host, or the one in the settings
        // to the host of the model server the settings name, and to no other; a key typed here is the one in the settings from now on
        String base = null, model = null, key = null;
        boolean typedKey = false;
        List<String> offered = null;      // the models of the server that was chosen; which one is settled below, by asking it
        String current = Config.get("CODEZAIKU_DRIVE");
        List<String> candidates = new ArrayList<>();
        if (current != null && !current.isBlank()) candidates.add(current);
        for (String u : USUAL) if (!candidates.contains(u)) candidates.add(u);
        for (String cand : candidates) {
            List<String> ids = probe.models(cand, local(cand) ? null : DriveClient.keyFor(cand));
            if (ids == null) continue;
            out.println("   Found a model server at " + cand + (ids.isEmpty() ? "." : " offering " + String.join(", ", ids.subList(0, Math.min(5, ids.size()))) + (ids.size() > 5 ? ", …" : "") + ".")
                    + (cand.equals(current) ? " It is the one in your settings." : ""));
            if (yesNo("   Use it?", true)) {
                base = cand;
                key = local(cand) ? null : DriveClient.keyFor(cand);
                offered = ids;
            }
            break;
        }
        if (base == null) {
            out.println("   No model server was found on the usual local ports.");
            String offer = acts.modelOffer();
            if (offer != null && yesNo("   " + offer + " Set it up?", true)) {
                String r = acts.modelServe(out);
                if (r.startsWith("!")) out.println("   not set up: " + r.substring(1));
                else { base = ModelServer.URL; model = r; }
            }
        }
        if (base == null) {
            String typed = ask("   Where is your model server? (an address such as http://localhost:11434, or a host word: anthropic, openai, openrouter, gemini, nebius, huggingface, deepseek; or leave blank)", "");
            if (!typed.isBlank()) {
                base = SavedModels.hostAddress(typed);
                key = local(base) ? null : DriveClient.keyFor(base);
                if (!local(base) && (key == null || key.isBlank())) {
                    String k = ask("   Does it need a key? (paste it, or leave blank)", "");
                    if (!k.isBlank()) { key = k; typedKey = true; }
                }
                offered = probe.models(base, key);
            }
        }
        if (base != null) {
            model = settleModel(base, local(base) ? null : key, offered, model);
            Config.set("CODEZAIKU_DRIVE", base);
            if (model != null && !model.isBlank()) Config.set("CODEZAIKU_MODEL", model);
            if (typedKey && !local(base)) Config.set("CODEZAIKU_API_KEY", key);
        } else {
            out.println("   No model server set. `codezaiku model detect` finds one later, `codezaiku model use <address>` names it.");
        }
        out.println();

        // 2. web search
        out.println("2. Web search, for research runs. A Brave Search API key (free plan) or a SearXNG address; without either the");
        out.println("   runs reach only Wikipedia and the paper indexes. Google's own results come through a Serper or SerpApi key, paid per");
        out.println("   search, and a page a plain fetch cannot read through a Firecrawl key, paid per page: codezaiku config set");
        out.println("   CODEZAIKU_SERPER_KEY, CODEZAIKU_SERPAPI_KEY or CODEZAIKU_FIRECRAWL_KEY. `codezaiku doctor` says what a month cost.");
        out.println("   built-in fallback (Wikipedia, Crossref, OpenAlex) answers, which is reference pages and papers, not the web.");
        String haveBrave = Config.get("CODEZAIKU_BRAVE_KEY"), haveSearx = Config.get("CODEZAIKU_SEARXNG");
        String dfltSearch = haveBrave != null && !haveBrave.isBlank() ? "(the Brave key in your settings)" : haveSearx != null && !haveSearx.isBlank() ? haveSearx : "";
        String s = ask("   Brave key, SearXNG address, or blank", dfltSearch);
        if (s.startsWith("(")) out.println("   Keeping the Brave key in your settings.");
        else if (s.startsWith("http")) {
            if (probe.searxng(s)) { Config.set("CODEZAIKU_SEARXNG", s); out.println("   SearXNG answers at " + s + "."); }
            else out.println("   Nothing answered a JSON search at " + s + " (SearXNG needs json in search.formats); not saved.");
        } else if (!s.isBlank()) {
            // A key can only be tried by a search, which Brave counts: one, said before it is sent, so a mistyped key is found now
            out.println("   Trying the key with one search (the word \"test\"), which Brave counts against your plan.");
            if (probe.brave(s)) { Config.set("CODEZAIKU_BRAVE_KEY", s); out.println("   Brave Search accepts the key."); }
            else out.println("   Brave Search did not accept that key; not saved.");
        } else out.println("   The built-in fallback it is; `codezaiku config set CODEZAIKU_BRAVE_KEY <key>` any time.");
        out.println();

        // 3. programs
        if (offerPrograms) {
            out.println("3. Programs. Claude Code, Codex and Gemini CLI can each reach CodeZaiku over MCP from every session.");
            boolean any = false;
            for (Host h : HOSTS) {
                if (!acts.have(h.command()) || !yesNo("   " + h.name() + " is installed. Connect it to CodeZaiku?", true)) continue;
                List<String> args = switch (h.command()) {
                    case "claude" -> List.of("mcp", "add", "--scope", "user", "codezaiku", "--", acts.launcher(), "mcp");
                    case "codex" -> List.of("mcp", "add", "codezaiku", "--", acts.launcher(), "mcp");
                    default -> List.of("mcp", "add", "-s", "user", "codezaiku", acts.launcher(), "mcp");
                };
                String r = acts.register(h.command(), args);
                out.println(r.startsWith("!") ? "   Could not connect " + h.name() + ": " + r.substring(1) : "   " + h.name() + " is connected: every session can use CodeZaiku's tools.");
                any = true;
            }
            out.println("   " + (any ? "Any other" : "Any") + " program that speaks MCP takes the command \"" + acts.launcher() + "\" with the argument \"mcp\".");
            out.println();
        }

        // 4. the research library
        if (offerLibrary) {
            if (LibraryBridge.elsewhere()) out.println("4. The research library: CodeZaiku uses the one at " + LibraryBridge.url() + ", on another computer; `codezaiku doctor` says whether it lets CodeZaiku in.");
            else if (acts.libraryInstalled()) out.println("4. ResearchZosho, the research library, is installed; `codezaiku doctor` says whether its service answers.");
            else if (yesNo("4. ResearchZosho, the research library, keeps what research runs find and checks it. Install it? It fetches its release and asks its own questions.", false)) {
                int rc = acts.installLibrary(out);
                out.println(rc == 0 ? "   ResearchZosho is installed." : "   ResearchZosho did not install (see above). Later: codezaiku install researchzosho");
            } else out.println("   Skipped. Later: codezaiku install researchzosho");
            out.println();
        }

        out.println("Done. Your settings are in " + Config.userConfigPath() + ".");
        out.println("  codezaiku doctor      # checks everything above, names what is missing and the fix");
        out.println("  codezaiku chat        # sit down and talk to it");
        out.println();
        out.println(updatesSaid());
        return 0;
    }
}

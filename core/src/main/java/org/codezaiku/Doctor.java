package org.codezaiku;

import org.codezaiku.tools.SearchTally;
import org.codezaiku.tools.WebSearchTool;

import org.codezaiku.drive.DriveClient;
import org.codezaiku.ops.Exec;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.codezaiku.drive.anthropic.Claude;
import org.codezaiku.drive.openai.OpenAI;
import org.codezaiku.drive.aws.Bedrock;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.exec.Shell;
import org.codezaiku.research.LibraryBridge;
/**
 * Environment check — "why doesn't this work yet".
 *
 * CodeZaiku needs a model server it does not ship, and its surfaces each need different optional
 * tooling. Without this, a new user meets a stack trace from whichever component happened to be
 * missing and has to reverse-engineer the requirement. Each check therefore reports what it looked
 * for, whether it found it, and the one command that fixes it.
 *
 * Exit code is 0 when every REQUIRED check passes; optional gaps degrade a surface, not the install.
 */
final class Doctor {

    record Check(String name, boolean required, boolean ok, String detail, String fix) { }

    /** How to install trivy on this operating system, as a command a person can copy. */
    static String trivyInstall() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String how;
        if (os.contains("mac")) how = "brew install trivy";
        else if (os.contains("win")) how = "download trivy_<version>_windows-64bit.zip from https://github.com/aquasecurity/trivy/releases, unzip it, and put trivy.exe in a folder on your PATH";
        else how = "curl -sfL https://raw.githubusercontent.com/aquasecurity/trivy/main/contrib/install.sh | sudo sh -s -- -b /usr/local/bin"
                + "   (Debian and Ubuntu can use Aqua's apt repository instead: https://trivy.dev/docs/latest/getting-started/installation/)";
        return "install trivy, then run doctor again: " + how
                + ". CodeZaiku only reports vulnerabilities a scanner found, never ones the model remembers.";
    }

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();

    static int run(String driveUrl) {
        List<Check> checks = new ArrayList<>();
        var exec = Exec.forTarget("local");

        Path cfg = Config.source();
        System.out.println(cfg == null
                ? "config: none found — `codezaiku init` writes a starter at " + Config.userConfigPath()
                : "config: " + cfg);
        String fromProject = Notice.messageOnce();   // a message from the project not yet read, once: shown here, it counts as read
        if (fromProject != null) System.out.println(fromProject);
        for (String said : AutoUpdate.sayOnce()) System.out.println(said);   // once: that CodeZaiku updates itself, and what an update did
        System.out.println(InstallCount.statusLine());   // whether installs are counted here, and when this one was last sent

        // ── required ────────────────────────────────────────────────────────
        String java = System.getProperty("java.version", "?");
        int major = major(java);
        checks.add(new Check("java " + java, true, major >= 21,
                major >= 21 ? "" : "CodeZaiku needs Java 21 or newer",
                "install Java 21 or newer (https://adoptium.net) and make sure the `java` on your PATH is that one. "
                + "Or use the download that carries its own Java, which needs no Java on the machine: https://codezaiku.org/download/"));

        // Which shell commands actually run through. Worth naming because on Windows it is not
        // obvious: System32\bash.exe is the WSL launcher and CreateProcess finds it before anything
        // on PATH, so a bare "bash" silently dispatches every command into a Linux distribution.
        // Reporting it turns "why does this box behave differently" into a one-line answer.
        boolean wsl = Shell.isWsl();
        checks.add(new Check("shell: " + Shell.describe(), false, !wsl,
                wsl ? "commands run inside WSL, not natively" : "",
                "commands the model runs go through WSL, not Windows itself. If you want Windows, set CODEZAIKU_SHELL to a Windows "
                + "bash, for example Git for Windows' bash.exe. If you want WSL, run CodeZaiku inside the WSL distribution."));

        // Whether the commands a coding job runs are sandboxed to the project folder. Not required: a job on a local model runs
        // them unsandboxed where there is no sandbox and says so; a job on a hosted model then runs none.
        Sandbox.Found sandbox = Sandbox.found();
        checks.add(new Check("sandbox: " + Sandbox.describe(), false, sandbox.on(),
                sandbox.on() ? "" : "a job's commands are not limited to its project folder",
                "the commands of a job on a local model can read whatever your account can, and a job on a hosted model runs none. "
                + "To have them sandboxed, " + Sandbox.whatToDo() + "."));

        // /v1/models is the cheap probe and every local server answers it — but it is NOT what
        // CodeZaiku requires, and some hosted providers do not serve it to this credential at all.
        // Measured: api.anthropic.com answers 401 on /v1/models while its OpenAI-compatible
        // /v1/chat/completions works perfectly with the same key, so probing only the former
        // reported a working endpoint as "nothing answered" and sent the operator to fix a server
        // that was fine. Fall back to asking for one token from the endpoint we actually use.
        String driveDetail = "";
        boolean onBedrock = Bedrock.is(driveUrl);
        boolean drive = !onBedrock && httpOk(driveUrl + "/v1/models");
        if (onBedrock) {
            // Amazon Bedrock with the person's own AWS sign-in: one token from the model they chose, and AWS's own words when it refuses
            try {
                var bedrock = new Bedrock(Bedrock.settings(driveUrl, Config::get, System.getenv()));
                var body = new ObjectMapper().createObjectNode();
                body.putArray("messages").addObject().put("role", "user").put("content", "hi");
                body.put("max_tokens", 1);
                bedrock.chat(Config.get("CODEZAIKU_MODEL", "local-model"), body, Duration.ofSeconds(60));
                drive = true;
            } catch (RuntimeException e) { driveDetail = e.getMessage(); }
        } else if (Claude.is(driveUrl)) {
            // The Claude API: a short reply from the model that is set, and the API's own words when it refuses. The model
            // list answering proves the key; this proves the model's name as well.
            drive = false;
            try {
                var body = new ObjectMapper().createObjectNode();
                body.putArray("messages").addObject().put("role", "user").put("content", "hi");
                body.put("max_tokens", 16);
                new Claude(driveUrl, () -> DriveClient.keyFor(driveUrl)).chat(Config.get("CODEZAIKU_MODEL", "local-model"), body, Duration.ofSeconds(60), null, null);
                drive = true;
            } catch (RuntimeException e) { driveDetail = e.getMessage(); }
        } else if (OpenAI.is(driveUrl)) {
            // OpenAI's own API: one word from the model that is set, through the Responses API, and the API's own words when it refuses
            drive = false;
            try {
                var body = new ObjectMapper().createObjectNode();
                body.putArray("messages").addObject().put("role", "user").put("content", "Answer with the one word OK.");
                body.put("max_tokens", 64);
                new OpenAI(driveUrl, () -> DriveClient.keyFor(driveUrl)).chat(Config.get("CODEZAIKU_MODEL", "local-model"), body, Duration.ofSeconds(60));
                drive = true;
            } catch (RuntimeException e) { driveDetail = e.getMessage(); }
        } else if (!drive) {
            ChatProbe probe = chatProbe(driveUrl);
            drive = probe.ok();
            driveDetail = probe.detail();
        }
        // this program's own release against the latest; with CODEZAIKU_UPDATE=off nothing is asked and nothing is said about it.
        // A newer release an install that updates itself is installing, or has installed beside this one, needs nothing from the person.
        String czLatest = SelfUpdate.latestCached();
        Path czRoot = SelfUpdate.root();
        String czInstalled = czRoot == null ? FamiliarMain.VERSION : SelfUpdate.installedVersion(czRoot);
        boolean czNewer = czLatest != null && ResearchZoshoInstall.compareVersions(czLatest, czInstalled) > 0;
        boolean czByItself = czNewer && AutoUpdate.takesTheTurn() && !SelfUpdate.heldBack(czLatest, SelfUpdate.held());
        String czSaid = ResearchZoshoInstall.compareVersions(czInstalled, FamiliarMain.VERSION) > 0 ? " (" + czInstalled + " is installed beside it; the next start runs it)"
                : czByItself ? " (" + czLatest + " is out; it installs itself)"
                : czNewer ? " (" + czLatest + " is available)" : czLatest != null ? " (the latest)" : SelfUpdate.checks() ? "" : " (the update check is off)";
        boolean czHeld = czNewer && AutoUpdate.takesTheTurn() && SelfUpdate.heldBack(czLatest, SelfUpdate.held());
        checks.add(new Check("codezaiku " + FamiliarMain.VERSION + czSaid, false, !czNewer || czByItself, czNewer && !czByItself ? czLatest + " is available" : "",
                czHeld ? czLatest + " did not start here, so it is not taken by itself; codezaiku update now " + czLatest + " tries it again" : czNewer ? SelfUpdate.howToUpdate() : ""));
        // ResearchZosho, the research library, is a separate program, and the library CodeZaiku uses may be on another machine. Two things
        // are said: whether ResearchZosho is installed here (and whether a newer one is out), and what the library at the address
        // CodeZaiku is set to use is to CodeZaiku. Until 0.3.21 the second was said only for an install here, so a library on another
        // machine read "not installed" though the chat used it.
        String rzHave = ResearchZoshoInstall.installedVersion();
        checks.addAll(libraryChecks(rzHave, rzHave == null ? null : ResearchZoshoInstall.latestCached(), LibraryBridge.seenPatiently(), LibraryBridge.configured(),
                LibraryBridge.url(), LibraryBridge.elsewhere(), LibraryBridge.token() != null));
        String shared = ResearchZoshoInstall.livesInOurFolderSaid();
        if (!shared.isEmpty()) checks.add(new Check("researchzosho's files", false, true, shared, ""));
        // no drive: when this machine can serve one on demand, that is the fix to name (ModelServer); the docker line otherwise
        // A hosted API the person chose (the Claude API, Bedrock) that refused has said what is wrong in its own words: the fix
        // is to put that right, not to serve a model on this machine instead.
        boolean hostedRefused = !drive && (onBedrock || Claude.is(driveUrl));
        String offer = drive || hostedRefused ? null : ModelServer.offer();
        checks.add(new Check("model server at " + driveUrl, true, drive,
                drive ? "" : driveDetail.isEmpty() ? "nothing answered /v1/models" : driveDetail,
                hostedRefused ? "put right what the line above names, then run `codezaiku doctor` again" : driveFix(offer)));

        if (drive) {
            int ctx = 0;
            // The model's name matters here: behind llama-swap, /props names no model and answers 404, and the window
            // is at /upstream/<model>/props. With "" this check fell back to 8192 and warned, while every real run,
            // which passes the model, read the true window (found on a second machine, 2026-09-17).
            try { ctx = new DriveClient(driveUrl, Config.get("CODEZAIKU_MODEL", "local-model")).contextWindow(); } catch (Exception ignored) { }
            checks.add(new Check("model context window", true, ctx >= 8192,
                    ctx > 0 ? ctx + " tokens" : "could not determine",
                    "CodeZaiku needs at least 8192 tokens of context to work at all, and 32768 to work well. "
                    + "Start the model server with a bigger window (llama.cpp: --ctx-size 32768)."));
            // A SECOND, softer floor, because 8k passes the check above and still cannot complete a
            // single backend run. A host dispatch carries its own task preamble on top of our pinned
            // project block: one measured at 8k refused before its first turn — 9,619 tokens into
            // 8,192. Reporting only "ok, 8192 tokens" there is a green light for a configuration that
            // provably does not work, which is the exact shape of instrument this project keeps
            // getting wrong. Optional rather than required: 8k does answer a small interactive task,
            // and failing that user would be its own kind of wrong.
            checks.add(new Check("context window when another program drives CodeZaiku", false, ctx >= 12288,
                    ctx > 0 ? ctx + " tokens" : "could not determine",
                    "When an editor or another agent sends CodeZaiku a task (through run, MCP or ACP), that task comes with "
                    + "its own instructions, and they take room in the context. With 8192 tokens there was not enough room left, "
                    + "and the first request was refused. Give the model server at least 12288 tokens for that; 16384 is comfortable."));
        }

        // ── optional, per surface ───────────────────────────────────────────
        boolean docker = exec.run("docker info", 15).ok();
        checks.add(new Check("docker", false, docker,
                docker ? "" : "the ops commands (fix, serve, watch, triage, investigate) and the security check work on containers",
                "install Docker (https://docs.docker.com/get-docker/). Without it, coding, review and research still work; the ops commands and the security check do not."));

        String searx = Config.get("CODEZAIKU_SEARXNG", "http://localhost:8888");
        String brave = Config.get("CODEZAIKU_BRAVE_KEY");
        boolean haveBrave = brave != null && !brave.isBlank();
        boolean haveGoogle = WebSearchTool.googleConfigured();
        // Without a search, and with no key: until 0.3.20 doctor searched "probe", which the SearXNG passed on to every engine it has, and
        // sent that request as it sends the drive's, with the drive's key (CODEZAIKU_API_KEY) to whatever answered at the search address.
        // searxngCheck sends no key (round 13 looked again): only the drive's requests carry one (DriveClient.keyFor).
        WebSearchTool.SearxCheck sx = haveGoogle || haveBrave ? null : WebSearchTool.searxngCheck(searx);
        boolean searxAnswers = sx != null && sx.ready();
        checks.add(new Check(haveGoogle ? "web search: Google through a Serper or SerpApi key, paid per search" + (haveBrave ? ", then Brave" : "") : haveBrave ? "web search: Brave Search key set" : "web search: SearXNG at " + searx, false, haveGoogle || haveBrave || searxAnswers,
                haveGoogle || haveBrave ? "" : searxAnswers ? sx.said() : sx.said() + "; research runs search the web with it, and without it they only reach Wikipedia, Crossref and OpenAlex",
                "either a Brave Search API key (free plan at https://brave.com/search/api/): codezaiku config set CODEZAIKU_BRAVE_KEY <key>\n"
                + "      or a SearXNG server with its JSON API turned on: codezaiku config set CODEZAIKU_SEARXNG http://<host>:8888\n"
                + "      `codezaiku setup` asks for either."));
        checks.add(new Check("search tally: " + SearchTally.summary(), false, true, "", ""));   // what a month of searching cost, counted by service

        boolean git = exec.run("git --version", 10).ok();
        checks.add(new Check("git", false, git, git ? "" : "the coding commands commit their work with it, and `run` uses it to list the files a task changed",
                "install git (https://git-scm.com/downloads) and make sure `git` is on your PATH"));

        for (String[] lsp : new String[][]{
                {"pyright", "python"}, {"rust-analyzer", "rust"}, {"gopls", "go"}, {"jdtls", "java"}}) {
            boolean has = exec.run("command -v " + lsp[0], 10).ok();
            if (!has) continue;   // only report the ones present; absence is normal
            checks.add(new Check("lsp: " + lsp[0] + " (" + lsp[1] + ")", false, true, "", ""));
        }

        boolean trivy = exec.run("command -v trivy || command -v grype", 10).ok();
        checks.add(new Check("vulnerability scanner", false, trivy,
                trivy ? "" : "without one, the security check cannot look for known vulnerabilities in container images",
                trivyInstall()));

        // ── report ──────────────────────────────────────────────────────────
        int failedRequired = 0;
        System.out.println("codezaiku doctor\n");
        for (Check c : checks) {
            String mark = c.ok() ? "  ok  " : (c.required() ? " FAIL " : " --   ");
            System.out.printf("%s %s%s%n", mark, c.name(),
                    c.detail().isBlank() ? "" : "  (" + c.detail() + ")");
            if (!c.ok() && !c.fix().isBlank())
                System.out.println("       fix: " + c.fix());
            if (!c.ok() && c.required()) failedRequired++;
        }
        System.out.println();
        if (failedRequired == 0) {
            System.out.println("ready. try:  codezaiku smoke");
            long optional = checks.stream().filter(c -> !c.required() && !c.ok()).count();
            if (optional > 0)
                System.out.println(optional + " optional component(s) missing — the surfaces above that "
                        + "need them will say so rather than failing obscurely.");
        } else {
            System.out.println(failedRequired + " required check(s) failed — fix those first.");
        }
        // the one fix the doctor can do itself: serve the model on this machine, when the person is at the keyboard to say yes
        if (!drive && offer != null && System.console() != null) {
            System.out.print("\n" + offer + " Set it up now? [Y/n] ");
            String answer = System.console().readLine();
            if (answer == null || answer.isBlank() || answer.strip().regionMatches(true, 0, "y", 0, 1)) {   // (a local named `java` shadows the package here)
                String r = ModelServer.install(null, "all", ModelServer.DEFAULT_IDLE_MINUTES, false, false, System.out);   // a server another program runs first
                if (r.startsWith("!")) System.out.println("  not set up: " + r.substring(1));
                else { System.out.println("  serving " + r + " at " + Config.get("CODEZAIKU_DRIVE") + "; run codezaiku doctor again to see it"); return failedRequired == 1 ? 0 : 1; }
            }
        }
        return failedRequired == 0 ? 0 : 1;
    }

    /**
     * doctor's lines on the research library. "Not installed" only when ResearchZosho is not installed here, no library address is
     * set and none answers at the default one; otherwise the install here (with its update notice) when there is one, and always the
     * line for the library at the address CodeZaiku uses.
     */
    static List<Check> libraryChecks(String rzHave, String latest, LibraryBridge.Seen seen, boolean configured, String url, boolean elsewhere, boolean haveSignIn) {
        List<Check> out = new ArrayList<>();
        // "not installed" only where nothing answered at all: never of an address whose health check a library answered
        if (rzHave == null && seen.door() == LibraryBridge.Door.NONE && !seen.answered() && !configured) {
            out.add(new Check("researchzosho (the research library)", false, false, "not installed; research keeps its findings in the research memory only", "codezaiku install researchzosho"));
            return out;
        }
        if (rzHave != null) {
            boolean newer = latest != null && ResearchZoshoInstall.compareVersions(latest, rzHave) > 0;
            out.add(new Check("researchzosho " + rzHave + ", installed here", false, !newer, newer ? latest + " is available" : "",
                    newer ? "codezaiku update now  (has ResearchZosho's own updater install it; the library and settings stay)" : ""));
        }
        out.add(libraryCheck(seen, url, elsewhere, rzHave != null, haveSignIn));
        return out;
    }

    /**
     * The library line: what the library at {@code url} is to CodeZaiku, in the three cases, and the fix for each where it is kept: on
     * this machine ({@code installedHere} and not {@code elsewhere}) the commands here, on another the commands there.
     */
    static Check libraryCheck(LibraryBridge.Seen seen, String url, boolean elsewhere, boolean installedHere, boolean haveSignIn) {
        String where = elsewhere ? " (on another computer)" : "";
        return switch (seen.door()) {
            case IN -> new Check("research library at " + url + where + ": lets CodeZaiku in", false, true, "", "");
            case REFUSED -> {
                String said = seen.why().strip().replaceFirst("\\.+$", "");
                yield new Check("research library at " + url + where + ": answers, but does not let CodeZaiku in", false, false,
                        (haveSignIn ? "it does not accept the sign-in CodeZaiku has for it (CODEZAIKU_LIBRARIAN_TOKEN)"
                                : "CodeZaiku has not been given a sign-in for it (CODEZAIKU_LIBRARIAN_TOKEN is empty)") + (said.isEmpty() ? "" : "; the library says: " + said),
                        LibraryBridge.fixCommand(installedHere && !elsewhere));
            }
            case BUSY -> new Check("research library at " + url + where + ": running, but " + (seen.why().startsWith("no answer within") ? "did not answer in time" : "its answer failed"),
                    false, false, "its health address answered; CodeZaiku's request got " + seen.why() + ". It may be busy",
                    "try again in a moment: codezaiku doctor");
            case NONE -> seen.answered() ? new Check("research library at " + url + where + ": answers, but cannot be used now", false, false, seen.why(),
                    seen.why().contains("is not a ResearchZosho") ? "point CodeZaiku at the library's address: codezaiku config set CODEZAIKU_LIBRARIAN_URL <its address>"
                    : "try again in a moment: codezaiku doctor")
                : new Check("research library at " + url + where + ": nothing answers", false, false,
                    seen.why().isBlank() || seen.why().startsWith("nothing answers") ? "" : seen.why(),   // the name says it already
                    elsewhere ? "check that the computer that keeps it is on and its library is running there (researchzosho service install, on that computer); "
                              + "or point CodeZaiku at another library: codezaiku config set CODEZAIKU_LIBRARIAN_URL <its address>"
                    : installedHere ? "the library is installed but not running: `researchzosho service install` starts it now and at every login, `researchzosho serve` runs it in this terminal"
                    : "codezaiku install researchzosho  (or point CodeZaiku at a library on another computer: codezaiku config set CODEZAIKU_LIBRARIAN_URL <its address>)");
        };
    }

    /** The fix line for a missing drive: the on-demand install when this machine can do it, the server line otherwise. */
    static String driveFix(String offer) {
        if (offer != null) return offer + "\n      codezaiku model serve install   (or say yes below)";
        return "no model server answered. Run `codezaiku setup`: it finds a server running on this machine, can start one for you on a Linux\n"
                + "      machine with an NVIDIA card and Docker, or takes the address and key of a hosted API (OpenAI, DeepSeek, Gemini, OpenRouter…).\n"
                + "      To point at a server by hand: codezaiku config set CODEZAIKU_DRIVE http://<host>:<port>";
    }

    /** What a one-token request to the endpoint CodeZaiku actually uses told us. */
    record ChatProbe(boolean ok, String detail) { }

    /**
     * Ask {@code /v1/chat/completions} for a single token. This is the endpoint every surface
     * depends on, so a success here means the drive is usable no matter what {@code /v1/models}
     * says, and a failure carries the server's own words instead of a guess.
     */
    private static ChatProbe chatProbe(String base) {
        String model = Config.get("CODEZAIKU_MODEL", "local-model");
        String body = "{\"model\":\"" + model + "\",\"max_tokens\":1,"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        try {
            HttpResponse<String> r = HTTP.send(
                    DriveClient.auth(
                            HttpRequest.newBuilder(URI.create(base + "/v1/chat/completions"))
                                    .timeout(Duration.ofSeconds(20))
                                    .header("Content-Type", "application/json"))
                            .POST(HttpRequest.BodyPublishers.ofString(DriveClient.routed(base, body, model))).build(),   // a router's list of providers to leave out goes with it
                    HttpResponse.BodyHandlers.ofString());
            String nobody = DriveClient.nobodyServes(base, model, r.statusCode(), r.body());
            return nobody != null ? new ChatProbe(false, nobody) : classify(r.statusCode(), r.body(), base);
        } catch (DriveClient.NotServed e) {
            return new ChatProbe(false, e.getMessage());   // nobody the router may use serves the model: nothing was sent
        } catch (Exception e) {
            return new ChatProbe(false, "nothing answered /v1/models or /v1/chat/completions");
        }
    }

    /**
     * Turn what the endpoint said into something the operator can act on. Separated from the request
     * so every branch can be exercised without a network: the whole value of this probe is that its
     * wording sends someone to the right problem, and wording is easy to regress silently.
     */
    static ChatProbe classify(int status, String body) { return classify(status, body, null); }

    /** As above, for the model server at {@code base}: a refused key names the host to keep a key for. */
    static ChatProbe classify(int status, String body, String base) {
        if (status >= 200 && status < 300) return new ChatProbe(true, "");
        if (status == 401 || status == 403) {
            String host = DriveClient.hostOf(base);
            return new ChatProbe(false, "the endpoint rejected the credential (HTTP " + status
                    + ") — check CODEZAIKU_API_KEY (it is sent only to the host of CODEZAIKU_DRIVE), or keep a key for this host: codezaiku model key "
                    + (host == null ? "<host>" : host) + " --file <path to the key>");
        }
        if (status == 404) {
            return new ChatProbe(false, "no /v1/chat/completions at this URL (HTTP 404) — "
                    + "CODEZAIKU_DRIVE should be the base, without /v1 or /chat/completions");
        }
        return new ChatProbe(false, "the endpoint answered HTTP " + status
                + " on /v1/chat/completions" + firstLine(body));
    }

    /** A short quotation of the server's complaint — providers usually name the real problem. */
    private static String firstLine(String body) {
        if (body == null || body.isBlank()) return "";
        String t = body.strip().replaceAll("\\s+", " ");
        return " — " + (t.length() > 160 ? t.substring(0, 160) + "…" : t);
    }

    private static boolean httpOk(String url) {
        try {
            // Authenticated like any other drive request: a hosted endpoint answers 401 without a
            // key, which this would otherwise report as "nothing answered" — sending the operator
            // hunting for a dead server instead of a missing credential.
            HttpResponse<String> r = HTTP.send(
                    DriveClient.auth(
                            HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8))).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            return r.statusCode() >= 200 && r.statusCode() < 400;
        } catch (Exception e) {
            return false;
        }
    }

    private static int major(String v) {
        try { return Integer.parseInt(v.split("[.\\-+]")[0]); } catch (Exception e) { return 0; }
    }

    private Doctor() { }
}

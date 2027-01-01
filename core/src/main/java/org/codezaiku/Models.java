package org.codezaiku;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.codezaiku.drive.DriveClient;
import org.codezaiku.drive.Auto;
import org.codezaiku.drive.Fallback;
import org.codezaiku.drive.ModelPlaces;
import org.codezaiku.drive.ModelRoles;
import org.codezaiku.drive.OpenRouterProviders;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.drive.Spend;
import org.codezaiku.exec.Descent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
/**
 * Model endpoints: find them, name them, switch between them.
 *
 * CodeZaiku does not run an inference server of its own: llama.cpp does that, and every bug in a server of
 * ours would be ours to fix. What it owns is knowing which endpoints are live, keeping several under names,
 * switching the drive without editing a URL by hand — and, since 0.3.3, `model serve`: setting llama.cpp up
 * on this machine's card behind a proxy that starts it on demand and stops it when idle (ModelServer), the
 * measured model for the card, so nothing has to be up all the time.
 */
public final class Models {

    private static final ObjectMapper J = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2)).build();

    /** Local endpoints worth probing, with the server they usually mean. */
    private static final String[][] WELL_KNOWN = {
        {"http://127.0.0.1:8211",  "llama-swap (CodeZaiku on-demand model server)"},
        {"http://localhost:11434", "Ollama"},
        {"http://localhost:8200",  "llama.cpp (CodeZaiku default port)"},
        {"http://localhost:8080",  "llama.cpp (its own default port)"},
        {"http://localhost:1234",  "LM Studio"},
        {"http://localhost:8000",  "vLLM"},
        {"http://localhost:5000",  "text-generation-webui"},
    };

    public record Endpoint(String url, String server, List<String> models) { }

    /** Probe all well-known local endpoints and return those currently answering. */
    public static List<Endpoint> detectEndpoints() {
        List<Endpoint> found = new ArrayList<>();
        for (String[] wk : WELL_KNOWN) {
            Endpoint e = probe(wk[0], wk[1]);
            if (e != null) found.add(e);
        }
        return found;
    }

    static int command(String[] a) {
        String sub = a.length >= 1 ? a[0] : "list";
        try {
            return switch (sub) {
                case "detect" -> detect();
                case "list" -> list();
                case "add" -> add(a);
                case "set" -> set(a);
                case "use" -> use(a);
                case "remove" -> remove(a);
                case "key" -> key(a);
                case "test" -> test(a);
                case "auto" -> auto(a);
                case "role" -> role(a);
                case "private" -> priv(a);
                case "serve" -> ModelServer.command(a, 1, System.out);
                default -> {
                    System.err.println("""
                        usage:
                          codezaiku model serve install|add|models|remove|status|stop|uninstall
                                                               the model(s) on this machine, on demand: llama-swap starts a model when asked
                                                               and stops it after 20 idle minutes (install [--file <gguf>] [--gpu <index>]
                                                               [--idle-minutes N] [--share]; add <row|gguf-path> [--name <alias>])
                          codezaiku model detect               find model servers running locally
                          codezaiku model list                 the saved models, their prices and caps, and which one is in use
                          codezaiku model add <name> <address> [<model id>] [--prices in/out[/cache]] [--effort e] [--cap dollars] [--vision on|off] [--note text]
                                                               save a model under a name: an address (or a host word: anthropic, openai,
                                                               openrouter, gemini, nebius, huggingface, deepseek), the id the server
                                                               selects by, dollars per million tokens, a monthly cap
                          codezaiku model set <name> [--address a] [--model id] [--prices p] [--effort e] [--cap c] [--tier A|B|C] [--jobs n|auto] [--vision on|off] [--note n]
                                                               --jobs: how many jobs at once of this model its server takes (auto: as
                                                               many as the server says; 0: any number); a job past it waits for a place
                                                               --vision: whether this model accepts images/screenshots (on|off)
                          codezaiku model auto [--kind code|review|research|chat] [--tier A|B|C] [--project <dir>] [--wait <minutes>]
                                                               what best judgement would pick for such a job, and why
                          codezaiku model role [list | <director|fast|vision|code|watchdog> <saved-name|clear>]
                                                               bind heterogeneous local/hosted saved models to agent roles
                          codezaiku model private <project dir> on|off
                                                               mark a project private: only local models may read it
                          codezaiku model use <name|url>       make it the drive for every job (the entry called default)
                          codezaiku model remove <name>
                          codezaiku model key <host|name> (<key> | --file <path> | --remove)
                                                               keep a key for one host; it goes to that host and nowhere else
                          codezaiku model test <name> [--vision]
                                                               ask the model for one word (or probe image support with --vision), and say what it cost

                        A job picks one with --model <name> (code, review, research, chat, run), /model <name> in the chat,
                        the model argument of the MCP tools, or the model option of an ACP session. `codezaiku spend` adds up
                        what the jobs cost.

                        CodeZaiku does not run or download models — it talks to a server you run.
                        See docs/MODELS.md for what it needs from one.
                        """);
                    yield 2;
                }
            };
        } catch (Exception e) {
            System.err.println("model: " + e.getMessage());
            return 1;
        }
    }

    // ── detect ──────────────────────────────────────────────────────────────

    private static int detect() {
        System.out.println("scanning common local endpoints…\n");
        List<Endpoint> found = detectEndpoints();
        if (found.isEmpty()) {
            System.out.println("  nothing found.\n");
            System.out.println("Start one — Ollama is the least setup:");
            System.out.println("  ollama serve && ollama pull <a tool-calling model>");
            System.out.println("  codezaiku model use http://localhost:11434\n");
            System.out.println("Or llama.cpp, which our reference numbers used:");
            System.out.println("  docker run -d --gpus all -p 8200:8200 -v /path/to/models:/models \\");
            System.out.println("    ghcr.io/ggml-org/llama.cpp:server-cuda \\");
            System.out.println("    -m /models/<model>.gguf --port 8200 --host 0.0.0.0 --jinja --ctx-size 32768");
            System.out.println("  On an AMD or Intel GPU: --device /dev/dri in place of --gpus all, and the image server-vulkan;");
            System.out.println("  an AMD Instinct card takes --device /dev/kfd --device /dev/dri and the image server-rocm.");
            System.out.println("\n(--jinja is required, or tool calls come back as prose)");
            return 1;
        }
        String current = Config.get("CODEZAIKU_DRIVE", "");
        for (Endpoint e : found) {
            System.out.printf("  %-32s %s%s%n", e.url(), e.server(),
                    e.url().equals(current) ? "   <- current drive" : "");
            for (String m : e.models()) System.out.println("      " + m);
        }
        System.out.println("\nuse one:  codezaiku model use " + found.get(0).url());
        System.out.println("then:     codezaiku smoke        # confirms it can actually call a tool");
        return 0;
    }

    /** Ask an endpoint what it is. Handles the OpenAI shape and Ollama's native one. */
    private static Endpoint probe(String base, String server) {
        List<String> models = fetchModels(base + "/v1/models", "data", "id");
        if (models == null) models = fetchModels(base + "/api/tags", "models", "name");
        if (models == null) return null;
        return new Endpoint(base, server, models);
    }

    /** The models a drive offers, by id, or an empty list when it will not say. For a host's model picker. */
    public static List<String> offered(String base) {
        List<String> models = fetchModels(base + "/v1/models", "data", "id", 50);
        if (models == null) models = fetchModels(base + "/api/tags", "models", "name", 50);
        return models == null ? List.of() : models;
    }

    private static List<String> fetchModels(String url, String arrayField, String nameField) { return fetchModels(url, arrayField, nameField, 4); }

    private static List<String> fetchModels(String url, String arrayField, String nameField, int limit) {
        try {
            HttpResponse<String> r = HTTP.send(
                    DriveClient.auth(
                            HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(3))).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) return null;
            JsonNode root = J.readTree(r.body());
            JsonNode arr = root.path(arrayField);
            if (!arr.isArray()) arr = root.path("models");   // llama.cpp answers /v1/models with {models:[…]}
            List<String> out = new ArrayList<>();
            for (JsonNode n : arr) {
                String name = n.path(nameField).asText("");
                if (name.isBlank()) name = n.path("name").asText("");
                if (name.isBlank()) name = n.path("id").asText("");
                if (!name.isBlank()) out.add(name);
                if (out.size() >= limit) break;
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    // ── named endpoints ─────────────────────────────────────────────────────

    /**
     * The saved models as a person reads them, and the fallback beside the model it stands behind; under a model, where what a job sends
     * it goes when that bears on the places CodeZaiku avoids ({@link ModelPlaces}). No model server is asked anything: for a model on
     * OpenRouter its public list of who serves the model is read, without a key.
     */
    private static int list() {
        SavedModels.Entry dflt = SavedModels.defaultEntry();
        String fbName = Fallback.named();
        SavedModels.Entry fb = fbName == null ? null : SavedModels.get(fbName);
        boolean defaultIsFallback = fb != null && fb.name().equals(SavedModels.DEFAULT);
        Map<String, SavedModels.Entry> s = SavedModels.all();
        boolean defaultSaved = false;
        for (SavedModels.Entry e : s.values()) if (!e.name().equals(SavedModels.DEFAULT) && sameModel(e, dflt)) defaultSaved = true;
        // the default line carries the fallback when no saved line is the default's twin to carry it
        String defaultBehind = fb == null || defaultSaved ? "" : defaultIsFallback ? "   <- the fallback" : sameModel(fb, dflt) ? "" : "   (falls back to " + fb.name() + ")";
        System.out.println("drive: " + dflt.drive() + "   model: " + dflt.model() + (SavedModels.hasKey(dflt) ? "" : "   (no key kept for this host)") + defaultBehind);
        String where = ModelPlaces.said(dflt);   // who serves it and who is left out, or where its host is run from
        if (!where.isEmpty()) System.out.println("    " + where);
        boolean router = DriveClient.openRouter(dflt.drive());
        System.out.println();
        if (s.size() <= 1) {
            System.out.println("no saved models besides the default.");
            System.out.println("  codezaiku model detect              find what is running");
            System.out.println("  codezaiku model add big http://localhost:8201");
            System.out.println("  codezaiku model add deepseek openrouter deepseek/deepseek-v4.1-flash --prices 0.024/0.72/0.005 --cap 20");
            if (fbName != null && fb == null) System.out.println("\n" + noSuchFallback(fbName));
            if (router) System.out.println("\n" + OpenRouterProviders.listSaid());
            return 0;
        }
        System.out.println("saved:");
        for (SavedModels.Entry e : s.values()) {
            if (e.name().equals(SavedModels.DEFAULT)) continue;
            boolean inUse = sameModel(e, dflt);
            boolean isFallback = fb != null && (e.name().equals(fb.name()) || sameModel(e, fb));
            String marks = inUse && isFallback ? "   <- in use, and the fallback" : inUse ? "   <- in use" + (fb == null ? "" : ", falls back to " + fb.name()) : isFallback ? "   <- the fallback" : "";
            System.out.println("  " + e.line() + (SavedModels.hasKey(e) ? "" : "   [no key kept for " + e.host() + ": codezaiku model key " + e.name() + " --file <path>]") + marks);
            String said = ModelPlaces.said(e);
            if (!said.isEmpty()) System.out.println("      " + said);
            router |= DriveClient.openRouter(e.drive());
        }
        System.out.println("\nA job picks one with --model <name>; `codezaiku model use <name>` makes it the default.");
        if (fb != null) System.out.println("When the model a job would run on does not answer, or has every call in use, the job runs on " + fb.name() + " (" + fb.model() + ") and says so. `codezaiku config unset fallback` turns this off.");
        else if (fbName != null) System.out.println(noSuchFallback(fbName));
        if (router) System.out.println(OpenRouterProviders.listSaid());
        return 0;
    }

    private static boolean sameModel(SavedModels.Entry a, SavedModels.Entry b) {
        return Config.driveBase(a.drive()).equalsIgnoreCase(Config.driveBase(b.drive())) && a.model().equals(b.model());
    }

    private static String noSuchFallback(String name) {
        return "The fallback setting names " + name + ", and no saved model has that name: `codezaiku config set fallback <name>` with a name above.";
    }

    /** The value after a flag, or null; the flag and its value are taken out of {@code rest}. */
    private static String opt(List<String> rest, String flag) {
        int i = rest.indexOf(flag);
        if (i < 0) return null;
        if (i + 1 >= rest.size()) throw new IllegalArgumentException(flag + " needs a value");
        String v = rest.get(i + 1);
        rest.remove(i + 1); rest.remove(i);
        return v;
    }

    private static int add(String[] a) throws IOException {
        List<String> rest = new ArrayList<>(Arrays.asList(a).subList(1, a.length));
        String prices = opt(rest, "--prices"), effort = opt(rest, "--effort"), cap = opt(rest, "--cap"), note = opt(rest, "--note"), vision = opt(rest, "--vision");
        if (rest.size() < 2) { System.err.println("usage: codezaiku model add <name> <address|host word> [<model id>] [--prices in/out[/cache]] [--effort e] [--cap dollars] [--vision on|off] [--note text]"); return 2; }
        SavedModels.Entry e = SavedModels.put(rest.get(0), rest.get(1), rest.size() >= 3 ? rest.get(2) : null, prices, effort, cap, note);
        if (vision != null) {
            SavedModels.putSees(rest.get(0), vision);
            e = SavedModels.get(rest.get(0));
        }
        System.out.println("saved " + e.line());
        String where = ModelPlaces.said(e);   // who serves it and who is left out, that Hugging Face's router cannot be told, or where its host is run from
        if (!where.isEmpty()) System.out.println(where);
        if (!SavedModels.hasKey(e)) System.out.println("no key is kept for " + e.host() + " yet:  codezaiku model key " + e.name() + " --file <path to the key>");
        System.out.println("use it for one job:  codezaiku code <project> \"…\" --model " + e.name() + "      for every job:  codezaiku model use " + e.name());
        return 0;
    }

    private static int set(String[] a) throws IOException {
        List<String> rest = new ArrayList<>(Arrays.asList(a).subList(1, a.length));
        String address = opt(rest, "--address"), id = opt(rest, "--model"), prices = opt(rest, "--prices"), effort = opt(rest, "--effort"), cap = opt(rest, "--cap"), note = opt(rest, "--note"), tier = opt(rest, "--tier"), jobs = opt(rest, "--jobs"), vision = opt(rest, "--vision");
        if (rest.size() != 1) { System.err.println("usage: codezaiku model set <name> [--address a] [--model id] [--prices p] [--effort e] [--cap dollars] [--tier A|B|C] [--jobs n|auto] [--vision on|off] [--note text]"); return 2; }
        if (address == null && id == null && prices == null && effort == null && cap == null && note == null && tier == null && jobs == null && vision == null) { System.err.println("nothing to change: give --address, --model, --prices, --effort, --cap, --tier, --jobs, --vision or --note"); return 2; }
        if (!rest.get(0).equalsIgnoreCase(SavedModels.DEFAULT) && SavedModels.get(rest.get(0)) == null) { System.err.println("no saved model named '" + rest.get(0) + "' — `codezaiku model list`"); return 1; }
        if (jobs != null) SavedModels.putJobs(rest.get(0), jobs);
        if (vision != null) SavedModels.putSees(rest.get(0), vision);
        System.out.println("now " + SavedModels.put(rest.get(0), address, id, prices, effort, cap, note, tier).line());
        return 0;
    }

    private static int remove(String[] a) throws IOException {
        if (a.length < 2) { System.err.println("usage: codezaiku model remove <name>"); return 2; }
        System.out.println(SavedModels.remove(a[1]) ? "removed " + a[1] : "no saved model named " + a[1]);
        return 0;
    }

    /** The host a word names: a saved model's host, a host word's, or the host of an address or a bare host name. */
    static String hostFor(String word) {
        SavedModels.Entry e = SavedModels.nameOk(word).isEmpty() ? SavedModels.get(word) : null;
        if (e != null && !word.equalsIgnoreCase(SavedModels.DEFAULT)) return e.host();
        String address = SavedModels.hostAddress(word);
        String h = DriveClient.hostOf(address.contains("://") ? address : "https://" + address);
        return h == null || h.isBlank() ? null : h;
    }

    private static int key(String[] a) throws IOException {
        List<String> rest = new ArrayList<>(Arrays.asList(a).subList(1, a.length));
        String file = opt(rest, "--file");
        boolean drop = rest.remove("--remove");
        if (rest.isEmpty() || (!drop && file == null && rest.size() < 2)) { System.err.println("usage: codezaiku model key <host|saved name|host word> (<key> | --file <path> | --remove)"); return 2; }
        String host = hostFor(rest.get(0));
        if (host == null) { System.err.println("'" + rest.get(0) + "' names no host: give a host name (openrouter.ai), a host word (openrouter) or a saved model's name"); return 1; }
        String setting = DriveClient.hostKeySetting(host);
        if (drop) { System.out.println(Config.unset(setting) ? "the key for " + host + " is removed" : "no key was kept for " + host); return 0; }
        String key = file != null ? firstLine(Path.of(file)) : rest.get(1);
        if (key == null || key.isBlank()) { System.err.println("the key is empty"); return 1; }
        Config.set(setting, key.strip());
        System.out.println("kept the key for " + host + " in " + Config.userConfigPath() + " (as " + setting.toLowerCase(Locale.ROOT).replace("codezaiku_", "").replace('_', '.') + "); it goes to " + host + " and nowhere else.");
        return 0;
    }

    private static String firstLine(Path p) throws IOException {
        for (String l : Files.readAllLines(p)) if (!l.isBlank() && !l.strip().startsWith("#")) return l.strip();
        return null;
    }

    private static int test(String[] a) {
        List<String> rest = new ArrayList<>(Arrays.asList(a).subList(1, a.length));
        boolean visionProbe = rest.remove("--vision");
        if (rest.isEmpty()) { System.err.println("usage: codezaiku model test <name> [--vision]"); return 2; }
        SavedModels.Entry e = SavedModels.get(rest.get(0));
        if (e == null) { System.err.println("no saved model named '" + rest.get(0) + "' — `codezaiku model list`"); return 1; }
        System.out.println(visionProbe ? "probing " + e.describe() + " with a tiny blue test image…" : "asking " + e.describe() + " for one word…");
        long[] usage = new long[4];
        DriveClient.countInto(usage);
        try {
            DriveClient d = new DriveClient(e.drive(), e.model()).effort(e.effort());
            var msgs = d.json().createArrayNode();
            if (visionProbe) {
                var content = msgs.addObject().put("role", "user").putArray("content");
                content.addObject().put("type", "text").put("text", "What single color is this image? Answer with one word only.");
                content.add(DriveClient.imageUrlPart(d.json(), "image/png", visionProbePng()));
            } else {
                msgs.addObject().put("role", "user").put("content", "Answer with the one word OK.");
            }
            String said = d.chat(msgs, d.json().createArrayNode(), 64, "none").path("content").asText("").strip();
            System.out.println("it answered: " + (said.length() > 80 ? said.substring(0, 80) + "…" : said));
            if (visionProbe) {
                boolean sees = said.toLowerCase(Locale.ROOT).contains("blue");
                try { SavedModels.putSees(e.name(), sees); } catch (IOException ignored) { }
                System.out.println("vision probe: " + (sees ? "PASSED (saved --vision on for " + e.name() + ")"
                        : "did not identify the blue test image (saved --vision off for " + e.name() + ")"));
            }
            String servedBy = Spend.servedLine(DriveClient.servedBy(usage));   // through a router, the provider that answered
            System.out.println("that call: " + Spend.usageLine(usage, e.cost(usage), e.prices() != null) + (servedBy.isEmpty() ? "" : ", " + servedBy)
                    + (e.prices() == null ? "   (no prices saved: codezaiku model set " + e.name() + " --prices in/out)" : ""));
            return 0;
        } catch (RuntimeException ex) {
            if (visionProbe) {
                try { SavedModels.putSees(e.name(), false); } catch (IOException ignored) { }
            }
            Throwable t = ex; while (t.getCause() != null && t.getMessage() != null && t.getMessage().startsWith("chat() failed")) t = t.getCause();
            System.out.println("it did not answer: " + t.getMessage());
            return 1;
        } finally { DriveClient.stopCounting(); }
    }

    /** Generates a tiny solid-blue 32x32 PNG in memory for {@code codezaiku model test <name> --vision}. */
    static byte[] visionProbePng() {
        BufferedImage img = new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(24, 96, 224));
        g.fillRect(0, 0, 32, 32);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(img, "png", out);
        } catch (IOException e) {
            throw new IllegalStateException("could not encode vision probe PNG", e);
        }
        return out.toByteArray();
    }

    /** What best judgement would pick for a job of a kind, and why. */
    private static int auto(String[] a) {
        List<String> rest = new ArrayList<>(Arrays.asList(a).subList(1, a.length));
        String kind = opt(rest, "--kind"), tier = opt(rest, "--tier"), project = opt(rest, "--project"), wait = opt(rest, "--wait");
        kind = kind == null ? "code" : kind; tier = tier == null ? (kind.equals("research") ? "A" : "B") : tier.toUpperCase(Locale.ROOT);
        Auto.Job job = Auto.Job.of(kind, tier, true, project == null ? Path.of(System.getProperty("user.dir")) : Path.of(project));
        if (wait != null) job = job.waiting(Double.parseDouble(wait));
        if (!Auto.isDefault()) System.out.println(Config.isOn("CODEZAIKU_AUTO", true) ? "auto is not in charge yet: only the default model is saved (codezaiku model add … saves a second one)." : "auto is off (codezaiku config set auto on turns it on).");
        System.out.println("candidates:");
        for (SavedModels.Entry e : SavedModels.all().values()) {
            Auto.Candidate c = Auto.candidate(e, job);
            System.out.println("  " + e.name() + ": tier " + c.tier() + ", about " + String.format(Locale.ROOT, "%.0f", c.minutes()) + " min, " + (c.free() ? "free" : "about " + Spend.dollars(c.dollars())) + (c.reachable() ? "" : " — not now: " + c.whyNot()));
        }
        System.out.println(Auto.choose(job).why());
        return 0;
    }

    /** A project marked private may be read by local models only. */
    private static int priv(String[] a) throws IOException {
        if (a.length < 3 || !(a[2].equals("on") || a[2].equals("off"))) { System.err.println("usage: codezaiku model private <project dir> on|off"); return 2; }
        Path project = Path.of(a[1]).toAbsolutePath().normalize();
        Path marker = project.resolve(".codezaiku").resolve("private");
        // the project is a folder jobs write: the marker is written only where no link stands on the way nor at its name (Descent)
        if (a[2].equals("on")) {
            if (!Descent.writeNoLinkIn(project, marker, "This project is private: best judgement sends its jobs to local models only.\n".getBytes(StandardCharsets.UTF_8))) {
                System.err.println("not marked private: " + marker + " could not be written (a link stands on the way to it, or at its name)");
                return 1;
            }
            System.out.println("private: " + project + " — only local models may read it");
        }
        else { System.out.println(Descent.deleteIn(project, marker) ? "no longer private: " + project : "it was not marked private"); }
        return 0;
    }

    private static int use(String[] a) throws IOException {
        if (a.length < 2) { System.err.println("usage: codezaiku model use <name|url>"); return 2; }
        String target = a[1];
        SavedModels.Entry saved = target.startsWith("http") || !SavedModels.nameOk(target).isEmpty() ? null : SavedModels.get(target);
        String url = target.startsWith("http") ? target : saved == null ? null : saved.drive();
        if (url == null) {
            System.err.println("no saved model named '" + target + "' — `codezaiku model list`");
            return 1;
        }
        // Check it before committing: pointing the drive at a dead endpoint just moves the failure
        // to the next command, where it is harder to explain.
        Endpoint e = probe(url, "");
        Config.set("CODEZAIKU_DRIVE", url);
        if (saved != null && !saved.name().equals(SavedModels.DEFAULT)) Config.set("CODEZAIKU_MODEL", saved.model());
        System.out.println("drive = " + url + (saved != null && !saved.name().equals(SavedModels.DEFAULT) ? "   model = " + saved.model() : ""));
        if (e == null) {
            System.out.println("NOTE: nothing is answering there right now. Saved anyway — start the "
                    + "server, then `codezaiku doctor`.");
        } else {
            if (!e.models().isEmpty()) System.out.println("serving: " + String.join(", ", e.models()));
            System.out.println("check it:  codezaiku smoke");
        }
        return 0;
    }

    private static int role(String[] a) throws IOException {
        if (a.length < 2 || a[1].equalsIgnoreCase("list")) {
            System.out.println("model roles (override per role with `codezaiku model role <role> <saved-name|clear>`):");
            for (var e : ModelRoles.allConfigured().entrySet()) {
                String val = e.getValue().isEmpty() ? "(auto)" : e.getValue();
                SavedModels.Entry resolved = ModelRoles.resolve(e.getKey(), null);
                String eff = resolved == null ? "" : "  -> " + resolved.name() + " (" + resolved.model() + " @ " + resolved.drive() + ")";
                System.out.printf(Locale.ROOT, "  %-10s %-14s%s%n", e.getKey(), val, eff);
            }
            return 0;
        }
        if (a.length < 3) {
            System.err.println("usage: codezaiku model role [list | <director|fast|vision|code|watchdog> <saved-name|clear>]");
            return 2;
        }
        ModelRoles.set(a[1], a[2]);
        String cur = ModelRoles.configured(a[1]);
        System.out.println("role " + a[1].toLowerCase(Locale.ROOT) + " = " + (cur.isEmpty() ? "(auto)" : cur));
        return 0;
    }

    private Models() { }
}

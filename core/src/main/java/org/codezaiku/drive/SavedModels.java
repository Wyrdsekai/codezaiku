package org.codezaiku.drive;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.drive.anthropic.Claude;
import org.codezaiku.drive.aws.Bedrock;
import org.codezaiku.drive.openai.OpenAI;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * The models CodeZaiku can run a job on, by name (0.3.13): each a server address, a model id, prices per million tokens, an effort and
 * a monthly cap, chosen per job — {@code codezaiku code … --model deepseek}, {@code /model fable} in the chat, the {@code model}
 * argument of the MCP tools, the model option of an ACP session, {@code run --model}. "DeepSeek through OpenRouter for this task,
 * the local 27B for that one, Claude for the careful one." Keys are kept once per host ({@code key.<host>}), so a key goes to its
 * own host and nowhere else; the current {@code drive} and {@code model} settings are the entry called {@code default}, so a
 * machine with nothing saved works as before.
 *
 * <p>Settings: {@code model.<name>.url} (what {@code codezaiku model add} has always written), {@code .id} (the model id the server
 * selects by), {@code .prices} ("in/out", "in/out/cache" or "in/out/cache/write" dollars per million tokens), {@code .effort}, {@code .cap} (dollars a
 * month), {@code .note}.
 */
public final class SavedModels {

    private SavedModels() { }

    public static final String DEFAULT = "default";

    /** Whether the model at this address is a metered API, as against a server of one's own: what a job sends there leaves the person's machines. */
    public static boolean hosted(String drive) {
        return DriveClient.hostedApi(drive) || Claude.is(drive) || OpenAI.is(drive) || Bedrock.is(drive);
    }
    static final String PREFIX = "CODEZAIKU_MODEL_";
    private static final List<String> FIELDS = List.of("URL", "ID", "PRICES", "EFFORT", "CAP", "NOTE", "TIER", "JOBS", "SEES");

    /** One saved model: where, which, what it costs, and whether it sees images ({@code sees}: true/false/null unprobed). */
    public record Entry(String name, String drive, String model, double[] prices, String effort, double cap, String note, String tierSet, Boolean sees) {
        public Entry(String name, String drive, String model, double[] prices, String effort, double cap, String note) { this(name, drive, model, prices, effort, cap, note, null, null); }
        public Entry(String name, String drive, String model, double[] prices, String effort, double cap, String note, String tierSet) { this(name, drive, model, prices, effort, cap, note, tierSet, null); }
        /** The model's tier for best judgement: set by hand, else the measured default for its family, else C. */
        public String tier() { return tierSet != null && !tierSet.isBlank() ? tierSet.toUpperCase(Locale.ROOT) : ModelTiers.of(model); }
        public String host() { String h = DriveClient.hostOf(drive); return h == null ? (drive == null ? "" : drive) : h; }
        /** A metered API, as against a server of one's own. */
        public boolean hosted() { return SavedModels.hosted(drive); }
        /** Whether this model likely supports image inputs based on explicit flag or well-known multimodal families. */
        public boolean seesLikely() {
            if (sees != null) return sees;
            return likelyMultimodalModel(model);
        }
        /** Human status of image/vision support for lists and guidance. */
        public String seesText() { return Boolean.TRUE.equals(sees) ? "vision" : Boolean.FALSE.equals(sees) ? "text-only" : (seesLikely() ? "vision (unprobed)" : "unprobed"); }
        /**
         * What tokens cost on this entry, in dollars; 0 when no prices are known. {@code usage}: prompt tokens (which include the cached
         * ones), tokens read from the server's cache, tokens written to it, completion tokens. A token written to the cache is priced as
         * input; the Claude API bills it at a quarter more, which the figures here leave out.
         */
        public double cost(long[] usage) {
            if (prices == null || usage == null) return 0;
            long cached = Math.max(0, usage[1]), uncached = Math.max(0, usage[0] - cached);
            double cacheRead = prices.length > 2 ? prices[2] : prices[0];
            return (uncached * prices[0] + cached * cacheRead + Math.max(0, usage[3]) * prices[1]) / 1e6;
        }
        public String pricesText() { return prices == null ? "" : trim(prices[0]) + "/" + trim(prices[1]) + (prices.length > 2 ? "/" + trim(prices[2]) : "") + (prices.length > 3 ? "/" + trim(prices[3]) : ""); }
        static String trim(double d) { String s = String.format(Locale.ROOT, "%.4f", d); s = s.replaceAll("0+$", "").replaceAll("\\.$", ""); return s.isEmpty() ? "0" : s; }
        /** A line a person reads: "deepseek: deepseek/deepseek-v4.1-flash via openrouter.ai — $0.024/0.72 per M". */
        public String line() {
            return name + ": " + model + " via " + host() + (prices == null ? "" : " — $" + pricesText() + " per M") + (effort == null || effort.isBlank() ? "" : ", effort " + effort)
                    + (cap > 0 ? ", cap $" + trim(cap) + " a month" : "") + ", tier " + tier()
                    + (Boolean.TRUE.equals(sees) ? ", vision" : Boolean.FALSE.equals(sees) ? ", text-only" : "")
                    + jobsText(name) + (note == null || note.isBlank() ? "" : " (" + note + ")");
        }
        /** "deepseek (deepseek/deepseek-v4.1-flash via openrouter.ai)", or the model and host alone for an unnamed choice. */
        public String describe() { return (name == null || name.isBlank() ? "" : name + " (") + model + " via " + host() + (name == null || name.isBlank() ? "" : ")"); }
    }

    /** A name as the settings keep it: lower case, letters, digits and hyphens. */
    public static String nameOk(String name) {
        if (name == null) return "A saved model needs a name.";
        String n = name.strip().toLowerCase(Locale.ROOT);
        if (!n.matches("[a-z0-9][a-z0-9-]{0,39}")) return "A saved model's name is letters, digits and hyphens, up to forty: deepseek, local-27b, fable.";
        return "";
    }

    static String key(String name, String field) { return PREFIX + name.strip().toLowerCase(Locale.ROOT).replace('-', '_').toUpperCase(Locale.ROOT) + "_" + field.toUpperCase(Locale.ROOT); }

    /** The saved models by name, the {@code default} one first (the drive and model settings as they stand). */
    public static Map<String, Entry> all() {
        Map<String, Entry> out = new LinkedHashMap<>();
        out.put(DEFAULT, defaultEntry());
        TreeSet<String> names = new TreeSet<>();
        for (String k : Config.keysWithPrefix(PREFIX)) {
            String rest = k.substring(PREFIX.length());
            int cut = rest.lastIndexOf('_');
            if (cut <= 0) continue;
            if (!FIELDS.contains(rest.substring(cut + 1))) continue;   // CODEZAIKU_MODEL_DEFAULT is the host-default channel, not a saved model
            names.add(rest.substring(0, cut).toLowerCase(Locale.ROOT).replace('_', '-'));
        }
        for (String n : names) { if (n.equals(DEFAULT)) continue; Entry e = get(n); if (e != null) out.put(n, e); }
        return out;
    }

    /** The entry called {@code default}: the drive and model settings, with the prices, effort and cap kept under that name when any are. */
    public static Entry defaultEntry() {
        String drive = Config.get("CODEZAIKU_DRIVE", "http://localhost:8200"), model = Config.get("CODEZAIKU_MODEL", "local-model");
        return new Entry(DEFAULT, drive, model, prices(Config.get(key(DEFAULT, "PRICES"))), effortOf(Config.get(key(DEFAULT, "EFFORT"))), capOf(Config.get(key(DEFAULT, "CAP"))), Config.get(key(DEFAULT, "NOTE"), ""), Config.get(key(DEFAULT, "TIER")), seesOf(Config.get(key(DEFAULT, "SEES"))));
    }

    /** The saved model by name, {@code default} included; null when there is none. A saved address with no id sends the model setting, which a local server ignores. */
    public static Entry get(String name) {
        if (name == null || name.isBlank() || name.strip().equalsIgnoreCase(DEFAULT)) return defaultEntry();
        String n = name.strip().toLowerCase(Locale.ROOT);
        if (!nameOk(n).isEmpty()) return null;
        String drive = Config.get(key(n, "URL")), id = Config.get(key(n, "ID"));
        if (drive == null || drive.isBlank()) return null;
        return new Entry(n, Config.driveBase(drive), id == null || id.isBlank() ? Config.get("CODEZAIKU_MODEL", "local-model") : id.strip(),
                prices(Config.get(key(n, "PRICES"))), effortOf(Config.get(key(n, "EFFORT"))), capOf(Config.get(key(n, "CAP"))), Config.get(key(n, "NOTE"), ""), Config.get(key(n, "TIER")), seesOf(Config.get(key(n, "SEES"))));
    }

    /** Adds or changes a saved model; a null field is left as it is. The name must pass {@link #nameOk}; {@code default} is the settings themselves. */
    public static Entry put(String name, String drive, String model, String prices, String effort, String cap, String note) throws IOException { return put(name, drive, model, prices, effort, cap, note, null); }

    /** As above, with the tier (A, B or C, or blank to go back to the measured default). */
    public static Entry put(String name, String drive, String model, String prices, String effort, String cap, String note, String tier) throws IOException {
        String why = nameOk(name);
        if (name != null && name.strip().equalsIgnoreCase(Auto.NAME)) throw new IllegalArgumentException("The name auto is best judgement itself: codezaiku code <project> \"…\" --model auto.");
        if (!why.isEmpty()) throw new IllegalArgumentException(why);
        String n = name.strip().toLowerCase(Locale.ROOT);
        for (String field : new String[]{drive, model, prices, effort, cap, note, tier}) {
            if (field != null && field.matches("(?s).*[\\r\\n\\u0000\\u0085\\u2028\\u2029].*")) {
                throw new IllegalArgumentException("Saved model fields must be single-line without control characters.");
            }
        }
        if (drive != null) {
            String address = hostAddress(drive.strip());
            if (!address.matches("^https?://\\S+$") && !Bedrock.is(address))
                throw new IllegalArgumentException("The address must start with http:// or https://, or be a host word: anthropic, openai, openrouter, gemini, nebius, huggingface, deepseek, moonshot.");
            Config.set(n.equals(DEFAULT) ? "CODEZAIKU_DRIVE" : key(n, "URL"), Bedrock.is(address) ? address : Config.driveBase(address));
        }
        if (model != null) Config.set(n.equals(DEFAULT) ? "CODEZAIKU_MODEL" : key(n, "ID"), model.strip());
        if (prices != null) {
            if (!prices.isBlank() && prices(prices) == null) throw new IllegalArgumentException("Prices are dollars per million tokens as in/out, in/out/cache or in/out/cache/write (a write to the host's prompt cache), for example 0.024/0.72/0.005.");
            setOrUnset(key(n, "PRICES"), prices.strip());
        }
        if (effort != null) setOrUnset(key(n, "EFFORT"), effort.strip().toLowerCase(Locale.ROOT));
        if (cap != null) { if (!cap.isBlank() && capOf(cap) < 0) throw new IllegalArgumentException("A cap is dollars a month, for example 20."); setOrUnset(key(n, "CAP"), cap.strip()); }
        if (note != null) setOrUnset(key(n, "NOTE"), note.strip());
        if (tier != null) { String t = tier.strip().toUpperCase(Locale.ROOT); if (!t.isEmpty() && !t.matches("[ABC]")) throw new IllegalArgumentException("A tier is A, B or C."); setOrUnset(key(n, "TIER"), t); }
        Entry e = get(n);
        if (e == null) throw new IllegalArgumentException("A saved model needs an address: codezaiku model add " + n + " <address> [<model id>].");
        return e;
    }

    private static void setOrUnset(String key, String value) throws IOException { if (value.isEmpty()) Config.unset(key); else Config.set(key, value); }

    /**
     * How many jobs at once the saved model takes on its server ({@code model set <name> --jobs <n|auto>}): a whole number, {@code auto}
     * (as many as its server says), {@code 0} (no limit, whatever the setting says); null when it says nothing (the setting jobs_at_once
     * holds, or nothing does).
     */
    public static String jobsOf(String name) {
        if (name == null || name.isBlank()) return null;
        String v = Config.get(key(name.strip().toLowerCase(Locale.ROOT), "JOBS"));
        if (v == null || v.isBlank()) return null;
        String j = v.strip().toLowerCase(Locale.ROOT);
        if (j.equals("auto")) return j;
        try { int n = Integer.parseInt(j); return n < 0 ? null : String.valueOf(n); } catch (NumberFormatException e) { return null; }
    }

    /** Sets or takes away how many jobs at once the saved model takes: a whole number, auto, 0 for no limit, blank to say nothing. */
    public static void putJobs(String name, String jobs) throws IOException {
        String n = name.strip().toLowerCase(Locale.ROOT);
        String j = jobs.strip().toLowerCase(Locale.ROOT);
        if (!j.isEmpty() && !j.equals("auto") && !j.matches("\\d{1,4}"))
            throw new IllegalArgumentException("--jobs is how many jobs at once: a whole number, auto for as many as its server says, 0 for no limit.");
        setOrUnset(key(n, "JOBS"), j);
    }

    /** Sets or clears whether a saved model sees images ({@code on}, {@code off}, or blank to clear). */
    public static void putSees(String name, String raw) throws IOException {
        String n = name == null ? "" : name.strip().toLowerCase(Locale.ROOT);
        String v = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        if (!v.isEmpty() && !v.equals("on") && !v.equals("off") && !v.equals("true") && !v.equals("false")) {
            throw new IllegalArgumentException("--vision takes on, off, or blank to clear.");
        }
        String norm = (v.equals("on") || v.equals("true")) ? "on" : (v.equals("off") || v.equals("false")) ? "off" : "";
        setOrUnset(key(n, "SEES"), norm);
    }

    /** Sets or clears the saved model's vision capability flag directly. */
    public static void putSees(String name, Boolean sees) throws IOException {
        putSees(name, sees == null ? "" : (sees ? "on" : "off"));
    }

    static Boolean seesOf(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String v = raw.strip().toLowerCase(Locale.ROOT);
        if (v.equals("on") || v.equals("true") || v.equals("1") || v.equals("yes")) return Boolean.TRUE;
        if (v.equals("off") || v.equals("false") || v.equals("0") || v.equals("no")) return Boolean.FALSE;
        return null;
    }

    /** Heuristic for well-known multimodal model families when an entry has not been explicitly flagged or probed yet. */
    public static boolean likelyMultimodalModel(String model) {
        if (model == null || model.isBlank()) return false;
        String m = model.strip().toLowerCase(Locale.ROOT);
        return m.contains("vision") || m.contains("-vl") || m.contains("_vl") || m.contains("vl-")
                || m.contains("gemma-4") || m.contains("gemma4")
                || m.contains("qwen3.8") || m.contains("qwen2.5-vl") || m.contains("qwen3-vl")
                || m.contains("claude-") || m.contains("gemini-")
                || m.contains("gpt-4o") || m.contains("gpt-5") || m.contains("gpt-6")
                || m.contains("kimi-k3") || m.contains("pixtral") || m.contains("llava");
    }

    /**
     * Resolves the entry pictures/screenshots should go to (matching ResearchZosho's seeing-model lookup):
     * <ol>
     *   <li>Explicit vision settings ({@code CODEZAIKU_VISION_DRIVE} and optional {@code CODEZAIKU_VISION_MODEL},
     *       or {@code CODEZAIKU_VISION_MODEL} naming a saved model entry).</li>
     *   <li>A saved entry explicitly marked {@code --vision on} (preferring an entry named {@code vision},
     *       then other named entries, then {@code default}).</li>
     *   <li>An unprobed entry whose model family is known to support vision ({@link #likelyMultimodalModel}).</li>
     * </ol>
     * When {@code localOnly} is true (for projects marked {@code .codezaiku/private}), hosted/external
     * endpoints are skipped so screenshots never leave the user's machines.
     */
    public static Entry seeing(boolean localOnly) {
        String vm = Config.get("CODEZAIKU_VISION_MODEL");
        String vd = Config.get("CODEZAIKU_VISION_DRIVE");
        if (vd != null && !vd.isBlank()) {
            String base = Config.driveBase(vd.strip());
            boolean external = hosted(base) || !Ceiling.ownNetwork(base);
            if (!localOnly || !external) {
                String modelId = (vm != null && !vm.isBlank()) ? vm.strip() : defaultEntry().model();
                Entry matched = null;
                for (Entry e : all().values()) {
                    if (sameDrive(e.drive(), base) && e.model().equals(modelId)) { matched = e; break; }
                }
                if (matched != null) return new Entry(matched.name(), matched.drive(), matched.model(), matched.prices(), matched.effort(), matched.cap(), matched.note(), matched.tierSet(), Boolean.TRUE);
                return new Entry("vision", base, modelId, null, effortOf(null), 0, "vision setting", null, Boolean.TRUE);
            }
        } else if (vm != null && !vm.isBlank()) {
            String named = vm.strip();
            Entry saved = nameOk(named).isEmpty() ? get(named) : null;
            if (saved != null && (!localOnly || !isExternal(saved)) && hasKey(saved)) {
                return saved;
            }
        }
        Map<String, Entry> entries = all();
        Entry namedVision = entries.get("vision");
        if (namedVision != null && !Boolean.FALSE.equals(namedVision.sees()) && (!localOnly || !isExternal(namedVision)) && hasKey(namedVision)) {
            return namedVision;
        }
        Entry explicit = null;
        Entry likely = null;
        for (Entry e : entries.values()) {
            if (localOnly && isExternal(e)) continue;
            if (!hasKey(e)) continue;
            if (Boolean.TRUE.equals(e.sees())) {
                if (explicit == null || DEFAULT.equals(explicit.name())) explicit = e;
            } else if (e.sees() == null && e.seesLikely()) {
                if (likely == null || DEFAULT.equals(likely.name())) likely = e;
            }
        }
        return explicit != null ? explicit : likely;
    }

    /** Convenience wrapper for non-private projects. */
    public static Entry seeing() { return seeing(false); }

    /** Ready {@link DriveClient} for the resolved vision model, or null if none is available. */
    public static DriveClient seeingDrive(boolean localOnly) {
        Entry e = seeing(localOnly);
        return e == null ? null : new DriveClient(e.drive(), e.model()).effort(e.effort());
    }

    /** Ready {@link DriveClient} for the resolved vision model (non-private), or null if none is available. */
    public static DriveClient seeingDrive() { return seeingDrive(false); }

    private static boolean isExternal(Entry e) {
        return e.hosted() || (!Bedrock.is(e.drive()) && !Ceiling.ownNetwork(e.drive()));
    }

    /** Actionable setup guidance when no vision-capable model is configured. */
    public static String noEyesGuidance() {
        return "No vision-capable model is configured. To enable multimodal visual review: "
                + "mark an existing model with `codezaiku model set <name> --vision on`, "
                + "probe one with `codezaiku model test <name> --vision`, "
                + "add a local multimodal server (e.g. llama.cpp started with --mmproj for qwen3.8-27b or gemma-4) "
                + "or a hosted vision model (`codezaiku model add vision openrouter <model-id>`), "
                + "or set `CODEZAIKU_VISION_DRIVE` and `CODEZAIKU_VISION_MODEL`.";
    }

    private static String jobsText(String name) {
        String j = jobsOf(name);
        if (j == null) return "";
        if (j.equals("auto")) return ", as many jobs at once as its server says";
        int n = Integer.parseInt(j);
        return n == 0 ? ", any number of jobs at once" : ", " + n + " job" + (n == 1 ? "" : "s") + " at once";
    }

    /** Takes a saved model out; the default cannot be removed. Returns whether there was one. */
    public static boolean remove(String name) throws IOException {
        String n = name == null ? "" : name.strip().toLowerCase(Locale.ROOT);
        if (n.isEmpty() || n.equals(DEFAULT)) throw new IllegalArgumentException("The default is the drive and model settings; change those instead (codezaiku model use …).");
        boolean any = false;
        for (String f : FIELDS) any |= Config.unset(key(n, f));
        return any;
    }

    /** The words a host goes by, as an address; anything else is taken as the address it is. */
    public static String hostAddress(String word) {
        String w = word.strip().toLowerCase(Locale.ROOT);
        return switch (w) {
            case "anthropic", "claude" -> "https://api.anthropic.com";
            case "openai" -> OpenAI.BASE;
            case "openrouter" -> "https://openrouter.ai/api/v1";
            case "gemini", "google" -> "https://generativelanguage.googleapis.com/v1beta/openai";
            case "nebius" -> "https://api.tokenfactory.nebius.com/v1";
            case "huggingface", "hf" -> "https://router.huggingface.co/v1";
            case "deepseek" -> "https://api.deepseek.com/v1";
            case "moonshot", "kimi" -> "https://api.moonshot.ai/v1";
            default -> word.strip();
        };
    }

    static double[] prices(String s) {
        if (s == null || s.isBlank()) return null;
        String[] p = s.strip().split("/");
        if (p.length < 2 || p.length > 4) return null;
        try { double[] out = new double[p.length]; for (int i = 0; i < p.length; i++) { out[i] = Double.parseDouble(p[i].strip().replace("$", "")); if (out[i] < 0) return null; } return out; }
        catch (NumberFormatException e) { return null; }
    }

    static double capOf(String s) { if (s == null || s.isBlank()) return 0; try { double d = Double.parseDouble(s.strip().replace("$", "")); return d < 0 ? -1 : d; } catch (NumberFormatException e) { return -1; } }

    /** The entry's own effort, else the setting every drive reads (CODEZAIKU_REASONING_EFFORT), else none. */
    static String effortOf(String own) {
        if (own != null && !own.isBlank()) return own.strip();
        return Config.get("CODEZAIKU_REASONING_EFFORT", "");
    }

    /** Every saved model as a list, for a protocol or a page. The key itself is never in it, only whether one is kept. */
    public static ArrayNode list(ObjectMapper m) {
        ArrayNode out = m.createArrayNode();
        for (Entry e : all().values()) {
            ObjectNode o = out.addObject();
            o.put("name", e.name()); o.put("drive", e.drive()); o.put("model", e.model()); o.put("host", e.host()); o.put("hosted", e.hosted());
            if (e.prices() != null) o.put("prices", e.pricesText());
            if (e.effort() != null && !e.effort().isBlank()) o.put("effort", e.effort());
            if (e.cap() > 0) o.put("cap", e.cap());
            o.put("tier", e.tier());
            if (e.sees() != null) o.put("sees", e.sees());
            o.put("seesLikely", e.seesLikely());
            if (e.note() != null && !e.note().isBlank()) o.put("note", e.note());
            o.put("key", hasKey(e));
            o.put("line", e.line());
        }
        return out;
    }

    /** Whether a key is kept that would reach this entry's host: its own, or the one key setting. A local server needs none. */
    public static boolean hasKey(Entry e) {
        if (!e.hosted()) return true;
        String k = DriveClient.keyFor(e.drive());
        return k != null && !k.isBlank();
    }

    /** The names, for a picker or a usage line. */
    public static List<String> names() { return new ArrayList<>(all().keySet()); }

    // ---- choosing one for a job ----

    /** What a job runs on: the entry (named, or the default, or an unnamed one made of a drive and model given by hand), and its drive and model. */
    public record Choice(Entry entry, String drive, String model, String why) {
        public Choice(Entry entry, String drive, String model) { this(entry, drive, model, null); }
        public boolean named() { return entry.name() != null && !entry.name().isBlank(); }
    }

    /** Best judgement for a job: the pick and its reasoning as a choice. */
    /**
     * The free twin of a model on OpenRouter ({@code <id>:free}, rate-limited, the same weights), when nobody is waiting: opencode
     * shows the free models beside their paid twins; best judgement takes one when the job can wait (2026-10-17). Null when there is
     * none, the job is interactive, or the entry is not on OpenRouter.
     */
    static String freeTwin(Entry e, Auto.Job job) {
        if (e == null || job == null || job.interactive() || e.model() == null || e.model().endsWith(":free")) return null;
        String host = e.host();
        if (host == null || !DriveClient.hostIs(host, "openrouter.ai")) return null;
        String twin = e.model() + ":free";
        return DriveClient.OpenRouterModels.knows(twin) ? twin : null;
    }

    public static Choice choose(Auto.Job job) {
        Auto.Pick p = Auto.choose(job);
        String twin = freeTwin(p.entry(), job);
        if (twin != null) return new Choice(p.entry(), p.entry().drive(), twin, p.why() + "; its free twin " + twin + ", since nobody is waiting (rate-limited, the same model)");
        return new Choice(p.entry(), p.entry().drive(), p.entry().model(), p.why());
    }

    /**
     * The model for a job. {@code modelArg} may be a saved name, which brings its own address, id and effort; else it is a model id
     * on {@code driveArg} (or the drive setting). A drive and model given by hand that are the default's get the default's prices;
     * any other pair is priced by a saved model with the same address and id when there is one, else not at all.
     */
    public static Choice choose(String driveArg, String modelArg) {
        String want = modelArg == null ? "" : modelArg.strip();
        if (!want.isEmpty() && nameOk(want).isEmpty()) {
            Entry e = get(want);
            if (e != null) return new Choice(e, e.drive(), e.model());
        }
        String drive = Config.driveBase(driveArg == null || driveArg.isBlank() ? Config.get("CODEZAIKU_DRIVE", "http://localhost:8200") : driveArg);
        String model = want.isEmpty() ? Config.get("CODEZAIKU_MODEL", "local-model") : want;
        for (Entry e : all().values()) if (sameDrive(e.drive(), drive) && e.model().equals(model)) return new Choice(e, drive, model);
        return new Choice(new Entry("", drive, model, null, effortOf(null), 0, ""), drive, model);
    }

    private static boolean sameDrive(String a, String b) {
        if (a == null || b == null) return false;
        return Config.driveBase(a).replaceAll("/+$", "").equalsIgnoreCase(Config.driveBase(b).replaceAll("/+$", ""));
    }
}

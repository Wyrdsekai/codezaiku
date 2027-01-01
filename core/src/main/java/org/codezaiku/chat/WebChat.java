package org.codezaiku.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.codezaiku.Notice;
import org.codezaiku.analyze.WebAnalyze;
import org.codezaiku.drive.Ceiling;
import org.codezaiku.drive.DriveClient;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.skills.Skill;
import org.codezaiku.skills.SkillRegistry;
import org.codezaiku.subagent.SubagentRunner;
import org.codezaiku.subagent.WorktreePool;
import org.codezaiku.tools.Fetch;
import org.codezaiku.tools.VisionAttachments;

import java.io.IOException;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * The chat in the browser, for several projects under one server. Each project has its own loop — the terminal chat's, talking through a
 * {@link WebIo} — started when its page is first opened and kept for as long as the server runs, so a conversation survives a closed tab.
 * The page polls the loop's transcript, sends what the person types, and shows a question the chat asks as buttons. Moving to another
 * project is a link; "switch here" also carries where the person was, as a note the next message in the new project includes.
 *
 * <p>Listens on the loopback by default, where whoever reaches the port is the person. On the network it asks for a token once: the
 * browser keeps it as a cookie, and every request must carry it, because the page's buttons answer the questions that let the chat write
 * and run things in the projects.
 */
public final class WebChat {
    private static final ObjectMapper M = new ObjectMapper();

    /** One project's running chat. */
    static final class Loop {
        final String id; final Path root; volatile WebIo io = new WebIo(); volatile ChatRepl repl; volatile Thread thread; volatile String died; volatile long started;
        Loop(String id, Path root) { this.id = id; this.root = root; }
        String name() { Path n = root.getFileName(); return n == null ? root.toString() : n.toString(); }
        boolean running() { Thread t = thread; return t != null && t.isAlive(); }
        String state() { if (died != null) return "ended: " + died; if (!running()) return "not started"; if (io.pendingSecret() != null) return "asking you"; return io.pending() == null ? "working" : io.pending().contains("[") || io.pending().contains(" / ") ? "asking you" : "ready"; }
    }

    private final Map<String, Loop> loops = new LinkedHashMap<>();
    private final String driveUrl, model; private final SavedModels.Entry entry; private final ChatConsent.Mode mode; private final int maxTurns;
    private final Path registry;
    private HttpServer server;
    /** Folders the kept list named that are no longer there, dropped from it. */
    private final List<String> skipped = new ArrayList<>();
    public List<String> skipped() { return skipped; }
    /** The token a request must carry (as the cookie {@code cz}), or null when none is asked for. */
    private volatile String token;
    /** The people who may use it and as what; the owner's master key is the token. */
    private volatile WebAccounts accounts;
    /** Optional per-session spending limit (--max-usd), off by default. */
    private volatile double maxUsd;
    /** Session full-access and remote-host configuration passed to each spawned ChatRepl. */
    private volatile boolean fullAccess;
    private volatile boolean allowFullAccess = true;
    private volatile boolean allowRemote = true;
    private final List<String> initialRemotes = new ArrayList<>();
    private final WebAnalyze webAnalyze = new WebAnalyze(
            this::handoffFromAnalyze,
            () -> projects().stream().map(l -> l.root).toList(),
            () -> maxUsd > 0 ? maxUsd : null);

    /** {@code registry}: the file the project list is kept in (null keeps it in memory only). */
    public WebChat(List<Path> projects, String driveUrl, String model, SavedModels.Entry entry, ChatConsent.Mode mode, int maxTurns, Path registry) throws IOException {
        this.driveUrl = driveUrl; this.model = model; this.entry = entry; this.mode = mode; this.maxTurns = maxTurns; this.registry = registry;
        if (registry != null && Files.isRegularFile(registry)) for (String l : Files.readAllLines(registry, StandardCharsets.UTF_8)) {
            if (l.isBlank()) continue;
            try { add(Path.of(l.strip()), false); }
            catch (IllegalArgumentException e) { skipped.add(l.strip()); }   // a folder that is gone: left off the list, said at the start
        }
        for (Path p : projects) add(p, false);
        save();
    }

    /** Ask every request for this token, given once on the sign-in page; null asks for none. */
    public WebChat token(String token) { this.token = token == null || token.isBlank() ? null : token.strip(); return this; }
    /** The people file and the session secret live in {@code dir}; without it, whoever reaches the port is the owner. */
    public WebChat accounts(Path dir) throws IOException { this.accounts = dir == null ? null : new WebAccounts(dir); return this; }
    /** Optional per-session spending limit (--max-usd) passed to each project's chat loop; 0 leaves it off. */
    public WebChat budget(double maxUsd) { this.maxUsd = maxUsd; return this; }
    /** Start each chat loop with session full-access enabled (honoured only when {@link #allowFullAccess} permits it). */
    public WebChat fullAccess(boolean on) { this.fullAccess = on; return this; }
    /** Permit {@code /full-access} in spawned chats; network-bound web servers default this to false. */
    public WebChat allowFullAccess(boolean allow) { this.allowFullAccess = allow; return this; }
    /** Permit {@code /remote} in spawned chats; network-bound web servers default this to false. */
    public WebChat allowRemote(boolean allow) { this.allowRemote = allow; return this; }
    /** Queue a remote host spec to attach to each spawned chat when {@link #allowRemote} permits it. */
    public WebChat addRemote(String hostSpec) {
        if (hostSpec != null && !hostSpec.isBlank()) initialRemotes.add(hostSpec.strip());
        return this;
    }
    public WebAccounts accounts() { return accounts; }
    public String token() { return token; }

    /** A fresh token: letters and digits a person can type, from a secure source. */
    public static String newToken() {
        String abc = "abcdefghjkmnpqrstuvwxyz23456789"; SecureRandom r = new SecureRandom(); StringBuilder b = new StringBuilder();
        for (int i = 0; i < 20; i++) { if (i > 0 && i % 5 == 0) b.append('-'); b.append(abc.charAt(r.nextInt(abc.length()))); }
        return b.toString();
    }

    /** The token kept in {@code file}, made on first use so it stays the same from one start to the next. */
    public static String tokenKept(Path file) throws IOException {
        if (Files.isRegularFile(file)) { String t = Files.readString(file, StandardCharsets.UTF_8).strip(); if (!t.isEmpty()) return t; }
        String t = newToken();
        Files.createDirectories(file.getParent()); Files.writeString(file, t + "\n", StandardCharsets.UTF_8);
        try { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")); } catch (UnsupportedOperationException | IOException ignored) { }
        return t;
    }

    static String cookie(HttpExchange x, String name) {
        for (String h : x.getRequestHeaders().getOrDefault("Cookie", List.of())) for (String c : h.split(";")) { String[] kv = c.strip().split("=", 2); if (kv.length == 2 && kv[0].equals(name)) return kv[1]; }
        return null;
    }

    /** Who this request is from: with no token (this machine only) whoever reaches it is the owner; else the token's owner or a signed session's person; else null. */
    WebAccounts.Person who(HttpExchange x) throws IOException {
        String t = token;
        if (t == null) return new WebAccounts.Person("you", WebAccounts.OWNER);   // this machine only: whoever reaches it is the owner
        String c = cookie(x, "cz");
        if (c != null && MessageDigest.isEqual(c.getBytes(StandardCharsets.UTF_8), t.getBytes(StandardCharsets.UTF_8))) return new WebAccounts.Person("owner", WebAccounts.OWNER);
        if (c != null && accounts != null) return accounts.check(c);
        return null;
    }

    String loginPage(boolean wrong) throws IOException {
        boolean named = accounts != null && accounts.any();
        String in = "style=\"font:inherit;padding:.5em .7em;border:1px solid var(--line);border-radius:.5em;background:var(--bg);color:var(--ink)\"";
        return head("CodeZaiku") + "<nav id=\"side\"><p class=\"brand\">CodeZaiku</p></nav><main><header><b>Sign in</b></header><div class=\"home\">"
                + "<p>This chat can change files and run commands in your projects, so it asks who you are" + (named ? ": your name and password, or the owner's token alone" : ": the token it printed when it started") + (wrong ? ". <b>That was not it.</b>" : ".") + "</p>"
                + "<form method=\"post\" action=\"/login\" style=\"display:flex;gap:.6em;max-width:36em;flex-wrap:wrap\">" + (named ? "<input name=\"name\" placeholder=\"name (blank for the owner's token)\" " + in + ">" : "") + "<input name=\"token\" type=\"password\" placeholder=\"" + (named ? "password or token" : "the token") + "\" autofocus required " + in + "><button>Enter</button></form>"
                + "<p class=\"note\">The token travels once, over this network, and the browser keeps it as a cookie for a month. On a network you do not trust, reach this machine over a tunnel such as Tailscale instead.</p></div></main></body></html>";
    }
    /** The project list, as the page shows it. */
    public synchronized List<Loop> projects() { return new ArrayList<>(loops.values()); }

    /** A project by its path; the one already listed when it is. */
    public synchronized Loop add(Path root, boolean persist) throws IOException {
        Path r = root.toAbsolutePath().normalize();
        if (!Files.isDirectory(r)) throw new IllegalArgumentException("not a folder: " + r);
        for (Loop l : loops.values()) if (l.root.equals(r)) return l;
        String base = r.getFileName() == null ? "root" : r.getFileName().toString().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        String id = base.isEmpty() ? "project" : base; int n = 2; while (loops.containsKey(id)) id = base + "-" + n++;
        Loop l = new Loop(id, r); loops.put(id, l);
        if (persist) save();
        return l;
    }

    /** Adds/finds the chat loop for {@code projectRoot}, carries an analysis context note into it, and returns its chat URL. */
    private String handoffFromAnalyze(Path projectRoot, String message) throws IOException {
        Loop l = add(projectRoot, true);
        loop(l.id);
        String clean = message.replaceAll("[\\r\\n]+", " ").strip();
        l.io.say("/carry " + clean);
        return "/chat?project=" + enc(l.id);
    }

    /** A project taken off the list; its chat, if running, ends with the server. */
    public synchronized boolean remove(String id) throws IOException {
        Loop l = loops.remove(id);
        if (l == null) return false;
        Thread t = l.thread; if (t != null && t.isAlive()) t.interrupt();
        save();
        return true;
    }

    private void save() throws IOException {
        if (registry == null) return;
        Files.createDirectories(registry.getParent());
        StringBuilder b = new StringBuilder(); for (Loop l : loops.values()) b.append(l.root).append('\n');
        Files.writeString(registry, b.toString(), StandardCharsets.UTF_8);
    }

    /** The loop of a project, started on first use. */
    synchronized Loop loop(String id) {
        Loop l = loops.get(id);
        if (l == null) return null;
        if (!l.running() && l.died == null) {
            l.started = System.nanoTime();   // a page compares it: a chat started again begins a new transcript
            l.io.allowSecret(token == null); // masked browser secret prompt is loopback-only; network web uses CLI `model key`
            List<String[]> earlier = ChatSession.list(l.root);
            if (!earlier.isEmpty()) {   // the page opens on the project's last conversation, and the chat continues it
                String[] e = earlier.get(0);
                l.io.history("notify", "Earlier conversation, continued: " + e[1] + " (" + e[2] + (e[2].equals("1") ? " turn" : " turns") + ")");
                for (String[] row : rows(ChatSession.storeDir(l.root).resolve(e[0] + ".log.jsonl"))) l.io.history(row[0].equals("user") ? "me" : row[0].equals("error") ? "notify" : "out", row[1]);
                l.io.say("/resume");
            }
            ChatRepl repl = new ChatRepl(l.root, driveUrl, model, mode, maxTurns, null)
                    .entry(entry)
                    .io(l.io)
                    .allowFullAccess(allowFullAccess)
                    .allowRemote(allowRemote)
                    .fullAccess(fullAccess && allowFullAccess);
            if (maxUsd > 0) repl.budget(maxUsd);
            if (allowRemote) {
                for (String remote : initialRemotes) repl.addRemote(remote);
            }
            l.repl = repl;
            Thread t = new Thread(() -> {
                try {
                    repl.run();
                    Path to = repl.switchTo();
                    if (to != null) {   // typed /switch: the other project gets the place, this chat ends here with a word
                        try { Loop other = add(to, true); other.io.say("/carry " + repl.switchNote()); l.io.notifyLine("switched to " + other.name() + ": open it from the menu; this chat ended here, start it again when you are back"); l.died = "switched to " + other.name(); }
                        catch (IllegalArgumentException | IOException e) { l.io.notifyLine("! could not switch: " + e.getMessage()); l.died = "the chat ended"; }
                    } else l.died = "the chat ended";
                }
                catch (Throwable e) { l.died = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()); l.io.notifyLine("! the chat ended: " + l.died); }
            }, "codezaiku-web-" + id);
            t.setDaemon(true); l.thread = t; t.start();
        }
        return l;
    }

    /** The said and the answered of a conversation's transcript, in order: role and text, the tool rows left out. */
    static List<String[]> rows(Path transcript) {
        List<String[]> out = new ArrayList<>();
        if (!Files.isRegularFile(transcript)) return out;
        try {
            for (String line : Files.readAllLines(transcript, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                JsonNode n; try { n = M.readTree(line); } catch (IOException e) { continue; }
                String role = n.path("role").asText(""), text = n.path("text").asText("");
                if (!text.isBlank() && (role.equals("user") || role.equals("agent") || role.equals("plan") || role.equals("error"))) out.add(new String[]{role, text});
            }
        } catch (IOException ignored) { }
        return out;
    }

    public HttpServer start(String host, int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(host, port), 0);
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "codezaiku-web-http"); t.setDaemon(true); return t; }));
        server.start();
        return server;
    }
    public int port() { return server.getAddress().getPort(); }
    public void stop() { if (server != null) server.stop(0); }

    private void handle(HttpExchange x) throws IOException {
        try {
            String path = x.getRequestURI().getPath(), method = x.getRequestMethod();
            // with no token whoever reaches the port is the owner: only by this computer's own name, and a form only from the chat's own page (OwnPage)
            if (token == null && !OwnPage.thisComputer(x.getRequestHeaders().getFirst("Host"))) { send(x, 403, "text/plain; charset=utf-8", OwnPage.NAME_REFUSED); return; }
            if (!OwnPage.formAllowed(x)) { send(x, 403, "text/plain; charset=utf-8", OwnPage.FORM_REFUSED); return; }
            Map<String, String> q = query(x.getRequestURI().getRawQuery());
            boolean isAnalyzePath = path.equals("/analyze") || path.startsWith("/analyze/");
            boolean rawBody = isAnalyzePath || path.equals("/chat/upload");
            Map<String, String> form = ("POST".equals(method) && !rawBody) ? query(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)) : Map.of();
            if (path.equals("/login")) {   // the owner's token, or a named person's password; the browser keeps a session for a month
                if ("POST".equals(method)) {
                    String given = form.getOrDefault("token", "").strip(), name = form.getOrDefault("name", "").strip();
                    if (name.isEmpty() && token != null && MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) { x.getResponseHeaders().add("Set-Cookie", "cz=" + token + "; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000"); redirect(x, "/"); return; }
                    WebAccounts.Person p = accounts == null || name.isEmpty() ? null : accounts.signIn(name, given);
                    if (p != null) { x.getResponseHeaders().add("Set-Cookie", "cz=" + accounts.session(p, 30) + "; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000"); redirect(x, "/"); }
                    else send(x, 403, "text/html; charset=utf-8", loginPage(true));
                } else send(x, 200, "text/html; charset=utf-8", loginPage(false));
                return;
            }
            if (path.equals("/logout")) {   // a button of the chat's own pages: the same request from another site is refused (OwnPage), and a link leads only to the button
                if ("POST".equals(method)) { x.getResponseHeaders().add("Set-Cookie", "cz=; Path=/; HttpOnly; Max-Age=0"); redirect(x, "/login"); }
                else send(x, 200, "text/html; charset=utf-8", head("Sign out · CodeZaiku") + band(who(x), "/logout") + "<main><header><b>Sign out</b></header><div class=\"home\"><form method=\"post\" action=\"/logout\"><button>Sign out</button></form><p><a href=\"/\">Back</a></p></div></main>" + script("shell") + "</body></html>");
                return;
            }
            if (path.startsWith("/static/")) { sendScript(x, path.substring("/static/".length())); return; }
            WebAccounts.Person me = path.equals("/health") ? new WebAccounts.Person("", "") : who(x);
            if (me == null) {
                if (path.startsWith("/chat/") && !path.equals("/chat") || path.equals("/projects") || path.equals("/models")
                        || path.startsWith("/analyze/") || path.startsWith("/media/")) send(x, 401, "application/json", "{\"error\":\"sign in first\"}");
                else redirect(x, "/login");
                return;
            }
            boolean acts = me.owner();
            if (!acts && "POST".equals(method)) {   // a viewer watches
                if (path.startsWith("/chat/") || path.startsWith("/analyze/")) send(x, 403, "application/json", "{\"error\":\"you are watching; an owner can type\"}");
                else send(x, 403, "text/html; charset=utf-8", head("CodeZaiku") + "<main><header><b>Not yours to do</b></header><div class=\"home\"><p>You are signed in as a viewer: you can read every page and watch the chats, and an owner can type, answer and change the projects. <a href=\"/\">Back</a></p></div></main></body></html>");
                return;
            }
            if (isAnalyzePath && webAnalyze.handle(x, path, method)) return;
            if (path.equals("/people") || path.startsWith("/people/")) {   // the owner names people
                if (accounts == null || token == null) { send(x, 200, "text/html; charset=utf-8", head("People · CodeZaiku") + band(me, "/people") + side(null, me) + "<main><header><b>People</b></header><div class=\"home\"><p>This chat is on this machine only, with no token, so whoever reaches it is you. Start it with <code>--host 0.0.0.0</code> or <code>--token</code> to name other people.</p></div></main>" + script("shell") + "</body></html>"); return; }
                if (path.equals("/people/add") && "POST".equals(method)) {
                    try { accounts.put(form.getOrDefault("name", ""), form.getOrDefault("password", ""), form.getOrDefault("role", WebAccounts.VIEWER)); redirect(x, "/people"); }
                    catch (IllegalArgumentException e) { send(x, 400, "text/html; charset=utf-8", peoplePage(me, e.getMessage())); }
                    return;
                }
                if (path.equals("/people/remove") && "POST".equals(method)) { accounts.remove(form.getOrDefault("name", "")); redirect(x, "/people"); return; }
                send(x, 200, "text/html; charset=utf-8", peoplePage(me, null)); return;
            }
            if (path.equals("/notice/read") && "POST".equals(method)) {   // "I have read this": an owner's button (a viewer's post is refused above), from the chat's own page (OwnPage)
                Notice.readOnWeb(form.getOrDefault("key", ""));
                redirect(x, back(form.get("back")));
                return;
            }
            if (path.startsWith("/media/")) {
                handleMediaGet(x, method, path.substring("/media/".length()));
                return;
            }
            switch (path) {
                case "/health" -> send(x, 200, "application/json", "{\"ok\":true}");
                case "/favicon.ico" -> { x.sendResponseHeaders(204, -1); x.close(); }
                case "/" -> send(x, 200, "text/html; charset=utf-8", home(me));
                case "/projects" -> { ArrayNode a = M.createArrayNode(); for (Loop l : projects()) { ObjectNode o = a.addObject(); o.put("id", l.id); o.put("name", l.name()); o.put("state", l.state()); o.put("dot", dotClass(l.state())); } send(x, 200, "application/json", a.toString()); }
                case "/models" -> send(x, 200, "application/json", SavedModels.list(M).toString());
                case "/projects/remove" -> { remove(form.getOrDefault("project", "")); redirect(x, "/"); }
                case "/projects/add" -> { try { Loop l = add(Path.of(form.getOrDefault("path", "").strip()), true); redirect(x, "/chat?project=" + enc(l.id)); } catch (IllegalArgumentException e) { send(x, 400, "text/plain; charset=utf-8", e.getMessage()); } }
                case "/chat" -> { Loop l = loop(q.getOrDefault("project", "")); if (l == null) redirect(x, "/"); else send(x, 200, "text/html; charset=utf-8", chatPage(l, me)); }
                case "/chat/log" -> { Loop l = loops.get(q.getOrDefault("project", "")); if (l == null) { send(x, 404, "application/json", "{\"error\":\"no such project\"}"); break; } long since = 0; try { since = Long.parseLong(q.getOrDefault("since", "0")); } catch (NumberFormatException ignored) { } send(x, 200, "application/json", log(l, since)); }
                case "/chat/say" -> { Loop l = loop(form.getOrDefault("project", "")); if (l == null) { send(x, 404, "text/plain", "no such project"); break; } l.io.say(form.getOrDefault("say", ""), me.name()); send(x, 200, "application/json", "{\"ok\":true}"); }
                case "/chat/upload" -> handleMediaUpload(x, method);
                case "/chat/secret" -> {
                    if (!"POST".equals(method)) { send(x, 405, "application/json", "{\"error\":\"POST required\"}"); break; }
                    if (token != null) { send(x, 403, "application/json", "{\"error\":\"browser API key input is disabled on a network-bound web server; use `codezaiku model key <host> --file <path>`\"}"); break; }
                    Loop l = loops.get(form.getOrDefault("project", ""));
                    if (l == null) { send(x, 404, "application/json", "{\"error\":\"no such project\"}"); break; }
                    if (!l.io.deliverSecret(form.getOrDefault("secret", ""))) {
                        send(x, 409, "application/json", "{\"error\":\"no secret prompt is currently waiting\"}");
                        break;
                    }
                    send(x, 200, "application/json", "{\"ok\":true}");
                }
                case "/chat/restart" -> {   // a chat that ended (its model gone, an error) starts again on the same transcript
                    Loop l = loops.get(form.getOrDefault("project", ""));
                    if (l != null && !l.running()) { l.died = null; l.thread = null; loop(l.id); }
                    redirect(x, l == null ? "/" : "/chat?project=" + enc(l.id));
                }
                case "/chat/stop" -> { Loop l = loops.get(form.getOrDefault("project", "")); send(x, 200, "application/json", "{\"stopped\":" + (l != null && l.io.stop()) + "}"); }
                case "/chat/skills" -> {
                    Loop l = loops.get(q.getOrDefault("project", ""));
                    Path pRoot = l != null ? l.root : null;
                    ObjectNode res = M.createObjectNode();
                    res.put("active", l != null && l.repl != null && l.repl.activeSkill() != null ? l.repl.activeSkill() : "");
                    ArrayNode arr = res.putArray("skills");
                    for (Skill s : SkillRegistry.list(pRoot)) {
                        ObjectNode sn = arr.addObject();
                        sn.put("name", s.name()).put("description", s.description())
                                .put("mode", s.defaultMode()).put("source", s.source().name().toLowerCase(Locale.ROOT));
                    }
                    send(x, 200, "application/json", res.toString());
                }
                case "/chat/steps" -> {
                    Loop l = loops.get(q.getOrDefault("project", ""));
                    ObjectNode res = (l != null && l.repl != null)
                            ? l.repl.liveSteps().toJson(M)
                            : M.createObjectNode().put("done", 0).put("total", 0);
                    send(x, 200, "application/json", res.toString());
                }
                case "/chat/tasks" -> {
                    Loop l = loops.get(q.getOrDefault("project", ""));
                    ObjectNode res = M.createObjectNode();
                    ArrayNode arr = res.putArray("tasks");
                    if (l != null && l.repl != null && l.repl.tasks() != null) {
                        for (ChatTasks.Job j : l.repl.tasks().all()) {
                            arr.addObject()
                                    .put("id", j.id)
                                    .put("kind", j.kind.name().toLowerCase(Locale.ROOT))
                                    .put("state", j.state.name().toLowerCase(Locale.ROOT))
                                    .put("label", j.label)
                                    .put("elapsed", j.elapsedText())
                                    .put("exit", j.exit);
                        }
                    }
                    send(x, 200, "application/json", res.toString());
                }
                case "/chat/agents" -> {
                    Loop l = loops.get(q.getOrDefault("project", ""));
                    ObjectNode res = M.createObjectNode();
                    ArrayNode arr = res.putArray("agents");
                    if (l != null && l.repl != null) {
                        for (SubagentRunner.AgentRecord rec : l.repl.subagents().listRecords()) {
                            ObjectNode an = arr.addObject();
                            an.put("id", rec.id()).put("label", rec.label()).put("mode", rec.mode().id())
                                    .put("status", rec.status()).put("model", rec.model() == null ? "" : rec.model());
                            if (rec.skill() != null) an.put("skill", rec.skill());
                            if (rec.result() != null) {
                                an.put("ok", rec.result().ok()).put("turns", rec.result().turns())
                                        .put("costUsd", rec.result().costUsd())
                                        .put("summary", rec.result().summary());
                                if (rec.result().branch() != null) an.put("branch", rec.result().branch());
                                ArrayNode cf = an.putArray("changedFiles");
                                for (String f : rec.result().changedFiles()) cf.add(f);
                            }
                        }
                    }
                    send(x, 200, "application/json", res.toString());
                }
                case "/chat/agents/merge" -> {
                    if (!"POST".equals(method)) { send(x, 405, "application/json", "{\"error\":\"POST required\"}"); break; }
                    Loop l = loops.get(form.getOrDefault("project", ""));
                    if (l == null || l.repl == null) { send(x, 404, "application/json", "{\"error\":\"no such project\"}"); break; }
                    WorktreePool.MergeResult mr = l.repl.subagents().mergeAgent(l.root, form.getOrDefault("id", ""));
                    ObjectNode res = M.createObjectNode().put("ok", mr.ok()).put("fastForward", mr.fastForward()).put("message", mr.message());
                    send(x, mr.ok() ? 200 : 409, "application/json", res.toString());
                }
                case "/chat/agents/discard" -> {
                    if (!"POST".equals(method)) { send(x, 405, "application/json", "{\"error\":\"POST required\"}"); break; }
                    Loop l = loops.get(form.getOrDefault("project", ""));
                    if (l == null || l.repl == null) { send(x, 404, "application/json", "{\"error\":\"no such project\"}"); break; }
                    boolean ok = l.repl.subagents().discardAgent(l.root, form.getOrDefault("id", ""));
                    send(x, ok ? 200 : 404, "application/json", "{\"ok\":" + ok + "}");
                }
                case "/chat/switch" -> {   // to another project, carrying where the person was
                    Loop from = loops.get(form.getOrDefault("from", "")), to = loop(form.getOrDefault("to", ""));
                    if (to == null) { redirect(x, "/"); break; }
                    if (from != null && from != to) { String was = from.repl == null ? "" : from.repl.lastExchange(700); to.io.say("/carry " + ("Switched here from the project " + from.name() + " (" + from.root + ")" + (was.isBlank() ? ", where nothing had been said yet." : ", where the last exchange was: " + was.replace("\n", " ").strip()))); }
                    redirect(x, "/chat?project=" + enc(to.id));
                }
                default -> send(x, 404, "text/plain", "nothing here");
            }
        } catch (RuntimeException e) { send(x, 500, "text/plain; charset=utf-8", "codezaiku web: " + e); }
    }

    private String log(Loop l, long since) {
        WebIo.Snapshot s = l.io.snapshot(since);
        ObjectNode o = M.createObjectNode();
        ArrayNode a = o.putArray("entries"); for (WebIo.Entry e : s.entries()) { ObjectNode n = a.addObject(); n.put("seq", e.seq()); n.put("kind", e.kind()); n.put("text", e.text()); if (!e.who().isEmpty()) n.put("who", e.who()); }
        o.put("partial", s.partial()); o.put("thinking", s.thinking()); if (s.pending() != null) o.put("pending", s.pending()); o.put("status", s.status()); o.put("last", s.last()); o.put("state", l.state()); o.put("loop", Long.toString(l.started));
        ChatRepl r = l.repl;
        String curDrive = r != null ? r.currentDriveUrl() : driveUrl;
        String curModel = r != null ? r.currentModel() : model;
        String curModelName = r != null ? r.currentModelName()
                : (entry == null || entry.name() == null || entry.name().isBlank() ? model : entry.name());
        String curHost = DriveClient.hostOf(curDrive);
        if (curHost == null) curHost = curDrive == null ? "" : curDrive;
        o.put("model", curModel == null ? "" : curModel);
        o.put("modelName", curModelName == null ? "" : curModelName);
        o.put("host", curHost);
        o.put("hosted", SavedModels.hosted(curDrive));
        o.put("effort", r != null ? r.currentEffort() : "");
        o.put("showThinking", r != null && r.showThinking());
        o.put("webEnabled", r == null || r.webEnabled());
        o.put("modelsRevision", r != null ? r.modelsRevision() : 0);
        String secPrompt = l.io.pendingSecret();
        if (secPrompt != null) o.put("secretPrompt", secPrompt);
        o.put("mode", (r != null ? r.currentMode() : mode).toString());
        o.put("fullAccess", r != null ? r.isFullAccess() : (fullAccess && allowFullAccess));
        ArrayNode remotesArr = o.putArray("remotes");
        List<String> remotes = r != null ? r.attachedRemotes() : List.of();
        for (String rm : remotes) remotesArr.add(rm);
        String activeRemote = r != null ? r.activeRemote() : null;
        if (activeRemote != null) o.put("activeRemote", activeRemote); else o.putNull("activeRemote");
        long[] toks = r != null ? r.sessionTokens() : new long[]{0, 0};
        ObjectNode tokensNode = o.putObject("tokens");
        tokensNode.put("prompt", toks[0]);
        tokensNode.put("completion", toks[1]);
        ObjectNode ctxNode = o.putObject("context");
        ctxNode.put("used", r != null ? r.lastPromptTokens() : 0);
        ctxNode.put("window", r != null ? r.lastContextWindow() : 0);
        Ceiling b = r != null ? r.budget() : null;
        if (b != null) {
            ObjectNode bNode = o.putObject("budget");
            bNode.put("spent", b.spent());
            bNode.put("limit", b.amount());
        } else if (r == null && maxUsd > 0) {
            ObjectNode bNode = o.putObject("budget");
            bNode.put("spent", 0.0);
            bNode.put("limit", maxUsd);
        } else {
            o.putNull("budget");
        }
        o.put("streaming", r != null ? r.streamingEnabled() : true);
        if (r != null && r.activeSkill() != null) o.put("activeSkill", r.activeSkill()); else o.putNull("activeSkill");
        o.put("agentsCount", r != null ? r.subagents().listRecords().size() : 0);
        if (r != null && !r.liveSteps().isEmpty()) o.set("steps", r.liveSteps().toJson(M));
        return o.toString();
    }

    // ---------- pages ----------
    /** ResearchZosho's colours and type, so the two feel like one family; dark by default, light by the toggle, remembered by the browser. */
    static final String CSS = "<style>:root{--bg:#12161d;--ink:#f3ede1;--k:#9aa3b2;--accent:#e0654f;--line:#2a3140;--card:#1b2130;--me:#243049;--ask:#3a3420}"
            + ":root[data-theme=light]{--bg:#f7f3ea;--ink:#1e1b16;--k:#6b6459;--accent:#c3402f;--line:#e2dccd;--card:#fffdf7;--me:#e9eef9;--ask:#fff3c4}"
            + "*{box-sizing:border-box}html,body{height:100%}body{margin:0;background:var(--bg);color:var(--ink);font:16px/1.5 Georgia,'Noto Serif',serif;display:grid;grid-template-columns:15em 1fr;grid-template-rows:auto minmax(0,1fr);grid-template-areas:'band band' 'side main'}"
            + "a{color:var(--accent)}button{font:inherit;padding:.35em .8em;border:1px solid var(--line);border-radius:.4em;background:var(--card);color:var(--ink);cursor:pointer}button:hover{border-color:var(--k)}button:disabled{opacity:.5;cursor:default}"
            + "#side{grid-area:side;overflow:auto;border-right:1px solid var(--line);padding:1em .9em;background:var(--card)}#side .brand{font-weight:bold;font-size:1.15em;margin:0 0 1em}#side .brand a{color:var(--ink);text-decoration:none}"
            + ".nav-group{margin:0 0 1.1em}.nav-group b{display:block;font-size:.78em;color:var(--k);text-transform:uppercase;letter-spacing:.06em;margin:0 0 .3em}"
            + ".nav-group a,.nav-group .row{display:flex;align-items:center;gap:.5em;padding:.15em 0;color:var(--ink);text-decoration:none}.nav-group a:hover{text-decoration:underline}.nav-group a.here{font-weight:bold}"
            + ".dot{display:inline-block;width:.6em;height:.6em;border-radius:50%;background:var(--k);flex:none}.dot.ready{background:#5bb46a}.dot.working{background:#e0b14f}.dot.asking{background:var(--accent)}.dot.ended{background:#777}"
            + ".nav-group form{margin:0}.nav-group form.add input{width:100%;font:inherit;font-size:.9em;padding:.3em .5em;border:1px solid var(--line);border-radius:.4em;background:var(--bg);color:var(--ink)}"
            + ".nav-group .small{font-size:.85em;color:var(--k)}.nav-group button.lnk{border:0;background:none;padding:.15em 0;color:var(--ink);text-align:left;width:100%;display:flex;gap:.5em;align-items:center}.nav-group button.lnk:hover{text-decoration:underline}"
            + ".nav-group select{width:100%;font:inherit;font-size:.88em;padding:.25em .4em;border:1px solid var(--line);border-radius:.4em;background:var(--bg);color:var(--ink);margin:.25em 0}"
            + "main{grid-area:main;display:flex;flex-direction:column;min-height:0}main>header{display:flex;gap:.7em 1em;align-items:center;flex-wrap:wrap;padding:.7em 1.2em;border-bottom:1px solid var(--line);background:var(--card)}main>header b{font-size:1.1em}main>header .k{color:var(--k);font-size:.9em}"
            + ".badges{display:flex;gap:.4em;flex-wrap:wrap;align-items:center;margin-left:auto;font-size:.82em}"
            + ".badge{display:inline-flex;align-items:center;gap:.3em;padding:.12em .55em;border:1px solid var(--line);border-radius:1em;background:var(--bg);color:var(--k);font-family:ui-monospace,monospace}"
            + ".badge.warn{border-color:var(--accent);color:var(--accent);font-weight:bold}"
            + ".badge.remote{border-color:#5bb46a;color:var(--ink)}"
            + ".badge button.mini{border:0;background:none;color:inherit;padding:0 .15em;font:inherit;cursor:pointer;text-decoration:underline}"
            + "#log{flex:1;min-height:0;overflow:auto;padding:1em 1.2em;display:flex;flex-direction:column;gap:.5em}"
            + ".say{max-width:52em;padding:.55em .9em;border-radius:.7em;white-space:pre-wrap;word-break:break-word;border:1px solid var(--line);background:var(--card)}"
            + ".say.me{align-self:flex-end;background:var(--me);border-color:transparent}.say.me b,.say.chat b{display:block;font-size:.78em;color:var(--k);text-transform:uppercase;letter-spacing:.06em;margin-bottom:.2em;font-weight:normal}"
            + ".say.chat{align-self:flex-start;white-space:normal}.say.chat p{margin:.4em 0}.say.chat pre.diff{white-space:pre}.say.chat pre.diff .add{color:#5bb46a}.say.chat pre.diff .del{color:#e0654f}.say.chat pre.diff .hunk{color:var(--k)}"
            + ".say.chat table{border-collapse:collapse;margin:.4em 0;font-size:.95em}.say.chat td,.say.chat th{border:1px solid var(--line);padding:.2em .5em;text-align:left}.say.chat blockquote{margin:.4em 0;padding-left:.8em;border-left:3px solid var(--line);color:var(--k)}.say.chat hr{border:0;border-top:1px solid var(--line);margin:.6em 0}.say.chat ol{margin:.3em 0 .3em 1.4em;padding:0}.say.chat a{word-break:break-all}.say.chat p{margin:.4em 0}.say.chat code{font-family:ui-monospace,monospace;font-size:.9em;background:var(--bg);padding:0 .25em;border-radius:.25em}.say.chat pre{font-family:ui-monospace,monospace;font-size:.88em;background:var(--bg);padding:.6em .8em;border-radius:.4em;overflow:auto;margin:.4em 0}"
            + ".say.chat ul{margin:.3em 0 .3em 1.2em;padding:0}.say.chat h3{margin:.5em 0 .2em;font-size:1em}.say.chat .leads{color:var(--k);font-size:.85em}"
            + "details.steps{align-self:flex-start;max-width:52em;color:var(--k);font-size:.85em;font-family:ui-monospace,monospace;border-left:2px solid var(--line);padding-left:.8em}details.steps summary{cursor:pointer;font-family:Georgia,serif;color:var(--k)}details.steps div{white-space:pre-wrap;word-break:break-word}"
            + ".say.think{align-self:flex-start;color:var(--k);font-style:italic;font-size:.9em;border:0;background:transparent;padding:.2em .9em}.say.notify{align-self:flex-start;color:var(--k);font-size:.9em;border:0;background:transparent;padding:.2em .9em}.say.notify:before{content:'\\25C6  '}"
            + ".say.banner{align-self:stretch;max-width:none;color:var(--k);font-size:.85em;font-family:ui-monospace,monospace;border:0;background:transparent;padding:0 .9em}"
            + "#ask{margin:0 1.2em;background:var(--ask);border:1px solid var(--line);border-radius:.7em;padding:.8em 1em;white-space:pre-wrap;font-family:ui-monospace,monospace;font-size:.92em}#ask .b{margin-top:.6em;font-family:Georgia,serif}#ask .b button{margin:.15em .3em .15em 0}"
            + "#status{color:var(--k);font-size:.85em;padding:.2em 1.2em;min-height:1.6em}#news{position:absolute;left:50%;transform:translateX(-50%);bottom:7.5em;background:var(--accent);color:#fff;border:0;border-radius:1em;padding:.3em 1em;box-shadow:0 2px 8px rgba(0,0,0,.3)}main{position:relative}"
            + "#composer{border-top:1px solid var(--line);background:var(--card);padding:.7em 1.2em;display:flex;gap:.6em;align-items:flex-end}#composer textarea{flex:1;font:inherit;padding:.5em .7em;border:1px solid var(--line);border-radius:.5em;background:var(--bg);color:var(--ink);resize:none;min-height:2.6em;max-height:12em}"
            + ".home{padding:1.2em;overflow:auto}.home table{border-collapse:collapse;width:100%;max-width:60em}.home td,.home th{text-align:left;padding:.45em .6em;border-bottom:1px solid var(--line);vertical-align:top}.k{color:var(--k)}.note{color:var(--k);font-size:.9em}.home h2{font-weight:normal;margin:.2em 0 .6em}"
            + ".say{max-width:min(52em,100%)}main{min-width:0}#side #more{display:none}"
            // the one line for the person (Notice): a row of its own above the menu and the page, which is no row at all when there is no line
            + "#notice{grid-area:band;display:flex;flex-wrap:wrap;align-items:center;gap:.4em 1em;padding:.5em 1.2em;background:var(--ask);color:var(--ink);border-bottom:1px solid var(--line);font-size:.92em}"
            + "#notice span{flex:1 1 20em;min-width:0;overflow-wrap:anywhere}#notice form{margin:0}#notice button{padding:.2em .8em;font-size:.95em}"
            + "@media(max-width:860px){body{grid-template-columns:1fr;grid-template-rows:auto auto minmax(0,1fr);grid-template-areas:'band' 'side' 'main'}#notice{padding:.4em .7em;font-size:.85em;gap:.3em .8em}#side{border-right:0;border-bottom:1px solid var(--line);padding:.5em .8em;max-height:50vh;display:flex;flex-wrap:wrap;gap:.2em .8em;align-items:center}"
            + "#side .brand{margin:0;font-size:1em}#side #more{display:inline-block;margin-left:auto;padding:.2em .6em}#side .nav-group.projects{flex:1 1 100%;margin:0;display:flex;gap:.9em;overflow-x:auto;white-space:nowrap;padding:.2em 0}#side .nav-group.projects b,#side .nav-group.projects form{display:none}"
            + "#side .more{display:none;flex:1 1 100%}#side.open .more{display:block}#side .more .nav-group{display:inline-block;vertical-align:top;margin:0 1.2em .4em 0}"
            + "main{height:auto;min-height:0}#composer{padding:.5em .7em}#composer button{padding:.35em .6em}#log{padding:.7em .7em}#ask{margin:0 .7em}}</style>";

    /** The theme the browser remembers, as ResearchZosho does it, before the page paints. */
    static final String THEME_JS = "(function(){try{var t=localStorage.getItem('cz.theme');if(t==='light')document.documentElement.setAttribute('data-theme','light')}catch(e){}})();";

    static String dotClass(String state) { return state.startsWith("asking") ? "asking" : state.startsWith("working") ? "working" : state.startsWith("ready") ? "ready" : state.startsWith("ended") ? "ended" : ""; }

    /** The side menu: the projects with their state, each a link; the chat's own controls; the switch that carries the place. */
    String side(Loop here) throws IOException { return side(here, new WebAccounts.Person("you", WebAccounts.OWNER)); }

    String side(Loop here, WebAccounts.Person me) throws IOException {
        StringBuilder b = new StringBuilder("<nav id=\"side\"><p class=\"brand\"><a href=\"/\">CodeZaiku</a></p>");
        b.append("<button type=\"button\" id=\"more\" title=\"the rest of the menu\">menu</button><div class=\"nav-group projects\"><b>Projects</b>");
        for (Loop l : projects()) b.append("<a href=\"/chat?project=").append(enc(l.id)).append("\"").append(l == here ? " class=\"here\"" : "").append(" title=\"").append(esc(l.root.toString())).append("\"><span class=\"dot ").append(dotClass(l.state())).append("\" data-project=\"").append(esc(l.id)).append("\"></span><span>").append(esc(l.name())).append("</span></a>");
        if (me.owner()) b.append("<form method=\"post\" action=\"/projects/add\" class=\"add\"><input name=\"path\" placeholder=\"add a project by its folder\" required></form>");
        b.append("</div><div class=\"more\">");
        if (me.owner()) b.append("<div class=\"nav-group\"><b>Add a project</b><form method=\"post\" action=\"/projects/add\" class=\"add\"><input name=\"path\" placeholder=\"by its folder\" required></form></div>");
        if (here != null && me.owner()) {
            b.append("<div class=\"nav-group\"><b>This chat</b>");
            b.append("<div class=\"row small\">mode: <span id=\"mode\">\u2026</span></div>");
            for (String[] m : new String[][]{{"ask", "ask before each change"}, {"auto-edit", "edit without asking, ask to run"}, {"yolo", "never ask"}}) b.append("<button class=\"lnk\" data-say=\"/mode ").append(m[0]).append("\" title=\"").append(m[1]).append("\"><span class=\"dot\"></span>").append(m[0]).append("</button>");
            b.append("<button class=\"lnk\" data-say=\"/undo\" title=\"take the last message back, with its changes\"><span class=\"dot\"></span>undo the last message</button>");
            b.append("<button class=\"lnk\" data-say=\"/status\" title=\"show model, mode, context, budget and attached remotes\"><span class=\"dot\"></span>status</button>");
            b.append("<button class=\"lnk\" data-say=\"/compact\" title=\"summarize older turns to free context\"><span class=\"dot\"></span>compact context</button>");
            b.append("<button class=\"lnk\" data-say=\"/budget\" title=\"show session spend budget\"><span class=\"dot\"></span>budget</button>");
            b.append("<button class=\"lnk\" data-say=\"/thinking on\" title=\"show model reasoning as it streams\"><span class=\"dot\"></span>show thinking</button>");
            b.append("<button class=\"lnk\" data-say=\"/web\" title=\"show chat web search status\"><span class=\"dot\"></span>web search</button>");
            b.append("<button class=\"lnk\" data-say=\"/remote\" title=\"show attached remote hosts\"><span class=\"dot\"></span>remote hosts</button>");
            b.append("<button class=\"lnk\" data-say=\"/sessions\" title=\"earlier conversations in this project\"><span class=\"dot\"></span>earlier sessions</button>");
            b.append("<button class=\"lnk\" data-say=\"/model\" title=\"which model answers\"><span class=\"dot\"></span>the model</button>");
            b.append("<select id=\"model-pick\" title=\"switch saved model\"><option value=\"\">switch model\u2026</option></select>");
            b.append("<button class=\"lnk\" data-say=\"/help\"><span class=\"dot\"></span>everything else</button></div>");
            List<Loop> others = new ArrayList<>(); for (Loop o : projects()) if (o != here) others.add(o);
            if (!others.isEmpty()) {
                b.append("<div class=\"nav-group\"><b>Switch, carrying your place</b>");
                for (Loop o : others) b.append("<form method=\"post\" action=\"/chat/switch\"><input type=\"hidden\" name=\"from\" value=\"").append(esc(here.id)).append("\"><input type=\"hidden\" name=\"to\" value=\"").append(esc(o.id)).append("\"><button class=\"lnk\" title=\"go to ").append(esc(o.name())).append(", and tell it where you were here\"><span class=\"dot ").append(dotClass(o.state())).append("\"></span>").append(esc(o.name())).append("</button></form>");
                b.append("</div>");
            }
        }
        b.append("<div class=\"nav-group\"><b>Explore</b><a href=\"/analyze")
         .append(here != null ? "?project=" + enc(here.root.toString()) : "")
         .append("\" title=\"visual Product Map, hotspots, and Focus Lenses\"><span class=\"dot\"></span>Map / Analysis</a></div>");
        b.append("<div class=\"nav-group\"><b>Look</b><button class=\"lnk\" id=\"theme\"><span class=\"dot\"></span><span id=\"theme-label\">light</span></button></div>");
        if (token != null) {
            b.append("<div class=\"nav-group\"><b>You</b><div class=\"row small\">").append(esc(me.name())).append(" · ").append(esc(me.role())).append("</div>");
            if (me.owner() && accounts != null) b.append("<a href=\"/people\"><span class=\"dot\"></span>people</a>");
            b.append("<form method=\"post\" action=\"/logout\"><button class=\"lnk\"><span class=\"dot\"></span>sign out</button></form></div>");
        }
        return b.append("</div></nav>").toString();
    }

    /**
     * The one line for the person (Notice), at the top of every page of the one who keeps this app, with its button: a message from the
     * project, a newer version this install does not take by itself, what an automatic update did, a version installed beside this one.
     * "" for a viewer, who can act on none of it, and when there is nothing. {@code here} is the page, which the button leads back to.
     */
    static String band(WebAccounts.Person me, String here) {
        if (me == null || !me.owner()) return "";
        Notice.Line l = Notice.forWeb();
        if (l == null) return "";
        return "<div id=\"notice\" role=\"status\"><span>" + linked(l.text()) + "</span><form method=\"post\" action=\"/notice/read\">"
                + "<input type=\"hidden\" name=\"key\" value=\"" + esc(l.key()) + "\"><input type=\"hidden\" name=\"back\" value=\"" + esc(here) + "\">"
                + "<button>I have read this</button></form></div>";
    }

    /** The line's words escaped, a command in backticks shown as code, and a link to the project's own site (the only one a message may carry) made a link. */
    static String linked(String text) {
        String e = esc(text).replaceAll("`([^`<>]+)`", "<code>$1</code>");
        int at = e.indexOf(Notice.LINK_BEGINS);
        if (at < 0) return e;
        int end = e.indexOf(' ', at);
        if (end < 0) end = e.length();
        String url = e.substring(at, end);
        return e.substring(0, at) + "<a href=\"" + url + "\" rel=\"noopener noreferrer\" target=\"_blank\">" + url + "</a>" + e.substring(end);
    }

    /** Where the button leads back to: a page of this app, by its path; anything else (another site, a scheme) is the start page. */
    static String back(String to) {
        return to != null && to.startsWith("/") && !to.startsWith("//") && !to.startsWith("/\\") && to.chars().allMatch(c -> c > 0x20 && c < 0x7f) ? to : "/";
    }

    static String head(String title) { return "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>" + esc(title) + "</title>" + script("theme") + CSS + "</head><body>"; }

    String home() throws IOException { return home(new WebAccounts.Person("you", WebAccounts.OWNER)); }

    String home(WebAccounts.Person me) throws IOException {
        StringBuilder b = new StringBuilder(head("CodeZaiku")).append(band(me, "/")).append(side(null, me));
        b.append("<main><header><b>Your projects</b><span class=\"k\">each with its own conversation, kept while this server runs</span></header><div class=\"home\">");
        List<Loop> all = projects();
        if (all.isEmpty()) b.append("<p>No project yet. Add one by its folder, in the menu.</p>");
        else {
            b.append("<table><tr><th>Project</th><th>Folder</th><th>State</th><th>Where it got to</th><th></th></tr>");
            for (Loop l : all) {
                String was = l.repl == null ? "" : l.repl.lastExchange(240);
                b.append("<tr><td><a href=\"/chat?project=").append(enc(l.id)).append("\">").append(esc(l.name())).append("</a></td><td class=\"k\">").append(esc(l.root.toString())).append("</td><td><span class=\"dot ").append(dotClass(l.state())).append("\"></span> ").append(esc(l.state())).append("</td><td class=\"note\">").append(esc(was.replace("\n", " "))).append("</td>")
                 .append(me.owner() ? "<td><form method=\"post\" action=\"/projects/remove\" data-confirm=\"Take " + esc(l.name()) + " off the list? Its conversations stay on disk.\"><input type=\"hidden\" name=\"project\" value=\"" + esc(l.id) + "\"><button class=\"lnk\" title=\"take it off the list; its conversations stay on disk\">remove</button></form></td></tr>" : "<td></td></tr>");
            }
            b.append("</table>");
            if (!skipped.isEmpty()) { b.append("<p class=\"note\">Left off the list, their folders being gone: "); for (String g : skipped) b.append(esc(g)).append(" "); b.append("</p>"); }
        }
        b.append("<p class=\"note\">Open a project to talk to its chat. It is the same chat as the terminal's: it asks before it writes or runs anything, and you answer on the page.").append(token == null ? " Listening on this machine only; no sign-in." : " Signed in with the token; it is kept by this browser for a month.").append("</p>");
        return b.append("</div></main>").append(script("shell")).append("</body></html>").toString();
    }

    String chatPage(Loop l) throws IOException { return chatPage(l, new WebAccounts.Person("you", WebAccounts.OWNER)); }

    String chatPage(Loop l, WebAccounts.Person me) throws IOException {
        StringBuilder b = new StringBuilder(head(l.name() + " · CodeZaiku")).append(band(me, "/chat?project=" + enc(l.id))).append(side(l, me));
        b.append("<main><header><b>").append(esc(l.name())).append("</b><span class=\"k\">").append(esc(l.root.toString())).append("</span><span class=\"k\" id=\"state\"></span>");
        b.append("<span class=\"badges\">");
        b.append("<span class=\"badge\" id=\"badge-model\" title=\"active model\"></span>");
        b.append("<span class=\"badge\" id=\"badge-mode\" title=\"permission mode\"></span>");
        b.append("<span class=\"badge\" id=\"badge-ctx\" title=\"context window usage\" hidden></span>");
        b.append("<span class=\"badge\" id=\"badge-budget\" title=\"session spend limit\" hidden></span>");
        b.append("<span class=\"badge warn\" id=\"badge-full-access\" title=\"OS sandbox disabled for this session\" hidden>FULL ACCESS");
        if (me.owner()) b.append(" <button type=\"button\" class=\"mini\" data-say=\"/full-access off\" title=\"restore OS sandbox\">off</button>");
        b.append("</span>");
        b.append("<span class=\"badge remote\" id=\"badge-remotes\" title=\"attached remote hosts\" hidden><span id=\"badge-remotes-text\"></span>");
        if (me.owner()) b.append(" <button type=\"button\" class=\"mini\" data-say=\"/remote off\" title=\"detach all remote hosts\">off</button>");
        b.append("</span></span></header>");
        b.append("<div id=\"steps-bar\" hidden></div>");
        b.append("<div id=\"log\" data-project=\"").append(esc(l.id)).append("\" data-who=\"").append(esc(me.name())).append("\" data-own=\"").append(esc(String.join(" ", Fetch.ownServiceHosts()))).append("\"></div><button type=\"button\" id=\"news\" hidden>new messages \u2193</button><div id=\"ask\" hidden></div><div id=\"status\"></div>");
        if (me.owner()) b.append("<form id=\"composer\"><input type=\"file\" id=\"img-input\" accept=\"image/png,image/jpeg,image/webp,image/gif\" hidden><button type=\"button\" id=\"img-btn\" title=\"attach a screenshot or mockup image\">+ Image</button><textarea name=\"say\" rows=\"1\" placeholder=\"Say something. Enter sends, Shift+Enter is a new line; @path attaches a file; paste or drop an image\" autofocus></textarea><button>Send</button><button type=\"button\" id=\"stop\" title=\"stop the running turn, as ctrl-C does\">Stop</button></form>");
        else b.append("<form id=\"composer\" data-viewer=\"1\"><textarea name=\"say\" rows=\"1\" disabled placeholder=\"You are watching this chat; an owner can type and answer.\"></textarea><button disabled>Send</button><button type=\"button\" id=\"stop\" disabled>Stop</button></form>");
        b.append("</main>").append(script("shell")).append(script("chat")).append("</body></html>");
        return b.toString();
    }

    String peoplePage(WebAccounts.Person me, String said) throws IOException {
        StringBuilder b = new StringBuilder(head("People · CodeZaiku")).append(band(me, "/people")).append(side(null, me));
        b.append("<main><header><b>People</b><span class=\"k\">who may use this chat, and as what</span></header><div class=\"home\">");
        if (said != null) b.append("<p><b>").append(esc(said)).append("</b></p>");
        b.append("<table><tr><th>Name</th><th>Role</th><th></th></tr>");
        for (WebAccounts.Person p : accounts.people()) b.append("<tr><td>").append(esc(p.name())).append("</td><td>").append(esc(p.role())).append("</td><td><form method=\"post\" action=\"/people/remove\" data-confirm=\"Remove ").append(esc(p.name())).append("?\"><input type=\"hidden\" name=\"name\" value=\"").append(esc(p.name())).append("\"><button class=\"lnk\">remove</button></form></td></tr>");
        b.append("</table>");
        String in = "style=\"font:inherit;padding:.4em .6em;border:1px solid var(--line);border-radius:.5em;background:var(--bg);color:var(--ink)\"";
        b.append("<h2>Add a person</h2><form method=\"post\" action=\"/people/add\" style=\"display:flex;gap:.6em;flex-wrap:wrap;align-items:center;max-width:50em\"><input name=\"name\" placeholder=\"name\" required ").append(in).append("><input name=\"password\" type=\"password\" placeholder=\"password, eight or more\" required ").append(in).append("><select name=\"role\" ").append(in).append("><option value=\"viewer\">viewer: reads and watches</option><option value=\"owner\">owner: types, answers, changes projects</option></select><button>Add</button></form>");
        b.append("<p class=\"note\">A viewer sees every page and every chat as it runs, and can type nothing. An owner can do all you can. The token the server printed stays the owner's master key. Passwords are kept salted and hashed in the web folder; a sign-in lasts a month in that browser.</p>");
        return b.append("</div></main>").append(script("shell")).append("</body></html>").toString();
    }

    /** The menu's own script: the theme toggle, the buttons that send a line, the dots refreshed from the server. */
    static final String SHELL_JS = "(function(){var t=document.getElementById('theme'),lb=document.getElementById('theme-label');function paint(){var light=document.documentElement.getAttribute('data-theme')==='light';if(lb)lb.textContent=light?'dark':'light'}paint();"
            + "if(t)t.addEventListener('click',function(){var light=document.documentElement.getAttribute('data-theme')==='light';if(light)document.documentElement.removeAttribute('data-theme');else document.documentElement.setAttribute('data-theme','light');try{localStorage.setItem('cz.theme',light?'dark':'light')}catch(e){}paint()});"
            + "var mb=document.getElementById('more');if(mb)mb.addEventListener('click',function(){document.getElementById('side').classList.toggle('open')});"
            + "function dots(){fetch('/projects').then(function(r){return r.json()}).then(function(ps){ps.forEach(function(p){var d=document.querySelector('.dot[data-project=\"'+p.id+'\"]');if(d)d.className='dot '+p.dot})}).catch(function(){})}setInterval(dots,5000);"
            // a form that asks first says what it asks in data-confirm: the page holds no handler of its own
            + "document.addEventListener('submit',function(ev){var f=ev.target,m=f&&f.getAttribute&&f.getAttribute('data-confirm');if(m&&!confirm(m))ev.preventDefault()},true);"
            + "})();";

    /** The chat page's script: poll the transcript, place each line by its kind, show a question with its buttons, send what is typed. */
    static final String JS = "(function(){var log=document.getElementById('log'),ask=document.getElementById('ask'),st=document.getElementById('status'),state=document.getElementById('state'),stepsBar=document.getElementById('steps-bar'),form=document.getElementById('composer'),inp=form.querySelector('textarea'),proj=log.dataset.project,last=0,shownPrompt=null,shownSecret=null,modelsRev=-1,thinkEl=null,streamEl=null,bubble=null,steps=null,started=false,modeEl=document.getElementById('mode'),bModel=document.getElementById('badge-model'),bMode=document.getElementById('badge-mode'),bCtx=document.getElementById('badge-ctx'),bBudget=document.getElementById('badge-budget'),bFull=document.getElementById('badge-full-access'),bRem=document.getElementById('badge-remotes'),bRemTxt=document.getElementById('badge-remotes-text'),mpick=document.getElementById('model-pick'),dkey='cz.draft.'+proj,news=document.getElementById('news'),loopId=null,wantBottom=true;"
            + "window.addEventListener('error',function(ev){st.textContent='the page hit an error: '+(ev.message||ev.type)+' — reload, and tell the developer';st.style.color='var(--accent)'});"
            + "news.addEventListener('click',function(){wantBottom=true;bottom();news.hidden=true});log.addEventListener('scroll',function(){if(atBottom())news.hidden=true});"
            + "function esc(s){return s.replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/\"/g,'&quot;').replace(/'/g,'&#39;')}"
            + "function dedent(s){var ls=s.split('\\n'),m=null;ls.forEach(function(l){if(!l.trim())return;var n=l.match(/^ */)[0].length;if(m===null||n<m)m=n});return m?ls.map(function(l){return l.slice(m)}).join('\\n'):s}"
            // a reply is the model's: every mark of it is escaped, quotes too (a quote in a link's address ended the attribute and began another);
            // a picture of the web is a link to it, never loaded; a link shows the host it leads to unless its words show it; one that leads back
            // to this machine, to the chat's own name or to a machine of the settings (data-own) stays the words it was written as (ResearchZosho 0.8.1)
            + "var own=(log.dataset.own||'').toLowerCase().split(/\\s+/).filter(Boolean),here=location.host.toLowerCase();function bare(a){return a.replace(/:\\d{1,5}$/,'')}"
            + "function hostOf(u){var m=/^https?:\\/\\/([^\\/?#\\s]*)/i.exec(u.replace(/&amp;/g,'&'));if(!m)return '';var a=m[1].toLowerCase(),at=a.lastIndexOf('@');return at>=0?a.slice(at+1):a}"
            + "function thisMachine(a){var h=bare(a).replace(/\\.+$/,'');if(!h||a===here||h===bare(here))return true;if(h.charAt(0)==='['||h.indexOf(':')>=0)return true;if(h==='localhost'||/\\.localhost$/.test(h)||h==='0.0.0.0'||/^127\\./.test(h)||/^0x/.test(h))return true;if(/^[0-9.]+$/.test(h)&&(!/^(\\d{1,3}\\.){3}\\d{1,3}$/.test(h)||h.split('.').some(function(p){return +p>255||/^0\\d/.test(p)})))return true;return own.indexOf(h)>=0}"
            + "function leadsTo(words,a){var h=bare(a);if(!h)return '';var q=h.replace(/[.*+?^${}()|[\\]\\\\]/g,'\\\\$&');return new RegExp('(^|[^a-z0-9.@-])'+q+'(?![a-z0-9-]|\\\\.[a-z0-9])').test(words.toLowerCase())?'':' <span class=\"leads\">('+h+')</span>'}"
            + "function link(words,u){var a=hostOf(u);if(!a||thisMachine(a))return null;return '<a href=\"'+u+'\" target=\"_blank\" rel=\"noopener noreferrer\">'+words+'</a>'+leadsTo(words,a)}function trimmed(u){for(;;){var n=u.replace(/(&quot;|&#39;|&gt;|[.,;:!?])$/,'');if(n===u)return u;u=n}}"
            + "function inline(h){h=h.replace(/`([^`\\n]+)`/g,function(m,c){return '<code>'+c+'</code>'});h=h.replace(/\\*\\*([^*\\n]+)\\*\\*/g,'<b>$1</b>').replace(/(^|[^*\\w])\\*([^*\\n]+)\\*(?!\\w)/g,'$1<i>$2</i>');"
            + "h=h.replace(/!\\[([^\\]\\n]*)\\]\\((https?:[^)\\s]+)\\)/g,function(m,alt,u){return '['+(alt||u)+']('+u+')'});h=h.replace(/\\[([^\\]\\n]+)\\]\\((https?:[^)\\s]+)\\)/g,function(m,w,u){return link(w,u)||m});"
            + "h=h.replace(/(^|[\\s(])(https?:\\/\\/[^\\s<)]+)/g,function(m,p,u){var t=trimmed(u),l=link(t,t);return l?p+l+u.slice(t.length):m});return h}"
            + "function isDiff(l){return /^(\\+\\+\\+ |--- |@@ |[+-](?![+-\\s])|diff --git|index [0-9a-f]+\\.\\.)/.test(l)}function inDiff(l){return /^([+-]|@@ |diff --git|index [0-9a-f]+\\.\\.| )/.test(l)}"
            + "function md(src){var s=dedent(src),lines=s.split('\\n'),out=[],i=0;"
            + "function para(buf){if(buf.length)out.push('<p>'+inline(esc(buf.join(' ')))+'</p>');return[]}var buf=[];"
            + "while(i<lines.length){var l=lines[i];"
            + "if(/^```/.test(l)){buf=para(buf);var code=[];i++;while(i<lines.length&&!/^```/.test(lines[i])){code.push(lines[i]);i++}i++;out.push('<pre>'+esc(code.join('\\n'))+'</pre>');continue}"
            + "if(isDiff(l)){buf=para(buf);var d=[];while(i<lines.length&&(inDiff(lines[i])||!lines[i].trim()&&i+1<lines.length&&inDiff(lines[i+1]))){var x=lines[i],c=/^\\+/.test(x)?'add':/^-/.test(x)?'del':/^@@/.test(x)?'hunk':'';d.push(c?'<span class=\"'+c+'\">'+esc(x)+'</span>':esc(x));i++}out.push('<pre class=\"diff\">'+d.join('\\n')+'</pre>');continue}"
            + "var h=l.match(/^(#{1,3}) (.+)$/);if(h){buf=para(buf);out.push('<h3>'+inline(esc(h[2]))+'</h3>');i++;continue}"
            + "if(/^(-{3,}|\\*{3,}|_{3,})\\s*$/.test(l)){buf=para(buf);out.push('<hr>');i++;continue}"
            + "if(/^>/.test(l)){buf=para(buf);var q=[];while(i<lines.length&&/^>/.test(lines[i])){q.push(lines[i].replace(/^>\\s?/,''));i++}out.push('<blockquote>'+inline(esc(q.join(' ')))+'</blockquote>');continue}"
            + "if(/^\\|.*\\|\\s*$/.test(l)&&i+1<lines.length&&/^\\|?\\s*:?-{2,}/.test(lines[i+1])){buf=para(buf);var rows=[];while(i<lines.length&&/^\\|.*\\|\\s*$/.test(lines[i])){rows.push(lines[i]);i++}var t='<table>';rows.forEach(function(r,ri){if(ri===1)return;var cells=r.replace(/^\\||\\|$/g,'').split('|');t+='<tr>'+cells.map(function(c){return(ri===0?'<th>':'<td>')+inline(esc(c.trim()))+(ri===0?'</th>':'</td>')}).join('')+'</tr>'});out.push(t+'</table>');continue}"
            + "var li=l.match(/^(\\s*)([-*\\u2022]|\\d+[.)])\\s+(.+)$/);if(li){buf=para(buf);var ordered=/\\d/.test(li[2]),items=[];while(i<lines.length){var m2=lines[i].match(/^(\\s*)([-*\\u2022]|\\d+[.)])\\s+(.+)$/);if(m2&&/\\d/.test(m2[2])===ordered){items.push(m2[3]);i++}else if(/^\\s{2,}\\S/.test(lines[i])&&items.length){items[items.length-1]+=' '+lines[i].trim();i++}else break}out.push((ordered?'<ol>':'<ul>')+items.map(function(it){return '<li>'+inline(esc(it))+'</li>'}).join('')+(ordered?'</ol>':'</ul>'));continue}"
            + "if(/^ {4,}\\S/.test(l)){buf=para(buf);var ind=[];while(i<lines.length&&(/^ {4,}\\S/.test(lines[i])||!lines[i].trim()&&i+1<lines.length&&/^ {4,}\\S/.test(lines[i+1]))){ind.push(lines[i].slice(4));i++}out.push('<pre>'+esc(ind.join('\\n'))+'</pre>');continue}"
            + "if(!l.trim()){buf=para(buf);i++;continue}"
            + "buf.push(l.trim());i++}para(buf);return out.join('')}window.czmd=md;"
            + "function isStep(t){return /^\\s*(\\|\\s*\\u00b7|\\u21b3|\\u2192 \\d+ lines|\\u00b7 |planning\\u2026|done \\u00b7|\\[thinking\\])/.test(t)||/^\\s{2,}(\\u2192|\\| )/.test(t)}"
            + "function atBottom(){return log.scrollHeight-log.scrollTop-log.clientHeight<80}function bottom(){log.scrollTop=log.scrollHeight}"
            + "function el(cls,html){var d=document.createElement('div');d.className='say '+cls;d.innerHTML=html;log.appendChild(d);return d}"
            + "function closeBubble(){bubble=null;steps=null}"
            + "var lib=null,libOn=false,memo=null,memoOn=false;function isBanner(t){return /^(codezaiku chat \\u2014 |drive |\\/help for commands)/.test(t)}function isNews(t){return /^\\s*\\u25C6 research /.test(t)}"
            + "function out(text){if(isBanner(text)){var bn=log.querySelector('.say.banner');if(!bn)bn=el('banner','');bn.textContent+=(bn.textContent?'\\n':'')+text;return}"
            + "if(isNews(text)||(libOn&&/^\\s{4}\\S/.test(text))){if(!lib){lib=document.createElement('details');lib.className='steps news';lib.innerHTML='<summary></summary><div></div>';log.appendChild(lib);lib.n=0}if(isNews(text))lib.n++;lib.querySelector('summary').textContent=lib.n+' notice'+(lib.n>1?'s':'')+' from the library (research that landed; /research read marks it read)';var nd=lib.querySelector('div');nd.textContent+=(nd.textContent?'\\n':'')+text.trim();libOn=true;return}libOn=false;"
            + "if(/^\\s*resumed /.test(text)){closeBubble();el('notify','').textContent=text.trim();return}"
            + "if(/^\\s*\\[session so far/.test(text)||(memoOn&&/^\\s+\\S/.test(text))){if(!memo){memo=document.createElement('details');memo.className='steps memo';memo.innerHTML='<summary>what the chat remembers of it</summary><div></div>';log.appendChild(memo)}var md2=memo.querySelector('div');md2.textContent+=(md2.textContent?'\\n':'')+text.trim();memoOn=true;return}memoOn=false;"
            + "if(isStep(text)){if(!steps){steps=document.createElement('details');steps.className='steps';steps.innerHTML='<summary></summary><div></div>';log.appendChild(steps);steps.n=0}steps.n++;steps.querySelector('summary').textContent=steps.n+' step'+(steps.n>1?'s':'')+' (what it looked at and ran)';var dv=steps.querySelector('div');dv.textContent+=(dv.textContent?'\\n':'')+text.trim();bubble=null;return}"
            + "if(!text.trim())return;if(!bubble){lib=null;memo=null;bubble=el('chat','<b>CodeZaiku</b><div></div>');bubble.raw=''}bubble.raw+=(bubble.raw?'\\n':'')+text;bubble.querySelector('div').innerHTML=md(bubble.raw)}"
            + "var meName=log.dataset.who||'you';function add(e){if(e.kind==='me'){closeBubble();lib=null;libOn=false;memoOn=false;if(/^\\/carry /.test(e.text)){el('notify','').textContent='carried here: '+e.text.replace(/^\\/carry /,'');return}if(e.text==='/resume'){el('notify','').textContent='continuing the earlier conversation';return}var label=(e.who&&e.who!==meName)?e.who:'You';el('me','<b>'+esc(label)+'</b>'+esc(e.text))}else if(e.kind==='out')out(e.text);else if(e.kind==='think'){closeBubble();el('think','').textContent=e.text}else if(e.kind==='notify'){closeBubble();el('notify','').textContent=e.text}else if(e.kind==='media'){closeBubble();var ix=e.text.indexOf('|'),tok=ix>=0?e.text.slice(0,ix):e.text,lbl=ix>=0?e.text.slice(ix+1):'image';if(!/^m-[0-9a-f]{24}$/.test(tok))return;var d=el('media','');var cap=document.createElement('div');cap.style.cssText='font-size:.82em;opacity:.8;margin-bottom:.25em';cap.textContent=lbl;var a=document.createElement('a');a.href='/media/'+tok;a.target='_blank';a.rel='noopener noreferrer';var img=document.createElement('img');img.src='/media/'+tok;img.alt=lbl;img.style.cssText='max-width:100%;max-height:280px;border-radius:.45em;border:1px solid var(--line);display:block';a.appendChild(img);d.appendChild(cap);d.appendChild(a)}}"
            + "function buttons(p){var out=[],seen={};var m,re=/\\[([a-zA-Z])\\]([a-zA-Z]*)/g;while((m=re.exec(p))){var k=m[1].toLowerCase();if(!seen[k]){seen[k]=1;out.push([k,m[1]+m[2]])}}"
            + "if(/\\[[yY]\\/[nN]\\]/.test(p)){if(!seen['y']){seen['y']=1;out.push(['y','yes'])}if(!seen['n']){seen['n']=1;out.push(['n','no'])}}"
            + "if(/\\ball=stop asking\\b/.test(p)&&!seen['all']){seen['all']=1;out.push(['all','all: stop asking'])}"
            + "var words=['go','skip','stop'];for(var i=0;i<words.length;i++){var w=words[i];if(w==='stop'&&seen['s'])continue;if(new RegExp('(^|[\\\\s/])'+w+'(\\\\b)').test(p)&&!seen[w]){seen[w]=1;out.push([w,w])}}return out}"
            + "function idle(p){return p.indexOf('[')<0&&p.indexOf(' / ')<0&&/ > ?$/.test(p)}"
            + "function sendSecret(val){var fd=new URLSearchParams();fd.append('project',proj);fd.append('secret',val||'');fetch('/chat/secret',{method:'POST',body:fd,headers:{'Content-Type':'application/x-www-form-urlencoded'}}).catch(function(){said('could not save key; try `codezaiku model key` in a terminal')})}"
            + "function showSecret(sp){if(sp===shownSecret)return;shownSecret=sp;shownPrompt=null;ask.hidden=false;ask.innerHTML='';var t=document.createElement('div');t.textContent=sp.trim();ask.appendChild(t);var row=document.createElement('div');row.className='b';var pw=document.createElement('input');pw.type='password';pw.autocomplete='off';pw.placeholder='API key (stored locally, mode 600)';pw.style.cssText='font:inherit;padding:.3em .6em;border:1px solid var(--line);border-radius:.4em;background:var(--bg);color:var(--ink);width:22em;margin-right:.4em';var ok=document.createElement('button');ok.type='button';ok.textContent='Save key';var sk=document.createElement('button');sk.type='button';sk.textContent='Skip';function submitSec(val){if(ok.disabled)return;ok.disabled=true;sk.disabled=true;pw.disabled=true;pw.value='';ask.hidden=true;ask.innerHTML='';sendSecret(val)}ok.addEventListener('click',function(){submitSec(pw.value)});sk.addEventListener('click',function(){submitSec('')});pw.addEventListener('keydown',function(ev){if(ev.key==='Enter'){ev.preventDefault();ok.click()}});row.appendChild(pw);row.appendChild(ok);row.appendChild(sk);ask.appendChild(row);pw.focus()}"
            + "function showPrompt(p){shownSecret=null;if(p===shownPrompt)return;shownPrompt=p;if(p==null){ask.hidden=true;ask.innerHTML='';inp.placeholder='The chat is working\\u2026 what you type waits its turn';return}"
            + "if(idle(p)){started=true;closeBubble();ask.hidden=true;ask.innerHTML='';inp.placeholder='Say something. Enter sends, Shift+Enter is a new line; @path attaches a file';return}"
            + "ask.hidden=false;ask.innerHTML='';var t=document.createElement('div');t.textContent=p.trim();ask.appendChild(t);var bs=buttons(p);if(bs.length){var row=document.createElement('div');row.className='b';bs.forEach(function(b){var e=document.createElement('button');e.textContent=b[1];e.addEventListener('click',function(){send(b[0])});row.appendChild(e)});ask.appendChild(row)}inp.placeholder='or type your answer here'}"
            + "function refreshModels(){if(!mpick||viewer)return;fetch('/models').then(function(r){return r.ok?r.json():[]}).then(function(ms){if(!Array.isArray(ms))return;mpick.innerHTML='<option value=\"\">switch model\\u2026</option>';var oa=document.createElement('option');oa.value='auto';oa.textContent='auto (best judgement)';mpick.appendChild(oa);ms.forEach(function(m){if(!m||!m.name||m.name==='default')return;var op=document.createElement('option');op.value=m.name;op.textContent=m.name+(m.model?' \\u2014 '+m.model:'');mpick.appendChild(op)})}).catch(function(){})}"
            + "function updateStepsBar(stObj){if(!stepsBar)return;if(!stObj||!stObj.total){stepsBar.hidden=true;stepsBar.innerHTML='';return}stepsBar.hidden=false;var h='<details open style=\"padding:.35em .8em;border-bottom:1px solid var(--line);background:var(--card);font-size:.85em\"><summary style=\"cursor:pointer;font-weight:600\">Plan checklist ('+stObj.done+'/'+stObj.total+')</summary><div style=\"display:flex;flex-wrap:wrap;gap:.35em .9em;margin-top:.25em\">';(stObj.steps||[]).forEach(function(s){var g=s.status==='done'?'\\u2713':s.status==='in_progress'?'\\u25b6':s.status==='failed'?'!':s.status==='skipped'?'\\u2013':'\\u25cb';h+='<span>'+g+' '+esc(s.title)+'</span>'});h+='</div></details>';stepsBar.innerHTML=h}"
            + "function updateBadges(j){if(j.mode){if(modeEl)modeEl.textContent=j.mode;if(bMode)bMode.textContent=j.mode}"
            + "if(bModel&&(j.modelName||j.model)){var extra=[];if(j.hosted)extra.push('hosted');if(j.effort)extra.push('effort: '+j.effort);bModel.textContent=(j.modelName||j.model)+(j.host?' @ '+j.host:'')+(extra.length?' ('+extra.join(' \\u00b7 ')+')':'')}"
            + "if(typeof j.modelsRevision==='number'&&j.modelsRevision!==modelsRev){modelsRev=j.modelsRevision;refreshModels()}"
            + "if(bCtx){if(j.context&&j.context.window>0&&j.context.used>0){var pct=Math.min(100,Math.round(j.context.used*100/j.context.window));bCtx.textContent='ctx '+pct+'% ('+j.context.used+'/'+j.context.window+')';bCtx.hidden=false}else bCtx.hidden=true}"
            + "if(bBudget){if(j.budget&&j.budget.limit>0){bBudget.textContent='$'+Number(j.budget.spent||0).toFixed(4)+' / $'+Number(j.budget.limit).toFixed(2);bBudget.hidden=false}else bBudget.hidden=true}"
            + "if(bFull)bFull.hidden=!j.fullAccess;"
            + "if(bRem&&bRemTxt){if(j.remotes&&j.remotes.length){bRemTxt.textContent='@'+(j.activeRemote||j.remotes[0])+(j.remotes.length>1?' (+'+(j.remotes.length-1)+')':'');bRem.hidden=false}else bRem.hidden=true}}"
            + "function poll(){fetch('/chat/log?project='+encodeURIComponent(proj)+'&since='+last).then(function(r){if(r.status===401){location.href='/login';throw new Error('401')}return r.json()}).then(function(j){"
            + "if(sentAt&&Date.now()-sentAt>4000){if(last===sentSeq)said('what you sent has not shown up; the chat may be busy, or reload the page');sentAt=0}"
            + "if(j.loop&&loopId&&j.loop!==loopId){log.innerHTML='';last=0;started=false;bubble=null;steps=null;thinkEl=null;streamEl=null;shownPrompt=null;el('notify','').textContent='the chat started again';setTimeout(poll,100);loopId=j.loop;return}if(j.loop)loopId=j.loop;"
            + "var stick=wantBottom||atBottom();"
            + "var es=j.entries||[];if(es.length){if(thinkEl){thinkEl.remove();thinkEl=null}if(streamEl){streamEl.remove();streamEl=null}}"
            + "for(var i=0;i<es.length;i++){var e=es[i];last=e.seq;if(e.kind==='prompt'){if(!idle(e.text))closeBubble();libOn=false;memoOn=false;continue}add(e)}"
            + "if(j.thinking){if(!thinkEl)thinkEl=el('think','');thinkEl.textContent='\\u2026 '+j.thinking}else if(thinkEl){thinkEl.remove();thinkEl=null}"
            + "if(j.partial){if(!streamEl)streamEl=el('chat','<b>CodeZaiku</b><div></div>');streamEl.querySelector('div').innerHTML=md(j.partial)}else if(streamEl){streamEl.remove();streamEl=null}"
            + "updateBadges(j);updateStepsBar(j.steps);"
            + "st.textContent=j.status||'';if(state)state.textContent=j.state||'';"
            + "if(j.state&&j.state.indexOf('ended')===0){shownPrompt='ended';shownSecret=null;ask.hidden=false;ask.innerHTML='';var dd=document.createElement('div');dd.textContent=j.state;ask.appendChild(dd);var rf=document.createElement('form');rf.method='post';rf.action='/chat/restart';rf.className='b';rf.innerHTML='<input type=\\'hidden\\' name=\\'project\\'><button>Start the chat again</button>';rf.querySelector('input').value=proj;ask.appendChild(rf)}else if(j.secretPrompt){showSecret(j.secretPrompt)}else showPrompt(j.pending==null?null:j.pending);"
            + "var hasLive=!!(j.thinking||j.partial);if((es.length||hasLive)&&stick){bottom();wantBottom=false}else if(es.length&&!stick)news.hidden=false;setTimeout(poll,500)}).catch(function(){setTimeout(poll,2000)})}"
            + "var sentAt=0,sentSeq=0;function said(msg){st.textContent=msg;st.style.color='var(--accent)';setTimeout(function(){st.style.color=''},6000)}"
            + "function send(text){wantBottom=true;news.hidden=true;sentAt=Date.now();sentSeq=last;var fd=new URLSearchParams();fd.append('project',proj);fd.append('say',text);"
            + "fetch('/chat/say',{method:'POST',body:fd,headers:{'Content-Type':'application/x-www-form-urlencoded'}}).then(function(r){if(r.status===401){location.href='/login';return}if(!r.ok){said('the chat did not take that ('+r.status+'); reload the page and try again')}}).catch(function(){said('could not reach the server; is it still running?')})}"
            + "var viewer=!!form.dataset.viewer;form.addEventListener('submit',function(ev){ev.preventDefault();if(viewer)return;var t=inp.value.trim();if(!t)return;inp.value='';inp.style.height='';try{sessionStorage.removeItem(dkey)}catch(e){}send(t)});"
            + "inp.addEventListener('keydown',function(ev){if(ev.key==='Enter'&&!ev.shiftKey){ev.preventDefault();form.requestSubmit()}});inp.addEventListener('input',function(){inp.style.height='';inp.style.height=Math.min(inp.scrollHeight,190)+'px';try{sessionStorage.setItem(dkey,inp.value)}catch(e){}});"
            + "try{var d0=sessionStorage.getItem(dkey);if(d0)inp.value=d0}catch(e){}"
            + "document.querySelectorAll('button[data-say]').forEach(function(b){b.addEventListener('click',function(){send(b.dataset.say)})});"
            + "if(mpick&&!viewer){refreshModels();mpick.addEventListener('change',function(){var v=mpick.value;if(!v)return;send('/model '+v);mpick.value=''})}"
            + "document.getElementById('stop').addEventListener('click',function(){var fd=new URLSearchParams();fd.append('project',proj);fetch('/chat/stop',{method:'POST',body:fd,headers:{'Content-Type':'application/x-www-form-urlencoded'}})});"
            + "var imgBtn=document.getElementById('img-btn'),imgIn=document.getElementById('img-input');"
            + "function uploadImg(f){if(!f||viewer)return;if(f.size>4194304){said('image is larger than 4 MiB');return}var r=new FileReader();r.onload=function(){fetch('/chat/upload',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({project:proj,label:f.name||'clipboard-image',mediaType:f.type||'image/png',data:String(r.result||'')})}).then(function(res){return res.json().then(function(j){if(!res.ok)said(j.error||'image upload failed');else said('attached image: '+(j.label||'image'))})}).catch(function(){said('image upload failed')})};r.readAsDataURL(f)}"
            + "if(imgBtn&&imgIn&&!viewer){imgBtn.addEventListener('click',function(){imgIn.click()});imgIn.addEventListener('change',function(){if(imgIn.files&&imgIn.files[0])uploadImg(imgIn.files[0]);imgIn.value=''});"
            + "inp.addEventListener('paste',function(ev){var items=ev.clipboardData&&ev.clipboardData.items;if(!items)return;for(var i=0;i<items.length;i++){if(items[i].type&&items[i].type.indexOf('image/')===0){var f=items[i].getAsFile();if(f){ev.preventDefault();uploadImg(f);break}}}});"
            + "form.addEventListener('dragover',function(ev){ev.preventDefault()});form.addEventListener('drop',function(ev){var fs=ev.dataTransfer&&ev.dataTransfer.files;if(fs&&fs.length&&fs[0].type&&fs[0].type.indexOf('image/')===0){ev.preventDefault();uploadImg(fs[0])}})}"
            + "poll()})();";

    private void handleMediaGet(HttpExchange x, String method, String rawToken) throws IOException {
        if (!"GET".equals(method)) { send(x, 405, "application/json", "{\"error\":\"GET required\"}"); return; }
        String tok = rawToken == null ? "" : rawToken.strip();
        if (tok.isEmpty() || tok.contains("/") || tok.contains("..")) {
            send(x, 404, "text/plain; charset=utf-8", "not found");
            return;
        }
        SessionMedia.Item found = null;
        for (Loop l : projects()) {
            if (l.repl != null && l.repl.media() != null) {
                found = l.repl.media().get(tok);
                if (found != null) break;
            }
        }
        if (found == null) { send(x, 404, "text/plain; charset=utf-8", "not found"); return; }
        x.getResponseHeaders().set("Content-Type", found.mediaType());
        x.getResponseHeaders().set("Cache-Control", "private, max-age=3600");
        x.getResponseHeaders().set("Content-Security-Policy", "default-src 'none'");
        x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        x.sendResponseHeaders(200, found.bytes().length);
        try (OutputStream os = x.getResponseBody()) { os.write(found.bytes()); }
    }

    private void handleMediaUpload(HttpExchange x, String method) throws IOException {
        if (!"POST".equals(method)) { send(x, 405, "application/json", "{\"error\":\"POST required\"}"); return; }
        byte[] raw = x.getRequestBody().readNBytes(VisionAttachments.MAX_BYTES * 2 + 16_384);
        if (raw.length > VisionAttachments.MAX_BYTES * 2 + 8_192) {
            send(x, 413, "application/json", "{\"error\":\"image upload exceeds 4 MiB limit\"}");
            return;
        }
        JsonNode body;
        try {
            body = M.readTree(raw);
        } catch (IOException e) {
            send(x, 400, "application/json", "{\"error\":\"invalid JSON upload\"}");
            return;
        }
        Loop l = loop(body.path("project").asText(""));
        if (l == null || l.repl == null) {
            send(x, 404, "application/json", "{\"error\":\"no such project\"}");
            return;
        }
        String data = body.path("data").asText("").strip();
        int comma = data.indexOf(',');
        if (data.startsWith("data:") && comma > 0) data = data.substring(comma + 1);
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(data);
        } catch (IllegalArgumentException e) {
            send(x, 400, "application/json", "{\"error\":\"invalid base64 image payload\"}");
            return;
        }
        String label = body.path("label").asText("uploaded-image");
        String mediaType = body.path("mediaType").asText("image/png");
        SessionMedia.Item item = l.repl.queueUserImage(label, mediaType, bytes);
        if (item == null) {
            send(x, 400, "application/json", "{\"error\":\"unsupported or oversized image (PNG, JPEG, WebP, or GIF up to 4 MiB)\"}");
            return;
        }
        ObjectNode out = M.createObjectNode()
                .put("ok", true)
                .put("token", item.token())
                .put("label", item.label())
                .put("mediaType", item.mediaType())
                .put("bytes", item.bytes().length);
        send(x, 200, "application/json", out.toString());
    }

    // ---------- http ----------
    static Map<String, String> query(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null || raw.isEmpty()) return m;
        for (String kv : raw.split("&")) { int i = kv.indexOf('='); String k = i < 0 ? kv : kv.substring(0, i), v = i < 0 ? "" : kv.substring(i + 1); m.put(URLDecoder.decode(k, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8)); }
        return m;
    }
    static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }
    static String esc(String s) { return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;"); }
    static void send(HttpExchange x, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", type); x.getResponseHeaders().set("Cache-Control", "no-store");
        x.getResponseHeaders().set("Content-Security-Policy", POLICY); x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        x.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = x.getResponseBody()) { os.write(bytes); }
    }
    static void redirect(HttpExchange x, String to) throws IOException { x.getResponseHeaders().set("Location", to); x.getResponseHeaders().set("Content-Security-Policy", POLICY); x.sendResponseHeaders(303, -1); x.close(); }

    /**
     * The one policy of every page the web chat serves (ported from ResearchZosho 0.8.1). Nothing is loaded from anywhere but the chat
     * itself: a script only as one of its own files (no script written into a page runs, and no handler written into a tag: a page
     * holds none of either), a picture only from its own addresses (it serves none), a form posted and a request made only to itself,
     * and no base address a tag could move. Styles are the page's own, written into it. A tag a model's reply got into a page could
     * neither run nor call out.
     */
    static final String POLICY = "default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; script-src 'self'; connect-src 'self'; form-action 'self'; base-uri 'none'";

    /** The page's scripts, each a file of the chat's own: its name in {@code /static/cz-<name>.js} to its text. */
    static final Map<String, String> SCRIPTS = Map.of("theme", THEME_JS, "shell", SHELL_JS, "chat", JS);

    /** A script tag for one of the chat's own scripts. */
    static String script(String name) { return "<script src=\"/static/cz-" + name + ".js\"></script>"; }

    /** One of the chat's own scripts, served as a script; anything else under /static/ is not found. */
    static void sendScript(HttpExchange x, String file) throws IOException {
        String name = file.startsWith("cz-") && file.endsWith(".js") ? file.substring(3, file.length() - 3) : "";
        String text = SCRIPTS.get(name);
        if (text == null) { send(x, 404, "text/plain; charset=utf-8", "nothing here"); return; }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "text/javascript; charset=utf-8"); x.getResponseHeaders().set("Cache-Control", "no-store");
        x.getResponseHeaders().set("Content-Security-Policy", POLICY); x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        x.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = x.getResponseBody()) { os.write(bytes); }
    }
}

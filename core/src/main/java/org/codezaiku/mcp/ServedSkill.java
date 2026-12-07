package org.codezaiku.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The skill that tells an assistant when to use which of CodeZaiku's jobs, handed over by the MCP server itself (the extension
 * {@code io.modelcontextprotocol/skills}, under revision 2026-07-28). It is the plugin's skill
 * ({@code plugins/codezaiku/skills/codezaiku/SKILL.md}), kept byte for byte among the program's own files, since a running program cannot
 * read the repository; a test holds the two the same. One skill, one file, the same for every caller: its manifest is the file's SHA-256
 * and size, from the bytes served. Under that revision the server's resources are this file and nothing else. The setting
 * {@code mcp.skill} turns it off; it is on unless set off.
 */
public final class ServedSkill {
    private ServedSkill() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** The setting that turns the skill off. */
    public static final String SETTING = "CODEZAIKU_MCP_SKILL";
    /** The skill's name, and the address of its one file. */
    public static final String NAME = "codezaiku", URI = "skill://" + NAME + "/SKILL.md";
    /** Where the copy is kept among the program's files. */
    static final String RESOURCE = "/org/codezaiku/mcp/skills/" + NAME + "/SKILL.md";
    /** How long a client may keep what it was told of the skill: an hour, the same for everyone. */
    public static final long TTL_MS = 3_600_000;

    private static final byte[] BYTES = load();

    private static byte[] load() {
        try (InputStream in = ServedSkill.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IllegalStateException("The skill's copy is missing from the program's files: " + RESOURCE);
            return in.readAllBytes();
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /** The bytes served, exactly as kept. */
    static byte[] bytes() { return BYTES.clone(); }

    /** The file as text: its bytes are UTF-8. */
    public static String text() { return new String(BYTES, StandardCharsets.UTF_8); }

    /** Whether the skill is handed over: the setting, on unless off. */
    public static boolean on() {
        String v = Config.get(SETTING);
        return v == null || v.isBlank() || !(v.strip().equalsIgnoreCase("off") || v.strip().equalsIgnoreCase("false") || v.strip().equals("0"));
    }

    /** {@code sha256:} and the 64 hex digits of the bytes served. */
    public static String digest() {
        try { return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(BYTES)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static final Pattern FIELD = Pattern.compile("([a-z][a-z0-9-]*): (\\S.*)");

    /** The frontmatter as the file says it, each field a string: the lines between its first two {@code ---} lines, each {@code key: value}. */
    public static ObjectNode frontmatter() {
        String t = text();
        if (!t.startsWith("---\n") || t.indexOf("\n---\n", 3) < 0) throw new IllegalStateException("The skill does not open with its frontmatter.");
        ObjectNode f = M.createObjectNode();
        for (String line : t.substring(4, t.indexOf("\n---\n", 3)).split("\n")) {
            Matcher m = FIELD.matcher(line);
            if (!m.matches()) throw new IllegalStateException("A line of the skill's frontmatter is not a plain key: value line: " + line);
            f.put(m.group(1), m.group(2).strip());
        }
        return f;
    }

    /** The skill as skills/list and skills/get give it: its address, its frontmatter, and its one file with the file's digest and size. */
    public static ObjectNode entry() {
        ObjectNode s = M.createObjectNode();
        s.put("uri", URI);
        s.set("frontmatter", frontmatter());
        ObjectNode file = s.putArray("resources").addObject();
        file.put("uri", URI);
        file.put("digest", digest());
        file.put("size", BYTES.length);
        return s;
    }

    /** A request that names nothing this server serves: -32602. */
    public static final class NotServed extends RuntimeException {
        NotServed(String message) { super(message); }
    }

    private static ObjectNode cacheable(ObjectNode r) { r.put("ttlMs", TTL_MS); r.put("cacheScope", "public"); return r; }

    /** One page: a cursor is one this server never gave. */
    private static void onePage(String cursor) {
        if (cursor != null && !cursor.isEmpty()) throw new NotServed("There is one page here; the cursor " + cursor + " is not one of this server's.");
    }

    /** skills/list: the skill. */
    public static ObjectNode list(String cursor) {
        onePage(cursor);
        ObjectNode r = M.createObjectNode();
        ArrayNode skills = r.putArray("skills");
        skills.add(entry());
        return cacheable(r);
    }

    /** skills/get: the skill at its address; any other address is {@link NotServed}. */
    public static ObjectNode get(String uri) {
        if (!URI.equals(uri)) throw new NotServed("No skill is served at " + uri + ".");
        ObjectNode r = M.createObjectNode();
        r.set("skill", entry());
        return cacheable(r);
    }

    /** resources/list under revision 2026-07-28: the skill's file. */
    public static ObjectNode resources(String cursor) {
        onePage(cursor);
        ObjectNode r = M.createObjectNode();
        ObjectNode f = frontmatter();
        ObjectNode file = r.putArray("resources").addObject();
        file.put("uri", URI);
        file.put("name", f.path("name").asText());
        file.put("description", f.path("description").asText());
        file.put("mimeType", "text/markdown");
        file.put("size", BYTES.length);
        return cacheable(r);
    }

    /** resources/templates/list under revision 2026-07-28: none. */
    public static ObjectNode templates(String cursor) {
        onePage(cursor);
        ObjectNode r = M.createObjectNode();
        r.putArray("resourceTemplates");
        return cacheable(r);
    }

    /** resources/read under revision 2026-07-28: the skill's file, byte for byte as UTF-8 text; anything else is {@link NotServed}. */
    public static ObjectNode read(String uri) {
        if (!URI.equals(uri)) throw new NotServed("No resource is served at " + uri + ".");
        ObjectNode r = M.createObjectNode();
        ObjectNode c = r.putArray("contents").addObject();
        c.put("uri", URI);
        c.put("mimeType", "text/markdown");
        c.put("text", text());
        return cacheable(r);
    }
}

package org.codezaiku.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.codezaiku.exec.Sandbox;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The file tools' answers and what they leave on the disk, for the pins of {@link FileToolsPinTest}: run as a program of its own (so
 * that its umask is the one it is started with), under this machine's sandbox, in a scratch folder given first, writing what it found
 * as JSON to the file given second. The same source was compiled against a281aebb's classes to capture the pins; it uses nothing that
 * build does not have.
 */
public final class FileToolsPinCapture {
    static final ObjectMapper J = new ObjectMapper();
    static Path root;

    static String run(Tool t, String... kv) {
        ObjectNode a = J.createObjectNode();
        for (int i = 0; i < kv.length; i += 2) a.put(kv[i], kv[i + 1]);
        String out;
        try { out = t.execute(a); } catch (Exception e) { out = "ERROR: " + t.name() + " failed: " + e.getMessage(); }
        return out.replace(root.toString(), "<root>");
    }

    static String mode(Path p) throws Exception { return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS)); }

    static String hex(Path p) throws Exception { return HexFormat.of().formatHex(Files.readAllBytes(p)); }

    static Object ino(Path p) throws Exception { return Files.getAttribute(p, "unix:ino", LinkOption.NOFOLLOW_LINKS); }

    public static void main(String[] args) throws Exception {
        Path scratch = Path.of(args[0]).toAbsolutePath();
        System.setProperty("user.home", Files.createDirectories(scratch.resolve("home")).toString());
        Config.invalidate();
        Sandbox.Found real = Sandbox.probe();
        if (!real.on()) { System.err.println("no sandbox here"); System.exit(3); }
        Sandbox.forTests(real);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
        Sandbox.loginForTests(login);
        root = Files.createDirectories(scratch.resolve("proj")).toRealPath();
        PathScope scope = new PathScope(root);
        WriteFileTool w = new WriteFileTool(scope);
        EditFileTool e = new EditFileTool(scope);
        ReadFileTool r = new ReadFileTool(scope);
        ObjectNode o = J.createObjectNode();

        // modes: a new file, a written 0664 file, an edited 0775 script (the umask is the program's own)
        o.put("new.answer", run(w, "path", "new.txt", "content", "new\n"));
        o.put("new.mode", mode(root.resolve("new.txt")));
        Path written = Files.writeString(root.resolve("written.txt"), "old\n");
        Files.setPosixFilePermissions(written, PosixFilePermissions.fromString("rw-rw-r--"));
        Object before = ino(written);
        o.put("written.answer", run(w, "path", "written.txt", "content", "new text\n"));
        o.put("written.mode", mode(written));
        o.put("written.sameInode", before.equals(ino(written)));
        Path script = Files.writeString(root.resolve("run.sh"), "#!/bin/sh\necho one\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxrwxr-x"));
        o.put("script.answer", run(e, "path", "run.sh", "old_string", "echo one", "new_string", "echo two"));
        o.put("script.mode", mode(script));
        o.put("script.text", Files.readString(script));

        // a read-only file; a writable file in a read-only folder
        Path locked = Files.writeString(root.resolve("locked.txt"), "kept\n");
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r--r--r--"));
        o.put("locked.write", run(w, "path", "locked.txt", "content", "changed\n"));
        o.put("locked.edit", run(e, "path", "locked.txt", "old_string", "kept", "new_string", "changed"));
        o.put("locked.text", Files.readString(locked));
        Path ro = Files.createDirectories(root.resolve("ro"));
        Files.writeString(ro.resolve("w.txt"), "old\n");
        Files.setPosixFilePermissions(ro, PosixFilePermissions.fromString("r-xr-xr-x"));
        o.put("rofolder.write", run(w, "path", "ro/w.txt", "content", "new\n"));
        o.put("rofolder.text", Files.readString(ro.resolve("w.txt")));
        Files.setPosixFilePermissions(ro, PosixFilePermissions.fromString("rwxr-xr-x"));

        // long names: 240 bytes; 81 Japanese characters
        String longName = "n".repeat(236) + ".txt";
        o.put("long240.write", run(w, "path", longName, "content", "a\n"));
        o.put("long240.edit", run(e, "path", longName, "old_string", "a", "new_string", "b"));
        String jp = "日".repeat(81) + ".md";
        o.put("jp81.write", run(w, "path", jp, "content", "a\n"));
        o.put("jp81.edit", run(e, "path", jp, "old_string", "a", "new_string", "b"));

        // a link of the project's own whose target is missing
        Files.createDirectories(root.resolve("conf"));
        Files.createSymbolicLink(root.resolve("local.yml"), Path.of("conf/local.yml"));
        o.put("dangling.write", run(w, "path", "local.yml", "content", "made: yes\n"));
        o.put("dangling.isLink", Files.isSymbolicLink(root.resolve("local.yml")));
        o.put("dangling.target", Files.exists(root.resolve("conf/local.yml")) ? Files.readString(root.resolve("conf/local.yml")) : "(none)");

        // a hard-link twin inside the project
        Path a = Files.writeString(root.resolve("a.txt"), "shared\n");
        Files.createLink(root.resolve("twin.txt"), a);
        o.put("twin.write", run(w, "path", "twin.txt", "content", "through the twin\n"));
        o.put("twin.a", Files.readString(a));

        // text forms: CRLF, no final newline, a BOM, not UTF-8, empty
        Files.write(root.resolve("crlf.txt"), "one\r\ntwo\r\n".getBytes(StandardCharsets.UTF_8));
        o.put("crlf.read", run(r, "path", "crlf.txt"));
        o.put("crlf.edit", run(e, "path", "crlf.txt", "old_string", "two", "new_string", "TWO"));
        o.put("crlf.bytes", hex(root.resolve("crlf.txt")));
        Files.write(root.resolve("nofinal.txt"), "one\ntwo".getBytes(StandardCharsets.UTF_8));
        o.put("nofinal.read", run(r, "path", "nofinal.txt"));
        o.put("nofinal.edit", run(e, "path", "nofinal.txt", "old_string", "two", "new_string", "TWO"));
        o.put("nofinal.bytes", hex(root.resolve("nofinal.txt")));
        Files.write(root.resolve("bom.txt"), new byte[]{(byte) 0xef, (byte) 0xbb, (byte) 0xbf, 'h', 'i', '\n'});
        o.put("bom.read", run(r, "path", "bom.txt"));
        o.put("bom.edit", run(e, "path", "bom.txt", "old_string", "hi", "new_string", "HI"));
        o.put("bom.bytes", hex(root.resolve("bom.txt")));
        Files.write(root.resolve("latin1.txt"), new byte[]{'c', 'a', 'f', (byte) 0xe9, '\n'});
        o.put("latin1.read", run(r, "path", "latin1.txt"));
        o.put("latin1.edit", run(e, "path", "latin1.txt", "old_string", "caf", "new_string", "CAF"));
        o.put("latin1.bytes", hex(root.resolve("latin1.txt")));
        Files.write(root.resolve("empty.txt"), new byte[0]);
        o.put("empty.read", run(r, "path", "empty.txt"));
        o.put("empty.edit", run(e, "path", "empty.txt", "old_string", "x", "new_string", "y"));
        o.put("empty.write", run(w, "path", "empty.txt", "content", ""));
        o.put("empty.bytes", hex(root.resolve("empty.txt")));

        Files.writeString(Path.of(args[1]), J.writerWithDefaultPrettyPrinter().writeValueAsString(o));
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
    }
}

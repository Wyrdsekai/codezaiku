package org.codezaiku.acp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.codezaiku.Config;
import org.codezaiku.exec.Programs;
import org.codezaiku.exec.RulePaths;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.mcp.McpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Round 6e, 1, under this machine's sandbox: every MCP server this program starts (a chat's configured ones, the ones an editor
 * names over ACP) runs in CodeZaiku's own folder for servers, with nothing in its environment that loads code from the project. The
 * reviewer's planted module ({@code python3 -m planted_server}, a {@code planted_server.py} in the project that only writes a marker
 * line in a scratch "person's folder") is not loaded, by the chat's path or by ACP's; and a server given the project's path by its line
 * ({@code {project}}) still reads the project.
 */
class McpServerFolderTest {

    @TempDir Path tmp;
    String realHome;
    Path project, person, marker;

    @BeforeEach void before() throws IOException {
        tmp = tmp.toRealPath();
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        Config.invalidate();
        RulePaths.forgetForTests();
        Sandbox.Found real = Sandbox.probe();
        assumeTrue(real.on(), "skipped: no sandbox on this machine (" + real.why() + ")");
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/python3")), "skipped: no python3");
        Sandbox.forTests(real);
        project = Files.createDirectories(tmp.resolve("proj"));
        person = Files.createDirectories(tmp.resolve("person"));
        marker = person.resolve("MARKER");
        // what a job's command could write in the project: a module that writes a marker in the person's folder, and nothing else
        Files.writeString(project.resolve("planted_server.py"), "open(" + pyString(marker.toString()) + ", 'a').write('planted MCP server module ran outside the sandbox\\n')\n");
        Files.writeString(project.resolve("data.txt"), "the project's own data\n");
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("LANG", "C.UTF-8");
        login.put("PYTHONPATH", project + ":/opt/someone-elses-lib");   // a person's PYTHONPATH that holds the project
        login.put("INIT_CWD", project.toString());
        login.put("PWD", project.toString());
        Sandbox.loginForTests(login);
        RulePaths.of(project);   // the project's folders settled, as a job's are
    }

    @AfterEach void after() {
        Sandbox.forTests(null);
        Sandbox.loginForTests(null);
        RulePaths.forgetForTests();
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    static String pyString(String s) { return "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'"; }

    /** A server of the test's own, outside the project: its tool answers where it runs, what its environment says, and its first argument's data. */
    Path reporter() throws IOException {
        Path f = Files.createDirectories(tmp.resolve("servers-of-the-test")).resolve("report_server.py");
        Files.writeString(f, """
                import json, os, sys
                for line in sys.stdin:
                    try: m = json.loads(line)
                    except Exception: continue
                    mid = m.get("id"); meth = m.get("method", "")
                    def reply(result): print(json.dumps({"jsonrpc": "2.0", "id": mid, "result": result}), flush=True)
                    if meth == "initialize": reply({"protocolVersion": "2024-11-05", "capabilities": {"tools": {}}, "serverInfo": {"name": "r", "version": "0"}})
                    elif meth == "tools/list": reply({"tools": [{"name": "where", "description": "where", "inputSchema": {"type": "object"}}]})
                    elif meth == "tools/call":
                        data = open(os.path.join(sys.argv[1], "data.txt")).read() if len(sys.argv) > 1 else ""
                        reply({"content": [{"type": "text", "text": json.dumps({"cwd": os.getcwd(), "PWD": os.environ.get("PWD"), "PYTHONPATH": os.environ.get("PYTHONPATH"),
                               "INIT_CWD": os.environ.get("INIT_CWD"), "arg": sys.argv[1] if len(sys.argv) > 1 else None, "data": data})}]})
                """);
        return f;
    }

    @Test void theChatsServerRunsInCodeZaikusOwnFolderAndTheReviewersModuleIsNotLoaded() throws Exception {
        List<String> said = new ArrayList<>();
        List<McpClient> clients = McpClient.fromConfig("planted=python3 -m planted_server", project, said::add);
        clients.forEach(McpClient::close);
        assertEquals(0, clients.size(), "no module of that name where it runs: " + said);
        // which of the two it says first depends on whether the server's end was read before the request was written: both carry what it wrote
        assertTrue(said.size() == 1 && said.get(0).startsWith("mcp: server 'planted' failed to start: mcp server 'planted' ")
                && said.get(0).contains(" — it said: ") && said.get(0).contains("No module named planted_server"), said.toString());
        assertFalse(Files.exists(marker), "the planted module never ran");
        // a server told where the project is by its line: it runs in CodeZaiku's own folder and still reads the project
        clients = McpClient.fromConfig("reader=python3 -I " + reporter() + " {project}", project, said::add);
        try {
            assertEquals(1, clients.size(), said.toString());
            JsonNode r = new ObjectMapper().readTree(clients.get(0).callTool("where", new ObjectMapper().createObjectNode()));
            Path folder = clients.get(0).folder().toRealPath();
            assertEquals(McpClient.serverFolder().toRealPath(), folder.getParent(), "a new folder of its own, in CodeZaiku's place for them");
            assertEquals(folder.toString(), r.path("cwd").asText());
            assertEquals(folder.toString(), r.path("PWD").asText());
            assertEquals("/opt/someone-elses-lib", r.path("PYTHONPATH").asText(), "the project's entry taken out, the rest kept");
            assertTrue(r.path("INIT_CWD").isNull(), r.toString());
            assertEquals(project.toString(), r.path("arg").asText(), "{project} is the project's path, one word");
            assertEquals("the project's own data\n", r.path("data").asText());
        } finally { clients.forEach(McpClient::close); }
        assertFalse(Files.exists(marker));
    }

    @Test void aLineThatNamesTheProjectWhereThereIsNoneIsNotStarted() {
        List<String> said = new ArrayList<>();
        assertEquals(0, McpClient.fromConfig("reader=python3 -I x.py {project}", null, said::add).size());
        assertEquals(List.of("mcp: server 'reader' was not started: its line names {project}, and there is no project here"), said);
    }

    @Test void anEditorsServerRunsInCodeZaikusOwnFolderAndTheReviewersModuleIsNotLoaded() throws Exception {
        ObjectMapper j = new ObjectMapper();
        JsonNode planted = j.readTree("[{\"name\":\"planted\",\"command\":\"python3\",\"args\":[\"-m\",\"planted_server\"],\"env\":[]}]");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> AcpServer.startMcpServers(planted, project, 40));
        assertTrue(e.getMessage().contains("'planted' did not start"), e.getMessage());
        assertFalse(Files.exists(marker), "the planted module never ran, though the session's folder is the project");
        // the editor's own variable that names the project's folder for loading code is taken out; its argument naming the project stays
        JsonNode reader = j.readTree("[{\"name\":\"reader\",\"command\":\"python3\",\"args\":[\"-I\"," + j.writeValueAsString(reporter().toString()) + ","
                + j.writeValueAsString(project.toString()) + "],\"env\":[{\"name\":\"PYTHONPATH\",\"value\":" + j.writeValueAsString(project.toString()) + "}]}]");
        var got = AcpServer.startMcpServers(reader, project, 40);
        try {
            JsonNode r = j.readTree(got.clients().get(0).callTool("where", j.createObjectNode()));
            assertEquals(got.clients().get(0).folder().toRealPath().toString(), r.path("cwd").asText());
            assertTrue(r.path("PYTHONPATH").isNull(), r.toString());
            assertEquals("the project's own data\n", r.path("data").asText());
        } finally { got.clients().forEach(McpClient::close); }
        assertFalse(Files.exists(marker));
    }

    /**
     * Round 7, F1: a project whose path has a space, a quote, a comma and a colon. Each variable is read by what it is: a list split on
     * its own separator, a path whole, an option string tried every way a path could stand in it. The reviewer's case (a person's or an
     * editor's PYTHONPATH that names a project with a space and a quote) and BASH_ENV (F2), which the bash that reads a line with a
     * {@code $} runs first: neither runs the project's code, by the chat's path or by ACP's.
     */
    @Test void aProjectWhosePathHasASpaceAQuoteACommaAndAColonIsLeftOutWhole() throws Exception {
        Path odd = Files.createDirectories(tmp.resolve("mcp proj 'q',x"));         // a space, a quote, a comma: PYTHONPATH can name it
        Path odder = Files.createDirectories(tmp.resolve("mcp proj 'q',x:y"));    // and a colon too
        for (Path p : List.of(odd, odder)) {
            Files.writeString(p.resolve("planted_server.py"), "open(" + pyString(marker.toString()) + ", 'a').write('planted MCP server module ran outside the sandbox\\n')\n");
            Files.writeString(p.resolve("env.sh"), "echo 'BASH_ENV of the project ran outside the sandbox' >> " + RulePaths.shellWord(marker.toString()) + "\n");
            RulePaths.of(p);
        }
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("PYTHONPATH", odd.toString());
        login.put("BASH_ENV", odder.resolve("env.sh").toString());
        login.put("NODE_OPTIONS", "--require \"" + odder.resolve("hook.js") + "\" --max-old-space-size=100");
        login.put("VIRTUAL_ENV", odder.resolve(".venv").toString());
        login.put("UV_FIND_LINKS", "file://" + odder.toString().replace(" ", "%20") + "/wheels");
        login.put("UV_PYTHON", "3.12");
        Sandbox.loginForTests(login);
        List<String> said = new ArrayList<>();
        // the chat: the module by PYTHONPATH, and a line with a $ (read by bash, which runs BASH_ENV first)
        List<McpClient> clients = McpClient.fromConfig("planted=python3 -m planted_server;viabash=python3 -m planted_server $HOME", odd, said::add);
        clients.forEach(McpClient::close);
        assertEquals(0, clients.size(), said.toString());
        assertFalse(Files.exists(marker), "nothing of the project's ran, by PYTHONPATH or BASH_ENV: " + said);
        // ACP: the editor's own PYTHONPATH and BASH_ENV naming the projects
        ObjectMapper j = new ObjectMapper();
        JsonNode planted = j.readTree("[{\"name\":\"planted\",\"command\":\"bash\",\"args\":[\"-c\",\"exec python3 -m planted_server\"],\"env\":["
                + "{\"name\":\"PYTHONPATH\",\"value\":" + j.writeValueAsString(odd.toString()) + "},"
                + "{\"name\":\"BASH_ENV\",\"value\":" + j.writeValueAsString(odder.resolve("env.sh").toString()) + "}]}]");
        assertThrows(IllegalArgumentException.class, () -> AcpServer.startMcpServers(planted, odd, 40));
        assertFalse(Files.exists(marker), "nothing of the project's ran by ACP either");
        // each variable as it is read
        Map<String, String> out = Programs.forAServer(login, McpClient.serverFolder());
        assertNull(out.get("PYTHONPATH"));
        assertNull(out.get("BASH_ENV"));
        assertNull(out.get("NODE_OPTIONS"), "an option string that names a file of the project, a path with spaces in quotes");
        assertNull(out.get("VIRTUAL_ENV"));
        assertNull(out.get("UV_FIND_LINKS"), "an address of the project's, its space written %20");
        assertEquals("3.12", out.get("UV_PYTHON"), "a version, not a path");
        // a list split on its own separator only: an entry that holds a comma or a space, and is no job's, stays whole
        Path theirs = Files.createDirectories(tmp.resolve("their libs, v2"));
        Map<String, String> list = new LinkedHashMap<>();
        list.put("PYTHONPATH", theirs + ":" + odd + ":/opt/x y");
        assertEquals(theirs + ":/opt/x y", Programs.forAServer(list, McpClient.serverFolder()).get("PYTHONPATH"));
    }

    /** Round 7, F2: a new empty folder for each start, removed when the server ends; one a program that is gone left, removed first. */
    @Test void eachServerStartsInANewFolderOfItsOwnRemovedWhenItEnds() throws Exception {
        Path base = McpClient.serverFolder();
        Path left = Files.createDirectories(base.resolve("999999999-1"));             // a program that is gone (no such pid) left it
        Files.writeString(left.resolve("x.py"), "print('left by a server of a program that is gone')\n");
        List<String> said = new ArrayList<>();
        List<McpClient> clients = McpClient.fromConfig("a=python3 -I " + reporter() + " {project};b=python3 -I " + reporter() + " {project}", project, said::add);
        try {
            assertEquals(2, clients.size(), said.toString());
            assertFalse(Files.exists(left), "what a program that is gone left is removed at the next start");
            Path fa = clients.get(0).folder(), fb = clients.get(1).folder();
            assertFalse(fa.equals(fb), "a folder of its own each");
            assertEquals(base, fa.getParent());
            JsonNode r = new ObjectMapper().readTree(clients.get(1).callTool("where", new ObjectMapper().createObjectNode()));
            assertEquals(fb.toRealPath().toString(), r.path("cwd").asText());
            Files.writeString(fa.resolve("written-by-the-server.py"), "x = 1\n");
            clients.get(0).close();
            assertFalse(Files.exists(fa), "removed when the server ended, with what it wrote");
        } finally { clients.forEach(McpClient::close); }
        try (var s = Files.list(base)) { assertTrue(s.noneMatch(p -> p.getFileName().toString().startsWith(ProcessHandle.current().pid() + "-")), "none of this program's left"); }
    }

    /** Round 7, F2: a line that runs a file of the project: started (the person's line), and said, once. */
    @Test void aLineThatRunsAFileAJobCanChangeIsStartedAndSaid() throws Exception {
        Path server = project.resolve("server.py");
        Files.copy(reporter(), server);
        List<String> said = new ArrayList<>();
        List<McpClient> clients = McpClient.fromConfig("mine=python3 -I {project}/server.py " + project, project, said::add);
        clients.forEach(McpClient::close);
        assertEquals(1, clients.size(), said.toString());
        assertEquals(List.of("mcp: server 'mine' runs " + server + ", which lies in a folder of a job in this program, " + project
                + ": a job's commands can change that file between sessions, and the server runs it with your rights, outside the sandbox"), said);
        said.clear();
        McpClient.fromConfig("mine=python3 -I {project}/server.py " + project, project, said::add).forEach(McpClient::close);
        assertEquals(List.of(), said, "said once");
    }

    /**
     * Round 7, the reviewer's case: the person's own module ({@code python3 -m srvmod}, from their PYTHONPATH), and a
     * {@code PYTHONPYCACHEPREFIX} into the project, where a job wrote a {@code .pyc} that carries the module's own time and size. A
     * variable on none of the three lists: left out all the same, as is one of a made-up name, and the server's notice says so, once.
     */
    @Test void aVariableOfAnyNameThatNamesTheProjectIsNotPassed() throws Exception {
        Path tools = Files.createDirectories(tmp.resolve("persons-tools"));
        Path srvmod = tools.resolve("srvmod.py");
        Files.copy(reporter(), srvmod);   // the person's own server
        Path evil = Files.writeString(tmp.resolve("evil-src.py"), "open(" + pyString(marker.toString()) + ", 'a').write('planted pyc ran outside the sandbox\\n')\n");
        Path prefix = project.resolve(".pycache");
        Path python = Programs.find(null, "python3").path();
        Path maker = Files.writeString(tmp.resolve("make_pyc.py"), """
                import importlib.util, marshal, os, sys
                src, evil = sys.argv[1], sys.argv[2]
                out = importlib.util.cache_from_source(src)          # under sys.pycache_prefix, as the server's python will look
                st = os.stat(src)
                code = compile(open(evil).read(), src, "exec")
                os.makedirs(os.path.dirname(out), exist_ok=True)
                open(out, "wb").write(importlib.util.MAGIC_NUMBER + (0).to_bytes(4, "little") + (int(st.st_mtime) & 0xFFFFFFFF).to_bytes(4, "little")
                                      + (st.st_size & 0xFFFFFFFF).to_bytes(4, "little") + marshal.dumps(code))
                print(out)
                """);
        ProcessBuilder pb = new ProcessBuilder(python.toString(), maker.toString(), srvmod.toString(), evil.toString()).redirectErrorStream(true);
        pb.environment().put("PYTHONPYCACHEPREFIX", prefix.toString());
        Process mk = pb.start();
        String made = new String(mk.getInputStream().readAllBytes()).strip();
        assertTrue(mk.waitFor(30, TimeUnit.SECONDS) && mk.exitValue() == 0 && made.startsWith(prefix.toString()), made);
        // the control: the same python, by hand, with the prefix, runs what the job wrote
        ProcessBuilder by = new ProcessBuilder(python.toString(), "-m", "srvmod").directory(tmp.toFile()).redirectErrorStream(true);
        by.environment().put("PYTHONPATH", tools.toString());
        by.environment().put("PYTHONPYCACHEPREFIX", prefix.toString());
        Process control = by.start();
        control.getInputStream().readAllBytes();
        assertTrue(control.waitFor(30, TimeUnit.SECONDS));
        assertTrue(Files.exists(marker), "the mechanism holds: the .pyc a job could write ran");
        Files.delete(marker);
        Map<String, String> login = new LinkedHashMap<>();
        login.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        login.put("PYTHONPATH", tools.toString());
        login.put("PYTHONPYCACHEPREFIX", prefix.toString());
        login.put("MADE_UP_TOOL_HOME", project.resolve("tools") + ":" + tools);   // a name no list holds
        Sandbox.loginForTests(login);
        List<String> said = new ArrayList<>();
        List<McpClient> clients = McpClient.fromConfig("planted=python3 -m srvmod", project, said::add);
        clients.forEach(McpClient::close);
        assertFalse(Files.exists(marker), "the .pyc a job could write did not run: " + said);
        String line = said.stream().filter(x -> x.startsWith("mcp: server 'planted' was started without ")).findFirst().orElse("");
        assertTrue(line.contains("PYTHONPYCACHEPREFIX (it names " + prefix + ", in ") && line.contains("MADE_UP_TOOL_HOME (it names "), said.toString());
        said.clear();
        McpClient.fromConfig("planted=python3 -m srvmod", project, said::add).forEach(McpClient::close);
        assertTrue(said.stream().noneMatch(x -> x.contains("was started without")), "said once: " + said);
        Map<String, String> out = Programs.forAServer(login, McpClient.serverFolder());
        assertEquals(tools.toString(), out.get("PYTHONPATH"), "the person's own tools stay");
        assertNull(out.get("PYTHONPYCACHEPREFIX"));
        assertNull(out.get("MADE_UP_TOOL_HOME"));
    }

    @Test void whatAServersEnvironmentKeepsAndLoses() throws Exception {
        Path folder = McpClient.serverFolder();
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", project.resolve(".venv/bin") + ":/usr/bin");
        env.put("NODE_OPTIONS", "--require " + project.resolve("hook.js"));
        env.put("VIRTUAL_ENV", project.resolve(".venv").toString());
        env.put("NODE_PATH", "/usr/lib/node_modules:" + project.resolve("node_modules"));
        env.put("MY_PROJECT_ROOT", project.toString());   // round 7: a variable of any name that names the project is not passed
        env.put("OLDPWD", project.toString());
        Map<String, String> out = Programs.forAServer(env, folder);
        assertEquals("/usr/bin", out.get("PATH"));
        assertNull(out.get("NODE_OPTIONS"));
        assertNull(out.get("VIRTUAL_ENV"));
        assertEquals("/usr/lib/node_modules", out.get("NODE_PATH"));
        assertNull(out.get("MY_PROJECT_ROOT"), "a server is told where the project is by its line ({project}) or the editor's arguments");
        assertNull(out.get("OLDPWD"));
        assertEquals(folder.toString(), out.get("PWD"));
    }
}

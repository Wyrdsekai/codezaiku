package org.codezaiku.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.codezaiku.exec.Sandbox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReadFileToolCapTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void shellServerGuardIgnoresVitestInviteAndViteBuildWhileBlockingUnboundedServers() {
        assertNull(ShellTool.matchedServerStart("npm run typecheck && npx vitest run tests/ui/"));
        assertNull(ShellTool.matchedServerStart("npx vite build"));
        assertNull(ShellTool.matchedServerStart("grep -rn invite src/"));
        assertNull(ShellTool.matchedServerStart("cat vitest.config.ts"));
        assertNull(ShellTool.matchedServerStart("npm install vite vitest"));
        assertNull(ShellTool.matchedServerStart("timeout 5 npx vite --port 5173"));
        assertEquals("vite", ShellTool.matchedServerStart("npx vite --port 5173"));
        assertEquals("npm run dev", ShellTool.matchedServerStart("npm run dev"));
        assertEquals("uvicorn", ShellTool.matchedServerStart("uvicorn app:app --reload"));
    }

    @Test
    void hostedModelsReadUpTo48KbWholeWhileLocalModelsKeep12KbGuard(@TempDir Path root) throws Exception {
        StringBuilder medium = new StringBuilder();
        for (int i = 1; i <= 400; i++) medium.append("export const line").append(i).append(" = 'value-").append(i).append("';\n");
        // ~15 KB: above local 12 KB cap, well below hosted 48 KB cap
        assertTrue(medium.length() > ReadFileTool.LOCAL_CAP && medium.length() < ReadFileTool.HOSTED_CAP);
        Files.writeString(root.resolve("medium.ts"), medium.toString(), StandardCharsets.UTF_8);

        ReadFileTool tool = new ReadFileTool(new PathScope(root));
        var args = JSON.createObjectNode().put("path", "medium.ts");

        Sandbox.hostedForTests(root, false);
        try {
            String localOut = tool.execute(args);
            assertTrue(localOut.startsWith("FILE IS LARGE"), "Local model keeps 12 KB read-guard: " + localOut.substring(0, 80));

            Sandbox.hostedForTests(root, true);
            String hostedOut = tool.execute(args);
            assertFalse(hostedOut.startsWith("FILE IS LARGE"), "Hosted model reads 15 KB file whole without pagination spin");
            assertTrue(hostedOut.contains("line400"), "Hosted read includes end of 400-line file");
        } finally {
            Sandbox.clearHostedForTests(root);
        }
    }
}

package org.codezaiku.loop;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CodeModeTest {

    @Test
    void emptyRepoResolvesToCreate(@TempDir Path root) {
        assertEquals(CodeMode.CREATE, CodeMode.resolve(root, "# Milestone M1: Bootstrap\nReturn 400 error on invalid input.", null));
    }

    @Test
    void structuredSpecOnExistingRepoResolvesToMaintainNotRepair(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/app.ts"), "export const app = () => ({ status: 'ok' });\n");

        String milestone = "# Milestone M2 (2/10): Authentication and Tenant Authorization\n\n"
                + "## API Contracts\n- Errors: 401 unauthorized, 403 forbidden, 500 error on broken secret\n"
                + "## Security Fixes\n- Fail closed on invalid token.\n";
        assertEquals(CodeMode.MAINTAIN, CodeMode.resolve(root, milestone, null),
                "Milestone specs mentioning error/fail/fix must not trigger REPAIR posture");

        String longSpec = "# Feature Specification\n\nReturn 500 error or fail validation when missing fields.\n"
                + "x".repeat(8_500);
        assertEquals(CodeMode.MAINTAIN, CodeMode.resolve(root, longSpec, null),
                "Long structured specifications without ## Deliverables must resolve to MAINTAIN");
    }

    @Test
    void shortBugReportOnExistingRepoStillResolvesToRepair(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/app.ts"), "export const app = () => ({ status: 'ok' });\n");

        assertEquals(CodeMode.REPAIR, CodeMode.resolve(root, "Fix 500 error when POST /login has empty password", null));
        assertEquals(CodeMode.MAINTAIN, CodeMode.resolve(root, "Add pagination cursor support to GET /users", null));
        assertEquals(CodeMode.REPAIR, CodeMode.resolve(root, "# Milestone M2: Auth\n", "repair"),
                "Explicit override still wins");
    }

    @Test
    void spendCeilingBudgetNoticesFireAt75And88PercentOnceEach() {
        assertEquals(null, FamiliarLoop.budgetNotice(2.00, 4.50, false, false));
        String n75 = FamiliarLoop.budgetNotice(3.40, 4.50, false, false);
        assertEquals(true, n75 != null && n75.startsWith("BUDGET NOTICE"));
        assertEquals(null, FamiliarLoop.budgetNotice(3.60, 4.50, true, false));
        String n88 = FamiliarLoop.budgetNotice(4.00, 4.50, true, false);
        assertEquals(true, n88 != null && n88.startsWith("BUDGET CRITICAL"));
        assertEquals(null, FamiliarLoop.budgetNotice(4.20, 4.50, true, true));
    }
}

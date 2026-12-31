package org.codezaiku.analyze;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.drive.SavedModels;
import org.codezaiku.drive.Spend;
import org.codezaiku.exec.Sandbox;
import org.codezaiku.tools.PathScope;
import org.codezaiku.tools.WriteFileTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RebuildSpecTest {

    private static SavedModels.Entry fakeEntry(String name, String drive, String model, double[] prices) {
        return new SavedModels.Entry(name, drive, model, prices, null, 0, "");
    }

    private static Path buildExpressAndCliFixture(Path root) throws Exception {
        Path api = root.resolve("mini-paas");
        Files.createDirectories(api.resolve("src/routes/user"));
        Files.createDirectories(api.resolve("src/routes/login"));
        Files.createDirectories(api.resolve("src/models"));
        Files.createDirectories(api.resolve("src/cli"));
        Files.createDirectories(api.resolve("templates"));

        Files.writeString(api.resolve("package.json"), "{\"name\":\"mini-paas\",\"dependencies\":{\"express\":\"^4.19.0\",\"commander\":\"^12.0.0\"}}\n", StandardCharsets.UTF_8);
        Files.writeString(api.resolve("src/Constants.ts"), """
                export default {
                    apiVersion: 'v2',
                    configFile: '/data/config-store.json'
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(api.resolve("src/app.ts"), """
                import express from 'express'
                import Constants from './Constants'
                import LoginRouter from './routes/login/LoginRouter'
                import UserRouter from './routes/user/UserRouter'
                const app = express()
                const API_PREFIX = '/api/'
                app.use(API_PREFIX + Constants.apiVersion + '/login/', LoginRouter)
                app.use(API_PREFIX + Constants.apiVersion + '/user/', UserRouter)
                export default app
                """, StandardCharsets.UTF_8);
        Files.writeString(api.resolve("src/routes/login/LoginRouter.ts"), """
                import express from 'express'
                const router = express.Router()
                router.post('/', function (req, res) {
                    const fallback = process.env.DEFAULT_PASSWORD ?? 'changeme'
                    res.json({ status: 100, token: 'jwt' })
                })
                export default router
                """, StandardCharsets.UTF_8);
        Files.writeString(api.resolve("src/routes/user/UserRouter.ts"), """
                import express from 'express'
                import AppsRouter from './AppsRouter'
                const router = express.Router()
                router.use(Injector.injectUser())
                router.use('/apps/', AppsRouter)
                export default router
                """, StandardCharsets.UTF_8);
        Files.writeString(api.resolve("src/routes/user/AppsRouter.ts"), """
                import express from 'express'
                const router = express.Router()
                router.post('/:appName/deploy', function (req, res) {
                    res.json({ status: 100, deployed: true })
                })
                router.get('/list', function (req, res) {
                    res.json({ status: 100, apps: [] })
                })
                export default router
                """, StandardCharsets.UTF_8);
        Files.writeString(api.resolve("src/models/IAppDef.ts"), """
                export interface IAppDef {
                    appName: string
                    instanceCount: number
                    hasPersistentData: boolean
                    envVars: { key: string; value: string }[]
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(api.resolve("src/cli/main.ts"), """
                import { Command } from 'commander'
                const program = new Command()
                program
                    .command('deploy')
                    .description('Deploy source archive to remote server')
                    .option('-a, --appName <name>', 'Target application name')
                    .option('-b, --branch <branch>', 'Git branch to deploy')
                """, StandardCharsets.UTF_8);
        Files.writeString(api.resolve("src/cli/login.ts"), """
                export default class Login extends Command {
                    protected command = 'login'
                    protected description = 'Authenticate against a CapRover instance'
                    protected options = [{ name: '-u, --url <url>' }]
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(api.resolve("templates/server-block.ejs"), """
                server {
                    server_name <%- publicDomain %>;
                    location / {
                        proxy_pass http://<%- upstreamName %>:<%- containerPort %>;
                    }
                }
                """, StandardCharsets.UTF_8);
        return api;
    }

    @Test
    void deterministicContractExtractorResolvesNestedExpressMountsSchemasCliTemplatesAndEnv(@TempDir Path dir) throws Exception {
        Path api = buildExpressAndCliFixture(dir);
        RepoScanner.ScanOutput scan = RepoScanner.scanRepo(api, "paas", "mini-paas", null, false, List.of(), false);
        long now = System.currentTimeMillis();
        AnalyzeModel.AnalysisSnapshot snap = StaticExtractor.buildStaticSnapshot(
                "ws-paas", "mini-paas", "snap-1", List.of(scan), StaticExtractor.extract(List.of(scan), false, now),
                List.of(), null, List.of(), now, 1L);

        RebuildSpec.DeterministicSurface surf = RebuildContractExtractor.extract(snap, Map.of("paas", api));

        // 1. Nested Express mounts resolved with string constants + inherited auth propagation
        assertTrue(surf.endpoints().stream().anyMatch(e ->
                        "POST".equals(e.method())
                        && "/api/v2/user/apps/:appName/deploy".equals(e.fullPath())
                        && e.authHint().toLowerCase().contains("injectuser")),
                "Expected resolved authenticated route POST /api/v2/user/apps/:appName/deploy, got: " + surf.endpoints());
        assertTrue(surf.endpoints().stream().anyMatch(e ->
                        "GET".equals(e.method())
                        && "/api/v2/user/apps/list".equals(e.fullPath())
                        && e.authHint().toLowerCase().contains("injectuser")),
                "Expected resolved authenticated route GET /api/v2/user/apps/list, got: " + surf.endpoints());
        assertTrue(surf.endpoints().stream().anyMatch(e ->
                        "POST".equals(e.method())
                        && "/api/v2/login".equals(e.fullPath())
                        && e.authHint().contains("public")),
                "Expected public login route POST /api/v2/login, got: " + surf.endpoints());

        // 2. Non-SQL DTO interface + JSON file-store extracted
        assertTrue(surf.schemas().stream().anyMatch(s ->
                        "IAppDef".equals(s.name()) && "ts-interface".equals(s.kind())
                        && s.fields().stream().anyMatch(f -> f.contains("instanceCount"))),
                "Expected TypeScript interface IAppDef with fields, got: " + surf.schemas());
        assertTrue(surf.schemas().stream().anyMatch(s ->
                        s.name().contains("config-store.json") && "file-store".equals(s.kind())),
                "Expected JSON file-store persistence detection, got: " + surf.schemas());

        // 3. CLI commands & options extracted (both Commander chaining and class-based extends Command)
        assertTrue(surf.cliCommands().stream().anyMatch(c ->
                        "deploy".equals(c.command()) && c.options().size() >= 2),
                "Expected Commander deploy command + options, got: " + surf.cliCommands());
        assertTrue(surf.cliCommands().stream().anyMatch(c ->
                        "login".equals(c.command()) && c.description().contains("Authenticate")),
                "Expected class-based login command, got: " + surf.cliCommands());

        // 4. EJS template + placeholders extracted
        assertTrue(surf.templates().stream().anyMatch(t ->
                        t.path().endsWith("server-block.ejs")
                        && t.placeholders().contains("publicDomain")
                        && t.placeholders().contains("upstreamName")),
                "Expected EJS template placeholders, got: " + surf.templates());

        // 5. Environment variable extracted
        assertTrue(surf.envVars().stream().anyMatch(v -> "DEFAULT_PASSWORD".equals(v.name())),
                "Expected DEFAULT_PASSWORD env var contract, got: " + surf.envVars());
    }

    @Test
    void multiLanguageEndpointAndSchemaExtractionCoversSpringPythonGoAndSql(@TempDir Path dir) throws Exception {
        Path poly = dir.resolve("poly-svc");
        Files.createDirectories(poly.resolve("src/main/java/acme/api"));
        Files.createDirectories(poly.resolve("py"));
        Files.createDirectories(poly.resolve("go"));
        Files.createDirectories(poly.resolve("db"));

        Files.writeString(poly.resolve("src/main/java/acme/api/OrderController.java"), """
                package acme.api;
                @RequestMapping("/v1/orders")
                class OrderController {
                    @PostMapping("/create")
                    void create() {}
                    public record OrderDto(String id, long cents) {}
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(poly.resolve("py/routes.py"), """
                router = APIRouter(prefix="/v1/billing")
                class Invoice(BaseModel):
                    invoice_id: str
                    total: int
                @router.get("/invoices")
                def list_invoices(user=Depends(get_current_user)):
                    return []
                """, StandardCharsets.UTF_8);
        Files.writeString(poly.resolve("go/server.go"), """
                package main
                type Account struct {
                    ID string `json:"id"`
                }
                func setup(r *gin.Engine) {
                    v1 := r.Group("/v1/accounts")
                    v1.GET("/me", handleMe)
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(poly.resolve("db/schema.sql"), "CREATE TABLE IF NOT EXISTS ledger_entries (id TEXT PRIMARY KEY);\n", StandardCharsets.UTF_8);
        Files.createDirectories(poly.resolve("db/migrations"));
        Files.writeString(poly.resolve("db/migrations/0_init.js"), """
                exports.up = function(knex) {
                    return knex.schema.createTable('campaigns', function(table) {
                        table.increments()
                        table.integer('project_id').notNullable()
                        table.string('name', 255).notNullable()
                    })
                }
                """, StandardCharsets.UTF_8);
        Files.createDirectories(poly.resolve("koa/src"));
        Files.writeString(poly.resolve("koa/src/controllers.ts"), """
                import Router from '@koa/router'
                import { adminRouter as CampaignAdmin } from './CampaignController'
                const admin = new Router({ prefix: '/admin' })
                admin.use(authMiddleware)
                register(admin, CampaignAdmin)
                """, StandardCharsets.UTF_8);
        Files.writeString(poly.resolve("koa/src/CampaignController.ts"), """
                import Router from '@koa/router'
                export const adminRouter = new Router<AuthState>({ prefix: '/campaigns' })
                adminRouter.post('/:id/launch', async (ctx) => {})
                """, StandardCharsets.UTF_8);

        RepoScanner.ScanOutput scan = RepoScanner.scanRepo(poly, "poly", "poly-svc", null, false, List.of(), false);
        long now = System.currentTimeMillis();
        AnalyzeModel.AnalysisSnapshot snap = StaticExtractor.buildStaticSnapshot(
                "ws-poly", "poly-svc", "snap-p1", List.of(scan), StaticExtractor.extract(List.of(scan), false, now),
                List.of(), null, List.of(), now, 1L);

        RebuildSpec.DeterministicSurface surf = RebuildContractExtractor.extract(snap, Map.of("poly", poly));
        assertTrue(surf.endpoints().stream().anyMatch(e -> "POST".equals(e.method()) && "/v1/orders/create".equals(e.fullPath())));
        assertTrue(surf.endpoints().stream().anyMatch(e -> "GET".equals(e.method()) && "/v1/billing/invoices".equals(e.fullPath())));
        assertTrue(surf.endpoints().stream().anyMatch(e -> "GET".equals(e.method()) && "/v1/accounts/me".equals(e.fullPath())));
        assertTrue(surf.endpoints().stream().anyMatch(e -> "POST".equals(e.method()) && "/admin/campaigns/:id/launch".equals(e.fullPath())),
                "Expected Koa prefixed + registered route POST /admin/campaigns/:id/launch, got: " + surf.endpoints());
        assertTrue(surf.schemas().stream().anyMatch(s -> "OrderDto".equals(s.name()) && "java-record".equals(s.kind())));
        assertTrue(surf.schemas().stream().anyMatch(s -> "Invoice".equals(s.name()) && "python-model".equals(s.kind())));
        assertTrue(surf.schemas().stream().anyMatch(s -> "Account".equals(s.name()) && "go-struct".equals(s.kind())));
        assertTrue(surf.schemas().stream().anyMatch(s -> "ledger_entries".equals(s.name()) && "sql-table".equals(s.kind())));
        assertTrue(surf.schemas().stream().anyMatch(s -> "campaigns".equals(s.name()) && "sql-table".equals(s.kind())
                        && s.fields().stream().anyMatch(f -> f.contains("project_id"))),
                "Expected Knex createTable('campaigns') with columns, got: " + surf.schemas());
    }

    @Test
    void groundedThreePassRebuildSpecReusesBaseAndLensesSnapsQuotesAndWritesMilestoneBundle(@TempDir Path dir) throws Exception {
        Path api = buildExpressAndCliFixture(dir);
        Path outBundle = dir.resolve("spec-bundle");

        // 1. Create a saved Base snapshot + saved Security Focus Lens (to verify $0 reuse & lens folding!)
        ByteArrayOutputStream baseOut = new ByteArrayOutputStream();
        ByteArrayOutputStream baseErr = new ByteArrayOutputStream();
        int rcBase = AnalyzeCli.run(new String[]{api.toString(), "--depth", "static"},
                new BufferedReader(new StringReader("")),
                new PrintStream(baseOut, true, StandardCharsets.UTF_8),
                new PrintStream(baseErr, true, StandardCharsets.UTF_8),
                false, null);
        assertEquals(0, rcBase, "Static base analyze must succeed: " + baseErr);

        AnalyzeModel.WorkspaceConfig ws = AnalysisStore.findForProject(api);
        assertNotNull(ws);
        AnalyzeModel.FocusLens secLens = new AnalyzeModel.FocusLens(
                "security", "Security & Trust Boundaries", "security", List.of("security"), null,
                System.currentTimeMillis(), ws.latestSnapshotId(), "kimi", 0.11,
                List.of("routes"), List.of("F1"), "Fallback password must be removed.",
                List.of(),
                List.of(new AnalyzeModel.LensRecommendation(
                        "rec:sec_1", 1, "Eliminate default fallback password",
                        "Falls back to changeme", "Require generated bootstrap secret",
                        "Needs one-time init flow", "Low", List.of("routes"), List.of())),
                List.of(), List.of(), false, List.of());
        AnalysisStore.saveLens(ws.workspaceId(), ws.latestSnapshotId(), secLens);

        // 2. Non-interactive `analyze spec` without --yes refuses paid run at $0 (exit code 2)
        ByteArrayOutputStream refuseOut = new ByteArrayOutputStream();
        ByteArrayOutputStream refuseErr = new ByteArrayOutputStream();
        int rcRefuse = AnalyzeCli.run(new String[]{"spec", api.toString()},
                new BufferedReader(new StringReader("")),
                new PrintStream(refuseOut, true, StandardCharsets.UTF_8),
                new PrintStream(refuseErr, true, StandardCharsets.UTF_8),
                false, null);
        assertEquals(2, rcRefuse);
        assertTrue(refuseErr.toString(StandardCharsets.UTF_8).contains("--yes"));

        // 3. `analyze spec --dry-run` succeeds at $0 and reports extracted surface
        ByteArrayOutputStream dryOut = new ByteArrayOutputStream();
        int rcDry = AnalyzeCli.run(new String[]{"spec", api.toString(), "--dry-run", "--target-stack", "Go + React"},
                new BufferedReader(new StringReader("")),
                new PrintStream(dryOut, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                false, null);
        assertEquals(0, rcDry);
        String dryTxt = dryOut.toString(StandardCharsets.UTF_8);
        assertTrue(dryTxt.contains("3 resolved route(s)") && dryTxt.contains("Go + React") && dryTxt.contains("security"),
                "Dry run should show extracted surface, stack, and folded security lens:\n" + dryTxt);

        // 4. Full 3-pass LLM `analyze spec` with mock router verifies lens folding, quote snapping, spend ledger, & milestone bundle!
        SavedModels.Entry kimi = fakeEntry("kimi", "https://openrouter.ai/api/v1", "moonshotai/kimi-k3.1-pro", new double[]{2.0, 10.0, 0.2});
        PreflightEstimator.ModelAssignment assign = PreflightEstimator.resolveModels(
                Map.of("default", kimi), null, null, AnalyzeModel.Optimize.BALANCED);
        AtomicInteger passCalls = new AtomicInteger();
        ModelRouter mockRouter = ModelRouter.forTest(assign, 1_000_000, 1_000_000, (seat, sys, user, maxTok, temp) -> {
            int p = passCalls.incrementAndGet();
            if (p == 1) {
                assertTrue(user.contains("/api/v2/user/apps/:appName/deploy"), "Pass 1 must receive resolved Express path");
                return new ModelRouter.LlmReply("""
                        {
                          "protocolEnvelope": {
                            "authMechanism": "JWT bearer token validated by user middleware",
                            "responseEnvelope": "{ status: number, ... }",
                            "errorConventions": "Non-100 status code + description",
                            "liveEventsProtocol": "none",
                            "concurrencyRules": "Serialize app mutations per namespace"
                          },
                          "apiContracts": [
                            {
                              "method": "POST",
                              "path": "/api/v2/user/apps/:appName/deploy",
                              "auth": "admin-jwt",
                              "summary": "Deploy application archive",
                              "requestSchema": "path: appName, body: multipart archive",
                              "responseSchema": "{ status: 100, deployed: true }",
                              "errorCases": "401 unauthorized, 429 busy",
                              "grounds": [{"file": "mini-paas:src/routes/user/AppsRouter.ts", "from": 3, "to": 4, "quote": "router.post('/:appName/deploy', function (req, res) {"}]
                            }
                          ],
                          "cliContracts": [
                            {
                              "command": "deploy",
                              "flags": "-a/--appName, -b/--branch",
                              "behavior": "Packages source and posts to deploy endpoint",
                              "exitCodes": "0 on success, 1 on failure",
                              "grounds": [{"file": "mini-paas:src/cli/main.ts", "from": 4, "to": 5, "quote": ".command('deploy')"}]
                            }
                          ],
                          "uiSurfaces": []
                        }
                        """, "stop", 5_000, 0, 0, 800, 0.02, kimi.model(), "Wafer");
            }
            if (p == 2) {
                assertTrue(user.contains("Eliminate default fallback password"), "Pass 2 must fold saved security lens recommendations");
                return new ModelRouter.LlmReply("""
                        {
                          "executiveSummary": "Mini-PaaS is a clean container deployment API and CLI.",
                          "targetArchitecture": {
                            "targetStack": "Go + React",
                            "summary": "Single Go binary with atomic JSON config store and nginx renderer.",
                            "targetModules": ["internal/store — atomic config persistence", "internal/api — HTTP routers"],
                            "coreInvariants": ["Never accept hardcoded fallback passwords"],
                            "nonGoals": ["Legacy unauthenticated endpoints"]
                          },
                          "persistenceModels": [
                            {
                              "name": "IAppDef",
                              "storeType": "json-file",
                              "purpose": "Application deployment definitions",
                              "fieldsAndTypes": "appName: string, instanceCount: number, hasPersistentData: boolean",
                              "invariants": "Atomic write-rename on every mutation",
                              "grounds": [{"file": "mini-paas:src/models/IAppDef.ts", "from": 1, "to": 3, "quote": "export interface IAppDef {"}]
                            }
                          ],
                          "runtimeTemplates": [
                            {
                              "name": "server-block.ejs",
                              "kind": "nginx-template",
                              "inputs": "publicDomain, upstreamName, containerPort",
                              "behavior": "Renders reverse-proxy virtual host block",
                              "grounds": [{"file": "mini-paas:templates/server-block.ejs", "from": 2, "to": 3, "quote": "server_name <%- publicDomain %>;"}]
                            }
                          ],
                          "externalBoundaries": [
                            {"system": "Nginx", "protocol": "config reload", "direction": "outbound", "failurePolicy": "validate before reload", "securityNotes": "escape domain names"}
                          ],
                          "hardeningFixes": [
                            {
                              "id": "FIX-01",
                              "severity": "critical",
                              "legacyFlaw": "Hardcoded fallback password 'changeme'",
                              "cleanRoomRequirement": "Generate high-entropy one-time bootstrap secret on first boot",
                              "verificationTest": "Assert login with default password fails on fresh instance",
                              "grounds": [{"file": "mini-paas:src/routes/login/LoginRouter.ts", "from": 4, "to": 4, "quote": "const fallback = process.env.DEFAULT_PASSWORD ?? 'changeme'"}]
                            }
                          ]
                        }
                        """, "stop", 6_000, 0, 0, 900, 0.02, kimi.model(), "Wafer");
            }
            return new ModelRouter.LlmReply("""
                    {
                      "milestones": [
                        {
                          "id": "M1",
                          "slug": "core-store-and-auth",
                          "title": "Build atomic config store and bootstrap auth",
                          "dependsOn": [],
                          "goal": "Persist IAppDef atomically and enforce bootstrap secret auth.",
                          "targetModules": ["internal/store", "internal/auth"],
                          "contractsCovered": ["IAppDef", "POST /api/v2/login"],
                          "hardeningIncluded": ["FIX-01"],
                          "implementationSteps": ["Create Go module", "Implement atomic store", "Add bootstrap secret generator"],
                          "acceptanceTests": ["Fresh boot rejects 'changeme' password with 401", "Concurrent writes preserve JSON integrity"],
                          "doneCriteria": ["go test ./... passes"],
                          "estimatedEffort": "Small (0.5-1d)"
                        },
                        {
                          "id": "M2",
                          "slug": "deploy-api-and-cli",
                          "title": "Implement deploy API, nginx renderer, and CLI",
                          "dependsOn": ["M1"],
                          "goal": "Expose /api/v2/user/apps endpoints and deploy CLI.",
                          "targetModules": ["internal/api", "cmd/cli"],
                          "contractsCovered": ["POST /api/v2/user/apps/:appName/deploy", "deploy CLI"],
                          "hardeningIncluded": [],
                          "implementationSteps": ["Wire authenticated router", "Render nginx server blocks", "Build deploy CLI command"],
                          "acceptanceTests": ["POST /api/v2/user/apps/demo/deploy returns 200 with JWT and 401 without JWT"],
                          "doneCriteria": ["Contract tests pass"],
                          "estimatedEffort": "Medium (1-2d)"
                        }
                      ],
                      "caveats": ["Requires local Nginx binary for full integration tests."]
                    }
                    """, "stop", 4_000, 0, 0, 700, 0.01, kimi.model(), "Wafer");
        });

        int spendBefore = Spend.lines().size();
        ByteArrayOutputStream specOut = new ByteArrayOutputStream();
        ByteArrayOutputStream specErr = new ByteArrayOutputStream();
        int rcSpec = AnalyzeCli.run(
                new String[]{"spec", api.toString(), "--target-stack", "Go + React", "--yes", "--out", outBundle.toString()},
                new BufferedReader(new StringReader("")),
                new PrintStream(specOut, true, StandardCharsets.UTF_8),
                new PrintStream(specErr, true, StandardCharsets.UTF_8),
                false, mockRouter);
        assertEquals(0, rcSpec, "Grounded spec run must succeed: " + specErr);
        assertEquals(3, passCalls.get(), "Exactly 3 LLM passes should run");

        // Verify persisted spec + master MD + milestone files + quote verification + spend ledger!
        RebuildSpec.SpecDocument loaded = AnalysisStore.loadRebuildSpec(ws.workspaceId(), ws.latestSnapshotId());
        assertNotNull(loaded);
        assertEquals("llm-grounded", loaded.mode());
        assertEquals("Go + React", loaded.targetStack());
        assertEquals(List.of("security"), loaded.sourceLensesIncluded());
        assertEquals(5, loaded.totalGrounds());
        assertEquals(5, loaded.verifiedGrounds(), "All 5 legacy citations must snap verbatim");
        assertEquals(2, loaded.milestones().size());

        Path masterMd = outBundle.resolve("REBUILD_SPEC.md");
        Path m1File = outBundle.resolve("milestones/M01-core-store-and-auth.md");
        Path m2File = outBundle.resolve("milestones/M02-deploy-api-and-cli.md");
        assertTrue(Files.isRegularFile(masterMd));
        assertTrue(Files.isRegularFile(outBundle.resolve("rebuild-spec.json")));
        assertTrue(Files.isRegularFile(m1File));
        assertTrue(Files.isRegularFile(m2File));

        String mdContent = Files.readString(masterMd, StandardCharsets.UTF_8);
        assertTrue(mdContent.contains("```mermaid") && mdContent.contains("M1 --> M2"), "Master spec must include Mermaid milestone DAG");
        assertTrue(mdContent.contains("/api/v2/user/apps/:appName/deploy"));
        assertTrue(mdContent.contains("FIX-01"));

        String m1Content = Files.readString(m1File, StandardCharsets.UTF_8);
        assertTrue(m1Content.contains("Generate high-entropy one-time bootstrap secret"), "M1 prompt must inline its referenced FIX-01 hardening requirement");
        assertTrue(m1Content.contains("Fresh boot rejects 'changeme'"));
        assertTrue(m1Content.contains("## Data & Persistence Schemas for This Milestone") && m1Content.contains("IAppDef"),
                "M1 prompt must inline matched persistence models directly so agents don't hunt through rebuild-spec.json");
        assertTrue(m1Content.contains("## Reference DTO & Interface Field Definitions") && m1Content.contains("instanceCount"),
                "M1 prompt must inline matched DTO field definitions directly");

        // 7. WriteFileTool keeps 4 KB cap for local llama.cpp models while permitting up to 64 KB on hosted APIs
        Path writeDir = dir.resolve("write-cap-check");
        Files.createDirectories(writeDir);
        WriteFileTool wTool = new WriteFileTool(new PathScope(writeDir));
        String payload8k = "a".repeat(8_000);
        ObjectMapper om = new ObjectMapper();
        try {
            Sandbox.hostedForTests(writeDir, false);
            String localRes = wTool.execute(om.createObjectNode().put("path", "big.ts").put("content", payload8k));
            assertTrue(localRes.startsWith("ERROR: content too large"), "Local llama.cpp must keep 4 KB write cap: " + localRes);

            Sandbox.hostedForTests(writeDir, true);
            String hostedRes = wTool.execute(om.createObjectNode().put("path", "big.ts").put("content", payload8k));
            assertTrue(hostedRes.startsWith("wrote 8000 chars"), "Hosted model must allow >4 KB writes in one turn: " + hostedRes);
        } finally {
            Sandbox.clearHostedForTests(writeDir);
        }

        List<JsonNode> spendLines = Spend.lines();
        assertTrue(spendLines.size() > spendBefore, "Spec run must record spend ledger entry");

        // 5. `analyze export --format spec` returns the saved REBUILD_SPEC.md cleanly at $0
        ByteArrayOutputStream expOut = new ByteArrayOutputStream();
        int rcExp = AnalyzeCli.run(new String[]{"export", api.toString(), "--format", "spec"},
                new BufferedReader(new StringReader("")),
                new PrintStream(expOut, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                false, null);
        assertEquals(0, rcExp);
        assertTrue(expOut.toString(StandardCharsets.UTF_8).contains("Clean-Room Rebuild Specification"));

        // 6. Existing Base briefing & security lens remain completely intact!
        AnalyzeModel.AnalysisSnapshot unchanged = AnalysisStore.loadSnapshot(ws.workspaceId(), ws.latestSnapshotId());
        assertNotNull(unchanged);
        assertEquals(1, unchanged.lenses().size());
        assertEquals("security", unchanged.lenses().get(0).slug());
        assertTrue(QuestionCatalog.presets().containsKey("rebuild"));
    }

    @Test
    void pass2DigestPreservesTailHardeningFixesAndMilestoneRendererFallsBackWhenRefsEmpty() {
        ObjectMapper om = new ObjectMapper();
        ObjectNode pass2 = om.createObjectNode();
        ArrayNode models = pass2.putArray("persistenceModels");
        for (int i = 0; i < 40; i++) {
            models.addObject()
                    .put("name", "Table_" + i)
                    .put("storeType", "sql-table")
                    .put("purpose", "Detailed persistence record " + i + " " + "x".repeat(900))
                    .put("fieldsAndTypes", "id: int; payload: " + "y".repeat(300));
        }
        ArrayNode fixes = pass2.putArray("hardeningFixes");
        fixes.addObject()
                .put("id", "FIX-29")
                .put("severity", "high")
                .put("legacyFlaw", "Iframe template preview uses allow-same-origin allowing admin XSS")
                .put("cleanRoomRequirement", "Render preview iframe on isolated sandboxed origin without allow-same-origin");

        // Flat pretty JSON exceeds 50 KB — compact per-section digest must still preserve FIX-29 at the end!
        assertTrue(pass2.toPrettyString().length() > 45_000);
        String digest = RebuildSpecRunner.buildPass2DigestForPass3(pass2);
        assertTrue(digest.contains("FIX-29") && digest.contains("allow-same-origin"),
                "Pass 2 digest must never truncate hardeningFixes: " + digest);

        // When a milestone has empty hardeningIncluded, semantic token fallback still inlines matching fixes!
        RebuildSpec.HardeningFix fix = new RebuildSpec.HardeningFix(
                "FIX-29", "high",
                "Iframe template preview uses allow-same-origin enabling admin XSS",
                "Render preview iframe on isolated sandboxed origin without allow-same-origin",
                "Assert script inside preview iframe cannot access admin origin",
                List.of());
        RebuildSpec.BuildMilestone m = new RebuildSpec.BuildMilestone(
                "M9", "react-workspace-preview", "React workspace preview", List.of(),
                "Render template preview inside sandboxed iframe without admin-origin XSS",
                List.of("ui/admin"), List.of("Iframe preview"), List.of(),
                List.of("Sandbox preview iframe"), List.of("Block XSS"), List.of("All tests pass"), "M");
        RebuildSpec.SpecDocument doc = new RebuildSpec.SpecDocument(
                RebuildSpec.SPEC_VERSION, "ws", "demoapp + 1 more", "snap", 0L, "llm-grounded",
                "TS", null, true, "kimi", 0.1, 10L, List.of(), 0, 0, "",
                new RebuildSpec.DeterministicSurface(List.of(), List.of(
                        new RebuildSpec.DataSchemaRecord("r", "NestedVolume", "ts-interface", "src/models/Vol.ts", 1, List.of("containerPath: string"), "")
                ), List.of(), List.of(), List.of()),
                null, List.of(), List.of(), List.of(),
                List.of(new RebuildSpec.PersistenceModel("IframeConfig", "json-file", "Preview config", "volumes: NestedVolume[]", "valid", List.of())),
                List.of(new RebuildSpec.RuntimeTemplateContract("demoapp-cli/Dockerfile", "dockerfile", "cli", "build cli", List.of())),
                List.of(), List.of(fix), null, List.of(m), List.of());

        String md = RebuildSpec.renderMilestoneMarkdown(doc, m, 1, 1);
        assertTrue(md.contains("FIX-29") && md.contains("isolated sandboxed origin"),
                "Milestone with empty hardeningIncluded should semantically inline matched FIX-29: " + md);
        assertTrue(md.contains("NestedVolume") && md.contains("containerPath: string"),
                "Nested DTO referenced inside matched persistenceModel schema must be inlined: " + md);
        assertFalse(md.contains("demoapp-cli/Dockerfile"),
                "Workspace-name token must not falsely pull CLI Dockerfile into unrelated milestone: " + md);
        assertFalse(md.contains("REBUILD_SPEC.md"),
                "Milestone prompt must not cite literal REBUILD_SPEC.md filename that Deliverables treats as a file to write: " + md);
    }

    @Test
    void milestoneInliningPreventsExplicitFixIdAndDeploymentTemplateBleed() {
        RebuildSpec.HardeningFix f1 = new RebuildSpec.HardeningFix("FIX-01", "critical",
                "Broken migration default", "Set access_tokens.revoked default to false in clean baseline", "Run baseline", List.of());
        RebuildSpec.HardeningFix f3 = new RebuildSpec.HardeningFix("FIX-03", "critical",
                "Unsigned provider callback", "Verify raw-body webhook signature before database writes", "Reject unsigned", List.of());
        RebuildSpec.HardeningFix f10 = new RebuildSpec.HardeningFix("FIX-10", "high",
                "Weak admin UI cookie", "Use httpOnly session cookie in React UI", "Verify cookie", List.of());
        RebuildSpec.BuildMilestone m1 = new RebuildSpec.BuildMilestone(
                "M1", "core-config-and-persistence", "Establish validated configuration and persistence baseline", List.of(),
                "Validate worker, mysql, redis environment variables and run Knex database baseline migrations",
                List.of("src/runtime/bootstrap", "src/persistence"), List.of("Env config", "Knex migrations"),
                List.of("FIX-01: clean database baseline default"),
                List.of("Define typed environment configuration for api, worker, mysql, redis"),
                List.of("Run migrations against empty database"), List.of("Migrations pass"), "M");
        RebuildSpec.SpecDocument doc = new RebuildSpec.SpecDocument(
                RebuildSpec.SPEC_VERSION, "ws", "demoapp", "snap", 0L, "llm-grounded",
                "TS", null, true, "kimi", 0.1, 10L, List.of(), 0, 0, "",
                RebuildSpec.DeterministicSurface.empty(), null, List.of(), List.of(), List.of(), List.of(),
                List.of(
                        new RebuildSpec.RuntimeTemplateContract("Nginx SPA and API proxy configuration", "nginx-template", "api:3001", "Serve SPA", List.of()),
                        new RebuildSpec.RuntimeTemplateContract("docker-compose API, worker, UI, MySQL, and Redis orchestration", "config", "DB_*", "Run compose", List.of()),
                        new RebuildSpec.RuntimeTemplateContract("Environment driver and runtime configuration", "config", "DB_*, REDIS_*", "Validate env", List.of())
                ),
                List.of(), List.of(f1, f3, f10), null, List.of(m1), List.of());

        String md = RebuildSpec.renderMilestoneMarkdown(doc, m1, 1, 10);
        assertTrue(md.contains("FIX-01"), "Explicitly included FIX-01 must appear: " + md);
        assertFalse(md.contains("FIX-03"), "Unrelated FIX-03 must NOT bleed into M1 via word overlap: " + md);
        assertFalse(md.contains("FIX-10"), "FIX-10 must NOT match FIX-01 via substring: " + md);
        assertTrue(md.contains("Environment driver and runtime configuration"), "Matching env config template must appear: " + md);
        assertFalse(md.contains("Nginx SPA and API proxy configuration"), "M10 Nginx template must NOT bleed into M1 via 'configuration': " + md);
        assertFalse(md.contains("docker-compose API"), "M10 docker-compose template must NOT bleed into M1 via worker/mysql/redis: " + md);

        // Best-owner assignment when hardeningIncluded is empty across multiple milestones:
        RebuildSpec.BuildMilestone m1Empty = new RebuildSpec.BuildMilestone(
                "M1", "baseline", "Database baseline migration", List.of(),
                "Author clean Knex baseline migration with access_tokens revoked default and rollback tests",
                List.of("src/persistence"), List.of("Migrations"), List.of(),
                List.of("Run clean baseline migration with access_tokens revoked default"),
                List.of("Verify access_tokens revoked default"), List.of("Pass"), "M");
        RebuildSpec.BuildMilestone m2Empty = new RebuildSpec.BuildMilestone(
                "M2", "webhooks", "Provider callback webhooks", List.of("M1"),
                "Verify raw-body webhook signature before any database writes on provider callback endpoints",
                List.of("src/providers"), List.of("Provider callbacks"), List.of(),
                List.of("Verify raw-body webhook signature on every provider callback"),
                List.of("Reject unsigned provider webhook callbacks"), List.of("Pass"), "M");
        RebuildSpec.SpecDocument multiDoc = new RebuildSpec.SpecDocument(
                RebuildSpec.SPEC_VERSION, "ws", "demoapp", "snap", 0L, "llm-grounded",
                "TS", null, true, "kimi", 0.1, 10L, List.of(), 0, 0, "",
                RebuildSpec.DeterministicSurface.empty(), null, List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(f1, f3), null, List.of(m1Empty, m2Empty), List.of());
        String md1 = RebuildSpec.renderMilestoneMarkdown(multiDoc, m1Empty, 1, 2);
        String md2 = RebuildSpec.renderMilestoneMarkdown(multiDoc, m2Empty, 2, 2);
        assertTrue(md1.contains("FIX-01") && !md1.contains("FIX-03"), "M1 owns FIX-01 only, not M2's webhook FIX-03: " + md1);
        assertTrue(md2.contains("FIX-03") && !md2.contains("FIX-01"), "M2 owns FIX-03 only, not M1's baseline FIX-01: " + md2);
    }
}

package org.codezaiku.analyze;

import com.fasterxml.jackson.databind.JsonNode;
import org.codezaiku.exec.Descent;
import org.codezaiku.redact.Redactor;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic {@code $0} Cross-Repo Product Topology &amp; Missing-Repo Discovery Engine.
 *
 * <p>Solves two real multi-repo engineering problems without LLM calls:
 * <ol>
 *   <li><strong>Product Clustering (at once OR over time):</strong> Given repos analyzed days apart
 *       (e.g. {@code A} on Day 1 and {@code B, C, D} on Day 4) or passed together, extracts a compact
 *       {@link AnalyzeModel.RepoFingerprint} per repo (published packages, exposed HTTP/RPC routes,
 *       outbound HTTP/client route calls, Docker Compose / K8s / submodule / manifest links, shared
 *       SQL tables, queue/topic names, service URL env vars, git org, and hashed author keys) and
 *       clusters strongly linked repos into disjoint {@link AnalyzeModel.ProductCluster} products
 *       ({@code A + C} vs {@code B + D}).</li>
 *   <li><strong>Missing-Repo Detection:</strong> Identifies high-precision unresolved internal
 *       product references ({@code E} referenced by {@code B} or {@code D} via relative paths,
 *       compose builds/non-infra images, submodules, same-org packages/registries, or internal
 *       service URLs) while filtering out off-the-shelf third-party infrastructure (Postgres, Redis,
 *       Nginx, Kafka, Node/Python/Java base images, public SaaS APIs).</li>
 * </ol>
 */
public final class ProductTopology {

    private ProductTopology() { }

    /** Minimum link score to place two repos into the same Product cluster automatically. */
    public static final double LINK_THRESHOLD = 0.60;
    public static final double HIGH_CONFIDENCE_THRESHOLD = 0.90;

    private static final int MAX_FILE_READ_BYTES = 128 * 1024;

    // ── Off-the-shelf infrastructure / base images / generic names (NEVER "missing product repos") ──
    private static final Set<String> KNOWN_EXTERNAL_INFRA = Set.of(
            "postgres", "postgresql", "postgis", "pgbouncer", "mysql", "mariadb", "percona", "tidb",
            "sqlite", "cockroach", "cockroachdb", "mssql", "sqlserver", "oracle",
            "redis", "valkey", "memcached", "keydb", "dragonfly",
            "mongo", "mongodb", "mongo-express", "couchdb", "cassandra", "scylladb", "dynamodb",
            "rabbitmq", "kafka", "zookeeper", "redpanda", "nats", "pulsar", "activemq", "mosquitto",
            "elasticsearch", "opensearch", "solr", "meilisearch", "typesense", "qdrant", "milvus", "weaviate",
            "nginx", "caddy", "traefik", "envoy", "haproxy", "apache", "httpd", "varnish", "kong",
            "minio", "localstack", "azurite", "fake-gcs-server", "s3mock",
            "prometheus", "grafana", "loki", "tempo", "jaeger", "zipkin", "otel-collector", "opentelemetry-collector",
            "datadog", "fluentd", "fluent-bit", "logstash", "kibana", "alertmanager", "cadvisor",
            "consul", "etcd", "vault", "nomad", "keycloak", "dex", "authelia", "mailhog", "mailpit",
            "selenium", "playwright", "puppeteer", "chrome", "chromium", "firefox",
            "node", "python", "ruby", "golang", "go", "rust", "openjdk", "eclipse-temurin", "temurin",
            "amazoncorretto", "azul", "zulu", "graalvm", "dotnet", "php", "perl", "elixir", "erlang",
            "alpine", "debian", "ubuntu", "fedora", "centos", "rockylinux", "almalinux", "busybox", "scratch", "distroless",
            "docker", "dind", "registry", "watchtower", "certbot", "netdata", "portainer", "adminer", "pgadmin",
            "db", "database", "cache", "queue", "broker", "proxy", "reverse-proxy", "loadbalancer", "lb", "ingress",
            "localhost", "example", "test", "tests", "app", "api", "web", "server", "client", "service", "worker", "main", "core", "common", "shared", "utils", "util"
    );

    private static final Set<String> GENERIC_TABLES = Set.of(
            "users", "user", "accounts", "account", "items", "item", "events", "event", "logs", "log",
            "sessions", "session", "migrations", "schema_migrations", "alembic_version", "flyway_schema_history",
            "settings", "config", "metadata", "jobs", "tasks", "files", "tokens", "roles", "permissions"
    );

    private static final Set<String> GENERIC_ROUTES = Set.of(
            "/", "/health", "/healthz", "/ready", "/readyz", "/livez", "/status", "/ping", "/metrics",
            "/version", "/info", "/login", "/logout", "/api", "/v1", "/v2", "/api/v1", "/api/v2",
            "/docs", "/openapi.json", "/favicon.ico"
    );

    /** Common single-segment endpoints shared across unrelated apps — never enough alone for leaf-route matching. */
    private static final Set<String> GENERIC_LEAF_ROUTES = Set.of(
            "register", "login", "logout", "signup", "signin", "signout", "profile", "settings", "dashboard",
            "account", "accounts", "password", "passwords", "webhooks", "webhook", "subscribe", "unsubscribe",
            "analytics", "notifications", "templates", "download", "downloads", "callback", "callbacks",
            "authorize", "validate", "refresh", "verify", "sessions", "projects", "messages", "comments",
            "products", "customers", "invoices", "payments", "documents", "uploads", "exports", "imports",
            "reports", "metrics", "status", "health", "search", "config", "configs", "system", "admin",
            "users", "overview", "maintenance", "monitoring", "cluster", "repositories", "current"
    );

    /** Standard frontend/runtime env prefixes that never name a separate backend service repository. */
    private static final Set<String> GENERIC_ENV_PREFIXES = Set.of(
            "react-app", "vite", "next-public", "nuxt-public", "vue-app", "gatsby", "svelte", "expo-public",
            "public", "app", "base", "backend", "frontend", "server", "client", "internal", "external",
            "default", "local", "dev", "prod", "staging", "test", "ci", "node", "web", "site", "host"
    );

    /** Popular open-source frameworks/ecosystems whose `<prefix>-*` packages are public plugins, not internal siblings. */
    private static final Set<String> POPULAR_FRAMEWORK_PREFIXES = Set.of(
            "react", "angular", "flask", "django", "spring", "express", "babel", "eslint", "webpack", "rollup",
            "pytest", "vite", "next", "nuxt", "vue", "svelte", "apollo", "graphql", "docker", "kubernetes",
            "aws", "azure", "google", "stripe", "sentry", "lodash", "axios", "tailwind", "postcss", "prisma",
            "drizzle", "sequelize", "mongoose", "typeorm", "typescript", "javascript", "python", "golang",
            "gradle", "maven", "junit", "jackson", "netty", "jetty", "tomcat", "fastapi", "starlette", "celery"
    );

    private static final Set<String> PUBLIC_HOSTS = Set.of(
            "localhost", "127.0.0.1", "0.0.0.0", "example.com", "example.org", "github.com", "api.github.com",
            "gitlab.com", "npmjs.org", "registry.npmjs.org", "pypi.org", "docker.io", "hub.docker.com",
            "google.com", "googleapis.com", "openai.com", "api.openai.com", "anthropic.com", "api.anthropic.com",
            "openrouter.ai", "stripe.com", "api.stripe.com", "amazonaws.com", "cloudflare.com", "w3.org", "ietf.org",
            "sendgrid.com", "api.sendgrid.com", "twilio.com", "api.twilio.com", "sentry.io", "datadoghq.com",
            "auth0.com", "okta.com", "posthog.com", "mixpanel.com", "segment.io", "segment.com",
            "intercom.io", "intercom.com", "hubspot.com", "zendesk.com", "firebaseio.com", "firebaseapp.com",
            "vercel.app", "vercel.com", "netlify.app", "netlify.com", "supabase.co", "clerk.dev", "clerk.com",
            "algolia.net", "algolianet.com", "pagerduty.com", "launchdarkly.com", "amplitude.com", "plausible.io",
            "mailgun.net", "postmarkapp.com", "resend.com", "slack.com", "discord.com", "cloudinary.com",
            "mux.com", "shopify.com", "paypal.com", "plaid.com", "huggingface.co", "replicate.com"
    );

    /** Known third-party SaaS / cloud vendor prefixes so env vars like SENDGRID_API_URL are never flagged as missing companion repos. */
    private static final Set<String> KNOWN_THIRD_PARTY_SAAS = Set.of(
            "stripe", "sendgrid", "twilio", "sentry", "datadog", "auth0", "okta", "posthog", "mixpanel",
            "segment", "intercom", "hubspot", "zendesk", "firebase", "vercel", "netlify", "supabase", "clerk",
            "algolia", "cloudflare", "cloudfront", "pagerduty", "launchdarkly", "amplitude", "plausible",
            "mailgun", "postmark", "resend", "slack", "discord", "github", "gitlab", "bitbucket", "jira",
            "linear", "notion", "figma", "shopify", "paypal", "braintree", "plaid", "adyen",
            "openai", "anthropic", "openrouter", "huggingface", "replicate", "cohere", "mistral", "groq", "perplexity",
            "aws", "azure", "gcp", "google", "s3", "sqs", "sns", "bedrock",
            "newrelic", "honeycomb", "rollbar", "bugsnag", "logrocket", "fullstory",
            "cloudinary", "mux", "fastly", "akamai", "heroku", "render", "fly", "railway", "digitalocean"
    );

    // ── Deterministic extraction patterns ────────────────────────────────────
    private static final Pattern PKG_JSON_NAME = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern PKG_JSON_DEP = Pattern.compile("\"(@?[a-zA-Z0-9._/-]+)\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern GO_MOD_MODULE = Pattern.compile("(?m)^\\s*module\\s+(\\S+)");
    private static final Pattern GO_MOD_REPLACE = Pattern.compile("(?m)^\\s*replace\\s+(\\S+)\\s*(?:\\S+\\s*)?=>\\s*(\\S+)");
    private static final Pattern GO_MOD_REQ = Pattern.compile("(?m)^\\s*(?:require\\s+)?((?:github\\.com|gitlab\\.com|bitbucket\\.org|codeberg\\.org)/[a-zA-Z0-9._-]+/[a-zA-Z0-9._-]+)");
    private static final Pattern PY_NAME = Pattern.compile("(?m)^\\s*name\\s*=\\s*[\"']([a-zA-Z0-9._-]+)[\"']");
    private static final Pattern GRADLE_ROOT = Pattern.compile("rootProject\\.name\\s*=\\s*[\"']([^\"']+)[\"']");
    private static final Pattern GRADLE_INCLUDE_BUILD = Pattern.compile("includeBuild\\s*\\(\\s*[\"']([^\"']+)[\"']\\s*\\)");
    private static final Pattern POM_GROUP = Pattern.compile("<groupId>\\s*([^<\\s]+)\\s*</groupId>");
    private static final Pattern POM_ARTIFACT = Pattern.compile("<artifactId>\\s*([^<\\s]+)\\s*</artifactId>");
    private static final Pattern CARGO_PATH_DEP = Pattern.compile("([a-zA-Z0-9_-]+)\\s*=\\s*\\{[^}]*path\\s*=\\s*[\"']([^\"']+)[\"']");
    private static final Pattern GITMODULE_URL = Pattern.compile("(?m)^\\s*url\\s*=\\s*(\\S+)");
    private static final Pattern GITMODULE_PATH = Pattern.compile("(?m)^\\s*path\\s*=\\s*(\\S+)");
    private static final Pattern COMPOSE_BUILD = Pattern.compile("(?m)^\\s*(?:build|context)\\s*:\\s*[\"']?(\\.\\.?/[^\\s\"'#]+)[\"']?");
    private static final Pattern COMPOSE_IMAGE = Pattern.compile("(?m)^\\s*image\\s*:\\s*[\"']?([a-zA-Z0-9._/@:-]+)[\"']?");
    private static final Pattern DOCKER_FROM = Pattern.compile("(?im)^\\s*FROM\\s+(?:--platform=\\S+\\s+)?([a-zA-Z0-9._/:-]+)");
    private static final Pattern GHA_USES = Pattern.compile("(?m)^\\s*(?:-\\s*)?uses\\s*:\\s*([a-zA-Z0-9._-]+/[a-zA-Z0-9._-]+)(?:/[^@\\s]+)?@");

    // HTTP client route literals (e.g. fetch('/api/v2/user/...'), axios.post('/v1/orders'), '/api/v2/...')
    private static final Pattern CLIENT_ROUTE_CALL = Pattern.compile(
            "(?:fetch|axios\\.(?:get|post|put|delete|patch|request)|http\\.(?:get|post|put|delete|patch)|request\\.|api(?:Call|Request|Client)?\\.[a-zA-Z]+|fetchApi|sendRequest|postData|getData|url\\s*[:=]|endpoint\\s*[:=]|path\\s*[:=])"
            + "[^\\n;]{0,60}[\"'`](/[a-zA-Z0-9_./:${}-]{4,90})[\"'`]");
    private static final Pattern API_PATH_LITERAL = Pattern.compile("[\"'`](/(?:api|v[0-9]|internal|rpc|graphql|user|admin|auth|apps|webhook)[a-zA-Z0-9_./:${}-]{3,90})[\"'`]");
    private static final Pattern INTERNAL_SVC_URL = Pattern.compile("https?://([a-z][a-z0-9-]{2,40})(?:\\.[a-z0-9-]+\\.svc(?:\\.cluster\\.local)?)?(?::(\\d{2,5}))?(/[a-zA-Z0-9_./-]*)?");
    private static final Pattern SERVICE_ENV_VAR = Pattern.compile("\\b([A-Z][A-Z0-9_]{2,40}_(?:SERVICE|API|BACKEND|FRONTEND|WORKER|SERVER|GATEWAY|GRPC|RPC|DB|DATABASE)_(?:URL|HOST|URI|ENDPOINT|ADDR))\\b");
    private static final Pattern LIVE_EVENTS_CLIENT = Pattern.compile(
            "\\bnew\\s+EventSource\\s*\\(|\\bEventSourcePolyfill\\b|\\b[A-Z][A-Z0-9_]*(?:_SSE|_EVENTS|_WS|_WEBSOCKET|_REALTIME)_(?:URL|HOST|URI|ENDPOINT)\\b|[\"'`]wss?://[^\"'`\\s]+[\"'`]|[\"'`]/[a-zA-Z0-9_/-]*(?:sse|events/stream)[a-zA-Z0-9_/-]*[\"'`]");
    private static final Pattern LIVE_EVENTS_SERVER = Pattern.compile(
            "text/event-stream|\\bSseEmitter\\b|\\bEventSourceResponse\\b|\\bServerSentEvent\\b|\\bWebSocketServer\\b|@ServerEndpoint|\\bws\\.Server\\b|socket\\.io|upgrade\\s*[\"':=]+\\s*[\"']websocket");
    private static final Pattern QUEUE_TOPIC = Pattern.compile(
            "(?:topic|queue|channel|routing_key|exchange|subject)\\s*[:=]\\s*[\"']([a-zA-Z0-9._-]{4,64})[\"']"
            + "|(?:subscribe|publish|sendToQueue|consume|produce)\\s*\\(\\s*[\"']([a-zA-Z0-9._-]{4,64})[\"']");
    private static final Pattern QUEUE_PUBLISH = Pattern.compile(
            "\\b(?:publish|sendToQueue|produce|enqueue|sendMessage|emitEvent)\\s*\\(\\s*[\"']([a-zA-Z0-9._-]{4,64})[\"']");
    private static final Pattern QUEUE_SUBSCRIBE = Pattern.compile(
            "\\b(?:subscribe|consume|onMessage|listenQueue|registerConsumer)\\s*\\(\\s*[\"']([a-zA-Z0-9._-]{4,64})[\"']");
    private static final Set<String> GENERIC_TOPICS = Set.of("default", "events", "messages", "notifications", "updates", "health", "logs");
    private static final Pattern GIT_ORG_HTTPS = Pattern.compile("https?://[^/]+/([^/]+)/([^/.]+)(?:\\.git)?/?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern GIT_ORG_SSH = Pattern.compile("^[a-zA-Z0-9._-]+@[^:]+:([^/]+)/([^/.]+)(?:\\.git)?$");

    /** Complete topology evaluation across all registered + candidate repositories. */
    public record TopologyReport(
            List<AnalyzeModel.ProductCluster> products,
            List<AnalyzeModel.RepoLink> allLinks,
            Map<String, AnalyzeModel.RepoFingerprint> repos
    ) {
        public AnalyzeModel.ProductCluster productForRepo(String repoKey) {
            if (repoKey == null) return null;
            for (AnalyzeModel.ProductCluster pc : products) {
                if (pc.repoKeys().contains(repoKey)) return pc;
            }
            return null;
        }
    }

    /** Stable cross-workspace key identifying a single repository (git root commit SHA + remote URL, or normalized path). */
    public static String repoKeyFor(AnalyzeModel.RepoRef ref) {
        if (ref == null) return "unknown";
        boolean hasRoot = ref.rootCommitSha() != null && !ref.rootCommitSha().isBlank();
        boolean hasUrl = ref.remoteUrl() != null && !ref.remoteUrl().isBlank();
        if (hasRoot && hasUrl) {
            return AnalysisStore.slugify(ref.name()) + "-"
                    + AnalyzeGit.shortSha(ref.rootCommitSha() + "|" + AnalyzeGit.canonicalUrlSlug(ref.remoteUrl()));
        }
        if (hasRoot) {
            return AnalysisStore.slugify(ref.name()) + "-" + AnalyzeGit.shortSha(ref.rootCommitSha());
        }
        if (hasUrl) {
            return AnalysisStore.slugify(ref.name()) + "-" + AnalyzeGit.shortSha(AnalyzeGit.canonicalUrlSlug(ref.remoteUrl()));
        }
        String normPath = ref.rootPath() == null ? ref.name() : ref.rootPath().replace('\\', '/').toLowerCase(Locale.ROOT);
        return AnalysisStore.slugify(ref.name()) + "-" + AnalyzeGit.shortSha(normPath);
    }

    /** Extracts git organization / owner slug from a sanitized HTTPS or SSH git URL, or {@code ""} if none. */
    public static String extractGitOrg(String remoteUrl) {
        if (remoteUrl == null || remoteUrl.isBlank()) return "";
        String clean = AnalyzeGit.sanitizeUrl(remoteUrl).strip();
        Matcher mh = GIT_ORG_HTTPS.matcher(clean);
        if (mh.find()) return mh.group(1).toLowerCase(Locale.ROOT);
        Matcher ms = GIT_ORG_SSH.matcher(clean);
        if (ms.find()) return ms.group(1).toLowerCase(Locale.ROOT);
        return "";
    }

    /**
     * Extracts a deterministic {@code $0} {@link AnalyzeModel.RepoFingerprint} for one scanned repo
     * strictly through {@link Descent#textIn} (zero raw {@code Files.*} calls).
     */
    public static AnalyzeModel.RepoFingerprint extractFingerprint(
            RepoScanner.ScanOutput scan,
            AnalyzeModel.AnalysisSnapshot snapshot,
            List<AnalyzeModel.GitCommitEvent> gitEvents) {

        AnalyzeModel.RepoRef ref = scan.repo();
        Path root = Path.of(ref.rootPath());
        String gitOrg = extractGitOrg(ref.remoteUrl());

        Set<String> packageNames = new LinkedHashSet<>();
        packageNames.add(ref.name().toLowerCase(Locale.ROOT));
        String slug = AnalysisStore.slugify(ref.name());
        if (!slug.isBlank()) packageNames.add(slug);

        Set<String> exposedRoutes = new LinkedHashSet<>();
        if (snapshot != null && snapshot.doors() != null) {
            for (AnalyzeModel.StaticDoor d : snapshot.doors()) {
                if ("http".equals(d.kind()) && (d.repoId() == null || d.repoId().equals(ref.id()))) {
                    String nr = normalizeRoute(d.name());
                    if (isMeaningfulRoute(nr)) exposedRoutes.add(nr);
                }
            }
        }

        Set<String> tables = new LinkedHashSet<>();
        if (snapshot != null && snapshot.tables() != null) {
            for (AnalyzeModel.StaticTable t : snapshot.tables()) {
                if (t.repoId() == null || t.repoId().equals(ref.id())) {
                    String tn = t.name().strip().toLowerCase(Locale.ROOT);
                    if (tn.length() >= 3) tables.add(tn);
                }
            }
        }

        Set<String> calledRoutes = new LinkedHashSet<>();
        Set<String> topics = new LinkedHashSet<>();
        Set<String> publishedTopics = new LinkedHashSet<>();
        Set<String> subscribedTopics = new LinkedHashSet<>();
        Set<String> envVars = new LinkedHashSet<>();
        List<AnalyzeModel.OutboundRef> outRefs = new ArrayList<>();
        Set<String> seenOutKeys = new HashSet<>();
        boolean hasInfraFiles = false;
        boolean[] liveFlags = new boolean[2]; // [0]=usesLiveEvents, [1]=hasLiveEventsServer

        for (AnalyzeModel.ScannedFile sf : scan.files()) {
            if (sf.category() == AnalyzeModel.FileCategory.EXCLUDED || sf.category() == AnalyzeModel.FileCategory.LOCKFILE) continue;
            if (sf.category() == AnalyzeModel.FileCategory.TEST) continue;
            String rel = sf.relPath();
            String lowerName = Path.of(rel).getFileName().toString().toLowerCase(Locale.ROOT);
            if (sf.category() == AnalyzeModel.FileCategory.INFRA
                    || lowerName.equals("dockerfile") || lowerName.startsWith("dockerfile.")
                    || lowerName.contains("docker-compose") || lowerName.equals("compose.yml") || lowerName.equals("compose.yaml")
                    || lowerName.endsWith(".tf")) {
                hasInfraFiles = true;
            }
            String txt = Descent.textIn(root, root.resolve(sf.relPath()), MAX_FILE_READ_BYTES);
            if (txt == null || txt.isBlank()) continue;

            // 1. Manifests, submodules, Dockerfiles, Compose, K8s, CI
            if (lowerName.equals("package.json")) {
                extractPackageJson(rel, txt, ref.name(), gitOrg, packageNames, outRefs, seenOutKeys);
            } else if (lowerName.equals("go.mod")) {
                extractGoMod(rel, txt, gitOrg, packageNames, outRefs, seenOutKeys);
            } else if (lowerName.equals("pyproject.toml") || lowerName.equals("cargo.toml")) {
                extractPyOrCargo(rel, lowerName, txt, packageNames, outRefs, seenOutKeys);
            } else if (lowerName.equals("pom.xml")) {
                extractPomXml(txt, packageNames);
            } else if (lowerName.equals("settings.gradle") || lowerName.equals("settings.gradle.kts")) {
                extractGradleSettings(rel, txt, packageNames, outRefs, seenOutKeys);
            } else if (lowerName.equals(".gitmodules")) {
                extractGitmodules(rel, txt, outRefs, seenOutKeys);
            } else if (lowerName.contains("docker-compose") || lowerName.equals("compose.yml") || lowerName.equals("compose.yaml")) {
                extractCompose(rel, txt, gitOrg, outRefs, seenOutKeys);
            } else if (lowerName.equals("dockerfile") || lowerName.startsWith("dockerfile.")) {
                extractDockerfile(rel, txt, gitOrg, outRefs, seenOutKeys);
            } else if (rel.toLowerCase(Locale.ROOT).startsWith(".github/workflows/")) {
                extractGha(rel, txt, gitOrg, outRefs, seenOutKeys);
            } else if ((lowerName.endsWith(".yml") || lowerName.endsWith(".yaml"))
                    && (txt.contains("kind: Deployment") || txt.contains("kind: StatefulSet") || txt.contains("kind: Service"))) {
                hasInfraFiles = true;
                extractK8s(rel, txt, gitOrg, outRefs, seenOutKeys);
            }

            // 2. Source code & infra: outbound HTTP route calls, internal service URLs, env vars, queue topics
            if (sf.category() == AnalyzeModel.FileCategory.CODE || sf.category() == AnalyzeModel.FileCategory.INFRA
                    || sf.category() == AnalyzeModel.FileCategory.CONFIG) {
                extractCodeSignals(rel, txt, exposedRoutes, calledRoutes, topics, publishedTopics, subscribedTopics, envVars, outRefs, seenOutKeys, liveFlags);
            }
        }

        // 3. Top hashed author keys from git history (zero PII)
        Map<String, Integer> authorFreq = new HashMap<>();
        if (gitEvents != null) {
            for (AnalyzeModel.GitCommitEvent ev : gitEvents) {
                if (ev.authorKey() != null && !ev.authorKey().isBlank()) {
                    authorFreq.merge(ev.authorKey(), 1, Integer::sum);
                }
            }
        }
        List<String> topAuthors = authorFreq.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(12)
                .map(Map.Entry::getKey)
                .toList();

        // Remove self-exposed routes from calledRoutes (only keep outbound calls not already served locally)
        calledRoutes.removeAll(exposedRoutes);

        String wsId = snapshot == null ? "" : snapshot.manifest().workspaceId();
        String snapId = snapshot == null ? "" : snapshot.manifest().snapshotId();
        long analyzedMs = snapshot == null ? System.currentTimeMillis() : snapshot.manifest().createdMs();
        String depth = snapshot == null ? "static" : snapshot.manifest().depth();

        return new AnalyzeModel.RepoFingerprint(
                repoKeyFor(ref),
                ref.id(),
                wsId,
                snapId,
                ref.name(),
                ref.rootPath(),
                ref.remoteUrl(),
                gitOrg,
                ref.rootCommitSha(),
                ref.commitSha(),
                analyzedMs,
                depth,
                limitList(packageNames, 24),
                limitList(exposedRoutes, 120),
                limitList(calledRoutes, 120),
                limitList(tables, 80),
                limitList(topics, 40),
                limitList(envVars, 40),
                topAuthors,
                outRefs.size() > 80 ? List.copyOf(outRefs.subList(0, 80)) : List.copyOf(outRefs),
                limitList(publishedTopics, 40),
                limitList(subscribedTopics, 40),
                hasInfraFiles,
                liveFlags[0],
                liveFlags[1]
        );
    }

    /**
     * Evaluates cross-repo product topology across all supplied repositories, applying any user
     * overrides ({@code link} / {@code unlink} / {@code ignore-missing}) from {@code registry}.
     * Pure except for checking optional local sibling folders for missing repo hints.
     */
    public static TopologyReport analyze(
            Collection<AnalyzeModel.RepoFingerprint> repoCollection,
            List<AnalyzeModel.ProductOverride> overrides,
            Collection<String> ignoredMissing,
            Map<String, String> stitchedByMemberKeySet) {

        Map<String, AnalyzeModel.RepoFingerprint> byKey = new LinkedHashMap<>();
        if (repoCollection != null) {
            for (AnalyzeModel.RepoFingerprint fp : repoCollection) {
                if (fp != null && fp.repoKey() != null) byKey.put(fp.repoKey(), fp);
            }
        }
        List<AnalyzeModel.RepoFingerprint> list = new ArrayList<>(byKey.values());
        list.sort(Comparator.comparing(AnalyzeModel.RepoFingerprint::name, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(AnalyzeModel.RepoFingerprint::repoKey));

        Set<String> forcedPairs = new HashSet<>();
        Set<String> forbiddenPairs = new HashSet<>();
        Map<String, String> customProductNames = new HashMap<>();
        if (overrides != null) {
            for (AnalyzeModel.ProductOverride ov : overrides) {
                if (ov == null || ov.repoA() == null || ov.repoB() == null) continue;
                String a = resolveRepoKey(ov.repoA(), byKey);
                String b = resolveRepoKey(ov.repoB(), byKey);
                if (a == null || b == null || a.equals(b)) continue;
                String pk = pairKey(a, b);
                if ("link".equalsIgnoreCase(ov.kind())) {
                    forcedPairs.add(pk);
                    forbiddenPairs.remove(pk);
                    if (ov.productName() != null && !ov.productName().isBlank()) {
                        customProductNames.put(pk, ov.productName().strip());
                    }
                } else if ("unlink".equalsIgnoreCase(ov.kind())) {
                    forbiddenPairs.add(pk);
                    forcedPairs.remove(pk);
                }
            }
        }

        // 1. Score all repo pairs deterministically
        List<AnalyzeModel.RepoLink> allLinks = new ArrayList<>();
        Map<String, Set<String>> adj = new LinkedHashMap<>();
        for (AnalyzeModel.RepoFingerprint fp : list) adj.put(fp.repoKey(), new LinkedHashSet<>());

        for (int i = 0; i < list.size(); i++) {
            for (int j = i + 1; j < list.size(); j++) {
                AnalyzeModel.RepoFingerprint a = list.get(i);
                AnalyzeModel.RepoFingerprint b = list.get(j);
                String pk = pairKey(a.repoKey(), b.repoKey());
                if (forbiddenPairs.contains(pk)) continue;

                AnalyzeModel.RepoLink link = scorePair(a, b, forcedPairs.contains(pk));
                if (link != null && (link.score() >= LINK_THRESHOLD || forcedPairs.contains(pk))) {
                    allLinks.add(link);
                    adj.get(a.repoKey()).add(b.repoKey());
                    adj.get(b.repoKey()).add(a.repoKey());
                }
            }
        }

        // 2. Connected components -> disjoint ProductClusters
        Set<String> ignoredLower = new HashSet<>();
        if (ignoredMissing != null) {
            for (String s : ignoredMissing) if (s != null && !s.isBlank()) ignoredLower.add(normalizeTargetName(s));
        }

        Set<String> visited = new HashSet<>();
        List<AnalyzeModel.ProductCluster> products = new ArrayList<>();
        for (AnalyzeModel.RepoFingerprint seed : list) {
            if (!visited.add(seed.repoKey())) continue;
            List<String> members = new ArrayList<>();
            Queue<String> q = new ArrayDeque<>();
            q.add(seed.repoKey());
            while (!q.isEmpty()) {
                String cur = q.poll();
                members.add(cur);
                for (String nb : adj.getOrDefault(cur, Set.of())) {
                    if (visited.add(nb)) q.add(nb);
                }
            }
            Collections.sort(members);
            Set<String> memberSet = new HashSet<>(members);

            List<AnalyzeModel.RepoLink> clusterLinks = new ArrayList<>();
            boolean userDefined = false;
            String customName = null;
            for (AnalyzeModel.RepoLink lk : allLinks) {
                if (memberSet.contains(lk.fromRepoKey()) && memberSet.contains(lk.toRepoKey())) {
                    clusterLinks.add(lk);
                    String pk = pairKey(lk.fromRepoKey(), lk.toRepoKey());
                    if (forcedPairs.contains(pk)) {
                        userDefined = true;
                        if (customProductNames.containsKey(pk)) customName = customProductNames.get(pk);
                    }
                }
            }

            List<AnalyzeModel.RepoFingerprint> memberFps = members.stream().map(byKey::get).toList();
            List<AnalyzeModel.MissingRepoCandidate> missing = detectMissingRepos(memberFps, byKey, ignoredLower);

            Set<String> wsIds = new LinkedHashSet<>();
            long latestMs = 0L;
            for (AnalyzeModel.RepoFingerprint fp : memberFps) {
                if (fp.workspaceId() != null && !fp.workspaceId().isBlank()) wsIds.add(fp.workspaceId());
                if (fp.analyzedMs() > latestMs) latestMs = fp.analyzedMs();
            }

            String productName = customName != null ? customName : inferProductName(memberFps);
            String productId = "prod-" + AnalyzeGit.shortSha(String.join("|", members));
            String stitchedWs = stitchedByMemberKeySet == null ? null : stitchedByMemberKeySet.get(String.join("|", members));

            products.add(new AnalyzeModel.ProductCluster(
                    productId, productName, members, new ArrayList<>(wsIds),
                    clusterLinks, missing, userDefined, stitchedWs, latestMs));
        }

        // Order multi-repo products & products with missing repos first
        products.sort(Comparator
                .comparingInt((AnalyzeModel.ProductCluster p) -> p.repoKeys().size()).reversed()
                .thenComparing(Comparator.comparingInt((AnalyzeModel.ProductCluster p) -> p.missingRepos().size()).reversed())
                .thenComparing(AnalyzeModel.ProductCluster::name, String.CASE_INSENSITIVE_ORDER));

        return new TopologyReport(products, allLinks, byKey);
    }

    /** Scores technical evidence linking two repositories (symmetric, pure, $0). */
    public static AnalyzeModel.RepoLink scorePair(
            AnalyzeModel.RepoFingerprint a,
            AnalyzeModel.RepoFingerprint b,
            boolean userForced) {

        List<AnalyzeModel.RepoLinkEvidence> ev = new ArrayList<>();
        double score = 0.0;

        if (userForced) {
            ev.add(new AnalyzeModel.RepoLinkEvidence("user-link", "Explicitly linked by user override", 1.0));
            score += 1.0;
        }

        // 1. Direct manifest / compose / submodule / package / CI references (A -> B or B -> A)
        double manifestScore = 0.0;
        manifestScore += collectManifestMatches(a, b, ev);
        manifestScore += collectManifestMatches(b, a, ev);
        score += Math.min(1.5, manifestScore);

        // 2. Exposed HTTP routes ↔ outbound HTTP client calls (Frontend/CLI -> Backend!)
        List<String> aCallsB = matchRoutes(a.calledRoutes(), b.exposedRoutes());
        List<String> bCallsA = matchRoutes(b.calledRoutes(), a.exposedRoutes());
        int totalRouteMatches = aCallsB.size() + bCallsA.size();
        if (totalRouteMatches > 0) {
            double rw = totalRouteMatches >= 3 ? 1.05 : (totalRouteMatches == 2 ? 0.80 : (hasDeepRoute(aCallsB, bCallsA) ? 0.65 : 0.35));
            score += rw;
            List<String> sample = new ArrayList<>();
            for (String r : aCallsB) if (sample.size() < 4) sample.add(a.name() + "→" + b.name() + " " + r);
            for (String r : bCallsA) if (sample.size() < 4) sample.add(b.name() + "→" + a.name() + " " + r);
            ev.add(new AnalyzeModel.RepoLinkEvidence("http-contract",
                    totalRouteMatches + " shared HTTP route(s): " + String.join(", ", sample), rw));
        }

        // 2b. Shared consumed backend API routes (two clients like frontend + CLI calling the same specific backend API!)
        List<String> sharedCalled = matchSharedConsumedRoutes(a.calledRoutes(), b.calledRoutes());
        if (sharedCalled.size() >= 2) {
            double cw = sharedCalled.size() >= 3 ? 0.75 : 0.55;
            score += cw;
            ev.add(new AnalyzeModel.RepoLinkEvidence("shared-consumed-api",
                    sharedCalled.size() + " shared consumed backend route(s): "
                            + String.join(", ", sharedCalled.subList(0, Math.min(4, sharedCalled.size()))), cw));
        }

        // 3. Shared SQL / ORM tables (filtering out generic single-word tables like "users"/"logs")
        List<String> sharedTables = intersectNonGeneric(a.tables(), b.tables(), GENERIC_TABLES);
        if (!sharedTables.isEmpty()) {
            boolean specific = sharedTables.size() >= 2 || sharedTables.stream().anyMatch(t -> t.contains("_") && t.length() >= 8);
            double tw = sharedTables.size() >= 3 ? 0.85 : (specific ? 0.65 : 0.30);
            score += tw;
            ev.add(new AnalyzeModel.RepoLinkEvidence("shared-tables",
                    sharedTables.size() + " shared table(s): " + String.join(", ", sharedTables.subList(0, Math.min(4, sharedTables.size()))), tw));
        }

        // 4. Shared queue / event topics
        List<String> sharedTopics = intersectNonGeneric(a.topics(), b.topics(), Set.of("default", "events", "messages", "notifications"));
        if (!sharedTopics.isEmpty()) {
            double qw = Math.min(0.90, 0.65 + 0.15 * (sharedTopics.size() - 1));
            score += qw;
            ev.add(new AnalyzeModel.RepoLinkEvidence("shared-topics",
                    sharedTopics.size() + " shared queue/topic(s): " + String.join(", ", sharedTopics.subList(0, Math.min(4, sharedTopics.size()))), qw));
        }

        // 5. Service URL env-var match (e.g. A uses BILLING_API_URL and B is named billing / billing-api)
        double envScore = collectEnvMatches(a, b, ev) + collectEnvMatches(b, a, ev);
        score += Math.min(0.80, envScore);

        // 6. Corroborators: shared git org + shared product prefix (e.g. caprover / caprover-cli / caprover-frontend)
        boolean sameOrg = a.gitOrg() != null && !a.gitOrg().isBlank() && a.gitOrg().equalsIgnoreCase(b.gitOrg());
        boolean strongNamePrefix = sharesProductPrefix(a.name(), b.name());
        if (sameOrg && strongNamePrefix) {
            double nw = 0.55;
            score += nw;
            ev.add(new AnalyzeModel.RepoLinkEvidence("org-product-family",
                    "Same git org (" + a.gitOrg() + ") & shared product prefix (" + a.name() + " / " + b.name() + ")", nw));
        } else if (strongNamePrefix && score > 0.0) {
            score += 0.25;
            ev.add(new AnalyzeModel.RepoLinkEvidence("name-family",
                    "Shared product naming family (" + a.name() + " / " + b.name() + ")", 0.25));
        }

        // Maintainer overlap stats (used only as corroborator, never alone!)
        int authorOverlap = 0;
        boolean leadOverlap = false;
        double authorJaccard = 0.0;
        if (a.authorKeys() != null && !a.authorKeys().isEmpty()
                && b.authorKeys() != null && !b.authorKeys().isEmpty()) {
            Set<String> sa = new HashSet<>(a.authorKeys());
            for (String k : b.authorKeys()) if (sa.contains(k)) authorOverlap++;
            authorJaccard = (double) authorOverlap / Math.max(1, sa.size() + b.authorKeys().size() - authorOverlap);
            int topA = Math.min(3, a.authorKeys().size());
            int topB = Math.min(3, b.authorKeys().size());
            for (int i = 0; i < topA && !leadOverlap; i++) {
                for (int j = 0; j < topB; j++) {
                    if (a.authorKeys().get(i).equals(b.authorKeys().get(j))) {
                        leadOverlap = true;
                        break;
                    }
                }
            }
        }

        // Shared git root commit (repos split from the same monorepo/history) — requires org/prefix/maintainer corroboration
        boolean sameRootCommit = a.rootCommitSha() != null && !a.rootCommitSha().isBlank()
                && a.rootCommitSha().equals(b.rootCommitSha())
                && !a.repoKey().equals(b.repoKey());
        if (sameRootCommit && (sameOrg || strongNamePrefix || leadOverlap || authorOverlap >= 2)) {
            double gw = 0.35;
            score += gw;
            ev.add(new AnalyzeModel.RepoLinkEvidence("shared-git-ancestry",
                    "Shared git root commit (" + AnalyzeGit.shortSha(a.rootCommitSha()) + ") from split repository history", gw));
        }

        // Hashed author overlap — strictly a corroborator when another technical/family link already exists!
        if (score > 0.0 && (leadOverlap || authorOverlap >= 2 || (authorOverlap >= 1 && authorJaccard >= 0.20))) {
            double aw = (leadOverlap || authorOverlap >= 2) ? 0.20 : 0.15;
            score += aw;
            ev.add(new AnalyzeModel.RepoLinkEvidence("shared-maintainers",
                    authorOverlap + " shared committer key(s)" + (leadOverlap ? " (incl. primary maintainer)" : ""), aw));
        }

        if (ev.isEmpty()) return null;
        double rounded = Math.round(score * 100.0) / 100.0;
        String conf = rounded >= HIGH_CONFIDENCE_THRESHOLD ? "high" : (rounded >= LINK_THRESHOLD ? "medium" : "low");
        return new AnalyzeModel.RepoLink(a.repoKey(), b.repoKey(), rounded, conf, ev);
    }

    /** Detects unresolved internal sibling repos referenced by members of {@code clusterMembers}. */
    static List<AnalyzeModel.MissingRepoCandidate> detectMissingRepos(
            List<AnalyzeModel.RepoFingerprint> clusterMembers,
            Map<String, AnalyzeModel.RepoFingerprint> allKnownRepos,
            Set<String> ignoredLower) {

        // Build full set of identifiers satisfied by repos already in this cluster
        Set<String> satisfied = new HashSet<>();
        Set<String> clusterOrgs = new HashSet<>();
        List<Path> memberRoots = new ArrayList<>();
        for (AnalyzeModel.RepoFingerprint fp : clusterMembers) {
            addRepoIdentifiers(fp, satisfied);
            if (fp.gitOrg() != null && !fp.gitOrg().isBlank()) clusterOrgs.add(fp.gitOrg().toLowerCase(Locale.ROOT));
            if (fp.rootPath() != null && !fp.rootPath().isBlank()) {
                try { memberRoots.add(Path.of(fp.rootPath()).toAbsolutePath().normalize()); } catch (RuntimeException ignored) { }
            }
        }

        // Accumulate unresolved internal references by normalized target name
        record Accum(String displayName, Set<String> refBy, List<String> reasons,
                     Set<String> strongKinds, Set<String> allKinds, String[] localHint, String[] remoteHint) { }
        Map<String, Accum> byTarget = new LinkedHashMap<>();

        for (AnalyzeModel.RepoFingerprint fp : clusterMembers) {
            if (fp.outboundRefs() == null) continue;
            for (AnalyzeModel.OutboundRef ref : fp.outboundRefs()) {
                if (!ref.internalHint()) continue;
                String norm = normalizeTargetName(ref.target());
                if (norm.length() < 2) continue;
                if (isKnownExternalInfra(norm) || satisfied.contains(norm) || matchesAnyIdentifier(norm, satisfied)) continue;

                // Also check if relative path resolves directly to a cluster member's root directory
                String localCandidate = resolveLocalSiblingCandidate(fp, ref, memberRoots);
                if (localCandidate != null && matchesClusterRoot(localCandidate, memberRoots)) continue;

                Accum acc = byTarget.computeIfAbsent(norm, k -> new Accum(
                        cleanDisplayTarget(ref.target()), new LinkedHashSet<>(), new ArrayList<>(),
                        new HashSet<>(), new HashSet<>(), new String[]{null}, new String[]{null}));
                acc.refBy().add(fp.name());
                acc.allKinds().add(ref.kind());
                String reason = fp.name() + " (" + ref.file() + (ref.line() > 0 ? ":" + ref.line() : "") + "): " + ref.kind() + " → " + ref.detail();
                if (acc.reasons().size() < 6 && !acc.reasons().contains(reason)) acc.reasons().add(reason);
                if (Set.of("compose-build", "submodule", "package-dep", "ci-workflow").contains(ref.kind())) {
                    acc.strongKinds().add(ref.kind());
                }
                if (acc.localHint()[0] == null && localCandidate != null) acc.localHint()[0] = localCandidate;
                if (acc.remoteHint()[0] == null && ref.detail() != null) {
                    String extracted = extractRemoteUrlHint(ref.detail());
                    if (extracted != null) acc.remoteHint()[0] = extracted;
                }
            }
        }

        List<AnalyzeModel.MissingRepoCandidate> out = new ArrayList<>();
        for (Map.Entry<String, Accum> e : byTarget.entrySet()) {
            String norm = e.getKey();
            Accum acc = e.getValue();
            boolean isIgnored = ignoredLower.contains(norm);
            boolean high = !acc.strongKinds().isEmpty() || acc.refBy().size() >= 2 || acc.localHint()[0] != null;
            boolean explicitEnvService = acc.allKinds().contains("env-service-url");
            // Skip single low-signal hits unless strong kind, explicit service env var, multi-repo corroborated, or found locally
            if (!high && !explicitEnvService && acc.reasons().size() < 2) continue;

            // Check if it was actually analyzed in ANOTHER cluster (already known under allKnownRepos)?
            boolean alreadyAnalyzedElsewhere = false;
            for (AnalyzeModel.RepoFingerprint other : allKnownRepos.values()) {
                Set<String> ids = new HashSet<>();
                addRepoIdentifiers(other, ids);
                if (ids.contains(norm)) { alreadyAnalyzedElsewhere = true; break; }
            }
            if (alreadyAnalyzedElsewhere) continue;

            out.add(new AnalyzeModel.MissingRepoCandidate(
                    acc.displayName(),
                    high ? "high" : "medium",
                    new ArrayList<>(acc.refBy()),
                    acc.reasons(),
                    acc.localHint()[0],
                    acc.remoteHint()[0],
                    isIgnored
            ));
        }

        // Inferred companion-repo roles from structural boundary gaps (unconsumed published topics & missing IaC)
        Set<String> allClusterSubscribed = new HashSet<>();
        Map<String, Set<String>> publishersByTopic = new LinkedHashMap<>();
        boolean anyInfra = false;
        boolean anyBackendSurface = false;
        List<String> memberNames = new ArrayList<>();
        for (AnalyzeModel.RepoFingerprint fp : clusterMembers) {
            memberNames.add(fp.name());
            if (fp.hasInfraFiles()) anyInfra = true;
            if ((fp.exposedRoutes() != null && !fp.exposedRoutes().isEmpty())
                    || (fp.tables() != null && !fp.tables().isEmpty())) {
                anyBackendSurface = true;
            }
            if (fp.subscribedTopics() != null) allClusterSubscribed.addAll(fp.subscribedTopics());
            if (fp.publishedTopics() != null) {
                for (String t : fp.publishedTopics()) {
                    if (!GENERIC_TOPICS.contains(t) && t.length() >= 5) {
                        publishersByTopic.computeIfAbsent(t, k -> new LinkedHashSet<>()).add(fp.name());
                    }
                }
            }
        }
        // Check if another repo outside this cluster already subscribes to avoid duplicate hints
        for (AnalyzeModel.RepoFingerprint other : allKnownRepos.values()) {
            if (other.subscribedTopics() != null) allClusterSubscribed.addAll(other.subscribedTopics());
        }
        int inferredTopics = 0;
        for (Map.Entry<String, Set<String>> te : publishersByTopic.entrySet()) {
            String topic = te.getKey();
            if (allClusterSubscribed.contains(topic) || inferredTopics >= 3) continue;
            String label = "queue-consumer (" + topic + ")";
            boolean isIgnored = ignoredLower.contains(normalizeTargetName(label)) || ignoredLower.contains(normalizeTargetName(topic));
            out.add(new AnalyzeModel.MissingRepoCandidate(
                    label,
                    "medium",
                    new ArrayList<>(te.getValue()),
                    List.of(String.join(", ", te.getValue()) + " publishes to queue/topic '" + topic + "' with no consumer found in analyzed repos"),
                    null, null, isIgnored));
            inferredTopics++;
        }
        if (clusterMembers.size() >= 2 && anyBackendSurface && !anyInfra) {
            String label = "infra-deployment (IaC)";
            boolean isIgnored = ignoredLower.contains(normalizeTargetName(label)) || ignoredLower.contains("infra");
            out.add(new AnalyzeModel.MissingRepoCandidate(
                    label,
                    "medium",
                    memberNames,
                    List.of("Multi-repo backend product has no Dockerfile, Compose, Kubernetes, or Terraform definitions — cloud/deployment infra may live in a separate companion repo"),
                    null, null, isIgnored));
        }

        // Inferred live-events (SSE/WebSocket) companion repo when clients subscribe to streams with no server found
        List<String> liveClientRepos = new ArrayList<>();
        for (AnalyzeModel.RepoFingerprint fp : clusterMembers) {
            if (fp.usesLiveEvents()) liveClientRepos.add(fp.name());
        }
        boolean anyLiveServerKnown = allKnownRepos.values().stream().anyMatch(AnalyzeModel.RepoFingerprint::hasLiveEventsServer);
        boolean explicitLiveCandidateExists = out.stream().anyMatch(m -> {
            String n = normalizeTargetName(m.name());
            return n.contains("sse") || n.contains("events") || n.contains("realtime") || n.contains("websocket") || n.equals("ws");
        });
        if (!liveClientRepos.isEmpty() && !anyLiveServerKnown && !explicitLiveCandidateExists) {
            String label = "live-events-server (SSE/WebSocket)";
            boolean isIgnored = ignoredLower.contains(normalizeTargetName(label)) || ignoredLower.contains("live-events");
            out.add(new AnalyzeModel.MissingRepoCandidate(
                    label,
                    "medium",
                    liveClientRepos,
                    List.of(String.join(", ", liveClientRepos) + " connects to SSE/WebSocket live-event streams, but no server implementing text/event-stream or WebSocket endpoints was found in analyzed repos"),
                    null, null, isIgnored));
        }

        // Inferred missing backend API companion when a frontend/client calls >= 2 internal /api or /v1|/v2 routes with zero matching server
        List<String> allKnownExposed = new ArrayList<>();
        for (AnalyzeModel.RepoFingerprint known : allKnownRepos.values()) {
            if (known.exposedRoutes() != null) allKnownExposed.addAll(known.exposedRoutes());
        }
        List<String> unbackedCallers = new ArrayList<>();
        Set<String> sampleUnbackedRoutes = new LinkedHashSet<>();
        for (AnalyzeModel.RepoFingerprint fp : clusterMembers) {
            if (fp.exposedRoutes() != null && !fp.exposedRoutes().isEmpty()) continue;
            if (fp.calledRoutes() == null || fp.calledRoutes().isEmpty()) continue;
            List<String> internalApiCalls = fp.calledRoutes().stream()
                    .filter(r -> r.startsWith("/api/") || r.startsWith("/v1/") || r.startsWith("/v2/")
                            || r.startsWith("/rpc/") || r.startsWith("/graphql") || r.startsWith("/internal/"))
                    .toList();
            if (internalApiCalls.size() >= 2 && matchRoutes(internalApiCalls, allKnownExposed).isEmpty()) {
                unbackedCallers.add(fp.name());
                for (String r : internalApiCalls) {
                    if (sampleUnbackedRoutes.size() < 4) sampleUnbackedRoutes.add(r);
                }
            }
        }
        boolean explicitApiCandidateExists = out.stream().anyMatch(m -> {
            String n = normalizeTargetName(m.name());
            return n.endsWith("-api") || n.contains("backend");
        });
        if (!unbackedCallers.isEmpty() && !explicitApiCandidateExists) {
            String label = "backend-api (unbacked routes)";
            boolean isIgnored = ignoredLower.contains(normalizeTargetName(label)) || ignoredLower.contains("backend-api");
            out.add(new AnalyzeModel.MissingRepoCandidate(
                    label,
                    "medium",
                    unbackedCallers,
                    List.of(String.join(", ", unbackedCallers) + " calls internal API routes ("
                            + String.join(", ", sampleUnbackedRoutes) + ") with no matching backend API repository found in analyzed repos"),
                    null, null, isIgnored));
        }

        out.sort(Comparator.comparingInt((AnalyzeModel.MissingRepoCandidate m) -> m.ignored() ? 1 : 0)
                .thenComparingInt(m -> "high".equals(m.confidence()) ? 0 : 1)
                .thenComparing(Comparator.comparingInt((AnalyzeModel.MissingRepoCandidate m) -> m.referencedBy().size()).reversed())
                .thenComparing(AnalyzeModel.MissingRepoCandidate::name, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    /** Formats a clean terminal summary of detected products, cross-repo links, and missing repos. */
    public static String formatProductsReport(TopologyReport report) {
        if (report == null || report.products().isEmpty()) {
            return "No analyzed repositories registered yet. Run `codezaiku analyze <repo>` to start building product topology.";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Detected Product Topology (").append(report.products().size())
          .append(report.products().size() == 1 ? " product, " : " products, ")
          .append(report.repos().size()).append(" analyzed repo(s)):\n");

        int idx = 1;
        for (AnalyzeModel.ProductCluster pc : report.products()) {
            List<String> names = pc.repoKeys().stream()
                    .map(k -> report.repos().containsKey(k) ? report.repos().get(k).name() : k)
                    .toList();
            sb.append("\n  ").append(idx++).append(") Product: ").append(pc.name())
              .append(" [").append(pc.productId()).append("]")
              .append(pc.userDefined() ? " (user-linked)" : "")
              .append('\n');
            sb.append("     Repos (").append(names.size()).append("): ").append(String.join(", ", names)).append('\n');
            if (pc.stitchedWorkspaceId() != null && !pc.stitchedWorkspaceId().isBlank()) {
                sb.append("     Stitched workspace: ").append(pc.stitchedWorkspaceId()).append('\n');
            }
            if (!pc.links().isEmpty()) {
                sb.append("     Cross-repo evidence:\n");
                for (AnalyzeModel.RepoLink lk : pc.links()) {
                    String na = report.repos().containsKey(lk.fromRepoKey()) ? report.repos().get(lk.fromRepoKey()).name() : lk.fromRepoKey();
                    String nb = report.repos().containsKey(lk.toRepoKey()) ? report.repos().get(lk.toRepoKey()).name() : lk.toRepoKey();
                    sb.append(String.format(Locale.ROOT, "       • %s <-> %s (%s, score %.2f): ", na, nb, lk.confidence(), lk.score()));
                    List<String> evs = lk.evidence().stream().map(AnalyzeModel.RepoLinkEvidence::detail).toList();
                    sb.append(String.join("; ", evs)).append('\n');
                }
            }
            List<AnalyzeModel.MissingRepoCandidate> activeMissing = pc.missingRepos().stream().filter(m -> !m.ignored()).toList();
            if (!activeMissing.isEmpty()) {
                sb.append("     Missing repo(s) detected:\n");
                for (AnalyzeModel.MissingRepoCandidate m : activeMissing) {
                    sb.append("       ! ").append(m.name()).append(" [").append(m.confidence())
                      .append("] referenced by ").append(String.join(", ", m.referencedBy())).append('\n');
                    for (String r : m.reasons().subList(0, Math.min(2, m.reasons().size()))) {
                        sb.append("           - ").append(r).append('\n');
                    }
                    if (m.localPathCandidate() != null) {
                        sb.append("           → local candidate: ").append(m.localPathCandidate()).append('\n');
                    } else if (m.remoteUrlCandidate() != null) {
                        sb.append("           → remote candidate: ").append(m.remoteUrlCandidate()).append('\n');
                    }
                }
            }
            if (pc.repoKeys().size() >= 2 && (pc.stitchedWorkspaceId() == null || pc.stitchedWorkspaceId().isBlank())) {
                sb.append("     Tip: stitch at $0 with: codezaiku analyze stitch ").append(String.join(" ", names)).append('\n');
            }
        }
        return sb.toString();
    }

    // ── Extraction Helpers ───────────────────────────────────────────────────

    private static void extractPackageJson(
            String rel, String txt, String repoName, String gitOrg,
            Set<String> pkgNames, List<AnalyzeModel.OutboundRef> outRefs, Set<String> seen) {
        String ownScope = "";
        String repoPrefix = firstSegment(repoName == null ? "" : repoName.strip().toLowerCase(Locale.ROOT));
        String orgLow = gitOrg == null ? "" : gitOrg.strip().toLowerCase(Locale.ROOT);
        try {
            JsonNode root = AnalyzeModel.COMPACT_JSON.readTree(txt);
            if (root != null && root.isObject()) {
                String n = root.path("name").asText("").strip().toLowerCase(Locale.ROOT);
                if (!n.isBlank()) {
                    pkgNames.add(n);
                    if (n.startsWith("@") && n.contains("/")) {
                        ownScope = n.substring(0, n.indexOf('/'));
                        pkgNames.add(n.substring(n.indexOf('/') + 1));
                    }
                }
                for (String sec : new String[]{"dependencies", "devDependencies", "peerDependencies", "optionalDependencies"}) {
                    JsonNode obj = root.path(sec);
                    if (!obj.isObject()) continue;
                    for (Map.Entry<String, JsonNode> entry : obj.properties()) {
                        String dep = entry.getKey().strip();
                        String val = entry.getValue().asText("").strip();
                        if (dep.isBlank()) continue;
                        classifyNpmDependency(rel, dep, val, ownScope, orgLow, repoPrefix, outRefs, seen);
                    }
                }
                return;
            }
        } catch (Exception ignored) { }

        // Fallback if package.json is truncated or malformed JSON
        Matcher nm = PKG_JSON_NAME.matcher(txt);
        if (nm.find()) {
            String n = nm.group(1).strip().toLowerCase(Locale.ROOT);
            pkgNames.add(n);
            if (n.startsWith("@") && n.contains("/")) {
                ownScope = n.substring(0, n.indexOf('/'));
                pkgNames.add(n.substring(n.indexOf('/') + 1));
            }
        }
        Matcher dm = PKG_JSON_DEP.matcher(txt);
        while (dm.find()) {
            String dep = dm.group(1).strip();
            String val = dm.group(2).strip();
            if (dep.equals("name") || dep.equals("version") || dep.equals("main") || dep.equals("license")
                    || dep.equals("description") || dep.equals("author") || dep.equals("type")
                    || dep.equals("url") || dep.equals("homepage") || dep.equals("bugs")) continue;
            classifyNpmDependency(rel, dep, val, ownScope, orgLow, repoPrefix, outRefs, seen);
        }
    }

    private static void classifyNpmDependency(
            String rel, String dep, String val,
            String ownScope, String orgLow, String repoPrefix,
            List<AnalyzeModel.OutboundRef> outRefs, Set<String> seen) {
        String depLow = dep.toLowerCase(Locale.ROOT);
        if (val.startsWith("file:.") || val.startsWith("link:.") || val.startsWith("portal:.")) {
            String pathPart = val.substring(val.indexOf(':') + 1);
            if (pathPart.contains("..")) {
                addOutRef(outRefs, seen, "package-dep", basenameOf(pathPart, dep), rel, 1, dep + " -> " + pathPart, true);
            }
            return;
        }
        if (val.startsWith("workspace:")) {
            addOutRef(outRefs, seen, "package-dep", dep, rel, 1, dep + ":" + val, true);
            return;
        }
        if (val.startsWith("git+") || val.startsWith("github:")
                || (!orgLow.isBlank() && val.toLowerCase(Locale.ROOT).contains("github.com/" + orgLow + "/"))) {
            addOutRef(outRefs, seen, "package-dep", basenameOf(val, dep), rel, 1, val, true);
            return;
        }
        if (!ownScope.isBlank() && depLow.startsWith(ownScope + "/")) {
            addOutRef(outRefs, seen, "package-dep", dep, rel, 1, dep + ":" + val, true);
            return;
        }
        // Same-org or product-family sibling npm package (e.g. caprover-frontend depending on caprover-api)
        boolean orgPrefixMatch = orgLow.length() >= 4
                && !KNOWN_EXTERNAL_INFRA.contains(orgLow)
                && !POPULAR_FRAMEWORK_PREFIXES.contains(orgLow)
                && (depLow.startsWith(orgLow + "-") || depLow.startsWith("@" + orgLow + "/"));
        boolean prodPrefixMatch = repoPrefix.length() >= 5
                && !KNOWN_EXTERNAL_INFRA.contains(repoPrefix)
                && !POPULAR_FRAMEWORK_PREFIXES.contains(repoPrefix)
                && depLow.startsWith(repoPrefix + "-");
        if (orgPrefixMatch || prodPrefixMatch) {
            String detail = dep + ":" + val
                    + (!orgLow.isBlank() && !depLow.startsWith("@") ? " (https://github.com/" + orgLow + "/" + dep + ")" : "");
            addOutRef(outRefs, seen, "package-dep", dep, rel, 1, detail, true);
        }
    }

    private static void extractGoMod(
            String rel, String txt, String gitOrg,
            Set<String> pkgNames, List<AnalyzeModel.OutboundRef> outRefs, Set<String> seen) {
        String ownMod = "";
        Matcher mm = GO_MOD_MODULE.matcher(txt);
        if (mm.find()) {
            ownMod = mm.group(1).strip().toLowerCase(Locale.ROOT);
            pkgNames.add(ownMod);
            int sl = ownMod.lastIndexOf('/');
            if (sl > 0) pkgNames.add(ownMod.substring(sl + 1));
        }
        Matcher rm = GO_MOD_REPLACE.matcher(txt);
        while (rm.find()) {
            String target = rm.group(2).strip();
            if (target.startsWith("..")) {
                addOutRef(outRefs, seen, "package-dep", basenameOf(target, rm.group(1)), rel, 1, rm.group(1) + " => " + target, true);
            }
        }
        if (!gitOrg.isBlank()) {
            Matcher qm = GO_MOD_REQ.matcher(txt);
            while (qm.find()) {
                String req = qm.group(1).strip();
                String low = req.toLowerCase(Locale.ROOT);
                if (!low.equals(ownMod) && low.contains("/" + gitOrg + "/")) {
                    addOutRef(outRefs, seen, "package-dep", basenameOf(req, req), rel, 1, "https://" + req, true);
                }
            }
        }
    }

    private static void extractPyOrCargo(
            String rel, String lowerName, String txt,
            Set<String> pkgNames, List<AnalyzeModel.OutboundRef> outRefs, Set<String> seen) {
        Matcher nm = PY_NAME.matcher(txt);
        if (nm.find()) pkgNames.add(nm.group(1).strip().toLowerCase(Locale.ROOT));
        if (lowerName.equals("cargo.toml")) {
            Matcher pm = CARGO_PATH_DEP.matcher(txt);
            while (pm.find()) {
                String p = pm.group(2).strip();
                if (p.startsWith("..")) {
                    addOutRef(outRefs, seen, "package-dep", basenameOf(p, pm.group(1)), rel, 1, pm.group(1) + " path=" + p, true);
                }
            }
        }
    }

    private static void extractPomXml(String txt, Set<String> pkgNames) {
        Matcher gm = POM_GROUP.matcher(txt);
        Matcher am = POM_ARTIFACT.matcher(txt);
        if (gm.find() && am.find()) {
            String g = gm.group(1).strip().toLowerCase(Locale.ROOT);
            String a = am.group(1).strip().toLowerCase(Locale.ROOT);
            pkgNames.add(g + ":" + a);
            pkgNames.add(a);
        }
    }

    private static void extractGradleSettings(
            String rel, String txt,
            Set<String> pkgNames, List<AnalyzeModel.OutboundRef> outRefs, Set<String> seen) {
        Matcher rm = GRADLE_ROOT.matcher(txt);
        if (rm.find()) pkgNames.add(rm.group(1).strip().toLowerCase(Locale.ROOT));
        Matcher im = GRADLE_INCLUDE_BUILD.matcher(txt);
        while (im.find()) {
            String p = im.group(1).strip();
            addOutRef(outRefs, seen, "package-dep", basenameOf(p, p), rel, 1, "includeBuild(" + p + ")", true);
        }
    }

    private static void extractGitmodules(String rel, String txt, List<AnalyzeModel.OutboundRef> outRefs, Set<String> seen) {
        List<String> paths = new ArrayList<>();
        List<String> urls = new ArrayList<>();
        Matcher pm = GITMODULE_PATH.matcher(txt);
        while (pm.find()) paths.add(pm.group(1).strip());
        Matcher um = GITMODULE_URL.matcher(txt);
        while (um.find()) urls.add(AnalyzeGit.sanitizeUrl(um.group(1).strip()));
        int n = Math.max(paths.size(), urls.size());
        for (int i = 0; i < n; i++) {
            String p = i < paths.size() ? paths.get(i) : "";
            String u = i < urls.size() ? urls.get(i) : p;
            String target = !p.isBlank() ? basenameOf(p, u) : basenameOf(u, u);
            addOutRef(outRefs, seen, "submodule", target, rel, 1, u, true);
        }
    }

    private static void extractCompose(
            String rel, String txt, String gitOrg,
            List<AnalyzeModel.OutboundRef> outRefs, Set<String> seen) {
        Matcher bm = COMPOSE_BUILD.matcher(txt);
        while (bm.find()) {
            String p = bm.group(1).strip();
            if (p.startsWith("..")) {
                addOutRef(outRefs, seen, "compose-build", basenameOf(p, p), rel, 1, p, true);
            }
        }
        Matcher im = COMPOSE_IMAGE.matcher(txt);
        while (im.find()) {
            String rawImg = im.group(1).strip();
            if (rawImg.contains("${")) continue;
            String imgNoTag = stripImageTag(rawImg);
            String shortName = basenameOf(imgNoTag, imgNoTag);
            if (isKnownExternalInfra(normalizeTargetName(shortName))) continue;
            boolean sameOrgImg = !gitOrg.isBlank() && imgNoTag.toLowerCase(Locale.ROOT).contains("/" + gitOrg + "/");
            boolean privateReg = imgNoTag.contains("ghcr.io/") || imgNoTag.contains(".dkr.ecr.") || imgNoTag.contains("gcr.io/")
                    || imgNoTag.contains(".azurecr.io/") || sameOrgImg;
            if (privateReg || !imgNoTag.contains("/")) {
                addOutRef(outRefs, seen, "compose-image", shortName, rel, 1, rawImg, true);
            }
        }
    }

    private static void extractDockerfile(
            String rel, String txt, String gitOrg,
            List<AnalyzeModel.OutboundRef> outRefs, Set<String> seen) {
        if (gitOrg == null || gitOrg.isBlank()) return;
        Matcher fm = DOCKER_FROM.matcher(txt);
        while (fm.find()) {
            String raw = fm.group(1).strip();
            String noTag = stripImageTag(raw);
            if (noTag.toLowerCase(Locale.ROOT).contains("/" + gitOrg + "/")) {
                String shortName = basenameOf(noTag, noTag);
                if (!isKnownExternalInfra(normalizeTargetName(shortName))) {
                    addOutRef(outRefs, seen, "dockerfile-from", shortName, rel, 1, raw, true);
                }
            }
        }
    }

    private static void extractGha(
            String rel, String txt, String gitOrg,
            List<AnalyzeModel.OutboundRef> outRefs, Set<String> seen) {
        if (gitOrg == null || gitOrg.isBlank()) return;
        Matcher um = GHA_USES.matcher(txt);
        while (um.find()) {
            String repoRef = um.group(1).strip();
            if (repoRef.toLowerCase(Locale.ROOT).startsWith(gitOrg + "/")) {
                String shortName = repoRef.substring(repoRef.indexOf('/') + 1);
                addOutRef(outRefs, seen, "ci-workflow", shortName, rel, 1, "https://github.com/" + repoRef, true);
            }
        }
    }

    private static void extractK8s(
            String rel, String txt, String gitOrg,
            List<AnalyzeModel.OutboundRef> outRefs, Set<String> seen) {
        Matcher im = COMPOSE_IMAGE.matcher(txt);
        while (im.find()) {
            String rawImg = im.group(1).strip();
            if (rawImg.contains("${") || rawImg.contains("{{")) continue;
            String noTag = stripImageTag(rawImg);
            String shortName = basenameOf(noTag, noTag);
            if (isKnownExternalInfra(normalizeTargetName(shortName))) continue;
            boolean sameOrgImg = !gitOrg.isBlank() && noTag.toLowerCase(Locale.ROOT).contains("/" + gitOrg + "/");
            if (sameOrgImg || noTag.contains("ghcr.io/") || noTag.contains(".dkr.ecr.")) {
                addOutRef(outRefs, seen, "k8s-image", shortName, rel, 1, rawImg, true);
            }
        }
    }

    private static void extractCodeSignals(
            String rel, String rawTxt,
            Set<String> exposedRoutes,
            Set<String> calledRoutes,
            Set<String> topics,
            Set<String> publishedTopics,
            Set<String> subscribedTopics,
            Set<String> envVars,
            List<AnalyzeModel.OutboundRef> outRefs,
            Set<String> seen,
            boolean[] liveFlags) {

        String txt = stripComments(rawTxt);
        if (liveFlags != null && liveFlags.length >= 2) {
            if (LIVE_EVENTS_CLIENT.matcher(txt).find()) liveFlags[0] = true;
            if (LIVE_EVENTS_SERVER.matcher(txt).find()) liveFlags[1] = true;
        }

        Matcher cm = CLIENT_ROUTE_CALL.matcher(txt);
        while (cm.find()) {
            String nr = normalizeRoute(cm.group(1));
            if (isMeaningfulRoute(nr) && !exposedRoutes.contains(nr)) calledRoutes.add(nr);
        }
        Matcher am = API_PATH_LITERAL.matcher(txt);
        while (am.find()) {
            String nr = normalizeRoute(am.group(1));
            if (isMeaningfulRoute(nr) && !exposedRoutes.contains(nr)) calledRoutes.add(nr);
        }
        Matcher um = INTERNAL_SVC_URL.matcher(txt);
        while (um.find()) {
            String host = um.group(1).strip().toLowerCase(Locale.ROOT);
            String port = um.group(2);
            String path = um.group(3);
            if (path != null) {
                String nr = normalizeRoute(path);
                if (isMeaningfulRoute(nr)) calledRoutes.add(nr);
            }
            if (!isPublicOrInfraHost(host) && (port != null || um.group(0).contains(".svc"))) {
                addOutRef(outRefs, seen, "k8s-service", host, rel, 1, Redactor.redact(um.group(0), rel).text(), true);
            }
        }
        Matcher em = SERVICE_ENV_VAR.matcher(txt);
        while (em.find()) {
            String v = em.group(1);
            envVars.add(v);
            if (v.contains("_SERVICE_") || v.contains("_API_") || v.contains("_BACKEND_") || v.contains("_WORKER_")
                    || v.contains("_GATEWAY_") || v.contains("_GRPC_") || v.contains("_RPC_")) {
                String prefix = v.replaceAll("_(?:SERVICE|API|BACKEND|FRONTEND|WORKER|SERVER|GATEWAY|GRPC|RPC)_(?:URL|HOST|URI|ENDPOINT|ADDR)$", "");
                String norm = stripGenericEnvPrefixes(normalizeTargetName(prefix.replace('_', '-')));
                if (norm.length() >= 3 && !isKnownExternalInfra(norm) && !GENERIC_ENV_PREFIXES.contains(norm)) {
                    addOutRef(outRefs, seen, "env-service-url", norm, rel, 1, v, true);
                }
            }
        }
        Matcher qm = QUEUE_TOPIC.matcher(txt);
        while (qm.find()) {
            String t = qm.group(1) != null ? qm.group(1) : qm.group(2);
            if (t != null && t.length() >= 4 && !t.contains(" ")) topics.add(t.toLowerCase(Locale.ROOT));
        }
        Matcher pm = QUEUE_PUBLISH.matcher(txt);
        while (pm.find()) {
            String t = pm.group(1);
            if (t != null && t.length() >= 4 && !t.contains(" ")) {
                String low = t.toLowerCase(Locale.ROOT);
                topics.add(low);
                publishedTopics.add(low);
            }
        }
        Matcher sm = QUEUE_SUBSCRIBE.matcher(txt);
        while (sm.find()) {
            String t = sm.group(1);
            if (t != null && t.length() >= 4 && !t.contains(" ")) {
                String low = t.toLowerCase(Locale.ROOT);
                topics.add(low);
                subscribedTopics.add(low);
            }
        }
    }

    /**
     * Strips line comments ({@code //}, {@code #}) and block comments ({@code /* ... * /}) outside
     * string literals while preserving URLs ({@code http://}, {@code https://}, {@code wss://}) and
     * line boundaries so prose examples in Javadoc/comments never generate fake companion-repo hints.
     */
    static String stripComments(String src) {
        if (src == null || src.isEmpty()) return "";
        int n = src.length();
        StringBuilder out = new StringBuilder(n);
        char quote = 0; // 0 when outside quotes; otherwise '"', '\'', or '`'
        boolean inBlock = false;
        boolean inLine = false;
        for (int i = 0; i < n; i++) {
            char c = src.charAt(i);
            if (inLine) {
                if (c == '\n') {
                    inLine = false;
                    out.append('\n');
                }
                continue;
            }
            if (inBlock) {
                if (c == '*' && i + 1 < n && src.charAt(i + 1) == '/') {
                    inBlock = false;
                    i++;
                    out.append(' ');
                } else if (c == '\n') {
                    out.append('\n');
                }
                continue;
            }
            if (quote != 0) {
                out.append(c);
                if (c == '\\' && i + 1 < n) {
                    out.append(src.charAt(++i));
                } else if (c == quote) {
                    quote = 0;
                } else if (c == '\n' && quote != '`') {
                    quote = 0; // reset unclosed single-line quote at EOL so one apostrophe cannot hide the rest of the file
                }
                continue;
            }
            // Outside quotes & comments
            if (c == '/' && i + 1 < n) {
                char next = src.charAt(i + 1);
                if (next == '*') {
                    inBlock = true;
                    i++;
                    continue;
                }
                if (next == '/' && (i == 0 || src.charAt(i - 1) != ':')) {
                    inLine = true;
                    i++;
                    continue;
                }
            }
            if (c == '#' && (i == 0 || Character.isWhitespace(src.charAt(i - 1)))) {
                inLine = true;
                continue;
            }
            if (c == '"' || c == '\'' || c == '`') {
                quote = c;
            }
            out.append(c);
        }
        return out.toString();
    }

    // ── Pairwise Scoring & Normalization Helpers ─────────────────────────────

    private static double collectManifestMatches(
            AnalyzeModel.RepoFingerprint src,
            AnalyzeModel.RepoFingerprint dst,
            List<AnalyzeModel.RepoLinkEvidence> ev) {
        if (src.outboundRefs() == null || src.outboundRefs().isEmpty()) return 0.0;
        Set<String> dstIds = new HashSet<>();
        addRepoIdentifiers(dst, dstIds);
        double sum = 0.0;
        Set<String> seenKinds = new HashSet<>();
        for (AnalyzeModel.OutboundRef ref : src.outboundRefs()) {
            String norm = normalizeTargetName(ref.target());
            boolean matched = dstIds.contains(norm);
            if (!matched && ref.detail() != null && dst.remoteUrl() != null && !dst.remoteUrl().isBlank()) {
                String dstSlug = AnalyzeGit.canonicalUrlSlug(dst.remoteUrl());
                if (ref.detail().toLowerCase(Locale.ROOT).contains(dstSlug)) matched = true;
            }
            if (matched && seenKinds.add(ref.kind() + ":" + norm)) {
                double w = Set.of("compose-build", "submodule", "package-dep").contains(ref.kind()) ? 1.0 : 0.85;
                sum += w;
                ev.add(new AnalyzeModel.RepoLinkEvidence(ref.kind(),
                        src.name() + " (" + ref.file() + ") references " + dst.name() + " via " + ref.kind(), w));
            }
        }
        return sum;
    }

    private static double collectEnvMatches(
            AnalyzeModel.RepoFingerprint src,
            AnalyzeModel.RepoFingerprint dst,
            List<AnalyzeModel.RepoLinkEvidence> ev) {
        if (src.envVars() == null || src.envVars().isEmpty()) return 0.0;
        String dstNorm = normalizeTargetName(dst.name());
        if (dstNorm.length() < 3 || isKnownExternalInfra(dstNorm)) return 0.0;
        for (String v : src.envVars()) {
            String vNorm = normalizeTargetName(v.replaceAll("_(?:SERVICE|API|BACKEND|FRONTEND|WORKER|SERVER|GATEWAY|GRPC|RPC|DB|DATABASE)_(?:URL|HOST|URI|ENDPOINT|ADDR)$", ""));
            if (vNorm.equals(dstNorm) || (vNorm.length() >= 4 && dstNorm.startsWith(vNorm))) {
                ev.add(new AnalyzeModel.RepoLinkEvidence("env-service-url",
                        src.name() + " configures " + v + " targeting " + dst.name(), 0.65));
                return 0.65;
            }
        }
        return 0.0;
    }

    private static List<String> matchRoutes(List<String> called, List<String> exposed) {
        if (called == null || called.isEmpty() || exposed == null || exposed.isEmpty()) return List.of();
        Set<String> expSet = new HashSet<>(exposed);
        List<String> hits = new ArrayList<>();
        for (String c : called) {
            if (expSet.contains(c)) {
                hits.add(c);
                continue;
            }
            for (String e : exposed) {
                if (routeMatchesWithSubRouter(c, e)) {
                    hits.add(c);
                    break;
                }
            }
        }
        return hits;
    }

    /**
     * Matches a client-called route {@code c} against a server-exposed route {@code e}, supporting:
     * <ul>
     *   <li>Multi-segment suffix matches on exact {@code /} boundaries with {@code :param} wildcards
     *       (e.g. exposed {@code /apps/appdata/:param} matching called {@code /user/apps/appdata/web}).</li>
     *   <li>Distinctive single-segment sub-router leaf endpoints (Express/FastAPI/Flask routers mounted
     *       under prefixes, e.g. exposed {@code /enablebasedomainssl} matching {@code /user/apps/appdefinitions/enablebasedomainssl}),
     *       requiring a non-generic segment of {@code >= 9} chars and a multi-segment called path.</li>
     * </ul>
     */
    static boolean routeMatchesWithSubRouter(String called, String exposed) {
        if (called == null || exposed == null || called.isBlank() || exposed.isBlank()) return false;
        String[] cs = splitSegments(called);
        String[] es = splitSegments(exposed);
        if (cs.length == 0 || es.length == 0) return false;
        if (es.length >= 2) {
            if (exposed.length() >= 8 && segmentsSuffixMatch(cs, es)) return true;
            return cs.length >= 2 && called.length() >= 8 && segmentsSuffixMatch(es, cs);
        }
        // Single-segment exposed leaf (e.g. "/enablebasedomainssl", "/changerootdomain", "/diskusage")
        String leaf = es[0];
        if (cs.length >= 2 && leaf.length() >= 9 && !":param".equals(leaf) && !GENERIC_LEAF_ROUTES.contains(leaf)) {
            return cs[cs.length - 1].equals(leaf);
        }
        return false;
    }

    private static boolean segmentsSuffixMatch(String[] longer, String[] suffix) {
        if (longer.length < suffix.length) return false;
        int offset = longer.length - suffix.length;
        int literalMatched = 0;
        for (int i = 0; i < suffix.length; i++) {
            String a = longer[offset + i];
            String b = suffix[i];
            if (a.equals(b)) {
                if (!":param".equals(a)) literalMatched++;
            } else if (!":param".equals(a) && !":param".equals(b)) {
                return false;
            }
        }
        return literalMatched >= 1;
    }

    private static String[] splitSegments(String route) {
        String s = route.startsWith("/") ? route.substring(1) : route;
        if (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s.isEmpty() ? new String[0] : s.split("/");
    }

    private static List<String> matchSharedConsumedRoutes(List<String> calledA, List<String> calledB) {
        if (calledA == null || calledA.isEmpty() || calledB == null || calledB.isEmpty()) return List.of();
        Set<String> sb = new HashSet<>(calledB);
        List<String> out = new ArrayList<>();
        for (String r : calledA) {
            if (!sb.contains(r) || GENERIC_ROUTES.contains(r)) continue;
            int slashes = countSlashes(r);
            if (slashes >= 3 || (slashes >= 2 && r.length() >= 18)) out.add(r);
        }
        return out;
    }

    private static String extractRemoteUrlHint(String detail) {
        if (detail == null || detail.isBlank()) return null;
        if (detail.startsWith("https://") || detail.startsWith("git@")) return AnalyzeGit.sanitizeUrl(detail);
        Matcher m = Pattern.compile("(https://[^\\s)\"']+)").matcher(detail);
        if (m.find()) return AnalyzeGit.sanitizeUrl(m.group(1));
        return null;
    }

    private static boolean hasDeepRoute(List<String> a, List<String> b) {
        for (String r : a) if (countSlashes(r) >= 3) return true;
        for (String r : b) if (countSlashes(r) >= 3) return true;
        return false;
    }

    private static int countSlashes(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '/') n++;
        return n;
    }

    private static List<String> intersectNonGeneric(List<String> a, List<String> b, Set<String> generic) {
        if (a == null || a.isEmpty() || b == null || b.isEmpty()) return List.of();
        Set<String> sb = new HashSet<>(b);
        List<String> out = new ArrayList<>();
        for (String x : a) {
            if (sb.contains(x) && !generic.contains(x)) out.add(x);
        }
        return out;
    }

    static boolean sharesProductPrefix(String a, String b) {
        if (a == null || b == null) return false;
        String na = a.strip().toLowerCase(Locale.ROOT);
        String nb = b.strip().toLowerCase(Locale.ROOT);
        if (na.equals(nb)) return false;
        if (na.startsWith(nb + "-") || na.startsWith(nb + "_") || nb.startsWith(na + "-") || nb.startsWith(na + "_")) {
            return Math.min(na.length(), nb.length()) >= 4;
        }
        String pa = firstSegment(na);
        String pb = firstSegment(nb);
        return pa.length() >= 4 && pa.equals(pb) && !KNOWN_EXTERNAL_INFRA.contains(pa);
    }

    private static String firstSegment(String s) {
        int d = s.indexOf('-');
        int u = s.indexOf('_');
        int cut = d >= 0 && u >= 0 ? Math.min(d, u) : Math.max(d, u);
        return cut > 0 ? s.substring(0, cut) : s;
    }

    private static void addRepoIdentifiers(AnalyzeModel.RepoFingerprint fp, Set<String> ids) {
        if (fp == null) return;
        ids.add(normalizeTargetName(fp.name()));
        ids.add(normalizeTargetName(fp.repoId()));
        if (fp.packageNames() != null) {
            for (String p : fp.packageNames()) {
                ids.add(normalizeTargetName(p));
                int sl = p.lastIndexOf('/');
                if (sl > 0) ids.add(normalizeTargetName(p.substring(sl + 1)));
                int col = p.lastIndexOf(':');
                if (col > 0) ids.add(normalizeTargetName(p.substring(col + 1)));
            }
        }
    }

    private static boolean matchesAnyIdentifier(String norm, Set<String> satisfied) {
        if (satisfied.contains(norm)) return true;
        // Strip common suffixes like -service, -svc, -api, -sdk, -client when checking whether already satisfied
        String stripped = norm.replaceAll("-(?:service|svc|sdk|client)$", "");
        return !stripped.equals(norm) && satisfied.contains(stripped);
    }

    private static String resolveLocalSiblingCandidate(
            AnalyzeModel.RepoFingerprint fp,
            AnalyzeModel.OutboundRef ref,
            List<Path> memberRoots) {
        if (fp.rootPath() == null || fp.rootPath().isBlank()) return null;
        try {
            Path root = Path.of(fp.rootPath()).toAbsolutePath().normalize();
            Path parent = root.getParent();
            if (parent == null) return null;
            // 1. Explicit relative path in detail (e.g. ../billing-svc)
            if (ref.detail() != null && ref.detail().contains("..")) {
                Matcher m = Pattern.compile("(\\.\\./[a-zA-Z0-9._/-]+)").matcher(ref.detail());
                if (m.find()) {
                    Path cand = root.resolve(m.group(1)).normalize();
                    if (cand.startsWith(parent) && !cand.equals(root) && AnalysisStore.isExistingDir(cand)) {
                        return cand.toString();
                    }
                }
            }
            // 2. Sibling folder beside repo root matching target name
            String clean = AnalysisStore.slugify(cleanDisplayTarget(ref.target()));
            if (clean.length() >= 2) {
                Path sib = parent.resolve(clean).normalize();
                if (sib.startsWith(parent) && !sib.equals(root) && AnalysisStore.isExistingDir(sib)) {
                    return sib.toString();
                }
            }
        } catch (RuntimeException ignored) { }
        return null;
    }

    private static boolean matchesClusterRoot(String pathStr, List<Path> memberRoots) {
        try {
            Path p = Path.of(pathStr).toAbsolutePath().normalize();
            for (Path r : memberRoots) if (AnalysisStore.samePath(p.toString(), r.toString())) return true;
        } catch (RuntimeException ignored) { }
        return false;
    }

    private static String inferProductName(List<AnalyzeModel.RepoFingerprint> members) {
        if (members.size() == 1) return members.get(0).name();
        // Check if members share a common prefix (e.g. caprover, caprover-cli, caprover-frontend -> "caprover")
        String shortest = members.stream().map(AnalyzeModel.RepoFingerprint::name)
                .min(Comparator.comparingInt(String::length)).orElse(members.get(0).name());
        boolean allShareShort = members.stream().allMatch(m ->
                m.name().equalsIgnoreCase(shortest)
                        || m.name().toLowerCase(Locale.ROOT).startsWith(shortest.toLowerCase(Locale.ROOT) + "-")
                        || m.name().toLowerCase(Locale.ROOT).startsWith(shortest.toLowerCase(Locale.ROOT) + "_"));
        if (allShareShort && shortest.length() >= 3) return shortest;
        List<String> names = members.stream().map(AnalyzeModel.RepoFingerprint::name).toList();
        if (names.size() <= 3) return String.join(" + ", names);
        return names.get(0) + " + " + (names.size() - 1) + " repos";
    }

    static String resolveRepoKey(String token, Map<String, AnalyzeModel.RepoFingerprint> byKey) {
        if (token == null || token.isBlank()) return null;
        if (byKey.containsKey(token)) return token;
        String t = token.strip();
        for (AnalyzeModel.RepoFingerprint fp : byKey.values()) {
            if (fp.name().equalsIgnoreCase(t) || fp.repoId().equalsIgnoreCase(t)
                    || AnalysisStore.samePath(t, fp.rootPath())) {
                return fp.repoKey();
            }
        }
        try {
            String abs = Path.of(t).toAbsolutePath().normalize().toString();
            for (AnalyzeModel.RepoFingerprint fp : byKey.values()) {
                if (AnalysisStore.samePath(abs, fp.rootPath())) return fp.repoKey();
            }
        } catch (RuntimeException ignored) { }
        return null;
    }

    private static String pairKey(String a, String b) {
        return a.compareTo(b) <= 0 ? a + "\u0000" + b : b + "\u0000" + a;
    }

    static String normalizeRoute(String raw) {
        if (raw == null) return "";
        String r = raw.strip();
        int q = r.indexOf('?');
        if (q >= 0) r = r.substring(0, q);
        r = r.replaceAll("\\$\\{[^}]+\\}", ":param")
             .replaceAll("\\{[^}]+\\}", ":param")
             .replaceAll(":[a-zA-Z_][a-zA-Z0-9_]*", ":param")
             .replaceAll("/+", "/");
        if (r.length() > 1 && r.endsWith("/")) r = r.substring(0, r.length() - 1);
        return r.toLowerCase(Locale.ROOT);
    }

    private static boolean isMeaningfulRoute(String nr) {
        if (nr == null || nr.length() < 4 || !nr.startsWith("/")) return false;
        if (GENERIC_ROUTES.contains(nr)) return false;
        if (nr.endsWith(".js") || nr.endsWith(".css") || nr.endsWith(".png") || nr.endsWith(".svg") || nr.endsWith(".html")) return false;
        return countSlashes(nr) >= 2 || nr.length() >= 8;
    }

    static boolean isKnownExternalInfra(String norm) {
        if (norm == null || norm.isBlank()) return true;
        if (KNOWN_EXTERNAL_INFRA.contains(norm) || isThirdPartySaas(norm)) return true;
        for (String base : List.of("postgres", "mysql", "mariadb", "redis", "mongo", "nginx", "kafka", "rabbit",
                "elastic", "grafana", "prometheus", "python", "node", "openjdk", "temurin", "alpine", "ubuntu", "debian")) {
            if (norm.startsWith(base + "-") || norm.endsWith("-" + base)) return true;
        }
        return false;
    }

    static String stripGenericEnvPrefixes(String norm) {
        if (norm == null || norm.isBlank()) return "";
        String cur = norm;
        boolean stripped;
        do {
            stripped = false;
            for (String pfx : GENERIC_ENV_PREFIXES) {
                if (cur.startsWith(pfx + "-") || cur.startsWith(pfx + "_")) {
                    cur = cur.substring(pfx.length() + 1);
                    stripped = true;
                    break;
                }
            }
        } while (stripped && !cur.isBlank());
        return cur;
    }

    static boolean isThirdPartySaas(String norm) {
        String cur = stripGenericEnvPrefixes(norm);
        if (cur.isBlank()) return false;
        if (KNOWN_THIRD_PARTY_SAAS.contains(cur)) return true;
        String first = firstSegment(cur);
        return KNOWN_THIRD_PARTY_SAAS.contains(first);
    }

    private static boolean isPublicOrInfraHost(String host) {
        if (host == null || host.isBlank()) return true;
        if (PUBLIC_HOSTS.contains(host) || isKnownExternalInfra(normalizeTargetName(host))) return true;
        for (String pub : PUBLIC_HOSTS) if (host.endsWith("." + pub)) return true;
        return host.contains(".") && !host.endsWith(".local") && !host.endsWith(".internal") && !host.contains(".svc");
    }

    static String normalizeTargetName(String raw) {
        if (raw == null) return "";
        String s = raw.strip().toLowerCase(Locale.ROOT);
        if (s.endsWith(".git")) s = s.substring(0, s.length() - 4);
        int sl = s.lastIndexOf('/');
        if (sl >= 0 && sl + 1 < s.length()) s = s.substring(sl + 1);
        s = s.replaceAll("[^a-z0-9_-]+", "-").replaceAll("^-+|-+$", "");
        return s;
    }

    private static String cleanDisplayTarget(String raw) {
        if (raw == null) return "";
        String s = raw.strip();
        if (s.endsWith(".git")) s = s.substring(0, s.length() - 4);
        if (s.startsWith("@") && s.contains("/")) return s;
        int sl = s.lastIndexOf('/');
        if (sl >= 0 && sl + 1 < s.length()) return s.substring(sl + 1);
        return s;
    }

    private static String stripImageTag(String img) {
        int at = img.indexOf('@');
        if (at > 0) img = img.substring(0, at);
        int lastSlash = img.lastIndexOf('/');
        int colon = img.indexOf(':', Math.max(0, lastSlash));
        return colon > 0 ? img.substring(0, colon) : img;
    }

    private static String basenameOf(String pathOrUrl, String fallback) {
        String s = pathOrUrl == null ? "" : pathOrUrl.strip();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.endsWith(".git")) s = s.substring(0, s.length() - 4);
        int sl = s.lastIndexOf('/');
        String b = sl >= 0 ? s.substring(sl + 1) : s;
        return (b.isBlank() || b.equals(".") || b.equals("..")) ? fallback : b;
    }

    private static void addOutRef(
            List<AnalyzeModel.OutboundRef> out, Set<String> seen,
            String kind, String target, String file, int line, String detail, boolean internalHint) {
        if (target == null || target.isBlank()) return;
        String k = kind + "|" + normalizeTargetName(target);
        if (seen.add(k)) {
            out.add(new AnalyzeModel.OutboundRef(kind, target.strip(), file, line, detail, internalHint));
        }
    }

    private static List<String> limitList(Collection<String> src, int max) {
        if (src == null || src.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(Math.min(max, src.size()));
        for (String s : src) {
            if (out.size() >= max) break;
            out.add(s);
        }
        return out;
    }
}

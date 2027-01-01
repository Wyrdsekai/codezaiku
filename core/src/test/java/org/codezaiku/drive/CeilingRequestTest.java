package org.codezaiku.drive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.codezaiku.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the ceiling does to a request: through OpenRouter, a run with a ceiling sends the saved prices as {@code provider.max_price},
 * beside the provider object's other fields, and a refusal at that price is said as that; a run without one sends the body as before.
 * The prompt as counted before the first call takes text that is not ASCII at two tokens a character. The router is a stand-in on the
 * loopback that the client takes for OpenRouter's address.
 */
class CeilingRequestTest {

    static final ObjectMapper M = new ObjectMapper();
    @TempDir Path home;
    String realHome;
    HttpServer router;
    final List<JsonNode> bodies = new ArrayList<>();
    volatile int status = 200;
    volatile String refusal = "";
    /** When set, the body of a 200 answer in place of the ordinary one. */
    volatile String answer200;

    @BeforeEach void up() throws Exception {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        router = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        router.createContext("/", x -> {
            JsonNode body = M.readTree(x.getRequestBody().readAllBytes());
            synchronized (bodies) { bodies.add(body); }
            byte[] b = (status == 200
                    ? (answer200 != null ? answer200 : "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}")
                    : refusal).getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().add("Content-Type", "application/json");
            x.sendResponseHeaders(status, b.length);
            try (OutputStream o = x.getResponseBody()) { o.write(b); }
        });
        router.start();
        DriveClient.ROUTER_FOR_TESTS = url();
    }

    @AfterEach void down() {
        DriveClient.HOSTED_FOR_TESTS = null;
        router.stop(0);
        DriveClient.ROUTER_FOR_TESTS = null;
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    String url() { return "http://127.0.0.1:" + router.getAddress().getPort(); }

    static ArrayNode ask(String text) {
        ArrayNode m = M.createArrayNode();
        m.addObject().put("role", "user").put("content", text);
        return m;
    }

    @Test void throughTheRouterARunWithACeilingCarriesTheSavedPricesBesideTheProvidersOtherFields() throws Exception {
        Config.set("CODEZAIKU_OPENROUTER_IGNORE", "someprovider");   // the provider object already says something
        new DriveClient(url(), "some/model").ceiling(new Ceiling(5), new double[]{0.3, 1.2}).chat(ask("hello"), null, 100);
        JsonNode provider = bodies.get(0).path("provider");
        assertEquals("{\"prompt\":0.3,\"completion\":1.2}", provider.path("max_price").toString(), bodies.get(0).toString());
        assertTrue(provider.path("ignore").toString().contains("someprovider"), "merged, never replacing: " + provider);

        new DriveClient(url(), "some/model").classify(ask("decide"), 50);   // no ceiling: the body as before
        assertFalse(bodies.get(1).path("provider").has("max_price"), bodies.get(1).toString());
        new DriveClient(url(), "some/model").ceiling(new Ceiling(5), new double[]{0.3, 1.2}).classify(ask("decide"), 50);
        assertEquals("{\"prompt\":0.3,\"completion\":1.2}", bodies.get(2).path("provider").path("max_price").toString(), "a decision too");
    }

    @Test void aRefusalAtThePriceIsSaidAsThatNotAsACrash() {
        status = 404;
        refusal = "{\"error\":{\"message\":\"No endpoints found matching your price limits.\",\"code\":404}}";
        DriveClient.NotServed e = assertThrows(DriveClient.NotServed.class,
                () -> new DriveClient(url(), "some/model").ceiling(new Ceiling(5), new double[]{0.3, 1.2}).chat(ask("hello"), null, 100));
        assertTrue(e.getMessage().startsWith("no provider at or under the saved prices served this call ($0.3 in, $1.2 out per million tokens;"), e.getMessage());
    }

    @Test void aPromptInJapaneseCountsAtLeastOneTokenACharacter() {
        String japanese = "日本語の文章を書きます。".repeat(50);   // 600 characters
        assertTrue(DriveClient.promptTokensAsCounted(japanese, 0) >= japanese.length(), "at least its character count");
        assertEquals(100, DriveClient.promptTokensAsCounted("x".repeat(300), 0), "ASCII at three characters a token");
        assertEquals(1100, DriveClient.promptTokensAsCounted("x".repeat(3000), 3.0), "the server's own ratio with a tenth more, when larger");
        // through a call: $1 a prompt token, so the most a call can cost is its prompt tokens in dollars; the ceiling is under 600
        Ceiling c = new Ceiling(599);
        Ceiling.Reached r = assertThrows(Ceiling.Reached.class,
                () -> new DriveClient("http://127.0.0.1:9", "m").ceiling(c, new double[]{1_000_000, 0}).chat(ask(japanese), null, 1));
        assertTrue(r.getMessage().contains("prompt tokens as counted"), r.getMessage());
        assertTrue(bodies.isEmpty(), "not sent");
    }

    @Test void inlineBase64ImagesCountAsFixedVisionBudgetNotRawTextTokens() {
        String hugePngBase64 = "data:image/png;base64," + "A".repeat(4_800_000);
        String body = "{\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"inspect plot\"},"
                + "{\"type\":\"image_url\",\"image_url\":{\"url\":\"" + hugePngBase64 + "\"}}]}]}";
        long tokens = DriveClient.promptTokensAsCounted(body, 3.0);
        assertTrue(tokens < 10_000, "a single 3.5 MB PNG must count as ~4k vision tokens, not 1.6M base64 text tokens: " + tokens);
        assertTrue(tokens >= DriveClient.VISION_TOKENS_PER_IMAGE, "must still include conservative vision budget: " + tokens);
        assertTrue(DriveClient.nonMediaTextLength(body) < 300, "non-media length excludes base64 payload");
    }

    @Test void aDistillerSeatThatCannotBePricedRefusesTheCeiling() {
        Ceiling.distillerCostsNothing(null);
        Ceiling.distillerCostsNothing("http://127.0.0.1:8201");
        Ceiling.distillerCostsNothing("http://192.168.1.20:8201");
        Ceiling.Unpriced u = assertThrows(Ceiling.Unpriced.class, () -> Ceiling.distillerCostsNothing("http://203.0.113.9:8201"));
        assertTrue(u.getMessage().contains("CODEZAIKU_DISTILLER_URL") && u.getMessage().contains("so what its calls cost cannot be known"), u.getMessage());
    }

    /** 9: an ordinary router error under a ceiling goes where it goes without one, so the loop's resend after a context too long still runs. */
    @Test void aContextTooLongUnderACeilingIsTheErrorItIsWithoutOne() {
        status = 400;
        refusal = "{\"error\":{\"message\":\"This endpoint's maximum context length is 32768 tokens. However, you requested about 40000 tokens (30000 of text input, 10000 in the output).\",\"code\":400}}";
        RuntimeException with = assertThrows(RuntimeException.class,
                () -> new DriveClient(url(), "some/model").ceiling(new Ceiling(5), new double[]{0.3, 1.2}).chat(ask("hello"), null, 100));
        RuntimeException without = assertThrows(RuntimeException.class, () -> new DriveClient(url(), "some/model").chat(ask("hello"), null, 100));
        assertFalse(with instanceof DriveClient.NotServed, with.getMessage());
        assertEquals(without.getClass(), with.getClass());
        assertTrue(with.getMessage().startsWith("drive HTTP 400") && with.getMessage().contains("maximum context length"), with.getMessage());
    }

    /** 7: a quick call to a hosted API goes out with its limit raised; the ceiling is asked about the raised limit, never less. */
    @Test void aQuickCallsLimitAsSentIsNeverAboveTheLimitAllowed() {
        DriveClient.ROUTER_FOR_TESTS = null;
        DriveClient.HOSTED_FOR_TESTS = true;
        double[] p = {0, 1000};   // a completion token is $0.001: 4,096 of them $4.096, 400 of them $0.40
        Ceiling small = new Ceiling(1.0);
        assertThrows(Ceiling.Reached.class, () -> new DriveClient(url(), "m").ceiling(small, p).classify(ask("decide"), 400));
        assertTrue(bodies.isEmpty(), "under the raised limit the call does not fit: it is not made");
        Ceiling big = new Ceiling(5.0);
        new DriveClient(url(), "m").ceiling(big, p).classify(ask("decide"), 400);
        int sent = bodies.get(0).path("max_tokens").asInt();
        assertEquals(4096, sent, bodies.get(0).toString());
        assertTrue(sent * 0.001 <= 5.0, "the limit sent fits the ceiling");
    }

    /** 8: a cache write is priced at the fourth saved price; the bound takes the dearer of input and write; on the Claude API with none saved, twice input. */
    @Test void cacheWritesAtTheirOwnPriceAndTheBoundAtTheDearer() {
        answer200 = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":10,\"cache_creation_input_tokens\":400,\"prompt_tokens_details\":{\"cached_tokens\":100}}}";
        DriveClient.ROUTER_FOR_TESTS = null;
        Ceiling c = new Ceiling(100);
        new DriveClient(url(), "m").ceiling(c, new double[]{1, 10, 0.1, 2}).chat(ask("hello"), null, 100);
        assertEquals((500 * 1 + 100 * 0.1 + 400 * 2 + 10 * 10) / 1e6, c.spent(), 1e-12, "500 plain, 100 read, 400 written, 10 out");
        assertEquals(2.0, DriveClient.writePrice(new double[]{1, 10, 0.1, 2}, false));
        assertEquals(2.0, DriveClient.writePrice(new double[]{1, 10}, true), "the Claude API with no write price: twice input");
        assertEquals(1.0, DriveClient.writePrice(new double[]{1, 10}, false), "other hosts: as before");
        Ceiling tight = new Ceiling(0.0000001);
        Ceiling.Reached r = assertThrows(Ceiling.Reached.class, () -> new DriveClient(url(), "m").ceiling(tight, new double[]{1, 0, 0, 3}).chat(ask("x".repeat(300)), null, 1));
        // the prompt is counted from the request as it goes (its JSON around the 300 characters); each of its tokens at the write price of $3
        Matcher counted = Pattern.compile("\\$(\\d+\\.\\d{4}) \\(([\\d,]+) prompt tokens as counted").matcher(r.getMessage());
        assertTrue(counted.find(), r.getMessage());
        long tokens = Long.parseLong(counted.group(2).replace(",", ""));
        assertTrue(tokens >= 100, "at least the 300 characters' 100: " + r.getMessage());
        assertEquals(String.format(Locale.ROOT, "%.4f", tokens * 3 / 1e6), counted.group(1), "bounded at the write price of $3: " + r.getMessage());
    }

    /** 11: a call that went out and whose cost never came back counts at its worst case; an answer of 503 before generating is not counted. */
    @Test void aCallWhoseCostNeverCameBackCountsAtItsWorstCase() {
        DriveClient.ROUTER_FOR_TESTS = null;
        answer200 = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}";   // no usage
        Ceiling c = new Ceiling(100);
        new DriveClient(url(), "m").ceiling(c, new double[]{0, 1000}).chat(ask("hello"), null, 100);
        assertEquals(0.1, c.spent(), 1e-9, "100 completion tokens at $0.001 each, the most it could have cost");
        assertEquals(0.1, c.assumed(), 1e-9);

        answer200 = "{\"error\":{\"message\":\"provider failed during generation\",\"code\":502}}";   // OpenRouter's error after it began
        Ceiling e = new Ceiling(100);
        assertThrows(RuntimeException.class, () -> new DriveClient(url(), "m").ceiling(e, new double[]{0, 1000}).chat(ask("hello"), null, 100));
        assertEquals(0.1, e.assumed(), 1e-9);

        answer200 = null;
        status = 503;
        refusal = "{\"error\":\"overloaded\"}";
        Ceiling none = new Ceiling(100);
        assertThrows(RuntimeException.class, () -> new DriveClient(url(), "m").ceiling(none, new double[]{0, 1000}).chat(ask("hello"), null, 100));
        assertEquals(0.0, none.spent(), "answered 503 before generating: nothing is counted");
    }

    /**
     * 7: the operator's template switch (CODEZAIKU_DRIVE_TEMPLATE_KWARGS, thinking off) on a hosted API's shape raises a turn's limit to
     * 4,096 after the turn asked for 1,000. The ceiling is asked about the request as it goes: a ceiling that 1,000 tokens fit and 4,096
     * do not lets nothing out at the floor of 4,096, and with the floor set lower the limit that goes out is the one allowed.
     */
    @Test void aTemplateSwitchOnAHostedShapeIsHeldToTheCeilingAsItGoesOut() throws Exception {
        DriveClient.ROUTER_FOR_TESTS = null;
        DriveClient.HOSTED_FOR_TESTS = true;
        Config.set("CODEZAIKU_DRIVE_TEMPLATE_KWARGS", "{\"enable_thinking\":false}");
        double[] p = {0, 1000};   // a completion token is $0.001: 1,000 of them $1, 4,096 of them $4.096
        Ceiling atTheFloor = new Ceiling(2.0);
        assertThrows(Ceiling.Reached.class, () -> new DriveClient(url(), "m").ceiling(atTheFloor, p).chat(ask("work"), null, 1000));
        assertTrue(bodies.isEmpty(), "4,096 at the floor does not fit $2: not sent");

        Config.set("CODEZAIKU_RUN_CEILING_FLOOR", "1000");
        Ceiling c = new Ceiling(2.0);
        DriveClient d = new DriveClient(url(), "m").ceiling(c, p);
        d.chat(ask("work"), null, 1000);
        int sent = bodies.get(0).path("max_tokens").asInt();
        assertEquals(2000, sent, "lowered from the 4,096 the shape asked to the 2,000 that fit: " + bodies.get(0));
        assertEquals(d.lastMaxTokens(), sent, "what went out is what was allowed");
        assertFalse(bodies.get(0).has("chat_template_kwargs"), "the hosted shape, as it went: " + bodies.get(0));
    }

    /** The gate reads a request's completion limit in every API's own field, and holds each to what is allowed. */
    @Test void theLimitIsReadAndHeldInEveryApisField() throws Exception {
        for (String[] shape : new String[][]{
                {"{\"max_tokens\":4096}", "{\"max_tokens\":100}"},
                {"{\"max_completion_tokens\":4096}", "{\"max_completion_tokens\":100}"},
                {"{\"max_output_tokens\":4096}", "{\"max_output_tokens\":100}"},
                {"{\"inferenceConfig\":{\"maxTokens\":4096,\"temperature\":0.7}}", "{\"inferenceConfig\":{\"maxTokens\":100,\"temperature\":0.7}}"},
                {"{\"max_tokens\":50,\"max_completion_tokens\":4096}", "{\"max_tokens\":50,\"max_completion_tokens\":100}"}}) {
            var body = (ObjectNode) M.readTree(shape[0]);
            assertEquals(4096, DriveClient.limitIn(body), shape[0]);
            DriveClient.limitTo(body, 100);
            assertEquals(M.readTree(shape[1]), body, shape[0]);
        }
        assertEquals(-1, DriveClient.limitIn((ObjectNode) M.readTree("{\"messages\":[]}")), "a request without a limit");
        IllegalStateException none = assertThrows(IllegalStateException.class,
                () -> new DriveClient(url(), "m").ceiling(new Ceiling(5), new double[]{1, 1}).sending("{\"model\":\"m\"}"));
        assertTrue(none.getMessage().contains("without a completion limit"), none.getMessage());
    }
}

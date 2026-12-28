package org.codezaiku.drive.openai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.Config;
import org.junit.jupiter.api.Test;
import org.codezaiku.testsupport.RecordingGate;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** The client's own behaviour: the headers and the address, the waits the limits ask for, a spent account that is not waited for, a failed reply, the output cap learnt. */
class OpenAITest {

    static final ObjectMapper M = new ObjectMapper();
    record Sent(String method, URI uri, Map<String, String> headers, String body) { }

    /** A transport that answers from a script and keeps what was sent. */
    static final class Script implements OpenAI.Transport {
        final List<OpenAI.Answer> answers = new ArrayList<>(); final List<Sent> sent = new ArrayList<>();
        Script then(int status, String body, String... headers) { Map<String, String> h = new HashMap<>(); for (int i = 0; i + 1 < headers.length; i += 2) h.put(headers[i], headers[i + 1]); answers.add(new OpenAI.Answer(status, body, h)); return this; }
        @Override public OpenAI.Answer send(String method, URI uri, Map<String, String> headers, String body, Duration timeout) {
            sent.add(new Sent(method, uri, headers, body));
            if (answers.isEmpty()) throw new IllegalStateException("no answer scripted for " + uri);
            return answers.remove(0);
        }
    }

    static ObjectNode ask() { ObjectNode b = M.createObjectNode(); b.put("max_tokens", 50); b.putArray("messages").addObject().put("role", "user").put("content", "hi"); return b; }
    static final String OK = "{\"id\":\"resp_1\",\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"hello\"}]}],\"usage\":{\"input_tokens\":3,\"output_tokens\":1}}";

    @Test
    void theHeadersTheAddressAndTheReply() throws Exception {
        Script t = new Script().then(200, OK);
        List<Long> slept = new ArrayList<>();
        OpenAI o = new OpenAI("https://api.openai.com/v1/", () -> "sk-test", t, slept::add);
        ObjectNode r = o.chat("gpt-6.1-sol", ask(), Duration.ofSeconds(5));
        assertEquals("hello", r.path("choices").get(0).path("message").path("content").asText());
        Sent s = t.sent.get(0);
        assertEquals("https://api.openai.com/v1/responses", s.uri().toString(), "the /v1 typed on the end is not doubled");
        assertEquals("Bearer sk-test", s.headers().get("authorization")); assertEquals("application/json", s.headers().get("content-type"));
        assertEquals("gpt-6.1-sol", M.readTree(s.body()).path("model").asText()); assertEquals(50, M.readTree(s.body()).path("max_output_tokens").asInt());
        assertTrue(slept.isEmpty());
        assertTrue(OpenAI.is("https://api.openai.com") && OpenAI.is("openai") && OpenAI.is("https://api.openai.com/v1/") && !OpenAI.is("https://openrouter.ai/api/v1") && !OpenAI.is("http://localhost:8080"));
        assertEquals("https://api.openai.com", OpenAI.base("openai"));
        OpenAI noKey = new OpenAI("", () -> "", t, slept::add);
        assertTrue(assertThrows(OpenAI.Refused.class, () -> noKey.chat("m", ask(), Duration.ofSeconds(5))).getMessage().contains("needs a key"));
    }

    @Test
    void aRateLimitIsWaitedOutAsTheHeadersSayAndASpentAccountIsNot() {
        String limited = "{\"error\":{\"type\":\"rate_limit_error\",\"message\":\"too many tokens\",\"code\":\"rate_limit_exceeded\"}}";
        Script t = new Script().then(429, limited, "retry-after", "7").then(429, limited, "x-ratelimit-reset-tokens", "1m2.5s").then(429, limited).then(200, OK);
        List<Long> slept = new ArrayList<>();
        OpenAI o = new OpenAI(null, () -> "k", t, slept::add);
        assertEquals("hello", o.chat("m", ask(), Duration.ofSeconds(5)).path("choices").get(0).path("message").path("content").asText());
        assertEquals(List.of(7_000L, 62_500L, 15_000L), slept, "retry-after in seconds, then the tokens' reset, then a growing default");
        String spent = "{\"error\":{\"type\":\"insufficient_quota\",\"message\":\"You exceeded your current quota\",\"code\":\"insufficient_quota\"}}";
        OpenAI o2 = new OpenAI(null, () -> "k", new Script().then(429, spent), slept::add);
        OpenAI.Refused r = assertThrows(OpenAI.Refused.class, () -> o2.chat("m", ask(), Duration.ofSeconds(5)));
        assertEquals(429, r.status); assertTrue(r.getMessage().contains("no credit left"), r.getMessage());
        assertEquals(3, slept.size(), "a spent account is not waited for");
        Script always = new Script(); for (int i = 0; i < 8; i++) always.then(429, limited);
        OpenAI o3 = new OpenAI(null, () -> "k", always, slept::add);
        assertTrue(assertThrows(OpenAI.Refused.class, () -> o3.chat("m", ask(), Duration.ofSeconds(5))).getMessage().contains("six waits"));
        assertEquals(1_500L, OpenAI.durationMillis("1.5s")); assertEquals(6L, OpenAI.durationMillis("6ms")); assertEquals(3_600_000L + 120_000L, OpenAI.durationMillis("1h2m0s")); assertEquals(0L, OpenAI.durationMillis("soon"));
    }

    @Test
    void anOverloadIsTriedAgainWithAGrowingWaitAndTheMinutesTokensArePaced() {
        Script t = new Script().then(503, "{\"error\":{\"message\":\"overloaded\"}}").then(500, "oops").then(200, OK, "x-ratelimit-remaining-tokens", "1500", "x-ratelimit-reset-tokens", "2s").then(200, OK);
        List<Long> slept = new ArrayList<>();
        OpenAI o = new OpenAI(null, () -> "k", t, slept::add);
        o.chat("m", ask(), Duration.ofSeconds(5));
        assertEquals(List.of(2_000L, 4_000L), slept, "2 s, then 4 s");
        o.chat("m", ask(), Duration.ofSeconds(5));
        assertEquals(3, slept.size(), "the next call waited for the minute's reset"); assertTrue(slept.get(2) > 0 && slept.get(2) <= 2_000, "about the reset the header gave: " + slept.get(2));
        Script dead = new Script(); for (int i = 0; i < 6; i++) dead.then(502, "bad gateway");
        OpenAI o2 = new OpenAI(null, () -> "k", dead, slept::add);
        assertTrue(assertThrows(OpenAI.Refused.class, () -> o2.chat("m", ask(), Duration.ofSeconds(5))).getMessage().contains("five tries"));
    }

    @Test
    void aRefusalAFailedReplyAndTheOutputCapLearnt() throws Exception {
        Script t = new Script().then(400, "{\"error\":{\"message\":\"Unsupported value: 'reasoning.effort' does not support 'none' with this model.\",\"type\":\"invalid_request_error\"}}");
        List<Long> slept = new ArrayList<>();
        OpenAI o = new OpenAI(null, () -> "k", t, slept::add);
        OpenAI.Refused r = assertThrows(OpenAI.Refused.class, () -> o.chat("m", ask(), Duration.ofSeconds(5)));
        assertEquals(400, r.status); assertTrue(r.getMessage().contains("does not support 'none'"), r.getMessage());
        Script failed = new Script().then(200, "{\"id\":\"resp_2\",\"status\":\"failed\",\"error\":{\"code\":\"server_error\",\"message\":\"The model produced invalid output\"},\"output\":[]}");
        OpenAI o2 = new OpenAI(null, () -> "k", failed, slept::add);
        assertTrue(assertThrows(OpenAI.Refused.class, () -> o2.chat("m", ask(), Duration.ofSeconds(5))).getMessage().contains("invalid output"), "a reply that failed is a refusal, never an empty answer");
        // the cap: ours is capped at what the model can write, and what a refusal names is learnt and asked once more
        Script cap = new Script().then(400, "{\"error\":{\"message\":\"Invalid 'max_output_tokens': integer above maximum value. Expected a value <= 65536, but got 128000 instead.\"}}").then(200, OK);
        OpenAI o3 = new OpenAI(null, () -> "k", cap, slept::add);
        ObjectNode big = ask(); big.put("max_tokens", 500_000);
        assertEquals("hello", o3.chat("small-model", big, Duration.ofSeconds(5)).path("choices").get(0).path("message").path("content").asText());
        assertEquals(128_000, M.readTree(cap.sent.get(0).body()).path("max_output_tokens").asInt(), "first the default cap");
        assertEquals(65_536, M.readTree(cap.sent.get(1).body()).path("max_output_tokens").asInt(), "then the cap the API named");
        assertEquals(65_536, o3.maxOutput("small-model")); assertEquals(128_000, o3.maxOutput("other"));
        assertEquals(272_000, OpenAI.DEFAULT_CONTEXT, "the standard-price tier, the models list saying nothing");
        assertEquals(Config.getInt("CODEZAIKU_CTX", OpenAI.DEFAULT_CONTEXT), o3.contextWindow("gpt-6.1-sol"), "CODEZAIKU_CTX wins (the test suite sets it)");
        Script models = new Script().then(200, "{\"data\":[{\"id\":\"gpt-6.1-sol\"},{\"id\":\"gpt-6-luna\"}]}").then(401, "{\"error\":{\"message\":\"bad key\"}}");
        OpenAI o4 = new OpenAI(null, () -> "k", models, slept::add);
        assertEquals(List.of("gpt-6.1-sol", "gpt-6-luna"), o4.models()); assertFalse(o4.reachable(), "a key the models list refuses does not open the API");
    }

    /** Every request of a reply passes the drive's gate with its body as it goes (the Responses form, its floor for a quick call), a resend too; what goes out is what the gate gave, and an error answer is said to have generated nothing. */
    @Test
    void everyRequestPassesTheGateAsItGoesOut() throws Exception {
        Script t = new Script().then(503, "{\"error\":{\"message\":\"busy\"}}").then(200, OK);
        RecordingGate g = new RecordingGate(2000);
        OpenAI o = new OpenAI(null, () -> "k", t, ms -> { }).gate(g);
        ObjectNode b = ask();   // a turn's budget of 50 tokens
        b.putObject("chat_template_kwargs").put("enable_thinking", false);   // a template's switch, as the operator's setting puts it: the Responses form raises the budget
        o.chat("gpt-gate", b, Duration.ofSeconds(5));
        assertEquals(2, g.asked().size(), "the first send and the resend after the 503");
        for (var asked : g.asked()) assertEquals(4096, asked.path("max_output_tokens").asInt(), "asked about the body as shaped: " + asked);
        for (Sent s : t.sent) assertEquals(2000, M.readTree(s.body()).path("max_output_tokens").asInt(), "sent as the gate gave it");
        assertEquals(1, g.generatedNothingCount(), "the 503");
    }

    /** 1d, 1: a request whose connection was refused reached no server and costs nothing; one whose connection broke can have, and is counted. */
    @Test
    void aRequestThatReachedNoServerIsSaidToHaveGeneratedNothing() {
        RecordingGate refused = new RecordingGate(2000), broke = new RecordingGate(2000);
        OpenAI.Transport refusing = (m, u, h, b, t) -> { throw new ConnectException("Connection refused"); };
        OpenAI.Transport breaking = (m, u, h, b, t) -> { throw new IOException("Connection reset"); };
        assertThrows(RuntimeException.class, () -> new OpenAI(null, () -> "k", refusing, ms -> { }).gate(refused).chat("gpt-gate", ask(), Duration.ofSeconds(5)));
        assertEquals(1, refused.generatedNothingCount());
        assertThrows(RuntimeException.class, () -> new OpenAI(null, () -> "k", breaking, ms -> { }).gate(broke).chat("gpt-gate", ask(), Duration.ofSeconds(5)));
        assertEquals(0, broke.generatedNothingCount());
    }

    static String sse(String... events) {
        StringBuilder sb = new StringBuilder();
        for (String e : events) sb.append("data: ").append(e).append("\n\n");
        return sb.toString();
    }

    static final String STREAM_OK = sse(
            "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_s\",\"status\":\"in_progress\"}}",
            "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"type\":\"reasoning\",\"id\":\"rs_1\"}}",
            "{\"type\":\"response.reasoning_summary_text.delta\",\"output_index\":0,\"delta\":\"thinking\"}",
            "{\"type\":\"response.output_item.added\",\"output_index\":1,\"item\":{\"type\":\"message\",\"id\":\"msg_1\"}}",
            "{\"type\":\"response.output_text.delta\",\"output_index\":1,\"delta\":\"hel\"}",
            "{\"type\":\"response.output_text.delta\",\"output_index\":1,\"delta\":\"lo\"}",
            "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_s\",\"model\":\"gpt-6.1-sol\",\"status\":\"completed\",\"output\":["
                    + "{\"type\":\"reasoning\",\"id\":\"rs_1\",\"summary\":[{\"type\":\"summary_text\",\"text\":\"thinking\"}],\"encrypted_content\":\"enc_1\"},"
                    + "{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"hello\"}]}],"
                    + "\"usage\":{\"input_tokens\":10,\"input_tokens_details\":{\"cached_tokens\":4},\"output_tokens\":2,\"total_tokens\":12}}}"
    );

    @Test
    void aStreamedCallSetsStreamTrueEmitsDeltasPreservesReasoningAndPaces() throws Exception {
        Script t = new Script()
                .then(400, "{\"error\":{\"message\":\"Invalid 'max_output_tokens': integer above maximum value. Expected a value <= 32768, but got 128000 instead.\"}}")
                .then(200, STREAM_OK, "x-ratelimit-remaining-tokens", "1000", "x-ratelimit-reset-tokens", "2s")
                .then(200, STREAM_OK);
        List<Long> slept = new ArrayList<>();
        OpenAI o = new OpenAI(null, () -> "k", t, slept::add);
        StringBuilder text = new StringBuilder(), think = new StringBuilder();
        ObjectNode big = ask(); big.put("max_tokens", 200_000);
        ObjectNode r = o.chat("stream-cap-model", big, Duration.ofSeconds(5), text::append, think::append);
        assertEquals("hello", text.toString());
        assertEquals("thinking", think.toString());
        assertEquals("hello", r.path("choices").get(0).path("message").path("content").asText());
        assertEquals("enc_1", r.path("choices").get(0).path("message").path(Responses.REASONING).get(0).path("encrypted_content").asText());
        assertTrue(M.readTree(t.sent.get(0).body()).path("stream").asBoolean(), "streaming sends stream: true");
        assertEquals(32_768, M.readTree(t.sent.get(1).body()).path("max_output_tokens").asInt(), "cap learnt on streaming 400");
        assertTrue(slept.isEmpty());
        o.chat("stream-cap-model", ask(), Duration.ofSeconds(5), text::append, null);
        assertEquals(1, slept.size(), "rate-limit headers on streamed 200 pace the next call");
        assertTrue(slept.get(0) > 0 && slept.get(0) <= 2_000);
    }

    @Test
    void streamRetriesBeforeStartButNeverAfterOutputStartsAndRespectsSendGate() {
        String preStartFail = sse(
                "{\"type\":\"response.created\",\"response\":{\"id\":\"r1\",\"status\":\"in_progress\"}}",
                "{\"type\":\"response.failed\",\"response\":{\"id\":\"r1\",\"status\":\"failed\",\"error\":{\"code\":\"server_error\",\"message\":\"transient\"}}}");
        String preStartRate = sse(
                "{\"type\":\"response.created\",\"response\":{\"id\":\"r2\",\"status\":\"in_progress\"}}",
                "{\"type\":\"error\",\"code\":\"rate_limit_exceeded\",\"message\":\"slow down\"}");
        Script retryScript = new Script()
                .then(503, "{\"error\":{\"message\":\"busy\"}}")
                .then(200, preStartFail)
                .then(200, preStartRate, "retry-after", "3")
                .then(200, STREAM_OK);
        RecordingGate g = new RecordingGate(2000);
        List<Long> slept = new ArrayList<>();
        OpenAI o = new OpenAI(null, () -> "k", retryScript, slept::add).gate(g);
        StringBuilder shown = new StringBuilder();
        ObjectNode r = o.chat("gpt-stream-retry", ask(), Duration.ofSeconds(5), shown::append, null);
        assertEquals("hello", r.path("choices").get(0).path("message").path("content").asText());
        assertEquals("hello", shown.toString());
        assertEquals(4, g.asked().size(), "initial send plus three retries before start");
        assertEquals(3, g.generatedNothingCount(), "all three failures before start generated nothing");
        assertEquals(3, slept.size());

        // Mid-stream failure AFTER output started must never retry and must never call generatedNothing.
        String midFail = sse(
                "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"type\":\"message\"}}",
                "{\"type\":\"response.output_text.delta\",\"output_index\":0,\"delta\":\"partial\"}",
                "{\"type\":\"response.failed\",\"response\":{\"status\":\"failed\",\"error\":{\"code\":\"server_error\",\"message\":\"dropped\"}}}");
        RecordingGate startedGate = new RecordingGate(2000);
        OpenAI mid = new OpenAI(null, () -> "k", new Script().then(200, midFail), ms -> fail("must not retry after start")).gate(startedGate);
        StringBuilder partial = new StringBuilder();
        OpenAI.Refused err = assertThrows(OpenAI.Refused.class, () -> mid.chat("gpt-mid", ask(), Duration.ofSeconds(5), partial::append, null));
        assertTrue(err.getMessage().contains("dropped"), err.getMessage());
        assertEquals("partial", partial.toString());
        assertEquals(1, startedGate.asked().size());
        assertEquals(0, startedGate.generatedNothingCount(), "tokens were emitted so generatedNothing must not be called");

        // Mid-stream IOException after delta must not call generatedNothing; ConnectException before start must call it.
        RecordingGate ioGate = new RecordingGate(2000);
        AtomicInteger attempts = new AtomicInteger();
        OpenAI.Transport midIo = new OpenAI.Transport() {
            @Override public OpenAI.Answer send(String m, URI u, Map<String, String> h, String b, Duration t) { throw new AssertionError(); }
            @Override public OpenAI.Answer send(String m, URI u, Map<String, String> h, String b, Duration t, Consumer<String> onLine) throws Exception {
                attempts.incrementAndGet();
                onLine.accept("data: {\"type\":\"response.output_text.delta\",\"output_index\":0,\"delta\":\"hi\"}");
                throw new IOException("connection reset");
            }
        };
        assertThrows(OpenAI.Refused.class, () -> new OpenAI(null, () -> "k", midIo, ms -> fail("no retry")).gate(ioGate).chat("m", ask(), Duration.ofSeconds(5), s -> { }, null));
        assertEquals(1, attempts.get());
        assertEquals(0, ioGate.generatedNothingCount());

        RecordingGate refusedGate = new RecordingGate(2000);
        OpenAI.Transport refusing = (m, u, h, b, t) -> { throw new ConnectException("Connection refused"); };
        assertThrows(OpenAI.Refused.class, () -> new OpenAI(null, () -> "k", refusing, ms -> { }).gate(refusedGate).chat("m", ask(), Duration.ofSeconds(5), s -> { }, null));
        assertEquals(1, refusedGate.generatedNothingCount());

        // Stream ending without response.completed after delta is an incomplete refusal and counted.
        RecordingGate cutGate = new RecordingGate(2000);
        OpenAI cut = new OpenAI(null, () -> "k", new Script().then(200, sse("{\"type\":\"response.output_text.delta\",\"output_index\":0,\"delta\":\"half\"}")), ms -> { }).gate(cutGate);
        assertTrue(assertThrows(OpenAI.Refused.class, () -> cut.chat("m", ask(), Duration.ofSeconds(5), s -> { }, null)).getMessage().contains("before it was complete"));
        assertEquals(0, cutGate.generatedNothingCount());
    }

    @Test
    void abortStopsRetryLoopAndResumeAfterAbortAllowsNextCall() {
        AtomicInteger calls = new AtomicInteger();
        OpenAI[] holder = new OpenAI[1];
        OpenAI.Transport t = (m, u, h, b, to) -> {
            if (calls.incrementAndGet() == 1) {
                holder[0].abort();
                return new OpenAI.Answer(503, "{\"error\":{\"message\":\"busy\"}}", Map.of());
            }
            return new OpenAI.Answer(200, STREAM_OK, Map.of());
        };
        OpenAI o = new OpenAI(null, () -> "k", t, ms -> fail("aborted call must not sleep or retry"));
        holder[0] = o;

        assertThrows(OpenAI.Refused.class, () -> o.chat("m", ask(), Duration.ofSeconds(5), s -> { }, null));
        assertEquals(1, calls.get());

        o.resumeAfterAbort();
        assertEquals("hello", o.chat("m", ask(), Duration.ofSeconds(5), s -> { }, null)
                .path("choices").get(0).path("message").path("content").asText());
        assertEquals(2, calls.get());
    }
}

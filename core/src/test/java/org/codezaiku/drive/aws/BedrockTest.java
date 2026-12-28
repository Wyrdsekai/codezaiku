package org.codezaiku.drive.aws;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.codezaiku.testsupport.RecordingGate;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
/** Bedrock with somebody's own AWS account: where the request goes, what happens when AWS is busy or refuses, and what the person is told. */
class BedrockTest {

    private static final ObjectMapper J = new ObjectMapper();
    private static final AwsCredentials.Keys KEYS = new AwsCredentials.Keys("AKIDEXAMPLE", "secret", "token", null, Instant.now());
    private static final String REPLY = "{\"output\":{\"message\":{\"content\":[{\"text\":\"hello\"}]}},\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":3,\"outputTokens\":1}}";

    private static ObjectNode ask() throws Exception { return (ObjectNode) J.readTree("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":50,\"tool_choice\":\"required\",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"finish\"}}]}"); }

    @Test
    void whereItGoesAndHowItIsSigned() throws Exception {
        List<String> seen = new ArrayList<>();
        Bedrock b = new Bedrock(new Bedrock.Settings("us-gov-west-1", "research"), (method, uri, headers, body, timeout) -> { seen.add(method + " " + uri + " " + headers.keySet()); return new Bedrock.Answer(200, REPLY); }, p -> { assertEquals("research", p); return KEYS; }, ms -> { });
        ObjectNode r = b.chat("us-gov.anthropic.claude-3-5-sonnet-20240620-v1:0", ask(), Duration.ofSeconds(5));
        assertEquals("hello", r.path("choices").get(0).path("message").path("content").asText());
        assertTrue(seen.get(0).startsWith("POST https://bedrock-runtime.us-gov-west-1.amazonaws.com/model/us-gov.anthropic.claude-3-5-sonnet-20240620-v1%3A0/converse "), seen.get(0));
        assertTrue(seen.get(0).contains("Authorization") && seen.get(0).contains("x-amz-security-token") && seen.get(0).contains("content-type"), seen.get(0));
        assertEquals("bedrock-runtime.cn-north-1.amazonaws.com.cn", new Bedrock.Settings("cn-north-1", "").runtimeHost());
    }

    @Test
    void busyIsWaitedOutRunOutCredentialsAreFetchedAnewAndAToolChoiceTheModelDoesNotTakeIsDropped() throws Exception {
        AtomicInteger calls = new AtomicInteger(), fetched = new AtomicInteger(), waited = new AtomicInteger();
        List<String> bodies = new ArrayList<>();
        Bedrock b = new Bedrock(new Bedrock.Settings("us-east-1", ""), (method, uri, headers, body, timeout) -> {
            bodies.add(new String(body, StandardCharsets.UTF_8));
            return switch (calls.incrementAndGet()) {
                case 1 -> new Bedrock.Answer(429, "{\"message\":\"Too many requests, please wait before trying again.\"}");
                case 2 -> new Bedrock.Answer(403, "{\"message\":\"The security token included in the request is expired\"}");
                case 3 -> new Bedrock.Answer(400, "{\"message\":\"This model doesn't support the toolConfig.toolChoice.any field.\"}");
                default -> new Bedrock.Answer(200, REPLY);
            };
        }, p -> { fetched.incrementAndGet(); return KEYS; }, ms -> waited.incrementAndGet());
        assertEquals("hello", b.chat("meta.llama3-1-70b-instruct-v1:0", ask(), Duration.ofSeconds(5)).path("choices").get(0).path("message").path("content").asText());
        assertEquals(4, calls.get());
        assertEquals(1, waited.get());
        assertTrue(bodies.get(2).contains("toolChoice") && !bodies.get(3).contains("toolChoice"), "asked again without the choice: " + bodies.get(3));
    }

    @Test
    void aRefusalIsSaidInWordsThePersonCanActOn() throws Exception {
        Bedrock denied = new Bedrock(new Bedrock.Settings("us-east-1", "research"), (m, u, h, body, t) -> new Bedrock.Answer(403, "{\"message\":\"User: arn:aws:sts::1:assumed-role/x is not authorized to perform: bedrock:InvokeModel on resource: …\"}"), p -> KEYS, ms -> { });
        Bedrock.Refused r = assertThrows(Bedrock.Refused.class, () -> denied.chat("anthropic.claude", ask(), Duration.ofSeconds(5)));
        assertTrue(r.getMessage().contains("Model access") && r.getMessage().contains("bedrock:InvokeModel") && r.getMessage().contains("AWS said: User:"), r.getMessage());
        Bedrock stale = new Bedrock(new Bedrock.Settings("us-east-1", "research"), (m, u, h, body, t) -> new Bedrock.Answer(403, "{\"message\":\"The security token included in the request is invalid\"}"), p -> KEYS, ms -> { });
        assertTrue(assertThrows(Bedrock.Refused.class, () -> stale.chat("x", ask(), Duration.ofSeconds(5))).getMessage().contains("aws sso login --profile research"));
        Bedrock profileOnly = new Bedrock(new Bedrock.Settings("us-east-1", ""), (m, u, h, body, t) -> new Bedrock.Answer(400, "{\"message\":\"Invocation of model ID anthropic.claude-sonnet-4 with on-demand throughput isn't supported. Retry your request with the ID or ARN of an inference profile\"}"), p -> KEYS, ms -> { });
        assertTrue(assertThrows(Bedrock.Refused.class, () -> profileOnly.chat("x", ask(), Duration.ofSeconds(5))).getMessage().contains("inference profile"));
    }

    @Test
    void theSettingsTheModelsAndAVector() throws Exception {
        assertTrue(Bedrock.is("bedrock") && Bedrock.is("bedrock:eu-west-1") && Bedrock.is("https://bedrock-runtime.us-east-1.amazonaws.com/openai/v1") && !Bedrock.is("http://localhost:8211"));
        assertEquals("eu-west-1", Bedrock.settings("bedrock:eu-west-1", k -> "", Map.of()).region());
        assertEquals(new Bedrock.Settings("ap-northeast-1", "team"), Bedrock.settings("bedrock", k -> k.endsWith("REGION") ? "ap-northeast-1" : "team", Map.of("AWS_REGION", "us-east-1")));
        assertEquals("us-west-2", Bedrock.settings("bedrock", k -> "", Map.of("AWS_DEFAULT_REGION", "us-west-2")).region());
        assertTrue(assertThrows(Bedrock.Refused.class, () -> Bedrock.settings("bedrock", k -> "", Map.of())).getMessage().contains("bedrock.region"));
        Bedrock b = new Bedrock(new Bedrock.Settings("us-east-1", ""), (m, u, h, body, t) -> new Bedrock.Answer(200, u.getPath().endsWith("/foundation-models")
                ? "{\"modelSummaries\":[{\"modelId\":\"anthropic.claude-sonnet-4-20250514-v1:0\",\"modelName\":\"Claude Sonnet 4\",\"providerName\":\"Anthropic\",\"inputModalities\":[\"TEXT\",\"IMAGE\"],\"outputModalities\":[\"TEXT\"],\"inferenceTypesSupported\":[\"INFERENCE_PROFILE\"],\"modelLifecycle\":{\"status\":\"ACTIVE\"}},"
                  + "{\"modelId\":\"amazon.titan-embed-text-v2:0\",\"modelName\":\"Titan Text Embeddings V2\",\"providerName\":\"Amazon\",\"inputModalities\":[\"TEXT\"],\"outputModalities\":[\"EMBEDDING\"],\"inferenceTypesSupported\":[\"ON_DEMAND\"],\"modelLifecycle\":{\"status\":\"ACTIVE\"}},"
                  + "{\"modelId\":\"stability.sd3\",\"outputModalities\":[\"IMAGE\"],\"inferenceTypesSupported\":[\"ON_DEMAND\"]},{\"modelId\":\"old.model\",\"outputModalities\":[\"TEXT\"],\"inferenceTypesSupported\":[\"ON_DEMAND\"],\"modelLifecycle\":{\"status\":\"LEGACY\"}}]}"
                : u.getPath().endsWith("/inference-profiles") ? "{\"inferenceProfileSummaries\":[{\"inferenceProfileId\":\"us.anthropic.claude-sonnet-4-20250514-v1:0\",\"inferenceProfileName\":\"US Claude Sonnet 4\",\"status\":\"ACTIVE\"}]}"
                : "{\"embedding\":[0.5,-0.25],\"inputTextTokenCount\":2}"), p -> KEYS, ms -> { });
        List<Bedrock.Model> models = b.models();
        assertEquals(List.of("anthropic.claude-sonnet-4-20250514-v1:0", "amazon.titan-embed-text-v2:0", "us.anthropic.claude-sonnet-4-20250514-v1:0"), models.stream().map(Bedrock.Model::id).toList());
        assertTrue(models.get(0).throughProfileOnly() && models.get(0).readsPictures() && models.get(1).embeds() && models.get(2).profile());
        assertArrayEquals(new float[]{0.5f, -0.25f}, b.embed("amazon.titan-embed-text-v2:0", "a text", 1024));
        assertEquals(200_000, Bedrock.contextWindow("us.anthropic.claude-sonnet-4-20250514-v1:0", 0));
        assertEquals(64_000, Bedrock.contextWindow("anything", 64_000));
        assertEquals(32_000, Bedrock.contextWindow("some.new-model", 0));
    }

    @Test
    void aModelThatWritesFewerTokensThanAskedForIsAskedForWhatItAllows() throws Exception {
        List<String> bodies = new ArrayList<>();
        Bedrock b = new Bedrock(new Bedrock.Settings("us-east-1", ""), (method, uri, headers, body, timeout) -> {
            String sent = new String(body, StandardCharsets.UTF_8); bodies.add(sent);
            return sent.contains("\"maxTokens\":64000") ? new Bedrock.Answer(400, "{\"message\":\"The maximum tokens you requested exceeds the model limit of 32768. Try again with a maximum tokens value that is lower than 32768.\"}") : new Bedrock.Answer(200, REPLY);
        }, p -> KEYS, ms -> { });
        ObjectNode ask = ask(); ask.put("max_tokens", 64000);
        assertEquals("hello", b.chat("small.writer-v1", ask, Duration.ofSeconds(5)).path("choices").get(0).path("message").path("content").asText());
        assertTrue(bodies.get(1).contains("\"maxTokens\":32768"), bodies.get(1));
        b.chat("small.writer-v1", ask, Duration.ofSeconds(5));
        assertEquals(3, bodies.size(), "the limit is remembered: the next request is not refused first");
        assertTrue(bodies.get(2).contains("\"maxTokens\":32768"));
    }

    /** Every request of a reply passes the drive's gate as it goes, before it is signed, a resend too; what is signed and sent is what the gate gave, and an error answer is said to have generated nothing. */
    @Test
    void everyRequestPassesTheGateAsItGoesOutBeforeItIsSigned() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<String> bodies = new ArrayList<>();
        RecordingGate g = new RecordingGate(20);
        Bedrock b = new Bedrock(new Bedrock.Settings("us-east-1", ""), (method, uri, headers, body, timeout) -> {
            bodies.add(new String(body, StandardCharsets.UTF_8));
            return calls.incrementAndGet() == 1 ? new Bedrock.Answer(429, "{\"message\":\"Too many requests, please wait before trying again.\"}") : new Bedrock.Answer(200, REPLY);
        }, p -> KEYS, ms -> { }).gate(g);
        b.chat("gate.writer-v1", ask(), Duration.ofSeconds(5));
        assertEquals(2, g.asked().size(), "the first send and the resend after the 429");
        for (var asked : g.asked()) assertEquals(50, asked.path("inferenceConfig").path("maxTokens").asInt(), "asked about the Converse body: " + asked);
        for (String s : bodies) assertEquals(20, J.readTree(s).path("inferenceConfig").path("maxTokens").asInt(), "signed and sent as the gate gave it");
        assertEquals(1, g.generatedNothingCount(), "the 429");
    }

    /** 1d, 1: a request whose connection was refused reached no server and costs nothing; one whose connection broke can have, and is counted. */
    @Test
    void aRequestThatReachedNoServerIsSaidToHaveGeneratedNothing() throws Exception {
        RecordingGate refused = new RecordingGate(20), broke = new RecordingGate(20);
        Bedrock r = new Bedrock(new Bedrock.Settings("us-east-1", ""), (m, u, h, body, t) -> { throw new ConnectException("Connection refused"); }, p -> KEYS, ms -> { }).gate(refused);
        assertThrows(Bedrock.Refused.class, () -> r.chat("gate.writer-v1", ask(), Duration.ofSeconds(5)));
        assertEquals(1, refused.generatedNothingCount());
        Bedrock b = new Bedrock(new Bedrock.Settings("us-east-1", ""), (m, u, h, body, t) -> { throw new IOException("Connection reset"); }, p -> KEYS, ms -> { }).gate(broke);
        assertThrows(Bedrock.Refused.class, () -> b.chat("gate.writer-v1", ask(), Duration.ofSeconds(5)));
        assertEquals(0, broke.generatedNothingCount());
    }

    private static byte[] eventBytes(String eventType, String json) {
        return EventStream.encode(Map.of(":message-type", "event", ":event-type", eventType), json.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] okStreamBytes() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(eventBytes("messageStart", "{\"role\":\"assistant\"}"));
        out.writeBytes(eventBytes("contentBlockStart", "{\"contentBlockIndex\":0,\"start\":{}}"));
        out.writeBytes(eventBytes("contentBlockDelta", "{\"contentBlockIndex\":0,\"delta\":{\"reasoningContent\":{\"text\":\"ponder\"}}}"));
        out.writeBytes(eventBytes("contentBlockStop", "{\"contentBlockIndex\":0}"));
        out.writeBytes(eventBytes("contentBlockStart", "{\"contentBlockIndex\":1,\"start\":{}}"));
        out.writeBytes(eventBytes("contentBlockDelta", "{\"contentBlockIndex\":1,\"delta\":{\"text\":\"hel\"}}"));
        out.writeBytes(eventBytes("contentBlockDelta", "{\"contentBlockIndex\":1,\"delta\":{\"text\":\"lo\"}}"));
        out.writeBytes(eventBytes("contentBlockStop", "{\"contentBlockIndex\":1}"));
        out.writeBytes(eventBytes("messageStop", "{\"stopReason\":\"end_turn\"}"));
        out.writeBytes(eventBytes("metadata", "{\"usage\":{\"inputTokens\":10,\"outputTokens\":4,\"totalTokens\":14,\"cacheReadInputTokens\":6,\"cacheWriteInputTokens\":2}}"));
        return out.toByteArray();
    }

    @Test
    void streamingPostsToConverseStreamAndDeliversDeltasWithTrailingMetadata() throws Exception {
        List<String> seen = new ArrayList<>();
        Bedrock.Transport transport = new Bedrock.Transport() {
            @Override public Bedrock.Answer send(String m, URI u, Map<String, String> h, byte[] body, Duration t) { throw new AssertionError("expected sendStream"); }
            @Override public Bedrock.Answer sendStream(String m, URI u, Map<String, String> h, byte[] body, Duration t, Consumer<EventStream.Frame> onFrame) throws Exception {
                seen.add(m + " " + u + " " + h.keySet());
                EventStream.readAll(new ByteArrayInputStream(okStreamBytes()), onFrame);
                return new Bedrock.Answer(200, "");
            }
        };
        Bedrock b = new Bedrock(new Bedrock.Settings("us-east-1", ""), transport, p -> KEYS, ms -> fail("no pause"));
        StringBuilder text = new StringBuilder(), think = new StringBuilder();
        ObjectNode r = b.chat("anthropic.claude-sonnet-4:0", ask(), Duration.ofSeconds(5), text::append, think::append);
        assertTrue(seen.get(0).startsWith("POST https://bedrock-runtime.us-east-1.amazonaws.com/model/anthropic.claude-sonnet-4%3A0/converse-stream "), seen.get(0));
        assertTrue(seen.get(0).contains("Authorization") && seen.get(0).contains("content-type"), seen.get(0));
        assertEquals("hello", text.toString());
        assertEquals("ponder", think.toString());
        assertEquals("hello", r.path("choices").get(0).path("message").path("content").asText());
        assertEquals("ponder", r.path("choices").get(0).path("message").path("reasoning_content").asText());
        assertEquals(10, r.path("usage").path("prompt_tokens").asLong());
        assertEquals(6, r.path("usage").path("cache_read_input_tokens").asLong());
        assertEquals(2, r.path("usage").path("cache_creation_input_tokens").asLong());
    }

    @Test
    void streamDeniedFallsBackToConverseAndRemembersIt() throws Exception {
        List<String> paths = new ArrayList<>();
        RecordingGate g = new RecordingGate(20);
        Bedrock.Transport transport = new Bedrock.Transport() {
            @Override public Bedrock.Answer send(String m, URI u, Map<String, String> h, byte[] body, Duration t) {
                paths.add(u.getPath());
                return new Bedrock.Answer(200, REPLY);
            }
            @Override public Bedrock.Answer sendStream(String m, URI u, Map<String, String> h, byte[] body, Duration t, Consumer<EventStream.Frame> onFrame) {
                paths.add(u.getPath());
                return new Bedrock.Answer(403, "{\"message\":\"User: arn:aws:sts::1:assumed-role/x is not authorized to perform: bedrock:InvokeModelWithResponseStream on resource: ...\"}");
            }
        };
        Bedrock b = new Bedrock(new Bedrock.Settings("us-east-1", ""), transport, p -> KEYS, ms -> { }).gate(g);
        ObjectNode r1 = b.chat("anthropic.claude", ask(), Duration.ofSeconds(5), s -> { }, null);
        assertEquals("hello", r1.path("choices").get(0).path("message").path("content").asText());
        assertEquals(2, paths.size());
        assertTrue(paths.get(0).endsWith("/converse-stream"));
        assertTrue(paths.get(1).endsWith("/converse"));
        assertEquals(1, g.generatedNothingCount(), "denied /converse-stream attempt generated nothing");

        // Second call goes directly to /converse without hitting /converse-stream again.
        ObjectNode r2 = b.chat("anthropic.claude", ask(), Duration.ofSeconds(5), s -> { }, null);
        assertEquals("hello", r2.path("choices").get(0).path("message").path("content").asText());
        assertEquals(3, paths.size());
        assertTrue(paths.get(2).endsWith("/converse"));

        // A 403 for InvokeModel (not InvokeModelWithResponseStream) does not fall back.
        Bedrock plainDenied = new Bedrock(new Bedrock.Settings("us-east-1", ""), (m, u, h, body, t) ->
                new Bedrock.Answer(403, "{\"message\":\"User is not authorized to perform: bedrock:InvokeModel on resource: ...\"}"), p -> KEYS, ms -> { });
        assertEquals(403, assertThrows(Bedrock.Refused.class, () -> plainDenied.chat("anthropic.claude", ask(), Duration.ofSeconds(5), s -> { }, null)).status);
    }

    @Test
    void streamExceptionBeforeFirstDeltaRetriesWhileAfterFirstDeltaNeverRetriesAndRespectsSendGate() throws Exception {
        AtomicInteger calls = new AtomicInteger(), waited = new AtomicInteger();
        RecordingGate retryGate = new RecordingGate(20);
        Bedrock.Transport retryTransport = new Bedrock.Transport() {
            @Override public Bedrock.Answer send(String m, URI u, Map<String, String> h, byte[] body, Duration t) { throw new AssertionError(); }
            @Override public Bedrock.Answer sendStream(String m, URI u, Map<String, String> h, byte[] body, Duration t, Consumer<EventStream.Frame> onFrame) throws Exception {
                return switch (calls.incrementAndGet()) {
                    case 1 -> new Bedrock.Answer(429, "{\"message\":\"Too many requests\"}");
                    case 2 -> {
                        onFrame.accept(new EventStream.Frame(Map.of(":message-type", "event", ":event-type", "messageStart"), "{\"role\":\"assistant\"}".getBytes(StandardCharsets.UTF_8)));
                        onFrame.accept(new EventStream.Frame(Map.of(":message-type", "exception", ":exception-type", "throttlingException"), "{\"message\":\"Slow down\"}".getBytes(StandardCharsets.UTF_8)));
                        yield new Bedrock.Answer(200, "");
                    }
                    case 3 -> new Bedrock.Answer(403, "{\"message\":\"The security token included in the request is expired\"}");
                    case 4 -> new Bedrock.Answer(400, "{\"message\":\"This model doesn't support the toolConfig.toolChoice.any field.\"}");
                    default -> {
                        EventStream.readAll(new ByteArrayInputStream(okStreamBytes()), onFrame);
                        yield new Bedrock.Answer(200, "");
                    }
                };
            }
        };
        Bedrock retryBedrock = new Bedrock(new Bedrock.Settings("us-east-1", ""), retryTransport, p -> KEYS, ms -> waited.incrementAndGet()).gate(retryGate);
        ObjectNode ok = retryBedrock.chat("stream.retry-v1", ask(), Duration.ofSeconds(5), s -> { }, null);
        assertEquals("hello", ok.path("choices").get(0).path("message").path("content").asText());
        assertEquals(5, calls.get());
        assertEquals(2, waited.get());
        assertEquals(5, retryGate.asked().size());
        assertEquals(4, retryGate.generatedNothingCount(), "429, pre-start exception frame, stale creds 403, and 400 toolChoice all generated nothing");

        // Exception frame AFTER first delta must not retry and must not call generatedNothing.
        RecordingGate midGate = new RecordingGate(20);
        Bedrock.Transport midExc = new Bedrock.Transport() {
            @Override public Bedrock.Answer send(String m, URI u, Map<String, String> h, byte[] body, Duration t) { throw new AssertionError(); }
            @Override public Bedrock.Answer sendStream(String m, URI u, Map<String, String> h, byte[] body, Duration t, Consumer<EventStream.Frame> onFrame) {
                onFrame.accept(new EventStream.Frame(Map.of(":message-type", "event", ":event-type", "contentBlockDelta"), "{\"contentBlockIndex\":0,\"delta\":{\"text\":\"part\"}}".getBytes(StandardCharsets.UTF_8)));
                onFrame.accept(new EventStream.Frame(Map.of(":message-type", "exception", ":exception-type", "throttlingException"), "{\"message\":\"cut midstream\"}".getBytes(StandardCharsets.UTF_8)));
                return new Bedrock.Answer(200, "");
            }
        };
        Bedrock mid = new Bedrock(new Bedrock.Settings("us-east-1", ""), midExc, p -> KEYS, ms -> fail("must not retry after delta")).gate(midGate);
        Bedrock.Refused err = assertThrows(Bedrock.Refused.class, () -> mid.chat("m", ask(), Duration.ofSeconds(5), s -> { }, null));
        assertTrue(err.getMessage().contains("cut midstream"), err.getMessage());
        assertEquals(1, midGate.asked().size());
        assertEquals(0, midGate.generatedNothingCount());

        // Mid-stream IOException after delta vs ConnectException before start.
        RecordingGate ioGate = new RecordingGate(20), refusedGate = new RecordingGate(20);
        Bedrock.Transport midIo = new Bedrock.Transport() {
            @Override public Bedrock.Answer send(String m, URI u, Map<String, String> h, byte[] body, Duration t) { throw new AssertionError(); }
            @Override public Bedrock.Answer sendStream(String m, URI u, Map<String, String> h, byte[] body, Duration t, Consumer<EventStream.Frame> onFrame) throws Exception {
                onFrame.accept(new EventStream.Frame(Map.of(":message-type", "event", ":event-type", "contentBlockDelta"), "{\"contentBlockIndex\":0,\"delta\":{\"text\":\"x\"}}".getBytes(StandardCharsets.UTF_8)));
                throw new IOException("connection reset");
            }
        };
        assertThrows(Bedrock.Refused.class, () -> new Bedrock(new Bedrock.Settings("us-east-1", ""), midIo, p -> KEYS, ms -> { }).gate(ioGate).chat("m", ask(), Duration.ofSeconds(5), s -> { }, null));
        assertEquals(0, ioGate.generatedNothingCount());

        Bedrock refusing = new Bedrock(new Bedrock.Settings("us-east-1", ""), (m, u, h, body, t) -> { throw new ConnectException("Connection refused"); }, p -> KEYS, ms -> { }).gate(refusedGate);
        assertThrows(Bedrock.Refused.class, () -> refusing.chat("m", ask(), Duration.ofSeconds(5), s -> { }, null));
        assertEquals(1, refusedGate.generatedNothingCount());
    }

    @Test
    void abortStopsRetryLoopAndResumeAfterAbortAllowsNextCall() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Bedrock[] holder = new Bedrock[1];
        Bedrock.Transport t = new Bedrock.Transport() {
            @Override public Bedrock.Answer send(String m, URI u, Map<String, String> h, byte[] body, Duration to) { throw new AssertionError(); }
            @Override public Bedrock.Answer sendStream(String m, URI u, Map<String, String> h, byte[] body, Duration to, Consumer<EventStream.Frame> onFrame) throws Exception {
                if (calls.incrementAndGet() == 1) {
                    holder[0].abort();
                    return new Bedrock.Answer(429, "{\"message\":\"Too many requests\"}");
                }
                EventStream.readAll(new ByteArrayInputStream(okStreamBytes()), onFrame);
                return new Bedrock.Answer(200, "");
            }
        };
        Bedrock b = new Bedrock(new Bedrock.Settings("us-east-1", ""), t, p -> KEYS, ms -> fail("aborted call must not sleep or retry"));
        holder[0] = b;

        assertThrows(Bedrock.Refused.class, () -> b.chat("m", ask(), Duration.ofSeconds(5), s -> { }, null));
        assertEquals(1, calls.get());

        b.resumeAfterAbort();
        assertEquals("hello", b.chat("m", ask(), Duration.ofSeconds(5), s -> { }, null)
                .path("choices").get(0).path("message").path("content").asText());
        assertEquals(2, calls.get());
    }
}

package org.codezaiku.testsupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.drive.SendGate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A gate for the tests of a drive's API clients: it keeps every body it is asked about, gives each back with its completion limit
 * held to {@code allowed} (so a test sees that what goes out is what the gate gave), and counts the answers said to have generated
 * nothing.
 */
public final class RecordingGate implements SendGate {

    private static final ObjectMapper J = new ObjectMapper();
    private final int allowed;
    private final List<String> asked = new ArrayList<>();
    private final AtomicInteger nothing = new AtomicInteger();

    public RecordingGate(int allowed) { this.allowed = allowed; }

    @Override public synchronized String sending(String body) {
        asked.add(body);
        try {
            ObjectNode b = (ObjectNode) J.readTree(body);
            for (String f : new String[]{"max_tokens", "max_completion_tokens", "max_output_tokens"}) if (b.has(f)) b.put(f, Math.min(b.path(f).asInt(), allowed));
            JsonNode converse = b.path("inferenceConfig");
            if (converse.has("maxTokens")) ((ObjectNode) converse).put("maxTokens", Math.min(converse.path("maxTokens").asInt(), allowed));
            return b.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Override public void generatedNothing() { nothing.incrementAndGet(); }

    /** Every body the gate was asked about, oldest first, as it was asked. */
    public synchronized List<JsonNode> asked() {
        List<JsonNode> out = new ArrayList<>();
        for (String s : asked) { try { out.add(J.readTree(s)); } catch (Exception e) { throw new IllegalStateException(e); } }
        return out;
    }

    /** How many answers were said to have generated nothing. */
    public int generatedNothingCount() { return nothing.get(); }
}

package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.chat.LiveSteps;

import java.util.ArrayList;
import java.util.List;

/**
 * Updates the live progress checklist shown to the user in CLI and Web UI during multi-step work.
 */
public final class UpdateStepsTool implements Tool {

    public static final String NAME = "update_steps";
    private final LiveSteps steps;

    public UpdateStepsTool(LiveSteps steps) {
        this.steps = steps;
    }

    @Override public String name() { return NAME; }

    @Override
    public String description() {
        return "Show or update a live ordered checklist (up to 12 steps) of the current multi-step plan. "
                + "Send the full list each call; mark active work 'in_progress' and finished work 'done'.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode p = j.createObjectNode();
        p.put("type", "object");
        ObjectNode props = p.putObject("properties");
        ObjectNode arr = props.putObject("steps");
        arr.put("type", "array")
           .put("description", "Full ordered checklist (at most 12 steps). Replaces any previous list.");
        ObjectNode item = arr.putObject("items");
        item.put("type", "object");
        ObjectNode ip = item.putObject("properties");
        ip.putObject("title").put("type", "string")
          .put("description", "Short imperative step title (2-8 words).");
        ObjectNode st = ip.putObject("status");
        st.put("type", "string");
        ArrayNode vals = st.putArray("enum");
        vals.add("pending").add("in_progress").add("done").add("skipped").add("failed");
        item.putArray("required").add("title").add("status");
        p.putArray("required").add("steps");
        return p;
    }

    @Override
    public String execute(JsonNode args) {
        JsonNode node = args.path("steps");
        if (!node.isArray()) return "ERROR: steps array is required.";
        List<LiveSteps.Step> parsed = new ArrayList<>();
        for (JsonNode item : node) {
            String title = item.path("title").asText("").strip();
            if (title.isEmpty()) continue;
            LiveSteps.Status status = LiveSteps.Status.parse(item.path("status").asText("pending"));
            parsed.add(new LiveSteps.Step(title, status));
        }
        List<LiveSteps.Step> saved = steps.update(parsed);
        int done = 0;
        for (LiveSteps.Step s : saved) if (s.status() == LiveSteps.Status.DONE) done++;
        return "Updated checklist (" + done + "/" + saved.size() + " done).";
    }
}

package org.codezaiku.subagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.tools.Tool;

/**
 * Sends a follow-up prompt to a previously completed subagent (by {@code agent_id}, e.g.
 * {@code agent-1}), resuming its retained conversation context and worktree checkout instead of
 * spawning a redundant fresh subagent.
 */
public final class SubagentMessageTool implements Tool {

    public static final String NAME = "subagent_message";

    private final SubagentRunner runner;

    public SubagentMessageTool(SubagentRunner runner) {
        this.runner = runner;
    }

    @Override public String name() { return NAME; }

    @Override
    public String description() {
        return "Send a follow-up question or instruction to an already-run subagent (by its agent_id such as 'agent-1'), "
                + "preserving its retained conversation context and isolated worktree branch instead of starting from scratch.";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode root = j.createObjectNode().put("type", "object");
        ObjectNode props = root.putObject("properties");
        props.putObject("agent_id").put("type", "string")
                .put("description", "Subagent identifier returned by a prior `subagent` call (e.g. 'agent-1').");
        props.putObject("message").put("type", "string")
                .put("description", "Follow-up question, revision request, or verification step for that subagent.");
        props.putObject("max_turns").put("type", "integer")
                .put("description", "Optional turn budget for the follow-up (defaults to the subagent's prior limit).");
        root.putArray("required").add("agent_id").add("message");
        return root;
    }

    @Override
    public String execute(JsonNode args) {
        String agentId = args.path("agent_id").asText("").strip();
        String message = args.path("message").asText("").strip();
        int maxTurns = args.path("max_turns").asInt(0);
        if (agentId.isEmpty()) return "ERROR: agent_id is required.";
        if (message.isEmpty()) return "ERROR: message is required.";
        return runner.message(agentId, message, maxTurns).digest();
    }
}

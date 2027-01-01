package org.codezaiku.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.codezaiku.exec.HostFleet;
import org.codezaiku.exec.RemoteOutside;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * {@code fleet_status}: parallel read-only status probe across attached compute/device hosts
 * (GPU VRAM/utilization/thermals, disk free, active detached jobs, connected mobile devices)
 * plus a listing of saved unattached profiles in {@code ~/.codezaiku/hosts.json}.
 */
public final class FleetStatusTool implements Tool {

    public static final String NAME = "fleet_status";
    private static final ObjectMapper J = new ObjectMapper();

    private final Path root;

    public FleetStatusTool(Path root) {
        this.root = root;
    }

    @Override public String name() { return NAME; }

    @Override
    public String description() {
        return "Inspect live GPU VRAM/utilization/thermals, disk space, active detached jobs, and "
                + "connected mobile devices across attached remote hosts in one call, plus list saved "
                + "compute-fleet profiles (~/.codezaiku/hosts.json).";
    }

    @Override
    public ObjectNode parametersSchema(ObjectMapper j) {
        ObjectNode s = j.createObjectNode().put("type", "object");
        ObjectNode p = s.putObject("properties");
        p.putObject("host").put("type", "string")
                .put("description", "Optional single attached host to probe; omit to probe all attached hosts.");
        return s;
    }

    @Override
    public String execute(JsonNode args) throws Exception {
        String target = args.path("host").asText("").strip();
        List<String> attached = RemoteOutside.attached(root);
        Map<String, HostFleet.HostProfile> saved = HostFleet.all();

        ObjectNode out = J.createObjectNode();
        ArrayNode probed = out.putArray("attached");
        for (String spec : attached) {
            if (!target.isEmpty() && !spec.equalsIgnoreCase(target)) continue;
            probed.add(RemoteOutside.probeFleetHost(root, spec, saved.get(spec)));
        }

        ArrayNode unattached = out.putArray("savedUnattached");
        for (HostFleet.HostProfile hp : saved.values()) {
            boolean isAttached = attached.stream().anyMatch(a -> a.equalsIgnoreCase(hp.name()));
            if (!isAttached) {
                ObjectNode u = unattached.addObject();
                u.put("name", hp.name());
                ArrayNode r = u.putArray("roles");
                for (String role : hp.roles()) r.add(role);
                if (hp.maxGpuTempC() > 0) u.put("maxGpuTempC", hp.maxGpuTempC());
                u.put("hint", "Not attached to this session — attach with `/remote add " + hp.name() + "`");
            }
        }
        return J.writerWithDefaultPrettyPrinter().writeValueAsString(out);
    }
}

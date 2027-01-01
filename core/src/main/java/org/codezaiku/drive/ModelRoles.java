package org.codezaiku.drive;

import org.codezaiku.Config;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Role-based heterogeneous model routing across local servers and hosted APIs.
 *
 * <p>Allows a user with multiple GPUs/machines and hosted providers to assign specialized roles
 * ({@code director}, {@code fast}, {@code vision}, {@code code}, {@code watchdog}) to named saved
 * models via {@code codezaiku model role <role> <saved-model|clear>}. Strictly enforces
 * {@link Auto#isPrivate(Path)} so private projects never route to hosted endpoints.
 */
public final class ModelRoles {

    public static final List<String> ROLES = List.of("director", "fast", "vision", "code", "watchdog");

    private ModelRoles() { }

    public static boolean isRole(String name) {
        if (name == null || name.isBlank()) return false;
        return ROLES.contains(name.strip().toLowerCase(Locale.ROOT));
    }

    public static String configKey(String role) {
        if (!isRole(role)) throw new IllegalArgumentException("Unknown role '" + role + "'. Use: " + String.join(", ", ROLES));
        return "CODEZAIKU_ROLE_" + role.strip().toUpperCase(Locale.ROOT);
    }

    /** Returns the saved model name explicitly configured for {@code role}, or {@code ""} if unset. */
    public static String configured(String role) {
        if (!isRole(role)) return "";
        return Config.get(configKey(role), "").strip();
    }

    /** Persists a saved model assignment (or clears it when {@code modelName} is blank / {@code clear} / {@code auto}). */
    public static void set(String role, String modelName) throws IOException {
        String key = configKey(role);
        String val = modelName == null ? "" : modelName.strip();
        if (val.isEmpty() || val.equalsIgnoreCase("clear") || val.equalsIgnoreCase("auto") || val.equalsIgnoreCase("none")) {
            Config.set(key, "");
            return;
        }
        SavedModels.Entry entry = SavedModels.get(val);
        if (entry == null) {
            throw new IllegalArgumentException("Unknown saved model '" + val + "'. Run `codezaiku model list` to see saved names.");
        }
        Config.set(key, entry.name());
    }

    /** Map of all roles to their configured saved model name (empty string when unset). */
    public static Map<String, String> allConfigured() {
        Map<String, String> out = new LinkedHashMap<>();
        for (String r : ROLES) out.put(r, configured(r));
        return out;
    }

    /**
     * Resolves a role ({@code director}, {@code fast}, {@code vision}, {@code code}, {@code watchdog})
     * into a concrete {@link SavedModels.Entry}, honoring {@code .codezaiku/private} local-only policy.
     * Returns {@code null} when no suitable entry is configured so the caller can keep its session default.
     */
    public static SavedModels.Entry resolve(String role, Path projectRoot) {
        if (!isRole(role)) return null;
        boolean localOnly = projectRoot != null && Auto.isPrivate(projectRoot);
        String low = role.strip().toLowerCase(Locale.ROOT);

        // 1. Explicit user role binding
        String explicit = configured(low);
        if (!explicit.isEmpty()) {
            SavedModels.Entry e = SavedModels.get(explicit);
            if (e != null && isPermitted(e, localOnly)) {
                if (!"vision".equals(low) || e.seesLikely()) {
                    return e;
                }
            }
        }

        // 2. Sensible role-aware fallback
        return switch (low) {
            case "vision" -> SavedModels.seeing(localOnly);
            case "watchdog" -> pickLocalFreeModel();
            case "fast" -> pickFastModel(localOnly);
            default -> null;
        };
    }

    private static boolean isPermitted(SavedModels.Entry e, boolean localOnly) {
        if (e == null || e.drive() == null || e.drive().isBlank()) return false;
        return !localOnly || Ceiling.ownNetwork(e.drive());
    }

    private static SavedModels.Entry pickLocalFreeModel() {
        SavedModels.Entry fallback = null;
        for (SavedModels.Entry e : SavedModels.all().values()) {
            if (e == null || e.drive() == null || !Ceiling.ownNetwork(e.drive())) continue;
            if (e.model() == null || e.model().isBlank()) continue;
            if (!SavedModels.DEFAULT.equals(e.name())) return e;
            if (fallback == null) fallback = e;
        }
        return fallback;
    }

    private static SavedModels.Entry pickFastModel(boolean localOnly) {
        // Prefer an explicit local model first (zero cost, fast on LAN), else cheapest Tier-B hosted model.
        SavedModels.Entry local = pickLocalFreeModel();
        if (local != null) return local;
        if (localOnly) return null;
        SavedModels.Entry best = null;
        double bestPrice = Double.MAX_VALUE;
        for (SavedModels.Entry e : SavedModels.all().values()) {
            if (e == null || e.drive() == null || e.model() == null || e.model().isBlank()) continue;
            double[] p = e.prices();
            double score = (p != null && p.length >= 2) ? (p[0] + p[1]) : 999.0;
            String m = e.model().toLowerCase(Locale.ROOT);
            if (m.contains("flash") || m.contains("mini") || m.contains("haiku") || m.contains("small")) {
                score *= 0.5;
            }
            if (score < bestPrice) {
                bestPrice = score;
                best = e;
            }
        }
        return best;
    }
}

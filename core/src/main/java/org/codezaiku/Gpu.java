package org.codezaiku;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * The GPU this Linux machine has, read the way the kernel tells it, never from a tool's exit code.
 *
 * <p>An NVIDIA card is one {@code nvidia-smi} can measure: a name and a memory size. A rented AMD box ships a stub
 * {@code nvidia-smi} that prints "nvidia-smi not found. This is AMD country." and exits 0 (2026-10-20); its exit code made
 * it an NVIDIA machine. An AMD GPU is a {@code /sys/class/drm/card*} device of vendor {@code 0x1002} with memory set aside
 * for it ({@code mem_info_vram_total}: a discrete card's own memory, or the carve-out the BIOS gives an APU); its compute
 * target ({@code gfx942}, {@code gfx1151}) comes from the kernel's compute topology, else from the PCI id of the chips
 * households buy. An Intel GPU is vendor {@code 0x8086}; it has no memory of its own, it shares the system's.
 *
 * <p>An AMD chip built into the processor ({@link #integrated}) has little set aside for it, often half a gigabyte, and borrows
 * the rest from the system's memory up to a limit the kernel keeps ({@code mem_info_gtt_total}; the kernel's own default, or what
 * the machine's owner set with {@code ttm.pages_limit}). Sized by the set-aside alone, a machine with 128 GB whose chip may borrow
 * 110 of them was a card of one gigabyte, and no model was offered for it (2026-12-11, the first such machine we had).
 *
 * <p>Which llama.cpp build serves on it: CUDA on NVIDIA; ROCm on an Instinct card ({@code gfx9xx}, a compute card with no
 * graphics driver, so Vulkan is not a path there); Vulkan on a Radeon or an APU and on Intel. From REF_AMD_ROCM_OCT2026.
 */
public record Gpu(Kind kind, String name, double gb, String gfx, double borrowGb, boolean integrated) {

    /** A card with memory of its own and nothing borrowed: NVIDIA, a discrete AMD card, and what a test stands in for one. */
    public Gpu(Kind kind, String name, double gb, String gfx) { this(kind, name, gb, gfx, 0, false); }

    public enum Kind { nvidia, amd, intel, none }

    /**
     * Where the readers look: the kernel's own trees, or the ones named by {@code -Dcodezaiku.sys=<dir>} and {@code -Dcodezaiku.dev=<dir>},
     * which the test task points at an empty folder so that no test reads the box it runs on (the build box has an Intel iGPU beside
     * its NVIDIA card, and a test faking "no card" went on to serve on it, 2026-10-20). A test points them at a stand-in tree.
     */
    private static final Path SYS = Path.of(System.getProperty("codezaiku.sys", "/sys")), DEVS = Path.of(System.getProperty("codezaiku.dev", "/dev"));
    public static volatile Path SYS_DRM = SYS.resolve("class/drm");
    public static volatile Path SYS_KFD = SYS.resolve("class/kfd/kfd/topology/nodes");
    public static volatile Path DEV = DEVS;

    public static final Gpu NONE = new Gpu(Kind.none, "", 0, "");

    /** The GPU, NVIDIA first (measured, not merely present), then the kernel's AMD and Intel devices. */
    public static Gpu detect(ModelServer.Runner runner) {
        Gpu n = nvidia(runner);
        return n != null ? n : kernel();
    }

    /** The AMD or Intel GPU the kernel lists, read from sysfs alone (no command runs); {@link #NONE} when it lists neither. */
    public static Gpu kernel() {
        Path amd = amdCardDir();
        if (amd != null) {
            long bytes = number(amd.resolve("mem_info_vram_total")), borrow = number(amd.resolve("mem_info_gtt_total"));
            String id = text(amd.resolve("device")).replaceFirst("^0x", ""), gfx = gfxTarget(id);
            if (!integrated(gfx, bytes, borrow, Files.exists(amd.resolve("mem_info_vram_vendor"))))
                return new Gpu(Kind.amd, "AMD GPU " + id, Math.round(bytes / 1073741824.0), gfx);
            // a chip in the processor: its set-aside to a tenth of a gigabyte (half a gigabyte is not one), and what the kernel lets it borrow
            return new Gpu(Kind.amd, "AMD GPU " + id, Math.round(bytes / 107374182.4) / 10.0, gfx, Math.round(borrow / 107374182.4) / 10.0, true);
        }
        try (Stream<Path> cards = Files.list(SYS_DRM)) {
            for (Path c : cards.filter(p -> p.getFileName().toString().startsWith("card")).toList()) {
                if ("0x8086".equals(text(c.resolve("device").resolve("vendor")))) return new Gpu(Kind.intel, "Intel GPU", 0, "");
            }
        } catch (IOException | RuntimeException ignored) { }
        return NONE;
    }

    /** The largest NVIDIA card, by name and memory, or null: a line that is not "<name>, <number>" is not a card. */
    static Gpu nvidia(ModelServer.Runner runner) {
        try {
            ModelServer.Result r = runner.run(List.of("nvidia-smi", "--query-gpu=name,memory.total", "--format=csv,noheader,nounits"));
            if (r.code() != 0) return null;
            Gpu best = null;
            for (String line : r.out().split("\\R")) {
                int comma = line.lastIndexOf(',');
                if (comma < 0) continue;
                String mem = line.substring(comma + 1).strip();
                if (!mem.matches("\\d+")) continue;
                double gb = Math.round(Long.parseLong(mem) / 1024.0);
                if (best == null || gb > best.gb()) best = new Gpu(Kind.nvidia, line.substring(0, comma).strip(), gb, "");
            }
            return best;
        } catch (Exception e) { return null; }
    }

    /** The AMD device with the most memory set aside for it, or null. */
    static Path amdCardDir() {
        Path best = null; long bestBytes = 0;
        try (Stream<Path> cards = Files.list(SYS_DRM)) {
            for (Path c : cards.filter(p -> p.getFileName().toString().startsWith("card")).toList()) {
                Path d = c.resolve("device");
                if (!"0x1002".equals(text(d.resolve("vendor")))) continue;
                long bytes = number(d.resolve("mem_info_vram_total"));
                if (bytes > bestBytes) { bestBytes = bytes; best = d; }
            }
        } catch (IOException | RuntimeException ignored) { }
        return best;
    }

    /**
     * The AMD GPU's compute target, the name AMD's own builds go by: from the kernel's compute topology
     * ({@code gfx_target_version 90402} = 9.4.2 = gfx942, {@code 110501} = gfx1151), else from the PCI id of the chips
     * households buy; "" when nothing says.
     */
    static String gfxTarget(String pciId) {
        try (Stream<Path> nodes = Files.list(SYS_KFD)) {
            for (Path n : nodes.toList()) {
                Path props = n.resolve("properties");
                if (!Files.isRegularFile(props)) continue;
                for (String line : Files.readAllLines(props)) {
                    if (!line.startsWith("gfx_target_version")) continue;
                    String v = line.substring("gfx_target_version".length()).strip();
                    if (!v.matches("\\d{5,6}")) continue;
                    int major = Integer.parseInt(v.substring(0, v.length() - 4)), minor = Integer.parseInt(v.substring(v.length() - 4, v.length() - 2)), step = Integer.parseInt(v.substring(v.length() - 2));
                    return "gfx" + major + Integer.toHexString(minor) + Integer.toHexString(step);
                }
            }
        } catch (IOException | RuntimeException ignored) { }
        return switch (pciId.toLowerCase(Locale.ROOT)) {
            case "1586", "1587" -> "gfx1151";          // Ryzen AI MAX (Strix Halo)
            case "150e", "1114" -> "gfx1150";          // Ryzen AI 300 (Strix Point)
            case "15bf", "15c8" -> "gfx1103";          // Ryzen 7040 / 8040
            case "164e", "1681" -> "gfx1035";          // Ryzen 6000 / 7035
            case "744c", "7448", "747e" -> "gfx1100";  // Radeon RX 7900
            case "74b5" -> "gfx942";                   // Instinct MI300X (virtual function, as rented)
            default -> "";
        };
    }

    /** AMD's graphics built into a processor, by compute target: Ryzen 2000 to 5000 (gfx902, gfx909, gfx90c), 6000 and 7000 (gfx1033 to gfx1037), 7040 and 8040 (gfx1103), Ryzen AI (gfx115x). */
    static final String INTEGRATED_FAMILIES = "gfx90[29c]|gfx103[3567]|gfx1103|gfx115[0-9a-f]";

    /** AMD's cards with memory of their own, by compute target: Vega and Instinct (gfx9xx), Radeon RX 5000 to 9000. */
    static final String CARD_FAMILIES = "gfx90[0468a]|gfx9[1-9][0-9a-f]+|gfx101[0-9a-f]|gfx103[0124]|gfx110[012]|gfx120[0-9a-f]";

    /**
     * Whether an AMD device is graphics built into the processor, which borrow the system's memory, and not a card with memory of
     * its own. The kernel has no file that says so. By the compute target where it is one we know ({@link #INTEGRATED_FAMILIES},
     * {@link #CARD_FAMILIES}); for a target we do not know (a chip newer than this program), by two things the kernel does say: it
     * names no maker of the device's memory chips ({@code mem_info_vram_vendor}, which it shows only for a card's own memory), and the
     * device may borrow more than it has.
     */
    static boolean integrated(String gfx, long ownBytes, long borrowBytes, boolean namesMemoryMaker) {
        if (gfx.matches(INTEGRATED_FAMILIES)) return true;
        if (gfx.matches(CARD_FAMILIES)) return false;
        return !namesMemoryMaker && borrowBytes > ownBytes;
    }

    /**
     * Whether an integrated chip's memory is fast enough to hold a large model at a useful speed: the Ryzen AI MAX's (gfx1151, four
     * channels of memory, where a 35B with few active parameters wrote over fifty tokens a second). The others share two channels with
     * the processor, as an Intel chip does, and nothing was measured on one.
     */
    public boolean fastMemory() { return integrated && gfx.equals("gfx1151"); }

    /** An Instinct compute card (gfx9xx: MI210, MI300X, MI350), which llama.cpp serves through ROCm, not Vulkan; never the graphics in a processor (a Ryzen 5000's are gfx90c). */
    public boolean instinct() { return kind == Kind.amd && !integrated && gfx.matches("gfx9\\d+[0-9a-f]*"); }

    /** The llama.cpp build that serves on this GPU, in a word: cuda, rocm, vulkan, or none. */
    public String build() {
        return switch (kind) {
            case nvidia -> "cuda";
            case amd -> instinct() ? "rocm" : "vulkan";
            case intel -> "vulkan";
            case none -> "none";
        };
    }

    /** The device files the container needs, and whether they are here: /dev/kfd for ROCm, /dev/dri for both. */
    public String missingDevices() {
        if (kind == Kind.nvidia || kind == Kind.none) return null;
        if (instinct() && !Files.exists(DEV.resolve("kfd"))) return "/dev/kfd is not here (the amdgpu kernel driver's compute interface)";
        if (!Files.isDirectory(DEV.resolve("dri"))) return "/dev/dri is not here (the kernel's render devices)";
        return null;
    }

    /** One line for a person: "AMD GPU 74b5 (gfx942), 196 GB set aside for it"; "AMD GPU 1586 (gfx1151), in the processor: 0.5 GB set aside for it, and it may borrow 110 GB of the system's memory". */
    public String describe() {
        return switch (kind) {
            case nvidia -> name + ", " + (int) gb + " GB";
            case amd -> name + (gfx.isEmpty() ? "" : " (" + gfx + ")") + (integrated
                    ? ", in the processor: " + tenths(gb) + " GB set aside for it, and it may borrow " + tenths(borrowGb) + " GB of the system's memory"
                    : ", " + (int) gb + " GB set aside for it");
            case intel -> "Intel GPU, sharing the system's memory";
            case none -> "no GPU";
        };
    }

    /** A size in GB as a person reads it: "110", "0.5". */
    private static String tenths(double gb) { return gb == Math.rint(gb) ? String.valueOf((long) gb) : String.valueOf(Math.round(gb * 10) / 10.0); }

    private static String text(Path p) { try { return Files.readString(p).strip(); } catch (IOException | RuntimeException e) { return ""; } }
    private static long number(Path p) { String t = text(p); return t.matches("\\d+") ? Long.parseLong(t) : 0; }
}

package contour.regions;

import static contour.Witnesses.check;
import static contour.Witnesses.rejectsIO;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import contour.Witnesses;

/** The pinning rule is independent of TerraBlender and of the order in which types are listed. */
public final class RegionWitness {
    private static final String DEFAULT = "minecraft:overworld", A = "test:a", B = "test:b", C = "test:c", D = "test:d";
    private static final Set<String> TYPES = Set.of("OVERWORLD", "NETHER");

    private RegionWitness() {}

    public static void run() {
        plan();
        Witnesses.withTempDir("contour-regions-witness", scratch -> files(scratch.resolve("contour-regions.txt")));
    }

    private static void plan() {
        List<String> pinned = List.of(DEFAULT, A, B), swapped = List.of(DEFAULT, B, A);
        check(RegionOrder.plan(pinned, null).equals(new RegionOrder(pinned, "adopted", false, true)),
                "first start saves the order it got without reordering");
        check(RegionOrder.plan(pinned, pinned).equals(new RegionOrder(pinned, "kept", false, false)),
                "matching order requires neither reorder nor file write");
        check(RegionOrder.plan(swapped, pinned).equals(new RegionOrder(pinned, "restored", true, false)),
                "a swapped pair is restored without rewriting an already correct file");
        check(RegionOrder.plan(List.of(DEFAULT, C, B, D, A), pinned)
                .equals(new RegionOrder(List.of(DEFAULT, A, B, C, D), "restored", true, true)),
                "new regions follow the saved ones in the order they registered this start");
        check(RegionOrder.plan(List.of(DEFAULT, A), pinned).equals(new RegionOrder(List.of(DEFAULT, A), "kept", false, true)),
                "a removed region falls out of the file without reordering the survivors");
        for (List<String> saved : List.of(List.of(A, DEFAULT, B), List.of(A, B))) {
            check(RegionOrder.plan(swapped, saved).equals(new RegionOrder(pinned, "restored", true, true)),
                    "the live default stays first even when the file moves or omits it");
        }
    }

    private static void files(Path file) throws IOException {
        check(RegionOrderFile.read(file, TYPES).isEmpty(), "missing region order has no saved types");
        List<String> overworld = List.of(DEFAULT, A, B), nether = List.of("minecraft:nether", A);
        Map<String, List<String>> order = new LinkedHashMap<>();
        order.put("OVERWORLD", overworld);
        order.put("NETHER", nether);
        RegionPin.ApplyOrder unexpectedReorder = names -> {
            throw new AssertionError("no reorder expected");
        };
        RegionPin.start(file, () -> order, unexpectedReorder);
        check(order.equals(RegionOrderFile.read(file, TYPES)), "a missing file adopts and writes the live order");
        check(RegionPin.stampInput(() -> order).equals(RegionOrderFile.text(order)), "adopted order is held in the map stamp");
        check(Files.readString(file).equals("NETHER\tminecraft:nether\nNETHER\ttest:a\nOVERWORLD\tminecraft:overworld\n"
                + "OVERWORLD\ttest:a\nOVERWORLD\ttest:b\n"), "the file has one type and name per line");

        Map<String, List<String>> reorderedTypes = new LinkedHashMap<>();
        reorderedTypes.put("NETHER", nether);
        reorderedTypes.put("OVERWORLD", overworld);
        String input = RegionOrderFile.text(order);
        check(input.equals(RegionOrderFile.text(reorderedTypes)), "the stamp input is the same for the same region order");
        reorderedTypes.put("OVERWORLD", List.of(DEFAULT, B, A));
        check(!input.equals(RegionOrderFile.text(reorderedTypes)), "changing only the order of names changes the stamp input");

        for (String invalid : List.of("END\tminecraft:overworld\n", "OVERWORLD minecraft:overworld\n",
                "OVERWORLD\tminecraft:OVERWORLD\n", "OVERWORLD\toverworld\n", "OVERWORLD\tminecraft:\n",
                "OVERWORLD\tminecraft:overworld\textra\n", "OVERWORLD\tminecraft:overworld\n\n",
                "OVERWORLD\tminecraft:overworld\nOVERWORLD\tminecraft:overworld\n")) {
            Files.writeString(file, invalid);
            rejectsIO(() -> RegionOrderFile.read(file, TYPES), "an invalid region file is rejected as a whole");
        }
        Files.write(file, new byte[] {(byte)0xc3, 0x28});
        rejectsIO(() -> RegionOrderFile.read(file, TYPES), "invalid UTF-8 region file is rejected");

        // The valid part alone would require a reorder. No part of an invalid file may take effect.
        String edited = RegionOrderFile.text(reorderedTypes) + "END\tminecraft:end\n";
        Files.writeString(file, edited);
        RegionPin.start(file, () -> order, unexpectedReorder);
        check(Files.readString(file).equals(edited), "an invalid file is left byte-for-byte as the owner edited it");
        check(!Files.exists(file.resolveSibling("contour-regions.txt.partial")), "an invalid file is not staged for replacement");
        String unheld = RegionPin.stampInput(() -> {
            throw new AssertionError("the live order is not held");
        });
        check(unheld.startsWith("unheld ") && unheld.equals(RegionPin.stampInput(() -> order)),
                "the invalid file makes the stamp process-specific instead of trusting the live order");

        Files.delete(file);
        Files.createDirectory(file);
        RegionPin.start(file, () -> order, unexpectedReorder);
        check(Files.isDirectory(file) && unheld.equals(RegionPin.stampInput(() -> order)),
                "an unreadable order path is not replaced and its start is not held");
    }
}

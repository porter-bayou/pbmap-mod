package contour.map;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.fml.ModList;
import contour.PredictionOptions;
import contour.placement.Overlapless;
import contour.regions.RegionPin;

/**
 * What a map's tiles were predicted from, as one digest: the seed, every mod and its version (this one among
 * them), the data packs, the first-come rule and the actual TerraBlender region order. Holding that order makes
 * the stamp stable across otherwise identical starts. When it cannot be held, the stamp is process-specific:
 * the old map is discarded rather than showing pins from another order.
 *
 * <p>It does not see a change to another mod's configuration file that moves structures while every version
 * stays the same.
 */
final class Stamp {
    static final HexFormat HEX = HexFormat.of();

    private Stamp() {}

    static String sha256(byte[] bytes) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String of(ServerLevel level, Overlapless rule) {
        List<String> mods = new ArrayList<>();
        ModList.get().getMods().forEach(mod -> mods.add(mod.getModId() + " " + mod.getVersion()));
        mods.sort(null);
        StringBuilder inputs = new StringBuilder("contour-tile 1\n").append(PredictionOptions.FULL).append('\n')
                .append(level.dimension().location()).append('\n').append(level.getSeed()).append('\n')
                .append(rule == null ? "none" : rule.configSha256()).append('\n');
        mods.forEach(mod -> inputs.append(mod).append('\n'));
        // In the order they apply: a later pack overrides an earlier one.
        level.getServer().getPackRepository().getSelectedIds().forEach(pack -> inputs.append(pack).append('\n'));
        inputs.append("regions:\n").append(RegionPin.stampInput());
        return sha256(inputs.toString().getBytes(StandardCharsets.UTF_8));
    }
}

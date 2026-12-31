package contour.placement;

import com.electronwill.nightconfig.core.Config;
import com.electronwill.nightconfig.toml.TomlParser;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;

/**
 * The first-come rule of the Overlapless mod, as far as a prediction needs it: the structures it never drops.
 *
 * @param exempt       structure names on its {@code UnskippableStructures} list
 * @param configSha256 of the configuration file the list was read from
 */
public record Overlapless(Set<String> exempt, String configSha256) {
    private static final String MOD = "overlapless", FILE = "overlapless-common.toml";

    /** The rule of this server, read from the mod's own configuration; null when the mod is not installed. */
    public static Overlapless installed() {
        if (!ModList.get().isLoaded(MOD)) return null;
        Path file = FMLPaths.CONFIGDIR.get().resolve(FILE);
        try {
            byte[] bytes = Files.readAllBytes(file);
            Config config = new TomlParser().parse(new String(bytes, StandardCharsets.UTF_8));
            List<String> exempt = config.get("Overlapless.UnskippableStructures");
            if (exempt == null) throw new IllegalStateException(file + " has no Overlapless.UnskippableStructures");
            return new Overlapless(Set.copyOf(exempt), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        } catch (IOException failure) {
            throw new UncheckedIOException("Overlapless is installed but its configuration cannot be read", failure);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }
}

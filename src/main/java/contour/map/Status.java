package contour.map;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The map's {@code status.json}: what whoever shows the map reads first.
 *
 * @param stamp what the tiles were predicted from, see {@link Stamp}. A reader that sees it change drops
 *              every tile it holds
 * @param reach the longest reach seen, in chunks; recorded before the corresponding tile is written
 * @param job   the current or last job, or null when none has run since the tiles were last discarded
 * @param mods  display names for loaded namespaces represented in the structure tiles
 * @param spawn the overworld spawn in blocks, or null if not known
 * @param lastCommand the latest correlated refusal, or null when no command has been refused since a job started
 */
record Status(String stamp, int reach, Job job, Map<String, String> mods, Spawn spawn, CommandResult lastCommand) {
    static final String RUNNING = "running", DONE = "done", STOPPED = "stopped", FAILED = "failed";
    private static final JsonPrimitive SCHEMA = new JsonPrimitive(2);
    private static final String DIMENSION = "minecraft:overworld";
    private static final Set<String> KEYS = Set.of("schema", "stamp", "dimension", "tileChunks", "reach", "job", "mods",
            "spawn", "lastCommand");
    private static final Set<String> STATES = Set.of(RUNNING, DONE, STOPPED, FAILED);
    private static final Pattern NAMESPACE = Pattern.compile("[a-z0-9_.-]+");

    private static final Pattern REQUEST_ID = Pattern.compile("[0-9a-f]{16}");

    Status(String stamp, int reach, Job job, Map<String, String> mods) {
        this(stamp, reach, job, mods, null, null);
    }

    record Spawn(int x, int z) {}

    record CommandResult(String id, String outcome, String reason) {}

    static boolean validRequestID(String id) { return REQUEST_ID.matcher(id).matches(); }

    Status withJob(Job replacement) { return new Status(stamp, reach, replacement, mods, spawn, lastCommand); }

    Status withLastCommand(CommandResult replacement) {
        return new Status(stamp, reach, job, mods, spawn, replacement);
    }

    /**
     * @param state {@link #RUNNING}, {@link #DONE}, {@link #STOPPED} (by request or with the server) or
     *              {@link #FAILED}
     * @param x1    the inclusive bounds of the plan, with z1, x2 and z2
     * @param total how many tiles are planned: the rectangle's area for generate, or only new tiles for find
     * @param done  how many planned tiles are on disk
     * @param error what failed, else null
     * @param find  the query and best hit so far, or null for generate
     * @param requestID the command's correlation ID, or null for a manual command
     * @param active the tile currently being predicted while running, or null
     */
    record Job(long id, String state, int x1, int z1, int x2, int z2, int total, int done, String error,
               MapFind.Progress find, String requestID, TilePos active) {
        Job(long id, String state, int x1, int z1, int x2, int z2, int done, String error) {
            this(id, state, x1, z1, x2, z2, done, error, null);
        }

        Job(long id, String state, int x1, int z1, int x2, int z2, int done, String error, String requestID) {
            this(id, state, x1, z1, x2, z2, (x2 - x1 + 1) * (z2 - z1 + 1), done, error, null, requestID, null);
        }

        Job(long id, String state, int x1, int z1, int x2, int z2, int total, int done, String error,
            MapFind.Progress find, String requestID) {
            this(id, state, x1, z1, x2, z2, total, done, error, find, requestID, null);
        }

        Job with(String state, int done, String error) { return with(state, done, error, find); }

        Job with(String state, int done, String error, MapFind.Progress find) {
            return new Job(id, state, x1, z1, x2, z2, total, done, error, find, requestID, null);
        }

        Job withActive(TilePos tile) {
            return new Job(id, state, x1, z1, x2, z2, total, done, error, find, requestID, tile);
        }

        Job withoutFindHit() {
            return find == null || find.found() == null ? this : with(state, done, error, find.withoutHit());
        }
    }

    /** Ends a job left running on disk when a run fails before starting a new job. */
    static Status failed(Status now, Throwable failure) {
        if (now == null || now.job() == null || !now.job().state().equals(RUNNING)) return null;
        Job published = now.job();
        return now.withJob(published.with(FAILED, published.done(), String.valueOf(failure)).withoutFindHit());
    }

    String json() {
        JsonObject status = new JsonObject();
        status.add("schema", SCHEMA);
        status.addProperty("stamp", stamp);
        status.addProperty("dimension", DIMENSION);
        status.addProperty("tileChunks", TilePos.CHUNKS);
        status.addProperty("reach", reach);
        if (job != null) {
            JsonObject entry = new JsonObject();
            entry.addProperty("id", job.id);
            entry.addProperty("state", job.state);
            JsonArray tiles = new JsonArray(4);
            tiles.add(job.x1);
            tiles.add(job.z1);
            tiles.add(job.x2);
            tiles.add(job.z2);
            entry.add("tiles", tiles);
            entry.addProperty("total", job.total());
            entry.addProperty("done", job.done);
            if (job.error != null) entry.addProperty("error", job.error);
            if (job.find != null) entry.add("find", writeFind(job.find));
            if (job.requestID != null) entry.addProperty("requestID", job.requestID);
            if (job.active != null) {
                JsonArray active = new JsonArray(2);
                active.add(job.active.x());
                active.add(job.active.z());
                entry.add("active", active);
            }
            status.add("job", entry);
        }
        if (!mods.isEmpty()) {
            JsonObject names = new JsonObject();
            mods.forEach(names::addProperty);
            status.add("mods", names);
        }
        if (spawn != null) {
            JsonArray coordinates = new JsonArray(2);
            coordinates.add(spawn.x);
            coordinates.add(spawn.z);
            status.add("spawn", coordinates);
        }
        if (lastCommand != null) {
            JsonObject entry = new JsonObject();
            entry.addProperty("id", lastCommand.id);
            entry.addProperty("outcome", lastCommand.outcome);
            entry.addProperty("reason", lastCommand.reason);
            status.add("lastCommand", entry);
        }
        return status + "\n";
    }

    /** The status a file holds, or null when it is not one this version wrote. */
    static Status parse(String text) {
        try {
            JsonObject status = JsonParser.parseString(text).getAsJsonObject();
            if (!SCHEMA.equals(status.get("schema")) || !KEYS.containsAll(status.keySet())
                    || !DIMENSION.equals(string(status.get("dimension")))
                    || integer(status.get("tileChunks")) != TilePos.CHUNKS) return null;
            int reach = integer(status.get("reach"));
            if (reach < 0) return null;
            String stamp = string(status.get("stamp"));
            Job job = null;
            if (status.has("job")) {
                JsonObject entry = status.getAsJsonObject("job");
                JsonArray tiles = entry.getAsJsonArray("tiles");
                if (tiles.size() != 4) return null;
                int x1 = integer(tiles.get(0)), z1 = integer(tiles.get(1));
                int x2 = integer(tiles.get(2)), z2 = integer(tiles.get(3));
                long id = Long.parseLong(number(entry.get("id")));
                int done = integer(entry.get("done"));
                String state = string(entry.get("state"));
                if (id < 0 || !STATES.contains(state) || x1 > x2 || z1 > z2 || done < 0) return null;
                String error = entry.has("error") ? string(entry.get("error")) : null;
                boolean hasFind = entry.has("find");
                String requestID = entry.has("requestID") ? string(entry.get("requestID")) : null;
                if (requestID != null && !validRequestID(requestID)) return null;
                TilePos active = null;
                if (entry.has("active")) {
                    if (!state.equals(RUNNING)) return null;
                    JsonArray coords = entry.getAsJsonArray("active");
                    if (coords.size() != 2) return null;
                    active = new TilePos(integer(coords.get(0)), integer(coords.get(1)));
                }
                if (entry.size() != 5 + (error != null ? 1 : 0) + (hasFind ? 1 : 0)
                        + (requestID != null ? 1 : 0) + (active != null ? 1 : 0)) return null;
                if (hasFind) {
                    int total = integer(entry.get("total"));
                    long area = (1L + x2 - x1) * (1L + z2 - z1);
                    if (total < done || total > MapJobs.MOST_TILES || total > area) return null;
                    job = new Job(id, state, x1, z1, x2, z2, total, done, error,
                            readFind(entry.getAsJsonObject("find")), requestID, active);
                } else {
                    job = new Job(id, state, x1, z1, x2, z2, (x2 - x1 + 1) * (z2 - z1 + 1), done, error,
                            null, requestID, active);
                    if (integer(entry.get("total")) != job.total() || done > job.total()) return null;
                }
            }
            Map<String, String> mods = status.has("mods") ? readMods(status.getAsJsonObject("mods")) : Map.of();
            if (mods == null) return null;
            Spawn spawn = null;
            if (status.has("spawn")) {
                JsonArray coordinates = status.getAsJsonArray("spawn");
                if (coordinates.size() != 2) return null;
                spawn = new Spawn(integer(coordinates.get(0)), integer(coordinates.get(1)));
            }
            CommandResult lastCommand = null;
            if (status.has("lastCommand")) {
                JsonObject entry = status.getAsJsonObject("lastCommand");
                if (entry.size() != 3) return null;
                String id = string(entry.get("id")), outcome = string(entry.get("outcome"));
                String reason = string(entry.get("reason"));
                if (!validRequestID(id) || !outcome.equals("rejected") || reason.isEmpty()) return null;
                lastCommand = new CommandResult(id, outcome, reason);
            }
            return new Status(stamp, reach, job, mods, spawn, lastCommand);
        } catch (JsonParseException | IllegalStateException | UnsupportedOperationException | NullPointerException
                 | IndexOutOfBoundsException | ClassCastException | NumberFormatException malformed) {
            // Gson reports a wrong shape with any of these.
            return null;
        }
    }

    private static JsonObject writeFind(MapFind.Progress progress) {
        MapFind.Query query = progress.query();
        JsonObject find = new JsonObject();
        find.addProperty("kind", query.kind().wire);
        find.addProperty("name", query.name());
        find.addProperty("sure", query.sure());
        if (progress.found() != null) {
            JsonArray found = new JsonArray();
            found.add(progress.found().x());
            found.add(progress.found().z());
            found.add(progress.found().state());
            find.add("found", found);
        }
        return find;
    }

    private static MapFind.Progress readFind(JsonObject find) {
        MapFind.Kind kind = switch (find.get("kind").getAsString()) {
            case "structure" -> MapFind.Kind.STRUCTURE;
            case "biome" -> MapFind.Kind.BIOME;
            default -> throw new JsonParseException("unknown find kind");
        };
        JsonPrimitive word = find.getAsJsonPrimitive("name");
        String name = word.getAsString();
        JsonPrimitive requirement = find.getAsJsonPrimitive("sure");
        boolean sure = requirement.getAsBoolean();
        if (find.size() != (find.has("found") ? 4 : 3) || !word.isString() || !MapNames.valid(name)
                || !requirement.isBoolean() || kind == MapFind.Kind.BIOME && sure) {
            throw new JsonParseException("invalid find query");
        }
        MapFind.Hit hit = null;
        if (find.has("found")) {
            JsonArray found = find.getAsJsonArray("found");
            if (found.size() != 3) throw new JsonParseException("invalid find position");
            boolean certain = switch (found.get(2).getAsString()) {
                case "sure" -> true;
                case "possible" -> false;
                default -> throw new JsonParseException("invalid find verdict");
            };
            if (!certain && (sure || kind == MapFind.Kind.BIOME)) throw new JsonParseException("invalid possible result");
            hit = new MapFind.Hit(integer(found.get(0)), integer(found.get(1)), certain);
        }
        return new MapFind.Progress(new MapFind.Query(kind, name, sure), hit);
    }

    private static String number(JsonElement value) {
        if (!(value instanceof JsonPrimitive number) || !number.isNumber()) throw new JsonParseException("expected an integer");
        return number.getAsString();
    }

    private static int integer(JsonElement value) { return Integer.parseInt(number(value)); }

    private static String string(JsonElement value) {
        if (!(value instanceof JsonPrimitive text) || !text.isString()) throw new JsonParseException("expected a string");
        return text.getAsString();
    }

    private static Map<String, String> readMods(JsonObject names) {
        if (names.size() > MapMods.MOST_ENTRIES) return null;
        Map<String, String> mods = new TreeMap<>();
        for (var entry : names.entrySet()) {
            if (!NAMESPACE.matcher(entry.getKey()).matches()
                    || !(entry.getValue() instanceof JsonPrimitive label) || !label.isString()) return null;
            String name = label.getAsString();
            if (name.codePointCount(0, name.length()) > MapMods.MOST_NAME_CHARS
                    || (entry.getKey().equals("minecraft") && !name.equals("Minecraft"))) return null;
            mods.put(entry.getKey(), name);
        }
        return Collections.unmodifiableMap(mods);
    }
}

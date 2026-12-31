package contour.map;

import java.util.List;

/** A local tile folder and its name in the map manifest. */
enum MapLayer {
    STRUCTURES("tiles", "structures"), TERRAIN("terrain", "terrain"), SURFACE("surface", "surface");

    /** Follow a square's structures in this order; neither overlay is authoritative without them. */
    static final List<MapLayer> OVERLAYS = List.of(TERRAIN, SURFACE);

    final String folder, name;

    MapLayer(String folder, String name) {
        this.folder = folder;
        this.name = name;
    }

    static MapLayer byName(String name) {
        for (MapLayer layer : values()) if (layer.name.equals(name)) return layer;
        return null;
    }
}

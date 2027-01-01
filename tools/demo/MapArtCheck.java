import dev.transport.route.RailMapArt;
import dev.transport.route.RailSchematic;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class MapArtCheck {
    public static void main(String[] args) throws Exception {
        List<RailSchematic.RawPoint> red = new ArrayList<>();
        for (int x = 0; x <= 120; x++) red.add(new RailSchematic.RawPoint(x, 0));
        List<RailSchematic.RawPoint> blue = new ArrayList<>();
        for (int z = -60; z <= 80; z++) blue.add(new RailSchematic.RawPoint(60, z));
        List<RailSchematic.InputStation> redSt = List.of(
                new RailSchematic.InputStation(0, 0, "西码头"),
                new RailSchematic.InputStation(30, 0, "港务局"),
                new RailSchematic.InputStation(60, 0, "中央车站"),
                new RailSchematic.InputStation(90, 0, "钟楼"),
                new RailSchematic.InputStation(120, 0, "东港"));
        List<RailSchematic.InputStation> blueSt = List.of(
                new RailSchematic.InputStation(60, -60, "北港"),
                new RailSchematic.InputStation(60, 0, "中央车站"),
                new RailSchematic.InputStation(60, 80, "南岸"));
        RailSchematic.Layout layout = RailSchematic.layout(List.of(
                new RailSchematic.Input("red", false, red, redSt),
                new RailSchematic.Input("blue", false, blue, blueSt)));
        Map<String, Integer> colors = new HashMap<>();
        colors.put("red", 0xFFD93B3B);
        colors.put("blue", 0xFF3B6FD9);

        for (int[] size : new int[][] {{1, 1}, {2, 2}, {3, 2}}) {
            int cols = size[0];
            int rows = size[1];
            List<RailMapArt.Tile> tiles = RailMapArt.paintTiles(layout, colors, cols, rows);
            BufferedImage out = new BufferedImage(cols * 128, rows * 128, BufferedImage.TYPE_INT_ARGB);
            for (RailMapArt.Tile tile : tiles) {
                byte[] data = tile.colors();
                for (int y = 0; y < 128; y++) {
                    for (int x = 0; x < 128; x++) {
                        int paletteId = data[y * 128 + x] & 0xFF;
                        int argb = net.minecraft.world.level.material.MapColor.getColorFromPackedId(paletteId);
                        out.setRGB(tile.column() * 128 + x, tile.row() * 128 + y, argb | 0xFF000000);
                    }
                }
            }
            File file = new File("docs/demo/railmap_wallcheck_" + cols + "x" + rows + ".png");
            ImageIO.write(out, "png", file);
            System.out.println(file + " tiles=" + tiles.size());
        }
    }
}

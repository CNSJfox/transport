import dev.transport.route.RailMapArt;
import dev.transport.route.RailSchematic;

import dev.transport.route.RailMapFont;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** 离线生成新版墙面地图画的预览图（直接调用模组的 RailMapArt）。 */
public final class MapArtPreview {
    /** 与客户端 McMapFont 一致的像素字体提供器：ascii.png 的 8×8 点阵 + unifont 16×16 点阵。 */
    private static final class PreviewFont implements RailMapFont.Provider {
        private record Glyph(int[] rows, int width, int height, int advance) {
        }

        private final Map<Integer, Glyph> bitmap = new HashMap<>();
        private final Map<Integer, Glyph> unifont = new HashMap<>();

        static PreviewFont load() throws Exception {
            Path root = Path.of(System.getProperty("user.home"), ".gradle", "caches", "fabric-loom", "assets", "objects");
            Path ascii = Path.of("tools", "demo", "font", "ascii.png");
            Path unifontZip = root.resolve("cc").resolve("ccd5ac4767ce0a9c71d1dd62f2dc25449789b5dd");
            PreviewFont font = new PreviewFont();
            if (Files.isRegularFile(ascii)) {
                BufferedImage image = ImageIO.read(ascii.toFile());
                for (int cp = 32; cp <= 126; cp++) {
                    int row = 2 + (cp - 32) / 16;
                    int col = (cp - 32) % 16;
                    font.bitmap.put(cp, readGlyph(image, col * 8, row * 8, 8, 8));
                }
            }
            if (Files.isRegularFile(unifontZip)) {
                try (InputStream in = Files.newInputStream(unifontZip);
                        ZipInputStream zip = new ZipInputStream(in)) {
                    ZipEntry entry;
                    while ((entry = zip.getNextEntry()) != null) {
                        if (!entry.getName().endsWith(".hex")) {
                            continue;
                        }
                        try (BufferedReader reader = new BufferedReader(
                                new InputStreamReader(zip, StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = reader.readLine()) != null) {
                                parseUnifontLine(line, font.unifont);
                            }
                        }
                        break;
                    }
                }
            }
            return font;
        }

        private static Glyph readGlyph(BufferedImage image, int ox, int oy, int w, int h) {
            int[] rows = new int[h];
            int right = -1;
            for (int y = 0; y < h; y++) {
                int bits = 0;
                for (int x = 0; x < w; x++) {
                    int argb = image.getRGB(ox + x, oy + y);
                    if (((argb >>> 24) & 0xFF) > 0) {
                        bits |= 1 << x;
                        right = Math.max(right, x);
                    }
                }
                rows[y] = bits;
            }
            int advance = right < 0 ? Math.max(1, w / 2) : Math.min(w, right + 2);
            return new Glyph(rows, w, h, advance);
        }

        private static void parseUnifontLine(String line, Map<Integer, Glyph> target) {
            int colon = line.indexOf(':');
            if (colon <= 0 || colon > 8 || line.length() - colon - 1 < 64) {
                return;
            }
            int cp;
            try {
                cp = Integer.parseInt(line.substring(0, colon), 16);
            } catch (NumberFormatException e) {
                return;
            }
            if (cp == 0) {
                return;
            }
            int[] rows = new int[16];
            int base = colon + 1;
            for (int y = 0; y < 16; y++) {
                int bits = 0;
                for (int x = 0; x < 16; x++) {
                    char c = line.charAt(base + y * 4 + (x >> 2));
                    int digit = Character.digit(c, 16);
                    if (digit >= 0 && ((digit >>> (3 - (x & 3))) & 1) != 0) {
                        bits |= 1 << x;
                    }
                }
                rows[y] = bits;
            }
            target.put(cp, new Glyph(rows, 16, 16, 16));
        }

        @Override
        public RailMapFont.Mask mask(String text, int size) {
            if (text == null || text.isBlank()) {
                return null;
            }
            int unit = Math.max(1, (int) Math.round(size / 16.0));
            int height = 16 * unit;
            List<Glyph> glyphs = new ArrayList<>();
            List<Integer> advances = new ArrayList<>();
            int totalWidth = 0;
            for (int i = 0; i < text.length(); ) {
                int cp = text.codePointAt(i);
                i += Character.charCount(cp);
                Glyph glyph = bitmap.get(cp);
                if (glyph == null) {
                    glyph = unifont.get(cp);
                }
                if (glyph == null) {
                    glyph = bitmap.get((int) '?');
                }
                if (glyph == null) {
                    continue;
                }
                float scale = (float) height / glyph.height();
                int advance = Math.max(1, Math.round(glyph.advance() * scale));
                glyphs.add(glyph);
                advances.add(advance);
                totalWidth += advance;
            }
            if (totalWidth <= 0) {
                return null;
            }
            boolean[] pixels = new boolean[totalWidth * height];
            int cursor = 0;
            for (int index = 0; index < glyphs.size(); index++) {
                Glyph glyph = glyphs.get(index);
                int advance = advances.get(index);
                float scale = (float) height / glyph.height();
                int sourceWidth = Math.min(glyph.width(), Math.max(advance + 1, glyph.advance()));
                for (int oy = 0; oy < height; oy++) {
                    int sy = Math.min(glyph.height() - 1, (int) (oy / scale));
                    int row = glyph.rows()[sy];
                    if (row == 0) {
                        continue;
                    }
                    for (int ox = 0; ox < advance; ox++) {
                        int sx = Math.min(sourceWidth - 1, (int) (ox / scale));
                        if (sx >= 0 && ((row >>> sx) & 1) != 0) {
                            pixels[oy * totalWidth + cursor + ox] = true;
                        }
                    }
                }
                cursor += advance;
            }
            int minX = totalWidth;
            int maxX = -1;
            int minY = height;
            int maxY = -1;
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < totalWidth; x++) {
                    if (pixels[y * totalWidth + x]) {
                        minX = Math.min(minX, x);
                        maxX = Math.max(maxX, x);
                        minY = Math.min(minY, y);
                        maxY = Math.max(maxY, y);
                    }
                }
            }
            if (maxX < minX || maxY < minY) {
                return null;
            }
            int w = maxX - minX + 1;
            int h = maxY - minY + 1;
            boolean[] trimmed = new boolean[w * h];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    trimmed[y * w + x] = pixels[(y + minY) * totalWidth + (x + minX)];
                }
            }
            return new RailMapFont.Mask(w, h, trimmed);
        }
    }

    private static List<RailSchematic.RawPoint> hLine(double y, double x1, double x2) {
        List<RailSchematic.RawPoint> p = new ArrayList<>();
        for (double x = x1; x <= x2; x += 5) {
            p.add(new RailSchematic.RawPoint(x, y));
        }
        return p;
    }

    private static List<RailSchematic.RawPoint> vLine(double x, double y1, double y2) {
        List<RailSchematic.RawPoint> p = new ArrayList<>();
        for (double y = y1; y <= y2; y += 5) {
            p.add(new RailSchematic.RawPoint(x, y));
        }
        return p;
    }

    private static List<RailSchematic.RawPoint> diagLine() {
        List<RailSchematic.RawPoint> p = new ArrayList<>();
        for (double x = -200; x <= 200; x += 5) {
            p.add(new RailSchematic.RawPoint(x, x));
        }
        return p;
    }

    private static RailSchematic.InputStation st(double x, double y, String name) {
        return new RailSchematic.InputStation(x, y, name);
    }

    private static void render(RailSchematic.Layout layout, Map<String, Integer> colors,
            Map<String, String> names, int cols, int rows, String file) throws Exception {
        List<RailMapArt.Tile> tiles = RailMapArt.paintTiles(layout, colors, names, cols, rows);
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
        ImageIO.write(out, "png", new File(file));
        System.out.println(file + " " + out.getWidth() + "x" + out.getHeight() + " tiles=" + tiles.size());
    }

    public static void main(String[] args) throws Exception {
        PreviewFont previewFont = PreviewFont.load();
        System.out.println("preview font: bitmap=" + previewFont.bitmap.size()
                + " unifont=" + previewFont.unifont.size());
        if (!previewFont.bitmap.isEmpty()) {
            RailMapFont.setProvider(previewFont);
        }
        List<RailSchematic.Input> inputs = new ArrayList<>();
        Map<String, Integer> colors = new HashMap<>();
        Map<String, String> names = new HashMap<>();

        // 1 号线及其绑定的复线（同名同色，图例应只显示一次）
        List<RailSchematic.InputStation> l1 = List.of(
                st(-220, 0, "西码头"), st(-120, 0, "港务局"), st(0, 0, "中央车站"),
                st(120, 0, "东港"));
        inputs.add(new RailSchematic.Input("l1a", false, hLine(0, -260, 260), l1));
        inputs.add(new RailSchematic.Input("l1b", true, hLine(4, -260, 260), l1));
        colors.put("l1a", 0xFFD93B3B);
        colors.put("l1b", 0xFFC62828);
        names.put("l1a", "1号线");
        names.put("l1b", "1号线");
        colors.put("l1b", 0xFFD93B3B);

        // 2 号线：南北向
        inputs.add(new RailSchematic.Input("l2", false, vLine(0, -240, 240), List.of(
                st(0, -220, "北港"), st(0, -120, "北门"), st(0, 0, "中央车站"),
                st(0, 80, "会展中心"), st(0, 220, "南岸"))));
        colors.put("l2", 0xFF3B6FD9);
        names.put("l2", "2号线");

        // 3 号线：斜穿
        inputs.add(new RailSchematic.Input("l3", false, diagLine(), List.of(
                st(-180, -180, "植物园"), st(-90, -90, "大学城"), st(0, 0, "中央车站"),
                st(160, 160, "海洋公园"))));
        colors.put("l3", 0xFF2E9E5B);
        names.put("l3", "3号线");

        // 4 号线：东西向
        inputs.add(new RailSchematic.Input("l4", false, hLine(80, -220, 220), List.of(
                st(-200, 80, "西湖"), st(-100, 80, "体育中心"), st(0, 80, "会展中心"),
                st(120, 80, "科技园"), st(200, 80, "南湖"))));
        colors.put("l4", 0xFFE0A100);
        names.put("l4", "4号线");

        // 5 号线：南北向（与 1/4 号线换乘）
        inputs.add(new RailSchematic.Input("l5", false, vLine(120, -180, 180), List.of(
                st(120, -140, "钟楼"), st(120, 0, "东港"), st(120, 80, "科技园"),
                st(120, 160, "东湖"))));
        colors.put("l5", 0xFF8E44AD);
        names.put("l5", "5号线");

        RailSchematic.Layout layout = RailSchematic.layout(inputs);
        render(layout, colors, names, 2, 2, "docs/demo/mapart_preview_2x2.png");
        render(layout, colors, names, 4, 4, "docs/demo/mapart_preview_4x4.png");
        render(layout, colors, names, 10, 10, "docs/demo/mapart_preview_10x10.png");
    }
}

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 离线演示用的 Minecraft 原版字体渲染器：读取 ascii / accented / nonlatin_european
 * 位图字体与 Unifont（CJK 回退），按游戏内 GUI 像素规则逐像素绘制。
 * 默认从本机 Fabric Loom 缓存读取客户端 jar 与资源索引，可用
 * -Dmc.client.jar=... / -Dmc.assets=... 覆盖路径。
 */
public final class McFont {
	private static final int fld_rows = 16;

	private final int scale;
	private final Map<Integer, Glyph> glyphs = new HashMap<>();

	private static final class Glyph {
		final int advance;      // GUI 像素宽
		final int bearingTop;   // 基线以上高度（原版 ascent）
		final int oversample;   // 每个 GUI 像素对应的源像素：位图为 1，Unifont 为 2
		final int w;
		final int h;
		final int[] pixels;     // 位图字形像素（ARGB），非位图字形为 null
		final int[] rows;       // Unifont 的 16 行 16 位掩码，非 Unifont 字形为 null

		Glyph(int advance, int bearingTop, int oversample, int w, int h, int[] pixels, int[] rows) {
			this.advance = advance;
			this.bearingTop = bearingTop;
			this.oversample = oversample;
			this.w = w;
			this.h = h;
			this.pixels = pixels;
			this.rows = rows;
		}
	}

	public McFont(int scale) throws Exception {
		this.scale = scale;
		Path jarPath = Path.of(System.getProperty("mc.client.jar",
				System.getProperty("user.home") + "/.gradle/caches/fabric-loom/26.1.2/minecraft-client-only.jar"));
		try (ZipFile jar = new ZipFile(jarPath.toFile())) {
			JsonObject include = JsonParser.parseString(
					readText(jar, "assets/minecraft/font/include/default.json")).getAsJsonObject();
			for (JsonElement element : include.getAsJsonArray("providers")) {
				JsonObject provider = element.getAsJsonObject();
				if ("bitmap".equals(provider.get("type").getAsString())) {
					loadBitmap(jar, provider);
				}
			}
		}
		// 原版空格由 space provider 提供（advance 4），位图网格里的空白空格必须被它覆盖
		glyphs.put(32, new Glyph(4, 7, 1, 0, 0, null, null));
		glyphs.put(0x200C, new Glyph(0, 7, 1, 0, 0, null, null));
		loadUnifont();
	}

	private static String readText(ZipFile jar, String entry) throws Exception {
		try (InputStream in = jar.getInputStream(jar.getEntry(entry))) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private void loadBitmap(ZipFile jar, JsonObject provider) throws Exception {
		String file = provider.get("file").getAsString(); // 例如 minecraft:font/ascii.png
		int colon = file.indexOf(':');
		String namespace = colon < 0 ? "minecraft" : file.substring(0, colon);
		String path = colon < 0 ? file : file.substring(colon + 1);
		String entry = "assets/" + namespace + "/textures/" + path;
		BufferedImage image;
		try (InputStream in = jar.getInputStream(jar.getEntry(entry))) {
			image = ImageIO.read(in);
		}
		JsonArray chars = provider.getAsJsonArray("chars");
		int rowCount = chars.size();
		String firstRow = chars.get(0).getAsString();
		int colCount = firstRow.codePointCount(0, firstRow.length());
		int cellW = image.getWidth() / colCount;
		int cellH = image.getHeight() / rowCount;
		int ascent = provider.has("ascent") ? provider.get("ascent").getAsInt() : 7;
		int guiHeight = provider.has("height") ? provider.get("height").getAsInt() : 8;
		float guiScale = (float) cellH / (float) guiHeight; // 正常资源均为 1
		int imageW = image.getWidth();
		int[] all = image.getRGB(0, 0, imageW, image.getHeight(), null, 0, imageW);
		for (int row = 0; row < rowCount; row++) {
			String line = chars.get(row).getAsString();
			int col = 0;
			for (int offset = 0; offset < line.length();) {
				int codepoint = line.codePointAt(offset);
				offset += Character.charCount(codepoint);
				if (codepoint != 0) {
					int[] pixels = new int[cellW * cellH];
					for (int y = 0; y < cellH; y++) {
						System.arraycopy(all, (row * cellH + y) * imageW + col * cellW,
								pixels, y * cellW, cellW);
					}
					int actual = 0;
					outer:
					for (int x = cellW - 1; x >= 0; x--) {
						for (int y = 0; y < cellH; y++) {
							if ((pixels[x + y * cellW] >>> 24) != 0) {
								actual = x + 1;
								break outer;
							}
						}
					}
					int advance = (int) Math.floor(actual * guiScale + 0.5) + 1;
					glyphs.putIfAbsent(codepoint,
							new Glyph(advance, ascent, 1, cellW, cellH, pixels, null));
				}
				col++;
			}
		}
	}

	private void loadUnifont() throws Exception {
		Path assets = Path.of(System.getProperty("mc.assets",
				System.getProperty("user.home") + "/.gradle/caches/fabric-loom/assets"));
		Path indexFile;
		try (var listing = Files.list(assets.resolve("indexes"))) {
			indexFile = listing.filter(p -> p.getFileName().toString().startsWith("26.1.2-"))
					.sorted((a, b) -> a.getFileName().toString().compareTo(b.getFileName().toString()))
					.reduce((a, b) -> b).orElse(null);
		}
		if (indexFile == null) {
			throw new IllegalStateException("找不到 26.1.2 资源索引：" + assets.resolve("indexes"));
		}
		JsonObject index = JsonParser.parseString(Files.readString(indexFile)).getAsJsonObject();
		JsonObject object = index.getAsJsonObject("objects").getAsJsonObject("minecraft/font/unifont.zip");
		String hash = object.get("hash").getAsString();
		Path zipPath = assets.resolve("objects").resolve(hash.substring(0, 2)).resolve(hash);
		try (ZipFile zip = new ZipFile(zipPath.toFile())) {
			ZipEntry hexEntry = null;
			for (Enumeration<? extends ZipEntry> entries = zip.entries(); entries.hasMoreElements();) {
				ZipEntry candidate = entries.nextElement();
				if (candidate.getName().endsWith(".hex")) {
					hexEntry = candidate;
					break;
				}
			}
			if (hexEntry == null) {
				throw new IllegalStateException("Unifont 压缩包内没有 .hex 文件");
			}
			try (BufferedReader reader = new BufferedReader(
					new InputStreamReader(zip.getInputStream(hexEntry), StandardCharsets.US_ASCII))) {
				String line;
				while ((line = reader.readLine()) != null) {
					int colon = line.indexOf(':');
					if (colon <= 0) {
						continue;
					}
					int codepoint;
					try {
						codepoint = Integer.parseInt(line.substring(0, colon).trim(), 16);
					} catch (NumberFormatException ignored) {
						continue;
					}
					if (codepoint <= 0 || glyphs.containsKey(codepoint)) {
						continue;
					}
					String hex = line.substring(colon + 1).trim();
					if (hex.length() < fld_rows * 4) {
						continue;
					}
					int[] rows = new int[fld_rows];
					for (int r = 0; r < fld_rows; r++) {
						rows[r] = Integer.parseInt(hex.substring(r * 4, r * 4 + 4), 16);
					}
					// 原版 Unifont 默认左右边界 0..15：宽度 16、advance = 16/2+1、oversample=2
					glyphs.putIfAbsent(codepoint, new Glyph(9, 7, 2, 16, 16, null, rows));
				}
			}
		}
	}

	private Glyph glyph(int codepoint) {
		Glyph glyph = glyphs.get(codepoint);
		return glyph == null ? glyphs.get(63) : glyph;
	}

	/** 文本在 GUI 像素下的宽度（与原版 Font.width 相同的 advance 累加）。 */
	public int width(String text) {
		int width = 0;
		for (int i = 0; i < text.length();) {
			int codepoint = text.codePointAt(i);
			i += Character.charCount(codepoint);
			Glyph glyph = glyph(codepoint);
			width += glyph == null ? 4 : glyph.advance;
		}
		return width;
	}

	/**
	 * 以 GUI 坐标 (x, y) 为行顶绘制文本；y 对应原版 GUI 文本的 y（基线在 y+7）。
	 * 与原版一致，重音字形会伸出到 y-3。
	 */
	public void draw(Graphics2D graphics, String text, int x, int y, int argb, boolean shadow) {
		if (text.isEmpty()) {
			return;
		}
		int width = width(text);
		int topGui = -3; // accented.png 的字形最高伸出 3 像素
		int rowsGui = 12;
		int devW = (width + (shadow ? 1 : 0)) * scale;
		int devH = (rowsGui + (shadow ? 1 : 0)) * scale;
		if (devW <= 0 || devH <= 0) {
			return;
		}
		int[] buffer = new int[devW * devH];
		int shadowArgb = (argb & 0xFCFCFC) >> 2 | (argb & 0xFF000000);
		if (shadow) {
			paint(buffer, devW, devH, text, scale, scale, shadowArgb, topGui);
		}
		paint(buffer, devW, devH, text, 0, 0, argb, topGui);
		BufferedImage image = new BufferedImage(devW, devH, BufferedImage.TYPE_INT_ARGB);
		image.setRGB(0, 0, devW, devH, buffer, 0, devW);
		graphics.drawImage(image, x * scale, (y + topGui) * scale, null);
	}

	private void paint(int[] buffer, int devW, int devH, String text,
			int offsetX, int offsetY, int argb, int topGui) {
		int cursor = offsetX;
		for (int i = 0; i < text.length();) {
			int codepoint = text.codePointAt(i);
			i += Character.charCount(codepoint);
			Glyph glyph = glyph(codepoint);
			if (glyph == null) {
				cursor += 4 * scale;
				continue;
			}
			int baseY = offsetY + (7 - glyph.bearingTop - topGui) * scale;
			if (glyph.pixels != null) {
				int block = Math.max(1, scale / glyph.oversample);
				for (int sy = 0; sy < glyph.h; sy++) {
					for (int sx = 0; sx < glyph.w; sx++) {
						if ((glyph.pixels[sx + sy * glyph.w] >>> 24) == 0) {
							continue;
						}
						int dx = cursor + sx * block;
						int dy = baseY + sy * block;
						for (int py = 0; py < block; py++) {
							for (int px = 0; px < block; px++) {
								int tx = dx + px;
								int ty = dy + py;
								if (tx >= 0 && tx < devW && ty >= 0 && ty < devH) {
									buffer[tx + ty * devW] = argb;
								}
							}
						}
					}
				}
			} else if (glyph.rows != null) {
				int block = Math.max(1, scale / glyph.oversample);
				for (int sy = 0; sy < fld_rows; sy++) {
					int bits = glyph.rows[sy];
					for (int sx = 0; sx < 16; sx++) {
						if ((bits & (0x8000 >>> sx)) == 0) {
							continue;
						}
						int dx = cursor + sx * block;
						int dy = baseY + sy * block;
						for (int py = 0; py < block; py++) {
							for (int px = 0; px < block; px++) {
								int tx = dx + px;
								int ty = dy + py;
								if (tx >= 0 && tx < devW && ty >= 0 && ty < devH) {
									buffer[tx + ty * devW] = argb;
								}
							}
						}
					}
				}
			}
			cursor += glyph.advance * scale;
		}
	}
}

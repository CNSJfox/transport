package dev.transport.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.transport.route.RailMapFont;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 客户端像素字体：直接读取原版 {@code ascii.png} 等点阵字体与 unifont 点阵，
 * 让地图画里的站名和游戏内字体保持同样的像素风格。
 *
 * <p>渲染不依赖系统字体：ASCII 按 8px 点阵放大 2 倍，中文按 unifont 的 16×16 点阵原样输出，
 * 两者高度一致。资源读取失败时由 {@link RailMapFont} 自动回退到 AWT。
 */
public final class McMapFont implements RailMapFont.Provider {
	private static final Logger LOGGER = LoggerFactory.getLogger("transport-map-font");
	private static final Identifier DEFAULT_JSON =
			Identifier.fromNamespaceAndPath("minecraft", "font/include/default.json");
	private static final Identifier UNIFONT_ZIP =
			Identifier.fromNamespaceAndPath("minecraft", "font/unifont.zip");

	/** 单个点阵字形：逐行位图（bit x = 像素 x），宽、高、步进都以原始像素计。 */
	private record Glyph(int[] rows, int width, int height, int advance) {
		boolean at(int x, int y) {
			return x >= 0 && x < width && y >= 0 && y < height && ((rows[y] >>> x) & 1) != 0;
		}
	}

	private static final class Data {
		final Map<Integer, Glyph> bitmap = new HashMap<>();
		final Map<Integer, Glyph> unifont = new HashMap<>();
	}

	private volatile Data data;
	private volatile boolean attempted;

	/** 安装到主源码集的字体栅格化入口。 */
	public static void install() {
		try {
			RailMapFont.setProvider(new McMapFont());
		} catch (Throwable t) {
			LOGGER.warn("[transport] MC pixel map font unavailable, keeping AWT fallback", t);
		}
	}

	private Data data() {
		Data current = data;
		if (current != null || attempted) {
			return current;
		}
		synchronized (this) {
			if (data == null && !attempted) {
				attempted = true;
				try {
					data = load();
					if (data != null) {
						LOGGER.info("[transport] MC pixel map font loaded ({} bitmap + {} unifont glyphs)",
								data.bitmap.size(), data.unifont.size());
					}
				} catch (Throwable t) {
					LOGGER.warn("[transport] MC pixel map font failed to load; using AWT", t);
				}
			}
			return data;
		}
	}

	private static Data load() throws IOException {
		Minecraft client = Minecraft.getInstance();
		if (client == null) {
			return null;
		}
		Data result = new Data();
		try (InputStream in = client.getResourceManager().open(DEFAULT_JSON)) {
			JsonObject root = JsonParser.parseReader(
					new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
			JsonArray providers = root.getAsJsonArray("providers");
			for (JsonElement element : providers) {
				JsonObject provider = element.getAsJsonObject();
				if (!provider.has("type") || !"bitmap".equals(provider.get("type").getAsString())) {
					continue;
				}
				// 字体 JSON 里的 file 写的是 font/xxx.png，ResourceManager 实际路径带 textures/ 前缀
				Identifier raw = Identifier.parse(provider.get("file").getAsString());
				Identifier file = Identifier.fromNamespaceAndPath(raw.getNamespace(), "textures/" + raw.getPath());
				JsonArray chars = provider.getAsJsonArray("chars");
				if (chars == null || chars.isEmpty()) {
					continue;
				}
				BufferedImage image;
				try (InputStream imageIn = client.getResourceManager().open(file)) {
					image = ImageIO.read(imageIn);
				}
				if (image == null) {
					continue;
				}
				int rows = chars.size();
				int cellW = image.getWidth() / 16;
				int cellH = image.getHeight() / rows;
				if (cellW <= 0 || cellH <= 0) {
					continue;
				}
				for (int row = 0; row < rows; row++) {
					String line = chars.get(row).getAsString();
					int col = 0;
					for (int i = 0; i < line.length() && col < 16; ) {
						int cp = line.codePointAt(i);
						i += Character.charCount(cp);
						if (cp != 0) {
							Glyph glyph = readGlyph(image, col * cellW, row * cellH, cellW, cellH);
							if (glyph != null) {
								result.bitmap.putIfAbsent(cp, glyph);
							}
						}
						col++;
					}
				}
			}
		}
		try (InputStream in = client.getResourceManager().open(UNIFONT_ZIP);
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
						parseUnifontLine(line, result.unifont);
					}
				}
				break;
			}
		} catch (Throwable t) {
			// unifont 不可用时仍可用 bitmap（英文）与 AWT 兜底
			LOGGER.warn("[transport] unifont glyphs unavailable: {}", t.toString());
		}
		if (result.bitmap.isEmpty()) {
			return null;
		}
		return result;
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
		Data data = data();
		if (data == null) {
			return null;
		}
		// 以 16px 为基准高度取整数倍：ASCII 8px 点阵放大 2×，unifont 16×16 点阵原样（或再整数倍放大），
		// 比按任意字号重采样更清晰，也更接近游戏里原版字体的观感。
		int unit = Math.max(1, (int) Math.round(size / 16.0));
		int height = 16 * unit;

		List<Glyph> glyphs = new ArrayList<>();
		List<Integer> advances = new ArrayList<>();
		int totalWidth = 0;
		for (int i = 0; i < text.length(); ) {
			int cp = text.codePointAt(i);
			i += Character.charCount(cp);
			Glyph glyph = data.bitmap.get(cp);
			if (glyph == null) {
				glyph = data.unifont.get(cp);
			}
			if (glyph == null) {
				glyph = data.bitmap.get((int) '?');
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

		// 裁掉四周空白，与 AWT 版本的 Mask 语义保持一致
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

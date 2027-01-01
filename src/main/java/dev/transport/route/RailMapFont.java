package dev.transport.route;

import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.Locale;

/**
 * 把站名栅格化成像素蒙版，供地图画（服务端生成的原版地图）写像素用。
 *
 * <p>主源码集里没有客户端字体，这里用 JDK 自带的 AWT 把文字画到内存图再取像素；
 * 整个类只在真正要写站名时才加载，AWT 不可用（精简运行库等）时由调用方 catch 后跳过文字。
 *
 * <p>字体选择：逻辑字体 {@code SansSerif} 在部分系统上不含中文字形，会导致站名变成方块或空白。
 * 这里优先尝试常见的 CJK 字体族，找不到再遍历系统已安装字体，直到找到一个能完整显示
 * 中文样例的字体；仍然找不到才退回 {@code SansSerif}。
 *
 * <p>客户端可以安装 {@link Provider}（读取原版 {@code ascii.png} 与 unifont 点阵）来得到
 * 与游戏内一致的像素字体；未安装或读取失败时回退到 AWT 字体。
 */
public final class RailMapFont {
	/** 客户端像素字体提供器；返回 {@code null} 表示回退到 AWT。 */
	public interface Provider {
		Mask mask(String text, int size);
	}

	public record Mask(int width, int height, boolean[] pixels) {
	}

	private static volatile Provider provider;

	/** 安装（或清除）像素字体提供器。 */
	public static void setProvider(Provider newProvider) {
		provider = newProvider;
	}

	/** 用来探测字体是否包含中文字形的样例。 */
	private static final String CJK_SAMPLE = "站台线路车站终点";
	private static final String[] PREFERRED_FAMILIES = {
			"Microsoft YaHei", "SimHei", "SimSun", "Noto Sans CJK SC", "Noto Sans SC",
			"Source Han Sans SC", "WenQuanYi Micro Hei", "WenQuanYi Zen Hei",
			"PingFang SC", "Hiragino Sans GB", "Arial Unicode MS", "Droid Sans Fallback"
	};
	private static String chosenFamily;
	private static boolean familyResolved;

	private RailMapFont() {
	}

	private static Font baseFont(int size) {
		String family = resolveFamily();
		return new Font(family, Font.BOLD, Math.max(6, size));
	}

	/** 惰性解析支持中文的字体族；只解析一次。 */
	private static String resolveFamily() {
		if (familyResolved) {
			return chosenFamily == null ? Font.SANS_SERIF : chosenFamily;
		}
		familyResolved = true;
		try {
			GraphicsEnvironment env = GraphicsEnvironment.getLocalGraphicsEnvironment();
			String[] available = env.getAvailableFontFamilyNames();
			java.util.Set<String> installed = new java.util.HashSet<>();
			for (String name : available) {
				installed.add(name.toLowerCase(Locale.ROOT));
			}
			for (String preferred : PREFERRED_FAMILIES) {
				if (installed.contains(preferred.toLowerCase(Locale.ROOT))
						&& new Font(preferred, Font.BOLD, 12).canDisplayUpTo(CJK_SAMPLE) == -1) {
					chosenFamily = preferred;
					return chosenFamily;
				}
			}
			for (String name : available) {
				Font candidate = new Font(name, Font.BOLD, 12);
				if (candidate.canDisplayUpTo(CJK_SAMPLE) == -1) {
					chosenFamily = name;
					return chosenFamily;
				}
			}
		} catch (Throwable ignored) {
			// AWT/字体服务不可用：退回逻辑字体，由调用方在绘制失败时跳过文字。
		}
		chosenFamily = Font.SANS_SERIF;
		return chosenFamily;
	}

	/**
	 * 把一行文字栅格化成像素蒙版。优先使用已安装的像素字体提供器；没有安装或提供器抛错时回退到 AWT。
	 */
	public static Mask mask(String text, int size) {
		if (text == null || text.isBlank()) {
			return null;
		}
		Provider current = provider;
		if (current != null) {
			try {
				Mask result = current.mask(text, size);
				if (result != null) {
					return result;
				}
			} catch (Throwable ignored) {
				// 资源未就绪、字体解析失败等：退回 AWT，保证地图画仍能生成。
			}
		}
		return awtMask(text, size);
	}

	private static Mask awtMask(String text, int size) {
		Font font = baseFont(size);
		BufferedImage probe = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
		Graphics2D probeGraphics = probe.createGraphics();
		probeGraphics.setFont(font);
		FontMetrics metrics = probeGraphics.getFontMetrics();
		int width = Math.max(1, metrics.stringWidth(text));
		int height = Math.max(1, metrics.getHeight());
		int ascent = metrics.getAscent();
		probeGraphics.dispose();

		BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
		Graphics2D graphics = image.createGraphics();
		// 文字很小：开启文字平滑再按透明度取阈值，笔画比纯点阵字体完整得多。
		graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
				RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
		graphics.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS,
				RenderingHints.VALUE_FRACTIONALMETRICS_OFF);
		graphics.setColor(Color.WHITE);
		graphics.setFont(font);
		graphics.drawString(text, 0, ascent);
		graphics.dispose();

		boolean[] pixels = new boolean[width * height];
		int minX = width;
		int maxX = -1;
		int minY = height;
		int maxY = -1;
		for (int y = 0; y < height; y++) {
			for (int x = 0; x < width; x++) {
				int alpha = (image.getRGB(x, y) >>> 24) & 0xFF;
				if (alpha >= 100) {
					pixels[y * width + x] = true;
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
		int trimmedW = maxX - minX + 1;
		int trimmedH = maxY - minY + 1;
		boolean[] trimmed = new boolean[trimmedW * trimmedH];
		for (int y = 0; y < trimmedH; y++) {
			for (int x = 0; x < trimmedW; x++) {
				trimmed[y * trimmedW + x] = pixels[(y + minY) * width + (x + minX)];
			}
		}
		return new Mask(trimmedW, trimmedH, trimmed);
	}
}

package dev.transport.client;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/**
 * A single palette square under the pen button: click it to use that ink colour for new lines.
 *
 * <p>A plain {@link AbstractWidget} rather than a {@code Button}: a button's background is drawn by the
 * vanilla sprite sheet, and a colour swatch needs to actually be the colour. The selected one gets a
 * white border (plus a dark inner ring) so it reads on both dark and light map tiles.
 */
final class ColorSwatch extends AbstractWidget {
	private final int color;

	ColorSwatch(int x, int y, int size, int color) {
		super(x, y, size, size, Component.empty());
		this.color = color;
	}

	@Override
	public void onClick(MouseButtonEvent event, boolean doubleClick) {
		ClientConfig config = ClientConfig.get();
		config.sketchColor = color;
		config.save();
	}

	@Override
	protected void extractWidgetRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
			float partialTick) {
		boolean selected = ClientConfig.get().sketchColor == color;
		graphics.fill(getX(), getY(), getX() + getWidth(), getY() + getHeight(), color);
		int border = selected ? 0xFFFFFFFF : (isHovered() ? 0xFFD0D0D0 : 0xFF303030);
		outline(graphics, getX(), getY(), getWidth(), getHeight(), border);
		if (selected) {
			outline(graphics, getX() + 2, getY() + 2, getWidth() - 4, getHeight() - 4, 0xFF000000);
		}
	}

	private static void outline(GuiGraphicsExtractor graphics, int x, int y, int width, int height,
			int color) {
		graphics.fill(x, y, x + width, y + 1, color);
		graphics.fill(x, y + height - 1, x + width, y + height, color);
		graphics.fill(x, y, x + 1, y + height, color);
		graphics.fill(x + width - 1, y, x + width, y + height, color);
	}

	@Override
	protected void updateWidgetNarration(NarrationElementOutput output) {
		// Colour swatches carry no text; the selected border is the whole affordance.
	}
}

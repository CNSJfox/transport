package dev.transport.client;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.function.Consumer;

/** Small text input dialog: replaces the "prefilled chat command" trick for renames and sign text. */
public class TextInputScreen extends Screen {
	private final Screen parent;
	private final Consumer<String> onDone;
	private EditBox field;

	public TextInputScreen(Screen parent, String title, String initial, Consumer<String> onDone) {
		super(net.minecraft.client.Minecraft.getInstance(),
				net.minecraft.client.Minecraft.getInstance().font, Component.literal(title));
		this.parent = parent;
		this.onDone = onDone;
		this.initial = initial;
	}

	private final String initial;

	@Override
	protected void init() {
		int w = 200;
		int x = width / 2 - w / 2;
		int y = height / 2 - 20;
		field = new EditBox(font, x, y, w, 20, Component.literal(""));
		field.setValue(initial);
		field.setMaxLength(120);
		addRenderableWidget(field);
		setInitialFocus(field);
		addRenderableWidget(Button.builder(Component.translatable("transport.ui.ok"), b -> submit())
				.bounds(x, y + 26, 96, 20).build());
		addRenderableWidget(Button.builder(Component.translatable("transport.ui.cancel"), b ->
				net.minecraft.client.Minecraft.getInstance().setScreen(parent))
				.bounds(x + 104, y + 26, 96, 20).build());
	}

	private void submit() {
		String value = field.getValue().trim();
		net.minecraft.client.Minecraft.getInstance().setScreen(parent);
		if (!value.isEmpty()) {
			onDone.accept(value);
		}
	}
}

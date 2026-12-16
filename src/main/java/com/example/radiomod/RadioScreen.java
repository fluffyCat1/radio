package com.example.radiomod;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.network.PacketDistributor;

class RadioScreen extends Screen {
    private final RadioBlockEntity radio;
    private EditBox input;

    RadioScreen(RadioBlockEntity radio) {
        super(Component.literal("Радио: ссылка на трек"));
        this.radio = radio;
    }

    @Override
    protected void init() {
        input = new EditBox(font, width / 2 - 150, height / 2 - 20, 300, 20, title);
        input.setMaxLength(500);
        input.setValue(radio.url);
        addRenderableWidget(input);
        setInitialFocus(input);
        addRenderableWidget(Button.builder(Component.literal("Играть"), b -> send(true))
                .bounds(width / 2 - 105, height / 2 + 10, 100, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Стоп"), b -> send(false))
                .bounds(width / 2 + 5, height / 2 + 10, 100, 20).build());
    }

    private void send(boolean play) {
        PacketDistributor.sendToServer(new RadioPayload(radio.getBlockPos(), input.getValue(), play));
        onClose();
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partial) {
        super.render(g, mouseX, mouseY, partial);
        g.drawCenteredString(font, title, width / 2, height / 2 - 40, 0xFFFFFF);
    }

    @Override
    public boolean isPauseScreen() { return false; }
}

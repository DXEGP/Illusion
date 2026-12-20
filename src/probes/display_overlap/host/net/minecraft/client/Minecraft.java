package net.minecraft.client;

import net.minecraft.client.renderer.GameRenderer;

public final class Minecraft {
    private static final Minecraft INSTANCE = new Minecraft();
    public final GameRenderer gameRenderer = new GameRenderer();

    public static Minecraft getInstance() {
        return INSTANCE;
    }
}

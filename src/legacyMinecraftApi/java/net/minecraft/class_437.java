package net.minecraft;

import java.util.List;

// Compile-only signatures for Screen in Minecraft 1.14 and 1.15.
// Generic parameters are unnecessary for the runtime field descriptors.
public abstract class class_437 {
    protected List<Object> children;
    protected List<Object> buttons;
    protected class_327 font;
    public int width;
    public int height;

    protected class_437(class_2561 title) {}
    protected void init() {}
    public void tick() {}
    public void render(int x, int y, float delta) {}
    public void renderBackground() {}
    public boolean keyPressed(int key, int scan, int modifiers) { return false; }
}

package i18nautoupdatemod.fabricloader.modmenu;

import net.minecraft.class_2561;
import net.minecraft.class_342;
import net.minecraft.class_437;

import java.util.List;
import java.util.function.Consumer;

/** Native Screen for 1.14/1.15, before the Fabric Screen API was available. */
final class LegacyConfigHost extends class_437 {
    private final Consumer<Object> initialize;
    private final Runnable cancel;

    public LegacyConfigHost(class_2561 title, Consumer<Object> initialize, Runnable cancel) {
        super(title);
        this.initialize = initialize;
        this.cancel = cancel;
    }

    @Override
    protected void init() {
        initialize.accept(this);
    }

    public Object getNativeFont() {
        return font;
    }

    public void replaceWidgets(List<Object> widgets) {
        buttons.clear();
        children.clear();
        buttons.addAll(widgets);
        children.addAll(widgets);
    }

    @Override
    public void tick() {
        for (Object widget : buttons) {
            if (widget instanceof class_342) {
                ((class_342) widget).method_1865();
            }
        }
    }

    @Override
    public void render(int mouseX, int mouseY, float delta) {
        renderBackground();
        super.render(mouseX, mouseY, delta);
    }

    @Override
    public boolean keyPressed(int key, int scan, int modifiers) {
        if (key == 256) { // GLFW_KEY_ESCAPE
            cancel.run();
            return true;
        }
        return super.keyPressed(key, scan, modifiers);
    }
}

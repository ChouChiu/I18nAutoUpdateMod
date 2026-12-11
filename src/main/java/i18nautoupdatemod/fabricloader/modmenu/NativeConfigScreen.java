package i18nautoupdatemod.fabricloader.modmenu;

import i18nautoupdatemod.core.ModConfig;
import i18nautoupdatemod.util.Log;
import net.fabricmc.loader.api.MappingResolver;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Builds the same native widgets on both screen hosts. Starting with 1.16,
 * the Fabric Screen API bundled with Mod Menu installs them on a vanilla screen.
 */
final class NativeConfigScreen {
    private static final String SCREEN_API = "net.fabricmc.fabric.api.client.screen.v1.";
    private static final String KEY = "i18nautoupdatemod.config.";
    private static final int ROW = 22;
    private static final List<String> SOURCES = Arrays.asList(
            ModConfig.SOURCE_AUTO, ModConfig.SOURCE_GITHUB, ModConfig.SOURCE_CFPA,
            ModConfig.SOURCE_COMMUNITY, ModConfig.SOURCE_BMCL);

    private final Map<Object, Page> pages = new WeakHashMap<>();
    private final Bindings game;

    NativeConfigScreen(MappingResolver mappings, boolean legacyHost) throws ReflectiveOperationException {
        game = new Bindings(mappings, legacyHost);
        if (legacyHost) {
            return;
        }
        Class<?> events = Class.forName(SCREEN_API + "ScreenEvents");
        Class<?> afterInit = Class.forName(SCREEN_API + "ScreenEvents$AfterInit");
        Object event = events.getField("AFTER_INIT").get(null);
        Class<?> eventClass = Class.forName("net.fabricmc.fabric.api.event.Event");
        eventClass.getMethod("register", Object.class).invoke(event,
                ModMenuAdapter.proxy(afterInit, (listener, method, args) -> {
                    Page page = pages.get(args[1]);
                    if (page != null) {
                        populate(args[1], (Integer) args[2], (Integer) args[3], page);
                    }
                    return null;
                }));
    }

    Object open(Object parent, Path directory) {
        try {
            return makeScreen(new Page(new Draft(directory, parent), 0, null));
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.warning("Could not open I18nAutoUpdateMod settings: %s", e);
            return null;
        }
    }

    private Object makeScreen(Page page) throws ReflectiveOperationException {
        if (game.legacyHost != null) {
            return game.legacyHost.newInstance(game.text(KEY + "title",
                            game.text(KEY + (page.index == 0 ? "download" : "startup"))),
                    (Consumer<Object>) screen -> {
                        try {
                            populate(screen, game.width.getInt(screen), game.height.getInt(screen), page);
                        } catch (IllegalAccessException e) {
                            Log.warning("Could not size I18nAutoUpdateMod settings: %s", e);
                        }
                    }, (Runnable) () -> close(page.draft));
        }
        Object empty = game.text("");
        Object callback = ModMenuAdapter.proxy(game.booleanConsumer, (listener, method, args) -> {
            // Escape is delivered by ConfirmScreen as a negative response.
            if (method.getParameterCount() == 1 && method.getParameterTypes()[0] == boolean.class) {
                close(page.draft);
            }
            return null;
        });
        Object screen = game.confirm.newInstance(callback, empty, empty, game.text("gui.back"), game.text("gui.cancel"));
        pages.put(screen, page);
        return screen;
    }

    private void populate(Object screen, int screenWidth, int screenHeight, Page page) {
        try {
            Draft draft = page.draft;
            ModConfig settings = draft.settings;
            List<Object> widgets = new ArrayList<>();
            Object font = game.font(screen);
            int width = Math.min(310, screenWidth - 12);
            int x = (screenWidth - width) / 2;
            int y = Math.max(2, (screenHeight - ROW * 8) / 2);
            String section = page.index == 0 ? "download" : "startup";
            widgets.add(game.label(font, game.text(KEY + "title", game.text(KEY + section)), x, y, width));
            y += ROW;
            if (page.index == 0) {
                widgets.add(game.cycle(x, y, width,
                        () -> game.text(KEY + "value", game.text(KEY + "source"), game.text(KEY + "source."
                                + settings.defaultSource.replace(' ', '_').toLowerCase(java.util.Locale.ROOT))),
                        () -> settings.defaultSource = SOURCES.get((SOURCES.indexOf(settings.defaultSource) + 1) % SOURCES.size())));
                widgets.add(game.toggle("per_mod", x, y += ROW, width,
                        () -> settings.perModDownload, () -> settings.perModDownload = !settings.perModDownload));
                widgets.add(game.toggle("beta", x, y += ROW, width,
                        () -> settings.betaPack, () -> settings.betaPack = !settings.betaPack));
                widgets.add(game.toggle("merge", x, y += ROW, width,
                        () -> settings.mergeLoaders, () -> settings.mergeLoaders = !settings.mergeLoaders));
                addInput(widgets, font, "mirrors", draft.mirrors, value -> draft.mirrors = value, 256, x, y += ROW, width);
            } else {
                widgets.add(game.toggle("force_bottom", x, y, width,
                        () -> settings.forceBottom, () -> settings.forceBottom = !settings.forceBottom));
                widgets.add(game.toggle("only_chinese", x, y += ROW, width,
                        () -> settings.onlyWhenChineseSystem, () -> settings.onlyWhenChineseSystem = !settings.onlyWhenChineseSystem));
                addInput(widgets, font, "timeout", draft.timeout, value -> draft.timeout = value, 10, x, y += ROW, width);
                addInput(widgets, font, "ttl", draft.ttl, value -> draft.ttl = value, 10, x, y += ROW, width);
                addInput(widgets, font, "exclude", draft.excluded, value -> draft.excluded = value, 4096, x, y += ROW, width);
            }
            widgets.add(game.label(font, game.text(KEY + (page.error == null ? "restart" : page.error)),
                    x, y += ROW, width));
            y += ROW;
            int buttonWidth = (width - 8) / 3;
            widgets.add(game.button(game.text(KEY + (page.index == 0 ? "startup" : "download")),
                    x, y, buttonWidth, button -> show(new Page(draft, 1 - page.index, null))));
            widgets.add(game.button(game.text(KEY + "save"), x + buttonWidth + 4, y, buttonWidth,
                    button -> save(page)));
            widgets.add(game.button(game.text("gui.cancel"), x + 2 * (buttonWidth + 4), y, buttonWidth,
                    button -> close(draft)));

            game.replaceWidgets(screen, widgets);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.warning("Could not build I18nAutoUpdateMod settings: %s", e);
        }
    }

    private void addInput(List<Object> widgets, Object font, String key, String value,
                          Consumer<String> changed, int maxLength, int x, int y, int width)
            throws ReflectiveOperationException {
        Object label = game.text(KEY + key);
        int labelWidth = width / 2 - 3;
        widgets.add(game.label(font, label, x, y, labelWidth));
        widgets.add(game.input(font, label, value, changed, maxLength,
                x + labelWidth + 6, y, width - labelWidth - 6));
    }

    private void save(Page page) {
        Draft draft = page.draft;
        try {
            draft.settings.initialTimeout = nonNegative(draft.timeout);
            draft.settings.cacheTtlHours = nonNegative(draft.ttl);
        } catch (NumberFormatException e) {
            show(new Page(draft, 1, "invalid_number"));
            return;
        }
        draft.settings.mirrorPriority = commaList(draft.mirrors);
        draft.settings.excludeMods = commaList(draft.excluded);
        try {
            draft.settings.save(draft.directory);
            close(draft);
        } catch (IOException e) {
            Log.warning("Could not save I18nAutoUpdateMod settings: %s", e);
            show(new Page(draft, page.index, "save_failed"));
        }
    }

    private void show(Page page) {
        try {
            game.show(makeScreen(page));
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.warning("Could not switch I18nAutoUpdateMod settings page: %s", e);
        }
    }

    private void close(Draft draft) {
        try {
            game.show(draft.parent);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.warning("Could not return to Mod Menu: %s", e);
        }
    }

    private static int nonNegative(String value) {
        int result = Integer.parseInt(value.trim());
        if (result < 0) {
            throw new NumberFormatException(value);
        }
        return result;
    }

    private static List<String> commaList(String input) {
        return Arrays.stream(input.split("[,，]")).map(String::trim)
                .filter(item -> !item.isEmpty()).collect(Collectors.toList());
    }

    private static final class Page {
        final Draft draft;
        final int index;
        final String error;

        Page(Draft draft, int index, String error) {
            this.draft = draft;
            this.index = index;
            this.error = error;
        }
    }

    private static final class Draft {
        final Path directory;
        final Object parent;
        final ModConfig settings;
        String timeout;
        String ttl;
        String mirrors;
        String excluded;

        Draft(Path directory, Object parent) {
            this.directory = directory;
            this.parent = parent;
            settings = ModConfig.loadForEditing(directory);
            String preferred = settings.normalizedDefaultSource();
            settings.defaultSource = preferred == null ? ModConfig.SOURCE_AUTO : preferred;
            timeout = Integer.toString(settings.initialTimeout);
            ttl = Integer.toString(settings.cacheTtlHours);
            mirrors = join(settings.mirrorPriority);
            excluded = join(settings.excludeMods);
        }

        private static String join(List<String> values) {
            return values == null ? "" : values.stream().filter(java.util.Objects::nonNull).collect(Collectors.joining(", "));
        }
    }

    @FunctionalInterface
    private interface Caption {
        Object get() throws ReflectiveOperationException;
    }

    /** Maps intermediary names for obfuscated Minecraft and uses Mojang names on 26.x. */
    private static final class Bindings {
        private final MappingResolver mappings;
        private final boolean named;
        final Class<?> booleanConsumer;
        final Constructor<?> confirm;
        final Constructor<?> legacyHost;
        final Field width;
        final Field height;
        private final Method installLegacyWidgets;
        private final Method getWidgets;
        private final Method getFont;
        private final Method flattenText;
        private final Method getClient;
        private final Field gui;
        private final Method setScreen;
        private final Constructor<?> legacyTranslation;
        private final Method translation;
        private final Method literal;
        private final Class<?> onPress;
        private final Constructor<?> legacyButton;
        private final Method buttonBuilder;
        private final Method bounds;
        private final Method build;
        private final Method setMessage;
        private final Field active;
        private final Constructor<?> label;
        private final Constructor<?> editBox;
        private final Method maxLength;
        private final Method editValue;
        private final Method editListener;

        Bindings(MappingResolver mappings, boolean legacy) throws ReflectiveOperationException {
            this.mappings = mappings;
            Class<?> screens = legacy ? null : Class.forName(SCREEN_API + "Screens");
            named = !legacy && Arrays.stream(Class.forName(SCREEN_API + "ScreenEvents$AfterInit").getMethods())
                    .filter(method -> method.getName().equals("afterInit"))
                    .anyMatch(method -> method.getParameterTypes()[0].getName().equals("net.minecraft.client.Minecraft"));
            Class<?> screen = type("class_437", "net.minecraft.client.gui.screens.Screen");
            Class<?> text = type("class_2561", "net.minecraft.network.chat.Component");
            Class<?> font = type("class_327", "net.minecraft.client.gui.Font");
            Class<?> client = type("class_310", "net.minecraft.client.Minecraft");
            Class<?> widget = type("class_339", "net.minecraft.client.gui.components.AbstractWidget");
            Class<?> button = type("class_4185", "net.minecraft.client.gui.components.Button");
            Class<?> edit = type("class_342", "net.minecraft.client.gui.components.EditBox");
            onPress = type("class_4185$class_4241", "net.minecraft.client.gui.components.Button$OnPress");
            Class<?> caption = legacy ? String.class : text;
            if (legacy) {
                Class<?> host = Class.forName(NativeConfigScreen.class.getPackage().getName() + ".LegacyConfigHost");
                legacyHost = host.getConstructor(text, Consumer.class, Runnable.class);
                width = screen.getField("width");
                height = screen.getField("height");
                installLegacyWidgets = host.getMethod("replaceWidgets", List.class);
                getFont = host.getMethod("getNativeFont");
                flattenText = text.getMethod("getString");
                booleanConsumer = null;
                confirm = null;
                getWidgets = null;
            } else {
                Class<?> confirmType = type("class_410", "net.minecraft.client.gui.screens.ConfirmScreen");
                booleanConsumer = Class.forName("it.unimi.dsi.fastutil.booleans.BooleanConsumer");
                confirm = confirmType.getConstructor(booleanConsumer, text, text, text, text);
                getWidgets = either(screens, "getWidgets", "getButtons", screen);
                getFont = either(screens, "getFont", "getTextRenderer", screen);
                legacyHost = null;
                width = height = null;
                installLegacyWidgets = null;
                flattenText = null;
            }
            getClient = method(client, "class_310", "method_1551", "()Lnet/minecraft/class_310;", "getInstance");
            Method clientSetScreen = optionalMethod(client, "class_310", "method_1507",
                    "(Lnet/minecraft/class_437;)V", "setScreen", screen);
            // Minecraft 26.3 moved screen ownership from Minecraft to Gui.
            gui = named && clientSetScreen == null ? client.getField("gui") : null;
            setScreen = gui == null
                    ? method(client, "class_310", "method_1507", "(Lnet/minecraft/class_437;)V", "setScreen", screen)
                    : gui.getType().getMethod("setScreen", screen);

            translation = optionalMethod(text, "class_2561", "method_43469",
                    "(Ljava/lang/String;[Ljava/lang/Object;)Lnet/minecraft/class_5250;", "translatable", String.class, Object[].class);
            legacyTranslation = translation == null
                    ? type("class_2588", "").getConstructor(String.class, Object[].class) : null;
            literal = optionalMethod(text, "class_2561", "method_43470",
                    "(Ljava/lang/String;)Lnet/minecraft/class_5250;", "literal", String.class);
            buttonBuilder = legacy ? null : optionalMethod(button, "class_4185", "method_46430",
                    "(Lnet/minecraft/class_2561;Lnet/minecraft/class_4185$class_4241;)Lnet/minecraft/class_4185$class_7840;",
                    "builder", text, onPress);
            if (buttonBuilder == null) {
                legacyButton = button.getConstructor(int.class, int.class, int.class, int.class, caption, onPress);
                bounds = build = null;
            } else {
                legacyButton = null;
                Class<?> builder = buttonBuilder.getReturnType();
                bounds = method(builder, "class_4185$class_7840", "method_46434",
                        "(IIII)Lnet/minecraft/class_4185$class_7840;", "bounds",
                        int.class, int.class, int.class, int.class);
                build = method(builder, "class_4185$class_7840", "method_46431", "()Lnet/minecraft/class_4185;", "build");
            }
            setMessage = legacy ? widget.getMethod("setMessage", String.class)
                    : method(widget, "class_339", "method_25355", "(Lnet/minecraft/class_2561;)V", "setMessage", text);
            active = widget.getField(named || legacy ? "active"
                    : mappings.mapFieldName("intermediary", "net.minecraft.class_339", "field_22763", "Z"));
            Constructor<?> stringWidget;
            try {
                stringWidget = type("class_7842", "net.minecraft.client.gui.components.StringWidget")
                        .getConstructor(int.class, int.class, int.class, int.class, text, font);
            } catch (ClassNotFoundException | NoSuchMethodException e) {
                stringWidget = null;
            }
            label = stringWidget;
            editBox = edit.getConstructor(font, int.class, int.class, int.class, int.class, caption);
            maxLength = method(edit, "class_342", "method_1880", "(I)V", "setMaxLength", int.class);
            editValue = method(edit, "class_342", "method_1852", "(Ljava/lang/String;)V", "setValue", String.class);
            editListener = method(edit, "class_342", "method_1863", "(Ljava/util/function/Consumer;)V", "setResponder", Consumer.class);
        }

        Object font(Object screen) throws ReflectiveOperationException {
            return legacyHost == null ? getFont.invoke(null, screen) : getFont.invoke(screen);
        }

        @SuppressWarnings("unchecked")
        void replaceWidgets(Object screen, List<Object> widgets) throws ReflectiveOperationException {
            if (legacyHost != null) {
                installLegacyWidgets.invoke(screen, widgets);
                return;
            }
            List<Object> nativeWidgets = (List<Object>) getWidgets.invoke(null, screen);
            nativeWidgets.clear();
            nativeWidgets.addAll(widgets);
        }

        private Object caption(Object component) throws ReflectiveOperationException {
            return flattenText == null ? component : flattenText.invoke(component);
        }

        Object text(String key, Object... args) throws ReflectiveOperationException {
            if (key.isEmpty() && literal != null) {
                return literal.invoke(null, "");
            }
            return translation == null ? legacyTranslation.newInstance(key, args) : translation.invoke(null, key, args);
        }

        Object button(Object caption, int x, int y, int width, Consumer<Object> callback)
                throws ReflectiveOperationException {
            Object listener = ModMenuAdapter.proxy(onPress, (instance, method, args) -> {
                callback.accept(args[0]);
                return null;
            });
            if (legacyButton != null) {
                return legacyButton.newInstance(x, y, width, 20, caption(caption), listener);
            }
            Object builder = buttonBuilder.invoke(null, caption, listener);
            return build.invoke(bounds.invoke(builder, x, y, width, 20));
        }

        Object label(Object font, Object caption, int x, int y, int width) throws ReflectiveOperationException {
            if (label != null) {
                return label.newInstance(x, y, width, 20, caption, font);
            }
            Object widget = button(caption, x, y, width, ignored -> {});
            active.setBoolean(widget, false);
            return widget;
        }

        Object input(Object font, Object label, String value, Consumer<String> listener, int limit, int x, int y, int width)
                throws ReflectiveOperationException {
            Object widget = editBox.newInstance(font, x, y, width, 20, caption(label));
            maxLength.invoke(widget, Math.max(limit, value.length()));
            editValue.invoke(widget, value);
            editListener.invoke(widget, listener);
            return widget;
        }

        Object toggle(String key, int x, int y, int width, Supplier<Boolean> value, Runnable change)
                throws ReflectiveOperationException {
            return cycle(x, y, width,
                    () -> text(KEY + "value", text(KEY + key), text(value.get() ? "options.on" : "options.off")), change);
        }

        Object cycle(int x, int y, int width, Caption caption, Runnable change) throws ReflectiveOperationException {
            return button(caption.get(), x, y, width, widget -> {
                change.run();
                try {
                    setMessage.invoke(widget, caption(caption.get()));
                } catch (ReflectiveOperationException e) {
                    Log.warning("Could not refresh settings button: %s", e);
                }
            });
        }

        void show(Object screen) throws ReflectiveOperationException {
            Object client = getClient.invoke(null);
            setScreen.invoke(gui == null ? client : gui.get(client), screen);
        }

        private Class<?> type(String intermediary, String mojang) throws ClassNotFoundException {
            return Class.forName(named ? mojang : mappings.mapClassName("intermediary", "net.minecraft." + intermediary));
        }

        private Method method(Class<?> owner, String intermediary, String id, String descriptor,
                              String mojang, Class<?>... parameters) throws NoSuchMethodException {
            return owner.getMethod(named ? mojang : mappings.mapMethodName(
                    "intermediary", "net.minecraft." + intermediary, id, descriptor), parameters);
        }

        private Method optionalMethod(Class<?> owner, String intermediary, String id, String descriptor,
                                      String mojang, Class<?>... parameters) {
            try {
                return method(owner, intermediary, id, descriptor, mojang, parameters);
            } catch (NoSuchMethodException e) {
                return null;
            }
        }

        private static Method either(Class<?> owner, String current, String earlier, Class<?> parameter)
                throws NoSuchMethodException {
            try {
                return owner.getMethod(current, parameter);
            } catch (NoSuchMethodException e) {
                return owner.getMethod(earlier, parameter);
            }
        }
    }
}

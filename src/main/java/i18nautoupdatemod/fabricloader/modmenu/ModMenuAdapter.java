package i18nautoupdatemod.fabricloader.modmenu;

import i18nautoupdatemod.I18nAutoUpdateMod;
import i18nautoupdatemod.util.Log;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.LanguageAdapter;
import net.fabricmc.loader.api.LanguageAdapterException;
import net.fabricmc.loader.api.ModContainer;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/** Bridges Mod Menu's original, transitional, and current entrypoint types. */
public final class ModMenuAdapter implements LanguageAdapter {
    private static final String API = "com.terraformersmc.modmenu.api.ModMenuApi";
    private static final String OLD_API = "io.github.prospector.modmenu.api.ModMenuApi";
    private static boolean checked;
    private static NativeConfigScreen screens;

    @Override
    public <T> T create(ModContainer mod, String value, Class<T> type) throws LanguageAdapterException {
        Class<?> api = type;
        if ("com.terraformersmc.modmenu.util.ModMenuApiMarker".equals(type.getName())) {
            try {
                api = Class.forName(API, false, type.getClassLoader());
            } catch (ClassNotFoundException e) {
                throw new LanguageAdapterException(e);
            }
        }
        if (!API.equals(api.getName()) && !OLD_API.equals(api.getName())) {
            throw new LanguageAdapterException("Unexpected Mod Menu API: " + type.getName());
        }
        return type.cast(proxy(api, (instance, method, args) -> {
            switch (method.getName()) {
                case "getModId":
                    return I18nAutoUpdateMod.MOD_ID;
                case "getModConfigScreenFactory":
                    return getScreens() == null ? null : proxy(method.getReturnType(),
                            (factory, create, inputs) -> open(inputs[0]));
                case "getConfigScreenFactory":
                    return (Function<Object, Object>) ModMenuAdapter::open;
                case "getConfigScreen":
                    return getScreens() == null ? Optional.empty()
                            : Optional.of((Supplier<Object>) () -> open(args[0]));
                default:
                    return java.util.Map.class.equals(method.getReturnType()) ? Collections.emptyMap() : null;
            }
        }));
    }

    private static Object open(Object parent) {
        NativeConfigScreen ui = getScreens();
        return ui == null ? null : ui.open(parent, FabricLoader.getInstance().getGameDir());
    }

    private static synchronized NativeConfigScreen getScreens() {
        if (!checked) {
            checked = true;
            try {
                FabricLoader loader = FabricLoader.getInstance();
                boolean legacyHost = loader.getModContainer("minecraft").map(mod -> mod.getMetadata()
                        .getVersion().getFriendlyString().matches("1\\.(14|15)([.\\-+].*)?")).orElse(false);
                screens = new NativeConfigScreen(loader.getMappingResolver(), legacyHost);
            } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
                Log.debug("Mod Menu configuration screen is unavailable: %s", e);
            }
        }
        return screens;
    }

    static Object proxy(Class<?> type, InvocationHandler callback) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (instance, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                return objectMethod(instance, method, args);
            }
            return callback.invoke(instance, method, args);
        });
    }

    private static Object objectMethod(Object instance, Method method, Object[] args) {
        switch (method.getName()) {
            case "equals":
                return instance == args[0];
            case "hashCode":
                return System.identityHashCode(instance);
            default:
                return instance.getClass().getInterfaces()[0].getSimpleName() + " for " + I18nAutoUpdateMod.MOD_ID;
        }
    }
}

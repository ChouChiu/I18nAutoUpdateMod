package i18nautoupdatemod.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import i18nautoupdatemod.entity.GameMetaData;
import i18nautoupdatemod.util.FileUtil;
import i18nautoupdatemod.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class ResourcePackConverter {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    /**
     * Last resource pack format without min_format and max_format (1.21.8 and older).
     */
    private static final int LAST_LEGACY_FORMAT = 64;

    private final List<Path> sourcePaths;
    private final Path resourcePackFile;
    private final boolean generateMetadata;

    public ResourcePackConverter(List<ResourcePack> resourcePacks, Path resourcePackFile) {
        this(resourcePacks.stream()
                .map(ResourcePack::getCacheFile)
                .collect(Collectors.toList()), resourcePackFile, false);
    }

    static ResourcePackConverter forTranslations(List<Path> sources, Path resourcePackFile) {
        return new ResourcePackConverter(new ArrayList<>(sources), resourcePackFile, true);
    }

    private ResourcePackConverter(List<Path> sourcePaths, Path resourcePackFile, boolean generateMetadata) {
        this.sourcePaths = sourcePaths;
        this.resourcePackFile = resourcePackFile;
        this.generateMetadata = generateMetadata;
    }

    public void convert(GameMetaData metaData, String description, Set<String> modDomains)
            throws IOException {
        FileUtil.writeAtomically(resourcePackFile, temporary -> {
            Set<String> written = new HashSet<>();
            long remaining = PackArchive.MAX_EXPANDED_BYTES;
            try (ZipOutputStream output = new ZipOutputStream(
                    Files.newOutputStream(temporary), StandardCharsets.UTF_8)) {
                if (generateMetadata) {
                    written.add(PackArchive.METADATA);
                    output.putNextEntry(new ZipEntry(PackArchive.METADATA));
                    output.write(convertPackMeta(new JsonObject(), metaData, description));
                    output.closeEntry();
                }
                for (Path sourcePath : sourcePaths) {
                    Log.debug("Converting: %s", sourcePath);
                    try (PackArchive archive = PackArchive.open(sourcePath)) {
                        for (Enumeration<? extends ZipEntry> entries = archive.entries(); entries.hasMoreElements(); ) {
                            ZipEntry entry = entries.nextElement();
                            String name = entry.getName();
                            if (!shouldInclude(name, modDomains) || !written.add(name)) {
                                continue;
                            }

                            output.putNextEntry(new ZipEntry(name));
                            if (PackArchive.METADATA.equals(name)) {
                                output.write(convertPackMeta(archive.metadata(), metaData, description));
                            } else if (!entry.isDirectory()) {
                                remaining -= archive.copyEntry(entry, output, remaining);
                            }
                            output.closeEntry();
                        }
                    }
                }
            }
        });
        Log.info("Converted %d archives into resource pack: %s", sourcePaths.size(), resourcePackFile);
    }

    private static boolean shouldInclude(String name, Set<String> modDomains) {
        String[] parts = name.split("/", 4);
        if (parts.length < 2 || parts[1].isEmpty() || !"assets".equals(parts[0])) {
            return true;
        }
        // Keep Minecraft baseline fixes such as fonts, excluding its language files by default.
        return modDomains.contains(parts[1])
                || ("minecraft".equals(parts[1]) && (parts.length < 3 || !"lang".equals(parts[2])));
    }

    static byte[] convertPackMeta(InputStream input, GameMetaData metaData, String description) throws IOException {
        return convertPackMeta(PackArchive.readMetadata(input), metaData, description);
    }

    private static byte[] convertPackMeta(JsonObject root, GameMetaData metaData, String description) {
        JsonObject pack;
        if (root.has("pack") && root.get("pack").isJsonObject()) {
            pack = root.getAsJsonObject("pack");
        } else {
            pack = new JsonObject();
            root.add("pack", pack);
        }

        pack.addProperty("description", description);
        pack.remove("supported_formats");
        if (metaData.useNewFormat()) {
            pack.remove("pack_format");
            pack.addProperty("min_format", metaData.minFormat);
            pack.addProperty("max_format", metaData.maxFormat);
            convertOverlays(root);
        } else {
            pack.addProperty("pack_format", metaData.packFormat);
            pack.remove("min_format");
            pack.remove("max_format");
        }
        return toAsciiJson(GSON.toJson(root));
    }

    /**
     * Since 1.21.9 every overlay entry has to declare min_format and max_format, and
     * the legacy formats field is only allowed while at least one overlay still covers
     * a format up to {@link #LAST_LEGACY_FORMAT}. A pack whose overlays break that rule
     * is rejected as a whole, so entries inherited from the source packs are rewritten.
     *
     * @see <a href="https://minecraft.wiki/w/Pack.mcmeta">pack.mcmeta</a>
     */
    private static void convertOverlays(JsonObject root) {
        if (!root.has("overlays") || !root.get("overlays").isJsonObject()) {
            return;
        }
        JsonObject overlays = root.getAsJsonObject("overlays");
        if (!overlays.has("entries") || !overlays.get("entries").isJsonArray()) {
            return;
        }
        JsonArray entries = overlays.getAsJsonArray("entries");

        boolean needsLegacyFormats = false;
        for (JsonElement element : entries) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject entry = element.getAsJsonObject();
            int[] legacy = readLegacyFormats(entry.get("formats"));
            Integer min = readMajor(entry.get("min_format"));
            Integer max = readMajor(entry.get("max_format"));
            if (legacy != null) {
                if (min == null) {
                    min = legacy[0];
                    entry.addProperty("min_format", min);
                }
                if (max == null) {
                    max = legacy[1];
                    entry.addProperty("max_format", max);
                }
            }
            Integer effectiveMin = min == null || legacy == null ? min : Math.min(min, legacy[0]);
            if (effectiveMin != null && effectiveMin <= LAST_LEGACY_FORMAT) {
                needsLegacyFormats = true;
            }
        }

        for (JsonElement element : entries) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject entry = element.getAsJsonObject();
            Integer min = readMajor(entry.get("min_format"));
            Integer max = readMajor(entry.get("max_format"));
            if (min == null || max == null) {
                continue;
            }
            if (!needsLegacyFormats) {
                entry.remove("formats");
                continue;
            }
            int[] legacy = readLegacyFormats(entry.get("formats"));
            if (legacy == null || legacy[0] != min || legacy[1] != max) {
                JsonArray formats = new JsonArray();
                formats.add(min);
                formats.add(max);
                entry.add("formats", formats);
            }
        }
    }

    /**
     * Reads the major version of a min_format or max_format value, which is either a
     * single integer or a list whose first element is the major version.
     */
    private static Integer readMajor(JsonElement element) {
        Integer single = readNonNegativeInt(element);
        if (single != null) {
            return single;
        }
        if (element == null || !element.isJsonArray() || element.getAsJsonArray().size() == 0) {
            return null;
        }
        return readNonNegativeInt(element.getAsJsonArray().get(0));
    }

    /**
     * Reads a legacy formats range: a single integer, two integers, or an object with
     * min_inclusive and max_inclusive.
     */
    private static int[] readLegacyFormats(JsonElement element) {
        Integer single = readNonNegativeInt(element);
        if (single != null) {
            return new int[]{single, single};
        }
        if (element == null) {
            return null;
        }
        if (element.isJsonArray()) {
            JsonArray array = element.getAsJsonArray();
            if (array.size() != 2) {
                return null;
            }
            Integer min = readNonNegativeInt(array.get(0));
            Integer max = readNonNegativeInt(array.get(1));
            return min == null || max == null ? null : new int[]{min, max};
        }
        if (element.isJsonObject()) {
            JsonObject object = element.getAsJsonObject();
            Integer min = readNonNegativeInt(object.get("min_inclusive"));
            Integer max = readNonNegativeInt(object.get("max_inclusive"));
            return min == null || max == null ? null : new int[]{min, max};
        }
        return null;
    }

    private static Integer readNonNegativeInt(JsonElement element) {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            return null;
        }
        try {
            BigDecimal value = element.getAsBigDecimal();
            if (value.signum() < 0 || value.stripTrailingZeros().scale() > 0
                    || value.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) {
                return null;
            }
            return value.intValue();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Older clients read pack.mcmeta with the platform charset, so non-ASCII
     * characters are written as JSON unicode escapes.
     */
    static byte[] toAsciiJson(String json) {
        StringBuilder builder = new StringBuilder(json.length());
        for (int i = 0; i < json.length(); i++) {
            char character = json.charAt(i);
            if (character <= 0x7F) {
                builder.append(character);
            } else {
                builder.append(String.format("\\u%04x", (int) character));
            }
        }
        return builder.toString().getBytes(StandardCharsets.US_ASCII);
    }
}

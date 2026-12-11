package i18nautoupdatemod.util;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

public final class ModUtil {
    private static final int MAX_NESTED_DEPTH = 4;
    private static final long MAX_NESTED_EXPANDED_BYTES = 128L * 1024 * 1024;
    private static final long MAX_MOD_METADATA_BYTES = 1024 * 1024;

    private ModUtil() {
    }

    public static Set<String> getModDomainsFromModsFolder(Path minecraftPath) {
        Set<String> domains = new HashSet<>();
        Path mods = minecraftPath.resolve("mods");
        if (!Files.isDirectory(mods)) {
            return domains;
        }
        try (DirectoryStream<Path> jars = Files.newDirectoryStream(mods, "*.jar")) {
            for (Path jar : jars) {
                if (Files.isRegularFile(jar)) {
                    scanJar(jar, domains);
                }
            }
        } catch (IOException | DirectoryIteratorException e) {
            Log.warning("Failed to list mods in %s: %s", mods, e);
        }
        return domains;
    }

    /** Looks up manifest discriminators in installed JARs only when a namespace needs one. */
    public static String findTranslationIdentity(Path minecraftPath, String domain, String rule) {
        Path mods = minecraftPath.resolve("mods");
        if (!Files.isDirectory(mods)) {
            return null;
        }
        try (DirectoryStream<Path> jars = Files.newDirectoryStream(mods, "*.jar")) {
            for (Path jar : jars) {
                if (!Files.isRegularFile(jar)) {
                    continue;
                }
                try (ZipFile zip = new ZipFile(jar.toFile())) {
                    String identity = findIdentity(zip, domain, rule);
                    if (identity != null && !identity.isEmpty()) {
                        return identity;
                    }
                } catch (IOException | JsonParseException e) {
                    Log.debug("Cannot read translation discriminator from %s: %s", jar, e);
                }
            }
        } catch (IOException | DirectoryIteratorException e) {
            Log.debug("Cannot look up translation discriminator for %s: %s", domain, e);
        }
        return null;
    }

    private static String findIdentity(ZipFile zip, String domain, String rule) throws IOException {
        if ("displayName".equals(rule) || "author".equals(rule)) {
            for (String path : new String[]{"fabric.mod.json", "mcmod.info"}) {
                ZipEntry metadata = zip.getEntry(path);
                if (metadata == null) {
                    continue;
                }
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (InputStream input = zip.getInputStream(metadata)) {
                    StreamUtil.copyLimited(input, bytes, MAX_MOD_METADATA_BYTES);
                }
                JsonElement root = JsonParser.parseString(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
                if (root.isJsonObject() && root.getAsJsonObject().has("modList")) {
                    root = root.getAsJsonObject().get("modList");
                }
                if (root.isJsonArray()) {
                    for (JsonElement mod : root.getAsJsonArray()) {
                        String identity = identityFromMetadata(mod, domain, rule);
                        if (identity != null) {
                            return identity;
                        }
                    }
                } else {
                    String identity = identityFromMetadata(root, domain, rule);
                    if (identity != null) {
                        return identity;
                    }
                }
            }
            return null;
        }

        // An archive path may identify the mod by a file digest; never extract it.
        ZipEntry file = zip.getEntry(rule);
        if (file != null && !file.isDirectory() && zip.stream()
                .anyMatch(entry -> entry.getName().startsWith("assets/" + domain + "/"))) {
            try (InputStream input = zip.getInputStream(file)) {
                return DigestUtil.md5Hex(input, MAX_NESTED_EXPANDED_BYTES).toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    private static String identityFromMetadata(JsonElement metadata, String domain, String rule) {
        if (!metadata.isJsonObject()) {
            return null;
        }
        JsonObject mod = metadata.getAsJsonObject();
        if (!domain.equals(firstString(mod, "id", "modid"))) {
            return null;
        }
        if ("displayName".equals(rule)) {
            return firstString(mod, "displayName", "name");
        }
        JsonElement authors = mod.has("authors") ? mod.get("authors") : mod.get("authorList");
        if (authors == null || !authors.isJsonArray()) {
            return stringValue(authors);
        }
        String first = null;
        for (JsonElement author : authors.getAsJsonArray()) {
            String name = author.isJsonObject() ? stringValue(author.getAsJsonObject().get("name")) : stringValue(author);
            if (name != null && (first == null || name.compareTo(first) < 0)) {
                first = name;
            }
        }
        return first;
    }

    private static String firstString(JsonObject object, String first, String second) {
        String value = stringValue(object.get(first));
        return value == null ? stringValue(object.get(second)) : value;
    }

    private static String stringValue(JsonElement value) {
        if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            String text = value.getAsString();
            return text.trim().isEmpty() ? null : text;
        }
        return null;
    }

    private static void scanJar(Path jar, Set<String> domains) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ScanBudget budget = new ScanBudget();
            for (Enumeration<? extends ZipEntry> entries = zip.entries(); entries.hasMoreElements(); ) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                addDomain(name, domains);
                if (isNestedJar(entry)) {
                    try (InputStream input = zip.getInputStream(entry)) {
                        scanNested(input, domains, 1, budget);
                    } catch (IOException e) {
                        Log.warning("Failed to scan %s in %s: %s", name, jar, e);
                    }
                }
            }
        } catch (IOException e) {
            Log.warning("Failed to read mod JAR %s: %s", jar, e);
        }
    }

    private static void scanNested(InputStream input, Set<String> domains, int depth, ScanBudget budget)
            throws IOException {
        // Closing a nested reader must not close its enclosing ZIP reader.
        try (ZipInputStream zip = new ZipInputStream(new FilterInputStream(input) {
            @Override
            public int read() throws IOException {
                int value = super.read();
                if (value != -1) {
                    budget.consume(1);
                }
                return value;
            }

            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                int read = super.read(bytes, offset, length);
                if (read > 0) {
                    budget.consume(read);
                }
                return read;
            }

            @Override
            public void close() {
            }
        })) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                addDomain(entry.getName(), domains);
                if (depth < MAX_NESTED_DEPTH && isNestedJar(entry)) {
                    scanNested(zip, domains, depth + 1, budget);
                }
                for (int read; (read = zip.read(budget.buffer)) != -1; ) {
                    budget.consume(read);
                }
            }
        }
    }

    private static boolean isNestedJar(ZipEntry entry) {
        return !entry.isDirectory() && entry.getName().endsWith(".jar");
    }

    private static void addDomain(String name, Set<String> domains) {
        if (name.startsWith("assets/")) {
            int end = name.indexOf('/', "assets/".length());
            if (end > "assets/".length()) {
                domains.add(name.substring("assets/".length(), end));
            }
        }
    }

    private static final class ScanBudget {
        final byte[] buffer = new byte[8192];
        long remaining = MAX_NESTED_EXPANDED_BYTES;

        void consume(int bytes) throws IOException {
            remaining -= bytes;
            if (remaining < 0) {
                throw new IOException("Nested JAR contents exceed scan limit");
            }
        }
    }
}

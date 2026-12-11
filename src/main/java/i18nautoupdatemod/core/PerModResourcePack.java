package i18nautoupdatemod.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import i18nautoupdatemod.entity.GameMetaData;
import i18nautoupdatemod.util.AssetUtil;
import i18nautoupdatemod.util.DigestUtil;
import i18nautoupdatemod.util.FileUtil;
import i18nautoupdatemod.util.Log;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

public final class PerModResourcePack {
    private static final String BASELINE = "minecraft";
    private static final int PARALLELISM = 6;
    private static final long MAX_SHARD_DOWNLOAD = 16L * 1024 * 1024;
    private static final Pattern NAMESPACE = Pattern.compile("[a-z0-9_][a-z0-9_.-]{0,127}");

    private final Path cacheRoot;
    private final long ttl;
    private final List<String> roots;

    public PerModResourcePack(Path cacheRoot, ModConfig config) {
        this(cacheRoot, config.cacheTtlMillis(), AssetUtil.resolvePerModRoots(config));
    }

    PerModResourcePack(Path cacheRoot, long ttl, List<String> roots) {
        this.cacheRoot = cacheRoot;
        this.ttl = ttl;
        this.roots = roots;
    }

    public void update(List<String> versions, Set<String> localDomains, GameMetaData metadata,
                       String description, Path output,
                       BiFunction<String, String, String> identify) throws IOException {
        Set<String> domains = new HashSet<>(localDomains);
        domains.remove(BASELINE);
        domains.removeIf(domain -> !NAMESPACE.matcher(domain).matches());

        List<Callable<Path>> requests = new ArrayList<>();
        for (String version : versions) {
            Manifest manifest = loadManifest(version);
            requests.add(() -> updateShard(version, BASELINE, BASELINE));
            for (String domain : domains) {
                if (manifest.excluded.contains(domain)) {
                    continue;
                }
                String rule = manifest.rules.get(domain);
                String identity = rule == null ? null : identify.apply(domain, rule);
                if (identity != null && (identity.length() > 256 || identity.indexOf('/') >= 0
                        || identity.indexOf('\\') >= 0 || identity.chars().anyMatch(Character::isISOControl))) {
                    identity = null;
                }
                if (rule != null && identity == null) {
                    Log.debug("Cannot identify %s using %s; using namespace", domain, rule);
                }
                String assetName = identity == null ? domain : domain + "-CFPA-" + identity;
                if (!manifest.excluded.contains(assetName)) {
                    requests.add(() -> updateShard(version, domain, assetName));
                }
            }
        }

        List<Path> archives = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(PARALLELISM, task -> {
            Thread worker = new Thread(task, "i18nautoupdatemod-translation");
            worker.setDaemon(true);
            return worker;
        });
        try {
            // Preserve version order so newer versions win on duplicate entries.
            for (Future<Path> completed : pool.invokeAll(requests)) {
                Path archive = completed.get();
                if (archive != null) {
                    archives.add(archive);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while updating translations");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            throw cause instanceof IOException ? (IOException) cause : new IOException("Translation update failed", cause);
        } finally {
            pool.shutdownNow();
        }

        ResourcePackConverter.forTranslations(archives, output).convert(metadata, description, domains);
    }

    private Manifest loadManifest(String version) throws IOException {
        Path cached = cacheRoot.resolve(version).resolve("manifest.json");
        Manifest previous = null;
        if (Files.isRegularFile(cached) && Files.size(cached) <= 64 * 1024) {
            try {
                previous = parseManifest(new String(Files.readAllBytes(cached), StandardCharsets.UTF_8));
                if (isFresh(cached)) {
                    return previous;
                }
            } catch (IOException e) {
                Log.warning("Invalid cached translation manifest: %s", cached);
            }
        }
        IOException lastFailure = null;
        for (String root : roots) {
            try {
                String manifest = AssetUtil.getString(root + version + "/Manifest.json", 5_000, 5_000);
                Manifest parsed = parseManifest(manifest);
                FileUtil.writeAtomically(cached,
                        temporary -> Files.write(temporary, manifest.getBytes(StandardCharsets.UTF_8)));
                return parsed;
            } catch (IOException e) {
                lastFailure = e;
            }
        }
        if (previous != null) {
            Log.warning("Using cached translation manifest for %s: %s", version, lastFailure);
            return previous;
        }
        throw new IOException("No translation manifest available for " + version, lastFailure);
    }

    private static Manifest parseManifest(String json) throws IOException {
        try {
            JsonObject manifest = JsonParser.parseString(json).getAsJsonObject();
            JsonArray blacklist = manifest.getAsJsonArray("blackList");
            JsonObject rules = manifest.getAsJsonObject("rules");
            if (blacklist == null || rules == null) {
                throw new IOException("Translation manifest is incomplete");
            }
            Set<String> result = new HashSet<>();
            for (JsonElement item : blacklist) {
                if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                    throw new IOException("Invalid translation blacklist entry");
                }
                result.add(item.getAsString());
            }
            Map<String, String> identifiers = new HashMap<>();
            for (Map.Entry<String, JsonElement> rule : rules.entrySet()) {
                JsonElement value = rule.getValue();
                if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                    throw new IOException("Invalid translation identification rule");
                }
                identifiers.put(rule.getKey(), value.getAsString());
            }
            return new Manifest(result, identifiers);
        } catch (JsonParseException | IllegalStateException | ClassCastException e) {
            throw new IOException("Invalid translation manifest", e);
        }
    }

    private Path updateShard(String version, String domain, String assetName) throws IOException {
        Path folder = cacheRoot.resolve(version).resolve("assets");
        String cacheName = domain.equals(assetName) ? domain
                : domain + "@" + UUID.nameUUIDFromBytes(assetName.getBytes(StandardCharsets.UTF_8));
        Path cached = folder.resolve("mod-" + cacheName + ".zip");
        Path missing = folder.resolve("mod-" + cacheName + ".missing");
        if (isFresh(missing)) {
            return null;
        }
        String localDigest = cachedDigest(cached);
        if (localDigest != null && isFresh(cached)) {
            return cached;
        }

        IOException lastFailure = null;
        int notFound = 0;
        boolean advertised = false;
        for (String root : roots) {
            String asset = root + version + "/assets/"
                    + URLEncoder.encode(assetName, "UTF-8").replace("+", "%20");
            String checksum;
            try {
                checksum = AssetUtil.readChecksum(asset + ".md5", 5_000);
                advertised = true;
            } catch (FileNotFoundException e) {
                notFound++;
                continue;
            } catch (IOException e) {
                lastFailure = e;
                continue;
            }

            try {
                if (checksum.equalsIgnoreCase(localDigest)) {
                    Files.setLastModifiedTime(cached, FileTime.fromMillis(System.currentTimeMillis()));
                } else {
                    FileUtil.writeAtomically(cached, tempZip -> {
                        Path compressed = Files.createTempFile(folder, ".translation-", ".part");
                        try {
                            AssetUtil.download(asset + ".tar.lzma", compressed, MAX_SHARD_DOWNLOAD);
                            if (!checksum.equalsIgnoreCase(DigestUtil.md5Hex(compressed))) {
                                throw new IOException("Translation checksum mismatch: " + asset);
                            }
                            TranslationArchive.unpack(compressed, tempZip, domain, checksum);
                            PackArchive.validateDownload(tempZip);
                        } finally {
                            Files.deleteIfExists(compressed);
                        }
                    });
                    Log.debug("Updated translation: %s/%s", version, domain);
                }
                Files.deleteIfExists(missing);
                return cached;
            } catch (IOException e) {
                lastFailure = e;
            }
        }

        if (notFound == roots.size() || (notFound > 0 && !advertised && localDigest == null)) {
            FileUtil.writeAtomically(missing, temporary -> Files.write(temporary, new byte[0]));
            Files.deleteIfExists(cached);
            return null;
        }
        if (localDigest != null) {
            Log.warning("Using cached translation for %s/%s: %s", version, domain, lastFailure);
            return cached;
        }
        if (!advertised && Files.isRegularFile(missing)) {
            return null;
        }
        throw new IOException("Could not update translation for " + version + "/" + domain, lastFailure);
    }

    private static String cachedDigest(Path path) {
        if (Files.isRegularFile(path)) {
            try (PackArchive archive = PackArchive.open(path)) {
                JsonElement digest = archive.metadata().get("source_md5");
                if (digest != null && digest.isJsonPrimitive() && digest.getAsString().matches("(?i)[0-9a-f]{32}")) {
                    archive.validateEntries();
                    return digest.getAsString();
                }
            } catch (IOException e) {
                Log.warning("Invalid cached translation %s: %s", path, e);
            }
        }
        return null;
    }

    private static final class Manifest {
        final Set<String> excluded;
        final Map<String, String> rules;

        Manifest(Set<String> excluded, Map<String, String> rules) {
            this.excluded = excluded;
            this.rules = rules;
        }
    }

    private boolean isFresh(Path file) throws IOException {
        if (ttl <= 0 || !Files.isRegularFile(file)) {
            return false;
        }
        long age = System.currentTimeMillis() - Files.getLastModifiedTime(file).toMillis();
        return age >= 0 && age < ttl;
    }
}

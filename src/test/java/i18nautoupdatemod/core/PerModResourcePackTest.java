package i18nautoupdatemod.core;

import com.sun.net.httpserver.HttpServer;
import i18nautoupdatemod.util.DigestUtil;
import i18nautoupdatemod.util.ModUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.LZMAOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class PerModResourcePackTest {
    @TempDir Path temp;

    @Test
    void requestsOnlyLocalNamespacesAndRebuildsFromCacheWhenModsChange() throws Exception {
        Map<String, byte[]> responses = new HashMap<>();
        Set<String> requests = ConcurrentHashMap.newKeySet();
        responses.put("/1.20/Manifest.json", utf8("{\"blackList\":[\"blocked\"],\"rules\":{\"jei\":\"displayName\"}}"));
        responses.put("/1.19/Manifest.json", utf8("{\"blackList\":[],\"rules\":{}}"));
        shard(responses, "/1.20/assets/jei-CFPA-Just Enough Items", "lang/zh_cn.json", "new");
        shard(responses, "/1.19/assets/jei", "lang/zh_cn.json", "old");
        shard(responses, "/1.20/assets/minecraft", "font/default.json", "{}");
        shard(responses, "/1.20/assets/not_installed", "lang/zh_cn.json", "never");
        Path game = temp.resolve("game");
        installMod(game, "jei", "{\"id\":\"jei\",\"name\":\"Just Enough Items\"}");
        installMod(game, "blocked", null);
        installMod(game, "untranslated", null);

        HttpServer server = serve(responses, requests, 404);
        try {
            Path output = game.resolve("resourcepacks/pack.zip");
            PerModResourcePack pack = pack(server, TimeUnit.HOURS.toMillis(24));
            update(pack, game, output);
            try (ZipFile zip = new ZipFile(output.toFile())) {
                assertNotNull(zip.getEntry("pack.mcmeta"));
                ZipEntry translation = zip.getEntry("assets/jei/lang/zh_cn.json");
                assertNotNull(translation);
                assertArrayEquals(utf8("new"), zip.getInputStream(translation).readAllBytes());
                assertNotNull(zip.getEntry("assets/minecraft/font/default.json"));
                assertNull(zip.getEntry("assets/not_installed/lang/zh_cn.json"));
            }
            assertTrue(requests.contains("/1.20/assets/jei-CFPA-Just Enough Items.tar.lzma"));
            assertTrue(requests.contains("/1.20/assets/untranslated.md5"));
            assertFalse(requests.stream().anyMatch(path -> path.contains("not_installed")
                    || path.contains("/1.20/assets/blocked") || path.endsWith(".zip")));

            requests.clear();
            Files.delete(game.resolve("mods/jei.jar"));
            update(pack, game, output);
            assertTrue(requests.isEmpty(), "Fresh positive and negative cache entries avoid network requests");
            try (ZipFile zip = new ZipFile(output.toFile())) {
                assertNull(zip.getEntry("assets/jei/lang/zh_cn.json"));
                assertNotNull(zip.getEntry("assets/minecraft/font/default.json"));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void doesNotReplaceExistingPackWhenASelectedArchiveCannotBeVerified() throws Exception {
        Map<String, byte[]> responses = new HashMap<>();
        responses.put("/1.20/Manifest.json", utf8("{\"blackList\":[],\"rules\":{}}"));
        shard(responses, "/1.20/assets/jei", "lang/zh_cn.json", "original");
        responses.put("/1.20/assets/jei.tar.lzma", utf8("invalid archive"));
        HttpServer server = serve(responses, ConcurrentHashMap.newKeySet(), 404);
        Path output = temp.resolve("pack.zip");
        byte[] existing = utf8("existing");
        Files.write(output, existing);
        try {
            assertThrows(IOException.class, () -> pack(server, 0).update(
                    Collections.singletonList("1.20"), Collections.singleton("jei"),
                    I18nConfig.getPackFormat("1.20.1"), "test", output, (domain, rule) -> null));
            assertArrayEquals(existing, Files.readAllBytes(output));
        } finally {
            server.stop(0);
        }
    }

    private void update(PerModResourcePack pack, Path game, Path output) throws IOException {
        pack.update(Arrays.asList("1.20", "1.19"), ModUtil.getModDomainsFromModsFolder(game),
                I18nConfig.getPackFormat("1.20.1"), "test", output,
                (domain, rule) -> ModUtil.findTranslationIdentity(game, domain, rule));
    }

    private static void installMod(Path game, String domain, String metadata) throws IOException {
        Path mods = Files.createDirectories(game.resolve("mods"));
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(mods.resolve(domain + ".jar")))) {
            zip.putNextEntry(new ZipEntry("assets/" + domain + "/lang/en_us.json"));
            zip.write(utf8("{}"));
            zip.closeEntry();
            if (metadata != null) {
                zip.putNextEntry(new ZipEntry("fabric.mod.json"));
                zip.write(utf8(metadata));
                zip.closeEntry();
            }
        }
    }

    private PerModResourcePack pack(HttpServer server, long ttl) {
        return new PerModResourcePack(temp.resolve("cache"), ttl,
                Collections.singletonList("http://127.0.0.1:" + server.getAddress().getPort() + "/"));
    }

    private static HttpServer serve(Map<String, byte[]> responses, Set<String> requests, int missingStatus)
            throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            requests.add(path);
            byte[] payload = responses.get(path);
            exchange.sendResponseHeaders(payload == null ? missingStatus : 200, payload == null ? -1 : payload.length);
            if (payload != null) {
                exchange.getResponseBody().write(payload);
            }
            exchange.close();
        });
        server.start();
        return server;
    }

    private void shard(Map<String, byte[]> responses, String path, String entry, String text) throws IOException {
        byte[] data = utf8(text);
        byte[] tar = new byte[2048];
        System.arraycopy(utf8(entry), 0, tar, 0, entry.length());
        System.arraycopy(utf8(String.format(Locale.ROOT, "%011o", data.length)), 0, tar, 124, 11);
        Arrays.fill(tar, 148, 156, (byte) ' ');
        tar[156] = '0';
        int checksum = 0;
        for (int i = 0; i < 512; i++) checksum += tar[i] & 255;
        System.arraycopy(utf8(String.format(Locale.ROOT, "%06o", checksum)), 0, tar, 148, 6);
        System.arraycopy(data, 0, tar, 512, data.length);

        ByteArrayOutputStream lzip = new ByteArrayOutputStream();
        lzip.write(new byte[]{'L', 'Z', 'I', 'P', 1, 12});
        LZMA2Options options = new LZMA2Options();
        options.setDictSize(4096);
        try (LZMAOutputStream compressed = new LZMAOutputStream(lzip, options, true)) {
            compressed.write(tar);
        }
        CRC32 crc = new CRC32();
        crc.update(tar);
        lzip.write(ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                .putInt((int) crc.getValue()).putLong(tar.length).putLong(lzip.size() + 20L).array());
        Path fixture = Files.createTempFile(temp, "fixture-", ".lz");
        Files.write(fixture, lzip.toByteArray());
        responses.put(path + ".md5", utf8(DigestUtil.md5Hex(fixture)));
        responses.put(path + ".tar.lzma", lzip.toByteArray());
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}

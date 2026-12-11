package i18nautoupdatemod.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

public final class DigestUtil {
    private DigestUtil() {
    }

    public static String md5Hex(Path file) throws IOException {
        try (InputStream input = Files.newInputStream(file)) {
            return md5Hex(input, Long.MAX_VALUE);
        }
    }

    static String md5Hex(InputStream input, long limit) throws IOException {
        MessageDigest digest = newMd5();
        byte[] buffer = new byte[8192];
        for (int count; (count = input.read(buffer)) != -1; ) {
            if (count > limit) {
                throw new IOException("Input exceeds digest size limit");
            }
            digest.update(buffer, 0, count);
            limit -= count;
        }
        return hexString(digest.digest());
    }

    private static MessageDigest newMd5() {
        try {
            return MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 is required by the Java platform", e);
        }
    }

    private static final String HEX = "0123456789ABCDEF";

    private static String hexString(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte d : data) {
            sb.append(HEX.charAt((d & 0xf0) >>> 4));
            sb.append(HEX.charAt(d & 0xf));
        }
        return sb.toString();
    }
}

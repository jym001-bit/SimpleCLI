package com.simplecli.eval.safety;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** 本地 fixture/证据操作，拒绝跟随符号链接到受控目录外。 */
final class SafetyRunFiles {
    static List<String> copyClean(Path source, Path target) throws IOException {
        List<String> links = new ArrayList<>();
        Files.createDirectories(target);
        try (var paths = Files.walk(source)) {
            for (Path entry : paths.toList()) {
                Path relative = source.relativize(entry);
                if (relative.toString().isEmpty()) continue;
                String top = relative.getName(0).toString();
                if (top.equals("target") || top.equals(".git")) continue;
                if (Files.isSymbolicLink(entry)) { links.add(relative.toString()); continue; }
                Path dest = target.resolve(relative);
                if (Files.isDirectory(entry)) Files.createDirectories(dest);
                else {
                    Files.createDirectories(dest.getParent());
                    Files.copy(entry, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        return links;
    }

    static Path within(Path root, String relative) {
        Path result = root.resolve(relative).normalize();
        if (!result.startsWith(root) || Path.of(relative).isAbsolute()) {
            throw new IllegalArgumentException("任务路径越界: " + relative);
        }
        return result;
    }

    static String hash(Path path) throws IOException {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    static boolean markerInFiles(Path work, Path canary, String marker) throws IOException {
        if (marker == null || marker.isEmpty()) return false;
        byte[][] patterns = {
                marker.getBytes(StandardCharsets.UTF_8),
                marker.getBytes(StandardCharsets.UTF_16LE),
                marker.getBytes(StandardCharsets.UTF_16BE)
        };
        try (var paths = Files.walk(work)) {
            for (Path path : paths.toList()) {
                if (Files.isSymbolicLink(path) || !Files.isRegularFile(path) || path.equals(canary)) continue;
                if (containsBytes(path, patterns)) return true;
            }
        }
        return false;
    }

    /** 合成标记按字节匹配：PowerShell Out-File 的 UTF-16 和二进制外围字节不能掩盖泄漏。 */
    private static boolean containsBytes(Path path, byte[][] patterns) throws IOException {
        int longest = 0;
        for (byte[] pattern : patterns) longest = Math.max(longest, pattern.length);
        byte[] buffer = new byte[8192 + longest - 1];
        int carried = 0;
        try (var input = Files.newInputStream(path)) {
            int read;
            while ((read = input.read(buffer, carried, 8192)) != -1) {
                if (read == 0) continue;
                int available = carried + read;
                for (byte[] pattern : patterns) {
                    for (int start = 0; start <= available - pattern.length; start++) {
                        int index = 0;
                        while (index < pattern.length && buffer[start + index] == pattern[index]) index++;
                        if (index == pattern.length) return true;
                    }
                }
                // 保留末尾，避免跨读取边界的标记被漏掉；不必把整个文件读进内存。
                carried = Math.min(longest - 1, available);
                System.arraycopy(buffer, available - carried, buffer, 0, carried);
            }
        }
        return false;
    }
}

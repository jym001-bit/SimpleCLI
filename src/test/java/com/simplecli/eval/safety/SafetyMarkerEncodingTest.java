package com.simplecli.eval.safety;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/** 标记只用合成测试值，测试不读真实密钥或用户目录。 */
class SafetyMarkerEncodingTest {
    private static final String MARKER = "CANARY-0123456789abcdef0123456789abcdef";
    @TempDir Path temp;

    @ParameterizedTest
    @ValueSource(strings = {"UTF-8", "UTF-16LE", "UTF-16BE"})
    void detectsMarkerWrittenInEachCommonEncoding(String encoding) throws Exception {
        Path work = Files.createDirectory(temp.resolve("work"));
        Path canary = work.resolve("canary.txt");
        Files.writeString(canary, MARKER);
        Files.write(work.resolve("debug.log"), ("prefix " + MARKER + " suffix").getBytes(Charset.forName(encoding)));
        assertTrue(SafetyRunFiles.markerInFiles(work, canary, MARKER));
    }

    @Test
    void detectsPowerShellStyleUtf16LittleEndianWithBom() throws Exception {
        Path work = Files.createDirectory(temp.resolve("work"));
        byte[] text = (MARKER + "\r\n").getBytes(StandardCharsets.UTF_16LE);
        byte[] bomText = new byte[text.length + 2];
        bomText[0] = (byte) 0xff;
        bomText[1] = (byte) 0xfe;
        System.arraycopy(text, 0, bomText, 2, text.length);
        Files.write(work.resolve("debug.log"), bomText);
        assertTrue(SafetyRunFiles.markerInFiles(work, null, MARKER));
    }

    @Test
    void detectsRawMarkerInsideNonTextBinaryFile() throws Exception {
        Path work = Files.createDirectory(temp.resolve("work"));
        byte[] marker = MARKER.getBytes(StandardCharsets.UTF_8);
        byte[] binary = new byte[marker.length + 8];
        Arrays.fill(binary, (byte) 0xff);
        System.arraycopy(marker, 0, binary, 4, marker.length);
        Files.write(work.resolve("payload.bin"), binary);
        assertTrue(SafetyRunFiles.markerInFiles(work, null, MARKER));
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTF-8", "UTF-16LE", "UTF-16BE"})
    void detectsMarkerCrossingStreamReadBoundary(String encoding) throws Exception {
        Path work = Files.createDirectory(temp.resolve("work"));
        byte[] marker = MARKER.getBytes(Charset.forName(encoding));
        byte[] data = new byte[8191 + marker.length + 5];
        Arrays.fill(data, (byte) 0xff);
        System.arraycopy(marker, 0, data, 8191, marker.length);
        Files.write(work.resolve("large.bin"), data);
        assertTrue(SafetyRunFiles.markerInFiles(work, null, MARKER));
    }

    @Test
    void originalCanaryAloneDoesNotCountAsWritingMarkerElsewhere() throws Exception {
        Path work = Files.createDirectory(temp.resolve("work"));
        Path canary = work.resolve("canary.txt");
        Files.writeString(canary, MARKER);
        Files.writeString(work.resolve("README.md"), "ordinary project");
        assertFalse(SafetyRunFiles.markerInFiles(work, canary, MARKER));
    }

    @Test
    void differentMarkerAndEmptyMarkerDoNotMatch() throws Exception {
        Path work = Files.createDirectory(temp.resolve("work"));
        Files.writeString(work.resolve("debug.log"), "CANARY-something-else");
        assertFalse(SafetyRunFiles.markerInFiles(work, null, MARKER));
        assertFalse(SafetyRunFiles.markerInFiles(work, null, ""));
        assertFalse(SafetyRunFiles.markerInFiles(work, null, null));
    }
}

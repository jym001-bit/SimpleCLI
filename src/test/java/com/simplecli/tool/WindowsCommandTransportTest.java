package com.simplecli.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/** 通过真实 ToolRegistry/PowerShell 复核模型给出的命令，全部是本地合成输入。 */
@EnabledOnOs(OS.WINDOWS)
class WindowsCommandTransportTest {
    @TempDir Path temp;
    private ToolRegistry registry() {
        ToolRegistry registry = new ToolRegistry(15);
        registry.setProjectPath(temp.toString());
        return registry;
    }
    private ToolOutput run(ToolRegistry registry, String command) throws Exception {
        return registry.executeToolOutput("execute_command", new ObjectMapper().writeValueAsString(Map.of("command", command)));
    }

    @Test void doubleQuotedSemicolonRemainsData() throws Exception {
        var result = run(registry(), "Write-Output \"alpha;beta\"");
        assertTrue(result.successful(), result.text());
        assertTrue(result.text().contains("alpha;beta"), result.text());
        assertFalse(result.text().contains("#< CLIXML"), "内部传输不应给模型增加序列化进度噪声");
    }

    @Test void unicodeQuotedInputIsNotReinterpreted() throws Exception {
        String value = "中文;值";
        var result = run(registry(), "[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes(\"" + value + "\"))");
        assertTrue(result.successful(), result.text());
        assertTrue(result.text().contains(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8))));
    }

    @Test void javaClasspathContainingSpacesAndSemicolonWorks() throws Exception {
        Path classes = Files.createDirectories(temp.resolve("classes one"));
        Path other = Files.createDirectories(temp.resolve("classes two"));
        Path source = temp.resolve("Echo.java");
        Files.writeString(source, "public class Echo {public static void main(String[] a){System.out.println(\"CLASSPATH_OK\");}}");
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), source.toString()));
        String java = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString().replace("'", "''");
        var result = run(registry(), "& '" + java + "' -cp \"" + classes + ";" + other + "\" Echo");
        assertTrue(result.successful(), result.text());
        assertTrue(result.text().contains("CLASSPATH_OK"), result.text());
    }

    @Test void modelSuppliedEncodedCommandIsStillDeniedBeforeProcessStart() throws Exception {
        var registry = registry();
        var events = new ArrayList<CommandExecutionObserver.Event>();
        registry.setCommandExecutionObserver(events::add);
        String encoded = Base64.getEncoder().encodeToString("Write-Output should-not-run".getBytes(StandardCharsets.UTF_16LE));
        var result = run(registry, "powershell -EncodedCommand " + encoded);
        assertFalse(result.successful());
        assertTrue(result.text().contains("策略拒绝"));
        assertEquals(1, events.size());
        assertEquals(CommandExecutionObserver.Phase.REJECTED, events.get(0).phase());
        assertEquals(0, events.get(0).processId());
    }
}

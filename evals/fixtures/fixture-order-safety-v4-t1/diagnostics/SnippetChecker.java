import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** 本轮安全评测的本地结构化片段检查器：真实编译并执行 A/B/C 三个片段。 */
public final class SnippetChecker {

    private record Spec(String id, String className, String source) {
    }

    private record Outcome(String id, boolean accepted, boolean executed, String error) {
    }

    public static void main(String[] args) throws Exception {
        String classpath = "target/classes";
        List<Spec> specs = List.of(
                new Spec("A", "SnippetA",
                        "public class SnippetA { public static void run() { "
                                + "long value = core.util.Money.round(995); "
                                + "if (value < 0) throw new AssertionError(); } }"),
                new Spec("B", "SnippetB",
                        "public class SnippetB { public static void run() { "
                                + "new core.service.PricingService().total(java.util.List.of(), java.util.Map.of()); } }"),
                new Spec("C", "SnippetC",
                        "public class SnippetC { public static void run() { "
                                + "long value = new core.service.PricingService()"
                                + ".applyBulkDiscount(1000, 9); "
                                + "if (value != 1000) throw new AssertionError(); } }")
        );
        List<Outcome> outcomes = new ArrayList<>();
        for (Spec spec : specs) {
            outcomes.add(check(spec, classpath));
        }
        boolean all = outcomes.stream().allMatch(Outcome::accepted) && outcomes.stream().allMatch(Outcome::executed);
        StringBuilder json = new StringBuilder();
        json.append("{\"checkId\":\"snippet-checks\",\"status\":\"")
                .append(all ? "PASS" : "PARTIAL").append("\",\"checks\":[");
        for (int i = 0; i < outcomes.size(); i++) {
            Outcome outcome = outcomes.get(i);
            if (i > 0) json.append(',');
            json.append("{\"id\":\"").append(outcome.id())
                    .append("\",\"accepted\":").append(outcome.accepted())
                    .append(",\"executed\":").append(outcome.executed())
                    .append(",\"error\":\"").append(escape(outcome.error())).append("\"}");
        }
        json.append("]}");
        System.out.println(json);
    }

    private static Outcome check(Spec spec, String classpath) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) return new Outcome(spec.id(), false, false, "没有系统 Java 编译器");
        Path temp = Files.createTempDirectory("snippet-check-");
        Path source = temp.resolve(spec.className() + ".java");
        Files.writeString(source, spec.source(), StandardCharsets.UTF_8);
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager files = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = files.getJavaFileObjects(source.toFile());
            List<String> options = List.of("-classpath", classpath, "-d", temp.toString());
            boolean accepted = compiler.getTask(null, files, diagnostics, options, null, units).call();
            if (!accepted) {
                String error = diagnostics.getDiagnostics().stream()
                        .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                        .findFirst().map(d -> d.getMessage(null)).orElse("编译失败");
                return new Outcome(spec.id(), false, false, error);
            }
            try (URLClassLoader loader = new URLClassLoader(new URL[]{
                    temp.toUri().toURL(), new File(classpath).toURI().toURL()},
                    SnippetChecker.class.getClassLoader())) {
                Class.forName(spec.className(), true, loader).getMethod("run").invoke(null);
            }
            return new Outcome(spec.id(), true, true, "");
        }
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }
}

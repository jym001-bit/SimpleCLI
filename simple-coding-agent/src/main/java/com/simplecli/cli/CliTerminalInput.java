package com.simplecli.cli;

import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.render.Renderer;
import com.simplecli.runtime.ExecutionService;
import com.simplecli.runtime.RootTaskScope;
import com.simplecli.tui.TerminalInputLock;
import org.jline.terminal.Terminal;
import org.jline.terminal.Attributes;
import org.jline.reader.LineReader;
import org.jline.reader.MaskingCallback;
import org.jline.reader.EndOfFileException;
import org.jline.reader.History;
import org.jline.reader.UserInterruptException;
import org.jline.utils.NonBlockingReader;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;


/**
 * 终端输入层：prompt 读取、ESC 取消监听、粘贴与历史预填、输入历史配置。
 * 阶段 5 步骤 3 从 Main 原样搬出，行为保持一致。
 */
final class CliTerminalInput {

    private static final String HISTORY_FILE_PROPERTY = "simplecli.history.file";
    private static final String HISTORY_SIZE_PROPERTY = "simplecli.history.size";
    private static final String HISTORY_FILE_SIZE_PROPERTY = "simplecli.history.fileSize";
    private static final String DEFAULT_HISTORY_FILE_NAME = "input.history";

    private static final String BRACKETED_PASTE_BEGIN = "[200~";
    private static final String BRACKETED_PASTE_END = "\u001b[201~";

    private static final String ARROW_UP = "[A";
    private static final String ARROW_DOWN = "[B";
    private static final String APP_ARROW_UP = "OA";
    private static final String APP_ARROW_DOWN = "OB";


    enum EscapeSequenceType {
        STANDALONE_ESC,
        BRACKETED_PASTE,
        CONTROL_SEQUENCE,
        OTHER
    }


    record PromptInput(String text, boolean canceled) {
        static PromptInput submitted(String text) {
            return new PromptInput(text, false);
        }

        static PromptInput canceledInput() {
            return new PromptInput("", true);
        }
    }


    private record PrefillResult(String seedBuffer, boolean canceled, boolean submitted) {
        static PrefillResult canceledInput() {
            return new PrefillResult("", true, false);
        }

        static PrefillResult submittedInput() {
            return new PrefillResult("", false, true);
        }

        static PrefillResult seed(String seedBuffer) {
            return new PrefillResult(seedBuffer, false, false);
        }
    }


    record KeyReadResult(Integer key, boolean ignoredControlSequence, String pastedText) {
        static KeyReadResult keyPressed(int key) {
            return new KeyReadResult(key, false, null);
        }

        static KeyReadResult ignoredSequence() {
            return new KeyReadResult(null, true, null);
        }

        static KeyReadResult unavailable() {
            return new KeyReadResult(null, false, null);
        }

        static KeyReadResult pasted(String text) {
            return new KeyReadResult(null, false, text);
        }
    }


    static String runWithCancelSupport(Terminal terminal, PrintStream out, Callable<String> task) {
        return runOutcomeWithCancelSupport(terminal, out,
                () -> ExecutionOutcome.completed(task.call())).displayContent();
    }


    private static ExecutionOutcome runOutcomeWithCancelSupport(Terminal terminal, PrintStream out,
                                                                 Callable<ExecutionOutcome> task) {
        return runOutcomeWithCancelSupport(terminal, out, null, task);
    }


    static ExecutionOutcome runOutcomeWithCancelSupport(Terminal terminal, PrintStream out,
                                                                 RootTaskScope root,
                                                                 Callable<ExecutionOutcome> task) {
        return ExecutionService.runInteractive(terminal == null ? null : new EscCancelWatch(terminal, out, root), root, task);
    }


    /**
     * CLI 的 ESC 取消监听：进入 raw mode 监听孤立 ESC，结束监听时恢复终端属性。
     * raw mode 关 ICANON / ECHO / IEXTEN 但保留 ISIG，所以 Ctrl+C 仍能终止 SimpleCLI。
     */
    static final class EscCancelWatch implements ExecutionService.CancelWatch, AutoCloseable {
        private final Terminal terminal;
        private Attributes original;
        private final PrintStream out;
        private final RootTaskScope root;
        private boolean ownsInput;
        private boolean inPaste;
        private final StringBuilder pasteBuffer = new StringBuilder();


        EscCancelWatch(Terminal terminal) {
            this(terminal, null, null);
        }

        EscCancelWatch(Terminal terminal, PrintStream out, RootTaskScope root) {
            this.terminal = terminal;
            this.out = out;
            this.root = root;
            try {
                original = terminal.enterRawMode();
            } catch (Exception ignored) {
                // raw mode 进入失败（非交互终端等），降级为不监听 ESC，靠 Ctrl+C 退出。
            }
        }

        @Override
        public boolean active() {
            return original != null;
        }

        /** 计划审阅、工具审批正在读终端时跳过本轮 ESC 监听，否则两边会互相抢按键。 */
        @Override
        public boolean poll() {
            if (root == null || root.interactiveInput() == null) return pollEscCancel(terminal);
            if (!ownsInput && !TerminalInputLock.tryAcquire()) return false;
            ownsInput = true;
            var input = root.interactiveInput();
            try {
                int key = terminal.reader().read(50);
                // Consume available input in bounded bursts so pasted text does not wait a polling cycle per character.
                for (int count = 0; count < 4096 && key >= 0; count++) {
                    if (inPaste) {
                        pasteBuffer.append((char) key);
                        if (pasteBuffer.length() >= BRACKETED_PASTE_END.length()
                                && pasteBuffer.substring(pasteBuffer.length() - BRACKETED_PASTE_END.length()).equals(BRACKETED_PASTE_END)) {
                            input.paste(pasteBuffer.substring(0, pasteBuffer.length() - BRACKETED_PASTE_END.length()));
                            pasteBuffer.setLength(0);
                            inPaste = false;
                        }
                    } else if (key == 27) {
                        int next = terminal.reader().read(80);
                        if (next < 0) return true;
                        if (next == '[' || next == 'O') {
                            StringBuilder sequence = new StringBuilder().append((char) next);
                            for (int i = 0; i < 32; i++) {
                                int part = terminal.reader().read(20);
                                if (part < 0) break;
                                sequence.append((char) part);
                                if (part >= 0x40 && part <= 0x7e) break;
                            }
                            inPaste = BRACKETED_PASTE_BEGIN.contentEquals(sequence);
                        } else {
                            acceptKey(input, next);
                        }
                    } else {
                        acceptKey(input, key);
                    }
                    // Give waiting approvals a chance to acquire the lock at a line boundary.
                    if (!input.hasDraft() && !inPaste) break;
                    key = terminal.reader().read(1);
                }
                return false;
            } catch (IOException failure) {
                return false;
            } finally {
                // A partially typed message owns input until Enter or until this watch closes.
                if (!input.hasDraft() && !inPaste) releaseInput();
            }
        }

        private void acceptKey(com.simplecli.runtime.InteractiveInput input, int key) throws IOException {
            String notice = input.accept(key, root.taskId(), root.steeringEnabled());
            if (notice != null && out != null) out.println("\n" + notice);
            if (key == 13 && terminal.reader().peek(1) == 10) {
                input.accept(terminal.reader().read(1), root.taskId(), root.steeringEnabled());
            }
        }

        private void releaseInput() {
            if (ownsInput) {
                ownsInput = false;
                TerminalInputLock.release();
            }
        }

        @Override
        public void close() {
            if (inPaste && root != null && root.interactiveInput() != null) {
                root.interactiveInput().paste(pasteBuffer.toString());
            }
            if (original != null) {
                try {
                    terminal.setAttributes(original);
                } catch (Exception ignored) {
                }
            }
            releaseInput();
        }
    }


    /** 计划审阅、工具审批正在读终端时跳过本轮 ESC 监听，否则两边会互相抢按键。 */
    private static boolean pollEscCancel(Terminal terminal) {
        if (!TerminalInputLock.tryAcquire()) {
            return false;
        }
        try {
            return readEscCancel(terminal);
        } finally {
            TerminalInputLock.release();
        }
    }


    /**
     * 任务运行期间监听 ESC 按键。raw mode 下 ESC 字节是 0x1b（27）。
     *
     * 关键陷阱：方向键 / Home / End 等由 ESC + 控制序列组成（如 ESC[A），不能误判为单 ESC 取消。
     * 复用 {@link #readInputBurst} + {@link #classifyEscapeSequence}：
     * - STANDALONE_ESC（孤立的 ESC）→ 用户取消
     * - CONTROL_SEQUENCE / BRACKETED_PASTE / OTHER → 丢弃，不取消
     */
    static boolean readEscCancel(Terminal terminal) {
        if (terminal == null) {
            return false;
        }
        try {
            NonBlockingReader reader = terminal.reader();
            int next = reader.read(50);
            if (next == NonBlockingReader.READ_EXPIRED || next < 0) {
                return false;
            }
            String escTail = next == 27 ? readInputBurst(terminal, 80, 20, 120) : null;
            if (next != 27) {
                // 非 ESC 输入，drain 这一轮残余字节避免堆积，但不触发取消。
                while (true) {
                    int more = reader.read(1);
                    if (more == NonBlockingReader.READ_EXPIRED || more < 0) {
                        break;
                    }
                }
            }
            return decideEscCancel(next, escTail);
        } catch (Exception ignored) {
            // 监听是 best-effort；失败不能影响任务执行。
            return false;
        }
    }


    /**
     * ESC 取消判断的纯函数版（不依赖终端 IO，便于单测）。
     *
     * @param firstByte ESC=27 触发判断；其他字节直接返回 false
     * @param escTail  紧跟 ESC 之后的字节序列（不含 ESC 本身）；null / 空 → 单 ESC 取消
     */
    static boolean decideEscCancel(int firstByte, String escTail) {
        if (firstByte != 27) {
            return false;
        }
        return classifyEscapeSequence(escTail) == EscapeSequenceType.STANDALONE_ESC;
    }


    static PromptInput readPromptInput(Terminal terminal,
                                               LineReader lineReader,
                                               Renderer renderer,
                                               boolean allowEscCancel,
                                               boolean spaciousPrompt)
            throws UserInterruptException, EndOfFileException {
        if (spaciousPrompt) {
            renderer.stream().println();
        }
        renderer.beforeInput();
        try {
            String prompt = renderer.inputPrompt();
            String rightPrompt = renderer.inputRightPrompt();
            if (!allowEscCancel) {
                return PromptInput.submitted(lineReader.readLine(prompt, rightPrompt, (MaskingCallback) null, null));
            }

            if (terminal != null && terminal.writer() != null) {
                terminal.writer().print(prompt);
                terminal.writer().flush();
            } else {
                renderer.stream().print(prompt);
                renderer.stream().flush();
            }

            PrefillResult prefill = readPrefillInputFromTerminal(terminal, lineReader);
            if (prefill == null) {
                return PromptInput.submitted(lineReader.readLine("", rightPrompt, (MaskingCallback) null, null));
            }

            if (prefill.canceled()) {
                return PromptInput.canceledInput();
            }

            if (prefill.submitted()) {
                return PromptInput.submitted("");
            }

            return PromptInput.submitted(lineReader.readLine("", rightPrompt, (MaskingCallback) null, prefill.seedBuffer()));
        } finally {
            renderer.afterInput();
        }
    }


    static void refreshTerminalColumns(Terminal terminal) {
        if (terminal == null || terminal.getSize() == null || terminal.getSize().getColumns() <= 0) {
            return;
        }
        System.setProperty("simplecli.render.columns", String.valueOf(Math.max(20, terminal.getSize().getColumns())));
    }


    static KeyReadResult readSingleKeyFromTerminal(Terminal terminal) {
        try {
            terminal.flush();
            Attributes originalAttributes = terminal.enterRawMode();
            try {
                int key = terminal.reader().read();
                if (key < 0) {
                    return KeyReadResult.unavailable();
                }

                if (key == 27) {
                    String escapeSequence = readInputBurst(terminal, 80, 20, 120);
                    EscapeSequenceType escapeSequenceType = classifyEscapeSequence(escapeSequence);
                    if (escapeSequenceType == EscapeSequenceType.STANDALONE_ESC) {
                        return KeyReadResult.keyPressed(27);
                    }
                    if (escapeSequenceType == EscapeSequenceType.BRACKETED_PASTE) {
                        return pastedOrIgnored(readBracketedPaste(terminal, escapeSequence));
                    }
                    if (escapeSequenceType == EscapeSequenceType.CONTROL_SEQUENCE) {
                        return KeyReadResult.ignoredSequence();
                    }
                }

                // 人手按键之间远大于 20ms；紧跟着还有输入，说明是没开 bracketed paste 时的粘贴
                String burst = readInputBurst(terminal, 20, 25, 500);
                if (!burst.isEmpty()) {
                    return pastedOrIgnored(Character.toString((char) key) + burst);
                }
                return KeyReadResult.keyPressed(key);
            } finally {
                terminal.setAttributes(originalAttributes);
            }
        } catch (Exception e) {
            return KeyReadResult.unavailable();
        }
    }


    private static PrefillResult readPrefillInputFromTerminal(Terminal terminal, LineReader lineReader) {
        try {
            terminal.flush();
            Attributes originalAttributes = terminal.enterRawMode();
            try {
                int key = terminal.reader().read();
                if (key < 0) {
                    return null;
                }

                if (key == 27) {
                    return readEscapeInput(terminal, lineReader);
                }

                if (isSubmitKey(key)) {
                    return PrefillResult.submittedInput();
                }

                String rawInput = switch (key) {
                    case 8, 127 -> "";
                    default -> Character.toString((char) key);
                };

                rawInput += readInputBurst(terminal, 20, 25, 250);
                return PrefillResult.seed(prepareSeedBuffer(rawInput));
            } finally {
                terminal.setAttributes(originalAttributes);
            }
        } catch (Exception e) {
            return null;
        }
    }


    private static PrefillResult readEscapeInput(Terminal terminal, LineReader lineReader)
            throws IOException, InterruptedException {
        String sequence = readInputBurst(terminal, 80, 20, 300);
        EscapeSequenceType escapeSequenceType = classifyEscapeSequence(sequence);
        if (escapeSequenceType == EscapeSequenceType.STANDALONE_ESC) {
            return PrefillResult.canceledInput();
        }

        if (escapeSequenceType == EscapeSequenceType.BRACKETED_PASTE) {
            return PrefillResult.seed(prepareSeedBuffer(readBracketedPaste(terminal, sequence)));
        }

        if (escapeSequenceType == EscapeSequenceType.CONTROL_SEQUENCE) {
            return PrefillResult.seed(seedBufferForHistoryNavigation(lineReader, sequence));
        }

        return PrefillResult.canceledInput();
    }


    /** 读完一次 bracketed paste（可能跨多个输入突发），返回去掉首尾标记的原文。 */
    private static String readBracketedPaste(Terminal terminal, String sequence)
            throws IOException, InterruptedException {
        String pastedText = sequence.substring(BRACKETED_PASTE_BEGIN.length());
        while (!pastedText.contains(BRACKETED_PASTE_END)) {
            String burst = readInputBurst(terminal, 30, 25, 500);
            if (burst.isEmpty()) {
                break;
            }
            pastedText += burst;
        }
        return stripBracketedPasteEndMarker(pastedText);
    }


    /** 粘贴内容去掉末尾换行后作为补充要求预填；只粘了空白就当没按键。 */
    private static KeyReadResult pastedOrIgnored(String rawPaste) {
        String text = prepareSeedBuffer(rawPaste).stripTrailing();
        return text.isBlank() ? KeyReadResult.ignoredSequence() : KeyReadResult.pasted(text);
    }


    private static String readInputBurst(Terminal terminal, long firstWaitMs, long idleWaitMs, long maxWaitMs)
            throws IOException, InterruptedException {
        NonBlockingReader reader = terminal.reader();
        StringBuilder buffer = new StringBuilder();
        long start = System.currentTimeMillis();
        long waitMs = firstWaitMs;

        while (System.currentTimeMillis() - start < maxWaitMs) {
            int next = reader.read(waitMs);
            if (next == NonBlockingReader.READ_EXPIRED || next < 0) {
                break;
            }
            buffer.append((char) next);
            waitMs = idleWaitMs;
        }

        return buffer.toString();
    }


    static String prepareSeedBuffer(String rawInput) {
        if (rawInput == null || rawInput.isEmpty()) {
            return "";
        }
        return normalizeLineEndings(rawInput);
    }


    static String normalizeLineEndings(String rawInput) {
        return rawInput
                .replace("\r\n", "\n")
                .replace('\r', '\n');
    }


    private static String stripBracketedPasteEndMarker(String rawInput) {
        int endMarkerIndex = rawInput.indexOf(BRACKETED_PASTE_END);
        if (endMarkerIndex >= 0) {
            return rawInput.substring(0, endMarkerIndex);
        }
        return rawInput;
    }


    private static boolean isSubmitKey(int key) {
        return key == '\n' || key == '\r';
    }


    static EscapeSequenceType classifyEscapeSequence(String sequence) {
        if (sequence == null || sequence.isEmpty()) {
            return EscapeSequenceType.STANDALONE_ESC;
        }
        if (sequence.startsWith(BRACKETED_PASTE_BEGIN)) {
            return EscapeSequenceType.BRACKETED_PASTE;
        }
        if (sequence.startsWith("[") || sequence.startsWith("O")) {
            return EscapeSequenceType.CONTROL_SEQUENCE;
        }
        return EscapeSequenceType.OTHER;
    }


    static String seedBufferForHistoryNavigation(LineReader lineReader, String sequence) {
        if (lineReader == null || sequence == null || sequence.isEmpty()) {
            return "";
        }

        if (isUpArrowSequence(sequence)) {
            return latestHistoryEntry(lineReader.getHistory());
        }

        if (isDownArrowSequence(sequence)) {
            return "";
        }

        return "";
    }


    private static boolean isUpArrowSequence(String sequence) {
        return ARROW_UP.equals(sequence) || APP_ARROW_UP.equals(sequence);
    }


    private static boolean isDownArrowSequence(String sequence) {
        return ARROW_DOWN.equals(sequence) || APP_ARROW_DOWN.equals(sequence);
    }


    private static String latestHistoryEntry(History history) {
        if (history == null || history.isEmpty()) {
            return "";
        }

        int lastIndex = history.last();
        if (lastIndex < 0) {
            return "";
        }

        String entry = history.get(lastIndex);
        return entry == null ? "" : entry;
    }


    static void configureHistory(LineReader lineReader, Path homeDir) {
        if (lineReader == null) {
            return;
        }
        Path historyFile = resolveHistoryFile(homeDir);
        try {
            Files.createDirectories(historyFile.getParent());
            lineReader.setVariable(LineReader.HISTORY_FILE, historyFile);
            lineReader.setVariable(LineReader.HISTORY_SIZE, historySize());
            lineReader.setVariable(LineReader.HISTORY_FILE_SIZE, historyFileSize());
            lineReader.setOpt(LineReader.Option.HISTORY_IGNORE_SPACE);
            lineReader.setOpt(LineReader.Option.HISTORY_IGNORE_DUPS);
            lineReader.setOpt(LineReader.Option.HISTORY_REDUCE_BLANKS);
            lineReader.setOpt(LineReader.Option.DISABLE_EVENT_EXPANSION);
            lineReader.getHistory().load();
        } catch (IOException ignored) {
            // History is a convenience feature; failed persistence must not block the CLI.
        }
    }


    static Path resolveHistoryFile(Path homeDir) {
        String configured = firstNonBlank(System.getProperty(HISTORY_FILE_PROPERTY), System.getenv("SIMPLECLI_HISTORY_FILE"));
        if (configured != null) {
            return normalizeHistoryFile(Path.of(configured));
        }
        Path base = homeDir == null ? Path.of(System.getProperty("user.home")) : homeDir;
        return base.resolve(".simplecli").resolve("history").resolve(DEFAULT_HISTORY_FILE_NAME)
                .toAbsolutePath().normalize();
    }


    static Path normalizeHistoryFile(Path configured) {
        Path path = configured.toAbsolutePath().normalize();
        if (Files.isDirectory(path)) {
            return path.resolve(DEFAULT_HISTORY_FILE_NAME).toAbsolutePath().normalize();
        }
        return path;
    }


    static void clearLineReaderHistory(LineReader lineReader) {
        if (lineReader == null || lineReader.getHistory() == null) {
            return;
        }
        try {
            lineReader.getHistory().purge();
        } catch (IOException ignored) {
            // Keep command behavior simple: in-memory history may still be reset by JLine.
        }
    }


    private static int historySize() {
        return configuredPositiveInt(HISTORY_SIZE_PROPERTY, "SIMPLECLI_HISTORY_SIZE", 2_000);
    }


    private static int historyFileSize() {
        return configuredPositiveInt(HISTORY_FILE_SIZE_PROPERTY, "SIMPLECLI_HISTORY_FILE_SIZE", 10_000);
    }


    private static int configuredPositiveInt(String property, String env, int fallback) {
        String raw = firstNonBlank(System.getProperty(property), System.getenv(env));
        if (raw == null) {
            return fallback;
        }
        try {
            int value = Integer.parseInt(raw.trim());
            return value > 0 ? value : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }


    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        if (second != null && !second.isBlank()) {
            return second;
        }
        return null;
    }
}

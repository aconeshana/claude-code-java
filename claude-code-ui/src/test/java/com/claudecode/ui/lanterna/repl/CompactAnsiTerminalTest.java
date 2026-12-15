package com.claudecode.ui.lanterna.repl;

import com.claudecode.ui.MarkdownRenderer;
import com.claudecode.ui.lanterna.theme.ClaudeTheme;
import com.claudecode.ui.lanterna.transcript.MessagePanel;
import com.claudecode.ui.lanterna.transcript.SelectionAwareTextGUI;
import com.googlecode.lanterna.SGR;
import com.googlecode.lanterna.TerminalPosition;
import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.TerminalTextUtils;
import com.googlecode.lanterna.TextColor;
import com.googlecode.lanterna.gui2.BasicWindow;
import com.googlecode.lanterna.gui2.SameTextGUIThread;
import com.googlecode.lanterna.gui2.Window;
import com.googlecode.lanterna.input.DefaultKeyDecodingProfile;
import com.googlecode.lanterna.input.KeyStroke;
import com.googlecode.lanterna.input.KeyType;
import com.googlecode.lanterna.input.MouseAction;
import com.googlecode.lanterna.input.MouseActionType;
import com.googlecode.lanterna.screen.TerminalScreen;
import com.googlecode.lanterna.terminal.ExtendedTerminal;
import com.googlecode.lanterna.terminal.MouseCaptureMode;
import com.googlecode.lanterna.terminal.PrivateModeTerminal;
import com.googlecode.lanterna.terminal.TerminalResizeListener;
import com.googlecode.lanterna.terminal.ansi.UnixLikeTerminal;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompactAnsiTerminalTest {

    @Test
    void endOfLineBlankRunDefersPhysicalCursorRestoreUntilMoreTextArrives() throws Exception {
        List<String> calls = new ArrayList<>();
        ExtendedTerminal delegate = fakeTerminal(calls);
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(delegate);
        terminal.getTerminalSize(); // 120 columns

        terminal.setCursorPosition(40, 4);
        terminal.putString(" ".repeat(80));

        assertEquals(List.of("cursor:40,4", "text:\\033[K"), calls);

        terminal.putString("next");

        assertEquals(List.of(
            "cursor:40,4", "text:\\033[K", "cursor:120,4", "text:next"), calls);
    }

    @Test
    void explicitCursorMoveAfterEraseDoesNotEmitTheDeferredPosition() throws Exception {
        List<String> calls = new ArrayList<>();
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(fakeTerminal(calls));
        terminal.getTerminalSize(); // 120 columns

        terminal.setCursorPosition(40, 4);
        terminal.putString(" ".repeat(80));
        terminal.setCursorPosition(2, 8);

        assertEquals(List.of(
            "cursor:40,4", "text:\\033[K", "cursor:2,8"), calls);
    }

    @Test
    void midLineBlankRunStaysLiteralInsteadOfErasingToLineEnd() throws Exception {
        List<String> calls = new ArrayList<>();
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(fakeTerminal(calls));
        terminal.getTerminalSize(); // 120 columns

        // Covers columns 7..86, leaving unchanged cells in 87..119 (e.g. Jump to bottom pill or table border).
        String spaces = " ".repeat(80);
        terminal.setCursorPosition(7, 4);
        terminal.putString(spaces);

        assertEquals(List.of("cursor:7,4", "text:" + spaces), calls);
    }

    @Test
    void blankRunBeforeTerminalWidthIsKnownStaysLiteral() throws Exception {
        List<String> calls = new ArrayList<>();
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(fakeTerminal(calls));

        String spaces = " ".repeat(80);
        terminal.setCursorPosition(40, 4);
        terminal.putString(spaces);

        assertEquals(List.of("cursor:40,4", "text:" + spaces), calls);
    }

    @Test
    void endOfLineBlankRunWithNonDefaultBackgroundOrSpaceVisibleSgrStaysLiteral() throws Exception {
        List<String> calls = new ArrayList<>();
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(fakeTerminal(calls));
        terminal.getTerminalSize(); // 120 columns
        String spaces = " ".repeat(80);

        terminal.setBackgroundColor(new TextColor.Indexed(237));
        terminal.setCursorPosition(40, 4);
        terminal.putString(spaces);
        assertEquals(List.of("cursor:40,4", "text:" + spaces), calls,
            "non-default background spaces must stay literal for non-BCE terminals");

        calls.clear();
        terminal.setBackgroundColor(TextColor.ANSI.DEFAULT);
        terminal.enableSGR(SGR.REVERSE);
        terminal.setCursorPosition(40, 5);
        terminal.putString(spaces);
        assertEquals(List.of("cursor:40,5", "text:" + spaces), calls,
            "SGR.REVERSE selection highlight spaces must not be replaced by EL");

        calls.clear();
        terminal.disableSGR(SGR.REVERSE);
        terminal.enableSGR(SGR.UNDERLINE);
        terminal.setCursorPosition(40, 6);
        terminal.putString(spaces);
        assertEquals(List.of("cursor:40,6", "text:" + spaces), calls,
            "SGR.UNDERLINE spaces must not be replaced by EL");

        calls.clear();
        terminal.resetColorAndSGR();
        terminal.setCursorPosition(40, 7);
        terminal.putString(spaces);
        assertEquals(List.of("cursor:40,7", "text:\\033[K"), calls,
            "after resetColorAndSGR, default EOL blanks compact to EL again");
    }

    @Test
    void cjkPrefixAdvancesByDisplayColumnsWhenCheckingEndOfLine() throws Exception {
        List<String> calls = new ArrayList<>();
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(fakeTerminal(calls));
        terminal.getTerminalSize(); // 120 columns

        // 10 CJK chars = 20 display columns; 100 spaces reach col 120 (EOL), 99 spaces stop at 119 (mid-line).
        String cjk = "中文测试字符宽度对齐";
        terminal.setCursorPosition(0, 2);
        terminal.putString(cjk);
        terminal.putString(" ".repeat(99));
        assertEquals(List.of("cursor:0,2", "text:" + cjk, "text:" + " ".repeat(99)), calls,
            "99 spaces after 20 display columns stop at col 119, leaving col 119 untouched");

        calls.clear();
        terminal.setCursorPosition(0, 3);
        terminal.putString(cjk);
        terminal.putString(" ".repeat(100));
        assertEquals(List.of("cursor:0,3", "text:" + cjk, "text:\\033[K"), calls,
            "100 spaces after 20 display columns reach col 120 (EOL) and may use EL");
    }

    @Test
    void resizeEventUpdatesTrackedWidthForEndOfLineCompaction() throws Exception {
        List<String> calls = new ArrayList<>();
        List<TerminalResizeListener> listeners = new ArrayList<>();
        ExtendedTerminal delegate = (ExtendedTerminal) Proxy.newProxyInstance(
            CompactAnsiTerminalTest.class.getClassLoader(),
            new Class<?>[] { ExtendedTerminal.class },
            (_, method, args) -> switch (method.getName()) {
                case "addResizeListener" -> {
                    listeners.add((TerminalResizeListener) args[0]);
                    yield null;
                }
                case "putString" -> {
                    calls.add("text:" + ((String) args[0]).replace("\033", "\\033"));
                    yield null;
                }
                case "setCursorPosition" -> {
                    calls.add("cursor:" + args[0] + "," + args[1]);
                    yield null;
                }
                case "getTerminalSize" -> new TerminalSize(120, 40);
                default -> null;
            });
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(delegate);
        terminal.getTerminalSize(); // 120 columns

        // Terminal widens to 160 columns via SIGWINCH; 80 spaces from col 40 no longer reach EOL.
        assertFalse(listeners.isEmpty(), "CompactAnsiTerminal must subscribe to delegate resize events");
        listeners.forEach(l -> l.onResized(delegate, new TerminalSize(160, 40)));

        String spaces = " ".repeat(80);
        terminal.setCursorPosition(40, 4);
        terminal.putString(spaces);
        assertEquals(List.of("cursor:40,4", "text:" + spaces), calls);

        calls.clear();
        terminal.setCursorPosition(80, 4);
        terminal.putString(spaces);
        assertEquals(List.of("cursor:80,4", "text:\\033[K"), calls);
    }

    @Test
    void scrollingTableWithJumpToBottomPillPreservesPillAndTableBordersOnAnsiTerminal() throws Exception {
        int cols = 204;
        int rows = 19;
        ByteArrayOutputStream wireOut = new ByteArrayOutputStream();
        CapturingUnixTerminal raw = new CapturingUnixTerminal(wireOut, new TerminalSize(cols, rows));
        CompactAnsiTerminal compact = new CompactAnsiTerminal(raw);
        TerminalScreen screen = new TerminalScreen(compact);
        screen.startScreen();
        try {
            SelectionAwareTextGUI gui = new SelectionAwareTextGUI(
                new SameTextGUIThread.Factory(), screen);
            gui.setTheme(ClaudeTheme.build());

            MessagePanel panel = new MessagePanel();
            BasicWindow window = new BasicWindow();
            window.setHints(Set.of(
                Window.Hint.FULL_SCREEN, Window.Hint.NO_DECORATIONS, Window.Hint.NO_POST_RENDERING));
            window.setComponent(panel);
            gui.addWindow(window);

            String markdown = """
                全文只保留两条主线：效能、故障排查与告警。原来的“缓存”从独立一章并入中间件层。理由是缓存专家从设计上就属于中间件域，单独成章会与分层结构冲突。

                **第三章 = 按“故障发生在哪一层”组织**

                | 节 | 内容 |
                | --- | --- |
                | 3.1 | **设计问题：怎样在正确的层上判定归因，**而不是“查错了还以为查过了” |
                | 3.2 | 分域框架：告警 → 定域（按对象、观测面、日志分类三条依据）→ 交对应域 Skill；并说明为什么必须先定域（四层证据形态完全不同） |
                | **3.3 网络与流量域** | 责任层反证方向与反证表（6 种方向）；Nginx→网关→Web→RPC→组件逐层定责；“盲区不等于健康、流量不等于容量压力、排行不等于定责”三条硬边界；节点网络软中断可收敛到单台机器的那条实测案例 |
                | **3.4 基础中间件域** | 关键设计：分“验证影响”和“查内部根因”两段。告警侧 cache、db、kafka 三件同构，只回答“有没有影响业务”，明确让出内部根因；内部根因是否交给 MySQL 专家、缓存专家——各自的分类树、判据真源、三层分工、工具、知识库全写清 |
                | **3.5 机器与容器域** | **machine-root-cause 四步**（找离群 Pod→核实宿主机绑定→核对告警与变更→Prometheus 补证）；最容易判错的“一台机器故障表现为其他服务全部 Pod 告警”；K8s 层明确的缺口 |
                | **3.6 业务与依赖域** | 上下游链路追踪、慢调用与线程池打满排查、外部依赖超时与熔断降级定位；区分自身代码回归与下游抖动 |
                | **3.7 告警治理** | 告警收敛、抑制规则、值班升级路径与根因闭环复盘模板 |

                以上为第三章完整分域结构，下面继续展开第四章内容。
                第四章涵盖效能主线的构建、部署、灰度与回滚自动化流水线，以及跨团队发布门禁与可观测性度量体系。
                第五章总结跨层协同与知识库持续演进机制，确保每条故障案例都沉淀为可执行规则。
                """;
            panel.appendMarkdown(markdown, MarkdownRenderer.shared(), false);
            gui.updateScreen();

            MiniAnsiTerminal emulator = new MiniAnsiTerminal(cols, rows);
            emulator.feed(wireOut.toString(StandardCharsets.UTF_8));
            wireOut.reset();

            int bottomRow = rows - 1;
            boolean verifiedBorderWithPill = false;
            for (int step = 0; step < 12; step++) {
                panel.scrollUp(1);
                gui.updateScreen();
                emulator.feed(wireOut.toString(StandardCharsets.UTF_8));
                wireOut.reset();

                String expectedBottom = frontRowText(screen, bottomRow);
                String actualBottom = emulator.rowText(bottomRow);
                assertTrue(Strings.CS.contains(actualBottom, "Jump to bottom"),
                    "step " + step + ": physical ANSI terminal lost Jump to bottom pill.\n"
                        + "expected: " + expectedBottom + "\nactual:   " + actualBottom);

                for (int r = 0; r < rows; r++) {
                    String expectedRow = frontRowText(screen, r);
                    String actualRow = emulator.rowText(r);
                    assertEquals(expectedRow, actualRow,
                        "step " + step + " row " + r + " diverged between frontBuffer and physical ANSI screen");
                }
                if (Strings.CS.startsWith(expectedBottom.trim(), "├")) {
                    verifiedBorderWithPill = true;
                }
            }
            assertTrue(verifiedBorderWithPill, "expected at least one table border row on bottom row with pill");
        } finally {
            screen.stopScreen();
        }
    }

    @Test
    void textAndShortSpacingRemainLiteral() throws Exception {
        List<String> calls = new ArrayList<>();
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(fakeTerminal(calls));

        terminal.putString("model  picker");
        terminal.putString("       ");

        assertEquals(List.of("text:model  picker", "text:       "), calls);
    }

    @Test
    void repeatedCursorVisibilityStateDoesNotEmitDuplicateAnsi() throws Exception {
        List<String> calls = new ArrayList<>();
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(fakeTerminal(calls));

        terminal.setCursorVisible(true);
        terminal.setCursorVisible(true);
        terminal.setCursorVisible(false);
        terminal.setCursorVisible(false);

        assertEquals(List.of("visible:true", "visible:false"), calls);
    }

    @Test
    void escapeInputIsDelegatedWithoutPollingForAContinuation() throws Exception {
        ArrayDeque<KeyStroke> input = new ArrayDeque<>();
        input.add(new KeyStroke(KeyType.ESCAPE));
        AtomicInteger emptyPolls = new AtomicInteger(100);
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(
            fakeInputTerminal(input, emptyPolls));

        assertEquals(KeyType.ESCAPE, terminal.readInput().getKeyType());
        assertEquals(100, emptyPolls.get());
    }

    @Test
    void preservesEscapeAndFollowingCharactersWhenTailIsNotMouseInput() throws Exception {
        ArrayDeque<KeyStroke> input = new ArrayDeque<>();
        input.add(new KeyStroke(KeyType.ESCAPE));
        input.add(new KeyStroke('[', false, false));
        input.add(new KeyStroke('A', false, false));
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(
            fakeInputTerminal(input, new AtomicInteger()));

        assertEquals(KeyType.ESCAPE, terminal.readInput().getKeyType());
        assertEquals('[', terminal.readInput().getCharacter());
        assertEquals('A', terminal.readInput().getCharacter());
    }

    @Test
    void windowsFastInputPathPollsNativeSizeAtABoundedRate() throws Exception {
        AtomicInteger sizeQueries = new AtomicInteger();
        AtomicLong now = new AtomicLong(1_000_000_000L);
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(
            fakeSizeTerminal(sizeQueries),
            new FastTerminalInputDecoder(new StringReader(""), List.of()),
            true,
            now::get);

        terminal.pollInput();
        terminal.pollInput();
        assertEquals(1, sizeQueries.get(), "tight GUI polls must share one native size query");

        now.addAndGet(100_000_000L);
        terminal.pollInput();
        assertEquals(2, sizeQueries.get(), "a later frame re-queries the ConPTY dimensions");
    }

    @Test
    void moveEventsPassThroughUnderClickReleaseDragForCoordinatorPanelHover() throws Exception {
        ArrayDeque<KeyStroke> input = new ArrayDeque<>();
        MouseAction move = new MouseAction(MouseActionType.MOVE, 0, new TerminalPosition(5, 3));
        input.add(move);
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(
            fakeInputTerminal(input, new AtomicInteger()));

        terminal.setMouseCaptureMode(MouseCaptureMode.CLICK_RELEASE_DRAG);

        assertEquals(move, terminal.readInput(),
            "the coordinator panel's hover highlight needs button-less MOVE events, "
                + "so the app's actual capture mode must not filter them out");
    }

    @Test
    void moveEventsAreStillFilteredUnderPlainClickModes() throws Exception {
        ArrayDeque<KeyStroke> input = new ArrayDeque<>();
        input.add(new MouseAction(MouseActionType.MOVE, 0, new TerminalPosition(5, 3)));
        input.add(new KeyStroke(KeyType.ESCAPE));
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(
            fakeInputTerminal(input, new AtomicInteger()));

        terminal.setMouseCaptureMode(MouseCaptureMode.CLICK_RELEASE);

        assertEquals(KeyType.ESCAPE, terminal.readInput().getKeyType(),
            "a mode that never asked for motion tracking should still drop MOVE events");
    }

    @Test
    void sgrLeftClickFromRawBytesArrivesAsLanternaButtonOne() throws Exception {
        // xterm SGR: Cb=0 is the left/primary button on press ('M') and release ('m'),
        // Cb=32 is a left-button drag. The footer pills and coordinator rows only react
        // to button 1, so this guards the fork's SGR-to-MouseAction button mapping.
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(
            fakeTerminal(new ArrayList<>()),
            new FastTerminalInputDecoder(
                new StringReader("\033[<0;10;5M\033[<32;11;5M\033[<0;11;5m"),
                new DefaultKeyDecodingProfile().getPatterns()),
            false,
            () -> 0L);
        terminal.setMouseCaptureMode(MouseCaptureMode.CLICK_RELEASE_DRAG);

        MouseAction press = (MouseAction) terminal.readInput();
        MouseAction drag = (MouseAction) terminal.readInput();
        MouseAction release = (MouseAction) terminal.readInput();

        assertEquals(MouseActionType.CLICK_DOWN, press.getActionType());
        assertEquals(1, press.getButton(), "a real left click must be button 1");
        assertEquals(new TerminalPosition(9, 4), press.getPosition());
        assertEquals(MouseActionType.DRAG, drag.getActionType());
        assertEquals(1, drag.getButton());
        assertEquals(MouseActionType.CLICK_RELEASE, release.getActionType());
        assertEquals(1, release.getButton(), "SGR releases keep the button; it must stay left");
    }

    @Test
    void sgrMiddleAndRightClicksKeepTheirDocumentedButtons() throws Exception {
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(
            fakeTerminal(new ArrayList<>()),
            new FastTerminalInputDecoder(
                new StringReader("\033[<1;10;5M\033[<2;10;5M\033[<64;10;5M"),
                new DefaultKeyDecodingProfile().getPatterns()),
            false,
            () -> 0L);
        terminal.setMouseCaptureMode(MouseCaptureMode.CLICK_RELEASE_DRAG);

        assertEquals(2, ((MouseAction) terminal.readInput()).getButton(), "middle = 2");
        assertEquals(3, ((MouseAction) terminal.readInput()).getButton(), "right = 3");
        MouseAction wheel = (MouseAction) terminal.readInput();
        assertEquals(MouseActionType.SCROLL_UP, wheel.getActionType());
        assertEquals(4, wheel.getButton(), "wheel buttons are not remapped");
    }

    @Test
    void reenteringTheAlternateScreenIsForwardedSoTheScreenCanSeeTheCapability()
            throws Exception {
        // A decorator that swallowed this would make the capability invisible to
        // TerminalScreen, which owns the decision to repair.
        List<String> calls = new ArrayList<>();
        RecordingPrivateModeTerminal tty = new RecordingPrivateModeTerminal(calls);
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(tty);

        terminal.reassertPrivateMode();

        assertEquals(List.of("reassertPrivateMode"), calls);
    }

    @Test
    void reenteringTheAlternateScreenDropsTheDeferredCursorRestore() throws Exception {
        List<String> calls = new ArrayList<>();
        RecordingPrivateModeTerminal tty = new RecordingPrivateModeTerminal(calls);
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(tty);
        terminal.getTerminalSize(); // 120 columns

        terminal.setCursorPosition(40, 4);
        terminal.putString(" ".repeat(80));
        calls.clear();

        terminal.reassertPrivateMode();
        terminal.putString("next");

        assertEquals(List.of("reassertPrivateMode", "text:next"), calls,
            "the pending position belonged to the buffer we just switched away from");
    }

    @Test
    void privateModeCapabilityIsAbsentForADelegateThatCannotReportIt() throws Exception {
        CompactAnsiTerminal terminal = new CompactAnsiTerminal(fakeTerminal(new ArrayList<>()));

        terminal.reassertPrivateMode();

        assertFalse(terminal.isInPrivateMode(),
            "a delegate with no notion of private mode must not be claimed to hold it");
    }

    @Test
    void resumingAfterJobControlPutsTheTtyBackIntoRawMode() throws Exception {
        RecordingUnixTerminal tty = new RecordingUnixTerminal();
        tty.settings.clear();

        new CompactAnsiTerminal(tty).reapplyRawMode();

        assertEquals(List.of("canonical:false", "echo:false", "signals:false"), tty.settings,
            "a shell had the terminal while we were stopped; raw mode has to be reinstalled");
    }

    @Test
    void reapplyingRawModeIsANoOpForATerminalThatNeverOwnedTermios() throws Exception {
        List<String> calls = new ArrayList<>();

        new CompactAnsiTerminal(fakeTerminal(calls)).reapplyRawMode();

        assertEquals(List.of(), calls, "nothing to restore, and nothing to fail on");
    }

    private static final class RecordingPrivateModeTerminal extends UnixLikeTerminal
            implements PrivateModeTerminal {
        private final List<String> calls;
        private boolean inPrivateMode;

        RecordingPrivateModeTerminal(List<String> calls) throws Exception {
            super(new ByteArrayInputStream(new byte[0]), OutputStream.nullOutputStream(),
                StandardCharsets.UTF_8, CtrlCBehaviour.TRAP);
            this.calls = calls;
            calls.clear();
        }

        @Override public void reassertPrivateMode() {
            calls.add("reassertPrivateMode");
            inPrivateMode = true;
        }

        @Override public boolean isInPrivateMode() { return inPrivateMode; }

        @Override public void putString(String string) {
            calls.add("text:" + string.replace("\033", "\\033"));
        }

        @Override public void setCursorPosition(int column, int row) {
            calls.add("cursor:" + column + "," + row);
        }

        @Override protected void registerTerminalResizeListener(Runnable onResize) { }
        @Override protected void saveTerminalSettings() { }
        @Override protected void restoreTerminalSettings() { }
        @Override protected void keyEchoEnabled(boolean enabled) { }
        @Override protected void canonicalMode(boolean enabled) { }
        @Override protected void keyStrokeSignalsEnabled(boolean enabled) { }
        @Override protected TerminalSize findTerminalSize() { return new TerminalSize(120, 40); }
    }

    private static final class RecordingUnixTerminal extends UnixLikeTerminal {
        // Not a field initialiser: the super constructor acquires the terminal, so these
        // callbacks already fire before this subclass's own fields come into existence.
        private List<String> settings;

        RecordingUnixTerminal() throws Exception {
            super(new ByteArrayInputStream(new byte[0]), OutputStream.nullOutputStream(),
                StandardCharsets.UTF_8, CtrlCBehaviour.TRAP);
        }

        private void book(String setting) {
            if (settings == null) settings = new ArrayList<>();
            settings.add(setting);
        }

        @Override protected void registerTerminalResizeListener(Runnable onResize) { }
        @Override protected void saveTerminalSettings() { book("save"); }
        @Override protected void restoreTerminalSettings() { book("restore"); }
        @Override protected void keyEchoEnabled(boolean enabled) { book("echo:" + enabled); }
        @Override protected void canonicalMode(boolean enabled) { book("canonical:" + enabled); }
        @Override protected void keyStrokeSignalsEnabled(boolean enabled) {
            book("signals:" + enabled);
        }
        @Override protected TerminalSize findTerminalSize() { return new TerminalSize(120, 40); }
    }

    private static String frontRowText(TerminalScreen screen, int row) {
        StringBuilder sb = new StringBuilder();
        int cols = screen.getTerminalSize().getColumns();
        for (int col = 0; col < cols; col++) {
            var tc = screen.getFrontCharacter(col, row);
            if (tc == null) {
                sb.append(' ');
                continue;
            }
            sb.append(tc.getCharacterString());
            if (tc.isDoubleWidth()) col++;
        }
        return sb.toString().stripTrailing();
    }

    private static final class CapturingUnixTerminal extends UnixLikeTerminal {
        private final TerminalSize size;

        CapturingUnixTerminal(OutputStream out, TerminalSize size) throws Exception {
            super(new ByteArrayInputStream(new byte[0]), out, StandardCharsets.UTF_8, CtrlCBehaviour.TRAP);
            this.size = size;
        }

        @Override protected void registerTerminalResizeListener(Runnable onResize) { }
        @Override protected void saveTerminalSettings() { }
        @Override protected void restoreTerminalSettings() { }
        @Override protected void keyEchoEnabled(boolean enabled) { }
        @Override protected void canonicalMode(boolean enabled) { }
        @Override protected void keyStrokeSignalsEnabled(boolean enabled) { }
        @Override protected TerminalSize findTerminalSize() { return size; }
    }

    /** Minimal VT100/ANSI screen state tracker for CUP, EL (\033[K), ED (\033[2J), and printable text. */
    private static final class MiniAnsiTerminal {
        private static final Pattern CSI = Pattern.compile("\033\\[([?0-9;]*)([A-Za-z])");
        private static final Pattern OSC = Pattern.compile("\033\\].*?(?:\007|\033\\\\)");
        private final int cols;
        private final int rows;
        private final String[][] cells;
        private int col;
        private int row;

        MiniAnsiTerminal(int cols, int rows) {
            this.cols = cols;
            this.rows = rows;
            this.cells = new String[rows][cols];
            clearAll();
        }

        void clearAll() {
            for (int r = 0; r < rows; r++) Arrays.fill(cells[r], " ");
            col = 0;
            row = 0;
        }

        void feed(String data) {
            int i = 0;
            int n = data.length();
            while (i < n) {
                char c = data.charAt(i);
                if (c == '\033') {
                    Matcher osc = OSC.matcher(data);
                    if (osc.region(i, n).lookingAt()) {
                        i = osc.end();
                        continue;
                    }
                    Matcher csi = CSI.matcher(data);
                    if (csi.region(i, n).lookingAt()) {
                        applyCsi(csi.group(1), csi.group(2).charAt(0));
                        i = csi.end();
                        continue;
                    }
                    i++;
                    continue;
                }
                if (c < 0x20 || c == 0x7f) {
                    i++;
                    continue;
                }
                int width = TerminalTextUtils.isCharDoubleWidth(c) ? 2 : 1;
                if (row >= 0 && row < rows && col >= 0 && col < cols) {
                    cells[row][col] = String.valueOf(c);
                    if (width == 2 && col + 1 < cols) cells[row][col + 1] = "";
                }
                col += width;
                i++;
            }
        }

        private void applyCsi(String params, char cmd) {
            if (cmd == 'H' || cmd == 'f') {
                String[] parts = params.isEmpty() ? new String[0] : params.split(";", -1);
                int r = parts.length >= 1 && !parts[0].isEmpty() ? Integer.parseInt(parts[0]) - 1 : 0;
                int c = parts.length >= 2 && !parts[1].isEmpty() ? Integer.parseInt(parts[1]) - 1 : 0;
                row = Math.clamp(r, 0, rows - 1);
                col = Math.clamp(c, 0, cols - 1);
            } else if (cmd == 'K') {
                int mode = params.isEmpty() ? 0 : Integer.parseInt(params);
                if (mode == 0 && row >= 0 && row < rows) {
                    for (int x = Math.max(0, col); x < cols; x++) cells[row][x] = " ";
                }
            } else if (cmd == 'J') {
                if (Strings.CS.equals("2", params)) clearAll();
            }
        }

        String rowText(int r) {
            StringBuilder sb = new StringBuilder();
            for (int c = 0; c < cols; c++) sb.append(cells[r][c]);
            return sb.toString().stripTrailing();
        }
    }

    private static ExtendedTerminal fakeInputTerminal(
            ArrayDeque<KeyStroke> input, AtomicInteger emptyPolls) {
        return (ExtendedTerminal) Proxy.newProxyInstance(
            CompactAnsiTerminalTest.class.getClassLoader(),
            new Class<?>[] { ExtendedTerminal.class },
            (proxy, method, args) -> switch (method.getName()) {
                case "readInput" -> input.pollFirst();
                case "pollInput" -> {
                    if (emptyPolls.getAndUpdate(value -> Math.max(0, value - 1)) > 0) {
                        yield null;
                    }
                    yield input.pollFirst();
                }
                case "getCursorPosition" -> TerminalPosition.of(0, 0);
                case "getTerminalSize" -> new TerminalSize(120, 40);
                case "enquireTerminal" -> new byte[0];
                case "toString" -> "fake-input-terminal";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> null;
            });
    }

    private static ExtendedTerminal fakeTerminal(List<String> calls) {
        return (ExtendedTerminal) Proxy.newProxyInstance(
            CompactAnsiTerminalTest.class.getClassLoader(),
            new Class<?>[] { ExtendedTerminal.class },
            (proxy, method, args) -> {
                return switch (method.getName()) {
                    case "putString" -> {
                        calls.add("text:" + ((String) args[0]).replace("\033", "\\033"));
                        yield null;
                    }
                    case "setCursorPosition" -> {
                        if (args.length == 1) {
                            TerminalPosition p = (TerminalPosition) args[0];
                            calls.add("cursor:" + p.getColumn() + "," + p.getRow());
                        } else {
                            calls.add("cursor:" + args[0] + "," + args[1]);
                        }
                        yield null;
                    }
                    case "getCursorPosition" -> TerminalPosition.of(0, 0);
                    case "setCursorVisible" -> {
                        calls.add("visible:" + args[0]);
                        yield null;
                    }
                    case "getTerminalSize" -> new TerminalSize(120, 40);
                    case "enquireTerminal" -> new byte[0];
                    case "pollInput", "readInput", "newTextGraphics" -> null;
                    case "toString" -> "fake-terminal";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                };
            });
    }

    private static ExtendedTerminal fakeSizeTerminal(AtomicInteger sizeQueries) {
        return (ExtendedTerminal) Proxy.newProxyInstance(
            CompactAnsiTerminalTest.class.getClassLoader(),
            new Class<?>[] { ExtendedTerminal.class },
            (proxy, method, args) -> switch (method.getName()) {
                case "getTerminalSize" -> {
                    sizeQueries.incrementAndGet();
                    yield new TerminalSize(120, 40);
                }
                case "getCursorPosition" -> TerminalPosition.of(0, 0);
                case "enquireTerminal" -> new byte[0];
                case "toString" -> "fake-size-terminal";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> null;
            });
    }
}

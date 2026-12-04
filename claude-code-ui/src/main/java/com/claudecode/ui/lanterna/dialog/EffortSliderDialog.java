package com.claudecode.ui.lanterna.dialog;

import com.claudecode.core.effort.EffortHelpers;
import com.googlecode.lanterna.SGR;
import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.TextColor;
import com.googlecode.lanterna.gui2.AbstractComponent;
import com.googlecode.lanterna.gui2.ComponentRenderer;
import com.googlecode.lanterna.gui2.Direction;
import com.googlecode.lanterna.gui2.Interactable;
import com.googlecode.lanterna.gui2.LinearLayout;
import com.googlecode.lanterna.gui2.Panel;
import com.googlecode.lanterna.gui2.TextGUIGraphics;
import com.googlecode.lanterna.input.KeyStroke;
import com.googlecode.lanterna.input.KeyType;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import com.claudecode.ui.lanterna.dialog.EffortSliderLayout.Accent;
import com.claudecode.ui.lanterna.dialog.EffortSliderLayout.Slot;
import com.claudecode.ui.lanterna.overlay.InlineOverlay;
import com.claudecode.ui.lanterna.theme.LanternaTheme;
import com.claudecode.ui.lanterna.components.SmartLayout;
import com.claudecode.ui.lanterna.input.InputPanel;
import com.claudecode.ui.lanterna.transcript.MessagePanel;

/**
 * Inline {@code /effort} slider — sits between {@link MessagePanel} and {@link InputPanel} in the
 * SmartLayout stack, occupying zero rows when idle.
 */
public final class EffortSliderDialog extends Panel implements InlineOverlay {

    private static final int LEFT_PAD = 3;

    private static final int DIVIDER_ROW = 0;

    private static final int LABEL_ROW = 5;

    private static final int HEADER_ROWS = 3;

    private static final int NOTE_ROWS = 3;

    private static final ScheduledExecutorService ANIMATION =
        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "effort-slider-anim");
            t.setDaemon(true);
            return t;
        });

    private volatile EffortSliderState state = EffortSliderState.IDLE;

    private ScheduledFuture<?> animation;

    private long animationPeriodMs;

    public EffortSliderDialog() {
        super(new LinearLayout(Direction.VERTICAL).setSpacing(0));
        SliderArea sliderArea = new SliderArea();

        sliderArea.setLayoutData(
            LinearLayout.createLayoutData(LinearLayout.Alignment.FILL));
        addComponent(sliderArea);
    }

    /**
     * Activate the slider with {@code initial} as the starting selection and the
     * generic unknown-model level list.
     * Must run on the GUI thread.
     *
     * @param initial  current effort level (null defaults to {@code "high"})
     * @param onResult invoked with the chosen level on Enter, or {@code null}
     *                 on Esc / external dismissal. Called from the GUI thread
     *                 immediately before {@link #hide} returns control.
     */
    public synchronized void show(String initial, Consumer<String> onResult) {
        show(initial, EffortHelpers.ORDERED_LEVELS, onResult);
    }

    /** Opens the slider with the active model's actual supported effort levels. */
    public synchronized void show(
            String initial, List<String> supportedLevels, Consumer<String> onResult) {
        show(initial, supportedLevels, false, onResult);
    }

    /**
     * Opens the slider, optionally offering the {@code ultracode} slot.
     *
     * @param withUltracode whether this session may select {@code ultracode}; callers decide
     *                      via {@link EffortHelpers#isUltracodeAvailable}
     */
    public synchronized void show(String initial, List<String> supportedLevels,
            boolean withUltracode, Consumer<String> onResult) {
        List<String> levels = supportedLevels == null || supportedLevels.isEmpty()
            ? EffortHelpers.ORDERED_LEVELS : supportedLevels;
        state = EffortSliderState.opened(
            initial, levels, withUltracode, onResult, System.currentTimeMillis());
        syncAnimation();
        invalidate();
    }

    @Override public boolean isActive() { return state.active(); }

    /**
     * Intercept a key while {@link #isActive}. Sets {@code deliver=false}
     * for any keystroke this dialog consumes (←/→/Enter/Esc/Ctrl+C/Ctrl+D);
     * other keys fall through to whichever component normally gets them.
     *
     * <p>Called from the host {@code WindowListener.onInput}.
     */
    @Override public synchronized void handleKey(KeyStroke key, AtomicBoolean deliver) {
        EffortSliderState current = state;
        if (!current.active()) return;
        KeyType t = key.getKeyType();
        if (t == KeyType.ARROW_LEFT || t == KeyType.ARROW_RIGHT) {
            state = current.moved(t == KeyType.ARROW_LEFT ? -1 : 1);
            syncAnimation();
            invalidate();
            deliver.set(false);
            return;
        }
        if (t == KeyType.ENTER) {
            Slot slot = current.selectedSlot();
            resolve(slot == null ? null : slot.value());
            deliver.set(false);
            return;
        }
        if (t == KeyType.ESCAPE) {
            resolve(null);
            deliver.set(false);
            return;
        }
        if (t == KeyType.CHARACTER && key.isCtrlDown() && key.getCharacter() != null) {
            char ch = key.getCharacter();
            if (ch == 'c' || ch == 'd') {
                resolve(null);
                deliver.set(false);
            }
        }
    }

    private synchronized void resolve(String level) {
        EffortSliderState current = state;
        if (!current.active()) return;
        Consumer<String> cb = current.onResult();
        hide();
        if (cb != null) cb.accept(level);
    }

    private synchronized void hide() {
        state = state.closed();
        syncAnimation();
        invalidate();
    }

    private void syncAnimation() {
        EffortSliderState current = state;
        boolean wanted = current.animated();
        long period = current.selectedAccent() == Accent.RIPPLE
            ? EffortSliderEffects.RIPPLE_FRAME_MS : EffortSliderEffects.LABEL_FRAME_MS;
        if (wanted && (animation == null || animation.isDone() || animationPeriodMs != period)) {
            if (animation != null) animation.cancel(false);
            animationPeriodMs = period;
            animation = ANIMATION.scheduleAtFixedRate(
                this::invalidate, 0, period, TimeUnit.MILLISECONDS);
        } else if (!wanted && animation != null) {
            animation.cancel(false);
            animation = null;
            animationPeriodMs = 0;
        }
    }

    /**
     * Collapse to zero size while idle so the parent {@link SmartLayout} hands
     * those rows back to {@link MessagePanel}. Same pattern as
     * {@link PermissionDialog#calculatePreferredSize}.
     *
     * <p>Unsynchronized: this runs during layout on the GUI thread and only reads one
     * {@link EffortSliderState} snapshot, so it must not contend with {@link #handleKey}.
     */
    @Override
    public TerminalSize calculatePreferredSize() {
        EffortSliderState s = state;
        if (!s.active()) return new TerminalSize(0, 0);
        TerminalSize parent = super.calculatePreferredSize();
        // Wide enough for the slider plus padding; defer to parent for width
        // when it's larger (so the slider expands to fill the terminal).
        int cols = Math.max(LEFT_PAD * 2 + s.layout().width(), parent.getColumns());
        return new TerminalSize(cols, s.bodyRows());
    }

    /** Suppress focus traversal while idle; matches PermissionDialog. */
    @Override public Interactable nextFocus(Interactable fromThis) {
        return state.active() ? super.nextFocus(fromThis) : null;
    }

    @Override public Interactable previousFocus(Interactable fromThis) {
        return state.active() ? super.previousFocus(fromThis) : null;
    }

    // ──────────────────────────────────────────────────────────────────────
    // Custom-drawn slider body
    // ──────────────────────────────────────────────────────────────────────

    private final class SliderArea extends AbstractComponent<SliderArea> {
        @Override protected ComponentRenderer<SliderArea> createDefaultRenderer() {
            return new SliderRenderer();
        }
    }

    private final class SliderRenderer implements ComponentRenderer<SliderArea> {

        private record RippleStrip(int leftX, int sliderWidth, int inset, int width) {

            static RippleStrip of(int leftX, int sliderWidth, int columns) {
                int total = Math.max(sliderWidth, columns);
                return new RippleStrip(leftX, sliderWidth,
                    Math.max(0, (total - sliderWidth) / 2), total);
            }

            /** Fills out to the full strip from its left edge — for rows anchored at the pad. */
            String fill(String text) {
                return text + " ".repeat(Math.max(0, width - text.length()));
            }

            /** Centres slider-width content in the strip, padding both margins. */
            String lay(String sliderText) {
                return fill(" ".repeat(inset) + sliderText);
            }

            /** Ripple-space column of the strip's first cell. */
            int startCol() {
                return -inset;
            }

            /** Width of the right margin that trails the slider. */
            int trailing() {
                return Math.max(0, width - inset - sliderWidth);
            }
        }

        @Override
        public TerminalSize getPreferredSize(SliderArea c) {
            EffortSliderState s = state;
            return new TerminalSize(LEFT_PAD * 2 + s.layout().width(), s.bodyRows());
        }

        @Override
        public void drawComponent(TextGUIGraphics g, SliderArea c) {
            // One read of the volatile snapshot for the whole frame: every field below came
            // from the same write, so the layout and the selection cannot disagree.
            EffortSliderState s = state;
            if (!s.active()) return;  // calculatePreferredSize collapses us; guard anyway
            g.fill(' ');

            EffortSliderLayout layout = s.layout();
            TerminalSize size = g.getSize();
            int width = layout.width();
            // Centre the slider horizontally — the body component stretches to full
            // terminal width (LinearLayout.Alignment.FILL), so we compute leftX
            // inside drawComponent rather than relying on Panel positioning.
            int leftX = Math.max(LEFT_PAD, (size.getColumns() - width) / 2);
            int marker = s.markerColumn();
            // The ripple washes over the whole strip, but only while ultracode is selected.
            Ripple ripple = s.selectedAccent() == Accent.RIPPLE
                ? new Ripple(marker,
                    EffortSliderEffects.travel(System.currentTimeMillis() - s.openedAtMs()))
                : null;

            g.setForegroundColor(LanternaTheme.divider());
            g.putString(0, DIVIDER_ROW, "─".repeat(Math.max(0, size.getColumns())));

            RippleStrip strip = RippleStrip.of(leftX, width, size.getColumns());
            drawTitle(g, strip, ripple);
            drawFraming(g, strip, ripple);
            drawTrack(g, s, strip, marker, ripple);
            drawLabels(g, s, strip, ripple);
            int y = drawSublabel(g, layout, strip, ripple);
            y = drawNotes(g, s, leftX, y);

            g.setForegroundColor(LanternaTheme.welcomeDim());
            g.disableModifiers(SGR.BOLD);
            g.putString(LEFT_PAD, Math.min(y, size.getRows() - 1),
                "←/→ to adjust · Enter to confirm · Esc to cancel");
        }

        private void drawTitle(TextGUIGraphics g, RippleStrip strip, Ripple ripple) {
            if (ripple != null) {
                // The heading stays anchored at the pad while the wash runs the full width
                // behind it — upstream builds `${Z}Effort${pad}`, not a centred label.
                putRippled(g, strip.leftX(), 1,
                    strip.fill(" ".repeat(LEFT_PAD) + "Effort"),
                    ripple, false, null, strip.startCol());
                return;
            }
            g.setForegroundColor(LanternaTheme.statusCost());
            g.enableModifiers(SGR.BOLD);
            g.putString(LEFT_PAD, 1, "Effort");
            g.disableModifiers(SGR.BOLD);
        }

        private void drawFraming(TextGUIGraphics g, RippleStrip strip, Ripple ripple) {
            int width = strip.sliderWidth();
            String framing = "Faster"
                + " ".repeat(Math.max(0, width - "Faster".length() - "Smarter".length()))
                + "Smarter";
            if (ripple != null) {
                putRippled(g, strip.leftX(), 2, strip.fill(""), ripple, false, null,
                    strip.startCol());
                putRippled(g, strip.leftX(), 3, strip.lay(framing), ripple, false, null,
                    strip.startCol());
                return;
            }
            // Upstream leaves this text uncoloured, so it follows the terminal foreground.
            g.setForegroundColor(TextColor.ANSI.DEFAULT);
            g.disableModifiers(SGR.BOLD);
            g.putString(strip.leftX(), 3, framing);
        }

        private void drawTrack(TextGUIGraphics g, EffortSliderState s, RippleStrip strip,
                int marker, Ripple ripple) {
            int leftX = strip.leftX();
            String track = s.layout().trackChars();
            int accentStart = s.layout().accentStart();
            if (ripple != null) {
                // The track is drawn per-character for the shimmer, so the margins that upstream
                // folds into `${se}${I}` / `${L}${ue}` are washed separately here.
                putRippled(g, leftX, 4, " ".repeat(strip.inset()), ripple, true,
                    EffortSliderEffects.SHIMMER_PEAK, strip.startCol());
                putRippled(g, leftX, 4, " ".repeat(strip.trailing()), ripple, true,
                    EffortSliderEffects.SHIMMER_PEAK, strip.sliderWidth());
            }
            for (int i = 0; i < track.length(); i++) {
                if (i == marker) continue;
                if (ripple != null) {
                    putRippled(g, leftX, 4, String.valueOf(track.charAt(i)), ripple, true,
                        EffortSliderEffects.SHIMMER_PEAK, i);
                    continue;
                }
                g.setForegroundColor(i >= accentStart
                    ? EffortSliderEffects.VIOLET : LanternaTheme.welcomeDim());
                g.putString(leftX + i, 4, String.valueOf(track.charAt(i)));
            }
            g.enableModifiers(SGR.BOLD);
            if (ripple != null) {
                g.setBackgroundColor(EffortSliderEffects.VIOLET);
                g.setForegroundColor(EffortSliderEffects.RIPPLE_TEXT);
            } else {
                g.setForegroundColor(marker >= accentStart
                    ? EffortSliderEffects.VIOLET : TextColor.ANSI.DEFAULT);
            }
            g.putString(leftX + marker, 4, "▲");
            g.disableModifiers(SGR.BOLD);
            g.setBackgroundColor(TextColor.ANSI.DEFAULT);
        }

        private void drawLabels(TextGUIGraphics g, EffortSliderState s, RippleStrip strip,
                Ripple ripple) {
            int leftX = strip.leftX();
            int width = strip.sliderWidth();
            EffortSliderLayout layout = s.layout();
            List<Slot> slots = layout.slots();
            if (ripple != null) {
                // The gaps between labels ripple too, so lay the whole row out in one pass.
                StringBuilder row = new StringBuilder(" ".repeat(width));
                for (int i = 0; i < slots.size(); i++) {
                    String label = slots.get(i).value();
                    int start = layout.labelStarts().get(i);
                    if (start + label.length() <= width) {
                        row.replace(start, start + label.length(), label);
                    }
                }
                putRippled(g, leftX, LABEL_ROW, strip.lay(row.toString()), ripple, true, null,
                    strip.startCol());
            }
            for (int i = 0; i < slots.size(); i++) {
                Slot slot = slots.get(i);
                int x = leftX + layout.labelStarts().get(i);
                if (i == s.selectedIdx()) {
                    drawSelectedLabel(g, x, slot, s.openedAtMs());
                } else if (ripple == null) {
                    drawUnselectedLabel(g, x, slot);
                }
            }
        }

        private void drawUnselectedLabel(TextGUIGraphics g, int x, Slot slot) {
            g.disableModifiers(SGR.BOLD);
            g.setForegroundColor(slot.accent() == Accent.RIPPLE
                ? EffortSliderEffects.VIOLET : LanternaTheme.welcomeDim());
            g.putString(x, LABEL_ROW, slot.value());
        }

        private void drawSelectedLabel(TextGUIGraphics g, int x, Slot slot, long openedAtMs) {
            String text = slot.value();
            long frame = EffortSliderEffects.labelFrame(System.currentTimeMillis() - openedAtMs);
            switch (slot.accent()) {
                case RIPPLE -> {
                    // The only level with a filled background — it reads as a lit button.
                    g.enableModifiers(SGR.BOLD);
                    g.setBackgroundColor(EffortSliderEffects.VIOLET);
                    g.setForegroundColor(EffortSliderEffects.RIPPLE_TEXT);
                    g.putString(x, LABEL_ROW, text);
                    g.setBackgroundColor(TextColor.ANSI.DEFAULT);
                    g.disableModifiers(SGR.BOLD);
                }
                case RAINBOW -> {
                    g.enableModifiers(SGR.BOLD);
                    for (int i = 0; i < text.length(); i++) {
                        g.setForegroundColor(LanternaTheme.rainbow((int) (i + frame)));
                        g.putString(x + i, LABEL_ROW, String.valueOf(text.charAt(i)));
                    }
                    g.disableModifiers(SGR.BOLD);
                }
                case SHIMMER -> {
                    int crest = EffortSliderEffects.shimmerCrest(text.length(), frame);
                    for (int i = 0; i < text.length(); i++) {
                        boolean peak = i == crest;
                        if (peak || i == crest - 1 || i == crest + 1) {
                            g.enableModifiers(SGR.BOLD);
                        } else {
                            g.disableModifiers(SGR.BOLD);
                        }
                        g.setForegroundColor(peak
                            ? EffortSliderEffects.SHIMMER_PEAK : LanternaTheme.acceptPurple());
                        g.putString(x + i, LABEL_ROW, String.valueOf(text.charAt(i)));
                    }
                    g.disableModifiers(SGR.BOLD);
                }
                default -> {
                    g.enableModifiers(SGR.BOLD);
                    g.setForegroundColor(accentColor(slot.accent()));
                    g.putString(x, LABEL_ROW, text);
                    g.disableModifiers(SGR.BOLD);
                }
            }
        }

        private int drawSublabel(TextGUIGraphics g, EffortSliderLayout layout, RippleStrip strip,
                Ripple ripple) {
            if (layout.sublabelText() == null) return LABEL_ROW + 2;
            int y = LABEL_ROW + 1;
            int start = layout.sublabelStart();
            if (ripple != null) {
                putRippled(g, strip.leftX(), y,
                    strip.lay(" ".repeat(start) + layout.sublabelText()),
                    ripple, true, null, strip.startCol());
            } else {
                g.disableModifiers(SGR.BOLD);
                g.setForegroundColor(LanternaTheme.welcomeDim());
                g.putString(strip.leftX() + start, y, layout.sublabelText());
            }
            return y + 2;
        }

        private int drawNotes(TextGUIGraphics g, EffortSliderState s, int leftX, int y) {
            g.disableModifiers(SGR.BOLD);
            g.setForegroundColor(LanternaTheme.welcomeDim());
            String note = s.costNote();
            if (note != null) {
                wrapAndDraw(g, note, s.layout().width(), leftX, y);
                y += NOTE_ROWS + 1;
            }
            return y;
        }

        private TextColor accentColor(Accent accent) {
            return switch (accent) {
                case WARNING -> LanternaTheme.toolWarning();
                case SUCCESS -> LanternaTheme.toolSuccess();
                case PERMISSION -> LanternaTheme.permission();
                case SHIMMER -> LanternaTheme.acceptPurple();
                case RIPPLE -> EffortSliderEffects.VIOLET;
                default -> LanternaTheme.welcomeDim();
            };
        }

        private void putRippled(TextGUIGraphics g, int leftX, int y, String text,
                Ripple ripple, boolean dim, TextColor coveredColor, int startCol) {
            int rippleRow = y - HEADER_ROWS;
            g.disableModifiers(SGR.BOLD);
            for (int i = 0; i < text.length(); i++) {
                int col = startCol + i;
                int stop = EffortSliderEffects.rampIndex(
                    EffortSliderEffects.distance(col, rippleRow, ripple.originCol()),
                    ripple.travel());
                if (stop < 0) {
                    g.setBackgroundColor(TextColor.ANSI.DEFAULT);
                    g.setForegroundColor(
                        dim ? LanternaTheme.welcomeDim() : TextColor.ANSI.DEFAULT);
                } else {
                    g.setBackgroundColor(EffortSliderEffects.RIPPLE_RAMP.get(stop));
                    g.setForegroundColor(coveredColor != null
                        ? coveredColor : EffortSliderEffects.RIPPLE_TEXT);
                }
                g.putString(leftX + col, y, String.valueOf(text.charAt(i)));
            }
            g.setBackgroundColor(TextColor.ANSI.DEFAULT);
        }

        private void wrapAndDraw(TextGUIGraphics g, String text, int width, int x, int y) {
            String[] words = text.split("\\s+");
            StringBuilder line = new StringBuilder();
            int row = 0;
            for (String w : words) {
                int needed = line.length() + (line.isEmpty() ? 0 : 1) + w.length();
                if (needed > width && !line.isEmpty()) {
                    g.putString(x, y + row, line.toString());
                    row++;
                    if (row >= NOTE_ROWS) return;
                    line.setLength(0);
                }
                if (!line.isEmpty()) line.append(' ');
                line.append(w);
            }
            // row < NOTE_ROWS here by construction — the loop returns early on overflow.
            if (!line.isEmpty()) {
                g.putString(x, y + row, line.toString());
            }
        }
    }

    private record Ripple(int originCol, double travel) {}
}

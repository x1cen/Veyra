package org.telegram.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.TypefaceSpan;

import java.util.Calendar;

// Veyra: small, dependency-free chart views for the Action Log's Stats tab.
public final class VeyraStatsViews {

    private VeyraStatsViews() {
    }

    public interface ValueFormatter {
        String format(int value);
    }

    private static int dp(float v) {
        return AndroidUtilities.dp(v);
    }

    static GradientDrawable card(int color, float radius) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(radius));
        bg.setColor(color);
        return bg;
    }

    // A white rounded card with a title, an optional subtitle and a content view.
    public static LinearLayout chartCard(Context context, String title, String subtitle, View content) {
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(card(Theme.getColor(Theme.key_windowBackgroundWhite), 14));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));

        TextView titleView = new TextView(context);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        titleView.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        titleView.setText(title);
        card.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (!TextUtils.isEmpty(subtitle)) {
            TextView sub = new TextView(context);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            sub.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            sub.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            sub.setText(subtitle);
            card.addView(sub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
        }
        card.addView(content, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 0));
        return card;
    }

    // A row of colored dots with series names.
    public static View legend(Context context, String[] names, int[] colors) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        for (int i = 0; i < names.length; i++) {
            TextView v = new TextView(context);
            v.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            v.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            SpannableStringBuilder sb = new SpannableStringBuilder("● ");
            sb.setSpan(new ForegroundColorSpan(colors[i]), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append(names[i]);
            v.setText(sb);
            row.addView(v, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 14, 0));
        }
        return row;
    }

    // ---- KPI tiles ----

    // Two tiles per row. Each: big value, label, small detail line.
    public static final class KpiGrid extends LinearLayout {
        private LinearLayout currentRow;

        public KpiGrid(Context context) {
            super(context);
            setOrientation(VERTICAL);
        }

        public void add(String value, String label, String detail, int accent) {
            if (currentRow == null || currentRow.getChildCount() >= 2) {
                currentRow = new LinearLayout(getContext());
                currentRow.setOrientation(HORIZONTAL);
                addView(currentRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, getChildCount() == 0 ? 0 : 10, 0, 0));
            }
            boolean first = currentRow.getChildCount() == 0;
            TextView tile = new TextView(getContext());
            tile.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            tile.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            tile.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            tile.setPadding(dp(14), dp(12), dp(14), dp(12));
            tile.setLineSpacing(dp(1), 1f);
            tile.setBackground(card(Theme.getColor(Theme.key_windowBackgroundWhite), 14));

            SpannableStringBuilder sb = new SpannableStringBuilder(value);
            sb.setSpan(new TypefaceSpan(AndroidUtilities.bold()), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new RelativeSizeSpan(1.55f), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new ForegroundColorSpan(accent), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append('\n');
            int start = sb.length();
            sb.append(label);
            sb.setSpan(new ForegroundColorSpan(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText)), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new TypefaceSpan(AndroidUtilities.bold()), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (!TextUtils.isEmpty(detail)) {
                sb.append('\n').append(detail);
            }
            tile.setText(sb);
            currentRow.addView(tile, LayoutHelper.createLinear(0, LayoutHelper.MATCH_PARENT, 1f, first ? 0 : 5, 0, first ? 5 : 0, 0));
        }

        // An odd last tile gets an empty partner so it keeps half the width.
        public void finish() {
            if (currentRow != null && currentRow.getChildCount() == 1) {
                View spacer = new View(getContext());
                currentRow.addView(spacer, LayoutHelper.createLinear(0, 1, 1f, 5, 0, 0, 0));
            }
        }
    }

    // ---- bar chart ----

    // Stacked bars, one per bucket. Tap a bar to see its values.
    public static final class BarChartView extends View {
        private static final int CHART_HEIGHT = 150;
        private static final int LABELS_HEIGHT = 22;
        private static final int TOOLTIP_HEIGHT = 26;

        private String[] labels = new String[0];
        private int[][] series = new int[0][];
        private int[] colors = new int[0];
        private String[] names = new String[0];
        private ValueFormatter formatter = String::valueOf;
        private int max = 1;
        private int selected = -1;

        private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint labelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint tipPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tipBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        public BarChartView(Context context) {
            super(context);
            labelPaint.setTextSize(dp(11));
            tipPaint.setTextSize(dp(12));
            tipPaint.setTypeface(AndroidUtilities.bold());
            gridPaint.setStrokeWidth(Math.max(1, dp(0.5f)));
        }

        public void set(String[] labels, int[][] series, int[] colors, String[] names, ValueFormatter formatter) {
            this.labels = labels;
            this.series = series;
            this.colors = colors;
            this.names = names;
            if (formatter != null) this.formatter = formatter;
            max = 1;
            for (int i = 0; i < labels.length; i++) {
                max = Math.max(max, total(i));
            }
            selected = -1;
            invalidate();
        }

        private int total(int index) {
            int sum = 0;
            for (int[] s : series) {
                if (index < s.length) sum += s[index];
            }
            return sum;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), dp(TOOLTIP_HEIGHT + CHART_HEIGHT + LABELS_HEIGHT));
        }

        private float barLeft(int i, float slot) {
            int pos = LocaleController.isRTL ? labels.length - 1 - i : i;
            return pos * slot;
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (labels.length == 0) {
                return false;
            }
            if (event.getAction() == MotionEvent.ACTION_DOWN || event.getAction() == MotionEvent.ACTION_MOVE) {
                getParent().requestDisallowInterceptTouchEvent(true);
                float slot = getWidth() / (float) labels.length;
                int pos = (int) Math.max(0, Math.min(labels.length - 1, event.getX() / slot));
                int index = LocaleController.isRTL ? labels.length - 1 - pos : pos;
                if (index != selected) {
                    selected = index;
                    invalidate();
                }
                return true;
            }
            if (event.getAction() == MotionEvent.ACTION_UP || event.getAction() == MotionEvent.ACTION_CANCEL) {
                getParent().requestDisallowInterceptTouchEvent(false);
                return true;
            }
            return super.onTouchEvent(event);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            float top = dp(TOOLTIP_HEIGHT);
            float bottom = top + dp(CHART_HEIGHT);
            float width = getWidth();
            int n = labels.length;

            // Grid: baseline and two lines, with the top value.
            gridPaint.setColor(Theme.multAlpha(gray, 0.25f));
            for (int i = 0; i <= 2; i++) {
                float y = bottom - (bottom - top) * i / 2f;
                canvas.drawLine(0, y, width, y, gridPaint);
            }
            labelPaint.setColor(gray);
            String maxText = formatter.format(max);
            float maxX = LocaleController.isRTL ? width - labelPaint.measureText(maxText) : 0;
            canvas.drawText(maxText, maxX, top - dp(4), labelPaint);

            if (n == 0) {
                return;
            }
            float slot = width / n;
            float barWidth = Math.max(dp(1), slot * (n > 60 ? 0.8f : 0.66f));
            float radius = Math.min(dp(3), barWidth / 2);
            float chartHeight = bottom - top - dp(16); // headroom for the top label
            for (int i = 0; i < n; i++) {
                float x = barLeft(i, slot) + (slot - barWidth) / 2;
                float y = bottom;
                boolean dim = selected >= 0 && selected != i;
                for (int s = 0; s < series.length; s++) {
                    int v = i < series[s].length ? series[s][i] : 0;
                    if (v <= 0) continue;
                    float h = Math.max(dp(1.5f), chartHeight * v / max);
                    barPaint.setColor(dim ? Theme.multAlpha(colors[s], 0.35f) : colors[s]);
                    rect.set(x, y - h, x + barWidth, y);
                    boolean topmost = true;
                    for (int t = s + 1; t < series.length; t++) {
                        if (i < series[t].length && series[t][i] > 0) {
                            topmost = false;
                            break;
                        }
                    }
                    if (topmost && radius > 0 && h > radius) {
                        canvas.drawRoundRect(rect, radius, radius, barPaint);
                        canvas.drawRect(x, y - h + radius, x + barWidth, y, barPaint);
                    } else {
                        canvas.drawRect(rect, barPaint);
                    }
                    y -= h;
                }
            }

            // Labels: every step-th bucket, about one per 64dp.
            int step = Math.max(1, (int) Math.ceil(n / Math.max(1f, width / dp(64))));
            for (int i = 0; i < n; i += step) {
                drawLabel(canvas, i, slot, bottom);
            }

            if (selected >= 0 && selected < n) {
                drawTooltip(canvas, selected, slot, black);
            }
        }

        private void drawLabel(Canvas canvas, int i, float slot, float bottom) {
            String text = labels[i];
            if (text == null) return;
            float w = labelPaint.measureText(text);
            float cx = barLeft(i, slot) + slot / 2;
            float x = Math.max(0, Math.min(getWidth() - w, cx - w / 2));
            canvas.drawText(text, x, bottom + dp(15), labelPaint);
        }

        private void drawTooltip(Canvas canvas, int i, float slot, int textColor) {
            StringBuilder sb = new StringBuilder();
            sb.append(labels[i]).append(":  ");
            for (int s = 0; s < series.length; s++) {
                if (s > 0) sb.append("  ·  ");
                if (names.length > s && names[s] != null && series.length > 1) sb.append(names[s]).append(' ');
                sb.append(formatter.format(i < series[s].length ? series[s][i] : 0));
            }
            String text = TextUtils.ellipsize(sb.toString(), tipPaint, getWidth() - dp(16), TextUtils.TruncateAt.END).toString();
            float w = tipPaint.measureText(text) + dp(16);
            float cx = barLeft(i, slot) + slot / 2;
            float left = Math.max(0, Math.min(getWidth() - w, cx - w / 2));
            rect.set(left, 0, left + w, dp(TOOLTIP_HEIGHT - 4));
            tipBg.setColor(Theme.multAlpha(textColor, 0.08f));
            canvas.drawRoundRect(rect, dp(8), dp(8), tipBg);
            tipPaint.setColor(textColor);
            canvas.drawText(text, left + dp(8), dp(15), tipPaint);
        }
    }

    // ---- weekday x hour heatmap ----

    public static final class HeatmapView extends View {
        private static final int LABEL_WIDTH = 34;
        private static final int TOOLTIP_HEIGHT = 26;

        private int[][] values = new int[7][24];
        private int color;
        private int max = 1;
        private int selectedDay = -1;
        private int selectedHour = -1;
        private String unit = "messages";
        private final String[] dayNames = new String[7];

        private final Paint cellPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint labelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint tipPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tipBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        public HeatmapView(Context context) {
            super(context);
            labelPaint.setTextSize(dp(11));
            tipPaint.setTextSize(dp(12));
            tipPaint.setTypeface(AndroidUtilities.bold());
            Calendar c = Calendar.getInstance();
            int first = c.getFirstDayOfWeek();
            for (int i = 0; i < 7; i++) {
                c.set(Calendar.DAY_OF_WEEK, (first - 1 + i) % 7 + 1);
                dayNames[i] = LocaleController.getInstance().getFormatterWeek().format(c.getTimeInMillis());
            }
        }

        public void set(int[][] values, int color, String unit) {
            this.values = values;
            this.color = color;
            this.unit = unit;
            max = 1;
            for (int[] row : values) for (int v : row) max = Math.max(max, v);
            selectedDay = selectedHour = -1;
            invalidate();
        }

        private float cellSize() {
            return (getWidth() - dp(LABEL_WIDTH)) / 24f;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            float cell = (width - dp(LABEL_WIDTH)) / 24f;
            setMeasuredDimension(width, (int) (dp(TOOLTIP_HEIGHT) + cell * 7 + dp(20)));
        }

        private float cellLeft(int hour, float cell) {
            return LocaleController.isRTL ? (23 - hour) * cell : dp(LABEL_WIDTH) + hour * cell;
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getAction();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                getParent().requestDisallowInterceptTouchEvent(true);
                float cell = cellSize();
                float gridX = LocaleController.isRTL ? event.getX() : event.getX() - dp(LABEL_WIDTH);
                int col = (int) Math.floor(gridX / cell);
                int hour = LocaleController.isRTL ? 23 - col : col;
                int day = (int) Math.floor((event.getY() - dp(TOOLTIP_HEIGHT)) / cell);
                if (hour >= 0 && hour < 24 && day >= 0 && day < 7) {
                    if (hour != selectedHour || day != selectedDay) {
                        selectedHour = hour;
                        selectedDay = day;
                        invalidate();
                    }
                }
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                getParent().requestDisallowInterceptTouchEvent(false);
                return true;
            }
            return super.onTouchEvent(event);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            float cell = cellSize();
            float top = dp(TOOLTIP_HEIGHT);
            float gap = Math.max(1, dp(1.5f));
            float r = Math.min(dp(3), cell / 4);
            labelPaint.setColor(gray);
            for (int d = 0; d < 7; d++) {
                float y = top + d * cell;
                String name = dayNames[d];
                float lx = LocaleController.isRTL ? getWidth() - dp(LABEL_WIDTH) + dp(6) : 0;
                canvas.drawText(name, lx, y + cell / 2 + dp(4), labelPaint);
                for (int h = 0; h < 24; h++) {
                    int v = values[d][h];
                    float a = v <= 0 ? 0.06f : 0.18f + 0.82f * v / max;
                    boolean sel = d == selectedDay && h == selectedHour;
                    cellPaint.setColor(v <= 0 ? Theme.multAlpha(gray, sel ? 0.3f : 0.12f) : Theme.multAlpha(color, sel ? 1f : a));
                    float x = cellLeft(h, cell);
                    rect.set(x + gap / 2, y + gap / 2, x + cell - gap / 2, y + cell - gap / 2);
                    canvas.drawRoundRect(rect, r, r, cellPaint);
                }
            }
            float labelsY = top + 7 * cell + dp(15);
            for (int h = 0; h < 24; h += 6) {
                String text = String.valueOf(h);
                float x = cellLeft(h, cell);
                if (LocaleController.isRTL) x += cell - labelPaint.measureText(text);
                canvas.drawText(text, x, labelsY, labelPaint);
            }
            if (selectedDay >= 0) {
                int v = values[selectedDay][selectedHour];
                String text = dayNames[selectedDay] + "  " + String.format(java.util.Locale.US, "%02d:00–%02d:00", selectedHour, (selectedHour + 1) % 24) + ":  " + v + " " + unit;
                float w = tipPaint.measureText(text) + dp(16);
                float cx = cellLeft(selectedHour, cell) + cell / 2;
                float left = Math.max(0, Math.min(getWidth() - w, cx - w / 2));
                rect.set(left, 0, left + w, dp(TOOLTIP_HEIGHT - 4));
                tipBg.setColor(Theme.multAlpha(black, 0.08f));
                canvas.drawRoundRect(rect, dp(8), dp(8), tipBg);
                tipPaint.setColor(black);
                canvas.drawText(text, left + dp(8), dp(15), tipPaint);
            }
        }
    }

    // ---- horizontal chips (period presets) ----

    public static final class ChipsRow extends android.widget.HorizontalScrollView {
        public interface OnChip {
            void onChip(int id);
        }

        private final LinearLayout layout;

        public ChipsRow(Context context) {
            super(context);
            setHorizontalScrollBarEnabled(false);
            layout = new LinearLayout(context);
            layout.setOrientation(LinearLayout.HORIZONTAL);
            layout.setPadding(dp(12), 0, dp(12), 0);
            addView(layout, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        }

        public void set(int[] ids, String[] titles, int selected, OnChip onChip) {
            layout.removeAllViews();
            int accent = Theme.getColor(Theme.key_featuredStickers_addButton);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            for (int i = 0; i < ids.length; i++) {
                final int id = ids[i];
                boolean on = id == selected;
                TextView chip = new TextView(getContext());
                chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
                chip.setTypeface(on ? AndroidUtilities.bold() : null);
                chip.setTextColor(on ? 0xFFFFFFFF : Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
                chip.setGravity(Gravity.CENTER);
                chip.setPadding(dp(14), 0, dp(14), 0);
                chip.setSingleLine(true);
                chip.setText(titles[i]);
                chip.setBackground(card(on ? accent : Theme.multAlpha(gray, 0.12f), 16));
                chip.setOnClickListener(v -> onChip.onChip(id));
                layout.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 32, 4, 0, 4, 0));
            }
        }
    }
}

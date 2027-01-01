package org.telegram.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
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
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.ScaleStateListAnimator;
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

    // Section header for grouping KPI tiles and charts cleanly.
    public static LinearLayout sectionHeader(Context context, String title, String badge) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        boolean rtl = LocaleController.isRTL;

        TextView titleView = new TextView(context);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader));
        titleView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
        titleView.setText(title);

        TextView badgeView = null;
        if (!TextUtils.isEmpty(badge)) {
            badgeView = new TextView(context);
            badgeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
            badgeView.setTypeface(AndroidUtilities.bold());
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            badgeView.setTextColor(gray);
            badgeView.setBackground(card(Theme.multAlpha(gray, 0.12f), 10));
            badgeView.setPadding(dp(8), dp(2), dp(8), dp(2));
            badgeView.setSingleLine(true);
            badgeView.setText(badge);
        }

        if (rtl && badgeView != null) {
            row.addView(badgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
            row.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        } else {
            row.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            if (badgeView != null) {
                row.addView(badgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));
            }
        }
        return row;
    }

    // Tinted alert banner card with icon badge, explanation and optional pill action button.
    public static LinearLayout alertBanner(Context context, int accent, int iconRes, String title, String subtitle,
                                           String actionLabel, Runnable onAction) {
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = card(Theme.multAlpha(accent, 0.10f), 14);
        bg.setStroke(Math.max(1, dp(1)), Theme.multAlpha(accent, 0.24f));
        card.setBackground(bg);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));

        boolean rtl = LocaleController.isRTL;
        LinearLayout top = new LinearLayout(context);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        ImageView iconView = new ImageView(context);
        GradientDrawable iconBg = new GradientDrawable();
        iconBg.setShape(GradientDrawable.OVAL);
        iconBg.setColor(Theme.multAlpha(accent, 0.18f));
        iconView.setBackground(iconBg);
        iconView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iconView.setPadding(dp(7), dp(7), dp(7), dp(7));
        iconView.setImageResource(iconRes);
        iconView.setColorFilter(accent, PorterDuff.Mode.SRC_IN);

        LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);

        TextView titleView = new TextView(context);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        titleView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
        titleView.setText(title);
        texts.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (!TextUtils.isEmpty(subtitle)) {
            TextView subView = new TextView(context);
            subView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            subView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            subView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            subView.setLineSpacing(dp(1), 1f);
            subView.setText(subtitle);
            texts.addView(subView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
        }

        if (rtl) {
            top.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 12, 0));
            top.addView(iconView, LayoutHelper.createLinear(34, 34));
        } else {
            top.addView(iconView, LayoutHelper.createLinear(34, 34, 0, 0, 12, 0));
            top.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        }
        card.addView(top, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (!TextUtils.isEmpty(actionLabel) && onAction != null) {
            TextView btn = new TextView(context);
            btn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            btn.setTypeface(AndroidUtilities.bold());
            btn.setTextColor(0xFFFFFFFF);
            btn.setGravity(Gravity.CENTER);
            btn.setPadding(dp(14), dp(7), dp(14), dp(7));
            btn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(16), accent, Theme.multAlpha(0xFF000000, 0.16f)));
            btn.setText(actionLabel);
            btn.setOnClickListener(v -> onAction.run());
            ScaleStateListAnimator.apply(btn, 0.03f, 1.3f);
            card.addView(btn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    rtl ? Gravity.RIGHT : Gravity.LEFT, rtl ? 0 : 46, 10, rtl ? 46 : 0, 0));
        }
        return card;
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

    // A wrapping row of colored dots with series names (stays aligned cleanly in RTL and never clips).
    public static View legend(Context context, String[] names, int[] colors) {
        LegendFlow flow = new LegendFlow(context);
        for (int i = 0; i < names.length; i++) {
            TextView v = new TextView(context);
            v.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            v.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            SpannableStringBuilder sb = new SpannableStringBuilder("● ");
            sb.setSpan(new ForegroundColorSpan(colors[i]), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append(names[i]);
            v.setText(sb);
            flow.addView(v);
        }
        return flow;
    }

    private static final class LegendFlow extends android.view.ViewGroup {
        private final int hGap = dp(14);
        private final int vGap = dp(4);

        LegendFlow(Context context) {
            super(context);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            int x = 0, y = 0, lineH = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i);
                c.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                int cw = c.getMeasuredWidth();
                if (x > 0 && x + cw > width) {
                    x = 0;
                    y += lineH + vGap;
                    lineH = 0;
                }
                x += cw + hGap;
                lineH = Math.max(lineH, c.getMeasuredHeight());
            }
            setMeasuredDimension(width, getChildCount() == 0 ? 0 : y + lineH);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int width = r - l;
            boolean rtl = LocaleController.isRTL;
            int x = 0, y = 0, lineH = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i);
                int cw = c.getMeasuredWidth();
                int ch = c.getMeasuredHeight();
                if (x > 0 && x + cw > width) {
                    x = 0;
                    y += lineH + vGap;
                    lineH = 0;
                }
                int left = rtl ? width - x - cw : x;
                c.layout(left, y, left + cw, y + ch);
                x += cw + hGap;
                lineH = Math.max(lineH, ch);
            }
        }
    }

    // ---- KPI tiles ----

    // Two tiles per row. Each: big value, label, small detail line, optional click action.
    public static final class KpiGrid extends LinearLayout {
        private LinearLayout currentRow;
        private int count;

        public KpiGrid(Context context) {
            super(context);
            setOrientation(VERTICAL);
        }

        public boolean isEmpty() {
            return count == 0;
        }

        public void add(String value, String label, String detail, int accent) {
            add(value, label, detail, accent, null);
        }

        public void add(String value, String label, String detail, int accent, Runnable onClick) {
            count++;
            if (currentRow == null || currentRow.getChildCount() >= 2) {
                currentRow = new LinearLayout(getContext());
                currentRow.setOrientation(HORIZONTAL);
                addView(currentRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, getChildCount() == 0 ? 0 : 10, 0, 0));
            }
            boolean first = currentRow.getChildCount() == 0;
            int bgColor = Theme.getColor(Theme.key_windowBackgroundWhite);
            TextView tile = new TextView(getContext());
            tile.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            tile.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            tile.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            tile.setPadding(dp(14), dp(12), dp(14), dp(12));
            tile.setLineSpacing(dp(1), 1f);
            if (onClick != null) {
                tile.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(14), bgColor, Theme.multAlpha(accent, 0.14f)));
                tile.setOnClickListener(v -> onClick.run());
                ScaleStateListAnimator.apply(tile, 0.02f, 1.2f);
            } else {
                tile.setBackground(card(bgColor, 14));
            }

            SpannableStringBuilder sb = new SpannableStringBuilder(value);
            sb.setSpan(new TypefaceSpan(AndroidUtilities.bold()), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new RelativeSizeSpan(1.55f), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new ForegroundColorSpan(accent), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append('\n');
            int start = sb.length();
            sb.append(label);
            sb.setSpan(new ForegroundColorSpan(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText)), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new TypefaceSpan(AndroidUtilities.bold()), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (onClick != null) {
                int arrowStart = sb.length();
                sb.append(LocaleController.isRTL ? " ‹" : " ›");
                sb.setSpan(new ForegroundColorSpan(accent), arrowStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new TypefaceSpan(AndroidUtilities.bold()), arrowStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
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

    // Stacked bars, one per bucket. Tap a bar or drag horizontally to read its values.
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
        private boolean showAverage;
        private float average;

        private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint avgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint labelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint tipPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tipBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final android.graphics.Path topBarPath = new android.graphics.Path();
        private final float[] topRadii = new float[8];
        private float downX, downY;
        private boolean scrubbing;

        public BarChartView(Context context) {
            super(context);
            labelPaint.setTextSize(dp(11));
            tipPaint.setTextSize(dp(12));
            tipPaint.setTypeface(AndroidUtilities.bold());
            gridPaint.setStrokeWidth(Math.max(1, dp(0.5f)));
            avgPaint.setStyle(Paint.Style.STROKE);
            avgPaint.setStrokeWidth(dp(1.2f));
            avgPaint.setPathEffect(new android.graphics.DashPathEffect(new float[]{dp(4), dp(3)}, 0));
        }

        // A dashed line at the average of the bars' totals, labelled "avg".
        public BarChartView withAverage() {
            showAverage = true;
            invalidate();
            return this;
        }

        public void set(String[] labels, int[][] series, int[] colors, String[] names, ValueFormatter formatter) {
            this.labels = labels;
            this.series = series;
            this.colors = colors;
            this.names = names;
            if (formatter != null) this.formatter = formatter;
            max = 1;
            long sum = 0;
            for (int i = 0; i < labels.length; i++) {
                max = Math.max(max, total(i));
                sum += total(i);
            }
            average = labels.length > 0 ? sum / (float) labels.length : 0;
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

        private void selectAtX(float x) {
            float slot = getWidth() / (float) labels.length;
            int pos = (int) Math.max(0, Math.min(labels.length - 1, x / slot));
            int index = LocaleController.isRTL ? labels.length - 1 - pos : pos;
            if (index != selected) {
                selected = index;
                invalidate();
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (labels.length == 0) {
                return false;
            }
            int action = event.getActionMasked();
            float slop = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
            if (action == MotionEvent.ACTION_DOWN) {
                downX = event.getX();
                downY = event.getY();
                scrubbing = false;
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                float dx = Math.abs(event.getX() - downX);
                float dy = Math.abs(event.getY() - downY);
                if (!scrubbing) {
                    if (dx > slop && dx > dy * 1.15f) {
                        scrubbing = true;
                        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                    } else if (dy > slop) {
                        return false;
                    } else {
                        return true;
                    }
                }
                selectAtX(event.getX());
                return true;
            }
            if (action == MotionEvent.ACTION_UP) {
                if (scrubbing) {
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                    scrubbing = false;
                } else if (Math.abs(event.getX() - downX) <= slop && Math.abs(event.getY() - downY) <= slop) {
                    selectAtX(event.getX());
                }
                return true;
            }
            if (action == MotionEvent.ACTION_CANCEL) {
                if (scrubbing && getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                scrubbing = false;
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
            float minTopY = bottom - chartHeight;
            for (int i = 0; i < n; i++) {
                float x = barLeft(i, slot) + (slot - barWidth) / 2;
                float y = bottom;
                boolean dim = selected >= 0 && selected != i;
                for (int s = 0; s < series.length; s++) {
                    int v = i < series[s].length ? series[s][i] : 0;
                    if (v <= 0) continue;
                    float h = Math.max(dp(1.5f), chartHeight * v / max);
                    float nextY = Math.max(minTopY, y - h);
                    float actualH = y - nextY;
                    if (actualH <= 0f) continue;
                    barPaint.setColor(dim ? Theme.multAlpha(colors[s], 0.35f) : colors[s]);
                    rect.set(x, nextY, x + barWidth, y);
                    boolean topmost = true;
                    for (int t = s + 1; t < series.length; t++) {
                        if (i < series[t].length && series[t][i] > 0) {
                            topmost = false;
                            break;
                        }
                    }
                    if (topmost && radius > 0 && actualH > radius) {
                        topRadii[0] = topRadii[1] = topRadii[2] = topRadii[3] = radius;
                        topRadii[4] = topRadii[5] = topRadii[6] = topRadii[7] = 0f;
                        topBarPath.rewind();
                        topBarPath.addRoundRect(rect, topRadii, android.graphics.Path.Direction.CW);
                        canvas.drawPath(topBarPath, barPaint);
                    } else {
                        canvas.drawRect(rect, barPaint);
                    }
                    y = nextY;
                }
            }

            if (showAverage && average > 0 && n > 2) {
                float y = bottom - chartHeight * average / max;
                avgPaint.setColor(Theme.multAlpha(black, 0.55f));
                canvas.drawLine(0, y, width, y, avgPaint);
                String avg = "avg " + (average >= 10 ? formatter.format(Math.round(average)) : String.format(java.util.Locale.US, "%.1f", average));
                float tw = labelPaint.measureText(avg);
                float tx = LocaleController.isRTL ? 0 : width - tw;
                tipBg.setColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                rect.set(tx - dp(3), y - dp(14), tx + tw + dp(3), y - dp(2));
                canvas.drawRoundRect(rect, dp(4), dp(4), tipBg);
                labelPaint.setColor(black);
                canvas.drawText(avg, tx, y - dp(4), labelPaint);
                labelPaint.setColor(gray);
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
        private static final int TOOLTIP_HEIGHT = 26;

        private int[][] values = new int[7][24];
        private int color;
        private int max = 1;
        private int selectedDay = -1;
        private int selectedHour = -1;
        private String unit = "messages";
        private final String[] dayNames = new String[7];
        private float labelWidthPx;

        private final Paint cellPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint labelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint tipPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tipBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private float downX, downY;
        private boolean scrubbing;

        public HeatmapView(Context context) {
            super(context);
            labelPaint.setTextSize(dp(11));
            tipPaint.setTextSize(dp(12));
            tipPaint.setTypeface(AndroidUtilities.bold());
            Calendar c = Calendar.getInstance();
            int first = c.getFirstDayOfWeek();
            float maxW = 0;
            for (int i = 0; i < 7; i++) {
                c.set(Calendar.DAY_OF_WEEK, (first - 1 + i) % 7 + 1);
                dayNames[i] = LocaleController.getInstance().getFormatterWeek().format(c.getTimeInMillis());
                maxW = Math.max(maxW, labelPaint.measureText(dayNames[i]));
            }
            labelWidthPx = Math.max(dp(34), Math.min(dp(56), maxW + dp(8)));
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
            return (getWidth() - labelWidthPx) / 24f;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            float cell = (width - labelWidthPx) / 24f;
            setMeasuredDimension(width, (int) (dp(TOOLTIP_HEIGHT) + cell * 7 + dp(20)));
        }

        private float cellLeft(int hour, float cell) {
            return LocaleController.isRTL ? (23 - hour) * cell : labelWidthPx + hour * cell;
        }

        private void selectAt(float x, float y) {
            float cell = cellSize();
            float gridX = LocaleController.isRTL ? x : x - labelWidthPx;
            int col = (int) Math.floor(gridX / cell);
            int hour = LocaleController.isRTL ? 23 - col : col;
            int day = (int) Math.floor((y - dp(TOOLTIP_HEIGHT)) / cell);
            if (hour >= 0 && hour < 24 && day >= 0 && day < 7) {
                if (hour != selectedHour || day != selectedDay) {
                    selectedHour = hour;
                    selectedDay = day;
                    invalidate();
                }
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            float slop = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
            if (action == MotionEvent.ACTION_DOWN) {
                downX = event.getX();
                downY = event.getY();
                scrubbing = false;
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                float dx = Math.abs(event.getX() - downX);
                float dy = Math.abs(event.getY() - downY);
                if (!scrubbing) {
                    if (dx > slop && dx > dy * 1.15f) {
                        scrubbing = true;
                        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                    } else if (dy > slop) {
                        return false;
                    } else {
                        return true;
                    }
                }
                selectAt(event.getX(), event.getY());
                return true;
            }
            if (action == MotionEvent.ACTION_UP) {
                if (scrubbing) {
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                    scrubbing = false;
                } else if (Math.abs(event.getX() - downX) <= slop && Math.abs(event.getY() - downY) <= slop) {
                    selectAt(event.getX(), event.getY());
                }
                return true;
            }
            if (action == MotionEvent.ACTION_CANCEL) {
                if (scrubbing && getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                scrubbing = false;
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
                String name = TextUtils.ellipsize(dayNames[d], labelPaint, labelWidthPx - dp(6), TextUtils.TruncateAt.END).toString();
                float lx = LocaleController.isRTL ? getWidth() - labelWidthPx + dp(6) : 0;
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
                float cx = cellLeft(selectedHour, cell) + cell / 2;
                drawTip(canvas, text, cx, getWidth(), tipPaint, tipBg, rect, black);
            }
        }
    }

    // ---- tooltip shared by the new charts ----

    static void drawTip(Canvas canvas, String text, float cx, float viewWidth, TextPaint paint, Paint bg, RectF rect, int textColor) {
        text = TextUtils.ellipsize(text, paint, viewWidth - dp(16), TextUtils.TruncateAt.END).toString();
        float w = paint.measureText(text) + dp(16);
        float left = Math.max(0, Math.min(viewWidth - w, cx - w / 2));
        rect.set(left, 0, left + w, dp(22));
        bg.setColor(Theme.multAlpha(textColor, 0.08f));
        canvas.drawRoundRect(rect, dp(8), dp(8), bg);
        paint.setColor(textColor);
        canvas.drawText(text, left + dp(8), dp(15), paint);
    }

    // ---- donut ----

    // A ring split by share, the total (or the tapped part) in the middle, and a legend with values and
    // percentages beside it. Tap a part or its legend row to see it in the middle.
    public static final class DonutView extends View {
        private static final int ROW = 26;

        private String[] names = new String[0];
        private int[] values = new int[0];
        private int[] colors = new int[0];
        private String centerValue = "";
        private String centerLabel = "";
        private ValueFormatter formatter = String::valueOf;
        private int total;
        private int selected = -1;

        private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint valuePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint smallPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint rowPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint rowValuePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        public DonutView(Context context) {
            super(context);
            arcPaint.setStyle(Paint.Style.STROKE);
            valuePaint.setTypeface(AndroidUtilities.bold());
            valuePaint.setTextSize(dp(20));
            valuePaint.setTextAlign(Paint.Align.CENTER);
            smallPaint.setTextSize(dp(11));
            smallPaint.setTextAlign(Paint.Align.CENTER);
            rowPaint.setTextSize(dp(13));
            rowValuePaint.setTextSize(dp(13));
            rowValuePaint.setTypeface(AndroidUtilities.bold());
        }

        // Parts with 0 are left out.
        public void set(String[] names, int[] values, int[] colors, String centerValue, String centerLabel, ValueFormatter formatter) {
            int n = 0;
            for (int v : values) if (v > 0) n++;
            this.names = new String[n];
            this.values = new int[n];
            this.colors = new int[n];
            total = 0;
            for (int i = 0, j = 0; i < values.length; i++) {
                if (values[i] <= 0) continue;
                this.names[j] = names[i];
                this.values[j] = values[i];
                this.colors[j] = colors[i];
                total += values[i];
                j++;
            }
            this.centerValue = centerValue;
            this.centerLabel = centerLabel;
            if (formatter != null) this.formatter = formatter;
            selected = -1;
            requestLayout();
            invalidate();
        }

        private float ring() {
            return Math.min(dp(124), getWidth() * 0.4f);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            float ring = Math.min(dp(124), width * 0.4f);
            setMeasuredDimension(width, (int) Math.max(ring, dp(ROW) * names.length) + dp(4));
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (event.getAction() != MotionEvent.ACTION_DOWN || names.length == 0) {
                return event.getAction() == MotionEvent.ACTION_UP || super.onTouchEvent(event);
            }
            float ring = ring();
            float stroke = dp(15);
            boolean rtl = LocaleController.isRTL;
            float cx = rtl ? getWidth() - ring / 2 : ring / 2;
            float cy = getHeight() / 2f;
            float x = event.getX(), y = event.getY();
            int hit = -1;
            if (Math.abs(x - cx) <= ring / 2 && Math.abs(y - cy) <= ring / 2) {
                double dist = Math.hypot(x - cx, y - cy);
                float innerRadius = Math.max(0f, ring / 2f - stroke - dp(6));
                if (dist >= innerRadius) {
                    double angle = Math.toDegrees(Math.atan2(y - cy, x - cx)) + 90;
                    if (angle < 0) angle += 360;
                    float acc = 0;
                    for (int i = 0; i < values.length; i++) {
                        acc += 360f * values[i] / Math.max(1, total);
                        if (angle <= acc) {
                            hit = i;
                            break;
                        }
                    }
                } else {
                    selected = -1;
                    invalidate();
                    return true;
                }
            } else {
                float listTop = (getHeight() - dp(ROW) * names.length) / 2f;
                int row = (int) ((y - listTop) / dp(ROW));
                if (row >= 0 && row < names.length) hit = row;
            }
            selected = hit == selected ? -1 : hit;
            invalidate();
            return true;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            boolean rtl = LocaleController.isRTL;
            float ring = ring();
            float stroke = dp(15);
            float cx = rtl ? getWidth() - ring / 2 : ring / 2;
            float cy = getHeight() / 2f;
            float radius = ring / 2 - stroke / 2 - dp(3);
            rect.set(cx - radius, cy - radius, cx + radius, cy + radius);
            arcPaint.setStrokeWidth(stroke);
            if (total <= 0) {
                arcPaint.setColor(Theme.multAlpha(gray, 0.15f));
                canvas.drawArc(rect, 0, 360, false, arcPaint);
            } else {
                float start = -90;
                for (int i = 0; i < values.length; i++) {
                    float sweep = 360f * values[i] / total;
                    float gap = values.length > 1 ? Math.min(2.2f, sweep * 0.35f) : 0f;
                    boolean dim = selected >= 0 && selected != i;
                    arcPaint.setColor(dim ? Theme.multAlpha(colors[i], 0.3f) : colors[i]);
                    arcPaint.setStrokeWidth(selected == i ? stroke + dp(4) : stroke);
                    canvas.drawArc(rect, start + gap / 2, Math.max(0.4f, sweep - gap), false, arcPaint);
                    start += sweep;
                }
            }
            String big = selected >= 0 ? percent(values[selected], total) : centerValue;
            String small = selected >= 0 ? names[selected] : centerLabel;
            float innerW = Math.max(dp(24), (radius - stroke / 2f) * 1.65f);
            valuePaint.setColor(selected >= 0 ? colors[selected] : black);
            valuePaint.setTextSize(dp(20));
            float bigW = valuePaint.measureText(big);
            if (bigW > innerW && bigW > 0) {
                valuePaint.setTextSize(Math.max(dp(12), dp(20) * (innerW / bigW)));
            }
            String bigText = TextUtils.ellipsize(big, valuePaint, innerW, TextUtils.TruncateAt.END).toString();
            canvas.drawText(bigText, cx, cy + dp(3), valuePaint);
            smallPaint.setColor(gray);
            String smallText = TextUtils.ellipsize(small, smallPaint, innerW, TextUtils.TruncateAt.END).toString();
            canvas.drawText(smallText, cx, cy + dp(18), smallPaint);

            // Legend: dot, name, value and share.
            float listLeft = rtl ? 0 : ring + dp(18);
            float listRight = rtl ? getWidth() - ring - dp(18) : getWidth();
            float listTop = (getHeight() - dp(ROW) * names.length) / 2f;
            for (int i = 0; i < names.length; i++) {
                float rowCy = listTop + dp(ROW) * i + dp(ROW) / 2f;
                boolean dim = selected >= 0 && selected != i;
                dotPaint.setColor(dim ? Theme.multAlpha(colors[i], 0.35f) : colors[i]);
                float dotX = rtl ? listRight - dp(5) : listLeft + dp(5);
                canvas.drawCircle(dotX, rowCy, dp(5), dotPaint);
                String value = formatter.format(values[i]) + "  " + percent(values[i], total);
                rowValuePaint.setColor(dim ? Theme.multAlpha(black, 0.45f) : black);
                float vw = rowValuePaint.measureText(value);
                rowPaint.setColor(dim ? Theme.multAlpha(gray, 0.6f) : gray);
                float nameSpace = listRight - listLeft - dp(16) - vw - dp(8);
                String name = TextUtils.ellipsize(names[i], rowPaint, Math.max(0, nameSpace), TextUtils.TruncateAt.END).toString();
                float baseline = rowCy + dp(4.5f);
                if (rtl) {
                    canvas.drawText(name, listRight - dp(16) - rowPaint.measureText(name), baseline, rowPaint);
                    canvas.drawText(value, listLeft, baseline, rowValuePaint);
                } else {
                    canvas.drawText(name, listLeft + dp(16), baseline, rowPaint);
                    canvas.drawText(value, listRight - vw, baseline, rowValuePaint);
                }
            }
        }
    }

    static String percent(int part, int total) {
        if (total <= 0) return "—";
        float p = part * 100f / total;
        return p > 0 && p < 1 ? "<1%" : Math.round(p) + "%";
    }

    // ---- line / area chart ----

    // Smooth lines, one per series, the first one filled with a fading area. Tap or drag horizontally to read a point.
    public static final class LineChartView extends View {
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
        private boolean fillAll;

        private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint labelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint tipPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tipBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final android.graphics.Path path = new android.graphics.Path();
        private final android.graphics.Path area = new android.graphics.Path();
        private android.graphics.LinearGradient[] cachedGradients;
        private float cachedGradTop = -1f, cachedGradBottom = -1f;
        private float downX, downY;
        private boolean scrubbing;

        public LineChartView(Context context) {
            super(context);
            linePaint.setStyle(Paint.Style.STROKE);
            linePaint.setStrokeWidth(dp(2.2f));
            linePaint.setStrokeCap(Paint.Cap.ROUND);
            linePaint.setStrokeJoin(Paint.Join.ROUND);
            labelPaint.setTextSize(dp(11));
            tipPaint.setTextSize(dp(12));
            tipPaint.setTypeface(AndroidUtilities.bold());
            gridPaint.setStrokeWidth(Math.max(1, dp(0.5f)));
        }

        public LineChartView fillAll() {
            fillAll = true;
            cachedGradients = null;
            return this;
        }

        public void set(String[] labels, int[][] series, int[] colors, String[] names, ValueFormatter formatter) {
            this.labels = labels;
            this.series = series;
            this.colors = colors;
            this.names = names;
            if (formatter != null) this.formatter = formatter;
            max = 1;
            for (int[] s : series) for (int v : s) max = Math.max(max, v);
            selected = -1;
            cachedGradients = null;
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), dp(TOOLTIP_HEIGHT + CHART_HEIGHT + LABELS_HEIGHT));
        }

        private float xOf(int i) {
            int n = labels.length;
            float pad = dp(6);
            float w = getWidth() - pad * 2;
            float x = n <= 1 ? getWidth() / 2f : pad + w * i / (n - 1);
            return LocaleController.isRTL ? getWidth() - x : x;
        }

        private void selectAtX(float x) {
            int n = labels.length;
            int best = 0;
            float bestD = Float.MAX_VALUE;
            for (int i = 0; i < n; i++) {
                float d = Math.abs(xOf(i) - x);
                if (d < bestD) {
                    bestD = d;
                    best = i;
                }
            }
            if (best != selected) {
                selected = best;
                invalidate();
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int n = labels.length;
            if (n == 0) return false;
            int action = event.getActionMasked();
            float slop = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
            if (action == MotionEvent.ACTION_DOWN) {
                downX = event.getX();
                downY = event.getY();
                scrubbing = false;
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                float dx = Math.abs(event.getX() - downX);
                float dy = Math.abs(event.getY() - downY);
                if (!scrubbing) {
                    if (dx > slop && dx > dy * 1.15f) {
                        scrubbing = true;
                        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                    } else if (dy > slop) {
                        return false;
                    } else {
                        return true;
                    }
                }
                selectAtX(event.getX());
                return true;
            }
            if (action == MotionEvent.ACTION_UP) {
                if (scrubbing) {
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                    scrubbing = false;
                } else if (Math.abs(event.getX() - downX) <= slop && Math.abs(event.getY() - downY) <= slop) {
                    selectAtX(event.getX());
                }
                return true;
            }
            if (action == MotionEvent.ACTION_CANCEL) {
                if (scrubbing && getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                scrubbing = false;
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

            gridPaint.setColor(Theme.multAlpha(gray, 0.22f));
            for (int i = 0; i <= 3; i++) {
                float y = bottom - (bottom - top) * i / 3f;
                canvas.drawLine(0, y, width, y, gridPaint);
            }
            labelPaint.setColor(gray);
            String maxText = formatter.format(max);
            canvas.drawText(maxText, LocaleController.isRTL ? width - labelPaint.measureText(maxText) : 0, top - dp(4), labelPaint);
            if (n == 0) return;

            if (cachedGradients == null || cachedGradients.length != series.length || cachedGradTop != top || cachedGradBottom != bottom) {
                cachedGradients = new android.graphics.LinearGradient[series.length];
                cachedGradTop = top;
                cachedGradBottom = bottom;
                for (int s = 0; s < series.length; s++) {
                    if (s == 0 || fillAll) {
                        cachedGradients[s] = new android.graphics.LinearGradient(0, top, 0, bottom,
                                Theme.multAlpha(colors[s], fillAll ? 0.22f : 0.32f), Theme.multAlpha(colors[s], 0f), android.graphics.Shader.TileMode.CLAMP);
                    }
                }
            }

            float chartHeight = bottom - top - dp(16);
            for (int s = series.length - 1; s >= 0; s--) {
                int[] v = series[s];
                path.reset();
                float px = 0, py = 0;
                for (int i = 0; i < n; i++) {
                    float x = xOf(i);
                    float y = bottom - chartHeight * (i < v.length ? v[i] : 0) / max;
                    if (i == 0) {
                        path.moveTo(x, y);
                    } else {
                        float mx = (px + x) / 2;
                        path.cubicTo(mx, py, mx, y, x, y);
                    }
                    px = x;
                    py = y;
                }
                if (n == 1) path.lineTo(px + 0.1f, py);
                if ((s == 0 || fillAll) && cachedGradients[s] != null) {
                    area.set(path);
                    area.lineTo(xOf(n - 1), bottom);
                    area.lineTo(xOf(0), bottom);
                    area.close();
                    fillPaint.setShader(cachedGradients[s]);
                    canvas.drawPath(area, fillPaint);
                }
                linePaint.setColor(colors[s]);
                canvas.drawPath(path, linePaint);
            }

            int step = Math.max(1, (int) Math.ceil(n / Math.max(1f, width / dp(64))));
            for (int i = 0; i < n; i += step) {
                String text = labels[i];
                if (text == null) continue;
                float w = labelPaint.measureText(text);
                float x = Math.max(0, Math.min(width - w, xOf(i) - w / 2));
                canvas.drawText(text, x, bottom + dp(15), labelPaint);
            }

            if (selected >= 0 && selected < n) {
                float x = xOf(selected);
                gridPaint.setColor(Theme.multAlpha(black, 0.3f));
                canvas.drawLine(x, top, x, bottom, gridPaint);
                StringBuilder sb = new StringBuilder(labels[selected]).append(":  ");
                for (int s = 0; s < series.length; s++) {
                    int value = selected < series[s].length ? series[s][selected] : 0;
                    float y = bottom - chartHeight * value / max;
                    dotPaint.setColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                    canvas.drawCircle(x, y, dp(5), dotPaint);
                    dotPaint.setColor(colors[s]);
                    canvas.drawCircle(x, y, dp(3.5f), dotPaint);
                    if (s > 0) sb.append("  ·  ");
                    if (series.length > 1 && names != null && s < names.length) sb.append(names[s]).append(' ');
                    sb.append(formatter.format(value));
                }
                drawTip(canvas, sb.toString(), x, width, tipPaint, tipBg, rect, black);
            }
        }
    }

    // ---- two sides compared ----

    // Rows of "label: left value | right value" over a bar split by their shares (e.g. them vs. you).
    public static final class SplitBarsView extends View {
        private static final int ROW = 46;

        private String[] labels = new String[0];
        private int[] left = new int[0];
        private int[] right = new int[0];
        private String[] leftText = new String[0];
        private String[] rightText = new String[0];
        private int leftColor;
        private int rightColor;

        private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint labelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint valuePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        public SplitBarsView(Context context) {
            super(context);
            labelPaint.setTextSize(dp(13));
            labelPaint.setTextAlign(Paint.Align.CENTER);
            valuePaint.setTextSize(dp(13));
            valuePaint.setTypeface(AndroidUtilities.bold());
        }

        // The shares come from left/right; leftText/rightText are what is written (may be null: the numbers).
        public void set(String[] labels, int[] left, int[] right, String[] leftText, String[] rightText, int leftColor, int rightColor) {
            this.labels = labels;
            this.left = left;
            this.right = right;
            this.leftText = leftText;
            this.rightText = rightText;
            this.leftColor = leftColor;
            this.rightColor = rightColor;
            requestLayout();
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), dp(ROW) * labels.length);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            float width = getWidth();
            boolean rtl = LocaleController.isRTL;
            for (int i = 0; i < labels.length; i++) {
                float rowTop = dp(ROW) * i;
                float baseline = rowTop + dp(17);
                String rawLt = leftText != null && leftText[i] != null ? leftText[i] : String.valueOf(left[i]);
                String rawRt = rightText != null && rightText[i] != null ? rightText[i] : String.valueOf(right[i]);
                float maxValW = width * 0.30f;
                String lt = TextUtils.ellipsize(rawLt, valuePaint, maxValW, TextUtils.TruncateAt.END).toString();
                String rt = TextUtils.ellipsize(rawRt, valuePaint, maxValW, TextUtils.TruncateAt.END).toString();
                float lw = valuePaint.measureText(lt);
                float rw = valuePaint.measureText(rt);
                float leftEdge = rtl ? rw + dp(8) : lw + dp(8);
                float rightEdge = width - (rtl ? lw + dp(8) : rw + dp(8));
                float centerAvail = Math.max(0f, rightEdge - leftEdge);
                String centerLabel = TextUtils.ellipsize(labels[i], labelPaint, centerAvail, TextUtils.TruncateAt.END).toString();
                labelPaint.setColor(gray);
                canvas.drawText(centerLabel, (leftEdge + rightEdge) / 2f, baseline, labelPaint);
                // "left" is the first side; in RTL it is drawn on the right.
                valuePaint.setColor(leftColor);
                canvas.drawText(lt, rtl ? width - lw : 0, baseline, valuePaint);
                valuePaint.setColor(rightColor);
                canvas.drawText(rt, rtl ? 0 : width - rw, baseline, valuePaint);

                float barTop = rowTop + dp(25);
                float barH = dp(8);
                int total = left[i] + right[i];
                float split = total <= 0 ? 0.5f : left[i] / (float) total;
                float r = barH / 2;
                float gap = total > 0 && left[i] > 0 && right[i] > 0 ? dp(2) : 0;
                float firstW = width * split;
                barPaint.setColor(total <= 0 ? Theme.multAlpha(gray, 0.15f) : leftColor);
                if (rtl) {
                    rect.set(width - firstW + gap / 2, barTop, width, barTop + barH);
                } else {
                    rect.set(0, barTop, firstW - gap / 2, barTop + barH);
                }
                if (firstW > 0 || total <= 0) canvas.drawRoundRect(rect, r, r, barPaint);
                barPaint.setColor(total <= 0 ? Theme.multAlpha(gray, 0.15f) : rightColor);
                if (rtl) {
                    rect.set(0, barTop, width - firstW - gap / 2, barTop + barH);
                } else {
                    rect.set(firstW + gap / 2, barTop, width, barTop + barH);
                }
                if (width - firstW > 0) canvas.drawRoundRect(rect, r, r, barPaint);
            }
        }
    }

    // ---- horizontal bars ----

    // One row per item: its name, a bar per series and the value at the bar's end. Good for rankings
    // and distributions (reply speed, reactions, kinds of messages).
    public static final class HBarsView extends View {
        private String[] labels = new String[0];
        private int[][] series = new int[0][];
        private int[] colors = new int[0];
        private ValueFormatter formatter = String::valueOf;
        private int max = 1;
        private float labelWidth;

        private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint labelPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint valuePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        public HBarsView(Context context) {
            super(context);
            labelPaint.setTextSize(dp(13));
            valuePaint.setTextSize(dp(12));
            valuePaint.setTypeface(AndroidUtilities.bold());
        }

        public void set(String[] labels, int[][] series, int[] colors, ValueFormatter formatter) {
            this.labels = new String[labels.length];
            for (int i = 0; i < labels.length; i++) {
                this.labels[i] = labels[i] == null ? "" : labels[i].replace('\r', ' ').replace('\n', ' ').trim();
            }
            this.series = series;
            this.colors = colors;
            if (formatter != null) this.formatter = formatter;
            max = 1;
            for (int[] s : series) for (int v : s) max = Math.max(max, v);
            requestLayout();
            invalidate();
        }

        private int rowHeight() {
            return series.length > 1 ? dp(14 + 9 * series.length) : dp(28);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), rowHeight() * labels.length);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
            float width = getWidth();
            boolean rtl = LocaleController.isRTL;
            labelWidth = 0;
            for (String l : labels) labelWidth = Math.max(labelWidth, labelPaint.measureText(l));
            labelWidth = Math.min(labelWidth, width * 0.34f) + dp(10);
            float maxValW = dp(32);
            for (int[] s : series) {
                for (int v : s) {
                    maxValW = Math.max(maxValW, valuePaint.measureText(formatter.format(v)));
                }
            }
            float valueSpace = Math.min(width * 0.28f, maxValW + dp(10));
            float barSpace = Math.max(dp(20), width - labelWidth - valueSpace);
            int rowH = rowHeight();
            float barH = series.length > 1 ? dp(7) : dp(10);
            for (int i = 0; i < labels.length; i++) {
                float rowTop = rowH * i;
                labelPaint.setColor(black);
                String label = TextUtils.ellipsize(labels[i], labelPaint, labelWidth - dp(10), TextUtils.TruncateAt.END).toString();
                float labelY = rowTop + rowH / 2f + dp(4.5f);
                canvas.drawText(label, rtl ? width - labelPaint.measureText(label) : 0, labelY, labelPaint);
                float barsTop = rowTop + (rowH - (barH * series.length + dp(2) * (series.length - 1))) / 2f;
                for (int s = 0; s < series.length; s++) {
                    int v = i < series[s].length ? series[s][i] : 0;
                    float w = v <= 0 ? 0 : Math.max(dp(3), barSpace * v / max);
                    float y = barsTop + s * (barH + dp(2));
                    float x0 = rtl ? width - labelWidth - w : labelWidth;
                    barPaint.setColor(Theme.multAlpha(gray, 0.1f));
                    rect.set(rtl ? width - labelWidth - barSpace : labelWidth, y, rtl ? width - labelWidth : labelWidth + barSpace, y + barH);
                    canvas.drawRoundRect(rect, barH / 2, barH / 2, barPaint);
                    if (w > 0) {
                        barPaint.setColor(colors[s % colors.length]);
                        rect.set(x0, y, x0 + w, y + barH);
                        canvas.drawRoundRect(rect, barH / 2, barH / 2, barPaint);
                    }
                    String text = TextUtils.ellipsize(formatter.format(v), valuePaint, Math.max(dp(16), valueSpace - dp(6)), TextUtils.TruncateAt.END).toString();
                    valuePaint.setColor(series.length > 1 ? colors[s % colors.length] : gray);
                    float tx = rtl ? width - labelWidth - barSpace - dp(6) - valuePaint.measureText(text) : labelWidth + barSpace + dp(6);
                    canvas.drawText(text, Math.max(0, tx), y + barH / 2 + dp(4), valuePaint);
                }
            }
        }
    }

    // ---- highlights ----

    // A list of short findings, each with a coloured mark in front.
    public static LinearLayout insights(Context context, java.util.List<CharSequence> lines, java.util.List<Integer> colors) {
        return insights(context, lines, colors, null);
    }

    // Findings as Telegram-style rows: the topic's icon in a tinted circle, the sentence next to it, a thin
    // divider between rows. icons may be null (or shorter): a coloured dot is drawn instead.
    public static LinearLayout insights(Context context, java.util.List<CharSequence> lines, java.util.List<Integer> colors, java.util.List<Integer> icons) {
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        int divider = Theme.getColor(Theme.key_divider);
        for (int i = 0; i < lines.size(); i++) {
            int color = colors.get(i);
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(8), 0, dp(8));

            android.widget.ImageView badge = new android.widget.ImageView(context);
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(Theme.multAlpha(color, 0.15f));
            badge.setBackground(circle);
            badge.setScaleType(android.widget.ImageView.ScaleType.CENTER);
            int icon = icons != null && i < icons.size() && icons.get(i) != null ? icons.get(i) : 0;
            if (icon != 0) {
                badge.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
                badge.setPadding(dp(7), dp(7), dp(7), dp(7));
                badge.setImageResource(icon);
                badge.setColorFilter(new android.graphics.PorterDuffColorFilter(color, android.graphics.PorterDuff.Mode.SRC_IN));
            } else {
                GradientDrawable dot = new GradientDrawable();
                dot.setShape(GradientDrawable.OVAL);
                dot.setColor(color);
                dot.setSize(dp(8), dp(8));
                badge.setImageDrawable(dot);
            }

            TextView text = new TextView(context);
            text.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            text.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            text.setLineSpacing(dp(2), 1f);
            text.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            text.setText(lines.get(i));
            if (LocaleController.isRTL) {
                row.addView(text, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
                row.addView(badge, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 12, 0, 0, 0));
            } else {
                row.addView(badge, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));
                row.addView(text, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            }
            if (i > 0) {
                View line = new View(context);
                line.setBackgroundColor(divider);
                box.addView(line, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, LocaleController.isRTL ? 0 : 46, 0, LocaleController.isRTL ? 46 : 0, 0));
                line.getLayoutParams().height = Math.max(1, AndroidUtilities.dp(0.5f));
            }
            box.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
        return box;
    }

    // Bold value in a sentence: bold("They reply in ", "4 min", " on average").
    public static CharSequence bold(String before, String value, String after) {
        SpannableStringBuilder sb = new SpannableStringBuilder(before);
        int start = sb.length();
        sb.append(value);
        sb.setSpan(new TypefaceSpan(AndroidUtilities.bold()), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append(after);
        return sb;
    }

    // ---- active removable filter pill (e.g. "Filter by Person" on General tab) ----

    public static LinearLayout activeFilterChip(Context context, int iconRes, String label, Runnable onTap, Runnable onClear) {
        boolean rtl = LocaleController.isRTL;
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton);
        LinearLayout pill = new LinearLayout(context);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                dp(16), Theme.multAlpha(accent, 0.13f), Theme.multAlpha(accent, 0.24f)));
        ScaleStateListAnimator.apply(pill, 0.025f, 1.25f);

        ImageView icon = new ImageView(context);
        icon.setImageResource(iconRes);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        icon.setColorFilter(accent, PorterDuff.Mode.SRC_IN);

        TextView text = new TextView(context);
        text.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        text.setTypeface(AndroidUtilities.bold());
        text.setTextColor(accent);
        text.setSingleLine(true);
        text.setEllipsize(TextUtils.TruncateAt.END);
        text.setText(label);

        ImageView close = new ImageView(context);
        close.setImageResource(org.telegram.messenger.R.drawable.msg_close);
        close.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        close.setColorFilter(accent, PorterDuff.Mode.SRC_IN);
        close.setBackground(Theme.createSelectorDrawable(Theme.multAlpha(accent, 0.20f), Theme.RIPPLE_MASK_CIRCLE_20DP));
        close.setContentDescription(LocaleController.getString(org.telegram.messenger.R.string.Clear));
        if (onClear != null) {
            close.setOnClickListener(v -> onClear.run());
        }

        if (rtl) {
            pill.addView(close, LayoutHelper.createLinear(28, 28, Gravity.CENTER_VERTICAL, 4, 0, 2, 0));
            pill.addView(text, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 4, 0, 6, 0));
            pill.addView(icon, LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));
        } else {
            pill.addView(icon, LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL, 10, 0, 0, 0));
            pill.addView(text, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 6, 0, 4, 0));
            pill.addView(close, LayoutHelper.createLinear(28, 28, Gravity.CENTER_VERTICAL, 2, 0, 4, 0));
        }
        if (onTap != null) {
            pill.setOnClickListener(v -> onTap.run());
        } else if (onClear != null) {
            pill.setOnClickListener(v -> onClear.run());
        }
        return pill;
    }

    // ---- horizontal chips (period presets & filter pills) ----

    public static final class ChipsRow extends android.widget.HorizontalScrollView {
        public interface OnChip {
            void onChip(int id);
        }

        private final LinearLayout layout;
        private final Theme.ResourcesProvider resourcesProvider;
        private boolean dialogStyle;
        private int[] currentIds;
        private String[] currentTitles;

        public ChipsRow(Context context) {
            this(context, null);
        }

        public ChipsRow(Context context, Theme.ResourcesProvider resourcesProvider) {
            super(context);
            this.resourcesProvider = resourcesProvider;
            setHorizontalScrollBarEnabled(false);
            setOverScrollMode(OVER_SCROLL_NEVER);
            layout = new LinearLayout(context);
            layout.setOrientation(LinearLayout.HORIZONTAL);
            layout.setPadding(dp(12), 0, dp(12), 0);
            addView(layout, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        }

        public ChipsRow setDialogStyle(boolean dialogStyle) {
            this.dialogStyle = dialogStyle;
            return this;
        }

        private int color(int key) {
            return Theme.getColor(key, resourcesProvider);
        }

        private void styleChip(TextView chip, boolean selected, boolean removable) {
            int accent = color(Theme.key_featuredStickers_addButton);
            int accentText = color(Theme.key_featuredStickers_buttonText);
            if (accentText == 0) {
                accentText = 0xFFFFFFFF;
            }
            int textColor = color(dialogStyle ? Theme.key_dialogTextBlack : Theme.key_windowBackgroundWhiteBlackText);
            if (selected) {
                chip.setTypeface(AndroidUtilities.bold());
                chip.setTextColor(accentText);
                chip.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                        dp(16), accent, Theme.multAlpha(0xFF000000, 0.16f)));
            } else if (removable) {
                chip.setTypeface(AndroidUtilities.bold());
                chip.setTextColor(accent);
                chip.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                        dp(16), Theme.multAlpha(accent, 0.14f), Theme.multAlpha(accent, 0.24f)));
            } else {
                chip.setTypeface(null);
                chip.setTextColor(textColor);
                chip.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                        dp(16), Theme.multAlpha(textColor, 0.07f), Theme.multAlpha(textColor, 0.14f)));
            }
        }

        private static boolean isRemovableTitle(String title) {
            return title != null && title.endsWith("\u2715");
        }

        public void set(int[] ids, String[] titles, int selected, OnChip onChip) {
            boolean same = currentIds != null && currentTitles != null
                    && java.util.Arrays.equals(currentIds, ids)
                    && java.util.Arrays.equals(currentTitles, titles)
                    && layout.getChildCount() == ids.length;
            if (same) {
                for (int i = 0; i < ids.length; i++) {
                    final int id = ids[i];
                    boolean on = id == selected;
                    TextView chip = (TextView) layout.getChildAt(i);
                    styleChip(chip, on, isRemovableTitle(titles[i]));
                    chip.setOnClickListener(v -> onChip.onChip(id));
                }
                return;
            }
            currentIds = ids.clone();
            currentTitles = titles.clone();
            layout.removeAllViews();
            for (int i = 0; i < ids.length; i++) {
                final int id = ids[i];
                boolean on = id == selected;
                TextView chip = new TextView(getContext());
                chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                chip.setGravity(Gravity.CENTER);
                chip.setPadding(dp(14), 0, dp(14), 0);
                chip.setSingleLine(true);
                chip.setEllipsize(TextUtils.TruncateAt.END);
                chip.setText(titles[i]);
                styleChip(chip, on, isRemovableTitle(titles[i]));
                ScaleStateListAnimator.apply(chip, 0.03f, 1.3f);
                chip.setOnClickListener(v -> onChip.onChip(id));
                layout.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 32, 4, 0, 4, 0));
            }
        }
    }
}

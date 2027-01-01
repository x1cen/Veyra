package org.telegram.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.text.TextPaint;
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
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.ScaleStateListAnimator;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;

import java.util.Calendar;

// Veyra: the period picker of the Observation screens, as a Telegram bottom sheet: preset chips (all time,
// today, 7 / 30 / 90 days, a year) and a month calendar for any other period (tap the first day, then the
// last; the range is drawn as Telegram draws selected days). Apply hands back the preset and its bounds.
public final class VeyraPeriodSheet {

    public static final int ALL = 0;
    public static final int TODAY = 1;
    public static final int CUSTOM = -1;
    public static final int[] PRESETS = {ALL, TODAY, 7, 30, 90, 365};
    public static final String[] PRESET_TITLES = {"All Time", "Today", "7 Days", "30 Days", "90 Days", "1 Year"};

    public interface Callback {
        // from / to: unix seconds, 0 = open on that side. to is the last second of the last day.
        void onPeriod(int preset, int from, int to);
    }

    private VeyraPeriodSheet() {
    }

    public static int dayStart(long unixSeconds) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(unixSeconds * 1000L);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return (int) (c.getTimeInMillis() / 1000L);
    }

    private static int dayEnd(int dayStart) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(dayStart * 1000L);
        c.add(Calendar.DAY_OF_YEAR, 1);
        return (int) (c.getTimeInMillis() / 1000L) - 1;
    }

    // {from, to} of a preset (to = 0: up to now).
    public static int[] range(int preset) {
        if (preset == ALL || preset == CUSTOM) {
            return new int[]{0, 0};
        }
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(dayStart(System.currentTimeMillis() / 1000L) * 1000L);
        if (preset > TODAY) {
            c.add(Calendar.DAY_OF_YEAR, -(preset - 1));
        }
        return new int[]{(int) (c.getTimeInMillis() / 1000L), 0};
    }

    public static String label(int preset, int from, int to) {
        if (preset == CUSTOM) {
            return shortDate(from) + " – " + shortDate(to > 0 ? to : (int) (System.currentTimeMillis() / 1000L));
        }
        for (int i = 0; i < PRESETS.length; i++) {
            if (PRESETS[i] == preset) {
                return PRESET_TITLES[i];
            }
        }
        return PRESET_TITLES[0];
    }

    private static String shortDate(int date) {
        return LocaleController.getInstance().getChatFullDate().format(date * 1000L);
    }

    // minDateMs: the first day that can be picked (the oldest data), 0 = no limit.
    public static void show(BaseFragment fragment, int preset, int from, int to, long minDateMs, Callback callback) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final Theme.ResourcesProvider rp = fragment.getResourceProvider();
        final boolean rtl = LocaleController.isRTL;
        final int bgColor = Theme.getColor(Theme.key_dialogBackground, rp);
        final int textColor = Theme.getColor(Theme.key_dialogTextBlack, rp);
        final int grayColor = Theme.getColor(Theme.key_dialogTextGray3, rp);

        BottomSheet sheet = new BottomSheet(context, false, rp);
        sheet.fixNavigationBar(bgColor);
        final int[] state = {preset, from, to};

        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);

        View handle = new View(context);
        handle.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(2), Theme.getColor(Theme.key_sheet_scrollUp, rp)));
        layout.addView(handle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 4, 0, 4));

        FrameLayout header = new FrameLayout(context);
        TextView title = new TextView(context);
        title.setText("Period");
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
        title.setTypeface(AndroidUtilities.bold());
        title.setTextColor(textColor);
        title.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
        header.addView(title, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL, rtl ? 124 : 22, 0, rtl ? 22 : 124, 0));

        TextView resetView = new TextView(context);
        resetView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        resetView.setTypeface(AndroidUtilities.bold());
        resetView.setTextColor(textColor);
        resetView.setGravity(Gravity.CENTER);
        resetView.setPadding(AndroidUtilities.dp(12), 0, AndroidUtilities.dp(12), 0);
        resetView.setText(LocaleController.getString(R.string.Reset));
        resetView.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                AndroidUtilities.dp(14), Theme.multAlpha(textColor, 0.06f), Theme.multAlpha(textColor, 0.12f)));
        ScaleStateListAnimator.apply(resetView);
        header.addView(resetView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 28,
                (rtl ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, rtl ? 54 : 0, 0, rtl ? 0 : 54, 0));

        ImageView close = new ImageView(context);
        close.setImageResource(R.drawable.ic_layer_close);
        close.setColorFilter(grayColor);
        close.setScaleType(ImageView.ScaleType.CENTER);
        close.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, rp), Theme.RIPPLE_MASK_CIRCLE_20DP));
        close.setContentDescription(LocaleController.getString(R.string.Close));
        close.setOnClickListener(v -> sheet.dismiss());
        header.addView(close, LayoutHelper.createFrame(40, 40,
                (rtl ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, 10, 0, 10, 0));
        layout.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 46));

        TextView summary = new TextView(context);
        summary.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        summary.setTextColor(grayColor);
        summary.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
        layout.addView(summary, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 0, 22, 12));

        VeyraStatsViews.ChipsRow chips = new VeyraStatsViews.ChipsRow(context, rp).setDialogStyle(true);
        layout.addView(chips, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 36, 6, 0, 6, 8));

        MonthView month = new MonthView(context, minDateMs > 0 ? dayStart(minDateMs / 1000L) : 0, rp);
        layout.addView(month, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 0, 12, 0));

        ButtonWithCounterView apply = new ButtonWithCounterView(context, rp).setRound();
        apply.setText(LocaleController.getString(R.string.Apply), false);
        layout.addView(apply, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 16, 12, 16, 12));

        Runnable[] update = new Runnable[1];
        update[0] = () -> {
            int p = state[0];
            int[] r = p == CUSTOM ? new int[]{state[1], state[2]} : range(p);
            month.setRange(r[0], p == ALL ? 0 : r[1] > 0 ? r[1] : (int) (System.currentTimeMillis() / 1000L), p == ALL);
            boolean waitingForEnd = p == CUSTOM && month.pendingStart != 0;
            if (waitingForEnd) {
                summary.setText(shortDate(state[1]) + " · Select an end date");
            } else {
                summary.setText(p == ALL ? "All dates" : label(p, r[0], r[1]));
            }
            resetView.setVisibility(p != ALL ? View.VISIBLE : View.GONE);
            chips.set(PRESETS, PRESET_TITLES, p == CUSTOM ? -2 : p, id -> {
                state[0] = id;
                month.pendingStart = 0;
                month.showMonthOf(id == ALL ? (int) (System.currentTimeMillis() / 1000L) : range(id)[0]);
                update[0].run();
            });
            apply.setEnabled(true);
        };
        resetView.setOnClickListener(v -> {
            state[0] = ALL;
            state[1] = 0;
            state[2] = 0;
            month.pendingStart = 0;
            month.showMonthOf((int) (System.currentTimeMillis() / 1000L));
            update[0].run();
        });
        month.onDay = day -> {
            if (month.pendingStart == 0) {
                month.pendingStart = day;
                state[0] = CUSTOM;
                state[1] = day;
                state[2] = dayEnd(day);
            } else {
                int a = Math.min(month.pendingStart, day);
                int b = Math.max(month.pendingStart, day);
                month.pendingStart = 0;
                state[0] = CUSTOM;
                state[1] = a;
                state[2] = dayEnd(b);
            }
            update[0].run();
        };
        if (preset == CUSTOM && from > 0) {
            month.showMonthOf(to > 0 ? to : from);
        } else {
            month.showMonthOf((int) (System.currentTimeMillis() / 1000L));
        }
        update[0].run();
        apply.setOnClickListener(v -> {
            sheet.dismiss();
            int[] r = state[0] == CUSTOM ? new int[]{state[1], state[2]} : range(state[0]);
            callback.onPeriod(state[0], r[0], r[1]);
        });

        sheet.setCustomView(layout);
        fragment.showDialog(sheet);
    }

    // One month as a 7-column grid, Telegram's calendar look: the selected range as an accent band with filled
    // ends, today in the accent colour, days in the future (and before the oldest data) dimmed.
    private static final class MonthView extends View {
        interface OnDay {
            void onDay(int dayStart);
        }

        OnDay onDay;
        int pendingStart;
        private final int minDay;
        private final Theme.ResourcesProvider resourcesProvider;
        private int year;
        private int monthIndex;
        private int rangeFrom;
        private int rangeTo;
        private boolean all;

        private final TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint dayPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint weekPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path arrow = new Path();
        private final RectF rect = new RectF();
        private final int titleHeight = AndroidUtilities.dp(44);
        private final int weekHeight = AndroidUtilities.dp(26);
        private final int cellHeight = AndroidUtilities.dp(42);

        MonthView(Context context, int minDay, Theme.ResourcesProvider resourcesProvider) {
            super(context);
            this.minDay = minDay;
            this.resourcesProvider = resourcesProvider;
            titlePaint.setTextSize(AndroidUtilities.dp(16));
            titlePaint.setTypeface(AndroidUtilities.bold());
            dayPaint.setTextSize(AndroidUtilities.dp(15));
            dayPaint.setTextAlign(Paint.Align.CENTER);
            weekPaint.setTextSize(AndroidUtilities.dp(12));
            weekPaint.setTextAlign(Paint.Align.CENTER);
            arrowPaint.setStyle(Paint.Style.STROKE);
            arrowPaint.setStrokeWidth(AndroidUtilities.dp(2));
            arrowPaint.setStrokeCap(Paint.Cap.ROUND);
            arrowPaint.setStrokeJoin(Paint.Join.ROUND);
        }

        void showMonthOf(int date) {
            Calendar c = Calendar.getInstance();
            c.setTimeInMillis(Math.max(date, minDay) * 1000L);
            year = c.get(Calendar.YEAR);
            monthIndex = c.get(Calendar.MONTH);
            invalidate();
        }

        void setRange(int from, int to, boolean all) {
            rangeFrom = from > 0 ? dayStart(from) : 0;
            rangeTo = to > 0 ? dayStart(to) : 0;
            this.all = all;
            invalidate();
        }

        private Calendar first() {
            Calendar c = Calendar.getInstance();
            c.clear();
            c.set(year, monthIndex, 1);
            return c;
        }

        private boolean canGoBack() {
            Calendar c = first();
            return minDay == 0 || c.getTimeInMillis() / 1000L > minDay;
        }

        private boolean canGoForward() {
            Calendar now = Calendar.getInstance();
            return year < now.get(Calendar.YEAR) || year == now.get(Calendar.YEAR) && monthIndex < now.get(Calendar.MONTH);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), titleHeight + weekHeight + cellHeight * 6);
        }

        private int offset(Calendar firstOfMonth) {
            int dow = firstOfMonth.get(Calendar.DAY_OF_WEEK);
            return (dow - firstOfMonth.getFirstDayOfWeek() + 7) % 7;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getMeasuredWidth();
            float cellW = w / 7f;
            boolean rtl = LocaleController.isRTL;
            int accent = Theme.getColor(Theme.key_featuredStickers_addButton, resourcesProvider);
            int accentText = Theme.getColor(Theme.key_featuredStickers_buttonText, resourcesProvider);
            if (accentText == 0) {
                accentText = 0xFFFFFFFF;
            }
            int text = Theme.getColor(Theme.key_dialogTextBlack, resourcesProvider);
            int gray = Theme.getColor(Theme.key_dialogTextGray3, resourcesProvider);

            // Month title with arrows (mirrored cleanly in RTL).
            Calendar c = first();
            String monthTitle = LocaleController.getInstance().getFormatterMonthYear().format(c.getTimeInMillis());
            titlePaint.setColor(text);
            titlePaint.setTextAlign(rtl ? Paint.Align.RIGHT : Paint.Align.LEFT);
            canvas.drawText(monthTitle, rtl ? w - AndroidUtilities.dp(10) : AndroidUtilities.dp(10), titleHeight / 2f + AndroidUtilities.dp(6), titlePaint);
            if (rtl) {
                drawArrow(canvas, AndroidUtilities.dp(70), titleHeight / 2f, false, canGoBack() ? accent : Theme.multAlpha(gray, 0.4f));
                drawArrow(canvas, AndroidUtilities.dp(26), titleHeight / 2f, true, canGoForward() ? accent : Theme.multAlpha(gray, 0.4f));
            } else {
                drawArrow(canvas, w - AndroidUtilities.dp(70), titleHeight / 2f, true, canGoBack() ? accent : Theme.multAlpha(gray, 0.4f));
                drawArrow(canvas, w - AndroidUtilities.dp(26), titleHeight / 2f, false, canGoForward() ? accent : Theme.multAlpha(gray, 0.4f));
            }

            // Weekday letters, aligned with the same column order as the day cells below.
            weekPaint.setColor(gray);
            Calendar wd = Calendar.getInstance();
            wd.set(Calendar.DAY_OF_WEEK, wd.getFirstDayOfWeek());
            for (int i = 0; i < 7; i++) {
                String name = LocaleController.getInstance().getFormatterWeek().format(wd.getTimeInMillis());
                int col = rtl ? 6 - i : i;
                canvas.drawText(name, cellW * col + cellW / 2f, titleHeight + AndroidUtilities.dp(17), weekPaint);
                wd.add(Calendar.DAY_OF_WEEK, 1);
            }

            int days = c.getActualMaximum(Calendar.DAY_OF_MONTH);
            int start = offset(c);
            int today = dayStart(System.currentTimeMillis() / 1000L);
            int top = titleHeight + weekHeight;
            float radius = Math.min(cellW, cellHeight) / 2f - AndroidUtilities.dp(2);
            for (int d = 1; d <= days; d++) {
                c.set(Calendar.DAY_OF_MONTH, d);
                int day = (int) (c.getTimeInMillis() / 1000L);
                int index = start + d - 1;
                int col = rtl ? 6 - index % 7 : index % 7;
                float cx = cellW * col + cellW / 2f;
                float cy = top + cellHeight * (index / 7) + cellHeight / 2f;
                boolean disabled = day > today || minDay != 0 && day < minDay;
                boolean inRange = !all && rangeFrom > 0 && day >= rangeFrom && day <= rangeTo;
                boolean isStart = inRange && day == rangeFrom;
                boolean isEnd = inRange && day == rangeTo;
                boolean pending = pendingStart != 0 && day == pendingStart;
                if (inRange && !(isStart && isEnd)) {
                    fill.setColor(Theme.multAlpha(accent, 0.16f));
                    float left = isStart && !rtl || isEnd && rtl ? cx : cellW * col;
                    float right = isEnd && !rtl || isStart && rtl ? cx : cellW * (col + 1);
                    rect.set(left, cy - radius, right, cy + radius);
                    canvas.drawRect(rect, fill);
                }
                if (isStart || isEnd || pending) {
                    fill.setColor(accent);
                    canvas.drawCircle(cx, cy, radius, fill);
                }
                boolean filled = isStart || isEnd || pending;
                dayPaint.setTypeface(filled || day == today ? AndroidUtilities.bold() : null);
                dayPaint.setColor(filled ? accentText : day == today ? accent : disabled ? Theme.multAlpha(gray, 0.5f) : text);
                canvas.drawText(String.valueOf(d), cx, cy + AndroidUtilities.dp(5), dayPaint);
            }
        }

        private void drawArrow(Canvas canvas, float cx, float cy, boolean left, int color) {
            arrowPaint.setColor(color);
            float s = AndroidUtilities.dp(5);
            arrow.rewind();
            if (left) {
                arrow.moveTo(cx + s / 2f, cy - s);
                arrow.lineTo(cx - s / 2f, cy);
                arrow.lineTo(cx + s / 2f, cy + s);
            } else {
                arrow.moveTo(cx - s / 2f, cy - s);
                arrow.lineTo(cx + s / 2f, cy);
                arrow.lineTo(cx - s / 2f, cy + s);
            }
            canvas.drawPath(arrow, arrowPaint);
        }

        private float downX;
        private float downY;

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (event.getAction() == MotionEvent.ACTION_DOWN) {
                downX = event.getX();
                downY = event.getY();
                return true;
            }
            if (event.getAction() != MotionEvent.ACTION_UP || Math.abs(event.getX() - downX) > AndroidUtilities.dp(12) || Math.abs(event.getY() - downY) > AndroidUtilities.dp(12)) {
                return true;
            }
            float x = event.getX();
            float y = event.getY();
            int w = getMeasuredWidth();
            boolean rtl = LocaleController.isRTL;
            if (y < titleHeight) {
                boolean tappedBack = rtl
                        ? (x >= AndroidUtilities.dp(48) && x < AndroidUtilities.dp(92))
                        : (x > w - AndroidUtilities.dp(92) && x < w - AndroidUtilities.dp(48));
                boolean tappedForward = rtl
                        ? (x < AndroidUtilities.dp(48))
                        : (x >= w - AndroidUtilities.dp(48));
                if (tappedBack && canGoBack()) {
                    if (--monthIndex < 0) {
                        monthIndex = 11;
                        year--;
                    }
                    invalidate();
                } else if (tappedForward && canGoForward()) {
                    if (++monthIndex > 11) {
                        monthIndex = 0;
                        year++;
                    }
                    invalidate();
                }
                return true;
            }
            int top = titleHeight + weekHeight;
            if (y < top) {
                return true;
            }
            float cellW = w / 7f;
            int col = (int) (x / cellW);
            if (rtl) {
                col = 6 - col;
            }
            int index = (int) ((y - top) / cellHeight) * 7 + col;
            Calendar c = first();
            int d = index - offset(c) + 1;
            if (d < 1 || d > c.getActualMaximum(Calendar.DAY_OF_MONTH)) {
                return true;
            }
            c.set(Calendar.DAY_OF_MONTH, d);
            int day = (int) (c.getTimeInMillis() / 1000L);
            int today = dayStart(System.currentTimeMillis() / 1000L);
            if (day > today || minDay != 0 && day < minDay) {
                return true;
            }
            AndroidUtilities.vibrateCursor(this);
            if (onDay != null) {
                onDay.onDay(day);
            }
            invalidate();
            return true;
        }
    }
}

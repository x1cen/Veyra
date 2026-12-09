package org.telegram.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Build;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ScrollView;

import androidx.annotation.NonNull;
import androidx.core.graphics.ColorUtils;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.SharedConfig;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.blur3.DownscaleScrollableNoiseSuppressor;
import org.telegram.ui.Components.blur3.capture.IBlur3Capture;

import java.util.ArrayList;

// Veyra: the frame of the Action Log and the Group Action Log, laid out like Telegram's profile screen.
// The profile card sits at the top in the peer's colours, under a transparent action bar; the tabs come
// right below it on a sheet with rounded top corners and a frosted-glass background (the pages scroll under
// it). While a page scrolls, the card slides up under the action bar and fades, the action bar takes the
// card's colour and shows its title, and the tabs stay pinned below it. Without a card (the log of every
// group) the action bar keeps its usual look and the blurred tabs sit right under it.
// Fragments using it must not add their action bar to the container (setAddToContainer(false)): the header
// adds it on top of everything.
public class VeyraLogHeader {

    private static final int TABS_HEIGHT = 48;
    private static final int OVERLAP = 16;
    private static final int RADIUS = 16;

    public final FrameLayout root;
    private final Root rootView;
    public final FrameLayout pages;
    public final VeyraSettingsBaseActivity.TabsCell tabs;
    private final VeyraProfileCard card;
    private final ActionBar actionBar;
    private final View barBackground;
    private final FrameLayout tabsBar;
    private final ArrayList<View> pageViews = new ArrayList<>();
    private final ArrayList<View> paddedViews = new ArrayList<>();

    private final Paint sheetPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path sheetPath = new Path();
    private final RectF sheetRect = new RectF();

    // Frosted glass behind the tabs (Android 12+, with Telegram's blur setting on), as Telegram's own bars.
    private final DownscaleScrollableNoiseSuppressor blur;
    private final ArrayList<RectF> blurPositions = new ArrayList<>(1);
    private final RectF blurPosition = new RectF();
    private final IBlur3Capture blurCapture;

    private View activePage;
    private int collapse;
    private int headerHeight = -1;

    public VeyraLogHeader(Context context, ActionBar actionBar, VeyraProfileCard card) {
        this.actionBar = actionBar;
        this.card = card;
        blurPositions.add(blurPosition);
        blur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? new DownscaleScrollableNoiseSuppressor() : null;

        root = rootView = new Root(context);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));

        // What the glass shows: whatever is drawn behind the tabs (the pages, the card, the bar colour).
        blurCapture = (canvas, position) -> {
            long time = SystemClock.uptimeMillis();
            canvas.save();
            canvas.clipRect(position);
            canvas.drawColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            for (int i = 0; i < VeyraLogHeader.this.rootView.getChildCount(); i++) {
                View child = VeyraLogHeader.this.rootView.getChildAt(i);
                if (child == VeyraLogHeader.this.tabsBar || child == VeyraLogHeader.this.actionBar || child.getVisibility() != View.VISIBLE) {
                    continue;
                }
                if (child.getY() > position.bottom || child.getY() + child.getHeight() < position.top) {
                    continue;
                }
                VeyraLogHeader.this.rootView.drawChildPublic(canvas, child, time);
            }
            canvas.restore();
        };

        pages = new FrameLayout(context);
        root.addView(pages, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        if (card != null) {
            root.addView(card, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
            barBackground = new View(context);
            barBackground.setAlpha(0f);
            root.addView(barBackground, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
        } else {
            barBackground = null;
        }

        tabsBar = new FrameLayout(context);
        tabs = new VeyraSettingsBaseActivity.TabsCell(context);
        tabs.setBackgroundColor(Color.TRANSPARENT);
        tabsBar.addView(tabs, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, TABS_HEIGHT, Gravity.TOP));
        root.addView(tabsBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, TABS_HEIGHT, Gravity.TOP));

        root.addView(actionBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
        if (card != null) {
            styleActionBar();
        }
    }

    private final class Root extends FrameLayout {
        Root(Context context) {
            super(context);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (card != null) {
                // The card's content starts below the action bar, which the card sits behind.
                card.setHeaderMode(ActionBar.getCurrentActionBarHeight() + (actionBar.getOccupyStatusBar() ? AndroidUtilities.statusBarHeight : 0), AndroidUtilities.dp(OVERLAP));
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            super.onLayout(changed, left, top, right, bottom);
            updateHeaderHeight();
            updatePositions();
        }

        @Override
        protected void dispatchDraw(@NonNull Canvas canvas) {
            if (blurActive() && canvas.isHardwareAccelerated()) {
                blurPosition.set(0, tabsBar.getY(), getMeasuredWidth(), tabsBar.getY() + tabsBar.getMeasuredHeight());
                blurPosition.inset(0, -AndroidUtilities.dp(TABS_HEIGHT));
                blur.setupRenderNodes(blurPositions, 1);
                blur.invalidateResultRenderNodes(blurCapture, getMeasuredWidth(), getMeasuredHeight());
            }
            super.dispatchDraw(canvas);
        }

        @Override
        protected boolean drawChild(@NonNull Canvas canvas, View child, long drawingTime) {
            if (child == tabsBar && child.getVisibility() == View.VISIBLE) {
                drawSheet(canvas);
            }
            return super.drawChild(canvas, child, drawingTime);
        }

        void drawChildPublic(Canvas canvas, View child, long drawingTime) {
            super.drawChild(canvas, child, drawingTime);
        }
    }

    private boolean blurActive() {
        return blur != null && SharedConfig.chatBlurEnabled();
    }

    // White items over the card's colours; the title and subtitle show once the card has slid away.
    private void styleActionBar() {
        actionBar.setBackgroundColor(Color.TRANSPARENT);
        actionBar.setCastShadows(false);
        actionBar.setItemsColor(Color.WHITE, false);
        actionBar.setItemsBackgroundColor(0x20FFFFFF, false);
        actionBar.setTitleColor(Color.WHITE);
        actionBar.setSubtitleColor(0xCCFFFFFF);
        actionBar.setSearchTextColor(Color.WHITE, false);
        actionBar.setSearchTextColor(0x99FFFFFF, true);
        if (barBackground != null) {
            barBackground.setBackgroundColor(card.getBarColor());
        }
    }

    // Call after the card's peer (and so its colours) changed.
    public void onCardChanged() {
        if (card != null) {
            styleActionBar();
            root.requestLayout();
        }
    }

    public boolean hasCard() {
        return card != null;
    }

    // A page that scrolls under the header: it gets the header's height as top padding.
    public void addPage(View page) {
        pageViews.add(page);
        paddedViews.add(page);
        if (page instanceof RecyclerView) {
            ((RecyclerView) page).setClipToPadding(false);
            ((RecyclerView) page).addOnScrollListener(new RecyclerView.OnScrollListener() {
                @Override
                public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                    onPageScrolled(page, dx, dy);
                }
            });
        } else if (page instanceof ScrollView) {
            ((ScrollView) page).setClipToPadding(false);
            page.setOnScrollChangeListener((v, x, y, oldX, oldY) -> onPageScrolled(page, x - oldX, y - oldY));
        }
        pages.addView(page, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        applyPadding(page);
    }

    // A view that only needs to start below the header (e.g. an empty view).
    public void addPadded(View view) {
        paddedViews.add(view);
        pages.addView(view, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        applyPadding(view);
    }

    // The page now shown: the header keeps its state, so the page is scrolled to match it.
    public void setActivePage(View page) {
        if (activePage == page) {
            return;
        }
        activePage = page;
        int c = Math.min(collapse, maxCollapse());
        if (page instanceof RecyclerView && ((RecyclerView) page).getLayoutManager() instanceof LinearLayoutManager) {
            ((LinearLayoutManager) ((RecyclerView) page).getLayoutManager()).scrollToPositionWithOffset(0, -c);
        } else if (page instanceof ScrollView) {
            page.post(() -> ((ScrollView) page).scrollTo(0, c));
        }
    }

    // The page's content changed completely (other tab, other period): the header follows its top.
    public void resetScroll(View page) {
        activePage = null;
        setActivePage(page);
    }

    private void onPageScrolled(View page, int dx, int dy) {
        if (blur != null && (dx != 0 || dy != 0)) {
            blur.onScrolled(dx, dy);
        }
        if (page != activePage || page.getVisibility() != View.VISIBLE) {
            return;
        }
        collapse = Math.max(0, offsetOf(page));
        updatePositions();
        root.invalidate();
    }

    private static int offsetOf(View page) {
        if (page instanceof RecyclerView) {
            RecyclerView rv = (RecyclerView) page;
            if (rv.getChildCount() == 0 || !(rv.getLayoutManager() instanceof LinearLayoutManager)) {
                return 0;
            }
            View first = rv.getLayoutManager().findViewByPosition(0);
            if (first == null) {
                return Integer.MAX_VALUE / 2; // scrolled past the top
            }
            return rv.getPaddingTop() - first.getTop();
        } else if (page instanceof ScrollView) {
            return page.getScrollY();
        }
        return 0;
    }

    private int barHeight() {
        return actionBar.getMeasuredHeight();
    }

    private int maxCollapse() {
        if (card == null) {
            return 0;
        }
        return Math.max(0, card.getMeasuredHeight() - AndroidUtilities.dp(OVERLAP) - barHeight());
    }

    private void updateHeaderHeight() {
        int h = card != null
                ? card.getMeasuredHeight() - AndroidUtilities.dp(OVERLAP) + AndroidUtilities.dp(TABS_HEIGHT)
                : barHeight() + AndroidUtilities.dp(TABS_HEIGHT);
        if (h == headerHeight) {
            return;
        }
        headerHeight = h;
        if (barBackground != null) {
            barBackground.getLayoutParams().height = barHeight();
            barBackground.requestLayout();
        }
        for (int i = 0; i < paddedViews.size(); i++) {
            applyPadding(paddedViews.get(i));
        }
    }

    private void applyPadding(View view) {
        if (headerHeight < 0) {
            return;
        }
        if (view instanceof RecyclerView || view instanceof ScrollView) {
            view.setPadding(view.getPaddingLeft(), headerHeight, view.getPaddingRight(), view.getPaddingBottom());
        } else {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) view.getLayoutParams();
            if (lp != null && lp.topMargin != headerHeight) {
                lp.topMargin = headerHeight;
                view.setLayoutParams(lp);
            }
        }
    }

    private void updatePositions() {
        int bar = barHeight();
        if (card == null) {
            tabsBar.setTranslationY(bar);
            return;
        }
        int max = maxCollapse();
        int c = Math.min(collapse, max);
        float progress = max > 0 ? c / (float) max : 1f;
        card.setTranslationY(-c);
        card.setContentAlpha(Math.max(0f, 1f - progress * 1.4f));
        tabsBar.setTranslationY(Math.max(bar, card.getMeasuredHeight() - AndroidUtilities.dp(OVERLAP) - c));
        float barAlpha = Math.max(0f, Math.min(1f, (progress - 0.55f) / 0.45f));
        if (barBackground != null) {
            barBackground.setAlpha(barAlpha);
        }
        if (actionBar.getTitleTextView() != null) {
            actionBar.getTitleTextView().setAlpha(barAlpha);
        }
        if (actionBar.getSubtitleTextView() != null) {
            actionBar.getSubtitleTextView().setAlpha(barAlpha);
        }
    }

    // The tab sheet: rounded top corners over the card, frosted glass over the pages scrolling below.
    private void drawSheet(Canvas canvas) {
        float top = tabsBar.getY();
        float bottom = top + tabsBar.getMeasuredHeight();
        float r = card != null ? AndroidUtilities.dp(RADIUS) : 0;
        sheetRect.set(0, top, root.getMeasuredWidth(), bottom);
        sheetPath.rewind();
        sheetPath.addRoundRect(sheetRect, new float[]{r, r, r, r, 0, 0, 0, 0}, Path.Direction.CW);
        int color = Theme.getColor(Theme.key_windowBackgroundWhite);
        canvas.save();
        canvas.clipPath(sheetPath);
        sheetPaint.setColor(color);
        canvas.drawRect(sheetRect, sheetPaint);
        if (blurActive() && canvas.isHardwareAccelerated()) {
            blur.draw(canvas, DownscaleScrollableNoiseSuppressor.DRAW_FROSTED_GLASS);
            sheetPaint.setColor(ColorUtils.setAlphaComponent(color, ChatActivity.ACTION_BAR_BLUR_ALPHA));
            canvas.drawRect(sheetRect, sheetPaint);
        }
        canvas.restore();
    }
}

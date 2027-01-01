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

// Veyra: the frame of the Observation screens (a person, a group, a channel) and the Group Action Log, laid
// out like Telegram's profile screen. The profile card sits at the top in the peer's colours, under a
// transparent action bar; the tabs come right below it on a sheet with rounded top corners and a
// frosted-glass background (the pages scroll under it). While a page scrolls, the card slides up as in
// Telegram's profile: the photo rises and shrinks into the top of the screen and melts away (Telegram's
// ProfileGooeyView), the name and status stay centred in the action bar, the rest fades, and the tabs stay pinned below the bar. Pages always scroll far enough
// for the tabs to stick (bottom padding), and the screen is told when they do (setOnStuckChanged: search and
// calendar only show then). Without a card (the log of every group) the action bar keeps its usual look and
// the blurred tabs sit right under it.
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
    private final ArrayList<Integer> basePadding = new ArrayList<>();
    private boolean stuck;
    private int syncTries;
    private boolean searching;
    private java.util.function.Consumer<Boolean> onStuckChanged;

    public VeyraLogHeader(Context context, ActionBar actionBar, VeyraProfileCard card) {
        this.actionBar = actionBar;
        this.card = card;
        blurPositions.add(blurPosition);
        blur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? new DownscaleScrollableNoiseSuppressor() : null;

        root = rootView = new Root(context);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        stuck = card == null;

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
            // The photo's own layer, over the whole screen from its top, so it can rise into the top edge.
            root.addView(card.getAvatarLayer(), LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP));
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

    private final android.view.ViewTreeObserver.OnGlobalLayoutListener layoutListener = this::updateBottomPadding;

    private final class Root extends FrameLayout {
        Root(Context context) {
            super(context);
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            getViewTreeObserver().addOnGlobalLayoutListener(layoutListener);
        }

        @Override
        protected void onDetachedFromWindow() {
            getViewTreeObserver().removeOnGlobalLayoutListener(layoutListener);
            super.onDetachedFromWindow();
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

    // White items over the card's colours. The card's own name and photo move into the bar, so the bar's
    // title and subtitle stay hidden.
    private void styleActionBar() {
        actionBar.setBackgroundColor(Color.TRANSPARENT);
        actionBar.setCastShadows(false);
        actionBar.setItemsColor(Color.WHITE, false);
        actionBar.setItemsBackgroundColor(0x20FFFFFF, false);
        actionBar.setTitleColor(Color.WHITE);
        actionBar.setSubtitleColor(0xCCFFFFFF);
        actionBar.setSearchTextColor(Color.WHITE, false);
        actionBar.setSearchTextColor(0x99FFFFFF, true);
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

    // Called with true once the tabs reach the action bar, false when they leave it (always true without a card).
    public void setOnStuckChanged(java.util.function.Consumer<Boolean> listener) {
        onStuckChanged = listener;
        if (listener != null) {
            listener.accept(stuck);
        }
    }

    public boolean isStuck() {
        return stuck;
    }

    // While the search field is open it takes the bar: the card's photo and name leave it, and the header stays
    // collapsed. The pages then start right under the tabs (top padding = bar + tabs), so they can't scroll the
    // card back in until the search is closed. Closing it keeps the header collapsed (the tabs stay stuck, so
    // search and calendar show again) and puts the pages back under the full header at the same spot.
    public void setSearching(boolean value) {
        if (searching == value) {
            return;
        }
        searching = value;
        if (card != null) {
            collapse = maxCollapse();
            for (int i = 0; i < paddedViews.size(); i++) {
                applyPadding(paddedViews.get(i));
            }
            int visible = root.getMeasuredHeight() - barHeight() - AndroidUtilities.dp(TABS_HEIGHT);
            for (int i = 0; i < pageViews.size(); i++) {
                View page = pageViews.get(i);
                if (!value && visible > 0 && page.getPaddingBottom() < visible) {
                    // room to stay collapsed until updateBottomPadding knows the content's height
                    page.setPadding(page.getPaddingLeft(), page.getPaddingTop(), page.getPaddingRight(), visible);
                }
                scrollPageTo(page, targetOffset());
            }
            syncTries = 3;
        }
        updatePositions();
        root.invalidate();
    }

    public boolean isSearching() {
        return searching;
    }

    // Where the shown page's top has to be: the header's state, or the top while searching.
    private int targetOffset() {
        return searching && card != null ? 0 : Math.min(collapse, maxCollapse());
    }

    private int topPadding() {
        return searching && card != null ? barHeight() + AndroidUtilities.dp(TABS_HEIGHT) : headerHeight;
    }

    private static void scrollPageTo(View page, int offset) {
        if (page instanceof RecyclerView && ((RecyclerView) page).getLayoutManager() instanceof LinearLayoutManager) {
            ((RecyclerView) page).stopScroll();
            ((LinearLayoutManager) ((RecyclerView) page).getLayoutManager()).scrollToPositionWithOffset(0, -offset);
        } else if (page instanceof ScrollView) {
            ((ScrollView) page).scrollTo(0, offset);
            page.post(() -> ((ScrollView) page).scrollTo(0, offset));
        }
    }

    // The search field of an Observation screen as a rounded, frosted pill in the action bar (over the card's
    // colour it reads as glass: the field's own text colour at low alpha), with room for the text and the X.
    public static void styleSearchField(org.telegram.ui.ActionBar.ActionBarMenuItem item) {
        if (item == null || item.getSearchField() == null) {
            return;
        }
        FrameLayout container = item.getSearchContainer();
        if (container == null) {
            return;
        }
        android.widget.EditText field = item.getSearchField();
        container.setBackground(new android.graphics.drawable.Drawable() {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final RectF rect = new RectF();

            @Override
            public void draw(@NonNull Canvas canvas) {
                android.graphics.Rect b = getBounds();
                float h = Math.min(b.height(), AndroidUtilities.dp(40));
                float top = b.centerY() - h / 2f;
                rect.set(b.left, top, b.right, top + h);
                int color = field.getCurrentTextColor();
                paint.setColor(ColorUtils.setAlphaComponent(color, 0x26));
                canvas.drawRoundRect(rect, h / 2f, h / 2f, paint);
            }

            @Override
            public void setAlpha(int alpha) {
            }

            @Override
            public void setColorFilter(android.graphics.ColorFilter colorFilter) {
            }

            @Override
            public int getOpacity() {
                return android.graphics.PixelFormat.TRANSLUCENT;
            }
        });
        boolean rtl = org.telegram.messenger.LocaleController.isRTL;
        container.setPadding(AndroidUtilities.dp(rtl ? 2 : 14), 0, AndroidUtilities.dp(rtl ? 14 : 2), 0);
        if (container.getLayoutParams() instanceof android.view.ViewGroup.MarginLayoutParams) {
            android.view.ViewGroup.MarginLayoutParams lp = (android.view.ViewGroup.MarginLayoutParams) container.getLayoutParams();
            if (rtl) {
                lp.leftMargin = AndroidUtilities.dp(8);
            } else {
                lp.rightMargin = AndroidUtilities.dp(8);
            }
            container.setLayoutParams(lp);
        }
    }

    // While searching, the field takes the whole bar: the other items (calendar, ⋮) are gone, not just invisible.
    // When it closes they come back (the calendar only while the tabs are stuck, see showMenuItem).
    public static void showWhileNotSearching(View item, boolean searching) {
        if (item == null) {
            return;
        }
        if (searching) {
            item.animate().setListener(null).cancel();
            item.setVisibility(View.GONE);
            itemState.put(item, STATE_HIDDEN);
        } else if (item.getVisibility() == View.GONE) {
            item.setVisibility(View.VISIBLE);
            item.setAlpha(1f);
            item.setScaleX(1f);
            item.setScaleY(1f);
            itemState.put(item, STATE_SHOWN);
        }
    }

    private static final int STATE_HIDDEN = -1;
    private static final int STATE_HIDING = 0;
    private static final int STATE_SHOWN = 1;
    private static final java.util.WeakHashMap<View, Integer> itemState = new java.util.WeakHashMap<>();

    // Shows or hides an action bar item (search, calendar) with Telegram's scale-and-fade. Never via
    // AndroidUtilities.updateViewVisibilityAnimated: that keeps its state in the view's tag, and the action
    // bar menu reads the tapped item's id from that same tag (ActionBarMenu: onItemClick((Integer) view.getTag())),
    // so taps on the calendar went to id 1 and did nothing. The state is kept here instead.
    public static void showMenuItem(View item, boolean show, boolean animated) {
        if (item == null) {
            return;
        }
        Integer state = itemState.get(item);
        boolean visible = item.getVisibility() == View.VISIBLE;
        if (item.getParent() == null) {
            animated = false;
        }
        if (show) {
            if (state != null && state == STATE_SHOWN && visible) {
                return;
            }
            itemState.put(item, STATE_SHOWN);
            item.animate().setListener(null).cancel();
            if (!animated) {
                item.setVisibility(View.VISIBLE);
                item.setAlpha(1f);
                item.setScaleX(1f);
                item.setScaleY(1f);
                return;
            }
            if (!visible) {
                item.setVisibility(View.VISIBLE);
                item.setAlpha(0f);
                item.setScaleX(0.5f);
                item.setScaleY(0.5f);
            }
            item.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150).start();
        } else {
            if (state != null && state != STATE_SHOWN && (!visible || state == STATE_HIDING)) {
                return;
            }
            item.animate().setListener(null).cancel();
            if (!animated || !visible) {
                if (visible) {
                    item.setVisibility(View.INVISIBLE);
                }
                item.setAlpha(1f);
                item.setScaleX(1f);
                item.setScaleY(1f);
                itemState.put(item, STATE_HIDDEN);
                return;
            }
            itemState.put(item, STATE_HIDING);
            item.animate().alpha(0f).scaleX(0.5f).scaleY(0.5f).setDuration(150).setListener(new android.animation.AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(android.animation.Animator animation) {
                    item.animate().setListener(null);
                    Integer now = itemState.get(item);
                    if (now != null && now == STATE_HIDING) {
                        item.setVisibility(View.INVISIBLE);
                        item.setAlpha(1f);
                        item.setScaleX(1f);
                        item.setScaleY(1f);
                        itemState.put(item, STATE_HIDDEN);
                    }
                }
            }).start();
        }
    }

    // The layout manager for list pages. Like the one of Telegram's profile, it also lays out rows in the
    // list's padding, which the list shows (clipToPadding off): above, under the tabs' glass; below, where a
    // short list gets its extra bottom padding. Without it the rows of a short list under that padding were
    // never laid out, its height couldn't be measured, and the list jumped back to its top after a tab
    // switch, leaving its rows in the middle of the screen under a collapsed header.
    public static LinearLayoutManager newLayoutManager(Context context) {
        return new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false) {
            @Override
            protected void calculateExtraLayoutSpace(@NonNull RecyclerView.State state, @NonNull int[] extraLayoutSpace) {
                super.calculateExtraLayoutSpace(state, extraLayoutSpace);
                extraLayoutSpace[0] = Math.max(extraLayoutSpace[0], getPaddingTop());
                extraLayoutSpace[1] = Math.max(extraLayoutSpace[1], getPaddingBottom());
            }
        };
    }

    // A page that scrolls under the header: it gets the header's height as top padding.
    public void addPage(View page) {
        pageViews.add(page);
        paddedViews.add(page);
        basePadding.add(page.getPaddingBottom());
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

    private final Runnable postSyncRunnable = () -> {
        updateBottomPadding();
        syncActivePage();
    };

    // The page now shown: the header keeps its state, so the page is scrolled to match it.
    public void setActivePage(View page) {
        if (activePage == page) {
            return;
        }
        if (activePage != null) {
            activePage.removeCallbacks(postSyncRunnable);
            if (activePage instanceof RecyclerView) {
                ((RecyclerView) activePage).stopScroll();
            }
        }
        activePage = page;
        if (card != null) {
            collapse = Math.min(Math.max(0, collapse), maxCollapse());
        }
        syncTries = 5;
        int c = targetOffset();
        // Room to scroll that far before the page's own bottom padding is known (see updateBottomPadding):
        // without it a short list can't reach the header's position, and the list's layout pushes its items
        // down to the middle of the screen until the user scrolls.
        int visible = root.getMeasuredHeight() - barHeight() - AndroidUtilities.dp(TABS_HEIGHT);
        if (card != null && !searching && visible > 0 && page.getPaddingBottom() < visible) {
            page.setPadding(page.getPaddingLeft(), page.getPaddingTop(), page.getPaddingRight(), visible);
        }
        scrollPageTo(page, c);
        if (page != null) {
            page.removeCallbacks(postSyncRunnable);
            page.post(postSyncRunnable);
        }
    }

    // The page's content changed completely (other tab, other period): the header follows its top.
    public void resetScroll(View page) {
        if (page instanceof RecyclerView) {
            ((RecyclerView) page).stopScroll();
        }
        activePage = null;
        setActivePage(page);
    }

    private void onPageScrolled(View page, int dx, int dy) {
        if (dx == 0 && dy == 0) {
            return; // a layout pass, not a scroll: the header keeps its state, updateBottomPadding re-syncs the page
        }
        if (blur != null) {
            blur.onScrolled(dx, dy);
        }
        if (page != activePage || page.getVisibility() != View.VISIBLE || searching && card != null) {
            return; // while searching the header stays collapsed
        }
        // Programmatic scrollToPositionWithOffset / notifyDataSetChanged relayouts dispatch onScrolled
        // while SCROLL_STATE_IDLE; don't let them cancel tab-switch sync or overwrite collapse.
        if (syncTries > 0 && page instanceof RecyclerView
                && ((RecyclerView) page).getScrollState() == RecyclerView.SCROLL_STATE_IDLE) {
            return;
        }
        syncTries = 0;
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
        for (int i = 0; i < paddedViews.size(); i++) {
            applyPadding(paddedViews.get(i));
        }
    }

    private void applyPadding(View view) {
        if (headerHeight < 0) {
            return;
        }
        int top = topPadding();
        if (view instanceof RecyclerView || view instanceof ScrollView) {
            view.setPadding(view.getPaddingLeft(), top, view.getPaddingRight(), view.getPaddingBottom());
        } else {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) view.getLayoutParams();
            if (lp != null && lp.topMargin != top) {
                lp.topMargin = top;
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
        int statusBar = actionBar.getOccupyStatusBar() ? AndroidUtilities.statusBarHeight : 0;
        int menuWidth = 0;
        if (actionBar.menu != null) {
            for (int i = 0; i < actionBar.menu.getChildCount(); i++) {
                View child = actionBar.menu.getChildAt(i);
                if (child.getVisibility() == View.VISIBLE && child.getAlpha() > 0.05f) {
                    menuWidth += child.getMeasuredWidth();
                }
            }
        }
        if (menuWidth == 0) {
            menuWidth = AndroidUtilities.dp(16);
        }
        boolean rtl = org.telegram.messenger.LocaleController.isRTL;
        int leftLimit = rtl ? menuWidth + AndroidUtilities.dp(8) : AndroidUtilities.dp(64);
        int rightLimit = rtl ? root.getMeasuredWidth() - AndroidUtilities.dp(64) : root.getMeasuredWidth() - menuWidth - AndroidUtilities.dp(8);
        card.setCollapse(progress, c, statusBar, bar - statusBar, leftLimit, rightLimit, searching);
        tabsBar.setTranslationY(Math.max(bar, card.getMeasuredHeight() - AndroidUtilities.dp(OVERLAP) - c));
        if (actionBar.getTitleTextView() != null) {
            actionBar.getTitleTextView().setAlpha(0f);
        }
        if (actionBar.getSubtitleTextView() != null) {
            actionBar.getSubtitleTextView().setAlpha(0f);
        }
        setStuck(max > 0 && c >= max - 1);
    }

    private void setStuck(boolean value) {
        if (stuck != value) {
            stuck = value;
            if (onStuckChanged != null) {
                onStuckChanged.accept(value);
            }
        }
    }

    // Enough bottom padding on every page for its content to scroll the tabs up to the action bar.
    private void updateBottomPadding() {
        if (card == null || headerHeight < 0) {
            return;
        }
        int visible = root.getMeasuredHeight() - barHeight() - AndroidUtilities.dp(TABS_HEIGHT);
        if (visible <= 0) {
            return;
        }
        for (int i = 0; i < pageViews.size(); i++) {
            View page = pageViews.get(i);
            if (page.getVisibility() != View.VISIBLE) {
                continue;
            }
            int content;
            if (page instanceof RecyclerView) {
                RecyclerView rv = (RecyclerView) page;
                RecyclerView.Adapter<?> adapter = rv.getAdapter();
                int count = adapter != null ? adapter.getItemCount() : 0;
                if (count == 0) {
                    content = 0;
                } else {
                    View first = rv.getLayoutManager() != null ? rv.getLayoutManager().findViewByPosition(0) : null;
                    View last = rv.getLayoutManager() != null ? rv.getLayoutManager().findViewByPosition(count - 1) : null;
                    if (first != null && last != null) {
                        content = Math.max(0, last.getBottom() - first.getTop());
                    } else if (rv.getChildCount() > 0) {
                        int span = rv.getChildAt(rv.getChildCount() - 1).getBottom() - rv.getChildAt(0).getTop();
                        // Don't strip protective bottom padding while a freshly switched list hasn't finished layout.
                        content = span >= visible ? Integer.MAX_VALUE / 2 : Math.max(0, span);
                    } else {
                        content = 0;
                    }
                }
            } else if (page instanceof ScrollView && ((ScrollView) page).getChildCount() > 0) {
                content = ((ScrollView) page).getChildAt(0).getMeasuredHeight();
            } else {
                continue;
            }
            // While searching the pages don't scroll the header, so they need no extra room.
            int padding = searching ? basePadding.get(i) : Math.max(basePadding.get(i), visible - content);
            if (Math.abs(page.getPaddingBottom() - padding) > 1) {
                page.setPadding(page.getPaddingLeft(), page.getPaddingTop(), page.getPaddingRight(), padding);
                if (page == activePage) {
                    syncTries = Math.max(syncTries, 3); // its content changed: keep it where the header is
                }
            }
        }
        syncActivePage();
    }

    // After a tab switch or new content, the shown page is scrolled to where the header is (a few tries, as
    // its padding may still change); a scroll by the user ends it.
    private void syncActivePage() {
        View page = activePage;
        if (page == null || syncTries <= 0 || page.getVisibility() == View.GONE) {
            return;
        }
        int c = targetOffset();
        if (page instanceof RecyclerView) {
            RecyclerView rv = (RecyclerView) page;
            if (rv.getScrollState() != RecyclerView.SCROLL_STATE_IDLE || !(rv.getLayoutManager() instanceof LinearLayoutManager)) {
                return;
            }
            RecyclerView.Adapter<?> adapter = rv.getAdapter();
            if (adapter == null || adapter.getItemCount() == 0) {
                syncTries = 0;
                return;
            }
            View first = rv.getLayoutManager().findViewByPosition(0);
            boolean aligned = first != null && Math.abs((rv.getPaddingTop() - first.getTop()) - c) <= 1;
            if (aligned && !rv.isLayoutRequested()) {
                syncTries = 0;
                return;
            }
            syncTries--;
            if (!aligned) {
                scrollPageTo(page, c);
            }
            if (syncTries > 0) {
                page.removeCallbacks(postSyncRunnable);
                page.post(postSyncRunnable);
            }
        } else if (page instanceof ScrollView) {
            int offset = Math.min(offsetOf(page), maxCollapse());
            if (Math.abs(offset - c) <= 1) {
                syncTries = 0;
                return;
            }
            syncTries--;
            scrollPageTo(page, c);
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

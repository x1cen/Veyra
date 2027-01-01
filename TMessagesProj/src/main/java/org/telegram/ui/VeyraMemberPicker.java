package org.telegram.ui;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.GroupCreateUserCell;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.ScaleStateListAnimator;
import org.telegram.ui.Components.SearchField;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;
import org.veyra.client.VeyraScope;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

// Veyra: "Filter by Person" of the Group Action Log (and reusable peer filter sheet for Observation),
// built with Telegram's native SearchField, GroupCreateUserCell, and rounded BottomSheet CTA.
// Members come from the group (its full info for a basic group, channels.getParticipants for a supergroup);
// people found in the log are added, with their number of events. When the group hides its members (and you
// aren't an admin) or can't be reached, Telegram has no list to give: the picker asks for user ids instead.
public final class VeyraMemberPicker {

    public interface Callback {
        // Empty = everyone.
        void onPicked(Set<Long> ids, Map<Long, String> names);
    }

    public static final class PeerOption {
        public final long id;
        public final boolean isUser;
        public final String name;
        public final int count;

        public PeerOption(long id, boolean isUser, String name, int count) {
            this.id = id;
            this.isUser = isUser;
            this.name = name;
            this.count = count;
        }
    }

    public interface PeerCallback {
        // 0 = reset (all chats / everyone).
        void onPicked(long id, String name);
    }

    private VeyraMemberPicker() {
    }

    private static final class Person {
        long id;
        TLGen_User user;
        TLGen_User placeholder; // for people Telegram doesn't know: the cell draws their initials
        String name;
        int events;
        String search;
    }

    // logPeople: ids in the log -> {events}; logNames: their saved names (for people Telegram doesn't know).
    public static void show(BaseFragment fragment, long chatId, Set<Long> selected, Map<Long, int[]> logPeople, Map<Long, String> logNames, Callback callback) {
        if (fragment == null || fragment.getParentActivity() == null) {
            return;
        }
        int account = fragment.getCurrentAccount();
        MessagesController mc = MessagesController.getInstance(account);
        TLGen_Chat chat = chatId != 0 ? mc.getChat(chatId) : null;
        TLGen_ChatFull full = chatId != 0 ? mc.getChatFull(chatId) : null;
        boolean hidden = chat != null && full != null && full.participants_hidden && !ChatObject.hasAdminRights(chat);
        boolean gone = chat == null || ChatObject.isNotInChat(chat) || chat instanceof TLGen_Chat_chatForbidden || chat instanceof TLGen_Chat_channelForbidden;
        if (chatId != 0 && (hidden || gone)) {
            askForIds(fragment, hidden ? "This group hides its members. Enter one or more user IDs separated by commas."
                    : "Member list isn't available for this group. Enter one or more user IDs separated by commas.", selected, callback);
            return;
        }
        Sheet sheet = new Sheet(fragment, chat, full, chatId != 0 && !hidden && !gone, hidden, selected, logPeople, logNames, callback);
        fragment.showDialog(sheet);
        sheet.startLoading();
    }

    // Telegram-styled single-select peer filter sheet (used by Deleted & Edited Messages for Filter by Chat / Person).
    public static void showPeerPicker(BaseFragment fragment, String title, String allLabel, String searchHint,
                                      long selectedId, List<PeerOption> options, PeerCallback callback) {
        if (fragment == null || fragment.getParentActivity() == null || options == null || options.isEmpty()) {
            return;
        }
        PeerSheet sheet = new PeerSheet(fragment, title, allLabel, searchHint, selectedId, options, callback);
        fragment.showDialog(sheet);
    }

    // A Telegram dialog with a floating-header input field for one or more user IDs.
    static void askForIds(BaseFragment fragment, String message, Set<Long> selected, Callback callback) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final Theme.ResourcesProvider rp = fragment.getResourceProvider();
        AlertDialog.Builder builder = new AlertDialog.Builder(context, rp);
        builder.setTitle("Filter by User ID");
        builder.setMessage(message);

        EditTextBoldCursor field = new EditTextBoldCursor(context);
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        field.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        field.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, rp));
        field.setHeaderHintColor(Theme.getColor(Theme.key_dialogTextBlue2, rp));
        field.setTransformHintToHeader(true);
        field.setSupportRtlHint(true);
        field.setHintText("User ID");
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        field.setSingleLine(true);
        field.setGravity((LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL);
        field.setBackground(null);
        field.setLineColors(
                Theme.getColor(Theme.key_dialogInputField, rp),
                Theme.getColor(Theme.key_dialogInputFieldActivated, rp),
                Theme.getColor(Theme.key_text_RedBold, rp));
        field.setCursorColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        field.setCursorSize(AndroidUtilities.dp(20));
        field.setCursorWidth(1.5f);
        field.setPadding(0, 0, 0, 0);
        if (selected != null && !selected.isEmpty()) {
            String joined = TextUtils.join(", ", selected);
            field.setText(joined);
            field.setSelection(joined.length());
        }

        FrameLayout box = new FrameLayout(context);
        box.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 60, Gravity.TOP, 24, 0, 24, 4));
        builder.setView(box);

        final AlertDialog[] dialogRef = new AlertDialog[1];
        Runnable submit = () -> {
            LinkedHashSet<Long> ids = new LinkedHashSet<>();
            String raw = field.getText() != null ? field.getText().toString() : "";
            for (String part : raw.split("[,;\\s]+")) {
                try {
                    long id = Math.abs(Long.parseLong(part.trim()));
                    if (id != 0) {
                        ids.add(id);
                    }
                } catch (NumberFormatException ignore) {
                }
            }
            AndroidUtilities.hideKeyboard(field);
            if (dialogRef[0] != null) {
                dialogRef[0].dismiss();
            }
            callback.onPicked(ids, new HashMap<>());
        };

        field.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN)) {
                submit.run();
                return true;
            }
            return false;
        });

        builder.setPositiveButton(LocaleController.getString(R.string.Apply), (d, w) -> submit.run());
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        if (selected != null && !selected.isEmpty()) {
            builder.setNeutralButton(LocaleController.getString(R.string.Reset), (d, w) -> callback.onPicked(new LinkedHashSet<>(), new HashMap<>()));
        }
        AlertDialog dialog = builder.create();
        dialogRef[0] = dialog;
        dialog.setOnShowListener(d -> {
            field.requestFocus();
            field.setSelection(field.length());
            AndroidUtilities.showKeyboard(field);
        });
        fragment.showDialog(dialog);
    }

    private static TextView createResetPill(Context context, int textColor) {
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
        return resetView;
    }

    private static final class Sheet extends BottomSheet {
        private final BaseFragment fragment;
        private final Theme.ResourcesProvider rp;
        private final TLGen_Chat chat;
        private final TLGen_ChatFull full;
        private final boolean canQuery;
        private final LinkedHashSet<Long> picked = new LinkedHashSet<>();
        private final LinkedHashMap<Long, Person> people = new LinkedHashMap<>();
        private final ArrayList<Person> shown = new ArrayList<>();
        private final Callback callback;
        private final SearchField searchField;
        private final RecyclerListView listView;
        private final TextView emptyView;
        private final TextView resetView;
        private final ButtonWithCounterView button;
        private final TextView subtitle;
        private String query = "";
        private int searchRequest;
        private Runnable searchRunnable;

        Sheet(BaseFragment fragment, TLGen_Chat chat, TLGen_ChatFull full, boolean canQuery, boolean hidden, Set<Long> selected,
              Map<Long, int[]> logPeople, Map<Long, String> logNames, Callback callback) {
            super(fragment.getParentActivity(), true, fragment.getResourceProvider());
            this.fragment = fragment;
            this.rp = fragment.getResourceProvider();
            this.chat = chat;
            this.full = full;
            this.canQuery = canQuery;
            this.callback = callback;
            if (selected != null) {
                picked.addAll(selected);
            }
            final boolean rtl = LocaleController.isRTL;
            final int bgColor = Theme.getColor(Theme.key_dialogBackground, rp);
            final int textColor = Theme.getColor(Theme.key_dialogTextBlack, rp);
            final int grayColor = Theme.getColor(Theme.key_dialogTextGray3, rp);
            final int blueColor = Theme.getColor(Theme.key_dialogTextBlue2, rp);

            smoothKeyboardAnimationEnabled = true;
            fixNavigationBar(bgColor);
            // Full height, and only the close button, back or a tap above it closes it: a drag in the list
            // scrolls the list instead of pulling the sheet down. Set the protected field directly because
            // BottomSheet.setAllowNestedScroll(false) touches containerView, which is null until onCreate().
            setCanDismissWithSwipe(false);
            allowNestedScroll = false;
            Context context = getContext();
            int account = fragment.getCurrentAccount();
            MessagesController mc = MessagesController.getInstance(account);

            // People in the log first (most events first), then the group's members.
            if (logPeople != null) {
                ArrayList<Map.Entry<Long, int[]>> entries = new ArrayList<>(logPeople.entrySet());
                java.util.Collections.sort(entries, (a, b) -> Integer.compare(b.getValue()[0], a.getValue()[0]));
                for (Map.Entry<Long, int[]> en : entries) {
                    Person p = person(mc, en.getKey(), logNames != null ? logNames.get(en.getKey()) : null);
                    p.events = en.getValue()[0];
                }
            }
            for (Long id : picked) {
                person(mc, id, logNames != null ? logNames.get(id) : null);
            }
            if (full != null && full.participants != null && full.participants.participants != null) {
                for (TLRPC.ChatParticipant cp : full.participants.participants) {
                    if (cp != null && cp.user_id > 0) {
                        person(mc, cp.user_id, null);
                    }
                }
            }

            LinearLayout layout = new LinearLayout(context) {
                @Override
                protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                    // Take all the height the sheet may have (it shrinks with the keyboard), below the status bar.
                    if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                        int h = MeasureSpec.getSize(heightMeasureSpec) - AndroidUtilities.statusBarHeight - AndroidUtilities.dp(8);
                        heightMeasureSpec = MeasureSpec.makeMeasureSpec(Math.max(AndroidUtilities.dp(320), h), MeasureSpec.EXACTLY);
                    }
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec);
                }
            };
            layout.setOrientation(LinearLayout.VERTICAL);

            View handle = new View(context);
            handle.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(2), Theme.getColor(Theme.key_sheet_scrollUp, rp)));
            layout.addView(handle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 4, 0, 2));

            FrameLayout titleRow = new FrameLayout(context);
            TextView title = new TextView(context);
            title.setText("Filter by Person");
            title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
            title.setTypeface(AndroidUtilities.bold());
            title.setTextColor(textColor);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            titleRow.addView(title, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL, rtl ? 124 : 22, 0, rtl ? 22 : 124, 0));

            resetView = createResetPill(context, textColor);
            titleRow.addView(resetView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 28,
                    (rtl ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, rtl ? 54 : 0, 0, rtl ? 0 : 54, 0));

            ImageView close = new ImageView(context);
            close.setImageResource(R.drawable.ic_layer_close);
            close.setColorFilter(grayColor);
            close.setScaleType(ImageView.ScaleType.CENTER);
            close.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, rp), Theme.RIPPLE_MASK_CIRCLE_20DP));
            close.setContentDescription(LocaleController.getString(R.string.Close));
            close.setOnClickListener(v -> dismiss());
            titleRow.addView(close, LayoutHelper.createFrame(40, 40,
                    (rtl ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, 10, 0, 10, 0));
            layout.addView(titleRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 46));

            subtitle = new TextView(context);
            subtitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            subtitle.setTextColor(grayColor);
            subtitle.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            layout.addView(subtitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 0, 22, 2));

            // Telegram's native bottom-sheet SearchField (pill background, search icon, animated clear button, RTL).
            searchField = new SearchField(context, true, 14, rp) {
                @Override
                public void onTextChange(String text) {
                    query = text != null ? text.trim().toLowerCase() : "";
                    filter();
                    searchServer();
                }
            };
            searchField.setHint(hidden ? "Search or enter user ID" : "Search members or user ID");
            searchField.getSearchEditText().setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            layout.addView(searchField, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 54));

            // "Enter a User ID" as a Telegram action row (like "Add Members"): tinted circle icon, accent title, subtitle, press ripple.
            LinearLayout idRow = new LinearLayout(context);
            idRow.setOrientation(LinearLayout.HORIZONTAL);
            idRow.setGravity(Gravity.CENTER_VERTICAL);
            idRow.setBackground(Theme.getSelectorDrawable(false));
            FrameLayout idIconBox = new FrameLayout(context);
            GradientDrawable idIconBg = new GradientDrawable();
            idIconBg.setShape(GradientDrawable.OVAL);
            idIconBg.setColor(Theme.multAlpha(blueColor, 0.14f));
            idIconBox.setBackground(idIconBg);
            ImageView idIcon = new ImageView(context);
            idIcon.setImageResource(R.drawable.msg_addcontact);
            idIcon.setColorFilter(blueColor);
            idIcon.setScaleType(ImageView.ScaleType.CENTER);
            idIconBox.addView(idIcon, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            LinearLayout idTexts = new LinearLayout(context);
            idTexts.setOrientation(LinearLayout.VERTICAL);
            TextView idTitle = new TextView(context);
            idTitle.setText("Enter User ID");
            idTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            idTitle.setTypeface(AndroidUtilities.bold());
            idTitle.setTextColor(blueColor);
            idTitle.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            idTexts.addView(idTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            TextView idHint = new TextView(context);
            idHint.setText("Filter by numeric user ID");
            idHint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            idHint.setTextColor(grayColor);
            idHint.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            idTexts.addView(idHint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));
            if (rtl) {
                idRow.addView(idTexts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 12, 0, 16, 0));
                idRow.addView(idIconBox, LayoutHelper.createLinear(44, 44, Gravity.CENTER_VERTICAL, 0, 0, 14, 0));
            } else {
                idRow.addView(idIconBox, LayoutHelper.createLinear(44, 44, Gravity.CENTER_VERTICAL, 14, 0, 0, 0));
                idRow.addView(idTexts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 16, 0, 12, 0));
            }
            idRow.setOnClickListener(v -> {
                dismiss();
                askForIds(fragment, "Enter one or more user IDs separated by commas.", picked, callback);
            });
            layout.addView(idRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 58));

            View divider = new View(context);
            divider.setBackgroundColor(Theme.getColor(Theme.key_divider, rp));
            layout.addView(divider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));
            divider.getLayoutParams().height = Math.max(1, AndroidUtilities.dp(0.5f));

            FrameLayout listContainer = new FrameLayout(context);
            listView = new RecyclerListView(context, rp);
            listView.setLayoutManager(new LinearLayoutManager(context));
            listView.setVerticalScrollBarEnabled(false);
            listView.setAdapter(new Adapter());
            listView.setOnItemClickListener((view, position) -> {
                if (position < 0 || position >= shown.size()) {
                    return;
                }
                Person p = shown.get(position);
                if (!picked.remove(p.id)) {
                    picked.add(p.id);
                }
                if (view instanceof GroupCreateUserCell) {
                    ((GroupCreateUserCell) view).setChecked(picked.contains(p.id), true);
                }
                updateButton();
            });
            listContainer.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            emptyView = new TextView(context);
            emptyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            emptyView.setTextColor(grayColor);
            emptyView.setGravity(Gravity.CENTER);
            emptyView.setVisibility(View.GONE);
            listContainer.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 28, 24, 28, 24));
            layout.addView(listContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

            View footerDivider = new View(context);
            footerDivider.setBackgroundColor(Theme.getColor(Theme.key_divider, rp));
            layout.addView(footerDivider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));
            footerDivider.getLayoutParams().height = Math.max(1, AndroidUtilities.dp(0.5f));

            button = new ButtonWithCounterView(context, rp).setRound();
            button.setOnClickListener(v -> {
                dismiss();
                HashMap<Long, String> names = new HashMap<>();
                for (Long id : picked) {
                    Person p = people.get(id);
                    if (p != null) {
                        names.put(id, p.name);
                    }
                }
                callback.onPicked(new LinkedHashSet<>(picked), names);
            });
            layout.addView(button, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 16, 10, 16, 12));

            resetView.setOnClickListener(v -> {
                picked.clear();
                if (listView.getAdapter() != null) {
                    listView.getAdapter().notifyDataSetChanged();
                }
                updateButton(true);
            });

            setCustomView(layout);
            filter();
            updateButton(false);
        }

        void startLoading() {
            if (!canQuery || chat == null) {
                return;
            }
            if (ChatObject.isChannel(chat)) {
                loadMembers(null);
            } else if (full == null) {
                MessagesController.getInstance(fragment.getCurrentAccount()).loadFullChat(chat.id, 0, true);
            }
        }

        @Override
        public void dismiss() {
            if (searchRunnable != null) {
                AndroidUtilities.cancelRunOnUIThread(searchRunnable);
                searchRunnable = null;
            }
            if (searchField != null) {
                searchField.hideKeyboard();
            }
            super.dismiss();
        }

        private Person person(MessagesController mc, long id, String savedName) {
            Person p = people.get(id);
            if (p == null) {
                p = new Person();
                p.id = id;
                people.put(id, p);
            }
            if (p.user == null) {
                p.user = mc.getUser(id);
            }
            String name = p.user != null ? UserObject.getUserName(p.user) : !TextUtils.isEmpty(savedName) ? savedName : p.name;
            p.name = !TextUtils.isEmpty(name) ? name : "User " + id;
            String username = p.user != null ? UserObject.getPublicUsername(p.user) : null;
            p.search = (p.name + " " + (username != null ? username : "") + " " + id).toLowerCase();
            return p;
        }

        // Supergroups: recent members, or the server's search for the query.
        private void loadMembers(String q) {
            if (chat == null) {
                return;
            }
            int account = fragment.getCurrentAccount();
            TLMethod_channels_getParticipants req = new TLMethod_channels_getParticipants();
            req.channel = MessagesController.getInputChannel(chat);
            if (q == null) {
                req.filter = new TLGen_ChannelParticipantsFilter_channelParticipantsRecent();
            } else {
                TLGen_ChannelParticipantsFilter_channelParticipantsSearch search = new TLGen_ChannelParticipantsFilter_channelParticipantsSearch();
                search.q = q;
                req.filter = search;
            }
            req.offset = 0;
            req.limit = 200;
            final int requestId = ++searchRequest;
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                if (!(response instanceof TLGen_channels_ChannelParticipants_channelParticipants) || !isShowing() || fragment.getParentActivity() == null) {
                    return;
                }
                TLGen_channels_ChannelParticipants_channelParticipants res = (TLGen_channels_ChannelParticipants_channelParticipants) response;
                MessagesController mc = MessagesController.getInstance(account);
                if (res.users != null) {
                    mc.putUsers(res.users, false);
                }
                if (res.chats != null) {
                    mc.putChats(res.chats, false);
                }
                if (res.participants != null) {
                    for (TLRPC.ChannelParticipant participant : res.participants) {
                        if (participant == null) {
                            continue;
                        }
                        long id = MessageObject.getPeerId(participant.peer);
                        if (id <= 0) {
                            id = participant.user_id;
                        }
                        if (id > 0) {
                            person(mc, id, null);
                        }
                    }
                }
                if (q == null || requestId == searchRequest) {
                    filter();
                    updateButton(true);
                }
            }));
        }

        private void searchServer() {
            if (searchRunnable != null) {
                AndroidUtilities.cancelRunOnUIThread(searchRunnable);
                searchRunnable = null;
            }
            if (!canQuery || !ChatObject.isChannel(chat) || query.length() < 2) {
                return;
            }
            final String q = query;
            AndroidUtilities.runOnUIThread(searchRunnable = () -> loadMembers(q), 350);
        }

        private void filter() {
            shown.clear();
            for (Person p : people.values()) {
                if (query.isEmpty() || p.search.contains(query)) {
                    shown.add(p);
                }
            }
            // A number typed into the search that nobody matches can still be picked.
            if (shown.isEmpty() && query.matches("\\d{3,}")) {
                try {
                    Person p = person(MessagesController.getInstance(fragment.getCurrentAccount()), Long.parseLong(query), null);
                    shown.add(p);
                } catch (NumberFormatException ignore) {
                }
            }
            if (emptyView != null) {
                boolean empty = shown.isEmpty();
                emptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
                if (empty) {
                    emptyView.setText(!query.isEmpty()
                            ? LocaleController.getString(R.string.NoResult)
                            : canQuery ? "Loading members…" : "No people yet");
                }
            }
            if (listView.getAdapter() != null) {
                listView.getAdapter().notifyDataSetChanged();
            }
        }

        private void updateButton() {
            updateButton(true);
        }

        private void updateButton(boolean animated) {
            int n = picked.size();
            button.setText(n == 0 ? "Show Everyone" : n == 1 ? "Show 1 Person" : "Show " + n + " People", animated);
            resetView.setVisibility(n > 0 ? View.VISIBLE : View.GONE);
            int members = people.size();
            subtitle.setText(n > 0 ? n + " selected"
                    : members == 0 ? (canQuery ? "Loading members…" : "No people yet")
                    : members == 1 ? "1 person" : members + " people");
        }

        private final class Adapter extends RecyclerListView.SelectionAdapter {
            @Override
            public boolean isEnabled(RecyclerView.ViewHolder holder) {
                return true;
            }

            @NonNull
            @Override
            public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                GroupCreateUserCell cell = new GroupCreateUserCell(parent.getContext(), 1, 0, false, false, rp);
                cell.setBackground(Theme.getSelectorDrawable(false));
                cell.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return new RecyclerListView.Holder(cell);
            }

            @Override
            public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
                Person p = shown.get(position);
                GroupCreateUserCell cell = (GroupCreateUserCell) holder.itemView;
                String status = p.events > 0 ? (p.events == 1 ? "1 event" : p.events + " events") : p.user == null ? "ID " + p.id : null;
                if (p.user == null && p.placeholder == null) {
                    p.placeholder = new TLGen_User_user();
                    p.placeholder.id = p.id;
                    p.placeholder.first_name = p.name;
                }
                cell.setObject(p.user != null ? p.user : p.placeholder, p.name, status); // null: Telegram's last seen
                cell.setChecked(picked.contains(p.id), false);
            }

            @Override
            public int getItemCount() {
                return shown.size();
            }
        }
    }

    // Telegram-styled single-select peer picker sheet with avatars, native SearchField, and Reset pill.
    private static final class PeerSheet extends BottomSheet {
        private static final class Entry {
            final PeerOption option;
            final TLObject peer;
            final String search;

            Entry(PeerOption option, TLObject peer, String search) {
                this.option = option;
                this.peer = peer;
                this.search = search;
            }
        }

        private final Theme.ResourcesProvider rp;
        private final ArrayList<Entry> allEntries = new ArrayList<>();
        private final ArrayList<Entry> shown = new ArrayList<>();
        private final long selectedId;
        private final SearchField searchField;
        private final RecyclerListView listView;
        private final TextView emptyView;
        private String query = "";

        PeerSheet(BaseFragment fragment, String title, String allLabel, String searchHint,
                  long selectedId, List<PeerOption> options, PeerCallback callback) {
            super(fragment.getParentActivity(), true, fragment.getResourceProvider());
            this.rp = fragment.getResourceProvider();
            this.selectedId = selectedId;

            final boolean rtl = LocaleController.isRTL;
            final int account = fragment.getCurrentAccount();
            final int bgColor = Theme.getColor(Theme.key_dialogBackground, rp);
            final int textColor = Theme.getColor(Theme.key_dialogTextBlack, rp);
            final int grayColor = Theme.getColor(Theme.key_dialogTextGray3, rp);

            smoothKeyboardAnimationEnabled = true;
            fixNavigationBar(bgColor);
            setCanDismissWithSwipe(false);
            allowNestedScroll = false;

            MessagesController mc = MessagesController.getInstance(account);
            for (int i = 0; i < options.size(); i++) {
                PeerOption opt = options.get(i);
                TLObject peer = resolvePeer(account, mc, opt);
                String name = !TextUtils.isEmpty(opt.name) ? opt.name : String.valueOf(opt.id);
                String username = null;
                if (peer instanceof TLGen_User) {
                    username = UserObject.getPublicUsername((TLGen_User) peer);
                } else if (peer instanceof TLGen_Chat) {
                    username = ((TLGen_Chat) peer).username;
                }
                String search = (name + " " + (username != null ? username : "") + " " + opt.id).toLowerCase();
                allEntries.add(new Entry(opt, peer, search));
            }

            Context context = getContext();
            LinearLayout layout = new LinearLayout(context) {
                @Override
                protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                    if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                        int maxH = MeasureSpec.getSize(heightMeasureSpec) - AndroidUtilities.statusBarHeight - AndroidUtilities.dp(8);
                        int desired = AndroidUtilities.dp(186) + Math.min(allEntries.size(), 7) * AndroidUtilities.dp(58);
                        int h = Math.min(maxH, Math.max(AndroidUtilities.dp(300), desired));
                        heightMeasureSpec = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY);
                    }
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec);
                }
            };
            layout.setOrientation(LinearLayout.VERTICAL);

            View handle = new View(context);
            handle.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(2), Theme.getColor(Theme.key_sheet_scrollUp, rp)));
            layout.addView(handle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 4, 0, 2));

            FrameLayout titleRow = new FrameLayout(context);
            TextView titleView = new TextView(context);
            titleView.setText(title);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setTextColor(textColor);
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            titleView.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            titleRow.addView(titleView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL, rtl ? 124 : 22, 0, rtl ? 22 : 124, 0));

            if (selectedId != 0) {
                TextView resetView = createResetPill(context, textColor);
                resetView.setOnClickListener(v -> {
                    dismiss();
                    if (callback != null) {
                        callback.onPicked(0, null);
                    }
                });
                titleRow.addView(resetView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 28,
                        (rtl ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, rtl ? 54 : 0, 0, rtl ? 0 : 54, 0));
            }

            ImageView close = new ImageView(context);
            close.setImageResource(R.drawable.ic_layer_close);
            close.setColorFilter(grayColor);
            close.setScaleType(ImageView.ScaleType.CENTER);
            close.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, rp), Theme.RIPPLE_MASK_CIRCLE_20DP));
            close.setContentDescription(LocaleController.getString(R.string.Close));
            close.setOnClickListener(v -> dismiss());
            titleRow.addView(close, LayoutHelper.createFrame(40, 40,
                    (rtl ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, 10, 0, 10, 0));
            layout.addView(titleRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 46));

            searchField = new SearchField(context, true, 14, rp) {
                @Override
                public void onTextChange(String text) {
                    query = text != null ? text.trim().toLowerCase() : "";
                    filter();
                }
            };
            searchField.setHint(!TextUtils.isEmpty(searchHint) ? searchHint : LocaleController.getString(R.string.Search));
            searchField.getSearchEditText().setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            layout.addView(searchField, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 54));

            View divider = new View(context);
            divider.setBackgroundColor(Theme.getColor(Theme.key_divider, rp));
            layout.addView(divider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));
            divider.getLayoutParams().height = Math.max(1, AndroidUtilities.dp(0.5f));

            FrameLayout listContainer = new FrameLayout(context);
            listView = new RecyclerListView(context, rp);
            listView.setLayoutManager(new LinearLayoutManager(context));
            listView.setVerticalScrollBarEnabled(false);
            listView.setAdapter(new PeerAdapter());
            listView.setOnItemClickListener((view, position) -> {
                if (position < 0 || position >= shown.size()) {
                    return;
                }
                Entry e = shown.get(position);
                dismiss();
                if (callback != null) {
                    callback.onPicked(e.option.id, e.option.name);
                }
            });
            listContainer.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            emptyView = new TextView(context);
            emptyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            emptyView.setTextColor(grayColor);
            emptyView.setGravity(Gravity.CENTER);
            emptyView.setText(LocaleController.getString(R.string.NoResult));
            emptyView.setVisibility(View.GONE);
            listContainer.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 28, 24, 28, 24));
            layout.addView(listContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

            if (selectedId != 0 && !TextUtils.isEmpty(allLabel)) {
                View footerDivider = new View(context);
                footerDivider.setBackgroundColor(Theme.getColor(Theme.key_divider, rp));
                layout.addView(footerDivider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));
                footerDivider.getLayoutParams().height = Math.max(1, AndroidUtilities.dp(0.5f));

                ButtonWithCounterView showAll = new ButtonWithCounterView(context, rp).setRound();
                showAll.setText("Show " + allLabel, false);
                showAll.setOnClickListener(v -> {
                    dismiss();
                    if (callback != null) {
                        callback.onPicked(0, null);
                    }
                });
                layout.addView(showAll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 16, 10, 16, 12));
            }

            setCustomView(layout);
            filter();
        }

        private static TLObject resolvePeer(int account, MessagesController mc, PeerOption opt) {
            if (org.telegram.messenger.DialogObject.isEncryptedDialog(opt.id)) {
                TLRPC.EncryptedChat enc = mc.getEncryptedChat(org.telegram.messenger.DialogObject.getEncryptedChatId(opt.id));
                if (enc != null) {
                    TLGen_User u = mc.getUser(enc.user_id);
                    if (u == null) {
                        u = VeyraScope.findUser(account, enc.user_id);
                    }
                    if (u != null) {
                        return u;
                    }
                }
                TLGen_User_user placeholder = new TLGen_User_user();
                placeholder.id = Math.abs(opt.id);
                placeholder.first_name = !TextUtils.isEmpty(opt.name) ? opt.name : "Secret Chat";
                return placeholder;
            }
            if (opt.isUser || opt.id > 0) {
                TLGen_User u = mc.getUser(opt.id);
                if (u == null) {
                    u = VeyraScope.findUser(account, opt.id);
                }
                if (u != null) {
                    return u;
                }
                TLGen_User_user placeholder = new TLGen_User_user();
                placeholder.id = Math.abs(opt.id);
                placeholder.first_name = !TextUtils.isEmpty(opt.name) ? opt.name : "User " + opt.id;
                return placeholder;
            }
            long chatId = Math.abs(opt.id);
            TLGen_Chat c = mc.getChat(chatId);
            if (c == null) {
                c = VeyraScope.findChat(account, chatId);
            }
            if (c != null) {
                return c;
            }
            TLGen_Chat_chat placeholder = new TLGen_Chat_chat();
            placeholder.id = chatId;
            placeholder.title = !TextUtils.isEmpty(opt.name) ? opt.name : "Chat " + chatId;
            return placeholder;
        }

        private void filter() {
            shown.clear();
            for (int i = 0; i < allEntries.size(); i++) {
                Entry e = allEntries.get(i);
                if (query.isEmpty() || e.search.contains(query)) {
                    shown.add(e);
                }
            }
            if (emptyView != null) {
                emptyView.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
            }
            if (listView.getAdapter() != null) {
                listView.getAdapter().notifyDataSetChanged();
            }
        }

        @Override
        public void dismiss() {
            if (searchField != null) {
                searchField.hideKeyboard();
            }
            super.dismiss();
        }

        private final class PeerAdapter extends RecyclerListView.SelectionAdapter {
            @Override
            public boolean isEnabled(RecyclerView.ViewHolder holder) {
                return true;
            }

            @NonNull
            @Override
            public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                GroupCreateUserCell cell = new GroupCreateUserCell(parent.getContext(), 1, 0, false, false, rp);
                cell.setBackground(Theme.getSelectorDrawable(false));
                cell.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return new RecyclerListView.Holder(cell);
            }

            @Override
            public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
                Entry e = shown.get(position);
                GroupCreateUserCell cell = (GroupCreateUserCell) holder.itemView;
                String status = e.option.count == 1 ? "1 message" : e.option.count + " messages";
                cell.setObject(e.peer, e.option.name, status);
                cell.setChecked(selectedId != 0 && e.option.id == selectedId, false);
            }

            @Override
            public int getItemCount() {
                return shown.size();
            }
        }
    }
}

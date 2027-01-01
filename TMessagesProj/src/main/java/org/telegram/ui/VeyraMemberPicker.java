package org.telegram.ui;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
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
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

// Veyra: "Filter by Person" of the Group Action Log, as Telegram's member lists: photo, name, status and a
// check box, a search field (names, usernames, ids; in a supergroup also the server's member search), any
// number of people. Members come from the group (its full info for a basic group, channels.getParticipants
// for a supergroup); people found in the log are added, with their number of events. When the group hides
// its members (and you aren't an admin) or can't be reached, Telegram has no list to give: the picker asks
// for user ids instead.
public final class VeyraMemberPicker {

    public interface Callback {
        // Empty = everyone.
        void onPicked(Set<Long> ids, Map<Long, String> names);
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
            askForIds(fragment, hidden ? "This group hides its members. Enter the user ID of the person to show; separate several with commas."
                    : "Telegram can't list this group's members. Enter the user ID of the person to show; separate several with commas.", selected, callback);
            return;
        }
        Sheet sheet = new Sheet(fragment, chat, full, chatId != 0 && !hidden && !gone, hidden, selected, logPeople, logNames, callback);
        fragment.showDialog(sheet);
        sheet.startLoading();
    }

    // A Telegram dialog with a number field: one or more user ids.
    static void askForIds(BaseFragment fragment, String message, Set<Long> selected, Callback callback) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle("Filter by User ID");
        builder.setMessage(message);
        EditTextBoldCursor field = new EditTextBoldCursor(context);
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        field.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        field.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        field.setHint("User ID");
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setSingleLine(true);
        field.setBackground(null);
        field.setLineColors(Theme.getColor(Theme.key_dialogInputField), Theme.getColor(Theme.key_dialogInputFieldActivated), Theme.getColor(Theme.key_text_RedBold));
        field.setCursorColor(Theme.getColor(Theme.key_dialogTextBlack));
        field.setCursorSize(AndroidUtilities.dp(20));
        field.setCursorWidth(1.5f);
        field.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(6));
        if (selected != null && !selected.isEmpty()) {
            field.setText(TextUtils.join(", ", selected));
        }
        FrameLayout box = new FrameLayout(context);
        box.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 0, 24, 6));
        builder.setView(box);
        builder.setPositiveButton("Show", (d, w) -> {
            LinkedHashSet<Long> ids = new LinkedHashSet<>();
            for (String part : field.getText().toString().split("[,;\\s]+")) {
                try {
                    long id = Math.abs(Long.parseLong(part.trim()));
                    if (id != 0) {
                        ids.add(id);
                    }
                } catch (NumberFormatException ignore) {
                }
            }
            callback.onPicked(ids, new HashMap<>());
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        if (selected != null && !selected.isEmpty()) {
            builder.setNeutralButton("Everyone", (d, w) -> callback.onPicked(new LinkedHashSet<>(), new HashMap<>()));
        }
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> {
            field.requestFocus();
            AndroidUtilities.showKeyboard(field);
        });
        fragment.showDialog(dialog);
    }

    private static final class Sheet extends BottomSheet {
        private final BaseFragment fragment;
        private final TLGen_Chat chat;
        private final TLGen_ChatFull full;
        private final boolean canQuery;
        private final LinkedHashSet<Long> picked = new LinkedHashSet<>();
        private final LinkedHashMap<Long, Person> people = new LinkedHashMap<>();
        private final ArrayList<Person> shown = new ArrayList<>();
        private final Callback callback;
        private final RecyclerListView listView;
        private final ButtonWithCounterView button;
        private final TextView subtitle;
        private String query = "";
        private int searchRequest;
        private Runnable searchRunnable;

        Sheet(BaseFragment fragment, TLGen_Chat chat, TLGen_ChatFull full, boolean canQuery, boolean hidden, Set<Long> selected,
              Map<Long, int[]> logPeople, Map<Long, String> logNames, Callback callback) {
            super(fragment.getParentActivity(), true, fragment.getResourceProvider());
            this.fragment = fragment;
            this.chat = chat;
            this.full = full;
            this.canQuery = canQuery;
            this.callback = callback;
            if (selected != null) {
                picked.addAll(selected);
            }
            fixNavigationBar();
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

            FrameLayout titleRow = new FrameLayout(context);
            ImageView close = new ImageView(context);
            close.setImageResource(R.drawable.ic_layer_close);
            close.setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            close.setScaleType(ImageView.ScaleType.CENTER);
            close.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), Theme.RIPPLE_MASK_CIRCLE_20DP));
            close.setContentDescription("Close");
            close.setOnClickListener(v -> dismiss());
            titleRow.addView(close, LayoutHelper.createFrame(40, 40, (LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, 10, 0, 10, 0));
            layout.addView(titleRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 44));

            TextView title = new TextView(context);
            title.setText("Filter by Person");
            title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
            title.setTypeface(AndroidUtilities.bold());
            title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            title.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            titleRow.addView(title, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 22, 0, 62, 0));

            subtitle = new TextView(context);
            subtitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            subtitle.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            subtitle.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
            layout.addView(subtitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 2, 22, 10));

            // Search field in a rounded grey box, as Telegram's sheets have it.
            LinearLayout searchBox = new LinearLayout(context);
            searchBox.setOrientation(LinearLayout.HORIZONTAL);
            searchBox.setGravity(Gravity.CENTER_VERTICAL);
            GradientDrawable searchBg = new GradientDrawable();
            searchBg.setCornerRadius(AndroidUtilities.dp(18));
            searchBg.setColor(Theme.getColor(Theme.key_graySection));
            searchBox.setBackground(searchBg);
            ImageView searchIcon = new ImageView(context);
            searchIcon.setImageResource(R.drawable.outline_header_search);
            searchIcon.setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            searchIcon.setScaleType(ImageView.ScaleType.CENTER);
            searchBox.addView(searchIcon, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL, 4, 0, 0, 0));
            EditTextBoldCursor search = new EditTextBoldCursor(context);
            search.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            search.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            search.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            search.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            search.setCursorSize(AndroidUtilities.dp(18));
            search.setCursorWidth(1.5f);
            search.setBackground(null);
            search.setSingleLine(true);
            search.setHint(hidden ? "Search the log, or type a user ID" : "Search members or type a user ID");
            search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            search.setPadding(AndroidUtilities.dp(4), 0, AndroidUtilities.dp(12), 0);
            searchBox.addView(search, LayoutHelper.createLinear(0, 36, 1f, Gravity.CENTER_VERTICAL));
            layout.addView(searchBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 36, 14, 0, 14, 6));

            listView = new RecyclerListView(context);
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
            // "Enter a User ID" as a Telegram action row (like "Add Members"): a tinted round icon, blue title,
            // a hint below, and the list's press ripple.
            int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4);
            LinearLayout idRow = new LinearLayout(context);
            idRow.setOrientation(LinearLayout.HORIZONTAL);
            idRow.setGravity(Gravity.CENTER_VERTICAL);
            idRow.setBackground(Theme.getSelectorDrawable(false));
            FrameLayout idIconBox = new FrameLayout(context);
            GradientDrawable idIconBg = new GradientDrawable();
            idIconBg.setShape(GradientDrawable.OVAL);
            idIconBg.setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(blue, 0x24));
            idIconBox.setBackground(idIconBg);
            ImageView idIcon = new ImageView(context);
            idIcon.setImageResource(R.drawable.msg_addcontact);
            idIcon.setColorFilter(blue);
            idIcon.setScaleType(ImageView.ScaleType.CENTER);
            idIconBox.addView(idIcon, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            LinearLayout idTexts = new LinearLayout(context);
            idTexts.setOrientation(LinearLayout.VERTICAL);
            TextView idTitle = new TextView(context);
            idTitle.setText("Enter a User ID");
            idTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            idTitle.setTypeface(AndroidUtilities.bold());
            idTitle.setTextColor(blue);
            idTexts.addView(idTitle);
            TextView idHint = new TextView(context);
            idHint.setText("Someone who isn't in the list");
            idHint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            idHint.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            idTexts.addView(idHint, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));
            if (LocaleController.isRTL) {
                idRow.addView(idTexts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 12, 0, 16, 0));
                idRow.addView(idIconBox, LayoutHelper.createLinear(46, 46, Gravity.CENTER_VERTICAL, 0, 0, 14, 0));
            } else {
                idRow.addView(idIconBox, LayoutHelper.createLinear(46, 46, Gravity.CENTER_VERTICAL, 14, 0, 0, 0));
                idRow.addView(idTexts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 16, 0, 12, 0));
            }
            idRow.setOnClickListener(v -> {
                dismiss();
                askForIds(fragment, "Enter the user ID of the person to show; separate several with commas.", picked, callback);
            });
            layout.addView(idRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 60, 0, 2, 0, 2));

            View divider = new View(context);
            divider.setBackgroundColor(Theme.getColor(Theme.key_divider));
            layout.addView(divider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 0, 0, 0, 0));
            divider.getLayoutParams().height = Math.max(1, AndroidUtilities.dp(0.5f));

            layout.addView(listView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

            button = new ButtonWithCounterView(context, fragment.getResourceProvider());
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
            layout.addView(button, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 16, 8, 16, 12));

            search.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                }

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {
                }

                @Override
                public void afterTextChanged(Editable s) {
                    query = s != null ? s.toString().trim().toLowerCase() : "";
                    filter();
                    searchServer();
                }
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
                GroupCreateUserCell cell = new GroupCreateUserCell(parent.getContext(), 1, 0, false);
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
}

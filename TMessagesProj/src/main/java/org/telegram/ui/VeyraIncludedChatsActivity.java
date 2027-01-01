package org.telegram.ui;

import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.DialogObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLObject;
import org.telegram.tlgen.*;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.GroupCreateUserCell;
import org.telegram.ui.Components.EmptyTextProgressView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.veyra.client.VeyraScope;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;

// Veyra: Included Chats for one VeyraScope. Every chat is ticked by the scope rules (Chat Types,
// folders); tapping a chat flips it and stores a manual change for that chat only. Tabs narrow
// the list by chat type, "Changed" shows only chats with a manual change, and the subtitle counts
// the chats in scope. With Limit Scope off every chat is ticked and a manual change can only
// leave a chat out.
public class VeyraIncludedChatsActivity extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int MENU_SYNC = 2;

    private static final int TAB_ALL = 0;
    private static final int TAB_PRIVATE = 1;
    private static final int TAB_GROUPS = 2;
    private static final int TAB_CHANNELS = 3;
    private static final int TAB_BOTS = 4;
    private static final int TAB_CHANGED = 5;

    private final int scopeId;
    private final VeyraScope scope;

    private RecyclerListView listView;
    private ListAdapter listAdapter;
    private EmptyTextProgressView emptyView;
    private VeyraSettingsBaseActivity.TabsCell tabsCell;
    private VeyraSettingsRow tabsRow;

    private final ArrayList<TLObject> allChats = new ArrayList<>();
    private final ArrayList<TLObject> shown = new ArrayList<>();
    private int currentTab = TAB_ALL;
    private String query = "";

    public VeyraIncludedChatsActivity(int scopeId) {
        this.scopeId = scopeId;
        this.scope = VeyraScope.byId(scopeId);
    }

    @Override
    public boolean onFragmentCreate() {
        if (scope == null) {
            return false;
        }
        loadChats();
        return super.onFragmentCreate();
    }

    private void loadChats() {
        allChats.clear();
        HashSet<Long> seen = new HashSet<>();
        ArrayList<TLGen_Dialog> dialogs = getMessagesController().getAllDialogs();
        if (dialogs != null) {
            for (int a = 0; a < dialogs.size(); a++) {
                TLGen_Dialog d = dialogs.get(a);
                if (d != null) {
                    addChat(d.id, seen);
                }
            }
        }
        // Chats with a manual change stay visible even if they left the dialog list.
        ArrayList<Long> ids = scope.getOverrideIds(currentAccount);
        for (int a = 0; a < ids.size(); a++) {
            addChat(ids.get(a), seen);
        }
        Collections.sort(allChats, (o1, o2) -> {
            int t1 = typeOrder(getDialogId(o1));
            int t2 = typeOrder(getDialogId(o2));
            if (t1 != t2) {
                return t1 - t2;
            }
            return getName(o1).compareToIgnoreCase(getName(o2));
        });
    }

    private void addChat(long did, HashSet<Long> seen) {
        if (did == 0 || seen.contains(did) || DialogObject.isEncryptedDialog(did)) {
            return;
        }
        // Chat types this feature never covers (e.g. channels/bots for reaction history) aren't listed.
        if (scope.isLockedType(currentAccount, did)) {
            return;
        }
        TLObject obj = null;
        if (did > 0) {
            TLGen_User user = VeyraScope.findUser(currentAccount, did);
            if (user != null && !UserObject.isDeleted(user)) {
                obj = user;
            }
        } else {
            TLGen_Chat chat = VeyraScope.findChat(currentAccount, -did);
            if (chat != null) {
                obj = chat;
            }
        }
        if (obj != null) {
            seen.add(did);
            allChats.add(obj);
        }
    }

    private int typeOrder(long did) {
        int t = VeyraScope.classify(currentAccount, did);
        return t < 0 ? VeyraScope.PEER_COUNT : t;
    }

    private boolean matchesTab(long did) {
        switch (currentTab) {
            case TAB_PRIVATE: return VeyraScope.classify(currentAccount, did) == VeyraScope.PEER_PRIVATE;
            case TAB_BOTS: return VeyraScope.classify(currentAccount, did) == VeyraScope.PEER_BOT;
            case TAB_GROUPS: {
                int t = VeyraScope.classify(currentAccount, did);
                return t == VeyraScope.PEER_PRIVATE_GROUP || t == VeyraScope.PEER_PUBLIC_GROUP;
            }
            case TAB_CHANNELS: {
                int t = VeyraScope.classify(currentAccount, did);
                return t == VeyraScope.PEER_PRIVATE_CHANNEL || t == VeyraScope.PEER_PUBLIC_CHANNEL;
            }
            case TAB_CHANGED: return scope.getOverride(currentAccount, did) != null;
            default: return true;
        }
    }

    private void applyFilter() {
        shown.clear();
        String q = query == null ? "" : query.trim().toLowerCase();
        for (int a = 0; a < allChats.size(); a++) {
            TLObject obj = allChats.get(a);
            if (!matchesTab(getDialogId(obj))) {
                continue;
            }
            if (!TextUtils.isEmpty(q) && !getName(obj).toLowerCase().contains(q) && !getUsername(obj).toLowerCase().contains(q)) {
                continue;
            }
            shown.add(obj);
        }
        if (emptyView != null) {
            emptyView.setText(currentTab == TAB_CHANGED && TextUtils.isEmpty(q) ? "No exceptions" : "No chats");
        }
        if (listAdapter != null) {
            listAdapter.notifyDataSetChanged();
        }
        updateSubtitle();
    }

    private static long getDialogId(TLObject obj) {
        if (obj instanceof TLGen_User) {
            return ((TLGen_User) obj).id;
        } else if (obj instanceof TLGen_Chat) {
            return -((TLGen_Chat) obj).id;
        }
        return 0;
    }

    private String getName(TLObject obj) {
        if (obj instanceof TLGen_User) {
            TLGen_User user = (TLGen_User) obj;
            if (UserObject.isUserSelf(user)) {
                return "Saved Messages";
            }
            String n = UserObject.getUserName(user);
            return n != null ? n : "";
        } else if (obj instanceof TLGen_Chat) {
            String t = ((TLGen_Chat) obj).title;
            return t != null ? t : "";
        }
        return "";
    }

    private static String getUsername(TLObject obj) {
        String u = null;
        if (obj instanceof TLGen_User) {
            u = ((TLGen_User) obj).username;
        } else if (obj instanceof TLGen_Chat) {
            u = ((TLGen_Chat) obj).username;
        }
        return u != null ? u : "";
    }

    private String getStatus(long did) {
        String type;
        int peer = VeyraScope.classify(currentAccount, did);
        switch (peer) {
            case VeyraScope.PEER_PRIVATE:
                type = VeyraScope.isContactChat(currentAccount, did) ? "Contact" : "Non-Contact";
                break;
            case VeyraScope.PEER_BOT: type = "Bot"; break;
            case VeyraScope.PEER_PRIVATE_GROUP: type = "Private Group"; break;
            case VeyraScope.PEER_PUBLIC_GROUP: type = "Public Group"; break;
            case VeyraScope.PEER_PRIVATE_CHANNEL: type = "Private Channel"; break;
            case VeyraScope.PEER_PUBLIC_CHANNEL: type = "Public Channel"; break;
            default: type = "Chat"; break;
        }
        if (peer == VeyraScope.PEER_PRIVATE_GROUP || peer == VeyraScope.PEER_PUBLIC_GROUP) {
            int size = VeyraScope.groupSize(currentAccount, did, scope.effectiveThreshold(currentAccount));
            if (size == VeyraScope.SIZE_SMALL) {
                type += " · Small";
            } else if (size == VeyraScope.SIZE_LARGE) {
                type += " · Large";
            }
        }
        Boolean override = scope.getOverride(currentAccount, did);
        if (override != null) {
            return type + (override ? " · Always on" : " · Always off");
        }
        return type;
    }

    private boolean isChecked(long did) {
        return scope.isInScope(currentAccount, did, true);
    }

    private void updateSubtitle() {
        if (actionBar == null) {
            return;
        }
        int included = 0;
        for (int a = 0; a < shown.size(); a++) {
            if (isChecked(getDialogId(shown.get(a)))) {
                included++;
            }
        }
        actionBar.setSubtitle(included + " of " + shown.size() + " included");
    }

    private void setupTabs() {
        ArrayList<Integer> ids = new ArrayList<>();
        ArrayList<String> titles = new ArrayList<>();
        ids.add(TAB_ALL); titles.add("All");
        if (!scope.isLocked(VeyraScope.OPT_PRIVATE)) {
            ids.add(TAB_PRIVATE); titles.add("Private");
        }
        ids.add(TAB_GROUPS); titles.add("Groups");
        if (!scope.isLocked(VeyraScope.OPT_PRIVATE_CHANNELS) || !scope.isLocked(VeyraScope.OPT_PUBLIC_CHANNELS)) {
            ids.add(TAB_CHANNELS); titles.add("Channels");
        }
        if (!scope.isLocked(VeyraScope.OPT_BOTS)) {
            ids.add(TAB_BOTS); titles.add("Bots");
        }
        ids.add(TAB_CHANGED); titles.add("Changed");
        int[] idArr = new int[ids.size()];
        for (int i = 0; i < idArr.length; i++) {
            idArr[i] = ids.get(i);
        }
        tabsRow = VeyraSettingsRow.tabs(idArr, titles.toArray(new String[0]), currentTab, id -> {
            currentTab = id;
            applyFilter();
        });
        tabsCell.set(tabsRow);
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Included Chats");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_SYNC) {
                    showSyncAlert();
                }
            }
        });

        ActionBarMenu menu = actionBar.createMenu();
        ActionBarMenuItem searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search).setIsSearchField(true, false);
        searchItem.setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
            @Override
            public void onSearchExpand() {
            }

            @Override
            public void onSearchCollapse() {
                query = "";
                applyFilter();
            }

            @Override
            public void onTextChanged(EditText editText) {
                query = editText.getText().toString();
                applyFilter();
            }
        });
        searchItem.setSearchFieldHint(org.telegram.messenger.LocaleController.getString(R.string.Search));
        menu.addItem(MENU_SYNC, R.drawable.msg_retry).setContentDescription("Reset Exceptions");

        fragmentView = new FrameLayout(context);
        FrameLayout frameLayout = (FrameLayout) fragmentView;
        frameLayout.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));

        tabsCell = new VeyraSettingsBaseActivity.TabsCell(context);
        tabsCell.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        frameLayout.addView(tabsCell, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48, Gravity.TOP));

        emptyView = new EmptyTextProgressView(context);
        emptyView.showTextView();
        emptyView.setText("No chats");
        frameLayout.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP, 0, 48, 0, 0));

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(true);
        listView.setEmptyView(emptyView);
        listAdapter = new ListAdapter(context);
        listView.setAdapter(listAdapter);
        listView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= shown.size()) {
                return;
            }
            TLObject obj = shown.get(position);
            long did = getDialogId(obj);
            boolean newVal = !isChecked(did);
            scope.setIncluded(currentAccount, did, newVal);
            if (view instanceof GroupCreateUserCell) {
                GroupCreateUserCell cell = (GroupCreateUserCell) view;
                cell.setObject(obj, getName(obj), getStatus(did), false);
                cell.setChecked(isChecked(did), true);
            }
            updateSubtitle();
        });
        frameLayout.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP, 0, 48, 0, 0));

        setupTabs();
        applyFilter();
        return fragmentView;
    }

    private void showSyncAlert() {
        if (getParentActivity() == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        builder.setTitle("Reset Exceptions");
        builder.setMessage("Remove all per-chat exceptions? Every chat will follow your scope rules again.");
        builder.setPositiveButton(org.telegram.messenger.LocaleController.getString(R.string.Reset), (dialog, which) -> {
            scope.clearOverrides(currentAccount);
            applyFilter();
        });
        builder.setNegativeButton(org.telegram.messenger.LocaleController.getString(R.string.Cancel), null);
        AlertDialog alert = builder.create();
        showDialog(alert);
        alert.redPositive();
    }

    private class ListAdapter extends RecyclerListView.SelectionAdapter {
        private final Context mContext;

        ListAdapter(Context context) {
            mContext = context;
        }

        @Override
        public int getItemCount() {
            return shown.size();
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return true;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            GroupCreateUserCell cell = new GroupCreateUserCell(mContext, 1, 0, false, false, getResourceProvider());
            cell.setBackground(Theme.getSelectorDrawable(false));
            return new RecyclerListView.Holder(cell);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            if (position < 0 || position >= shown.size()) {
                return;
            }
            TLObject obj = shown.get(position);
            long did = getDialogId(obj);
            GroupCreateUserCell cell = (GroupCreateUserCell) holder.itemView;
            cell.setObject(obj, getName(obj), getStatus(did), false);
            cell.setChecked(isChecked(did), false);
        }
    }
}

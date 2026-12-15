package org.veyra.client;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.MimeTypeMap;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.FileProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.CacheControlActivity;
import org.telegram.ui.Cells.GraySectionCell;
import org.telegram.ui.Cells.SharedDocumentCell;
import org.telegram.ui.Components.AnimatedTextView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.EmptyTextProgressView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

public class VeyraStorageExplorerActivity extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int MENU_MORE = 2;
    private static final int MENU_NEW_FOLDER = 3;
    private static final int MENU_IMPORT_FILES = 4;
    private static final int MENU_SWITCH_ROOT = 5;
    private static final int MENU_SORT_NAME = 6;
    private static final int MENU_SORT_SIZE = 7;
    private static final int MENU_SORT_DATE = 8;
    private static final int MENU_COPY_PATH = 9;

    private static final int ACTION_SELECT_ALL = 10;
    private static final int ACTION_MOVE = 11;
    private static final int ACTION_COPY = 12;
    private static final int ACTION_EXPORT_DOWNLOADS = 13;
    private static final int ACTION_EXPORT_SAF = 14;
    private static final int ACTION_SHARE = 15;
    private static final int ACTION_DELETE = 16;

    private static final int REQ_SAF_EXPORT_TREE = 4101;
    private static final int REQ_IMPORT_DOCUMENT = 4102;

    private static final int SORT_NAME = 0;
    private static final int SORT_SIZE = 1;
    private static final int SORT_DATE = 2;

    public static class StorageRoot {
        public final String title;
        public final String subtitle;
        public final File dir;
        public final int iconRes;

        public StorageRoot(String title, String subtitle, File dir, int iconRes) {
            this.title = title;
            this.subtitle = subtitle;
            this.dir = dir;
            this.iconRes = iconRes;
        }
    }

    private static class FileItem {
        public final boolean isParentLink;
        public final File file;
        public final String name;
        public final boolean isDirectory;
        public final long size;
        public final long lastModified;
        public final int childCount;
        public final String ext;

        FileItem(boolean isParentLink, File file, String name, boolean isDirectory, long size, long lastModified, int childCount, String ext) {
            this.isParentLink = isParentLink;
            this.file = file;
            this.name = name;
            this.isDirectory = isDirectory;
            this.size = size;
            this.lastModified = lastModified;
            this.childCount = childCount;
            this.ext = ext;
        }
    }

    private RecyclerListView listView;
    private ListAdapter listAdapter;
    private EmptyTextProgressView emptyView;
    private LinearLayout clipboardBar;
    private TextView clipboardTitleView;
    private TextView pasteButton;
    private AnimatedTextView selectedCountTextView;

    private final ArrayList<StorageRoot> roots = new ArrayList<>();
    private StorageRoot activeRoot;
    private File currentDir;
    private final ArrayList<FileItem> allItems = new ArrayList<>();
    private final ArrayList<FileItem> visibleItems = new ArrayList<>();
    private final ArrayList<File> selectedFiles = new ArrayList<>();
    private final ArrayList<File> clipboardFiles = new ArrayList<>();
    private boolean clipboardIsMove;

    private final ArrayList<File> pendingSafExportFiles = new ArrayList<>();
    private boolean pendingSafIsMove;

    private int sortMode = SORT_NAME;
    private String searchQuery = "";
    private boolean searching;
    private int loadToken;

    public static String getDefaultExplorerRootPath() {
        StorageRoot primary = resolvePrimaryRoot();
        return primary != null && primary.dir != null ? primary.dir.getAbsolutePath() : "";
    }

    private static ArrayList<StorageRoot> buildRoots() {
        ArrayList<StorageRoot> list = new ArrayList<>();
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) {
            return list;
        }
        LinkedHashMap<String, StorageRoot> seen = new LinkedHashMap<>();

        File extRoot = ctx.getExternalFilesDir(null);
        if (!TextUtils.isEmpty(SharedConfig.storageCacheDir)) {
            ArrayList<File> dataDirs = AndroidUtilities.getDataDirs();
            if (dataDirs != null) {
                for (File d : dataDirs) {
                    if (d != null && d.getAbsolutePath().startsWith(SharedConfig.storageCacheDir)) {
                        extRoot = d;
                        break;
                    }
                }
            }
        }
        if (extRoot != null) {
            File telegramDir = new File(extRoot, "Telegram");
            if (!telegramDir.exists()) {
                telegramDir.mkdirs();
            }
            if (telegramDir.isDirectory()) {
                addRootIfAbsent(seen, new StorageRoot("Telegram Storage", telegramDir.getAbsolutePath(), telegramDir, R.drawable.files_folder));
            }
            addRootIfAbsent(seen, new StorageRoot("App External Files", extRoot.getAbsolutePath(), extRoot, R.drawable.files_storage));
        }

        File logsDir = AndroidUtilities.getLogsDir();
        if (logsDir != null && logsDir.isDirectory()) {
            addRootIfAbsent(seen, new StorageRoot("Veyra Logs & Crashes", logsDir.getAbsolutePath(), logsDir, R.drawable.files_folder));
        }

        File extCache = ctx.getExternalCacheDir();
        if (extCache != null) {
            addRootIfAbsent(seen, new StorageRoot("App External Cache", extCache.getAbsolutePath(), extCache, R.drawable.files_storage));
        }

        if (Build.VERSION.SDK_INT >= 21) {
            try {
                File[] mediaDirs = ctx.getExternalMediaDirs();
                if (mediaDirs != null) {
                    for (File m : mediaDirs) {
                        if (m != null && m.isDirectory()) {
                            File pubTelegram = new File(m, "Telegram");
                            File target = pubTelegram.isDirectory() ? pubTelegram : m;
                            addRootIfAbsent(seen, new StorageRoot("App Media", target.getAbsolutePath(), target, R.drawable.files_gallery));
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        File loaderCache = FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE);
        if (loaderCache != null) {
            addRootIfAbsent(seen, new StorageRoot("Active Media Cache", loaderCache.getAbsolutePath(), loaderCache, R.drawable.files_folder));
        }

        File internalFiles = ApplicationLoader.getFilesDirFixed();
        if (internalFiles != null) {
            addRootIfAbsent(seen, new StorageRoot("Internal App Files", internalFiles.getAbsolutePath(), internalFiles, R.drawable.files_internal));
        }

        File internalCache = ctx.getCacheDir();
        if (internalCache != null) {
            addRootIfAbsent(seen, new StorageRoot("Internal App Cache", internalCache.getAbsolutePath(), internalCache, R.drawable.files_internal));
        }

        list.addAll(seen.values());
        return list;
    }

    private static void addRootIfAbsent(Map<String, StorageRoot> seen, StorageRoot root) {
        if (root == null || root.dir == null) {
            return;
        }
        try {
            String key = root.dir.getCanonicalPath();
            if (!seen.containsKey(key)) {
                seen.put(key, root);
            }
        } catch (IOException e) {
            String key = root.dir.getAbsolutePath();
            if (!seen.containsKey(key)) {
                seen.put(key, root);
            }
        }
    }

    private static StorageRoot resolvePrimaryRoot() {
        ArrayList<StorageRoot> all = buildRoots();
        return all.isEmpty() ? null : all.get(0);
    }

    @Override
    public boolean onFragmentCreate() {
        super.onFragmentCreate();
        roots.clear();
        roots.addAll(buildRoots());
        if (!roots.isEmpty()) {
            activeRoot = roots.get(0);
            currentDir = activeRoot.dir;
        }
        return true;
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Explore Storage");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    if (actionBar.isActionModeShowed()) {
                        clearSelection();
                        return;
                    }
                    if (!navigateUp()) {
                        finishFragment();
                    }
                } else if (id == MENU_NEW_FOLDER) {
                    promptNewFolder();
                } else if (id == MENU_IMPORT_FILES) {
                    launchImportPicker();
                } else if (id == MENU_SWITCH_ROOT) {
                    showRootsDialog();
                } else if (id == MENU_SORT_NAME) {
                    setSortMode(SORT_NAME);
                } else if (id == MENU_SORT_SIZE) {
                    setSortMode(SORT_SIZE);
                } else if (id == MENU_SORT_DATE) {
                    setSortMode(SORT_DATE);
                } else if (id == MENU_COPY_PATH) {
                    if (currentDir != null) {
                        AndroidUtilities.addToClipboard(currentDir.getAbsolutePath());
                        BulletinFactory.of(VeyraStorageExplorerActivity.this).createCopyBulletin("Path copied").show();
                    }
                } else if (id == ACTION_SELECT_ALL) {
                    toggleSelectAll();
                } else if (id == ACTION_MOVE) {
                    beginClipboardFromSelection(true);
                } else if (id == ACTION_COPY) {
                    beginClipboardFromSelection(false);
                } else if (id == ACTION_EXPORT_DOWNLOADS) {
                    exportFilesToDownloads(new ArrayList<>(selectedFiles), false);
                    clearSelection();
                } else if (id == ACTION_EXPORT_SAF) {
                    showExportOrMoveChoiceForSelection();
                } else if (id == ACTION_SHARE) {
                    shareFiles(new ArrayList<>(selectedFiles));
                    clearSelection();
                } else if (id == ACTION_DELETE) {
                    confirmDeleteFiles(new ArrayList<>(selectedFiles));
                }
            }
        });

        ActionBarMenu menu = actionBar.createMenu();
        ActionBarMenuItem searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search).setIsSearchField(true).setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
            @Override
            public void onSearchExpand() {
                searching = true;
            }

            @Override
            public void onSearchCollapse() {
                searching = false;
                searchQuery = "";
                applyFilterAndSort();
            }

            @Override
            public void onTextChanged(EditText editText) {
                searchQuery = editText.getText().toString();
                applyFilterAndSort();
            }
        });
        searchItem.setSearchFieldHint(LocaleController.getString(R.string.Search));

        ActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other);
        moreItem.addSubItem(MENU_SWITCH_ROOT, R.drawable.files_storage, "Switch Storage Root");
        moreItem.addSubItem(MENU_NEW_FOLDER, R.drawable.msg_addfolder, "New Folder");
        moreItem.addSubItem(MENU_IMPORT_FILES, R.drawable.msg_download, "Import File Here");
        moreItem.addSubItem(MENU_COPY_PATH, R.drawable.msg_copy, "Copy Current Path");
        moreItem.addColoredGap();
        moreItem.addSubItem(MENU_SORT_NAME, 0, "Sort by Name");
        moreItem.addSubItem(MENU_SORT_SIZE, 0, "Sort by Size");
        moreItem.addSubItem(MENU_SORT_DATE, 0, "Sort by Date");

        ActionBarMenu actionMode = actionBar.createActionMode();
        selectedCountTextView = new AnimatedTextView(actionMode.getContext(), true, true, true);
        selectedCountTextView.setTextSize(AndroidUtilities.dp(18));
        selectedCountTextView.setTypeface(AndroidUtilities.bold());
        selectedCountTextView.setTextColor(Theme.getColor(Theme.key_actionBarActionModeDefaultIcon));
        actionMode.addView(selectedCountTextView, LayoutHelper.createLinear(0, LayoutHelper.MATCH_PARENT, 1.0f, 65, 0, 5, 0));
        actionMode.addItemWithWidth(ACTION_SELECT_ALL, R.drawable.msg_select, AndroidUtilities.dp(48), "Select All");
        actionMode.addItemWithWidth(ACTION_MOVE, R.drawable.msg_forward, AndroidUtilities.dp(48), "Move");
        actionMode.addItemWithWidth(ACTION_COPY, R.drawable.msg_copy, AndroidUtilities.dp(48), "Copy");
        actionMode.addItemWithWidth(ACTION_EXPORT_SAF, R.drawable.msg_download, AndroidUtilities.dp(48), "Export to Device");
        actionMode.addItemWithWidth(ACTION_SHARE, R.drawable.msg_shareout, AndroidUtilities.dp(48), LocaleController.getString(R.string.ShareFile));
        actionMode.addItemWithWidth(ACTION_DELETE, R.drawable.msg_delete, AndroidUtilities.dp(48), LocaleController.getString(R.string.Delete));

        FrameLayout rootLayout = new FrameLayout(context);
        rootLayout.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        fragmentView = rootLayout;

        emptyView = new EmptyTextProgressView(context);
        emptyView.setText("Folder is empty");
        emptyView.showTextView();
        rootLayout.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(false);
        listView.setEmptyView(emptyView);
        listAdapter = new ListAdapter(context);
        listView.setAdapter(listAdapter);
        rootLayout.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        listView.setOnItemClickListener((view, position) -> {
            FileItem item = listAdapter.getFileItem(position);
            if (item == null) {
                return;
            }
            if (item.isParentLink) {
                navigateUp();
                return;
            }
            if (actionBar.isActionModeShowed()) {
                toggleSelection(item.file, view);
                return;
            }
            if (item.isDirectory) {
                openDirectory(item.file);
            } else {
                showFileActionsSheet(item);
            }
        });

        listView.setOnItemLongClickListener((view, position) -> {
            FileItem item = listAdapter.getFileItem(position);
            if (item == null || item.isParentLink) {
                return false;
            }
            if (!actionBar.isActionModeShowed()) {
                actionBar.showActionMode();
            }
            toggleSelection(item.file, view);
            return true;
        });

        buildClipboardBar(context, rootLayout);
        openDirectory(currentDir);
        return fragmentView;
    }

    private void buildClipboardBar(Context context, FrameLayout rootLayout) {
        clipboardBar = new LinearLayout(context);
        clipboardBar.setOrientation(LinearLayout.HORIZONTAL);
        clipboardBar.setGravity(Gravity.CENTER_VERTICAL);
        clipboardBar.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(10), AndroidUtilities.dp(12), AndroidUtilities.dp(10));
        clipboardBar.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        clipboardBar.setElevation(AndroidUtilities.dp(6));
        clipboardBar.setVisibility(View.GONE);

        clipboardTitleView = new TextView(context);
        clipboardTitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        clipboardTitleView.setTypeface(AndroidUtilities.bold());
        clipboardTitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        clipboardTitleView.setSingleLine(true);
        clipboardTitleView.setEllipsize(TextUtils.TruncateAt.END);
        clipboardBar.addView(clipboardTitleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

        TextView cancelBtn = new TextView(context);
        cancelBtn.setText(LocaleController.getString(R.string.Cancel));
        cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        cancelBtn.setTypeface(AndroidUtilities.bold());
        cancelBtn.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        cancelBtn.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(8), AndroidUtilities.dp(12), AndroidUtilities.dp(8));
        cancelBtn.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), 2));
        cancelBtn.setOnClickListener(v -> cancelClipboard());
        clipboardBar.addView(cancelBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        pasteButton = new TextView(context);
        pasteButton.setText("Paste Here");
        pasteButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        pasteButton.setTypeface(AndroidUtilities.bold());
        pasteButton.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4));
        pasteButton.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(8), AndroidUtilities.dp(14), AndroidUtilities.dp(8));
        pasteButton.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), 2));
        pasteButton.setOnClickListener(v -> executeClipboardPaste());
        clipboardBar.addView(pasteButton, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 4, 0, 0, 0));

        rootLayout.addView(clipboardBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM));
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (actionBar != null && actionBar.isActionModeShowed()) {
            if (invoked) {
                clearSelection();
            }
            return false;
        }
        if (canNavigateUp()) {
            if (invoked) {
                navigateUp();
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    private boolean isAtActiveRoot() {
        if (currentDir == null || activeRoot == null || activeRoot.dir == null) {
            return true;
        }
        try {
            return currentDir.getCanonicalPath().equals(activeRoot.dir.getCanonicalPath());
        } catch (IOException e) {
            return currentDir.getAbsolutePath().equals(activeRoot.dir.getAbsolutePath());
        }
    }

    private boolean canNavigateUp() {
        if (currentDir == null || isAtActiveRoot()) {
            return false;
        }
        File parent = currentDir.getParentFile();
        return parent != null && parent.isDirectory();
    }

    private boolean navigateUp() {
        if (!canNavigateUp()) {
            return false;
        }
        openDirectory(currentDir.getParentFile());
        return true;
    }

    private void openDirectory(File dir) {
        if (dir == null) {
            return;
        }
        currentDir = dir;
        clearSelection();
        updateHeaderSubtitle();
        final int token = ++loadToken;
        if (emptyView != null) {
            emptyView.showProgress();
        }
        Utilities.globalQueue.postRunnable(() -> {
            ArrayList<FileItem> scanned = scanDirectory(dir);
            AndroidUtilities.runOnUIThread(() -> {
                if (token != loadToken) {
                    return;
                }
                allItems.clear();
                allItems.addAll(scanned);
                applyFilterAndSort();
                if (emptyView != null) {
                    emptyView.showTextView();
                }
            });
        });
    }

    private void updateHeaderSubtitle() {
        if (actionBar == null || currentDir == null) {
            return;
        }
        String title = (isAtActiveRoot() && activeRoot != null) ? activeRoot.title : currentDir.getName();
        if (TextUtils.isEmpty(title)) {
            title = activeRoot != null ? activeRoot.title : "Explore Storage";
        }
        actionBar.setTitle(title);
        actionBar.setSubtitle(null);
    }

    private ArrayList<FileItem> scanDirectory(File dir) {
        ArrayList<FileItem> result = new ArrayList<>();
        if (dir == null || !dir.isDirectory()) {
            return result;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return result;
        }
        for (File f : children) {
            if (f == null) {
                continue;
            }
            boolean isDir = f.isDirectory();
            int count = 0;
            if (isDir) {
                String[] names = f.list();
                count = names != null ? names.length : 0;
            }
            long size = isDir ? 0L : f.length();
            String ext = isDir ? null : extractExt(f.getName());
            result.add(new FileItem(false, f, f.getName(), isDir, size, f.lastModified(), count, ext));
        }
        return result;
    }

    private void applyFilterAndSort() {
        visibleItems.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (FileItem item : allItems) {
            if (!TextUtils.isEmpty(q) && !item.name.toLowerCase(Locale.US).contains(q)) {
                continue;
            }
            visibleItems.add(item);
        }
        Collections.sort(visibleItems, (a, b) -> {
            if (a.isDirectory != b.isDirectory) {
                return a.isDirectory ? -1 : 1;
            }
            if (sortMode == SORT_SIZE && !a.isDirectory && !b.isDirectory) {
                int cmp = Long.compare(b.size, a.size);
                if (cmp != 0) return cmp;
            } else if (sortMode == SORT_DATE) {
                int cmp = Long.compare(b.lastModified, a.lastModified);
                if (cmp != 0) return cmp;
            }
            return a.name.compareToIgnoreCase(b.name);
        });
        if (!isAtActiveRoot() && TextUtils.isEmpty(q)) {
            File parent = currentDir != null ? currentDir.getParentFile() : null;
            if (parent != null) {
                visibleItems.add(0, new FileItem(true, parent, "..", true, 0L, 0L, 0, null));
            }
        }
        if (listAdapter != null) {
            listAdapter.notifyDataSetChanged();
        }
    }

    private void setSortMode(int mode) {
        sortMode = mode;
        applyFilterAndSort();
    }

    private void showRootsDialog() {
        if (getParentActivity() == null) {
            return;
        }
        roots.clear();
        roots.addAll(buildRoots());
        CharSequence[] labels = new CharSequence[roots.size()];
        for (int i = 0; i < roots.size(); i++) {
            StorageRoot r = roots.get(i);
            labels[i] = r.title;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Switch Storage Root");
        builder.setItems(labels, (dialog, which) -> {
            if (which >= 0 && which < roots.size()) {
                activeRoot = roots.get(which);
                openDirectory(activeRoot.dir);
            }
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(builder.create());
    }

    private void showFileActionsSheet(FileItem item) {
        if (getParentActivity() == null || item == null || item.file == null) {
            return;
        }
        final File file = item.file;
        final boolean isGalleryMedia = isGalleryCompatibleFile(file);

        ArrayList<CharSequence> titles = new ArrayList<>();
        ArrayList<Integer> icons = new ArrayList<>();
        ArrayList<Runnable> actions = new ArrayList<>();

        titles.add("Open");
        icons.add(R.drawable.msg_openin);
        actions.add(() -> openFileWithViewer(file));

        if (isGalleryMedia) {
            titles.add(LocaleController.getString(R.string.SaveToGallery));
            icons.add(R.drawable.msg_gallery);
            actions.add(() -> exportFilesToGallery(Collections.singletonList(file)));
        }

        titles.add(LocaleController.getString(R.string.SaveToDownloads));
        icons.add(R.drawable.msg_download);
        actions.add(() -> exportFilesToDownloads(Collections.singletonList(file), false));

        titles.add("Move to Downloads");
        icons.add(R.drawable.msg_download);
        actions.add(() -> exportFilesToDownloads(Collections.singletonList(file), true));

        titles.add("Move to Folder...");
        icons.add(R.drawable.msg_forward);
        actions.add(() -> beginClipboardWithFiles(Collections.singletonList(file), true));

        titles.add("Copy to Folder...");
        icons.add(R.drawable.msg_copy);
        actions.add(() -> beginClipboardWithFiles(Collections.singletonList(file), false));

        titles.add("Export / Move to Device Folder...");
        icons.add(R.drawable.files_storage);
        actions.add(() -> promptSafExportMode(Collections.singletonList(file)));

        titles.add("Rename");
        icons.add(R.drawable.msg_edit);
        actions.add(() -> promptRenameFile(file));

        titles.add(LocaleController.getString(R.string.ShareFile));
        icons.add(R.drawable.msg_shareout);
        actions.add(() -> shareFiles(Collections.singletonList(file)));

        titles.add("File Info");
        icons.add(R.drawable.msg_info);
        actions.add(() -> showFileInfoDialog(file));

        titles.add(LocaleController.getString(R.string.Delete));
        icons.add(R.drawable.msg_delete);
        actions.add(() -> confirmDeleteFiles(Collections.singletonList(file)));

        BottomSheet.Builder builder = new BottomSheet.Builder(getParentActivity());
        builder.setTitle(file.getName(), true);
        int[] iconArr = new int[icons.size()];
        for (int i = 0; i < icons.size(); i++) {
            iconArr[i] = icons.get(i);
        }
        builder.setItems(titles.toArray(new CharSequence[0]), iconArr, (dialog, which) -> {
            if (which >= 0 && which < actions.size()) {
                actions.get(which).run();
            }
        });
        showDialog(builder.create());
    }

    private void openFileWithViewer(File file) {
        if (getParentActivity() == null || file == null || !file.exists()) {
            return;
        }
        String mime = resolveMimeType(file.getName());
        Utilities.globalQueue.postRunnable(() -> {
            File openTarget = file;
            boolean staged = false;
            try {
                FileProvider.getUriForFile(getParentActivity(), ApplicationLoader.getApplicationId() + ".provider", openTarget);
            } catch (IllegalArgumentException e) {
                try {
                    openTarget = SecretMediaExport.stageExternalCopy(file, extractExt(file.getName()));
                    staged = !openTarget.equals(file);
                } catch (IOException ex) {
                    FileLog.e(ex);
                    AndroidUtilities.runOnUIThread(() ->
                            BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(R.string.ErrorOccurred)).show());
                    return;
                }
            }
            final File finalTarget = openTarget;
            AndroidUtilities.runOnUIThread(() -> {
                if (getParentActivity() == null) {
                    return;
                }
                boolean opened = AndroidUtilities.openForView(finalTarget, file.getName(), mime, getParentActivity(), getResourceProvider(), false);
                if (!opened) {
                    BulletinFactory.of(this).createErrorBulletin("No app available to open this file").show();
                }
            });
        });
    }

    private void toggleSelection(File file, View rowView) {
        if (file == null) {
            return;
        }
        if (selectedFiles.contains(file)) {
            selectedFiles.remove(file);
        } else {
            selectedFiles.add(file);
        }
        if (rowView instanceof SharedDocumentCell) {
            ((SharedDocumentCell) rowView).setChecked(selectedFiles.contains(file), true);
        }
        if (selectedFiles.isEmpty()) {
            clearSelection();
        } else {
            selectedCountTextView.setText(String.valueOf(selectedFiles.size()), true);
        }
    }

    private void toggleSelectAll() {
        int selectableCount = 0;
        for (FileItem item : visibleItems) {
            if (!item.isParentLink) {
                selectableCount++;
            }
        }
        if (selectedFiles.size() >= selectableCount && selectableCount > 0) {
            clearSelection();
            return;
        }
        selectedFiles.clear();
        for (FileItem item : visibleItems) {
            if (!item.isParentLink) {
                selectedFiles.add(item.file);
            }
        }
        if (selectedFiles.isEmpty()) {
            clearSelection();
        } else {
            selectedCountTextView.setText(String.valueOf(selectedFiles.size()), true);
            if (listAdapter != null) {
                listAdapter.notifyDataSetChanged();
            }
        }
    }

    private void clearSelection() {
        selectedFiles.clear();
        if (actionBar != null && actionBar.isActionModeShowed()) {
            actionBar.hideActionMode();
        }
        if (listAdapter != null) {
            listAdapter.notifyDataSetChanged();
        }
    }

    private void beginClipboardFromSelection(boolean isMove) {
        ArrayList<File> items = new ArrayList<>(selectedFiles);
        clearSelection();
        beginClipboardWithFiles(items, isMove);
    }

    private void beginClipboardWithFiles(java.util.List<File> items, boolean isMove) {
        if (items == null || items.isEmpty()) {
            return;
        }
        clipboardFiles.clear();
        clipboardFiles.addAll(items);
        clipboardIsMove = isMove;
        if (clipboardBar != null) {
            clipboardTitleView.setText((isMove ? "Move " : "Copy ") + items.size() + (items.size() == 1 ? " item" : " items"));
            pasteButton.setText(isMove ? "Move Here" : "Copy Here");
            clipboardBar.setVisibility(View.VISIBLE);
            listView.setPadding(0, 0, 0, AndroidUtilities.dp(56));
        }
    }

    private void cancelClipboard() {
        clipboardFiles.clear();
        if (clipboardBar != null) {
            clipboardBar.setVisibility(View.GONE);
            listView.setPadding(0, 0, 0, 0);
        }
    }

    private void executeClipboardPaste() {
        if (currentDir == null || clipboardFiles.isEmpty() || getParentActivity() == null) {
            return;
        }
        final ArrayList<File> sources = new ArrayList<>(clipboardFiles);
        final boolean isMove = clipboardIsMove;
        final File targetDir = currentDir;
        cancelClipboard();

        final AlertDialog progress = new AlertDialog(getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progress.setCancelable(false);
        showDialog(progress);

        Utilities.globalQueue.postRunnable(() -> {
            int okCount = 0;
            int failCount = 0;
            for (File src : sources) {
                if (src == null || !src.exists()) {
                    failCount++;
                    continue;
                }
                if (isSameOrChild(src, targetDir)) {
                    failCount++;
                    continue;
                }
                File dst = uniqueDestinationFile(targetDir, src.getName());
                if (isMove) {
                    if (moveRecursively(src, dst)) {
                        okCount++;
                    } else {
                        failCount++;
                    }
                } else {
                    if (copyRecursively(src, dst)) {
                        okCount++;
                    } else {
                        failCount++;
                    }
                }
            }
            CacheControlActivity.resetCalculatedTotalSIze();
            final int finalOk = okCount;
            final int finalFail = failCount;
            AndroidUtilities.runOnUIThread(() -> {
                try { progress.dismiss(); } catch (Throwable ignored) {}
                openDirectory(targetDir);
                if (finalFail == 0) {
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, (isMove ? "Moved " : "Copied ") + finalOk + (finalOk == 1 ? " item" : " items")).show();
                } else {
                    BulletinFactory.of(this).createErrorBulletin((finalOk > 0 ? finalOk + " succeeded, " : "") + finalFail + " failed").show();
                }
            });
        });
    }

    private void promptNewFolder() {
        if (getParentActivity() == null || currentDir == null) {
            return;
        }
        final EditTextBoldCursor editText = new EditTextBoldCursor(getParentActivity());
        editText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        editText.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        editText.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        editText.setHint("Folder name");
        editText.setSingleLine(true);

        FrameLayout container = new FrameLayout(getParentActivity());
        container.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(8), AndroidUtilities.dp(24), 0);
        container.addView(editText, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 42));

        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("New Folder");
        builder.setView(container);
        builder.setPositiveButton(LocaleController.getString(R.string.Create), (dialog, which) -> {
            String name = editText.getText() != null ? editText.getText().toString().trim().replace('/', '_') : "";
            if (TextUtils.isEmpty(name)) {
                return;
            }
            File newFolder = new File(currentDir, name);
            if (newFolder.exists()) {
                BulletinFactory.of(this).createErrorBulletin("Folder already exists").show();
                return;
            }
            if (newFolder.mkdirs()) {
                openDirectory(currentDir);
            } else {
                BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(R.string.ErrorOccurred)).show();
            }
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog d = builder.create();
        showDialog(d);
        AndroidUtilities.runOnUIThread(() -> {
            editText.requestFocus();
            AndroidUtilities.showKeyboard(editText);
        }, 120);
    }

    private void promptRenameFile(File file) {
        if (getParentActivity() == null || file == null || !file.exists()) {
            return;
        }
        final EditTextBoldCursor editText = new EditTextBoldCursor(getParentActivity());
        editText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        editText.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        editText.setText(file.getName());
        editText.setSingleLine(true);
        editText.setSelection(0, file.getName().length());

        FrameLayout container = new FrameLayout(getParentActivity());
        container.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(8), AndroidUtilities.dp(24), 0);
        container.addView(editText, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 42));

        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Rename");
        builder.setView(container);
        builder.setPositiveButton(LocaleController.getString(R.string.Save), (dialog, which) -> {
            String newName = editText.getText() != null ? editText.getText().toString().trim().replace('/', '_') : "";
            if (TextUtils.isEmpty(newName) || newName.equals(file.getName())) {
                return;
            }
            File dst = new File(file.getParentFile(), newName);
            if (dst.exists()) {
                BulletinFactory.of(this).createErrorBulletin("Target name already exists").show();
                return;
            }
            if (file.renameTo(dst)) {
                openDirectory(currentDir);
            } else {
                BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(R.string.ErrorOccurred)).show();
            }
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(builder.create());
        AndroidUtilities.runOnUIThread(() -> {
            editText.requestFocus();
            AndroidUtilities.showKeyboard(editText);
        }, 120);
    }

    private void confirmDeleteFiles(java.util.List<File> targets) {
        if (getParentActivity() == null || targets == null || targets.isEmpty()) {
            return;
        }
        final ArrayList<File> copy = new ArrayList<>(targets);
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle(LocaleController.getString(R.string.Delete));
        builder.setMessage("Permanently delete " + copy.size() + (copy.size() == 1 ? " item?" : " items?"));
        builder.setPositiveButton(LocaleController.getString(R.string.Delete), (dialog, which) -> {
            clearSelection();
            Utilities.globalQueue.postRunnable(() -> {
                int deleted = 0;
                for (File f : copy) {
                    if (deleteRecursively(f)) {
                        deleted++;
                    }
                }
                CacheControlActivity.resetCalculatedTotalSIze();
                final int finalDeleted = deleted;
                AndroidUtilities.runOnUIThread(() -> {
                    openDirectory(currentDir);
                    if (finalDeleted > 0) {
                        BulletinFactory.of(this).createSimpleBulletin(R.raw.ic_delete, "Deleted " + finalDeleted + (finalDeleted == 1 ? " item" : " items")).show();
                    } else {
                        BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(R.string.ErrorOccurred)).show();
                    }
                });
            });
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog alertDialog = builder.create();
        showDialog(alertDialog);
        TextView btn = (TextView) alertDialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE);
        if (btn != null) {
            btn.setTextColor(Theme.getColor(Theme.key_text_RedBold));
        }
    }

    private void showFileInfoDialog(File file) {
        if (getParentActivity() == null || file == null) {
            return;
        }
        String info = "Name: " + file.getName()
                + "\nSize: " + AndroidUtilities.formatFileSize(file.length())
                + "\nModified: " + LocaleController.formatDateAudio(file.lastModified() / 1000L, true)
                + "\nPath: " + file.getAbsolutePath();
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("File Info");
        builder.setMessage(info);
        builder.setNeutralButton(LocaleController.getString(R.string.Copy), (d, w) -> {
            AndroidUtilities.addToClipboard(file.getAbsolutePath());
            BulletinFactory.of(this).createCopyBulletin("Path copied").show();
        });
        builder.setPositiveButton(LocaleController.getString(R.string.OK), null);
        showDialog(builder.create());
    }

    private void showExportOrMoveChoiceForSelection() {
        if (getParentActivity() == null || selectedFiles.isEmpty()) {
            return;
        }
        final ArrayList<File> files = new ArrayList<>(selectedFiles);
        clearSelection();
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Export to Device");
        CharSequence[] items = new CharSequence[]{
                "Copy to Downloads (/Download/Veyra)",
                "Move to Downloads (/Download/Veyra)",
                "Copy to Chosen Device Folder...",
                "Move to Chosen Device Folder..."
        };
        builder.setItems(items, (d, which) -> {
            if (which == 0) {
                exportFilesToDownloads(files, false);
            } else if (which == 1) {
                exportFilesToDownloads(files, true);
            } else if (which == 2) {
                launchSafExportPicker(files, false);
            } else if (which == 3) {
                launchSafExportPicker(files, true);
            }
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(builder.create());
    }

    private void promptSafExportMode(java.util.List<File> files) {
        if (getParentActivity() == null || files == null || files.isEmpty()) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Export to Device Folder");
        builder.setItems(new CharSequence[]{"Copy to Folder...", "Move to Folder..."}, (d, which) -> {
            launchSafExportPicker(files, which == 1);
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(builder.create());
    }

    private void launchSafExportPicker(java.util.List<File> files, boolean isMove) {
        if (getParentActivity() == null || files == null || files.isEmpty()) {
            return;
        }
        pendingSafExportFiles.clear();
        pendingSafExportFiles.addAll(files);
        pendingSafIsMove = isMove;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQ_SAF_EXPORT_TREE);
        } catch (Throwable t) {
            FileLog.e(t);
            pendingSafExportFiles.clear();
            BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(R.string.ErrorOccurred)).show();
        }
    }

    private void launchImportPicker() {
        if (getParentActivity() == null || currentDir == null) {
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(intent, REQ_IMPORT_DOCUMENT);
        } catch (Throwable t) {
            FileLog.e(t);
            BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(R.string.ErrorOccurred)).show();
        }
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (resultCode != Activity.RESULT_OK || data == null || getParentActivity() == null) {
            if (requestCode == REQ_SAF_EXPORT_TREE) {
                pendingSafExportFiles.clear();
            }
            return;
        }
        if (requestCode == REQ_SAF_EXPORT_TREE) {
            Uri treeUri = data.getData();
            if (treeUri != null && !pendingSafExportFiles.isEmpty()) {
                exportToSafTree(treeUri, new ArrayList<>(pendingSafExportFiles), pendingSafIsMove);
            }
            pendingSafExportFiles.clear();
        } else if (requestCode == REQ_IMPORT_DOCUMENT) {
            ArrayList<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null) {
                ClipData clip = data.getClipData();
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) uris.add(u);
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            if (!uris.isEmpty() && currentDir != null) {
                importUrisIntoCurrentDir(uris, currentDir);
            }
        }
    }

    private void importUrisIntoCurrentDir(ArrayList<Uri> uris, File targetDir) {
        final AlertDialog progress = new AlertDialog(getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progress.setCancelable(false);
        showDialog(progress);
        Utilities.globalQueue.postRunnable(() -> {
            int imported = 0;
            ContentResolver resolver = ApplicationLoader.applicationContext.getContentResolver();
            for (Uri uri : uris) {
                String displayName = queryDisplayName(resolver, uri);
                if (TextUtils.isEmpty(displayName)) {
                    displayName = "imported_" + System.currentTimeMillis();
                }
                File dst = uniqueDestinationFile(targetDir, displayName);
                try (InputStream in = resolver.openInputStream(uri);
                     OutputStream out = new FileOutputStream(dst)) {
                    if (in != null && AndroidUtilities.copyFile(in, out)) {
                        imported++;
                    } else {
                        dst.delete();
                    }
                } catch (Exception e) {
                    FileLog.e(e);
                    dst.delete();
                }
            }
            CacheControlActivity.resetCalculatedTotalSIze();
            final int count = imported;
            AndroidUtilities.runOnUIThread(() -> {
                try { progress.dismiss(); } catch (Throwable ignored) {}
                openDirectory(targetDir);
                if (count > 0) {
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Imported " + count + (count == 1 ? " file" : " files")).show();
                } else {
                    BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(R.string.ErrorOccurred)).show();
                }
            });
        });
    }

    private void exportToSafTree(Uri treeUri, ArrayList<File> files, boolean isMove) {
        final AlertDialog progress = new AlertDialog(getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progress.setCancelable(false);
        showDialog(progress);
        Utilities.globalQueue.postRunnable(() -> {
            ContentResolver resolver = ApplicationLoader.applicationContext.getContentResolver();
            Uri rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri));
            int ok = 0;
            int fail = 0;
            for (File src : files) {
                if (src == null || !src.exists()) {
                    fail++;
                    continue;
                }
                if (exportNodeToSaf(resolver, rootDocUri, src, isMove)) {
                    ok++;
                } else {
                    fail++;
                }
            }
            if (isMove && ok > 0) {
                CacheControlActivity.resetCalculatedTotalSIze();
            }
            final int finalOk = ok;
            final int finalFail = fail;
            AndroidUtilities.runOnUIThread(() -> {
                try { progress.dismiss(); } catch (Throwable ignored) {}
                if (isMove) {
                    openDirectory(currentDir);
                }
                if (finalFail == 0) {
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, (isMove ? "Moved " : "Exported ") + finalOk + (finalOk == 1 ? " item" : " items")).show();
                } else {
                    BulletinFactory.of(this).createErrorBulletin((finalOk > 0 ? finalOk + " succeeded, " : "") + finalFail + " failed").show();
                }
            });
        });
    }

    private boolean exportNodeToSaf(ContentResolver resolver, Uri parentDocUri, File src, boolean deleteAfter) {
        try {
            if (src.isDirectory()) {
                Uri subTree = DocumentsContract.createDocument(resolver, parentDocUri, DocumentsContract.Document.MIME_TYPE_DIR, src.getName());
                if (subTree == null) {
                    return false;
                }
                File[] children = src.listFiles();
                boolean allOk = true;
                if (children != null) {
                    for (File child : children) {
                        if (!exportNodeToSaf(resolver, subTree, child, deleteAfter)) {
                            allOk = false;
                        }
                    }
                }
                if (deleteAfter && allOk) {
                    src.delete();
                }
                return allOk;
            }
            String mime = resolveMimeType(src.getName());
            Uri docUri = DocumentsContract.createDocument(resolver, parentDocUri, mime, src.getName());
            if (docUri == null) {
                return false;
            }
            boolean copied;
            try (InputStream in = new FileInputStream(src);
                 OutputStream out = resolver.openOutputStream(docUri)) {
                copied = out != null && AndroidUtilities.copyFile(in, out);
            }
            if (!copied) {
                try { DocumentsContract.deleteDocument(resolver, docUri); } catch (Throwable ignored) {}
                return false;
            }
            if (deleteAfter) {
                src.delete();
            }
            return true;
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }

    private void exportFilesToDownloads(java.util.List<File> items, boolean deleteSourceAfter) {
        ArrayList<File> flatFiles = flattenFiles(items);
        if (flatFiles.isEmpty() || getParentActivity() == null) {
            BulletinFactory.of(this).createErrorBulletin("No files selected").show();
            return;
        }
        final int total = flatFiles.size();
        final int[] done = new int[1];
        final int[] succeeded = new int[1];
        Utilities.globalQueue.postRunnable(() -> {
            for (File src : flatFiles) {
                File staged = null;
                try {
                    staged = SecretMediaExport.stageExternalCopy(src, extractExt(src.getName()));
                } catch (IOException e) {
                    FileLog.e(e);
                }
                final File targetFile = staged;
                final boolean stagedIsCopy = targetFile != null && !targetFile.equals(src);
                if (targetFile == null) {
                    AndroidUtilities.runOnUIThread(() -> {
                        done[0]++;
                        if (done[0] == total) {
                            finishBatchDownloadsBulletin(succeeded[0], total, deleteSourceAfter);
                        }
                    });
                    continue;
                }
                String mime = resolveMimeType(src.getName());
                AndroidUtilities.runOnUIThread(() -> {
                    if (getParentActivity() == null) {
                        if (stagedIsCopy) targetFile.delete();
                        return;
                    }
                    MediaController.saveFile(targetFile.getAbsolutePath(), getParentActivity(), 2, src.getName(), mime, uri -> {
                        if (stagedIsCopy) targetFile.delete();
                        if (deleteSourceAfter) {
                            Utilities.globalQueue.postRunnable(src::delete);
                        }
                        done[0]++;
                        succeeded[0]++;
                        if (done[0] == total) {
                            finishBatchDownloadsBulletin(succeeded[0], total, deleteSourceAfter);
                        }
                    }, false, () -> {
                        if (stagedIsCopy) targetFile.delete();
                        done[0]++;
                        if (done[0] == total) {
                            finishBatchDownloadsBulletin(succeeded[0], total, deleteSourceAfter);
                        }
                    });
                });
            }
        });
    }

    private void finishBatchDownloadsBulletin(int succeeded, int total, boolean moved) {
        if (moved && succeeded > 0) {
            CacheControlActivity.resetCalculatedTotalSIze();
            openDirectory(currentDir);
        }
        if (succeeded > 0) {
            BulletinFactory.of(this).createDownloadBulletin(succeeded == 1 ? BulletinFactory.FileType.UNKNOWN : BulletinFactory.FileType.UNKNOWNS, succeeded, null).show();
        } else {
            BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(R.string.ErrorOccurred)).show();
        }
    }

    private void exportFilesToGallery(java.util.List<File> items) {
        ArrayList<File> flatFiles = flattenFiles(items);
        if (flatFiles.isEmpty() || getParentActivity() == null) {
            return;
        }
        File src = flatFiles.get(0);
        final boolean isVideo = isVideoExtension(extractExt(src.getName()));
        Utilities.globalQueue.postRunnable(() -> {
            File staged;
            try {
                staged = SecretMediaExport.stageExternalCopy(src, extractExt(src.getName()));
            } catch (IOException e) {
                FileLog.e(e);
                AndroidUtilities.runOnUIThread(() -> BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(R.string.ErrorOccurred)).show());
                return;
            }
            final File finalStaged = staged;
            final boolean isCopy = !finalStaged.equals(src);
            AndroidUtilities.runOnUIThread(() -> {
                if (getParentActivity() == null) {
                    if (isCopy) finalStaged.delete();
                    return;
                }
                MediaController.saveFile(finalStaged.getAbsolutePath(), getParentActivity(), isVideo ? 1 : 0, null, resolveMimeType(src.getName()), uri -> {
                    if (isCopy) finalStaged.delete();
                    BulletinFactory.createSaveToGalleryBulletin(this, isVideo, null).show();
                }, false, () -> {
                    if (isCopy) finalStaged.delete();
                    BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(R.string.ErrorOccurred)).show();
                });
            });
        });
    }

    private void shareFiles(java.util.List<File> items) {
        ArrayList<File> flatFiles = flattenFiles(items);
        if (flatFiles.isEmpty() || getParentActivity() == null) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            ArrayList<Uri> uris = new ArrayList<>();
            for (File f : flatFiles) {
                File shareTarget = f;
                try {
                    uris.add(FileProvider.getUriForFile(getParentActivity(), ApplicationLoader.getApplicationId() + ".provider", shareTarget));
                } catch (IllegalArgumentException e) {
                    try {
                        shareTarget = SecretMediaExport.stageExternalCopy(f, extractExt(f.getName()));
                        uris.add(FileProvider.getUriForFile(getParentActivity(), ApplicationLoader.getApplicationId() + ".provider", shareTarget));
                    } catch (Throwable ignored) {}
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (getParentActivity() == null || uris.isEmpty()) {
                    BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(R.string.ErrorOccurred)).show();
                    return;
                }
                Intent intent;
                if (uris.size() == 1) {
                    intent = new Intent(Intent.ACTION_SEND);
                    intent.setType(resolveMimeType(flatFiles.get(0).getName()));
                    intent.putExtra(Intent.EXTRA_STREAM, uris.get(0));
                } else {
                    intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
                    intent.setType("*/*");
                    intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
                }
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    getParentActivity().startActivityForResult(Intent.createChooser(intent, LocaleController.getString(R.string.ShareFile)), 500);
                } catch (Throwable ignored) {}
            });
        });
    }

    private static ArrayList<File> flattenFiles(java.util.List<File> roots) {
        ArrayList<File> out = new ArrayList<>();
        if (roots == null) {
            return out;
        }
        for (File f : roots) {
            collectFilesRecursive(f, out);
        }
        return out;
    }

    private static void collectFilesRecursive(File f, ArrayList<File> out) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    collectFilesRecursive(c, out);
                }
            }
        } else {
            out.add(f);
        }
    }

    private static boolean deleteRecursively(File f) {
        if (f == null || !f.exists()) {
            return false;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursively(c);
                }
            }
        }
        return f.delete();
    }

    private static boolean copyRecursively(File src, File dst) {
        if (src == null || !src.exists()) {
            return false;
        }
        if (src.isDirectory()) {
            if (!dst.exists() && !dst.mkdirs()) {
                return false;
            }
            File[] children = src.listFiles();
            if (children != null) {
                for (File c : children) {
                    if (!copyRecursively(c, new File(dst, c.getName()))) {
                        return false;
                    }
                }
            }
            return true;
        }
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            return AndroidUtilities.copyFile(in, out);
        } catch (IOException e) {
            FileLog.e(e);
            dst.delete();
            return false;
        }
    }

    private static boolean moveRecursively(File src, File dst) {
        if (src == null || !src.exists()) {
            return false;
        }
        if (src.renameTo(dst)) {
            return true;
        }
        if (copyRecursively(src, dst)) {
            return deleteRecursively(src);
        }
        return false;
    }

    private static boolean isSameOrChild(File source, File targetDir) {
        try {
            String s = source.getCanonicalPath();
            String t = targetDir.getCanonicalPath();
            return t.equals(s) || t.startsWith(s + File.separator);
        } catch (IOException e) {
            String s = source.getAbsolutePath();
            String t = targetDir.getAbsolutePath();
            return t.equals(s) || t.startsWith(s + File.separator);
        }
    }

    private static File uniqueDestinationFile(File dir, String fileName) {
        File candidate = new File(dir, fileName);
        if (!candidate.exists()) {
            return candidate;
        }
        int dot = fileName.lastIndexOf('.');
        String base = dot > 0 ? fileName.substring(0, dot) : fileName;
        String ext = dot > 0 ? fileName.substring(dot) : "";
        for (int i = 1; i <= 999; i++) {
            File f = new File(dir, base + " (" + i + ")" + ext);
            if (!f.exists()) {
                return f;
            }
        }
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }

    private static String extractExt(String name) {
        if (TextUtils.isEmpty(name)) {
            return "";
        }
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot < name.length() - 1) {
            return name.substring(dot + 1).toLowerCase(Locale.US);
        }
        return "";
    }

    private static boolean isGalleryCompatibleFile(File f) {
        if (f == null || f.isDirectory()) {
            return false;
        }
        String ext = extractExt(f.getName());
        return "jpg".equals(ext) || "jpeg".equals(ext) || "png".equals(ext) || "gif".equals(ext)
                || "webp".equals(ext) || "heic".equals(ext) || "heif".equals(ext) || "bmp".equals(ext)
                || isVideoExtension(ext);
    }

    private static boolean isVideoExtension(String ext) {
        return "mp4".equals(ext) || "webm".equals(ext) || "3gp".equals(ext) || "mov".equals(ext) || "mkv".equals(ext);
    }

    private static String resolveMimeType(String fileName) {
        String ext = extractExt(fileName);
        if (!TextUtils.isEmpty(ext)) {
            String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (!TextUtils.isEmpty(m)) {
                return m;
            }
        }
        if ("ogg".equals(ext) || "opus".equals(ext)) return "audio/ogg";
        if ("webp".equals(ext)) return "image/webp";
        return "application/octet-stream";
    }

    private static String queryDisplayName(ContentResolver resolver, Uri uri) {
        try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    return c.getString(idx);
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private class ListAdapter extends RecyclerListView.SelectionAdapter {
        private final Context mContext;

        ListAdapter(Context context) {
            mContext = context;
        }

        FileItem getFileItem(int position) {
            int idx = position - 1;
            if (idx >= 0 && idx < visibleItems.size()) {
                return visibleItems.get(idx);
            }
            return null;
        }

        @Override
        public int getItemCount() {
            return 1 + visibleItems.size();
        }

        @Override
        public int getItemViewType(int position) {
            return position == 0 ? 0 : 1;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return holder.getItemViewType() == 1;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view;
            if (viewType == 0) {
                GraySectionCell sectionCell = new GraySectionCell(mContext);
                sectionCell.getTextView().setSingleLine(true);
                sectionCell.getTextView().setEllipsize(TextUtils.TruncateAt.MIDDLE);
                sectionCell.getTextView().setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                view = sectionCell;
            } else {
                view = new SharedDocumentCell(mContext, SharedDocumentCell.VIEW_TYPE_PICKER);
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            if (holder.getItemViewType() == 0) {
                GraySectionCell cell = (GraySectionCell) holder.itemView;
                cell.setText(currentDir != null ? currentDir.getAbsolutePath() : "");
                return;
            }
            SharedDocumentCell cell = (SharedDocumentCell) holder.itemView;
            FileItem item = getFileItem(position);
            if (item == null) {
                return;
            }
            boolean divider = position < getItemCount() - 1;
            if (item.isParentLink) {
                cell.setTextAndValueAndTypeAndThumb("..", "Parent folder", null, null, R.drawable.files_folder, divider);
                cell.setChecked(false, false);
                return;
            }
            if (item.isDirectory) {
                String subtitle = item.childCount + (item.childCount == 1 ? " item" : " items");
                cell.setTextAndValueAndTypeAndThumb(item.name, subtitle, null, null, R.drawable.files_folder, divider);
            } else {
                String subtitle = AndroidUtilities.formatFileSize(item.size);
                if (item.lastModified > 0) {
                    subtitle += " • " + LocaleController.formatDateAudio(item.lastModified / 1000L, true);
                }
                String thumb = isGalleryCompatibleFile(item.file) && !isVideoExtension(item.ext) && !AndroidUtilities.isInternalUri(Uri.fromFile(item.file))
                        ? item.file.getAbsolutePath()
                        : null;
                cell.setTextAndValueAndTypeAndThumb(item.name, subtitle, TextUtils.isEmpty(item.ext) ? "file" : item.ext, thumb, 0, divider);
            }
            cell.setChecked(selectedFiles.contains(item.file), false);
        }
    }

    @Override
    public ArrayList<ThemeDescription> getThemeDescriptions() {
        ArrayList<ThemeDescription> themeDescriptions = new ArrayList<>();
        themeDescriptions.add(new ThemeDescription(listView, ThemeDescription.FLAG_CELLBACKGROUNDCOLOR, new Class[]{SharedDocumentCell.class, GraySectionCell.class}, null, null, null, Theme.key_windowBackgroundWhite));
        themeDescriptions.add(new ThemeDescription(fragmentView, ThemeDescription.FLAG_BACKGROUND, null, null, null, null, Theme.key_windowBackgroundWhite));
        return themeDescriptions;
    }
}

package org.telegram.ui;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;
import org.veyra.client.VeyraActionLog;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.TimeZone;

// Veyra: exports Action Log entries as CSV (spreadsheets) or JSON (scripts) and opens the share sheet.
// Written off the UI thread into Telegram's cache dir, shared through the app's FileProvider.
public final class VeyraActionExport {

    private VeyraActionExport() {
    }

    // `names`: person name per user id, resolved on the UI thread by the caller.
    public static void share(BaseFragment fragment, ArrayList<VeyraActionLog.Entry> entries, HashMap<Long, String> names, boolean json, String baseName) {
        if (fragment == null || entries == null) {
            return;
        }
        if (entries.isEmpty()) {
            BulletinFactory.of(fragment).createErrorBulletin("Nothing to export").show();
            return;
        }
        final ArrayList<VeyraActionLog.Entry> list = new ArrayList<>(entries);
        Utilities.globalQueue.postRunnable(() -> {
            File file = null;
            try {
                String stamp = new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date());
                String safe = baseName.replaceAll("[^A-Za-z0-9_-]+", "_");
                file = new File(AndroidUtilities.getCacheDir(), "veyra_action_log_" + safe + "_" + stamp + (json ? ".json" : ".csv"));
                try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
                    if (json) {
                        w.write(toJson(list, names));
                    } else {
                        w.write('﻿'); // lets spreadsheet apps detect UTF-8
                        writeCsv(w, list, names);
                    }
                }
            } catch (Throwable t) {
                FileLog.e(t);
                file = null;
            }
            final File result = file;
            AndroidUtilities.runOnUIThread(() -> open(fragment, result, json));
        });
    }

    private static void open(BaseFragment fragment, File file, boolean json) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) {
            return;
        }
        if (file == null) {
            BulletinFactory.of(fragment).createErrorBulletin("Export failed").show();
            return;
        }
        try {
            Uri uri = FileProvider.getUriForFile(activity, ApplicationLoader.getApplicationId() + ".provider", file);
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType(json ? "application/json" : "text/csv");
            intent.putExtra(Intent.EXTRA_STREAM, uri);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(Intent.createChooser(intent, "Export Action Log"));
        } catch (Throwable t) {
            FileLog.e(t);
            BulletinFactory.of(fragment).createErrorBulletin("Export failed").show();
        }
    }

    private static String iso(int date) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US);
        f.setTimeZone(TimeZone.getDefault());
        return f.format(new Date(date * 1000L));
    }

    private static String typeName(int type) {
        switch (type) {
            case VeyraActionLog.TYPE_MESSAGE_DELETED: return "message_deleted";
            case VeyraActionLog.TYPE_MESSAGES_DELETED: return "messages_deleted";
            case VeyraActionLog.TYPE_MESSAGE_EDITED: return "message_edited";
            case VeyraActionLog.TYPE_REACTION_ADDED: return "reaction_added";
            case VeyraActionLog.TYPE_REACTION_REMOVED: return "reaction_removed";
            case VeyraActionLog.TYPE_NAME: return "name";
            case VeyraActionLog.TYPE_USERNAME: return "username";
            case VeyraActionLog.TYPE_PHOTO: return "photo";
            case VeyraActionLog.TYPE_PHONE: return "phone";
            case VeyraActionLog.TYPE_BIO: return "bio";
            case VeyraActionLog.TYPE_PREMIUM: return "premium";
            case VeyraActionLog.TYPE_CONTACT: return "contact";
            case VeyraActionLog.TYPE_ONLINE: return "online";
            case VeyraActionLog.TYPE_CHAT_WIPED: return "chat_deleted_for_both";
            case VeyraActionLog.TYPE_ACCOUNT_DELETED: return "account_deleted";
            case VeyraActionLog.TYPE_TYPED_NOT_SENT: return "typed_not_sent";
            case VeyraActionLog.TYPE_LAST_SEEN: return "last_seen";
            case VeyraActionLog.TYPE_EMOJI_STATUS: return "emoji_status";
            case VeyraActionLog.TYPE_BIRTHDAY: return "birthday";
            case VeyraActionLog.TYPE_STORY: return "story";
            default: return "type_" + type;
        }
    }

    private static String csv(String value) {
        if (value == null) {
            return "";
        }
        if (value.indexOf(',') >= 0 || value.indexOf('"') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            return '"' + value.replace("\"", "\"\"") + '"';
        }
        return value;
    }

    private static void writeCsv(Writer w, ArrayList<VeyraActionLog.Entry> list, HashMap<Long, String> names) throws Exception {
        w.write("date,unix_time,person,user_id,type,event,details,message_id,old_value,new_value,extra\n");
        for (VeyraActionLog.Entry e : list) {
            String[] cols = {
                    iso(e.date), String.valueOf(e.date), names != null ? names.get(e.uid) : null, String.valueOf(e.uid),
                    typeName(e.type), VeyraActionLogActivity.title(e), VeyraActionLogActivity.detail(e),
                    e.mid > 0 ? String.valueOf(e.mid) : "", e.oldValue, e.newValue, String.valueOf(e.extra)
            };
            for (int i = 0; i < cols.length; i++) {
                if (i > 0) w.write(',');
                w.write(csv(cols[i]));
            }
            w.write('\n');
        }
    }

    private static String toJson(ArrayList<VeyraActionLog.Entry> list, HashMap<Long, String> names) throws Exception {
        JSONArray array = new JSONArray();
        for (VeyraActionLog.Entry e : list) {
            JSONObject o = new JSONObject();
            o.put("date", iso(e.date));
            o.put("unix_time", e.date);
            o.put("user_id", e.uid);
            String name = names != null ? names.get(e.uid) : null;
            if (name != null) o.put("person", name);
            o.put("type", typeName(e.type));
            o.put("event", VeyraActionLogActivity.title(e));
            String detail = VeyraActionLogActivity.detail(e);
            if (detail != null) o.put("details", detail);
            if (e.mid > 0) o.put("message_id", e.mid);
            if (e.oldValue != null) o.put("old_value", e.oldValue);
            if (e.newValue != null) o.put("new_value", e.newValue);
            if (e.extra != 0) o.put("extra", e.extra);
            array.put(o);
        }
        JSONObject root = new JSONObject();
        root.put("format", "veyra-action-log");
        root.put("version", 1);
        root.put("exported", iso((int) (System.currentTimeMillis() / 1000)));
        root.put("entries", array);
        return root.toString(2);
    }
}

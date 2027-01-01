package org.veyra.client;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.Map;

// Veyra: export and import of Veyra settings as a JSON file.
//
// Included: Veyra options (veyra_ui_config), Ghost Mode (veyra_ghost), chat scopes (veyra_scope)
// and the two updater choices. Left out on purpose:
// - custom API ID/hash and device identity (veyra_credentials_*): secrets that must not end up in a file;
// - local read marks, secret chat requests and the updater's pending download: device state, not settings;
// - the cached group member counts: rebuilt as chats load.
public final class VeyraSettingsBackup {

    public static final String FORMAT = "veyra-settings";
    public static final int VERSION = 1;

    private static final String[] FULL_FILES = {"veyra_ui_config", "veyra_ghost", "veyra_scope", "veyra_action_watch"};
    private static final String UPDATER_FILE = "veyra_updater";
    private static final String[] UPDATER_KEYS = {"autoCheck", "betaChannel"};
    private static final String[] SKIPPED_KEYS = {"memberCounts"};

    private VeyraSettingsBackup() {
    }

    private static SharedPreferences prefs(String name) {
        return ApplicationLoader.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE);
    }

    private static boolean isSkipped(String key) {
        for (String k : SKIPPED_KEYS) {
            if (k.equals(key)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isUpdaterKey(String key) {
        for (String k : UPDATER_KEYS) {
            if (k.equals(key)) {
                return true;
            }
        }
        return false;
    }

    private static JSONObject encode(Object value) throws Exception {
        JSONObject o = new JSONObject();
        if (value instanceof Boolean) {
            o.put("t", "b");
        } else if (value instanceof Integer) {
            o.put("t", "i");
        } else if (value instanceof Long) {
            o.put("t", "l");
        } else if (value instanceof Float) {
            o.put("t", "f");
            o.put("v", String.valueOf(value));
            return o;
        } else if (value instanceof String) {
            o.put("t", "s");
        } else {
            return null;
        }
        o.put("v", value);
        return o;
    }

    private static JSONObject dump(String file, boolean updaterOnly) throws Exception {
        JSONObject out = new JSONObject();
        for (Map.Entry<String, ?> e : prefs(file).getAll().entrySet()) {
            String key = e.getKey();
            if (key == null || isSkipped(key) || updaterOnly && !isUpdaterKey(key)) {
                continue;
            }
            JSONObject v = encode(e.getValue());
            if (v != null) {
                out.put(key, v);
            }
        }
        return out;
    }

    public static String exportJson() throws Exception {
        JSONObject root = new JSONObject();
        root.put("format", FORMAT);
        root.put("version", VERSION);
        root.put("app", VeyraUpdater.currentVersionLabel());
        root.put("created", System.currentTimeMillis());
        JSONObject files = new JSONObject();
        for (String f : FULL_FILES) {
            files.put(f, dump(f, false));
        }
        files.put(UPDATER_FILE, dump(UPDATER_FILE, true));
        root.put("prefs", files);
        return root.toString(2);
    }

    private static void put(SharedPreferences.Editor ed, String key, JSONObject v) throws Exception {
        String t = v.getString("t");
        switch (t) {
            case "b": ed.putBoolean(key, v.getBoolean("v")); break;
            case "i": ed.putInt(key, v.getInt("v")); break;
            case "l": ed.putLong(key, v.getLong("v")); break;
            case "f": ed.putFloat(key, Float.parseFloat(v.getString("v"))); break;
            case "s": ed.putString(key, v.getString("v")); break;
            default: break;
        }
    }

    // Replaces the current settings with the backup. Throws if the text is not a Veyra backup;
    // in that case nothing is changed. Returns the number of restored values.
    public static int importJson(String text) throws Exception {
        JSONObject root = new JSONObject(text);
        if (!FORMAT.equals(root.optString("format")) || root.optInt("version", 0) < 1) {
            throw new IllegalArgumentException("Not a Veyra settings backup");
        }
        if (root.optInt("version", 0) > VERSION) {
            throw new IllegalArgumentException("This backup was made by a newer Veyra version");
        }
        JSONObject files = root.getJSONObject("prefs");

        // Parse everything first so a broken file changes nothing.
        ArrayList<Object[]> pending = new ArrayList<>();
        for (String f : FULL_FILES) {
            JSONObject data = files.optJSONObject(f);
            if (data != null) {
                pending.add(new Object[]{f, data, false});
            }
        }
        JSONObject updater = files.optJSONObject(UPDATER_FILE);
        if (updater != null) {
            pending.add(new Object[]{UPDATER_FILE, updater, true});
        }
        for (Object[] p : pending) {
            JSONObject data = (JSONObject) p[1];
            Iterator<String> it = data.keys();
            while (it.hasNext()) {
                JSONObject v = data.getJSONObject(it.next());
                v.getString("t");
                if (!v.has("v")) {
                    throw new IllegalArgumentException("Damaged backup");
                }
            }
        }

        int count = 0;
        for (Object[] p : pending) {
            String file = (String) p[0];
            JSONObject data = (JSONObject) p[1];
            boolean updaterOnly = (Boolean) p[2];
            SharedPreferences sp = prefs(file);
            SharedPreferences.Editor ed = sp.edit();
            if (!updaterOnly) {
                for (String key : sp.getAll().keySet()) {
                    if (!isSkipped(key)) {
                        ed.remove(key);
                    }
                }
            }
            Iterator<String> it = data.keys();
            while (it.hasNext()) {
                String key = it.next();
                if (isSkipped(key) || updaterOnly && !isUpdaterKey(key)) {
                    continue;
                }
                put(ed, key, data.getJSONObject(key));
                count++;
            }
            ed.commit();
        }

        VeyraUIConfig.load();
        VeyraGhost.load();
        VeyraScope.reloadAll();
        VeyraActionWatch.reload();
        if (updater != null) {
            SharedPreferences up = prefs(UPDATER_FILE);
            VeyraUpdater u = VeyraUpdater.getInstance();
            u.setAutoCheck(up.getBoolean("autoCheck", u.autoCheck));
            u.setBetaChannel(up.getBoolean("betaChannel", u.betaChannel));
        }
        return count;
    }
}

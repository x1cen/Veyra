package org.veyra.client;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

// Veyra: duress code. A second passcode, set in Passcode settings while a passcode is on. Entering it on
// the lock screen instead of the real passcode logs out every account (auth.logOut, a few seconds at
// most) and then erases all app data (ActivityManager.clearApplicationUserData): Telegram's and Veyra's
// databases, kept messages, logs, settings, keys and caches. The app closes and starts like a fresh install.
//
// Stored in SharedPreferences "veyra_duress" as a salted SHA-256 hash, plus the passcode type it was made
// for. It only works while a passcode of that type is on; setting a new passcode turns it off (clear()),
// because the two codes are checked against each other only when the duress code is set.
// For PINs the lock screen checks while typing, so neither code may start with the other (checked at setup,
// which asks for the current passcode first).
public final class VeyraDuress {

    private static final String PREFS = "veyra_duress";
    private static volatile boolean wiping;

    private VeyraDuress() {
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // A duress code exists and fits the passcode that is on now.
    public static boolean isSet() {
        if (ApplicationLoader.applicationContext == null || TextUtils.isEmpty(SharedConfig.passcodeHash)) {
            return false;
        }
        SharedPreferences p = prefs();
        return !TextUtils.isEmpty(p.getString("hash", null)) && p.getInt("type", -1) == SharedConfig.passcodeType;
    }

    // A new passcode was set (PasscodeActivity): the old duress code no longer applies.
    public static void clear() {
        if (ApplicationLoader.applicationContext != null) {
            prefs().edit().clear().apply();
        }
    }

    private static String hash(byte[] salt, String code) {
        byte[] codeBytes = code.getBytes(StandardCharsets.UTF_8);
        byte[] bytes = new byte[salt.length * 2 + codeBytes.length];
        System.arraycopy(salt, 0, bytes, 0, salt.length);
        System.arraycopy(codeBytes, 0, bytes, salt.length, codeBytes.length);
        System.arraycopy(salt, 0, bytes, salt.length + codeBytes.length, salt.length);
        return Utilities.bytesToHex(Utilities.computeSHA256(bytes, 0, bytes.length));
    }

    private static boolean matches(String code) {
        if (TextUtils.isEmpty(code) || !isSet()) {
            return false;
        }
        try {
            SharedPreferences p = prefs();
            byte[] salt = Utilities.hexToBytes(p.getString("salt", ""));
            return salt != null && salt.length > 0 && hash(salt, code).equals(p.getString("hash", ""));
        } catch (Throwable t) {
            FileLog.e(t);
            return false;
        }
    }

    private static void save(String code) {
        byte[] salt = new byte[16];
        Utilities.random.nextBytes(salt);
        prefs().edit()
                .putString("salt", Utilities.bytesToHex(salt))
                .putString("hash", hash(salt, code))
                .putInt("type", SharedConfig.passcodeType)
                .commit();
    }

    // PasscodeView, before the real passcode is checked. True when the code was the duress code: the
    // wipe has started and the lock screen must stay as it is.
    public static boolean checkAndWipe(String code) {
        if (wiping) {
            return true;
        }
        if (!matches(code)) {
            return false;
        }
        wiping = true;
        new Thread(VeyraDuress::wipe, "veyraDuress").start();
        return true;
    }

    private static void wipe() {
        Context context = ApplicationLoader.applicationContext;
        // 1. End every session on the server, so the accounts stay logged out even if this device's
        //    data could be recovered. Without a connection this times out; the keys are erased anyway.
        try {
            int count = 0;
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                if (UserConfig.getInstance(a).isClientActivated()) count++;
            }
            CountDownLatch latch = new CountDownLatch(count);
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                if (!UserConfig.getInstance(a).isClientActivated()) continue;
                try {
                    ConnectionsManager.getInstance(a).sendRequest(new TLRPC.TL_auth_logOut(), (response, error) -> latch.countDown());
                } catch (Throwable t) {
                    latch.countDown();
                }
            }
            latch.await(5, TimeUnit.SECONDS);
        } catch (Throwable t) {
            FileLog.e(t);
        }
        // 2. Erase all app data. The system kills the app right after.
        boolean cleared = false;
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            cleared = am != null && am.clearApplicationUserData();
        } catch (Throwable t) {
            FileLog.e(t);
        }
        if (!cleared) {
            // Fallback: delete what we can reach and stop the process.
            try {
                File dataDir = context.getFilesDir().getParentFile();
                if (dataDir != null) {
                    File[] children = dataDir.listFiles();
                    if (children != null) {
                        for (File f : children) {
                            if (!"lib".equals(f.getName())) deleteRecursive(f);
                        }
                    }
                }
                File external = context.getExternalFilesDir(null);
                if (external != null && external.getParentFile() != null) {
                    deleteRecursive(external.getParentFile());
                }
                File externalCache = context.getExternalCacheDir();
                if (externalCache != null) {
                    deleteRecursive(externalCache);
                }
            } catch (Throwable ignore) {
            }
            android.os.Process.killProcess(android.os.Process.myPid());
            System.exit(0);
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null) return;
        File[] children = f.isDirectory() ? f.listFiles() : null;
        if (children != null) {
            for (File c : children) deleteRecursive(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    // ---- setup (Passcode settings, Veyra > Privacy & Security) ----

    public static String stateText() {
        if (TextUtils.isEmpty(SharedConfig.passcodeHash)) return "Needs a passcode";
        return isSet() ? "On" : "Off";
    }

    public static void showSettings(BaseFragment fragment, Runnable onChanged) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        if (TextUtils.isEmpty(SharedConfig.passcodeHash)) {
            AlertDialog.Builder b = new AlertDialog.Builder(context);
            b.setTitle("Duress Code");
            b.setMessage("Turn on a passcode first (Settings > Privacy and Security > Passcode Lock). The duress code is a second passcode for it.");
            b.setPositiveButton("OK", null);
            fragment.showDialog(b.create());
            return;
        }
        if (!isSet()) {
            showIntro(fragment, onChanged);
            return;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle("Duress Code");
        b.setItems(new CharSequence[]{"Change Duress Code", "Turn Off Duress Code"}, (d, which) -> {
            if (which == 0) {
                askCurrent(fragment, onChanged);
            } else {
                clear();
                if (onChanged != null) onChanged.run();
            }
        });
        fragment.showDialog(b.create());
    }

    private static void showIntro(BaseFragment fragment, Runnable onChanged) {
        AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity());
        b.setTitle("Duress Code");
        b.setMessage("A second passcode for emergencies. If you enter it on the lock screen instead of your real passcode, Veyra logs out of every account and erases all of its data on this phone: chats, kept messages, logs, settings and keys. The app then starts like a fresh install.\n\nThis can't be undone. Files you saved to the phone's gallery or Downloads stay.");
        b.setPositiveButton("Set Duress Code", (d, w) -> askCurrent(fragment, onChanged));
        b.setNegativeButton("Cancel", null);
        fragment.showDialog(b.create());
    }

    private interface CodeCallback {
        void onCode(String code);
    }

    private static boolean isPin() {
        return SharedConfig.passcodeType == SharedConfig.PASSCODE_TYPE_PIN;
    }

    private static void askCode(BaseFragment fragment, String title, String message, CodeCallback callback) {
        Context context = fragment.getParentActivity();
        if (context == null) return;
        EditTextBoldCursor input = new EditTextBoldCursor(context);
        input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        input.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        input.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
        input.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        input.setCursorSize(AndroidUtilities.dp(20));
        input.setCursorWidth(1.5f);
        input.setBackground(null);
        input.setLineColors(Theme.getColor(Theme.key_windowBackgroundWhiteInputField), Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated), Theme.getColor(Theme.key_text_RedRegular));
        input.setSingleLine(true);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        input.setInputType(isPin()
                ? InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setTypeface(android.graphics.Typeface.DEFAULT);
        input.setTransformationMethod(android.text.method.PasswordTransformationMethod.getInstance());
        input.setHint(isPin() ? "PIN" : "Password");
        input.setPadding(0, AndroidUtilities.dp(8), 0, AndroidUtilities.dp(8));
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 44, 24, 0, 24, 0));

        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle(title);
        b.setMessage(message);
        b.setView(box);
        b.setPositiveButton("Next", null);
        b.setNegativeButton("Cancel", null);
        AlertDialog dialog = b.create();
        dialog.setOnShowListener(di -> {
            input.requestFocus();
            AndroidUtilities.showKeyboard(input);
            android.view.View button = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE);
            if (button != null) {
                button.setOnClickListener(v -> {
                    String code = input.getText() == null ? "" : input.getText().toString();
                    if (code.isEmpty()) {
                        AndroidUtilities.shakeViewSpring(input, -6);
                        return;
                    }
                    dialog.dismiss();
                    callback.onCode(code);
                });
            }
        });
        fragment.showDialog(dialog);
    }

    private static void error(BaseFragment fragment, String text, Runnable retry) {
        AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity());
        b.setTitle("Duress Code");
        b.setMessage(text);
        b.setPositiveButton("Try Again", (d, w) -> retry.run());
        b.setNegativeButton("Cancel", null);
        fragment.showDialog(b.create());
    }

    private static void askCurrent(BaseFragment fragment, Runnable onChanged) {
        askCode(fragment, "Current Passcode", "Enter your current passcode first.", real -> {
            if (!SharedConfig.checkPasscode(real)) {
                error(fragment, "That's not your current passcode.", () -> askCurrent(fragment, onChanged));
                return;
            }
            askNew(fragment, real, onChanged);
        });
    }

    private static void askNew(BaseFragment fragment, String real, Runnable onChanged) {
        String hint = isPin()
                ? "Enter the duress PIN: 4 to " + Math.max(8, SharedConfig.passcodeLength) + " digits, different from your passcode."
                : "Enter the duress password, different from your passcode.";
        askCode(fragment, "Duress Code", hint, code -> {
            String problem = null;
            if (code.equals(real)) {
                problem = "The duress code must be different from your passcode.";
            } else if (isPin()) {
                if (!code.matches("[0-9]+") || code.length() < 4 || code.length() > Math.max(8, SharedConfig.passcodeLength)) {
                    problem = "Use 4 to " + Math.max(8, SharedConfig.passcodeLength) + " digits.";
                } else if (code.startsWith(real) || real.startsWith(code)) {
                    // the lock screen checks PINs while you type: one code must not begin with the other
                    problem = "The duress PIN can't begin with your passcode, and your passcode can't begin with it.";
                }
            }
            if (problem != null) {
                error(fragment, problem, () -> askNew(fragment, real, onChanged));
                return;
            }
            askCode(fragment, "Repeat Duress Code", "Enter the duress code again.", repeat -> {
                if (!repeat.equals(code)) {
                    error(fragment, "The codes don't match.", () -> askNew(fragment, real, onChanged));
                    return;
                }
                save(code);
                if (onChanged != null) onChanged.run();
                AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity());
                b.setTitle("Duress Code Set");
                b.setMessage("Entering it on the lock screen erases Veyra from this phone and logs out every account. Changing your passcode turns the duress code off.");
                b.setPositiveButton("OK", null);
                fragment.showDialog(b.create());
            });
        });
    }
}

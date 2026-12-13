package org.veyra.client;

import android.content.SharedPreferences;
import android.text.Spannable;
import android.text.TextUtils;

import org.telegram.messenger.LinkifyPort;
import org.telegram.messenger.MessagesController;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.URLSpanReplacement;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reliable link-preview detection, caching and secret-chat persistence.
 *
 * Fixes several upstream issues that caused link previews to be missed or never generated:
 * 1. AndroidUtilities.WEB_URL ends with an ASCII-only \b|$ boundary, which truncates URLs with
 *    non-ASCII paths (e.g. Persian Wikipedia) or trailing non-word chars (=, -, +, /) when followed
 *    by text/newlines, misses uppercase schemes (HTTPS://), and swallows adjacent Persian text into
 *    ASCII TLDs (example.comسلام).
 * 2. ChatActivity.searchLinks ran Regex over the live mutable Editable on searchQueue (race).
 * 3. ChatActivity cached TL_webPageEmpty in an unsynchronized HashMap read on searchQueue and
 *    written on the UI thread, poisoning retries and risking ConcurrentModificationException.
 * 4. Secret-chat "Link Previews" (secretWebpage2) was saved only to global prefs but read from
 *    per-account prefs on secondary accounts, and sending before getWebPagePreview finished left
 *    TL_decryptedMessageMediaEmpty because TL_webPagePending wasn't handed to ChatActivityEnterView
 *    and fast sends had no pending fallback.
 */
public final class VeyraLinkPreview {

    private static final String PREF_SECRET_WEBPAGE = "secretWebpage2";
    private static final int MAX_CACHE_ENTRIES = 8;

    private static final String NON_ASCII_IRI = "\u00A0-\uD7FF\uF900-\uFDCF\uFDF0-\uFFEF";
    private static final String ASCII_LABEL = "[a-zA-Z0-9](?:[a-zA-Z0-9_\\-]{0,61}[a-zA-Z0-9])?";
    private static final String IRI_LABEL = "[a-zA-Z0-9" + NON_ASCII_IRI + "](?:[a-zA-Z0-9" + NON_ASCII_IRI + "_\\-]{0,61}[a-zA-Z0-9" + NON_ASCII_IRI + "])?";
    private static final String IP_ADDRESS =
            "(?:(?:25[0-5]|2[0-4][0-9]|[0-1][0-9]{2}|[1-9][0-9]|[1-9])\\."
                    + "(?:25[0-5]|2[0-4][0-9]|[0-1][0-9]{2}|[1-9][0-9]|[1-9]|0)\\."
                    + "(?:25[0-5]|2[0-4][0-9]|[0-1][0-9]{2}|[1-9][0-9]|[1-9]|0)\\."
                    + "(?:25[0-5]|2[0-4][0-9]|[0-1][0-9]{2}|[1-9][0-9]|[0-9]))";
    // Keep ASCII TLDs separate from non-ASCII IDN TLDs so adjacent non-Latin text (e.g. example.comسلام)
    // is never merged into the TLD.
    private static final String TLD = "(?:xn--[a-zA-Z0-9\\-]{2,59}|[a-zA-Z]{2,63}|[" + NON_ASCII_IRI + "]{2,63})";
    private static final String ASCII_TLD = "(?:xn--[a-zA-Z0-9\\-]{2,59}|[a-zA-Z]{2,63})";
    private static final String HOST_NAME = "(?:" + IRI_LABEL + "\\.)+" + TLD;
    private static final String ASCII_HOST_NAME = "(?:" + ASCII_LABEL + "\\.)+" + ASCII_TLD;
    private static final String PROTOCOL_HOST = "(?:" + HOST_NAME + "|" + IP_ADDRESS + "|" + ASCII_LABEL + ")";
    // Bare domains without a scheme require ASCII host labels so non-Latin words separated by a dot (e.g. سلام.خوبی) are not mistaken for URLs.
    private static final String BARE_HOST = "(?:" + ASCII_HOST_NAME + "|" + IP_ADDRESS + ")";
    private static final String USER_INFO = "(?:[a-zA-Z0-9$\\-_.+!*'(),;?&=%]{1,64}(?::[a-zA-Z0-9$\\-_.+!*'(),;?&=%]{0,25})?@)";
    private static final String PORT = "(?::\\d{1,5})";
    // Path/query/fragment runs to whitespace or delimiter; trailing sentence punctuation is trimmed in code.
    private static final String PATH_QUERY = "(?:[/?#][^\\s<>\"'\u00AB\u00BB\u2039\u203A\u200B-\u200F\u202A-\u202E\u2066-\u2069]*)";

    private static final Pattern URL_PATTERN = Pattern.compile(
            "(?:(?i:https?|ton|tg|tonsite)://" + USER_INFO + "?" + PROTOCOL_HOST + PORT + "?" + PATH_QUERY + "?)"
                    + "|(?:" + BARE_HOST + PORT + "?" + PATH_QUERY + "?)"
    );
    private static final Pattern STRICT_BARE_HOST = Pattern.compile(
            "^(?i:" + LinkifyPort.STRICT_HOST_NAME + ")(?:[:/?#]|$)"
    );

    private VeyraLinkPreview() {
    }

    /** Immutable text + hyperlink spans captured on the UI thread before background matching. */
    public static final class TextSnapshot {
        public final String text;
        public final ArrayList<String> spanUrls;

        TextSnapshot(String text, ArrayList<String> spanUrls) {
            this.text = text;
            this.spanUrls = spanUrls;
        }
    }

    /** Thread-safe small LRU cache for resolved TL_webPage previews (never caches empty/pending). */
    public static final class Cache {
        private final LinkedHashMap<String, TLRPC.WebPage> map = new LinkedHashMap<String, TLRPC.WebPage>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, TLRPC.WebPage> eldest) {
                return size() > MAX_CACHE_ENTRIES;
            }
        };

        public synchronized TLRPC.WebPage get(String key) {
            return key == null ? null : map.get(key);
        }

        public synchronized void put(String key, TLRPC.WebPage webpage) {
            if (key != null && webpage instanceof TLRPC.TL_webPage) {
                map.put(key, webpage);
            }
        }
    }

    /** Captures an immutable snapshot of the input text and its URL spans on the UI thread. */
    public static TextSnapshot snapshot(CharSequence charSequence) {
        if (charSequence == null || charSequence.length() == 0) {
            return new TextSnapshot("", null);
        }
        ArrayList<String> spanUrls = null;
        if (charSequence instanceof Spannable) {
            URLSpanReplacement[] spans = ((Spannable) charSequence).getSpans(0, charSequence.length(), URLSpanReplacement.class);
            if (spans != null && spans.length > 0) {
                spanUrls = new ArrayList<>(spans.length);
                for (URLSpanReplacement span : spans) {
                    if (span != null && !TextUtils.isEmpty(span.getURL())) {
                        spanUrls.add(span.getURL());
                    }
                }
            }
        }
        return new TextSnapshot(charSequence.toString(), spanUrls);
    }

    /** Extracts URLs (including hyperlink spans) from a UI-thread snapshot. */
    public static ArrayList<CharSequence> extractUrls(TextSnapshot snapshot) {
        if (snapshot == null) {
            return null;
        }
        ArrayList<CharSequence> urls = extractUrls(snapshot.text);
        if (snapshot.spanUrls != null && !snapshot.spanUrls.isEmpty()) {
            if (urls == null) {
                urls = new ArrayList<>(snapshot.spanUrls.size());
            }
            urls.addAll(snapshot.spanUrls);
        }
        return urls;
    }

    /** Extracts URLs from plain text, handling non-ASCII paths and trailing punctuation cleanly. */
    public static ArrayList<CharSequence> extractUrls(CharSequence source) {
        if (source == null || source.length() == 0) {
            return null;
        }
        String text = source.toString();
        ArrayList<CharSequence> urls = null;
        Matcher m = URL_PATTERN.matcher(text);
        while (m.find()) {
            int start = m.start();
            int end = m.end();
            String raw = text.substring(start, end);
            boolean hasScheme = hasScheme(raw);
            if (start > 0) {
                char prev = text.charAt(start - 1);
                if (prev == '@') {
                    continue;
                }
                if (!hasScheme && (isAsciiAlphaNum(prev) || prev == '_' || prev == '.' || prev == '/')) {
                    continue;
                }
            }
            // Single-label hosts without a dot are only valid for tg:// / ton:// deep links.
            if (hasScheme && !isValidSchemeHost(raw)) {
                continue;
            }
            String cleaned = trimTrailingPunctuation(raw);
            if (cleaned.isEmpty()) {
                continue;
            }
            if (urls == null) {
                urls = new ArrayList<>();
            }
            urls.add(cleaned);
        }
        return urls;
    }

    private static boolean hasScheme(String url) {
        int idx = url.indexOf("://");
        if (idx <= 0 || idx > 7) {
            return false;
        }
        for (int i = 0; i < idx; i++) {
            char c = url.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidSchemeHost(String url) {
        int idx = url.indexOf("://");
        String scheme = url.substring(0, idx).toLowerCase();
        if ("tg".equals(scheme) || "ton".equals(scheme)) {
            return true;
        }
        int hostStart = idx + 3;
        int hostEnd = url.length();
        for (int i = hostStart; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                hostEnd = i;
                break;
            }
        }
        int at = url.indexOf('@', hostStart);
        if (at >= 0 && at < hostEnd) {
            hostStart = at + 1;
        }
        return url.indexOf('.', hostStart) >= 0 && url.indexOf('.', hostStart) < hostEnd;
    }

    private static boolean isAsciiAlphaNum(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    static String trimTrailingPunctuation(String url) {
        int end = url.length();
        while (end > 0) {
            char last = url.charAt(end - 1);
            if (last == '.' || last == ',' || last == ';' || last == ':' || last == '!' || last == '?'
                    || last == '\u060C' || last == '\u061B' || last == '\u061F') {
                end--;
                continue;
            }
            if (last == ')' && hasExcessCloser(url, end, '(', ')')) {
                end--;
                continue;
            }
            if (last == ']' && hasExcessCloser(url, end, '[', ']')) {
                end--;
                continue;
            }
            if (last == '}' && hasExcessCloser(url, end, '{', '}')) {
                end--;
                continue;
            }
            break;
        }
        return url.substring(0, end);
    }

    private static boolean hasExcessCloser(String s, int len, char open, char close) {
        int balance = 0;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c == open) {
                balance++;
            } else if (c == close) {
                balance--;
            }
        }
        return balance < 0;
    }

    /**
     * Builds a pending webpage for an outgoing secret-chat message when the user sent it before
     * the live preview request returned (and Secret Chat Link Previews is enabled).
     */
    public static TLRPC.WebPage pendingSecretWebPage(int account, String message, ArrayList<TLRPC.MessageEntity> entities) {
        if (MessagesController.getInstance(account).secretWebpagePreview != 1) {
            return null;
        }
        String url = firstUrl(message, entities);
        if (TextUtils.isEmpty(url)) {
            return null;
        }
        TLRPC.TL_webPageUrlPending pending = new TLRPC.TL_webPageUrlPending();
        pending.url = url;
        return pending;
    }

    private static String firstUrl(String message, ArrayList<TLRPC.MessageEntity> entities) {
        ArrayList<CharSequence> urls = extractUrls(message);
        if (urls != null) {
            for (int i = 0; i < urls.size(); i++) {
                String url = urls.get(i).toString();
                if (hasScheme(url) || STRICT_BARE_HOST.matcher(url).find()) {
                    return url;
                }
            }
        }
        if (entities != null) {
            for (int i = 0; i < entities.size(); i++) {
                TLRPC.MessageEntity e = entities.get(i);
                if (e instanceof TLRPC.TL_messageEntityTextUrl && !TextUtils.isEmpty(e.url)) {
                    return e.url;
                }
            }
        }
        return null;
    }

    /** Reads secretWebpage2 from account prefs, falling back to global prefs where upstream wrote it. */
    public static int loadSecretWebpagePreview(SharedPreferences accountPrefs) {
        if (accountPrefs != null && accountPrefs.contains(PREF_SECRET_WEBPAGE)) {
            return accountPrefs.getInt(PREF_SECRET_WEBPAGE, 2);
        }
        return MessagesController.getGlobalMainSettings().getInt(PREF_SECRET_WEBPAGE, 2);
    }

    /** Writes secretWebpage2 to both the current account's prefs and global prefs so it survives restart on all accounts. */
    public static void saveSecretWebpagePreview(int account, int value) {
        MessagesController.getMainSettings(account).edit().putInt(PREF_SECRET_WEBPAGE, value).apply();
        MessagesController.getGlobalMainSettings().edit().putInt(PREF_SECRET_WEBPAGE, value).apply();
    }
}

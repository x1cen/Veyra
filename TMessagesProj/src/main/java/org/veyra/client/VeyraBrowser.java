package org.veyra.client;

import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.web.BotWebViewContainer;

// Veyra: small additions to mini apps and the in-app browser.
// - "Copy URL" in a mini app's ⋮ menu copies the page it shows. The launch data Telegram appends to a mini
//   app's address (#tgWebAppData=…, which signs you in to the app) is cut off, so a copied link never carries it.
// - Swiping right no longer closes the in-app browser (VeyraUIConfig.browserSwipeToClose, off by default):
//   on web pages the gesture clashed with sliders and maps and closed the page by accident.
public final class VeyraBrowser {

    // Menu id of "Copy URL" (ActionBarMenu menus); far from Telegram's R.id values.
    public static final int MENU_COPY_URL = 9701;

    private VeyraBrowser() {
    }

    // The page's address without the mini app's launch data, or null if there is none.
    public static String currentUrl(BotWebViewContainer container) {
        if (container == null || container.getWebView() == null) {
            return null;
        }
        String url = null;
        try {
            url = container.getWebView().getUrl();
        } catch (Exception ignore) {
        }
        if (TextUtils.isEmpty(url)) {
            url = container.getUrlLoaded();
        }
        if (TextUtils.isEmpty(url)) {
            return null;
        }
        int hash = url.indexOf('#');
        if (hash >= 0 && url.indexOf("tgWebApp", hash) >= 0) {
            url = url.substring(0, hash);
        }
        return url;
    }

    public static void copyUrl(BotWebViewContainer container, BulletinFactory bulletins) {
        String url = currentUrl(container);
        if (url == null) {
            return;
        }
        AndroidUtilities.addToClipboard(url);
        if (bulletins != null && AndroidUtilities.shouldShowClipboardToast()) {
            bulletins.createCopyLinkBulletin().show();
        }
    }

    // Whether a swipe to the right may close (or step back in) the in-app browser.
    public static boolean allowSwipeBack(boolean webPage) {
        return !webPage || VeyraUIConfig.browserSwipeToClose;
    }
}

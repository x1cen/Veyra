package org.telegram.ui;

import android.content.Context;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.utils.proxy.ProxySettings;
import org.veyra.client.dnstunnel.VeyraDnsProber;
import org.veyra.client.dnstunnel.VeyraDnsProfile;
import org.veyra.client.dnstunnel.VeyraDnsProxy;
import org.veyra.client.dnstunnel.VeyraDnsTunnelManager;

import java.util.ArrayList;
import java.util.List;

/**
 * Telegram-native UI helper for DNS Tunnel protocols (DNSTT, Slipstream, NoizDNS, VayDNS)
 * embedded directly inside {@link ProxySettingsActivity}.
 *
 * Places Advanced Settings inside the upper options card (opening a dedicated
 * {@link VeyraDnsAdvancedActivity} screen) and gives Auto-Tune Resolvers its own
 * independent card right below.
 */
final class VeyraProxySettingsHelper {

    private final BaseFragment fragment;
    private final Context context;
    private final Runnable onValidationChanged;
    private final Runnable onInfoTextChanged;

    private final VeyraDnsProfile profile;
    private String resolversDraft;
    private String dohUrlDraft;
    private boolean ignoreResolverChange;
    private int lastAutoTuneMs;
    private ProxySettings.Type currentType = ProxySettings.Type.SOCKS5;

    private LinearLayout inputFieldsContainer;
    private FrameLayout pubkeyContainer;
    private EditTextBoldCursor pubkeyField;
    private FrameLayout resolverContainer;
    private EditTextBoldCursor resolverField;

    private TextCheckCell autoLightCell;
    private TextSettingsCell advancedSettingsCell;
    private TextSettingsCell autoTuneCell;
    private ShadowSectionCell autoTuneShadow;

    VeyraProxySettingsHelper(
            BaseFragment fragment,
            Context context,
            ProxySettings initialSettings,
            Runnable onValidationChanged,
            Runnable onInfoTextChanged
    ) {
        this.fragment = fragment;
        this.context = context;
        this.onValidationChanged = onValidationChanged;
        this.onInfoTextChanged = onInfoTextChanged;
        if (initialSettings != null && VeyraDnsProxy.isDnsType(initialSettings.getType())) {
            this.profile = VeyraDnsProxy.toProfile(initialSettings);
        } else {
            this.profile = new VeyraDnsProfile();
        }
        this.resolversDraft = this.profile.getResolversEditableText();
        this.dohUrlDraft = this.profile.dohUrl != null ? this.profile.dohUrl : "";
    }

    /**
     * Inserts the inline Public Key and DNS Resolvers / DoH URL fields into ProxySettingsActivity's
     * {@code inputFieldsContainer} right after Port (before optional Username/Password).
     */
    void attachInputFields(LinearLayout inputFieldsContainer, int insertIndex) {
        this.inputFieldsContainer = inputFieldsContainer;

        pubkeyContainer = new FrameLayout(context);
        pubkeyField = createTelegramInputField(
                "Public Key",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        );
        if (!TextUtils.isEmpty(profile.pubkeyHex)) {
            pubkeyField.setText(profile.pubkeyHex);
            pubkeyField.setSelection(pubkeyField.length());
        }
        pubkeyField.addTextChangedListener(new SimpleTextWatcher() {
            @Override
            public void afterTextChanged(Editable s) {
                profile.pubkeyHex = s != null ? s.toString().trim().replaceAll("\\s+", "") : "";
                onValidationChanged.run();
            }
        });
        pubkeyContainer.addView(pubkeyField, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.LEFT | Gravity.TOP, 17, 0, 17, 0));
        pubkeyContainer.setVisibility(View.GONE);
        inputFieldsContainer.addView(pubkeyContainer, insertIndex, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 64));

        resolverContainer = new FrameLayout(context);
        resolverField = createTelegramInputField(
                "DNS Resolvers",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_URI
        );
        resolverField.addTextChangedListener(new SimpleTextWatcher() {
            @Override
            public void afterTextChanged(Editable s) {
                if (ignoreResolverChange) {
                    return;
                }
                String text = s != null ? s.toString() : "";
                if (isDohActive(currentType)) {
                    dohUrlDraft = text.trim();
                    profile.dohUrl = dohUrlDraft;
                } else {
                    resolversDraft = text;
                    profile.setResolversFromText(text);
                }
                onValidationChanged.run();
            }
        });
        resolverContainer.addView(resolverField, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.LEFT | Gravity.TOP, 17, 0, 17, 0));
        resolverContainer.setVisibility(View.GONE);
        inputFieldsContainer.addView(resolverContainer, insertIndex + 1, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 64));
    }

    /**
     * Places Auto-Enable Light Mode and Advanced Settings inside the upper routing options card
     * (right before {@code routingOptionsShadow}), and gives Auto-Tune Resolvers its own
     * independent card directly below {@code routingOptionsShadow}.
     */
    void attachOptionRows(LinearLayout linearLayout2, ShadowSectionCell routingOptionsShadow) {
        int shadowIdx = linearLayout2.indexOfChild(routingOptionsShadow);
        int insertUpper = shadowIdx >= 0 ? shadowIdx : linearLayout2.getChildCount();

        autoLightCell = new TextCheckCell(context);
        ThemeBind.selectorBackground(autoLightCell, Theme.getSelectorDrawable(true),
                ThemeBind.of(Theme.key_windowBackgroundWhite), ThemeBind.of(Theme.key_listSelector));
        autoLightCell.setTextAndValueAndCheck(
                "Auto-Enable Light Mode",
                "Limit automatic downloads while connected",
                VeyraDnsTunnelManager.getInstance().isAutoLightMode(),
                true,
                true
        );
        autoLightCell.setOnClickListener(v -> {
            VeyraDnsTunnelManager mgr = VeyraDnsTunnelManager.getInstance();
            boolean next = !mgr.isAutoLightMode();
            mgr.setAutoLightMode(next);
            autoLightCell.setChecked(next);
        });
        autoLightCell.setVisibility(View.GONE);
        linearLayout2.addView(autoLightCell, insertUpper++,
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        advancedSettingsCell = new TextSettingsCell(context);
        ThemeBind.selectorBackground(advancedSettingsCell, Theme.getSelectorDrawable(true),
                ThemeBind.of(Theme.key_windowBackgroundWhite), ThemeBind.of(Theme.key_listSelector));
        advancedSettingsCell.setOnClickListener(v -> openAdvancedSettings());
        advancedSettingsCell.setVisibility(View.GONE);
        linearLayout2.addView(advancedSettingsCell, insertUpper,
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Independent Auto-Tune Resolvers card right after routingOptionsShadow (before Share).
        int afterShadow = linearLayout2.indexOfChild(routingOptionsShadow) + 1;

        autoTuneCell = new TextSettingsCell(context);
        ThemeBind.selectorBackground(autoTuneCell, Theme.getSelectorDrawable(true),
                ThemeBind.of(Theme.key_windowBackgroundWhite), ThemeBind.of(Theme.key_listSelector));
        autoTuneCell.setText("Auto-Tune Resolvers", false);
        ThemeBind.textColor(autoTuneCell.getTextView(), Theme.key_windowBackgroundWhiteBlueText4);
        autoTuneCell.setOnClickListener(v -> runAutoTune());
        autoTuneCell.setVisibility(View.GONE);
        linearLayout2.addView(autoTuneCell, afterShadow++,
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        autoTuneShadow = new ShadowSectionCell(context);
        autoTuneShadow.setVisibility(View.GONE);
        linearLayout2.addView(autoTuneShadow, afterShadow,
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void openAdvancedSettings() {
        if (fragment.getParentActivity() == null || !VeyraDnsProxy.isDnsType(currentType)) {
            return;
        }
        if (isDohActive(currentType)) {
            profile.dohUrl = dohUrlDraft != null ? dohUrlDraft.trim() : "";
        } else {
            profile.setResolversFromText(resolversDraft);
        }
        fragment.presentFragment(new VeyraDnsAdvancedActivity(currentType, profile, this::onAdvancedChanged));
    }

    private void onAdvancedChanged() {
        if (!VeyraDnsProxy.isDnsType(currentType)) {
            return;
        }
        if (isDohActive(currentType)) {
            dohUrlDraft = profile.dohUrl != null ? profile.dohUrl : "";
        } else {
            if (TextUtils.isEmpty(resolversDraft)) {
                resolversDraft = "8.8.8.8:53, 1.1.1.1:53";
            }
            profile.setResolversFromText(resolversDraft);
        }
        syncResolverFieldTextAndHint(false);
        updateAutoTuneCardVisibility(true);
        updateAdvancedHeaderRow();
        onInfoTextChanged.run();
        onValidationChanged.run();
    }

    /** Moves IME focus to the next visible input field inside {@code inputFieldsContainer}. */
    boolean focusNextVisibleField(View currentField) {
        if (inputFieldsContainer == null || currentField == null) {
            return false;
        }
        View currentParent = (View) currentField.getParent();
        int idx = inputFieldsContainer.indexOfChild(currentParent);
        if (idx < 0) {
            return false;
        }
        for (int i = idx + 1; i < inputFieldsContainer.getChildCount(); i++) {
            View child = inputFieldsContainer.getChildAt(i);
            if (child.getVisibility() == View.VISIBLE && child instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) child;
                for (int j = 0; j < vg.getChildCount(); j++) {
                    View inner = vg.getChildAt(j);
                    if (inner instanceof EditText && inner.getVisibility() == View.VISIBLE) {
                        inner.requestFocus();
                        return true;
                    }
                }
            }
        }
        return false;
    }

    boolean isDohActive(ProxySettings.Type type) {
        return VeyraDnsProxy.isDnsType(type)
                && type != ProxySettings.Type.SLIPSTREAM
                && VeyraDnsProfile.TRANSPORT_DOH.equals(profile.transport);
    }

    void onProxyTypeChanged(
            ProxySettings.Type type,
            boolean animated,
            EditTextBoldCursor ipField,
            TextCheckCell browserCell
    ) {
        this.currentType = type;
        boolean isDns = VeyraDnsProxy.isDnsType(type);

        if (ipField != null) {
            ipField.setHintText(
                    isDns ? "Domain" : LocaleController.getString(R.string.UseProxyAddress),
                    animated
            );
        }

        if (isDns) {
            profile.protocol = VeyraDnsProxy.protocolForType(type);
            if (type == ProxySettings.Type.SLIPSTREAM) {
                profile.transport = VeyraDnsProfile.TRANSPORT_UDP;
            }
            if (TextUtils.isEmpty(resolversDraft)) {
                resolversDraft = "8.8.8.8:53, 1.1.1.1:53";
                profile.setResolversFromText(resolversDraft);
            }
        }

        if (pubkeyContainer != null) {
            pubkeyContainer.setVisibility(isDns && VeyraDnsProxy.requiresPubkey(type) ? View.VISIBLE : View.GONE);
        }
        if (resolverContainer != null) {
            resolverContainer.setVisibility(isDns ? View.VISIBLE : View.GONE);
            if (isDns) {
                syncResolverFieldTextAndHint(animated);
            }
        }

        if (browserCell != null) {
            browserCell.setDivider(isDns);
        }
        if (autoLightCell != null) {
            autoLightCell.setVisibility(isDns ? View.VISIBLE : View.GONE);
            if (isDns) {
                autoLightCell.setChecked(VeyraDnsTunnelManager.getInstance().isAutoLightMode());
            }
        }
        if (advancedSettingsCell != null) {
            advancedSettingsCell.setVisibility(isDns ? View.VISIBLE : View.GONE);
        }

        updateAutoTuneCardVisibility(isDns);
        if (isDns) {
            updateAdvancedHeaderRow();
        }
    }

    private void updateAutoTuneCardVisibility(boolean isDns) {
        boolean showAutoTune = isDns && !isDohActive(currentType);
        if (autoTuneCell != null) {
            autoTuneCell.setVisibility(showAutoTune ? View.VISIBLE : View.GONE);
            if (showAutoTune) {
                if (lastAutoTuneMs > 0) {
                    autoTuneCell.setTextAndValue("Auto-Tune Resolvers", lastAutoTuneMs + " ms", false);
                } else {
                    autoTuneCell.setText("Auto-Tune Resolvers", false);
                }
                ThemeBind.textColor(autoTuneCell.getTextView(), Theme.key_windowBackgroundWhiteBlueText4);
            }
        }
        if (autoTuneShadow != null) {
            autoTuneShadow.setVisibility(showAutoTune ? View.VISIBLE : View.GONE);
        }
    }

    private void syncResolverFieldTextAndHint(boolean animated) {
        if (resolverField == null) {
            return;
        }
        boolean doh = isDohActive(currentType);
        resolverField.setHintText(doh ? "DoH URL" : "DNS Resolvers", animated);
        String target = doh ? dohUrlDraft : resolversDraft;
        ignoreResolverChange = true;
        if (!TextUtils.equals(resolverField.getText(), target)) {
            resolverField.setText(target);
            resolverField.setSelection(resolverField.length());
        }
        ignoreResolverChange = false;
    }

    private void updateAdvancedHeaderRow() {
        if (advancedSettingsCell == null) {
            return;
        }
        String summary;
        if (currentType == ProxySettings.Type.SLIPSTREAM) {
            summary = VeyraDnsProfile.CC_DCUBIC.equalsIgnoreCase(profile.congestionControl) ? "DCUBIC" : "BBR";
        } else {
            summary = VeyraDnsProfile.transportDisplayName(profile.transport);
            if (VeyraDnsProfile.TRANSPORT_UDP.equals(profile.transport)
                    && VeyraDnsProfile.MODE_FANOUT.equals(profile.resolverMode)) {
                summary = summary + " · Fanout";
            }
        }
        advancedSettingsCell.setTextAndValue("Advanced Settings", summary, false);
    }

    void applyPastedSettings(
            ProxySettings pasted,
            String rawClip,
            EditTextBoldCursor ipField,
            EditTextBoldCursor userField,
            EditTextBoldCursor passField
    ) {
        VeyraDnsProfile imported = VeyraDnsProxy.toProfile(pasted);
        copyProfileFields(imported, this.profile);
        this.resolversDraft = this.profile.getResolversEditableText();
        this.dohUrlDraft = this.profile.dohUrl != null ? this.profile.dohUrl : "";
        this.lastAutoTuneMs = 0;

        if (ipField != null) {
            ipField.setText(this.profile.domain);
            ipField.setSelection(ipField.length());
        }
        if (userField != null) {
            userField.setText(this.profile.socksUsername);
        }
        if (passField != null) {
            passField.setText(this.profile.socksPassword);
        }
        if (pubkeyField != null) {
            pubkeyField.setText(this.profile.pubkeyHex);
            pubkeyField.setSelection(pubkeyField.length());
        }
        syncResolverFieldTextAndHint(false);

        String warning = VeyraDnsProxy.getImportWarning(rawClip);
        if (warning != null && !warning.isEmpty() && fragment.getParentActivity() != null) {
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.info, warning).show();
        }
    }

    boolean isValid(ProxySettings.Type type, String domainText) {
        if (!VeyraDnsProxy.isDnsType(type)) {
            return false;
        }
        return buildProxySettings(type, domainText, "", "").isValid();
    }

    ProxySettings buildProxySettings(ProxySettings.Type type, String domainText, String user, String password) {
        VeyraDnsProfile snapshot = profile.copy();
        snapshot.protocol = VeyraDnsProxy.protocolForType(type);
        snapshot.domain = VeyraDnsProxy.normalizeDomain(domainText);
        snapshot.socksUsername = user != null ? user.trim() : "";
        snapshot.socksPassword = password != null ? password : "";
        if (type == ProxySettings.Type.SLIPSTREAM) {
            snapshot.transport = VeyraDnsProfile.TRANSPORT_UDP;
            snapshot.pubkeyHex = "";
        } else if (pubkeyField != null) {
            snapshot.pubkeyHex = pubkeyField.getText() != null
                    ? pubkeyField.getText().toString().trim().replaceAll("\\s+", "")
                    : "";
        }
        if (isDohActive(type)) {
            snapshot.dohUrl = dohUrlDraft != null ? dohUrlDraft.trim() : "";
        } else {
            snapshot.setResolversFromText(resolversDraft);
        }
        return VeyraDnsProxy.fromProfile(snapshot);
    }

    void addThemeDescriptions(ArrayList<ThemeDescription> list) {
        addInputThemeDescriptions(list, pubkeyField);
        addInputThemeDescriptions(list, resolverField);
    }

    void updateThemedColors() {
        rebindInputFieldColors(pubkeyField);
        rebindInputFieldColors(resolverField);
        if (autoTuneCell != null) {
            ThemeBind.textColor(autoTuneCell.getTextView(), Theme.key_windowBackgroundWhiteBlueText4);
        }
    }

    void delegateThemeColors() {
        rebindInputLineColors(pubkeyField);
        rebindInputLineColors(resolverField);
    }

    private static void addInputThemeDescriptions(ArrayList<ThemeDescription> list, EditTextBoldCursor field) {
        if (field == null) return;
        list.add(new ThemeDescription(field, ThemeDescription.FLAG_HINTTEXTCOLOR, null, null, null, null, Theme.key_windowBackgroundWhiteHintText));
        list.add(new ThemeDescription(field, ThemeDescription.FLAG_HINTTEXTCOLOR | ThemeDescription.FLAG_PROGRESSBAR, null, null, null, null, Theme.key_windowBackgroundWhiteBlueHeader));
    }

    private static void rebindInputFieldColors(EditTextBoldCursor field) {
        if (field == null) return;
        ThemeBind.editHintColor(field, Theme.key_windowBackgroundWhiteHintText);
        ThemeBind.cursorColor(field, Theme.key_windowBackgroundWhiteBlackText);
        ThemeBind.editHeaderHintColor(field, Theme.key_windowBackgroundWhiteBlueHeader);
    }

    private static void rebindInputLineColors(EditTextBoldCursor field) {
        if (field == null) return;
        ThemeBind.lineColors(field, Theme.key_windowBackgroundWhiteInputField,
                Theme.key_windowBackgroundWhiteInputFieldActivated, Theme.key_text_RedRegular);
    }

    private EditTextBoldCursor createTelegramInputField(String hint, int inputType) {
        EditTextBoldCursor field = new EditTextBoldCursor(context);
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        ThemeBind.editHintColor(field, Theme.key_windowBackgroundWhiteHintText);
        ThemeBind.textColor(field, Theme.key_windowBackgroundWhiteBlackText);
        field.setBackground(null);
        ThemeBind.cursorColor(field, Theme.key_windowBackgroundWhiteBlackText);
        field.setCursorSize(AndroidUtilities.dp(20));
        field.setCursorWidth(1.5f);
        field.setSingleLine(true);
        field.setGravity((LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL);
        ThemeBind.editHeaderHintColor(field, Theme.key_windowBackgroundWhiteBlueHeader);
        field.setTransformHintToHeader(true);
        ThemeBind.lineColors(field, Theme.key_windowBackgroundWhiteInputField,
                Theme.key_windowBackgroundWhiteInputFieldActivated, Theme.key_text_RedRegular);
        field.setInputType(inputType);
        field.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        field.setHintText(hint);
        field.setPadding(0, 0, 0, 0);
        field.setOnEditorActionListener((textView, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_NEXT) {
                focusNextVisibleField(textView);
                return true;
            }
            return false;
        });
        return field;
    }

    private void runAutoTune() {
        if (fragment.getParentActivity() == null) return;
        final AlertDialog progress = new AlertDialog(fragment.getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progress.setCanCancel(true);
        fragment.showDialog(progress);

        final List<String> candidates = new ArrayList<>();
        profile.setResolversFromText(resolversDraft);
        if (profile.resolvers != null) {
            for (VeyraDnsProfile.ResolverEntry e : profile.resolvers) {
                if (e != null && e.address != null && !e.address.trim().isEmpty()) {
                    candidates.add(e.address.trim());
                }
            }
        }
        candidates.addAll(VeyraDnsProber.DEFAULT_CANDIDATES);

        String probeDomain = "example.com";
        if (inputFieldsContainer != null && inputFieldsContainer.getChildCount() > 0) {
            View first = inputFieldsContainer.getChildAt(0);
            if (first instanceof ViewGroup && ((ViewGroup) first).getChildCount() > 0) {
                View inner = ((ViewGroup) first).getChildAt(0);
                if (inner instanceof EditText && ((EditText) inner).getText() != null) {
                    String typed = VeyraDnsProxy.normalizeDomain(((EditText) inner).getText().toString());
                    if (!typed.isEmpty()) {
                        probeDomain = typed;
                    }
                }
            }
        }
        final String domain = probeDomain;
        final String proto = VeyraDnsProxy.protocolForType(currentType);
        final Context appContext = context.getApplicationContext();

        Utilities.globalQueue.postRunnable(() -> {
            final VeyraDnsProber.AutoTuneResult res =
                    VeyraDnsProber.probeAndAutoTune(appContext, candidates, domain, proto, 2500);
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    progress.dismiss();
                } catch (Throwable ignore) {
                }
                if (fragment.getParentActivity() == null) return;
                if (res.workingResolvers.isEmpty()) {
                    BulletinFactory.of(fragment).createErrorBulletin("No reachable UDP resolvers found").show();
                    return;
                }
                List<VeyraDnsProfile.ResolverEntry> top = new ArrayList<>();
                int take = Math.min(3, res.workingResolvers.size());
                for (int i = 0; i < take; i++) {
                    top.add(new VeyraDnsProfile.ResolverEntry(res.workingResolvers.get(i).resolver, profile.authoritative));
                }
                profile.resolvers = top;
                resolversDraft = profile.getResolversEditableText();
                lastAutoTuneMs = res.bestRttMs;

                String tuningNote = "";
                if (currentType == ProxySettings.Type.VAYDNS) {
                    profile.vaydnsMaxQnameLen = res.recommendedMaxQnameLen;
                    profile.vaydnsRps = res.recommendedRps;
                    tuningNote = " · QNAME " + res.recommendedMaxQnameLen;
                } else if (currentType == ProxySettings.Type.DNSTT || currentType == ProxySettings.Type.NOIZDNS) {
                    if (res.recommendedMaxQnameLen < 220 && res.recommendedMaxPayload > 0) {
                        profile.maxPayload = res.recommendedMaxPayload;
                        tuningNote = " · Payload " + res.recommendedMaxPayload + " B";
                    } else {
                        profile.maxPayload = 0;
                    }
                }

                syncResolverFieldTextAndHint(false);
                updateAutoTuneCardVisibility(VeyraDnsProxy.isDnsType(currentType));
                updateAdvancedHeaderRow();
                onValidationChanged.run();

                BulletinFactory.of(fragment)
                        .createSimpleBulletin(
                                R.raw.contact_check,
                                "Selected " + top.size() + " resolvers (" + res.bestRttMs + " ms" + tuningNote + ")"
                        )
                        .show();
            });
        });
    }

    private static void copyProfileFields(VeyraDnsProfile src, VeyraDnsProfile dst) {
        dst.name = src.name;
        dst.protocol = src.protocol;
        dst.domain = src.domain;
        dst.pubkeyHex = src.pubkeyHex;
        dst.resolvers = new ArrayList<>();
        if (src.resolvers != null) {
            for (VeyraDnsProfile.ResolverEntry e : src.resolvers) {
                if (e != null) dst.resolvers.add(e.copy());
            }
        }
        dst.socksUsername = src.socksUsername;
        dst.socksPassword = src.socksPassword;
        dst.transport = src.transport;
        dst.dohUrl = src.dohUrl;
        dst.dotSni = src.dotSni;
        dst.resolverMode = src.resolverMode;
        dst.rrSpreadCount = src.rrSpreadCount;
        dst.authoritative = src.authoritative;
        dst.edns0Size = src.edns0Size;
        dst.maxPayload = src.maxPayload;
        dst.initPollMs = src.initPollMs;
        dst.maxPollMs = src.maxPollMs;
        dst.pollLimit = src.pollLimit;
        dst.noizZeroPad = src.noizZeroPad;
        dst.stealthMode = src.stealthMode;
        dst.pollJitter = src.pollJitter;
        dst.burstMode = src.burstMode;
        dst.coverTraffic = src.coverTraffic;
        dst.vaydnsCompat = src.vaydnsCompat;
        dst.vaydnsClientIdLen = src.vaydnsClientIdLen;
        dst.vaydnsRrType = src.vaydnsRrType;
        dst.vaydnsMaxQnameLen = src.vaydnsMaxQnameLen;
        dst.vaydnsMaxNumLabels = src.vaydnsMaxNumLabels;
        dst.vaydnsRps = src.vaydnsRps;
        dst.vaydnsKeepaliveMs = src.vaydnsKeepaliveMs;
        dst.vaydnsIdleTimeoutMs = src.vaydnsIdleTimeoutMs;
        dst.vaydnsUdpTimeoutMs = src.vaydnsUdpTimeoutMs;
        dst.congestionControl = src.congestionControl;
        dst.keepAliveMs = src.keepAliveMs;
        dst.idlePollMs = src.idlePollMs;
        dst.idleTimeoutMs = src.idleTimeoutMs;
        dst.gsoEnabled = src.gsoEnabled;
        dst.pinnedCertPem = src.pinnedCertPem;
    }

    private abstract static class SimpleTextWatcher implements TextWatcher {
        @Override
        public void beforeTextChanged(CharSequence s, int start, int count, int after) {
        }

        @Override
        public void onTextChanged(CharSequence s, int start, int before, int count) {
        }
    }
}

package org.telegram.ui;

import android.content.Context;
import android.os.Build;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.transition.ChangeBounds;
import android.transition.Fade;
import android.transition.TransitionManager;
import android.transition.TransitionSet;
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
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.utils.proxy.ProxySettings;
import org.veyra.client.dnstunnel.VeyraDnsProber;
import org.veyra.client.dnstunnel.VeyraDnsProfile;
import org.veyra.client.dnstunnel.VeyraDnsProxy;
import org.veyra.client.dnstunnel.VeyraDnsTunnelManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Telegram-native UI helper for DNS Tunnel protocols (DNSTT, Slipstream, NoizDNS, VayDNS)
 * embedded directly inside {@link ProxySettingsActivity}.
 *
 * Keeps all DNS-specific inline inputs, resolver Auto-Tune, and collapsible Advanced Settings
 * visually identical to Telegram's proxy form while minimizing hooks in upstream code.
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
    private boolean advancedExpanded;
    private int lastAutoTuneMs;
    private ProxySettings.Type currentType = ProxySettings.Type.SOCKS5;

    private LinearLayout rootLayout;
    private LinearLayout inputFieldsContainer;
    private FrameLayout pubkeyContainer;
    private EditTextBoldCursor pubkeyField;
    private FrameLayout resolverContainer;
    private EditTextBoldCursor resolverField;

    private TextCheckCell autoLightCell;
    private TextSettingsCell autoTuneCell;
    private TextSettingsCell advancedToggleCell;
    private LinearLayout advancedContainer;
    private ShadowSectionCell dnsToolsShadow;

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
     * Adds Auto-Enable Light Mode (inside the routing options card) and the DNS Tools / Advanced
     * Settings card directly into ProxySettingsActivity's {@code linearLayout2}.
     */
    void attachOptionRows(LinearLayout linearLayout2, ShadowSectionCell routingOptionsShadow) {
        this.rootLayout = linearLayout2;

        // Place Auto-Enable Light Mode right before routingOptionsShadow (same rounded card as Calls / In-App Browser).
        int shadowIdx = linearLayout2.indexOfChild(routingOptionsShadow);
        autoLightCell = new TextCheckCell(context);
        ThemeBind.selectorBackground(autoLightCell, Theme.getSelectorDrawable(true),
                ThemeBind.of(Theme.key_windowBackgroundWhite), ThemeBind.of(Theme.key_listSelector));
        autoLightCell.setTextAndValueAndCheck(
                "Auto-Enable Light Mode",
                "Limit automatic downloads while connected",
                VeyraDnsTunnelManager.getInstance().isAutoLightMode(),
                true,
                false
        );
        autoLightCell.setOnClickListener(v -> {
            VeyraDnsTunnelManager mgr = VeyraDnsTunnelManager.getInstance();
            boolean next = !mgr.isAutoLightMode();
            mgr.setAutoLightMode(next);
            autoLightCell.setChecked(next);
        });
        autoLightCell.setVisibility(View.GONE);
        linearLayout2.addView(autoLightCell, shadowIdx >= 0 ? shadowIdx : linearLayout2.getChildCount(),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Add DNS Tools & Advanced Settings card right after routingOptionsShadow (before Share).
        int afterShadow = linearLayout2.indexOfChild(routingOptionsShadow) + 1;

        autoTuneCell = new TextSettingsCell(context);
        ThemeBind.selectorBackground(autoTuneCell, Theme.getSelectorDrawable(true),
                ThemeBind.of(Theme.key_windowBackgroundWhite), ThemeBind.of(Theme.key_listSelector));
        autoTuneCell.setText("Auto-Tune Resolvers", true);
        ThemeBind.textColor(autoTuneCell.getTextView(), Theme.key_windowBackgroundWhiteBlueText4);
        autoTuneCell.setOnClickListener(v -> runAutoTune());
        autoTuneCell.setVisibility(View.GONE);
        linearLayout2.addView(autoTuneCell, afterShadow++, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        advancedToggleCell = new TextSettingsCell(context);
        ThemeBind.selectorBackground(advancedToggleCell, Theme.getSelectorDrawable(true),
                ThemeBind.of(Theme.key_windowBackgroundWhite), ThemeBind.of(Theme.key_listSelector));
        advancedToggleCell.setOnClickListener(v -> {
            advancedExpanded = !advancedExpanded;
            animateLayoutChange();
            rebuildAdvancedRows();
            updateAdvancedHeaderRow();
        });
        advancedToggleCell.setVisibility(View.GONE);
        linearLayout2.addView(advancedToggleCell, afterShadow++, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        advancedContainer = new LinearLayout(context);
        advancedContainer.setOrientation(LinearLayout.VERTICAL);
        advancedContainer.setVisibility(View.GONE);
        linearLayout2.addView(advancedContainer, afterShadow++, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        dnsToolsShadow = new ShadowSectionCell(context);
        dnsToolsShadow.setVisibility(View.GONE);
        linearLayout2.addView(dnsToolsShadow, afterShadow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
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

        updateToolsCardVisibility(isDns);
        if (isDns) {
            updateAdvancedHeaderRow();
            if (advancedExpanded) {
                rebuildAdvancedRows();
            }
        }
    }

    private void updateToolsCardVisibility(boolean isDns) {
        boolean showAutoTune = isDns && !isDohActive(currentType);
        if (autoTuneCell != null) {
            autoTuneCell.setVisibility(showAutoTune ? View.VISIBLE : View.GONE);
            if (showAutoTune) {
                if (lastAutoTuneMs > 0) {
                    autoTuneCell.setTextAndValue("Auto-Tune Resolvers", lastAutoTuneMs + " ms", true);
                } else {
                    autoTuneCell.setText("Auto-Tune Resolvers", true);
                }
                ThemeBind.textColor(autoTuneCell.getTextView(), Theme.key_windowBackgroundWhiteBlueText4);
            }
        }
        if (advancedToggleCell != null) {
            advancedToggleCell.setVisibility(isDns ? View.VISIBLE : View.GONE);
        }
        if (advancedContainer != null) {
            advancedContainer.setVisibility(isDns && advancedExpanded ? View.VISIBLE : View.GONE);
        }
        if (dnsToolsShadow != null) {
            dnsToolsShadow.setVisibility(isDns ? View.VISIBLE : View.GONE);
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
        if (advancedToggleCell == null) {
            return;
        }
        String summary;
        if (advancedExpanded) {
            summary = "Hide";
        } else if (currentType == ProxySettings.Type.SLIPSTREAM) {
            summary = VeyraDnsProfile.CC_DCUBIC.equalsIgnoreCase(profile.congestionControl) ? "DCUBIC" : "BBR";
        } else {
            summary = VeyraDnsProfile.transportDisplayName(profile.transport);
        }
        advancedToggleCell.setTextAndValue("Advanced Settings", summary, advancedExpanded);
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

    private void rebuildAdvancedRows() {
        if (advancedContainer == null) {
            return;
        }
        advancedContainer.removeAllViews();
        if (!advancedExpanded || !VeyraDnsProxy.isDnsType(currentType)) {
            advancedContainer.setVisibility(View.GONE);
            return;
        }
        advancedContainer.setVisibility(View.VISIBLE);

        boolean isSlipstream = currentType == ProxySettings.Type.SLIPSTREAM;
        boolean isNoiz = currentType == ProxySettings.Type.NOIZDNS;
        boolean isVay = currentType == ProxySettings.Type.VAYDNS;

        if (!isSlipstream) {
            addValueRow("DNS Transport", VeyraDnsProfile.transportDisplayName(profile.transport), this::pickTransport);
            if (VeyraDnsProfile.TRANSPORT_DOT.equals(profile.transport)) {
                addValueRow("DoT Server Name",
                        TextUtils.isEmpty(profile.dotSni) ? "Auto" : profile.dotSni,
                        () -> editTextDialog("DoT Server Name", "dns.google", profile.dotSni, false, v -> {
                            profile.dotSni = v.trim();
                            refreshAdvancedUi();
                        }));
            }
            if (VeyraDnsProfile.TRANSPORT_UDP.equals(profile.transport)) {
                addValueRow("Resolver Mode",
                        VeyraDnsProfile.MODE_FANOUT.equals(profile.resolverMode) ? "Fanout" : "Round-Robin",
                        this::pickResolverMode);
                if (!VeyraDnsProfile.MODE_FANOUT.equals(profile.resolverMode)) {
                    addValueRow("Spread Count", String.valueOf(profile.rrSpreadCount),
                            () -> editNumberDialog("Spread Count (1–16)", profile.rrSpreadCount, 1, 16, v -> {
                                profile.rrSpreadCount = v;
                                refreshAdvancedUi();
                            }));
                }
            }
            addCheckRow("Authoritative Mode", "Direct server IP without recursion", profile.authoritative, v -> {
                profile.authoritative = v;
                profile.setResolversFromText(resolversDraft);
                refreshAdvancedUi();
            });
            addValueRow("EDNS0 Size", profile.edns0Size + " B",
                    () -> editNumberDialog("EDNS0 Size (512–4096 B)", profile.edns0Size, 512, 4096, v -> {
                        profile.edns0Size = v;
                        refreshAdvancedUi();
                    }));
            addValueRow("Max Payload", profile.maxPayload <= 0 ? "Auto" : profile.maxPayload + " B",
                    () -> editNumberDialog("Max Payload Bytes (0 = Auto)", profile.maxPayload, 0, 255, v -> {
                        profile.maxPayload = v;
                        refreshAdvancedUi();
                    }));
            addValueRow("Poll Timing",
                    profile.initPollMs + "–" + profile.maxPollMs + " ms · " + profile.pollLimit,
                    this::editPollTiming);
        }

        if (isNoiz) {
            addCheckRow("Stealth Mode", "Variable DNS label lengths (25–40 chars)", profile.stealthMode, v -> {
                profile.stealthMode = v;
                refreshAdvancedUi();
            });
            addCheckRow("Zero-Pad Data Queries", "Skip padding on data queries", profile.noizZeroPad, v -> {
                profile.noizZeroPad = v;
                refreshAdvancedUi();
            });
            addCheckRow("Poll Jitter", "Randomize poll timing (±30%)", profile.pollJitter, v -> {
                profile.pollJitter = v;
                refreshAdvancedUi();
            });
            addCheckRow("Burst / Slow-Poll", "Fast bursts on traffic, slow when idle", profile.burstMode, v -> {
                profile.burstMode = v;
                refreshAdvancedUi();
            });
            addCheckRow("Cover Traffic", "Send occasional decoy DNS queries", profile.coverTraffic, v -> {
                profile.coverTraffic = v;
                refreshAdvancedUi();
            });
        }

        if (isVay) {
            addCheckRow("DNSTT Compatibility", "8-byte ClientID and DNSTT framing", profile.vaydnsCompat, v -> {
                profile.vaydnsCompat = v;
                refreshAdvancedUi();
            });
            if (!profile.vaydnsCompat) {
                addValueRow("Client ID Length", profile.vaydnsClientIdLen + " B",
                        () -> editNumberDialog("Client ID Length (1–8 bytes)", profile.vaydnsClientIdLen, 1, 8, v -> {
                            profile.vaydnsClientIdLen = v;
                            refreshAdvancedUi();
                        }));
            }
            addValueRow("Record Type",
                    profile.vaydnsRrType != null ? profile.vaydnsRrType.toUpperCase(Locale.US) : "TXT",
                    this::pickVaydnsRrType);
            addValueRow("Max QNAME Length",
                    profile.vaydnsMaxQnameLen <= 0 ? "253" : String.valueOf(profile.vaydnsMaxQnameLen),
                    () -> editNumberDialog("Max QNAME Length (63–253)", profile.vaydnsMaxQnameLen, 63, 253, v -> {
                        profile.vaydnsMaxQnameLen = v;
                        refreshAdvancedUi();
                    }));
            addValueRow("Max Labels",
                    profile.vaydnsMaxNumLabels <= 0 ? "Auto" : String.valueOf(profile.vaydnsMaxNumLabels),
                    () -> editNumberDialog("Max Subdomain Labels (0 = Auto)", profile.vaydnsMaxNumLabels, 0, 10, v -> {
                        profile.vaydnsMaxNumLabels = v;
                        refreshAdvancedUi();
                    }));
            addValueRow("Rate Limit",
                    profile.vaydnsRps <= 0 ? "Unlimited" : profile.vaydnsRps + " req/s",
                    () -> editNumberDialog("Max Requests/Sec (0 = Unlimited)", profile.vaydnsRps, 0, 5000, v -> {
                        profile.vaydnsRps = v;
                        refreshAdvancedUi();
                    }));
            addValueRow("Timeouts",
                    (profile.vaydnsKeepaliveMs / 1000) + "s / "
                            + (profile.vaydnsIdleTimeoutMs / 1000) + "s / "
                            + (profile.vaydnsUdpTimeoutMs / 1000) + "s",
                    this::editVaydnsTimeouts);
        }

        if (isSlipstream) {
            addValueRow("Congestion Control",
                    VeyraDnsProfile.CC_DCUBIC.equalsIgnoreCase(profile.congestionControl) ? "DCUBIC" : "BBR",
                    this::pickCongestionControl);
            addCheckRow("Authoritative Mode", "Direct Slipstream server IP", profile.authoritative, v -> {
                profile.authoritative = v;
                profile.setResolversFromText(resolversDraft);
                refreshAdvancedUi();
            });
            addValueRow("Keep-Alive Interval", profile.keepAliveMs + " ms",
                    () -> editNumberDialog("Keep-Alive Interval (ms)", profile.keepAliveMs, 0, 60000, v -> {
                        profile.keepAliveMs = v;
                        refreshAdvancedUi();
                    }));
            addValueRow("Idle Poll Interval", profile.idlePollMs + " ms",
                    () -> editNumberDialog("Idle Poll Interval (ms)", profile.idlePollMs, 50, 10000, v -> {
                        profile.idlePollMs = v;
                        refreshAdvancedUi();
                    }));
            addValueRow("Idle Timeout", profile.idleTimeoutMs + " ms",
                    () -> editNumberDialog("Idle Timeout (ms)", profile.idleTimeoutMs, 5000, 300000, v -> {
                        profile.idleTimeoutMs = v;
                        refreshAdvancedUi();
                    }));
            addCheckRow("GSO Segmentation", "Coalesce outgoing QUIC bursts", profile.gsoEnabled, v -> {
                profile.gsoEnabled = v;
                refreshAdvancedUi();
            });
            addValueRow("Pinned Certificate",
                    !TextUtils.isEmpty(profile.pinnedCertPem) ? "Configured" : "None",
                    () -> editTextDialog("Pinned Certificate", "PEM or 64-char SHA-256 hex", profile.pinnedCertPem, true, v -> {
                        profile.pinnedCertPem = v.trim();
                        refreshAdvancedUi();
                    }));
        }

        TextSettingsCell resetCell = new TextSettingsCell(context);
        ThemeBind.selectorBackground(resetCell, Theme.getSelectorDrawable(true),
                ThemeBind.of(Theme.key_windowBackgroundWhite), ThemeBind.of(Theme.key_listSelector));
        resetCell.setText("Reset to Defaults", false);
        ThemeBind.textColor(resetCell.getTextView(), Theme.key_windowBackgroundWhiteBlueText4);
        resetCell.setOnClickListener(v -> {
            profile.resetAdvancedToOptimalDefaults();
            dohUrlDraft = "";
            if (TextUtils.isEmpty(resolversDraft)) {
                resolversDraft = "8.8.8.8:53, 1.1.1.1:53";
            }
            profile.setResolversFromText(resolversDraft);
            syncResolverFieldTextAndHint(true);
            updateToolsCardVisibility(true);
            onInfoTextChanged.run();
            onValidationChanged.run();
            refreshAdvancedUi();
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, "Advanced settings reset").show();
        });
        advancedContainer.addView(resetCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void addValueRow(String title, String value, Runnable onClick) {
        TextSettingsCell cell = new TextSettingsCell(context);
        ThemeBind.selectorBackground(cell, Theme.getSelectorDrawable(true),
                ThemeBind.of(Theme.key_windowBackgroundWhite), ThemeBind.of(Theme.key_listSelector));
        cell.setTextAndValue(title, value, true);
        cell.setOnClickListener(v -> onClick.run());
        advancedContainer.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void addCheckRow(String title, String subtitle, boolean checked, Consumer<Boolean> onToggle) {
        TextCheckCell cell = new TextCheckCell(context);
        ThemeBind.selectorBackground(cell, Theme.getSelectorDrawable(true),
                ThemeBind.of(Theme.key_windowBackgroundWhite), ThemeBind.of(Theme.key_listSelector));
        cell.setTextAndValueAndCheck(title, subtitle, checked, true, true);
        cell.setOnClickListener(v -> {
            boolean next = !cell.isChecked();
            cell.setChecked(next);
            onToggle.accept(next);
        });
        advancedContainer.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void refreshAdvancedUi() {
        updateAdvancedHeaderRow();
        rebuildAdvancedRows();
    }

    private void animateLayoutChange() {
        if (rootLayout == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            TransitionManager.endTransitions(rootLayout);
        }
        TransitionSet ts = new TransitionSet()
                .addTransition(new Fade(Fade.OUT))
                .addTransition(new ChangeBounds())
                .addTransition(new Fade(Fade.IN))
                .setInterpolator(CubicBezierInterpolator.DEFAULT)
                .setDuration(220);
        TransitionManager.beginDelayedTransition(rootLayout, ts);
    }

    private void pickTransport() {
        if (fragment.getParentActivity() == null) return;
        final String[] keys = {
                VeyraDnsProfile.TRANSPORT_UDP,
                VeyraDnsProfile.TRANSPORT_TCP,
                VeyraDnsProfile.TRANSPORT_DOT,
                VeyraDnsProfile.TRANSPORT_DOH
        };
        CharSequence[] labels = {"UDP", "TCP (Port 53)", "DoT (TLS 853)", "DoH (HTTPS)"};
        AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity());
        b.setTitle("DNS Transport");
        b.setItems(labels, (d, which) -> {
            profile.transport = keys[which];
            syncResolverFieldTextAndHint(true);
            updateToolsCardVisibility(true);
            onInfoTextChanged.run();
            onValidationChanged.run();
            refreshAdvancedUi();
        });
        fragment.showDialog(b.create());
    }

    private void pickResolverMode() {
        if (fragment.getParentActivity() == null) return;
        CharSequence[] labels = {"Round-Robin", "Fanout"};
        AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity());
        b.setTitle("Resolver Mode");
        b.setItems(labels, (d, which) -> {
            profile.resolverMode = which == 1 ? VeyraDnsProfile.MODE_FANOUT : VeyraDnsProfile.MODE_ROUND_ROBIN;
            refreshAdvancedUi();
        });
        fragment.showDialog(b.create());
    }

    private void pickVaydnsRrType() {
        if (fragment.getParentActivity() == null) return;
        CharSequence[] labels = new CharSequence[VeyraDnsProfile.VAYDNS_RR_TYPES.length];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = VeyraDnsProfile.VAYDNS_RR_TYPES[i].toUpperCase(Locale.US);
        }
        AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity());
        b.setTitle("Record Type");
        b.setItems(labels, (d, which) -> {
            profile.vaydnsRrType = VeyraDnsProfile.VAYDNS_RR_TYPES[which];
            refreshAdvancedUi();
        });
        fragment.showDialog(b.create());
    }

    private void pickCongestionControl() {
        if (fragment.getParentActivity() == null) return;
        CharSequence[] labels = {"BBR", "DCUBIC"};
        AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity());
        b.setTitle("Congestion Control");
        b.setItems(labels, (d, which) -> {
            profile.congestionControl = which == 1 ? VeyraDnsProfile.CC_DCUBIC : VeyraDnsProfile.CC_BBR;
            refreshAdvancedUi();
        });
        fragment.showDialog(b.create());
    }

    private void editPollTiming() {
        if (fragment.getParentActivity() == null) return;
        CharSequence[] items = {
                "Initial Poll Delay (" + profile.initPollMs + " ms)",
                "Maximum Poll Delay (" + profile.maxPollMs + " ms)",
                "Poll Burst Limit (" + profile.pollLimit + ")"
        };
        AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity());
        b.setTitle("Poll Timing");
        b.setItems(items, (d, which) -> {
            if (which == 0) {
                editNumberDialog("Initial Poll Delay (ms)", profile.initPollMs, 10, 5000, v -> {
                    profile.initPollMs = v;
                    refreshAdvancedUi();
                });
            } else if (which == 1) {
                editNumberDialog("Maximum Poll Delay (ms)", profile.maxPollMs, 100, 15000, v -> {
                    profile.maxPollMs = v;
                    refreshAdvancedUi();
                });
            } else {
                editNumberDialog("Poll Burst Limit (1–32)", profile.pollLimit, 1, 32, v -> {
                    profile.pollLimit = v;
                    refreshAdvancedUi();
                });
            }
        });
        fragment.showDialog(b.create());
    }

    private void editVaydnsTimeouts() {
        if (fragment.getParentActivity() == null) return;
        CharSequence[] items = {
                "Keepalive (" + profile.vaydnsKeepaliveMs + " ms)",
                "Idle Timeout (" + profile.vaydnsIdleTimeoutMs + " ms)",
                "UDP Timeout (" + profile.vaydnsUdpTimeoutMs + " ms)"
        };
        AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity());
        b.setTitle("Timeouts");
        b.setItems(items, (d, which) -> {
            if (which == 0) {
                editNumberDialog("Keepalive (ms)", profile.vaydnsKeepaliveMs, 1000, 60000, v -> {
                    profile.vaydnsKeepaliveMs = v;
                    refreshAdvancedUi();
                });
            } else if (which == 1) {
                editNumberDialog("Idle Timeout (ms)", profile.vaydnsIdleTimeoutMs, 5000, 300000, v -> {
                    profile.vaydnsIdleTimeoutMs = v;
                    refreshAdvancedUi();
                });
            } else {
                editNumberDialog("UDP Timeout (ms)", profile.vaydnsUdpTimeoutMs, 1000, 60000, v -> {
                    profile.vaydnsUdpTimeoutMs = v;
                    refreshAdvancedUi();
                });
            }
        });
        fragment.showDialog(b.create());
    }

    private void editTextDialog(String title, String hint, String current, boolean multiline, Consumer<String> onSave) {
        if (fragment.getParentActivity() == null) return;
        EditTextBoldCursor field = new EditTextBoldCursor(fragment.getParentActivity());
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        field.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        field.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        field.setHint(hint);
        int inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        if (multiline) {
            inputType |= InputType.TYPE_TEXT_FLAG_MULTI_LINE;
            field.setMaxLines(6);
        } else {
            field.setSingleLine(true);
        }
        field.setInputType(inputType);
        field.setBackground(null);
        field.setLineColors(Theme.getColor(Theme.key_dialogInputField),
                Theme.getColor(Theme.key_dialogInputFieldActivated),
                Theme.getColor(Theme.key_text_RedBold));
        field.setCursorColor(Theme.getColor(Theme.key_dialogTextBlack));
        field.setCursorSize(AndroidUtilities.dp(20));
        field.setCursorWidth(1.5f);
        field.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(6));
        if (current != null) {
            field.setText(current);
            field.setSelection(current.length());
        }

        FrameLayout box = new FrameLayout(fragment.getParentActivity());
        box.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 4, 24, 8));

        AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity());
        b.setTitle(title);
        b.setView(box);
        b.setPositiveButton(LocaleController.getString(R.string.Save), (d, w) -> {
            String val = field.getText() != null ? field.getText().toString() : "";
            onSave.accept(val);
        });
        b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        fragment.showDialog(b.create());
    }

    private void editNumberDialog(String title, int current, int min, int max, Consumer<Integer> onSave) {
        if (fragment.getParentActivity() == null) return;
        EditTextBoldCursor field = new EditTextBoldCursor(fragment.getParentActivity());
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        field.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        field.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        field.setInputType(InputType.TYPE_CLASS_NUMBER);
        field.setSingleLine(true);
        field.setBackground(null);
        field.setLineColors(Theme.getColor(Theme.key_dialogInputField),
                Theme.getColor(Theme.key_dialogInputFieldActivated),
                Theme.getColor(Theme.key_text_RedBold));
        field.setCursorColor(Theme.getColor(Theme.key_dialogTextBlack));
        field.setCursorSize(AndroidUtilities.dp(20));
        field.setCursorWidth(1.5f);
        field.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(6));
        String s = String.valueOf(current);
        field.setText(s);
        field.setSelection(s.length());

        FrameLayout box = new FrameLayout(fragment.getParentActivity());
        box.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 4, 24, 8));

        AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity());
        b.setTitle(title);
        b.setView(box);
        b.setPositiveButton(LocaleController.getString(R.string.Save), (d, w) -> {
            try {
                int parsed = Integer.parseInt(field.getText() != null ? field.getText().toString().trim() : "");
                onSave.accept(Math.max(min, Math.min(max, parsed)));
            } catch (NumberFormatException ignore) {
                BulletinFactory.of(fragment).createErrorBulletin("Enter a valid number").show();
            }
        });
        b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        fragment.showDialog(b.create());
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

        Utilities.globalQueue.postRunnable(() -> {
            final VeyraDnsProber.AutoTuneResult res = VeyraDnsProber.probeAndAutoTune(candidates, domain, proto, 2500);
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
                if (currentType == ProxySettings.Type.VAYDNS) {
                    profile.vaydnsMaxQnameLen = res.recommendedMaxQnameLen;
                    profile.vaydnsRps = res.recommendedRps;
                }
                syncResolverFieldTextAndHint(false);
                updateToolsCardVisibility(VeyraDnsProxy.isDnsType(currentType));
                if (advancedExpanded) {
                    rebuildAdvancedRows();
                }
                onValidationChanged.run();
                BulletinFactory.of(fragment)
                        .createSimpleBulletin(R.raw.contact_check, "Selected " + top.size() + " resolvers (" + res.bestRttMs + " ms)")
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

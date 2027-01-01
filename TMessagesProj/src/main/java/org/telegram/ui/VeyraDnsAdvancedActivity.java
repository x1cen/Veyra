package org.telegram.ui;

import android.content.Context;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.utils.proxy.ProxySettings;
import org.veyra.client.dnstunnel.VeyraDnsProfile;
import org.veyra.client.dnstunnel.VeyraDnsProxy;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Dedicated Telegram-styled screen for DNS Tunnel Advanced Settings
 * (DNSTT, Slipstream, NoizDNS, and VayDNS), launched from {@link ProxySettingsActivity}.
 */
public class VeyraDnsAdvancedActivity extends VeyraSettingsBaseActivity {

    private final ProxySettings.Type proxyType;
    private final VeyraDnsProfile profile;
    private final Runnable onChanged;

    public VeyraDnsAdvancedActivity(
            ProxySettings.Type proxyType,
            VeyraDnsProfile profile,
            Runnable onChanged
    ) {
        this.proxyType = proxyType != null ? proxyType : ProxySettings.Type.DNSTT;
        this.profile = profile != null ? profile : new VeyraDnsProfile();
        this.onChanged = onChanged;
    }

    @Override
    protected String getScreenTitle() {
        return VeyraDnsProxy.shortTag(proxyType) + " Advanced Settings";
    }

    @Override
    public void onFragmentDestroy() {
        super.onFragmentDestroy();
        if (onChanged != null) {
            onChanged.run();
        }
    }

    private void notifyChanged() {
        reloadRows();
        if (onChanged != null) {
            onChanged.run();
        }
    }

    @Override
    protected List<VeyraSettingsRow> buildRows() {
        List<VeyraSettingsRow> list = new ArrayList<>();
        boolean isSlipstream = proxyType == ProxySettings.Type.SLIPSTREAM;
        boolean isNoiz = proxyType == ProxySettings.Type.NOIZDNS;
        boolean isVay = proxyType == ProxySettings.Type.VAYDNS;

        if (!isSlipstream) {
            // Section 1: Transport & Routing
            list.add(VeyraSettingsRow.header("Transport & Routing"));
            list.add(VeyraSettingsRow.detail(
                    "DNS Transport",
                    () -> VeyraDnsProfile.transportDisplayName(profile.transport),
                    true,
                    this::pickTransport
            ));
            if (VeyraDnsProfile.TRANSPORT_DOT.equals(profile.transport)) {
                list.add(VeyraSettingsRow.detail(
                        "DoT Server Name",
                        () -> TextUtils.isEmpty(profile.dotSni) ? "Auto" : profile.dotSni,
                        true,
                        () -> editTextDialog("DoT Server Name", "dns.google", profile.dotSni, false, v -> {
                            profile.dotSni = v.trim();
                            notifyChanged();
                        })
                ));
            }
            if (VeyraDnsProfile.TRANSPORT_UDP.equals(profile.transport)) {
                list.add(VeyraSettingsRow.detail(
                        "Resolver Mode",
                        () -> VeyraDnsProfile.MODE_FANOUT.equals(profile.resolverMode) ? "Fanout" : "Round-Robin",
                        true,
                        this::pickResolverMode
                ));
                if (!VeyraDnsProfile.MODE_FANOUT.equals(profile.resolverMode)) {
                    list.add(VeyraSettingsRow.detail(
                            "Spread Count",
                            () -> String.valueOf(profile.rrSpreadCount),
                            true,
                            () -> editNumberDialog("Spread Count (1–16)", profile.rrSpreadCount, 1, 16, v -> {
                                profile.rrSpreadCount = v;
                                notifyChanged();
                            })
                    ));
                }
            }
            list.add(VeyraSettingsRow.toggle(
                    "Authoritative Mode",
                    "Send queries directly to the tunnel server IP without recursion",
                    () -> profile.authoritative,
                    v -> {
                        profile.authoritative = v;
                        if (profile.resolvers != null) {
                            for (VeyraDnsProfile.ResolverEntry e : profile.resolvers) {
                                if (e != null) {
                                    e.authoritative = v;
                                }
                            }
                        }
                        notifyChanged();
                    },
                    false
            ));
            list.add(VeyraSettingsRow.info("UDP Round-Robin distributes queries across working resolvers and skips failing ones automatically. Switch to TCP, DoT, or DoH if UDP port 53 is blocked."));

            // Section 2: Packet & Polling
            list.add(VeyraSettingsRow.header("Packet & Polling"));
            list.add(VeyraSettingsRow.detail(
                    "EDNS0 Size",
                    () -> profile.edns0Size + " B",
                    true,
                    () -> editNumberDialog("EDNS0 Size (512–4096 B)", profile.edns0Size, 512, 4096, v -> {
                        profile.edns0Size = v;
                        notifyChanged();
                    })
            ));
            list.add(VeyraSettingsRow.detail(
                    "Max Payload",
                    () -> profile.maxPayload <= 0 ? "Auto" : profile.maxPayload + " B",
                    true,
                    () -> editNumberDialog("Max Payload Bytes (0 = Auto)", profile.maxPayload, 0, 255, v -> {
                        profile.maxPayload = v;
                        notifyChanged();
                    })
            ));
            list.add(VeyraSettingsRow.detail(
                    "Initial Poll Delay",
                    () -> profile.initPollMs + " ms",
                    true,
                    () -> editNumberDialog("Initial Poll Delay (ms)", profile.initPollMs, 10, 5000, v -> {
                        profile.initPollMs = v;
                        notifyChanged();
                    })
            ));
            list.add(VeyraSettingsRow.detail(
                    "Maximum Poll Delay",
                    () -> profile.maxPollMs + " ms",
                    true,
                    () -> editNumberDialog("Maximum Poll Delay (ms)", profile.maxPollMs, 100, 15000, v -> {
                        profile.maxPollMs = v;
                        notifyChanged();
                    })
            ));
            list.add(VeyraSettingsRow.detail(
                    "Poll Burst Limit",
                    () -> String.valueOf(profile.pollLimit),
                    false,
                    () -> editNumberDialog("Poll Burst Limit (1–32)", profile.pollLimit, 1, 32, v -> {
                        profile.pollLimit = v;
                        notifyChanged();
                    })
            ));
            list.add(VeyraSettingsRow.info("Leave Max Payload on Auto unless your resolver truncates long DNS queries. Auto-Tune adjusts this automatically when needed."));
        }

        if (isNoiz) {
            list.add(VeyraSettingsRow.header("Anti-DPI & Stealth"));
            list.add(VeyraSettingsRow.toggle(
                    "Stealth Mode",
                    "Variable DNS label lengths (25–40 chars)",
                    () -> profile.stealthMode,
                    v -> {
                        profile.stealthMode = v;
                        notifyChanged();
                    },
                    true
            ));
            list.add(VeyraSettingsRow.toggle(
                    "Zero-Pad Data Queries",
                    "Skip padding on data queries",
                    () -> profile.noizZeroPad,
                    v -> {
                        profile.noizZeroPad = v;
                        notifyChanged();
                    },
                    true
            ));
            list.add(VeyraSettingsRow.toggle(
                    "Poll Jitter",
                    "Randomize poll timing (±30%)",
                    () -> profile.pollJitter,
                    v -> {
                        profile.pollJitter = v;
                        notifyChanged();
                    },
                    true
            ));
            list.add(VeyraSettingsRow.toggle(
                    "Burst / Slow-Poll",
                    "Fast bursts on traffic, slow when idle",
                    () -> profile.burstMode,
                    v -> {
                        profile.burstMode = v;
                        notifyChanged();
                    },
                    true
            ));
            list.add(VeyraSettingsRow.toggle(
                    "Cover Traffic",
                    "Send occasional decoy DNS queries",
                    () -> profile.coverTraffic,
                    v -> {
                        profile.coverTraffic = v;
                        notifyChanged();
                    },
                    false
            ));
            list.add(VeyraSettingsRow.info("NoizDNS obfuscation options help bypass deep packet inspection on strict networks."));
        }

        if (isVay) {
            list.add(VeyraSettingsRow.header("VayDNS Protocol"));
            list.add(VeyraSettingsRow.toggle(
                    "DNSTT Compatibility",
                    "8-byte ClientID and DNSTT framing",
                    () -> profile.vaydnsCompat,
                    v -> {
                        profile.vaydnsCompat = v;
                        notifyChanged();
                    },
                    true
            ));
            if (!profile.vaydnsCompat) {
                list.add(VeyraSettingsRow.detail(
                        "Client ID Length",
                        () -> profile.vaydnsClientIdLen + " B",
                        true,
                        () -> editNumberDialog("Client ID Length (1–8 bytes)", profile.vaydnsClientIdLen, 1, 8, v -> {
                            profile.vaydnsClientIdLen = v;
                            notifyChanged();
                        })
                ));
            }
            list.add(VeyraSettingsRow.detail(
                    "Record Type",
                    () -> profile.vaydnsRrType != null ? profile.vaydnsRrType.toUpperCase(Locale.US) : "TXT",
                    true,
                    this::pickVaydnsRrType
            ));
            list.add(VeyraSettingsRow.detail(
                    "Max QNAME Length",
                    () -> profile.vaydnsMaxQnameLen <= 0 ? "253" : String.valueOf(profile.vaydnsMaxQnameLen),
                    true,
                    () -> editNumberDialog("Max QNAME Length (63–253)", profile.vaydnsMaxQnameLen, 63, 253, v -> {
                        profile.vaydnsMaxQnameLen = v;
                        notifyChanged();
                    })
            ));
            list.add(VeyraSettingsRow.detail(
                    "Max Labels",
                    () -> profile.vaydnsMaxNumLabels <= 0 ? "Auto" : String.valueOf(profile.vaydnsMaxNumLabels),
                    true,
                    () -> editNumberDialog("Max Subdomain Labels (0 = Auto)", profile.vaydnsMaxNumLabels, 0, 10, v -> {
                        profile.vaydnsMaxNumLabels = v;
                        notifyChanged();
                    })
            ));
            list.add(VeyraSettingsRow.detail(
                    "Rate Limit",
                    () -> profile.vaydnsRps <= 0 ? "Unlimited" : profile.vaydnsRps + " req/s",
                    true,
                    () -> editNumberDialog("Max Requests/Sec (0 = Unlimited)", profile.vaydnsRps, 0, 5000, v -> {
                        profile.vaydnsRps = v;
                        notifyChanged();
                    })
            ));
            list.add(VeyraSettingsRow.detail(
                    "Keepalive Timeout",
                    () -> profile.vaydnsKeepaliveMs + " ms",
                    true,
                    () -> editNumberDialog("Keepalive (ms)", profile.vaydnsKeepaliveMs, 1000, 60000, v -> {
                        profile.vaydnsKeepaliveMs = v;
                        notifyChanged();
                    })
            ));
            list.add(VeyraSettingsRow.detail(
                    "Idle Timeout",
                    () -> profile.vaydnsIdleTimeoutMs + " ms",
                    true,
                    () -> editNumberDialog("Idle Timeout (ms)", profile.vaydnsIdleTimeoutMs, 5000, 300000, v -> {
                        profile.vaydnsIdleTimeoutMs = v;
                        notifyChanged();
                    })
            ));
            list.add(VeyraSettingsRow.detail(
                    "UDP Timeout",
                    () -> profile.vaydnsUdpTimeoutMs + " ms",
                    false,
                    () -> editNumberDialog("UDP Timeout (ms)", profile.vaydnsUdpTimeoutMs, 1000, 60000, v -> {
                        profile.vaydnsUdpTimeoutMs = v;
                        notifyChanged();
                    })
            ));
            list.add(VeyraSettingsRow.info("Tune VayDNS record type, QNAME budget, and query rate limit to match your server and resolver."));
        }

        if (isSlipstream) {
            list.add(VeyraSettingsRow.header("QUIC & Transport"));
            list.add(VeyraSettingsRow.detail(
                    "Congestion Control",
                    () -> VeyraDnsProfile.CC_DCUBIC.equalsIgnoreCase(profile.congestionControl) ? "DCUBIC" : "BBR",
                    true,
                    this::pickCongestionControl
            ));
            list.add(VeyraSettingsRow.toggle(
                    "Authoritative Mode",
                    "Send queries directly to the Slipstream server IP",
                    () -> profile.authoritative,
                    v -> {
                        profile.authoritative = v;
                        if (profile.resolvers != null) {
                            for (VeyraDnsProfile.ResolverEntry e : profile.resolvers) {
                                if (e != null) {
                                    e.authoritative = v;
                                }
                            }
                        }
                        notifyChanged();
                    },
                    true
            ));
            list.add(VeyraSettingsRow.toggle(
                    "GSO Segmentation",
                    "Coalesce outgoing QUIC bursts",
                    () -> profile.gsoEnabled,
                    v -> {
                        profile.gsoEnabled = v;
                        notifyChanged();
                    },
                    true
            ));
            list.add(VeyraSettingsRow.detail(
                    "Pinned Certificate",
                    () -> !TextUtils.isEmpty(profile.pinnedCertPem) ? "Configured" : "None",
                    false,
                    () -> editTextDialog("Pinned Certificate", "PEM or 64-char SHA-256 hex", profile.pinnedCertPem, true, v -> {
                        profile.pinnedCertPem = v.trim();
                        notifyChanged();
                    })
            ));
            list.add(VeyraSettingsRow.info("Slipstream tunnels QUIC over UDP DNS resolvers. Use BBR for lossy links or DCUBIC for steady connections."));

            list.add(VeyraSettingsRow.header("Timers"));
            list.add(VeyraSettingsRow.detail(
                    "Keep-Alive Interval",
                    () -> profile.keepAliveMs + " ms",
                    true,
                    () -> editNumberDialog("Keep-Alive Interval (ms)", profile.keepAliveMs, 0, 60000, v -> {
                        profile.keepAliveMs = v;
                        notifyChanged();
                    })
            ));
            list.add(VeyraSettingsRow.detail(
                    "Idle Poll Interval",
                    () -> profile.idlePollMs + " ms",
                    true,
                    () -> editNumberDialog("Idle Poll Interval (ms)", profile.idlePollMs, 50, 10000, v -> {
                        profile.idlePollMs = v;
                        notifyChanged();
                    })
            ));
            list.add(VeyraSettingsRow.detail(
                    "Idle Timeout",
                    () -> profile.idleTimeoutMs + " ms",
                    false,
                    () -> editNumberDialog("Idle Timeout (ms)", profile.idleTimeoutMs, 5000, 300000, v -> {
                        profile.idleTimeoutMs = v;
                        notifyChanged();
                    })
            ));
            list.add(VeyraSettingsRow.shadow());
        }

        // Reset section
        list.add(VeyraSettingsRow.button(
                "Reset to Optimal Defaults",
                false,
                false,
                () -> {
                    profile.resetAdvancedToOptimalDefaults();
                    notifyChanged();
                    BulletinFactory.of(this)
                            .createSimpleBulletin(R.raw.contact_check, "Advanced settings reset")
                            .show();
                }
        ));
        list.add(VeyraSettingsRow.shadow());

        return list;
    }

    private void pickTransport() {
        final String[] keys = {
                VeyraDnsProfile.TRANSPORT_UDP,
                VeyraDnsProfile.TRANSPORT_TCP,
                VeyraDnsProfile.TRANSPORT_DOT,
                VeyraDnsProfile.TRANSPORT_DOH
        };
        CharSequence[] labels = {"UDP", "TCP (Port 53)", "DoT (TLS 853)", "DoH (HTTPS)"};
        int selected = 0;
        for (int i = 0; i < keys.length; i++) {
            if (keys[i].equalsIgnoreCase(profile.transport)) {
                selected = i;
                break;
            }
        }
        showSingleChoiceDialog("DNS Transport", labels, selected, which -> {
            profile.transport = keys[which];
            notifyChanged();
        });
    }

    private void pickResolverMode() {
        CharSequence[] labels = {"Round-Robin", "Fanout"};
        int selected = VeyraDnsProfile.MODE_FANOUT.equals(profile.resolverMode) ? 1 : 0;
        showSingleChoiceDialog("Resolver Mode", labels, selected, which -> {
            profile.resolverMode = which == 1 ? VeyraDnsProfile.MODE_FANOUT : VeyraDnsProfile.MODE_ROUND_ROBIN;
            notifyChanged();
        });
    }

    private void pickVaydnsRrType() {
        CharSequence[] labels = new CharSequence[VeyraDnsProfile.VAYDNS_RR_TYPES.length];
        int selected = 0;
        for (int i = 0; i < labels.length; i++) {
            labels[i] = VeyraDnsProfile.VAYDNS_RR_TYPES[i].toUpperCase(Locale.US);
            if (VeyraDnsProfile.VAYDNS_RR_TYPES[i].equalsIgnoreCase(profile.vaydnsRrType)) {
                selected = i;
            }
        }
        showSingleChoiceDialog("Record Type", labels, selected, which -> {
            profile.vaydnsRrType = VeyraDnsProfile.VAYDNS_RR_TYPES[which];
            notifyChanged();
        });
    }

    private void pickCongestionControl() {
        CharSequence[] labels = {"BBR", "DCUBIC"};
        int selected = VeyraDnsProfile.CC_DCUBIC.equalsIgnoreCase(profile.congestionControl) ? 1 : 0;
        showSingleChoiceDialog("Congestion Control", labels, selected, which -> {
            profile.congestionControl = which == 1 ? VeyraDnsProfile.CC_DCUBIC : VeyraDnsProfile.CC_BBR;
            notifyChanged();
        });
    }

    private void editTextDialog(String title, String hint, String current, boolean multiline, Consumer<String> onSave) {
        Context context = getParentActivity();
        if (context == null) return;
        EditTextBoldCursor field = new EditTextBoldCursor(context);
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

        FrameLayout box = new FrameLayout(context);
        box.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 4, 24, 8));

        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle(title);
        b.setView(box);
        b.setPositiveButton(LocaleController.getString(R.string.Save), (d, w) -> {
            String val = field.getText() != null ? field.getText().toString() : "";
            onSave.accept(val);
        });
        b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(b.create());
    }

    private void editNumberDialog(String title, int current, int min, int max, Consumer<Integer> onSave) {
        Context context = getParentActivity();
        if (context == null) return;
        EditTextBoldCursor field = new EditTextBoldCursor(context);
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

        FrameLayout box = new FrameLayout(context);
        box.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 4, 24, 8));

        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle(title);
        b.setView(box);
        b.setPositiveButton(LocaleController.getString(R.string.Save), (d, w) -> {
            try {
                int parsed = Integer.parseInt(field.getText() != null ? field.getText().toString().trim() : "");
                onSave.accept(Math.max(min, Math.min(max, parsed)));
            } catch (NumberFormatException ignore) {
                BulletinFactory.of(this).createErrorBulletin("Enter a valid number").show();
            }
        });
        b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(b.create());
    }
}

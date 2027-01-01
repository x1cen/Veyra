package org.telegram.ui;

import android.content.Context;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.veyra.client.dnstunnel.VeyraDnsBridge;
import org.veyra.client.dnstunnel.VeyraDnsProber;
import org.veyra.client.dnstunnel.VeyraDnsProfile;
import org.veyra.client.dnstunnel.VeyraDnsTunnelManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

// Veyra: profile editor for native DNS Tunnel profiles (DNSTT, NoizDNS, VayDNS, Slipstream).
// Splits fields into Basic Settings and a collapsible protocol-aware Advanced Settings section.
public class VeyraDnsProfileEditActivity extends VeyraSettingsBaseActivity {

    private static final int MENU_SAVE = 1;

    private final boolean isEditing;
    private VeyraDnsProfile profile;
    private boolean showAdvanced;

    public VeyraDnsProfileEditActivity(String profileId) {
        VeyraDnsProfile existing = profileId != null
                ? VeyraDnsTunnelManager.getInstance().getProfileById(profileId)
                : null;
        if (existing != null) {
            this.isEditing = true;
            this.profile = existing.copy();
        } else {
            this.isEditing = false;
            this.profile = new VeyraDnsProfile();
        }
    }

    @Override
    protected String getScreenTitle() {
        return isEditing ? "Edit DNS Tunnel" : "New DNS Tunnel";
    }

    @Override
    public View createView(Context context) {
        View view = super.createView(context);
        ActionBarMenu menu = actionBar.createMenu();
        menu.addItemWithWidth(MENU_SAVE, R.drawable.ic_ab_done, AndroidUtilities.dp(56));
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_SAVE) {
                    saveAndClose();
                }
            }
        });
        return view;
    }

    @Override
    protected List<VeyraSettingsRow> buildRows() {
        List<VeyraSettingsRow> r = new ArrayList<>();
        final String proto = VeyraDnsProfile.normalizeProtocol(profile.protocol);
        final boolean isSlipstream = VeyraDnsProfile.PROTOCOL_SLIPSTREAM.equals(proto);
        final boolean isNoiz = VeyraDnsProfile.PROTOCOL_NOIZDNS.equals(proto);
        final boolean isVay = VeyraDnsProfile.PROTOCOL_VAYDNS.equals(proto);
        final boolean isDoh = !isSlipstream && VeyraDnsProfile.TRANSPORT_DOH.equals(profile.transport);

        // --- Basic Settings ---
        r.add(VeyraSettingsRow.header("Basic Settings"));
        r.add(VeyraSettingsRow.detail(
                "Protocol",
                () -> VeyraDnsProfile.protocolDisplayName(proto),
                true,
                this::pickProtocol
        ));
        r.add(VeyraSettingsRow.detail(
                "Profile Name",
                () -> nonEmptyOr(profile.name, "Auto (domain)"),
                true,
                () -> editText("Profile Name", "e.g. Fast DNSTT", profile.name, false, false, v -> {
                    profile.name = v.trim();
                    reloadRows();
                })
        ));
        r.add(VeyraSettingsRow.detail(
                "Tunnel Domain",
                () -> nonEmptyOr(profile.domain, "Required (e.g. t.example.com)"),
                true,
                () -> editText("Tunnel Domain", "t.example.com", profile.domain, false, false, v -> {
                    profile.domain = v.trim();
                    reloadRows();
                })
        ));

        if (!isSlipstream) {
            r.add(VeyraSettingsRow.detail(
                    "Server Public Key (Hex)",
                    () -> {
                        String pk = profile.pubkeyHex != null ? profile.pubkeyHex.trim() : "";
                        if (pk.isEmpty()) return "Required (64 hex chars)";
                        return pk.length() > 20 ? pk.substring(0, 12) + "..." + pk.substring(pk.length() - 8) : pk;
                    },
                    true,
                    () -> editText("Server Public Key (64 hex chars)", "0123abcd...", profile.pubkeyHex, false, false, v -> {
                        profile.pubkeyHex = v.trim().replaceAll("\\s+", "");
                        reloadRows();
                    })
            ));
        }

        if (isDoh) {
            r.add(VeyraSettingsRow.detail(
                    "DoH Endpoint URL",
                    () -> nonEmptyOr(profile.dohUrl, "https://dns.google/dns-query"),
                    true,
                    () -> editText("DoH Endpoint URL", "https://dns.google/dns-query", profile.dohUrl, false, false, v -> {
                        profile.dohUrl = v.trim();
                        reloadRows();
                    })
            ));
        } else {
            r.add(VeyraSettingsRow.detail(
                    "DNS Resolvers",
                    () -> profile.getResolversSummary(),
                    true,
                    () -> editText("DNS Resolvers (comma-separated)", "8.8.8.8:53, 1.1.1.1:53", profile.getResolversEditableText(), false, false, v -> {
                        profile.setResolversFromText(v);
                        reloadRows();
                    })
            ));
        }

        r.add(VeyraSettingsRow.detail(
                "SOCKS5 Username (Optional)",
                () -> nonEmptyOr(profile.socksUsername, "None"),
                true,
                () -> editText("SOCKS5 Username", "Optional", profile.socksUsername, false, false, v -> {
                    profile.socksUsername = v.trim();
                    reloadRows();
                })
        ));
        r.add(VeyraSettingsRow.detail(
                "SOCKS5 Password (Optional)",
                () -> (profile.socksPassword != null && !profile.socksPassword.isEmpty()) ? "••••••••" : "None",
                true,
                () -> editText("SOCKS5 Password", "Optional", profile.socksPassword, false, true, v -> {
                    profile.socksPassword = v;
                    reloadRows();
                })
        ));
        r.add(VeyraSettingsRow.toggle(
                "Use for Calls",
                "Route Telegram voice and video calls through this tunnel",
                () -> profile.useForCalls,
                v -> {
                    profile.useForCalls = v;
                    reloadRows();
                },
                true
        ));
        r.add(VeyraSettingsRow.toggle(
                "Use for In-App Browser",
                "Route Telegram's in-app browser through this tunnel",
                () -> profile.useForBrowser,
                v -> {
                    profile.useForBrowser = v;
                    reloadRows();
                },
                true
        ));
        r.add(VeyraSettingsRow.button(
                "Auto-Tune Resolvers",
                false,
                false,
                this::runAutoTune
        ));
        r.add(VeyraSettingsRow.info("SOCKS5 authentication is handled directly by Telegram's built-in client. Leave username and password empty if your server does not require auth."));

        // --- Collapsible Advanced Settings ---
        r.add(VeyraSettingsRow.header("Advanced Settings"));
        r.add(VeyraSettingsRow.button(
                showAdvanced ? "Hide Advanced Settings" : "Show Advanced Settings",
                false,
                showAdvanced,
                () -> {
                    showAdvanced = !showAdvanced;
                    reloadRows();
                }
        ));

        if (showAdvanced) {
            if (!isSlipstream) {
                r.add(VeyraSettingsRow.detail(
                        "DNS Transport",
                        () -> VeyraDnsProfile.transportDisplayName(profile.transport),
                        true,
                        this::pickTransport
                ));
                if (VeyraDnsProfile.TRANSPORT_DOT.equals(profile.transport)) {
                    r.add(VeyraSettingsRow.detail(
                            "DoT Server Name (SNI)",
                            () -> nonEmptyOr(profile.dotSni, "Auto (resolver host)"),
                            true,
                            () -> editText("DoT Server Name (SNI)", "dns.google", profile.dotSni, false, false, v -> {
                                profile.dotSni = v.trim();
                                reloadRows();
                            })
                    ));
                }
                if (VeyraDnsProfile.TRANSPORT_UDP.equals(profile.transport)) {
                    r.add(VeyraSettingsRow.detail(
                            "Multi-Resolver Mode",
                            () -> VeyraDnsProfile.MODE_FANOUT.equals(profile.resolverMode)
                                    ? "Fanout (duplicate queries)"
                                    : "Round-Robin (spread " + profile.rrSpreadCount + ")",
                            true,
                            this::pickResolverMode
                    ));
                    if (!VeyraDnsProfile.MODE_FANOUT.equals(profile.resolverMode)) {
                        r.add(VeyraSettingsRow.detail(
                                "Round-Robin Spread Count",
                                () -> String.valueOf(profile.rrSpreadCount),
                                true,
                                () -> editNumber("Round-Robin Spread Count", profile.rrSpreadCount, 1, 16, v -> {
                                    profile.rrSpreadCount = v;
                                    reloadRows();
                                })
                        ));
                    }
                }
                r.add(VeyraSettingsRow.toggle(
                        "Authoritative Mode",
                        "Disable Recursion Desired (use only with direct server IP)",
                        () -> profile.authoritative,
                        v -> {
                            profile.authoritative = v;
                            reloadRows();
                        },
                        true
                ));
                r.add(VeyraSettingsRow.detail(
                        "EDNS0 UDP Size",
                        () -> profile.edns0Size + " B",
                        true,
                        () -> editNumber("EDNS0 UDP Size (512–4096)", profile.edns0Size, 512, 4096, v -> {
                            profile.edns0Size = v;
                            reloadRows();
                        })
                ));
                r.add(VeyraSettingsRow.detail(
                        "Max Payload / MTU (0 = Auto)",
                        () -> profile.maxPayload <= 0 ? "Auto" : profile.maxPayload + " B",
                        true,
                        () -> editNumber("Max Payload Bytes (0 = Auto)", profile.maxPayload, 0, 255, v -> {
                            profile.maxPayload = v;
                            reloadRows();
                        })
                ));
                r.add(VeyraSettingsRow.detail(
                        "Init Poll Delay",
                        () -> profile.initPollMs + " ms",
                        true,
                        () -> editNumber("Initial Poll Delay (ms)", profile.initPollMs, 10, 5000, v -> {
                            profile.initPollMs = v;
                            reloadRows();
                        })
                ));
                r.add(VeyraSettingsRow.detail(
                        "Max Poll Delay",
                        () -> profile.maxPollMs + " ms",
                        true,
                        () -> editNumber("Maximum Poll Delay (ms)", profile.maxPollMs, 100, 15000, v -> {
                            profile.maxPollMs = v;
                            reloadRows();
                        })
                ));
                r.add(VeyraSettingsRow.detail(
                        "Poll Burst Limit",
                        () -> String.valueOf(profile.pollLimit),
                        true,
                        () -> editNumber("Poll Burst Limit", profile.pollLimit, 1, 32, v -> {
                            profile.pollLimit = v;
                            reloadRows();
                        })
                ));
            }

            if (isNoiz) {
                r.add(VeyraSettingsRow.toggle(
                        "Stealth Mode",
                        "Variable DNS label lengths (25–40 chars) to evade 63-char DPI",
                        () -> profile.stealthMode,
                        v -> {
                            profile.stealthMode = v;
                            reloadRows();
                        },
                        true
                ));
                r.add(VeyraSettingsRow.toggle(
                        "Zero-Pad Data Queries",
                        "Skip padding on data queries for higher throughput",
                        () -> profile.noizZeroPad,
                        v -> {
                            profile.noizZeroPad = v;
                            reloadRows();
                        },
                        true
                ));
                r.add(VeyraSettingsRow.toggle(
                        "Poll Jitter (±30%)",
                        "Randomize poll timing to avoid periodic patterns",
                        () -> profile.pollJitter,
                        v -> {
                            profile.pollJitter = v;
                            reloadRows();
                        },
                        true
                ));
                r.add(VeyraSettingsRow.toggle(
                        "Burst / Slow-Poll",
                        "Send quick bursts on traffic and slow down when idle",
                        () -> profile.burstMode,
                        v -> {
                            profile.burstMode = v;
                            reloadRows();
                        },
                        true
                ));
                r.add(VeyraSettingsRow.toggle(
                        "Cover Traffic",
                        "Emit occasional decoy DNS queries (uses extra battery)",
                        () -> profile.coverTraffic,
                        v -> {
                            profile.coverTraffic = v;
                            reloadRows();
                        },
                        true
                ));
            }

            if (isVay) {
                r.add(VeyraSettingsRow.toggle(
                        "DNSTT Compatibility Mode",
                        "Use 8-byte ClientID and DNSTT framing instead of compact 2-byte header",
                        () -> profile.vaydnsCompat,
                        v -> {
                            profile.vaydnsCompat = v;
                            reloadRows();
                        },
                        true
                ));
                if (!profile.vaydnsCompat) {
                    r.add(VeyraSettingsRow.detail(
                            "Client ID Length",
                            () -> profile.vaydnsClientIdLen + " bytes",
                            true,
                            () -> editNumber("Client ID Length (1–8 bytes)", profile.vaydnsClientIdLen, 1, 8, v -> {
                                profile.vaydnsClientIdLen = v;
                                reloadRows();
                            })
                    ));
                }
                r.add(VeyraSettingsRow.detail(
                        "Record Type (RR)",
                        () -> profile.vaydnsRrType != null ? profile.vaydnsRrType.toUpperCase(Locale.US) : "TXT",
                        true,
                        this::pickVaydnsRrType
                ));
                r.add(VeyraSettingsRow.detail(
                        "Max QNAME Length",
                        () -> profile.vaydnsMaxQnameLen <= 0 ? "253 (Max)" : String.valueOf(profile.vaydnsMaxQnameLen),
                        true,
                        () -> editNumber("Max QNAME Length (63–253)", profile.vaydnsMaxQnameLen, 63, 253, v -> {
                            profile.vaydnsMaxQnameLen = v;
                            reloadRows();
                        })
                ));
                r.add(VeyraSettingsRow.detail(
                        "Max Labels (0 = Auto)",
                        () -> profile.vaydnsMaxNumLabels <= 0 ? "Auto" : String.valueOf(profile.vaydnsMaxNumLabels),
                        true,
                        () -> editNumber("Max Subdomain Labels (0 = Auto)", profile.vaydnsMaxNumLabels, 0, 10, v -> {
                            profile.vaydnsMaxNumLabels = v;
                            reloadRows();
                        })
                ));
                r.add(VeyraSettingsRow.detail(
                        "RPS Rate Limit (0 = Unlimited)",
                        () -> profile.vaydnsRps <= 0 ? "Unlimited" : profile.vaydnsRps + " req/s",
                        true,
                        () -> editNumber("Max Requests/Sec (0 = Unlimited)", profile.vaydnsRps, 0, 5000, v -> {
                            profile.vaydnsRps = v;
                            reloadRows();
                        })
                ));
                r.add(VeyraSettingsRow.detail(
                        "Keepalive / Idle / UDP Timeout",
                        () -> (profile.vaydnsKeepaliveMs / 1000) + "s / "
                                + (profile.vaydnsIdleTimeoutMs / 1000) + "s / "
                                + (profile.vaydnsUdpTimeoutMs / 1000) + "s",
                        true,
                        this::editVaydnsTimeouts
                ));
            }

            if (isSlipstream) {
                r.add(VeyraSettingsRow.detail(
                        "Congestion Control",
                        () -> VeyraDnsProfile.CC_DCUBIC.equalsIgnoreCase(profile.congestionControl) ? "DCUBIC" : "BBR",
                        true,
                        this::pickCongestionControl
                ));
                r.add(VeyraSettingsRow.toggle(
                        "Authoritative Mode",
                        "Enable when pointing directly at the Slipstream server IP",
                        () -> profile.authoritative,
                        v -> {
                            profile.authoritative = v;
                            reloadRows();
                        },
                        true
                ));
                r.add(VeyraSettingsRow.detail(
                        "Keep-Alive Interval",
                        () -> profile.keepAliveMs + " ms",
                        true,
                        () -> editNumber("Keep-Alive Interval (ms)", profile.keepAliveMs, 0, 60000, v -> {
                            profile.keepAliveMs = v;
                            reloadRows();
                        })
                ));
                r.add(VeyraSettingsRow.detail(
                        "Idle Poll Interval",
                        () -> profile.idlePollMs + " ms",
                        true,
                        () -> editNumber("Idle Poll Interval (ms)", profile.idlePollMs, 50, 10000, v -> {
                            profile.idlePollMs = v;
                            reloadRows();
                        })
                ));
                r.add(VeyraSettingsRow.detail(
                        "Idle Timeout",
                        () -> profile.idleTimeoutMs + " ms",
                        true,
                        () -> editNumber("Idle Timeout (ms)", profile.idleTimeoutMs, 5000, 300000, v -> {
                            profile.idleTimeoutMs = v;
                            reloadRows();
                        })
                ));
                r.add(VeyraSettingsRow.toggle(
                        "GSO Segmentation",
                        "Coalesce outgoing QUIC bursts (keep Off if unstable on device kernel)",
                        () -> profile.gsoEnabled,
                        v -> {
                            profile.gsoEnabled = v;
                            reloadRows();
                        },
                        true
                ));
                r.add(VeyraSettingsRow.detail(
                        "Pinned Certificate (Optional)",
                        () -> (profile.pinnedCertPem != null && !profile.pinnedCertPem.trim().isEmpty())
                                ? "Configured (" + profile.pinnedCertPem.trim().length() + " chars)"
                                : "None (accept server self-signed cert)",
                        true,
                        () -> editText("Pinned Cert (PEM or SHA-256 hex)", "-----BEGIN CERTIFICATE----- or 64-hex SHA-256", profile.pinnedCertPem, true, false, v -> {
                            profile.pinnedCertPem = v.trim();
                            reloadRows();
                        })
                ));
            }

            r.add(VeyraSettingsRow.button(
                    "Reset Advanced to Optimal Defaults",
                    false,
                    false,
                    () -> {
                        profile.resetAdvancedToOptimalDefaults();
                        reloadRows();
                        BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Advanced settings reset").show();
                    }
            ));
        }

        r.add(VeyraSettingsRow.shadow());
        r.add(VeyraSettingsRow.button("Save Profile", false, isEditing, this::saveAndClose));
        if (isEditing) {
            r.add(VeyraSettingsRow.button("Delete Profile", true, false, this::confirmDelete));
        }

        return r;
    }

    private void pickProtocol() {
        Context context = getParentActivity();
        if (context == null) return;
        final String[] keys = {
                VeyraDnsProfile.PROTOCOL_DNSTT,
                VeyraDnsProfile.PROTOCOL_NOIZDNS,
                VeyraDnsProfile.PROTOCOL_VAYDNS,
                VeyraDnsProfile.PROTOCOL_SLIPSTREAM
        };
        CharSequence[] labels = {
                "DNSTT (KCP + Noise + smux)",
                "NoizDNS (Anti-DPI Stealth + Jitter)",
                "VayDNS (Compact 2B Header + Multi-RR)",
                "Slipstream (QUIC over DNS / picoquic)"
        };
        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle("Protocol");
        b.setItems(labels, (d, which) -> {
            profile.protocol = keys[which];
            if (VeyraDnsProfile.PROTOCOL_SLIPSTREAM.equals(profile.protocol)) {
                profile.transport = VeyraDnsProfile.TRANSPORT_UDP;
            }
            reloadRows();
        });
        showDialog(b.create());
    }

    private void pickTransport() {
        Context context = getParentActivity();
        if (context == null) return;
        final String[] keys = {
                VeyraDnsProfile.TRANSPORT_UDP,
                VeyraDnsProfile.TRANSPORT_TCP,
                VeyraDnsProfile.TRANSPORT_DOT,
                VeyraDnsProfile.TRANSPORT_DOH
        };
        CharSequence[] labels = {"UDP (Fastest)", "TCP (Port 53)", "DoT (TLS 853)", "DoH (HTTPS RFC 8484)"};
        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle("DNS Transport");
        b.setItems(labels, (d, which) -> {
            profile.transport = keys[which];
            reloadRows();
        });
        showDialog(b.create());
    }

    private void pickResolverMode() {
        Context context = getParentActivity();
        if (context == null) return;
        CharSequence[] labels = {"Round-Robin (Balanced)", "Fanout (Send to all resolvers)"};
        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle("Multi-Resolver Mode");
        b.setItems(labels, (d, which) -> {
            profile.resolverMode = which == 1 ? VeyraDnsProfile.MODE_FANOUT : VeyraDnsProfile.MODE_ROUND_ROBIN;
            reloadRows();
        });
        showDialog(b.create());
    }

    private void pickVaydnsRrType() {
        Context context = getParentActivity();
        if (context == null) return;
        CharSequence[] labels = new CharSequence[VeyraDnsProfile.VAYDNS_RR_TYPES.length];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = VeyraDnsProfile.VAYDNS_RR_TYPES[i].toUpperCase(Locale.US);
        }
        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle("DNS Record Type (RR)");
        b.setItems(labels, (d, which) -> {
            profile.vaydnsRrType = VeyraDnsProfile.VAYDNS_RR_TYPES[which];
            reloadRows();
        });
        showDialog(b.create());
    }

    private void pickCongestionControl() {
        Context context = getParentActivity();
        if (context == null) return;
        CharSequence[] labels = {"BBR (Recommended)", "DCUBIC"};
        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle("Congestion Control");
        b.setItems(labels, (d, which) -> {
            profile.congestionControl = which == 1 ? VeyraDnsProfile.CC_DCUBIC : VeyraDnsProfile.CC_BBR;
            reloadRows();
        });
        showDialog(b.create());
    }

    private void editVaydnsTimeouts() {
        Context context = getParentActivity();
        if (context == null) return;
        CharSequence[] items = {
                "Keepalive (" + profile.vaydnsKeepaliveMs + " ms)",
                "Idle Timeout (" + profile.vaydnsIdleTimeoutMs + " ms)",
                "UDP Timeout (" + profile.vaydnsUdpTimeoutMs + " ms)"
        };
        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle("VayDNS Timeouts");
        b.setItems(items, (d, which) -> {
            if (which == 0) {
                editNumber("Keepalive (ms)", profile.vaydnsKeepaliveMs, 1000, 60000, v -> {
                    profile.vaydnsKeepaliveMs = v;
                    reloadRows();
                });
            } else if (which == 1) {
                editNumber("Idle Timeout (ms)", profile.vaydnsIdleTimeoutMs, 5000, 300000, v -> {
                    profile.vaydnsIdleTimeoutMs = v;
                    reloadRows();
                });
            } else {
                editNumber("UDP Timeout (ms)", profile.vaydnsUdpTimeoutMs, 1000, 60000, v -> {
                    profile.vaydnsUdpTimeoutMs = v;
                    reloadRows();
                });
            }
        });
        showDialog(b.create());
    }

    private void editText(String title, String hint, String current, boolean multiline, boolean password, Consumer<String> onSave) {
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
            if (password) {
                inputType |= InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
            }
        }
        field.setInputType(inputType);
        field.setBackground(null);
        field.setLineColors(Theme.getColor(Theme.key_dialogInputField), Theme.getColor(Theme.key_dialogInputFieldActivated), Theme.getColor(Theme.key_text_RedBold));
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
        b.setPositiveButton("Save", (d, w) -> {
            String val = field.getText() != null ? field.getText().toString() : "";
            onSave.accept(val);
        });
        b.setNegativeButton("Cancel", null);
        showDialog(b.create());
    }

    private void editNumber(String title, int current, int min, int max, Consumer<Integer> onSave) {
        Context context = getParentActivity();
        if (context == null) return;
        EditTextBoldCursor field = new EditTextBoldCursor(context);
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        field.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        field.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        field.setInputType(InputType.TYPE_CLASS_NUMBER);
        field.setSingleLine(true);
        field.setBackground(null);
        field.setLineColors(Theme.getColor(Theme.key_dialogInputField), Theme.getColor(Theme.key_dialogInputFieldActivated), Theme.getColor(Theme.key_text_RedBold));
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
        b.setPositiveButton("Save", (d, w) -> {
            try {
                int parsed = Integer.parseInt(field.getText() != null ? field.getText().toString().trim() : "");
                onSave.accept(Math.max(min, Math.min(max, parsed)));
            } catch (NumberFormatException ignore) {
                BulletinFactory.of(this).createErrorBulletin("Enter a valid number").show();
            }
        });
        b.setNegativeButton("Cancel", null);
        showDialog(b.create());
    }

    private void runAutoTune() {
        Context context = getParentActivity();
        if (context == null) return;
        final AlertDialog progress = new AlertDialog(context, AlertDialog.ALERT_TYPE_SPINNER);
        progress.setCanCancel(true);
        showDialog(progress);

        final List<String> candidates = new ArrayList<>();
        if (profile.resolvers != null) {
            for (VeyraDnsProfile.ResolverEntry e : profile.resolvers) {
                if (e != null && e.address != null && !e.address.trim().isEmpty()) {
                    candidates.add(e.address.trim());
                }
            }
        }
        candidates.addAll(VeyraDnsProber.DEFAULT_CANDIDATES);

        final String domain = profile.domain != null && !profile.domain.trim().isEmpty()
                ? profile.domain.trim()
                : "example.com";
        final String proto = profile.protocol;

        Utilities.globalQueue.postRunnable(() -> {
            final VeyraDnsProber.AutoTuneResult res = VeyraDnsProber.probeAndAutoTune(candidates, domain, proto, 2500);
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    progress.dismiss();
                } catch (Throwable ignore) {
                }
                if (getParentActivity() == null) return;
                if (res.workingResolvers.isEmpty()) {
                    BulletinFactory.of(this).createErrorBulletin("No reachable UDP resolvers found").show();
                    return;
                }
                List<VeyraDnsProfile.ResolverEntry> top = new ArrayList<>();
                int take = Math.min(3, res.workingResolvers.size());
                for (int i = 0; i < take; i++) {
                    VeyraDnsBridge.ProbeResult r = res.workingResolvers.get(i);
                    top.add(new VeyraDnsProfile.ResolverEntry(r.resolver, profile.authoritative));
                }
                profile.resolvers = top;
                profile.lastPingMs = res.bestRttMs;
                if (VeyraDnsProfile.PROTOCOL_VAYDNS.equals(profile.protocol)) {
                    profile.vaydnsMaxQnameLen = res.recommendedMaxQnameLen;
                    profile.vaydnsRps = res.recommendedRps;
                }
                reloadRows();
                BulletinFactory.of(this)
                        .createSimpleBulletin(R.raw.contact_check, "Selected " + top.size() + " resolvers (best " + res.bestRttMs + " ms)")
                        .show();
            });
        });
    }

    private void saveAndClose() {
        String err = profile.validate();
        if (err != null) {
            BulletinFactory.of(this).createErrorBulletin(err).show();
            return;
        }
        VeyraDnsTunnelManager.getInstance().saveProfile(profile);
        finishFragment();
    }

    private void confirmDelete() {
        Context context = getParentActivity();
        if (context == null) return;
        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle("Delete Profile");
        b.setMessage("Remove \"" + profile.getDisplayName() + "\"?");
        b.setPositiveButton("Delete", (d, w) -> {
            VeyraDnsTunnelManager.getInstance().deleteProfile(profile.id);
            finishFragment();
        });
        b.setNegativeButton("Cancel", null);
        showDialog(b.create());
    }

    private static String nonEmptyOr(String val, String placeholder) {
        return (val != null && !val.trim().isEmpty()) ? val.trim() : placeholder;
    }
}

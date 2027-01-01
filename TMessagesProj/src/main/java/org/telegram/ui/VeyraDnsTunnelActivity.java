package org.telegram.ui;

import android.content.ClipboardManager;
import android.content.Context;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.veyra.client.dnstunnel.VeyraDnsBridge;
import org.veyra.client.dnstunnel.VeyraDnsProber;
import org.veyra.client.dnstunnel.VeyraDnsProfile;
import org.veyra.client.dnstunnel.VeyraDnsTunnelManager;
import org.veyra.client.dnstunnel.VeyraSlipnetImporter;

import java.util.ArrayList;
import java.util.List;

// Veyra: main DNS Tunnel management screen (quick toggle, live metrics card,
// profile list with ping/select/edit/delete/share, slipnet:// import, and Auto-Tune prober).
public class VeyraDnsTunnelActivity extends VeyraSettingsBaseActivity implements VeyraDnsTunnelManager.Listener {

    private static final long STATS_REFRESH_MS = 1000L;

    private boolean resumed;
    private VeyraDnsBridge.Stats cachedStats = new VeyraDnsBridge.Stats();

    private final Runnable statsTicker = new Runnable() {
        @Override
        public void run() {
            if (!resumed) {
                return;
            }
            VeyraDnsTunnelManager mgr = VeyraDnsTunnelManager.getInstance();
            cachedStats = mgr.getLiveStats();
            reloadRows();
            if (mgr.isEnabled() || cachedStats.isActiveState()) {
                AndroidUtilities.runOnUIThread(this, STATS_REFRESH_MS);
            }
        }
    };

    @Override
    protected String getScreenTitle() {
        return "DNS Tunnel";
    }

    @Override
    public boolean onFragmentCreate() {
        super.onFragmentCreate();
        VeyraDnsTunnelManager.getInstance().addListener(this);
        cachedStats = VeyraDnsTunnelManager.getInstance().getLiveStats();
        return true;
    }

    @Override
    public void onFragmentDestroy() {
        resumed = false;
        AndroidUtilities.cancelRunOnUIThread(statsTicker);
        VeyraDnsTunnelManager.getInstance().removeListener(this);
        super.onFragmentDestroy();
    }

    @Override
    public void onResume() {
        resumed = true;
        cachedStats = VeyraDnsTunnelManager.getInstance().getLiveStats();
        super.onResume();
        scheduleStatsTickerIfNeeded();
    }

    @Override
    public void onPause() {
        resumed = false;
        AndroidUtilities.cancelRunOnUIThread(statsTicker);
        super.onPause();
    }

    @Override
    public void onDnsTunnelStateChanged() {
        if (getParentActivity() == null) {
            return;
        }
        cachedStats = VeyraDnsTunnelManager.getInstance().getLiveStats();
        reloadRows();
        scheduleStatsTickerIfNeeded();
    }

    private void scheduleStatsTickerIfNeeded() {
        AndroidUtilities.cancelRunOnUIThread(statsTicker);
        if (!resumed) {
            return;
        }
        if (VeyraDnsTunnelManager.getInstance().isEnabled() || cachedStats.isActiveState()) {
            AndroidUtilities.runOnUIThread(statsTicker, STATS_REFRESH_MS);
        }
    }

    @Override
    protected List<VeyraSettingsRow> buildRows() {
        List<VeyraSettingsRow> r = new ArrayList<>();
        VeyraDnsTunnelManager mgr = VeyraDnsTunnelManager.getInstance();
        VeyraDnsProfile active = mgr.getActiveProfile();
        List<VeyraDnsProfile> profiles = mgr.getProfiles();
        VeyraDnsBridge.Stats st = cachedStats != null ? cachedStats : new VeyraDnsBridge.Stats();

        r.add(VeyraSettingsRow.header("Connection"));
        String toggleSub = active != null
                ? VeyraDnsProfile.protocolDisplayName(active.protocol) + " · " + active.getDisplayName()
                : "Add or import a profile to connect";
        r.add(VeyraSettingsRow.toggle(
                "Use DNS Tunnel",
                toggleSub,
                mgr::isEnabled,
                val -> {
                    if (val) {
                        if (mgr.getActiveProfile() == null) {
                            presentFragment(new VeyraDnsProfileEditActivity(null));
                        } else {
                            mgr.connect(null);
                            scheduleStatsTickerIfNeeded();
                        }
                    } else {
                        mgr.disconnect();
                    }
                    reloadRows();
                },
                true
        ));

        if (mgr.isEnabled() || st.isActiveState() || (st.lastError != null && !st.lastError.isEmpty())) {
            r.add(VeyraSettingsRow.detail(
                    "Status",
                    () -> formatStatusLine(mgr, active, st),
                    true,
                    null
            ));
            if (mgr.isEnabled() || st.isActiveState()) {
                r.add(VeyraSettingsRow.detail(
                        "Live Metrics",
                        () -> formatMetricsLine(st),
                        true,
                        null
                ));
                r.add(VeyraSettingsRow.detail(
                        "Traffic",
                        () -> "↑ " + AndroidUtilities.formatFileSize(st.txBytes)
                                + "  ·  ↓ " + AndroidUtilities.formatFileSize(st.rxBytes)
                                + "  ·  DNS " + st.queriesSent + "/" + st.responsesRecv,
                        true,
                        null
                ));
            }
            String err = mgr.getLastError();
            if (err != null && !err.isEmpty()) {
                r.add(VeyraSettingsRow.detail(
                        "Last Error",
                        err,
                        true
                ));
            }
        }

        if (active != null) {
            r.add(VeyraSettingsRow.toggle(
                    "Use for Calls",
                    "Route Telegram voice and video calls through this tunnel",
                    () -> active.useForCalls,
                    val -> {
                        mgr.updateActiveRouting(val, active.useForBrowser);
                        reloadRows();
                    },
                    true
            ));
            r.add(VeyraSettingsRow.toggle(
                    "Use for In-App Browser",
                    "Route Telegram's in-app browser through this tunnel",
                    () -> active.useForBrowser,
                    val -> {
                        mgr.updateActiveRouting(active.useForCalls, val);
                        reloadRows();
                    },
                    true
            ));
        }

        r.add(VeyraSettingsRow.toggle(
                "Auto-Enable Light Mode",
                "Stop automatic heavy media downloads while connected over DNS Tunnel",
                mgr::isAutoLightMode,
                val -> {
                    mgr.setAutoLightMode(val);
                    reloadRows();
                },
                false
        ));
        r.add(VeyraSettingsRow.info("Routes only Telegram traffic over a local SOCKS5 loopback tunnel without Android VPN permission. Supports DNSTT, NoizDNS, VayDNS, and Slipstream."));

        r.add(VeyraSettingsRow.header("Profiles"));
        if (profiles.isEmpty()) {
            r.add(VeyraSettingsRow.detail(
                    "No Profiles Yet",
                    () -> "Tap Add Profile or Import slipnet:// Link below",
                    true,
                    () -> presentFragment(new VeyraDnsProfileEditActivity(null))
            ));
        } else {
            String activeId = active != null ? active.id : "";
            for (int i = 0; i < profiles.size(); i++) {
                final VeyraDnsProfile p = profiles.get(i);
                final boolean isSelected = p.id.equals(activeId);
                String title = (isSelected ? "● " : "") + p.getDisplayName();
                StringBuilder sub = new StringBuilder();
                sub.append(VeyraDnsProfile.protocolDisplayName(p.protocol));
                if (p.domain != null && !p.domain.trim().isEmpty()) {
                    sub.append(" · ").append(p.domain.trim());
                }
                if (p.lastPingMs > 0) {
                    sub.append(" · ").append(p.lastPingMs).append(" ms");
                }
                r.add(VeyraSettingsRow.detail(
                        title,
                        () -> sub.toString(),
                        true,
                        () -> showProfileActionsDialog(p, isSelected)
                ));
            }
        }

        r.add(VeyraSettingsRow.button(
                "Add Profile",
                false,
                true,
                () -> presentFragment(new VeyraDnsProfileEditActivity(null))
        ));
        r.add(VeyraSettingsRow.button(
                "Import slipnet:// or dnst:// Link",
                false,
                true,
                this::showImportDialog
        ));
        r.add(VeyraSettingsRow.button(
                "Test / Auto-Tune Resolvers",
                false,
                false,
                () -> runAutoTune(active)
        ));
        r.add(VeyraSettingsRow.info("Auto-Tune tests candidate UDP resolvers in parallel for RTT, EDNS0/TXT support, and safe QNAME length."));

        return r;
    }

    private String formatStatusLine(VeyraDnsTunnelManager mgr, VeyraDnsProfile active, VeyraDnsBridge.Stats st) {
        String stateLabel;
        if ("connected".equals(st.state)) {
            stateLabel = "Connected";
        } else if ("connecting".equals(st.state) || "starting".equals(st.state)) {
            stateLabel = "Connecting...";
        } else if ("reconnecting".equals(st.state)) {
            stateLabel = "Reconnecting...";
        } else if ("error".equals(st.state)) {
            stateLabel = "Error";
        } else {
            stateLabel = mgr.isEnabled() ? "Starting..." : "Stopped";
        }
        StringBuilder sb = new StringBuilder(stateLabel);
        if (active != null) {
            sb.append(" · ").append(VeyraDnsProfile.protocolDisplayName(active.protocol));
        }
        int port = st.localPort > 0 ? st.localPort : mgr.getActiveLocalPort();
        if (port > 0) {
            sb.append(" · 127.0.0.1:").append(port);
        }
        return sb.toString();
    }

    private String formatMetricsLine(VeyraDnsBridge.Stats st) {
        String rtt = st.lastRttMs > 0 ? st.lastRttMs + " ms" : "—";
        String mtu = st.effectiveMtu > 0 ? st.effectiveMtu + " B" : "—";
        return "RTT " + rtt + "  ·  MTU " + mtu + "  ·  Streams " + st.activeStreams;
    }

    private void showProfileActionsDialog(final VeyraDnsProfile profile, boolean isSelected) {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        VeyraDnsTunnelManager mgr = VeyraDnsTunnelManager.getInstance();
        boolean isRunningThis = isSelected && mgr.isEnabled();
        CharSequence[] items = new CharSequence[]{
                isRunningThis ? "Reconnect" : "Connect",
                "Edit Profile",
                "Test / Auto-Tune Resolvers",
                "Copy slipnet:// Link",
                "Delete Profile"
        };
        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle(profile.getDisplayName());
        b.setItems(items, (d, which) -> {
            switch (which) {
                case 0:
                    mgr.connect(profile.id);
                    scheduleStatsTickerIfNeeded();
                    reloadRows();
                    break;
                case 1:
                    presentFragment(new VeyraDnsProfileEditActivity(profile.id));
                    break;
                case 2:
                    runAutoTune(profile);
                    break;
                case 3: {
                    String link = VeyraSlipnetImporter.exportSlipnetUri(profile);
                    AndroidUtilities.addToClipboard(link);
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Copied slipnet:// link").show();
                    break;
                }
                case 4:
                    confirmDeleteProfile(profile);
                    break;
            }
        });
        showDialog(b.create());
    }

    private void confirmDeleteProfile(final VeyraDnsProfile profile) {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle("Delete Profile");
        b.setMessage("Remove \"" + profile.getDisplayName() + "\"?");
        b.setPositiveButton("Delete", (d, w) -> {
            VeyraDnsTunnelManager.getInstance().deleteProfile(profile.id);
            reloadRows();
        });
        b.setNegativeButton("Cancel", null);
        showDialog(b.create());
    }

    private void showImportDialog() {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        String clipboardPrefill = readClipboardLink(context);

        EditTextBoldCursor field = new EditTextBoldCursor(context);
        field.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        field.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        field.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        field.setHint("slipnet://... or dnst://...");
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setMaxLines(6);
        field.setBackground(null);
        field.setLineColors(Theme.getColor(Theme.key_dialogInputField), Theme.getColor(Theme.key_dialogInputFieldActivated), Theme.getColor(Theme.key_text_RedBold));
        field.setCursorColor(Theme.getColor(Theme.key_dialogTextBlack));
        field.setCursorSize(AndroidUtilities.dp(20));
        field.setCursorWidth(1.5f);
        field.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(6));
        if (clipboardPrefill != null) {
            field.setText(clipboardPrefill);
            field.setSelection(clipboardPrefill.length());
        }

        FrameLayout box = new FrameLayout(context);
        box.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 4, 24, 8));

        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle("Import DNS Tunnel Link");
        b.setView(box);
        b.setPositiveButton("Import", (d, w) -> {
            String raw = field.getText() != null ? field.getText().toString() : "";
            VeyraSlipnetImporter.ImportResult res = VeyraSlipnetImporter.parseUri(raw);
            if (!res.isSuccess()) {
                BulletinFactory.of(this).createErrorBulletin(res.error != null ? res.error : "Import failed").show();
                return;
            }
            VeyraDnsTunnelManager mgr = VeyraDnsTunnelManager.getInstance();
            mgr.saveProfile(res.profile);
            mgr.selectProfile(res.profile.id);
            reloadRows();
            if (res.warning != null && !res.warning.isEmpty()) {
                AlertDialog.Builder warn = new AlertDialog.Builder(context);
                warn.setTitle("Profile Imported with Note");
                warn.setMessage(res.warning);
                warn.setPositiveButton("OK", null);
                showDialog(warn.create());
            } else {
                BulletinFactory.of(this)
                        .createSimpleBulletin(R.raw.contact_check, "Imported " + res.profile.getDisplayName())
                        .show();
            }
        });
        b.setNegativeButton("Cancel", null);
        showDialog(b.create());
    }

    private static String readClipboardLink(Context context) {
        try {
            ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
                CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(context);
                if (cs != null) {
                    String s = cs.toString().trim();
                    String low = s.toLowerCase();
                    if (low.contains("slipnet://") || low.contains("dnst://")) {
                        return s;
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    private void runAutoTune(final VeyraDnsProfile targetProfile) {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        final AlertDialog progress = new AlertDialog(context, AlertDialog.ALERT_TYPE_SPINNER);
        progress.setCanCancel(true);
        showDialog(progress);

        final List<String> candidates = new ArrayList<>();
        if (targetProfile != null && targetProfile.resolvers != null) {
            for (VeyraDnsProfile.ResolverEntry e : targetProfile.resolvers) {
                if (e != null && e.address != null && !e.address.trim().isEmpty()) {
                    candidates.add(e.address.trim());
                }
            }
        }
        candidates.addAll(VeyraDnsProber.DEFAULT_CANDIDATES);

        final String domain = targetProfile != null && targetProfile.domain != null && !targetProfile.domain.trim().isEmpty()
                ? targetProfile.domain.trim()
                : "example.com";
        final String proto = targetProfile != null ? targetProfile.protocol : VeyraDnsProfile.PROTOCOL_DNSTT;

        Utilities.globalQueue.postRunnable(() -> {
            final VeyraDnsProber.AutoTuneResult res = VeyraDnsProber.probeAndAutoTune(candidates, domain, proto, 2500);
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    progress.dismiss();
                } catch (Throwable ignore) {
                }
                if (getParentActivity() == null) {
                    return;
                }
                showAutoTuneResultDialog(targetProfile, res);
            });
        });
    }

    private void showAutoTuneResultDialog(final VeyraDnsProfile targetProfile, final VeyraDnsProber.AutoTuneResult res) {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        StringBuilder msg = new StringBuilder();
        if (res.workingResolvers.isEmpty()) {
            msg.append("No reachable UDP resolvers responded with TXT/EDNS0 support.\n\n");
        } else {
            msg.append("Fastest working resolvers:\n");
            int limit = Math.min(5, res.workingResolvers.size());
            for (int i = 0; i < limit; i++) {
                VeyraDnsBridge.ProbeResult r = res.workingResolvers.get(i);
                msg.append("• ").append(r.resolver)
                        .append(" — ").append(r.rttMs).append(" ms")
                        .append(" (QNAME ").append(r.maxQnameLen).append(")\n");
            }
            msg.append("\nRecommended Auto-Tune:\n");
            msg.append("• Max QNAME: ").append(res.recommendedMaxQnameLen).append("\n");
            if (res.recommendedMaxPayload > 0) {
                msg.append("• Safe Payload: ").append(res.recommendedMaxPayload).append(" B\n");
            }
            msg.append("• RPS Limit: ").append(res.recommendedRps == 0 ? "Unlimited" : res.recommendedRps + "/s");
        }

        AlertDialog.Builder b = new AlertDialog.Builder(context);
        b.setTitle("Resolver Auto-Tune");
        b.setMessage(msg.toString());
        if (targetProfile != null && !res.workingResolvers.isEmpty()) {
            b.setPositiveButton("Apply to Profile", (d, w) -> {
                VeyraDnsProfile updated = targetProfile.copy();
                List<VeyraDnsProfile.ResolverEntry> top = new ArrayList<>();
                int take = Math.min(3, res.workingResolvers.size());
                for (int i = 0; i < take; i++) {
                    top.add(new VeyraDnsProfile.ResolverEntry(res.workingResolvers.get(i).resolver, updated.authoritative));
                }
                updated.resolvers = top;
                updated.lastPingMs = res.bestRttMs;
                if (VeyraDnsProfile.PROTOCOL_VAYDNS.equals(updated.protocol)) {
                    updated.vaydnsMaxQnameLen = res.recommendedMaxQnameLen;
                    updated.vaydnsRps = res.recommendedRps;
                }
                VeyraDnsTunnelManager.getInstance().saveProfile(updated);
                reloadRows();
                BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Auto-Tune applied").show();
            });
            b.setNegativeButton("Close", null);
        } else {
            b.setPositiveButton("OK", null);
        }
        showDialog(b.create());
    }
}

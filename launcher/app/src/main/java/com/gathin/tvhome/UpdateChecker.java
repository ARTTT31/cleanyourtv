package com.gathin.tvhome;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.Window;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks GitHub (ARTTT31/cleanyourtv) for newer custom/tcl CleanYourTV releases.
 * Displays a glass-panel dialog for checking, update details, download progress, and PackageInstaller handoff.
 */
final class UpdateChecker {

    private static final String RELEASES_API = "https://api.github.com/repos/ARTTT31/cleanyourtv/releases/latest";
    private static final String BUILD_GRADLE_URL = "https://raw.githubusercontent.com/ARTTT31/cleanyourtv/custom/tcl/launcher/app/build.gradle";
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final long SILENT_CHECK_INTERVAL_MS = 30L * 60L * 1000L;
    private static long lastSilentCheckMs = 0L;

    private UpdateChecker() {}

    static void check(Activity activity) {
        check(activity, null);
    }

    static void check(Activity activity, View badge) {
        if (activity.isFinishing() || activity.isDestroyed()) return;

        View view = LayoutInflater.from(activity).inflate(R.layout.dialog_update, null);
        ProgressBar spinner = view.findViewById(R.id.updateSpinner);
        TextView body = view.findViewById(R.id.updateBody);
        ProgressBar progressBar = view.findViewById(R.id.updateProgressBar);
        View notesCard = view.findViewById(R.id.updateNotesCard);
        TextView notesText = view.findViewById(R.id.updateNotesText);
        TextView subtext = view.findViewById(R.id.updateSubtext);
        TextView btnClose = view.findViewById(R.id.btnUpdateClose);
        TextView btnInstall = view.findViewById(R.id.btnUpdateInstall);

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setView(view)
                .create();
        btnClose.setOnClickListener(v -> dialog.dismiss());
        dialog.show();

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int widthPx = (int) (480 * activity.getResources().getDisplayMetrics().density);
            window.setLayout(widthPx, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        btnClose.requestFocus();

        EXECUTOR.execute(() -> {
            try {
                Result result = fetchLatest(activity);
                lastSilentCheckMs = System.currentTimeMillis();
                MAIN.post(() -> {
                    if (badge != null) {
                        badge.setVisibility(result.hasUpdate ? View.VISIBLE : View.GONE);
                    }
                    if (activity.isFinishing() || activity.isDestroyed() || !dialog.isShowing()) return;
                    bindResult(activity, dialog, spinner, body, progressBar, notesCard, notesText, subtext, btnClose, btnInstall, result);
                });
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                MAIN.post(() -> {
                    if (activity.isFinishing() || activity.isDestroyed() || !dialog.isShowing()) return;
                    spinner.setVisibility(View.GONE);
                    progressBar.setVisibility(View.GONE);
                    notesCard.setVisibility(View.GONE);
                    subtext.setVisibility(View.GONE);
                    body.setText(activity.getString(R.string.update_error, msg));
                    btnInstall.setVisibility(View.GONE);
                    btnClose.requestFocus();
                });
            }
        });
    }

    static void checkSilent(Activity activity, View badge) {
        if (badge == null) return;
        long now = System.currentTimeMillis();
        if (now - lastSilentCheckMs < SILENT_CHECK_INTERVAL_MS) return;
        lastSilentCheckMs = now;
        EXECUTOR.execute(() -> {
            try {
                Result result = fetchLatest(activity);
                MAIN.post(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        badge.setVisibility(result.hasUpdate ? View.VISIBLE : View.GONE);
                    }
                });
            } catch (Exception ignored) {
                // Silent check: keep existing badge state on transient network errors.
            }
        });
    }

    private static void bindResult(Activity activity, AlertDialog dialog, ProgressBar spinner,
                                   TextView body, ProgressBar progressBar, View notesCard, TextView notesText,
                                   TextView subtext, TextView btnClose, TextView btnInstall, Result r) {
        spinner.setVisibility(View.GONE);
        progressBar.setVisibility(View.GONE);

        if (!r.hasUpdate) {
            body.setText(activity.getString(R.string.update_up_to_date, r.currentName, r.currentCode));
            notesCard.setVisibility(View.GONE);
            subtext.setVisibility(View.GONE);
            btnInstall.setVisibility(View.GONE);
            btnClose.requestFocus();
            return;
        }

        if (r.apkUrl != null) {
            body.setText(activity.getString(R.string.update_available_apk,
                    r.remoteDisplay, r.currentName, r.currentCode));
            String notes = formatReleaseNotes(activity, r.releaseBody);
            notesText.setText(notes);
            notesCard.setVisibility(View.VISIBLE);
            if (r.apkName != null) {
                subtext.setText(r.apkName);
                subtext.setVisibility(View.VISIBLE);
            } else {
                subtext.setVisibility(View.GONE);
            }
            btnInstall.setVisibility(View.VISIBLE);
            btnInstall.setOnClickListener(v -> {
                notesCard.setVisibility(View.GONE);
                downloadAndInstall(activity, dialog, spinner, body, progressBar, subtext, btnClose, btnInstall, r);
            });
            btnInstall.requestFocus();
        } else {
            body.setText(activity.getString(R.string.update_available_source,
                    r.remoteDisplay, r.currentName + " (vc" + r.currentCode + ")", r.releaseTitle));
            notesCard.setVisibility(View.GONE);
            subtext.setVisibility(View.GONE);
            btnInstall.setVisibility(View.GONE);
            btnClose.requestFocus();
        }
    }

    private static Result fetchLatest(Activity activity) throws Exception {
        PackageInfo pi = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
        int currentCode = Build.VERSION.SDK_INT >= 28 ? (int) pi.getLongVersionCode() : pi.versionCode;
        String currentName = pi.versionName != null ? pi.versionName : "0";

        String releaseJson = httpGet(RELEASES_API, "application/vnd.github+json");
        JSONObject rel = new JSONObject(releaseJson);
        String tagName = rel.optString("tag_name", "");
        String releaseTitle = rel.optString("name", tagName);
        String releaseBody = rel.optString("body", "");
        String apkUrl = null;
        String apkName = null;
        JSONArray assets = rel.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                String name = a.optString("name", "");
                if (name.endsWith(".apk")) {
                    apkUrl = a.optString("browser_download_url", null);
                    apkName = name;
                    break;
                }
            }
        }

        int remoteCode = currentCode;
        String remoteVersionName = normalizeVersion(tagName);
        Matcher tclTag = Pattern.compile("(?:tcl-)?v?([0-9]+(?:\\.[0-9]+)*)-vc(\\d+)").matcher(tagName);
        if (tclTag.find()) {
            remoteVersionName = tclTag.group(1);
            remoteCode = Integer.parseInt(tclTag.group(2));
        } else {
            Matcher tagVc = Pattern.compile("vc(\\d+)").matcher(tagName);
            if (tagVc.find()) {
                remoteCode = Integer.parseInt(tagVc.group(1));
            } else {
                try {
                    String gradle = httpGet(BUILD_GRADLE_URL, "text/plain");
                    Matcher mc = Pattern.compile("versionCode\\s+(\\d+)").matcher(gradle);
                    if (mc.find()) remoteCode = Integer.parseInt(mc.group(1));
                    Matcher mn = Pattern.compile("versionName\\s+['\"]([^'\"]+)['\"]").matcher(gradle);
                    if (mn.find()) remoteVersionName = mn.group(1);
                } catch (Exception ignored) {
                }
            }
        }

        boolean hasUpdate = remoteCode > currentCode
                || (remoteCode == currentCode && (compareVersions(normalizeVersion(tagName), currentName) > 0
                || compareVersions(remoteVersionName, currentName) > 0));

        String displayRemote = !tagName.isEmpty() ? tagName : remoteVersionName;
        if (remoteCode > currentCode && !remoteVersionName.isEmpty()) {
            displayRemote = remoteVersionName + " (vc" + remoteCode + ")";
        }

        return new Result(currentName, currentCode, displayRemote, remoteCode, releaseTitle, releaseBody, apkUrl, apkName, hasUpdate);
    }

    private static String formatReleaseNotes(Activity activity, String rawBody) {
        if (rawBody == null) return activity.getString(R.string.update_whats_new_fallback);
        String trimmed = rawBody.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("Synced with Gathin23/cleanyourtv main on custom/tcl")) {
            return activity.getString(R.string.update_whats_new_fallback);
        }
        StringBuilder sb = new StringBuilder();
        String[] lines = trimmed.split("\\r?\\n");
        int count = 0;
        for (String line : lines) {
            String l = line.trim();
            if (l.isEmpty() || l.startsWith("#")) continue;
            if (l.startsWith("- ") || l.startsWith("* ")) {
                l = "• " + l.substring(2).trim();
            }
            l = l.replace("**", "").replace("`", "");
            if (sb.length() > 0) sb.append('\n');
            sb.append(l);
            count++;
            if (count >= 7) break;
        }
        return sb.length() > 0 ? sb.toString() : activity.getString(R.string.update_whats_new_fallback);
    }

    private static void downloadAndInstall(Activity activity, AlertDialog dialog, ProgressBar spinner,
                                           TextView body, ProgressBar progressBar, TextView subtext,
                                           TextView btnClose, TextView btnInstall, Result r) {
        if (Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) {
            Intent permIntent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(permIntent);
            return;
        }
        String label = r.apkName != null ? r.apkName : r.remoteDisplay;
        spinner.setVisibility(View.VISIBLE);
        body.setText(activity.getString(R.string.update_downloading, label));
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setIndeterminate(true);
        subtext.setVisibility(View.GONE);
        btnInstall.setVisibility(View.GONE);
        btnClose.requestFocus();

        EXECUTOR.execute(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(r.apkUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                conn.setRequestProperty("User-Agent", "CleanYourTV-Launcher");
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) throw new IllegalStateException("HTTP " + code);

                long totalBytes = conn.getContentLengthLong();
                PackageInstaller installer = activity.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                int sessionId = installer.createSession(params);
                String action = activity.getPackageName() + ".INSTALL_RESULT_" + sessionId;
                Context appCtx = activity.getApplicationContext();
                BroadcastReceiver receiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                            if (confirm != null) {
                                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                appCtx.startActivity(confirm);
                            }
                            MAIN.post(() -> {
                                if (dialog.isShowing()) dialog.dismiss();
                            });
                            return;
                        }
                        try {
                            appCtx.unregisterReceiver(this);
                        } catch (Exception ignored) {
                        }
                        if (status == PackageInstaller.STATUS_SUCCESS) {
                            MAIN.post(() -> Toast.makeText(appCtx, R.string.update_installing, Toast.LENGTH_SHORT).show());
                        } else if (status != PackageInstaller.STATUS_FAILURE_ABORTED) {
                            String err = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                            String msg = err != null && !err.isEmpty() ? err : ("status " + status);
                            MAIN.post(() -> {
                                if (!activity.isFinishing() && !activity.isDestroyed()) {
                                    spinner.setVisibility(View.GONE);
                                    progressBar.setVisibility(View.GONE);
                                    subtext.setVisibility(View.GONE);
                                    body.setText(activity.getString(R.string.update_error, msg));
                                    if (!dialog.isShowing()) dialog.show();
                                    btnClose.requestFocus();
                                }
                            });
                        }
                    }
                };
                IntentFilter filter = new IntentFilter(action);
                if (Build.VERSION.SDK_INT >= 33) {
                    appCtx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
                } else {
                    appCtx.registerReceiver(receiver, filter);
                }

                try (PackageInstaller.Session session = installer.openSession(sessionId)) {
                    try (InputStream in = conn.getInputStream();
                         OutputStream out = session.openWrite("update.apk", 0, totalBytes > 0 ? totalBytes : -1)) {
                        byte[] buf = new byte[16384];
                        long downloaded = 0;
                        long lastUiUpdate = 0;
                        int read;
                        while ((read = in.read(buf)) != -1) {
                            out.write(buf, 0, read);
                            downloaded += read;
                            long now = System.currentTimeMillis();
                            if (totalBytes > 0 && now - lastUiUpdate > 120) {
                                lastUiUpdate = now;
                                int pct = (int) Math.min(100, (downloaded * 100L) / totalBytes);
                                double dlMb = downloaded / (1024.0 * 1024.0);
                                double totMb = totalBytes / (1024.0 * 1024.0);
                                MAIN.post(() -> {
                                    if (dialog.isShowing()) {
                                        progressBar.setIndeterminate(false);
                                        progressBar.setProgress(pct);
                                        subtext.setText(String.format(Locale.US, "%d%% (%.2f / %.2f MB)", pct, dlMb, totMb));
                                        subtext.setVisibility(View.VISIBLE);
                                    }
                                });
                            }
                        }
                        session.fsync(out);
                    }
                    Intent intent = new Intent(action).setPackage(activity.getPackageName());
                    int flags = Build.VERSION.SDK_INT >= 31
                            ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE
                            : PendingIntent.FLAG_UPDATE_CURRENT;
                    PendingIntent pi = PendingIntent.getBroadcast(appCtx, sessionId, intent, flags);
                    MAIN.post(() -> {
                        if (dialog.isShowing()) {
                            progressBar.setIndeterminate(true);
                            body.setText(R.string.update_installing);
                            subtext.setVisibility(View.GONE);
                        }
                    });
                    session.commit(pi.getIntentSender());
                }
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                MAIN.post(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        spinner.setVisibility(View.GONE);
                        progressBar.setVisibility(View.GONE);
                        subtext.setVisibility(View.GONE);
                        body.setText(activity.getString(R.string.update_error, msg));
                        if (!dialog.isShowing()) dialog.show();
                        btnClose.requestFocus();
                    }
                });
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    private static String httpGet(String urlStr, String accept) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("Accept", accept);
            conn.setRequestProperty("User-Agent", "CleanYourTV-Launcher");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new IllegalStateException("HTTP " + code);
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line).append('\n');
            }
            return sb.toString();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String normalizeVersion(String v) {
        if (v == null) return "0";
        v = v.trim();
        if (v.startsWith("v") || v.startsWith("V")) v = v.substring(1);
        return v;
    }

    private static int compareVersions(String a, String b) {
        String[] pa = normalizeVersion(a).split("[^0-9]+");
        String[] pb = normalizeVersion(b).split("[^0-9]+");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int va = i < pa.length && !pa[i].isEmpty() ? Integer.parseInt(pa[i]) : 0;
            int vb = i < pb.length && !pb[i].isEmpty() ? Integer.parseInt(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    private static final class Result {
        final String currentName;
        final int currentCode;
        final String remoteDisplay;
        final int remoteCode;
        final String releaseTitle;
        final String releaseBody;
        final String apkUrl;
        final String apkName;
        final boolean hasUpdate;

        Result(String currentName, int currentCode, String remoteDisplay, int remoteCode,
               String releaseTitle, String releaseBody, String apkUrl, String apkName, boolean hasUpdate) {
            this.currentName = currentName;
            this.currentCode = currentCode;
            this.remoteDisplay = remoteDisplay;
            this.remoteCode = remoteCode;
            this.releaseTitle = releaseTitle;
            this.releaseBody = releaseBody;
            this.apkUrl = apkUrl;
            this.apkName = apkName;
            this.hasUpdate = hasUpdate;
        }
    }
}

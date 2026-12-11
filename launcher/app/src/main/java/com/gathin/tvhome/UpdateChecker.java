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
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks GitHub (ARTTT31/cleanyourtv) for newer custom/tcl CleanYourTV releases.
 * Downloads the signed APK asset and installs it via PackageInstaller.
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
        Toast.makeText(activity, R.string.update_checking, Toast.LENGTH_SHORT).show();
        EXECUTOR.execute(() -> {
            try {
                Result result = fetchLatest(activity);
                lastSilentCheckMs = System.currentTimeMillis();
                MAIN.post(() -> {
                    if (badge != null) {
                        badge.setVisibility(result.hasUpdate ? View.VISIBLE : View.GONE);
                    }
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        showResultDialog(activity, result);
                    }
                });
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                MAIN.post(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        new AlertDialog.Builder(activity)
                                .setTitle(R.string.update_title)
                                .setMessage(activity.getString(R.string.update_error, msg))
                                .setPositiveButton(R.string.update_close, null)
                                .show();
                    }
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

    private static Result fetchLatest(Activity activity) throws Exception {
        PackageInfo pi = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
        int currentCode = Build.VERSION.SDK_INT >= 28 ? (int) pi.getLongVersionCode() : pi.versionCode;
        String currentName = pi.versionName != null ? pi.versionName : "0";

        String releaseJson = httpGet(RELEASES_API, "application/vnd.github+json");
        JSONObject rel = new JSONObject(releaseJson);
        String tagName = rel.optString("tag_name", "");
        String releaseTitle = rel.optString("name", tagName);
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

        boolean hasUpdate = remoteCode > currentCode
                || (remoteCode == currentCode && (compareVersions(normalizeVersion(tagName), currentName) > 0
                || compareVersions(remoteVersionName, currentName) > 0));

        String displayRemote = !tagName.isEmpty() ? tagName : remoteVersionName;
        if (remoteCode > currentCode && !remoteVersionName.isEmpty()) {
            displayRemote = remoteVersionName + " (vc" + remoteCode + ")";
        }

        return new Result(currentName, currentCode, displayRemote, remoteCode, releaseTitle, apkUrl, apkName, hasUpdate);
    }

    private static void showResultDialog(Activity activity, Result r) {
        if (!r.hasUpdate) {
            new AlertDialog.Builder(activity)
                    .setTitle(R.string.update_title)
                    .setMessage(activity.getString(R.string.update_up_to_date, r.currentName, r.currentCode))
                    .setPositiveButton(R.string.update_close, null)
                    .show();
            return;
        }

        if (r.apkUrl != null) {
            String msg = activity.getString(R.string.update_available_apk,
                    r.remoteDisplay, r.remoteCode, r.currentName, r.currentCode, r.releaseTitle);
            new AlertDialog.Builder(activity)
                    .setTitle(R.string.update_title)
                    .setMessage(msg)
                    .setPositiveButton(R.string.update_install_action, (d, w) -> downloadAndInstall(activity, r))
                    .setNegativeButton(R.string.update_close, null)
                    .show();
        } else {
            String msg = activity.getString(R.string.update_available_source,
                    r.remoteDisplay, r.currentName + " (vc" + r.currentCode + ")", r.releaseTitle);
            new AlertDialog.Builder(activity)
                    .setTitle(R.string.update_title)
                    .setMessage(msg)
                    .setPositiveButton(R.string.update_close, null)
                    .show();
        }
    }

    private static void downloadAndInstall(Activity activity, Result r) {
        if (Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) {
            Intent permIntent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(permIntent);
            return;
        }
        String label = r.apkName != null ? r.apkName : r.remoteDisplay;
        Toast.makeText(activity, activity.getString(R.string.update_downloading, label), Toast.LENGTH_LONG).show();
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
                                    new AlertDialog.Builder(activity)
                                            .setTitle(R.string.update_title)
                                            .setMessage(activity.getString(R.string.update_error, msg))
                                            .setPositiveButton(R.string.update_close, null)
                                            .show();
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

                try (PackageInstaller.Session session = installer.openSession(sessionId);
                     InputStream in = conn.getInputStream();
                     OutputStream out = session.openWrite("update.apk", 0, -1)) {
                    byte[] buf = new byte[16384];
                    int read;
                    while ((read = in.read(buf)) != -1) {
                        out.write(buf, 0, read);
                    }
                    session.fsync(out);
                    Intent intent = new Intent(action).setPackage(activity.getPackageName());
                    int flags = Build.VERSION.SDK_INT >= 31
                            ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE
                            : PendingIntent.FLAG_UPDATE_CURRENT;
                    PendingIntent pi = PendingIntent.getBroadcast(appCtx, sessionId, intent, flags);
                    MAIN.post(() -> Toast.makeText(appCtx, R.string.update_installing, Toast.LENGTH_SHORT).show());
                    session.commit(pi.getIntentSender());
                }
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                MAIN.post(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        new AlertDialog.Builder(activity)
                                .setTitle(R.string.update_title)
                                .setMessage(activity.getString(R.string.update_error, msg))
                                .setPositiveButton(R.string.update_close, null)
                                .show();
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
        final String apkUrl;
        final String apkName;
        final boolean hasUpdate;

        Result(String currentName, int currentCode, String remoteDisplay, int remoteCode,
               String releaseTitle, String apkUrl, String apkName, boolean hasUpdate) {
            this.currentName = currentName;
            this.currentCode = currentCode;
            this.remoteDisplay = remoteDisplay;
            this.remoteCode = remoteCode;
            this.releaseTitle = releaseTitle;
            this.apkUrl = apkUrl;
            this.apkName = apkName;
            this.hasUpdate = hasUpdate;
        }
    }
}

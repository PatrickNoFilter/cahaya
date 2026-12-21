package com.patrisius.cahaya.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * v1.49.0: self-update. Checks the GitHub Releases of
 * PatrickNoFilter/cahaya; when a newer tag exists, offers the
 * update in a dialog, downloads the APK with progress, and hands
 * it to the Android package installer (one confirmation tap —
 * Android does not allow silent self-install for a normal app).
 * Checks are silent unless an update exists: at startup, and
 * throttled on return to foreground (v1.49.2), plus a manual
 * Settings row (v1.49.3).
 */
public final class UpdateChecker {

    private static final String LATEST_URL =
            "https://api.github.com/repos/PatrickNoFilter/cahaya/releases/latest";
    private static boolean startupChecked = false;
    private static long lastCheckAt = 0;

    private UpdateChecker() {}

    /** Silent unless a newer release exists. Once per process,
     *  delayed so Home loads first. */
    public static void checkOnStartup(final Activity activity) {
        if (startupChecked) return;
        startupChecked = true;
        lastCheckAt = System.currentTimeMillis();
        new Handler(Looper.getMainLooper()).postDelayed(
                () -> check(activity, false), 4000);
    }

    /** v1.49.2: silent recheck when the app returns to the
     *  foreground, at most once per 30 minutes — a process that
     *  stays alive for days still surfaces the update dialog
     *  (2026-12-21: the startup check ran before the release
     *  existed and the dialog never appeared). The manual
     *  Settings row complements this. */
    public static void checkOnResume(Activity activity) {
        long now = System.currentTimeMillis();
        if (now - lastCheckAt < 30 * 60 * 1000L) return;
        lastCheckAt = now;
        check(activity, false);
    }

    /** Settings row (restored v1.49.3 at his word): always
     *  reports — update dialog, up-to-date toast, or error. */
    public static void checkManually(Activity activity) {
        lastCheckAt = System.currentTimeMillis();
        Toast.makeText(activity, "Checking for updates…",
                Toast.LENGTH_SHORT).show();
        check(activity, true);
    }

    private static void check(final Activity activity,
                              final boolean manual) {
        new Thread(() -> {
            try {
                JSONObject rel = new JSONObject(httpGet(LATEST_URL));
                String tag = rel.optString("tag_name", "");
                String latest = tag.startsWith("v") ? tag.substring(1) : tag;
                String current = currentVersion(activity);
                String apkUrl = null;
                String apkName = null;
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.optJSONObject(i);
                        if (a == null) continue;
                        String name = a.optString("name", "");
                        if (name.toLowerCase().endsWith(".apk")) {
                            apkName = name;
                            apkUrl = a.optString("browser_download_url", null);
                            break;
                        }
                    }
                }
                final String notes = rel.optString("body", "");
                final String fLatest = latest;
                final String fApkUrl = apkUrl;
                final String fApkName = apkName;
                activity.runOnUiThread(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    if (compareVersions(fLatest, current) > 0
                            && fApkUrl != null) {
                        showUpdateDialog(activity, fLatest, notes,
                                fApkUrl, fApkName);
                    } else if (manual) {
                        Toast.makeText(activity,
                                "You're on the latest version (v"
                                        + current + ")",
                                Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Exception e) {
                if (manual) {
                    activity.runOnUiThread(() -> {
                        if (activity.isFinishing()
                                || activity.isDestroyed()) return;
                        Toast.makeText(activity,
                                "Update check failed: " + e.getMessage(),
                                Toast.LENGTH_LONG).show();
                    });
                }
            }
        }, "update-check").start();
    }

    private static void showUpdateDialog(final Activity activity,
                                         final String version,
                                         String notes,
                                         final String apkUrl,
                                         final String apkName) {
        String msg = notes == null ? "" : notes.trim();
        if (msg.length() > 1500) msg = msg.substring(0, 1500) + "…";
        if (msg.isEmpty()) msg = "A new version of Cahaya is available.";
        new AlertDialog.Builder(activity)
                .setTitle("Update available — v" + version)
                .setMessage(msg)
                .setPositiveButton("Update now", (d, w) ->
                        downloadAndInstall(activity, version,
                                apkUrl, apkName))
                .setNegativeButton("Later", null)
                .show();
    }

    private static void downloadAndInstall(final Activity activity,
                                           final String version,
                                           final String apkUrl,
                                           final String apkName) {
        // Android 8+: the user must allow installs from Cahaya once.
        if (Build.VERSION.SDK_INT >= 26
                && !activity.getPackageManager()
                        .canRequestPackageInstalls()) {
            Toast.makeText(activity,
                    "Allow Cahaya to install updates, then reopen "
                            + "Cahaya to continue",
                    Toast.LENGTH_LONG).show();
            try {
                Intent i = new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName()));
                activity.startActivity(i);
            } catch (Exception e) {
                // No settings screen (some TV boxes): the installer
                // itself will prompt on the next attempt.
            }
            return;
        }
        final ProgressDialog progress = new ProgressDialog(activity);
        progress.setTitle("Downloading Cahaya v" + version);
        progress.setMessage("Starting…");
        progress.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        progress.setMax(100);
        progress.setCancelable(false);
        progress.show();
        new Thread(() -> {
            try {
                File dir = new File(activity.getCacheDir(), "updates");
                if (!dir.exists()) dir.mkdirs();
                String name = apkName != null ? apkName
                        : "Cahaya-v" + version + ".apk";
                File out = new File(dir, name);
                HttpURLConnection conn = (HttpURLConnection)
                        new URL(apkUrl).openConnection();
                conn.setRequestProperty("User-Agent", "Cahaya-Android");
                conn.setConnectTimeout(20000);
                conn.setReadTimeout(60000);
                long total = conn.getContentLengthLong();
                try (InputStream in = conn.getInputStream();
                     FileOutputStream fos = new FileOutputStream(out)) {
                    byte[] buf = new byte[65536];
                    long done = 0;
                    int n;
                    int lastPct = -1;
                    while ((n = in.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        done += n;
                        if (total > 0) {
                            int pct = (int) (done * 100 / total);
                            if (pct != lastPct) {
                                lastPct = pct;
                                final int p = pct;
                                final long d = done;
                                activity.runOnUiThread(() -> {
                                    progress.setProgress(p);
                                    progress.setMessage(
                                            (d / 1048576) + " / "
                                                    + (total / 1048576)
                                                    + " MB");
                                });
                            }
                        }
                    }
                }
                activity.runOnUiThread(() -> {
                    progress.dismiss();
                    if (activity.isFinishing()
                            || activity.isDestroyed()) return;
                    Uri uri = Uri.parse("content://"
                            + activity.getPackageName()
                            + ".updatefiles/" + out.getName());
                    Intent install = new Intent(Intent.ACTION_VIEW);
                    install.setDataAndType(uri,
                            "application/vnd.android.package-archive");
                    install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        activity.startActivity(install);
                    } catch (Exception e) {
                        Toast.makeText(activity,
                                "Couldn't open the installer: "
                                        + e.getMessage(),
                                Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Exception e) {
                activity.runOnUiThread(() -> {
                    progress.dismiss();
                    Toast.makeText(activity,
                            "Download failed: " + e.getMessage(),
                            Toast.LENGTH_LONG).show();
                });
            }
        }, "update-download").start();
    }

    private static String currentVersion(Activity activity) {
        try {
            return activity.getPackageManager()
                    .getPackageInfo(activity.getPackageName(), 0)
                    .versionName;
        } catch (Exception e) {
            return "0";
        }
    }

    /** Numeric dotted compare: >0 when a is newer than b. */
    static int compareVersions(String a, String b) {
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int va = i < pa.length ? parseNum(pa[i]) : 0;
            int vb = i < pb.length ? parseNum(pb[i]) : 0;
            if (va != vb) return va - vb;
        }
        return 0;
    }

    private static int parseNum(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9].*$", ""));
        } catch (Exception e) {
            return 0;
        }
    }

    private static String httpGet(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection)
                new URL(url).openConnection();
        conn.setRequestProperty("User-Agent", "Cahaya-Android");
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 300
                ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
        }
        if (code < 200 || code >= 300) {
            throw new Exception("GitHub HTTP " + code);
        }
        return sb.toString();
    }
}

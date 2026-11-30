package com.patrisius.cahaya.ui;

/** v1.46.0: search YouTube for music through the bundled yt-dlp
 *  (same ytdlnis runtime the TV tab uses to resolve channels).
 *  `ytsearch` returns videos, which is what a music search needs
 *  — most songs are on YouTube as videos. Runs on a worker
 *  thread; a search takes ~10-30 s on the box. */
public class MusicSearch {
    private static final long TIMEOUT_MS = 90000;

    /** Search YouTube, at most `max` results. Empty list on any
     *  failure (never null). Call on a worker thread. */
    public static java.util.List<MusicTrack> search(
            android.content.Context ctx, String query, int max) {
        java.util.List<MusicTrack> out = new java.util.ArrayList<>();
        if (query == null || query.trim().isEmpty()) return out;
        YtDlpRuntime.ensureReady(ctx);
        if (!YtDlpRuntime.isReady()) {
            TvLog.log("music search: ytdl runtime NOT ready");
            return out;
        }
        try {
            java.io.File exe = YtDlpRuntime.pythonExe(ctx);
            java.io.File script = YtDlpRuntime.ytdlpScript(ctx);
            if (!exe.exists() || !script.exists()) return out;
            java.util.List<String> cmd = new java.util.ArrayList<>();
            cmd.add(exe.getAbsolutePath());
            cmd.add(script.getAbsolutePath());
            cmd.add("ytsearch" + Math.max(1, Math.min(20, max)) + ":" + query.trim());
            cmd.add("--flat-playlist");
            cmd.add("-J");
            cmd.add("--skip-download");
            cmd.add("--quiet");
            cmd.add("--ignore-errors");
            cmd.add("--no-warnings");
            TvLog.log("music search: " + query);
            long t0 = System.currentTimeMillis();
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.environment().putAll(YtDlpRuntime.envMap(ctx));
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String json = readAll(p.getInputStream());
            boolean done = p.waitFor(TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!done) {
                p.destroyForcibly();
                TvLog.log("music search TIMEOUT " + query);
                return out;
            }
            TvLog.log("music search exit=" + p.exitValue()
                    + " ms=" + (System.currentTimeMillis() - t0)
                    + " bytes=" + json.length());
            if (p.exitValue() != 0 || json == null || json.isEmpty()) return out;
            org.json.JSONObject root = new org.json.JSONObject(json);
            org.json.JSONArray entries = root.optJSONArray("entries");
            if (entries == null) return out;
            for (int i = 0; i < entries.length(); i++) {
                org.json.JSONObject e = entries.optJSONObject(i);
                if (e == null) continue;
                String id = e.optString("id", "");
                if (id.isEmpty()) continue;
                String title = e.optString("title", "");
                String artist = e.optString("uploader", "");
                if (artist.isEmpty()) artist = e.optString("channel", "");
                int dur = (int) e.optDouble("duration", 0);
                String thumb = pickThumb(e.optJSONArray("thumbnails"));
                out.add(new MusicTrack(id, title, artist, dur, thumb));
            }
        } catch (Throwable t) {
            TvLog.log("music search FAILED: " + t);
        }
        return out;
    }

    /** Pick a mid-size thumbnail (prefer ~300-500px wide). */
    private static String pickThumb(org.json.JSONArray thumbs) {
        if (thumbs == null) return "";
        String best = "";
        int bestW = 0;
        for (int i = 0; i < thumbs.length(); i++) {
            org.json.JSONObject t = thumbs.optJSONObject(i);
            if (t == null) continue;
            String url = t.optString("url", "");
            int w = t.optInt("width", 0);
            if (url.isEmpty()) continue;
            if (best.isEmpty() || (w >= 200 && w <= 600 && w > bestW)) {
                best = url;
                bestW = w;
            }
        }
        return best;
    }

    private static String readAll(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return new String(bos.toByteArray(), "UTF-8");
    }
}

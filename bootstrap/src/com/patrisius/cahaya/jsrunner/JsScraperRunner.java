package com.patrisius.cahaya.jsrunner;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import com.patrisius.cahaya.R;
import com.patrisius.cahaya.addon.StreamItem;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 2nd way: run a Nuvio JS provider inside a headless WebView, in-app.
 *
 * Why WebView instead of a JS engine: Cahaya's bootstrap build has no
 * Gradle, so no Rhino/Graal dependency is available. WebView is a
 * framework component (android.webkit) and its V8 engine is already on
 * the box if the system WebView is present.
 *
 * The provider JS is NOT bundled in the APK or in git (upstream repo
 * ships no LICENSE). It is downloaded at runtime from the upstream
 * repo, exactly as Nuvio loads it, and cached only in the app's files
 * dir. First provider: 4khdhub (readable, cheerio-only, already
 * verified working through the Node adapter).
 *
 * Bridges the provider needs, all supplied in JS:
 *  - fetch(url, options): Java HttpURLConnection, so no CORS limits
 *    and custom headers work. Response text is passed back as a
 *    JSON-quoted string.
 *  - require('cheerio-without-node-native'): a from-scratch DOM shim
 *    (res/raw/cheerio_shim.js) covering only what 4khdhub uses.
 *  - console.log -> Android Log.
 *  - module/exports: provider code is eval'd inside __loadProvider,
 *    which supplies module, exports and require in scope.
 *
 * Fail-soft by design: WebView missing, provider download failing,
 * or any JS error just calls Callback.onError and the stream picker
 * still shows the addon / plugin / torrent / FibWatch results.
 */
public class JsScraperRunner {
    private static final String TAG = "JsScraper";
    private static final String UPSTREAM_BASE =
            "https://raw.githubusercontent.com/NuvioPlugin/All-in-One-Nuvio/refs/heads/main/providers/";
    public static final String PROVIDER_4KHDHUB = "4khdhub";
    public static final String PROVIDER_PLAYIMDB = "playimdb";
    /** v1.21.0: MovieBox — local provider (res/raw/moviebox_provider.js),
     *  clean-room implementation of the MovieBox API flow. NOT downloaded
     *  from upstream (that repo ships no LICENSE); loaded from the APK. */
    public static final String PROVIDER_MOVIEBOX = "moviebox";
    /** v1.22.0: MovieBox TV — local provider (res/raw/moviebox_tv_provider.js),
     *  same account system but the TV backend (tv.aoneroom.com
     *  /wefeed-tv-bff/*), which returns real direct MP4s where the phone
     *  backend serves only the notice video. */
    public static final String PROVIDER_MOVIEBOX_TV = "movieboxtv";
    /** v1.38.0: VidRock — Nuvio provider, downloaded at runtime
     *  (UPSTREAM_BASE + "vidrock.js"). Fetch-only, returns direct
     *  m3u8/mp4 links. Verified live 2026-11-13 (The Mongoose:
     *  2 streams, 3.4s). */
    public static final String PROVIDER_VIDROCK = "vidrock";
    /** v1.38.0: DesiFlix — Nuvio provider, downloaded at runtime
     *  (UPSTREAM_BASE + "desiflix.js"). Bollywood/Hollywood/South
     *  Indian, dual-audio, direct download links. Verified live
     *  2026-11-13 (The Mongoose: 3 streams, 1.8s). */
    public static final String PROVIDER_DESIFLIX = "desiflix";
    /** v1.50.0: Nuvio multi-repo bridge — local provider
     *  (res/raw/nuvio_provider.js). Runs the Nuvio plugin ecosystem beyond
     *  All-in-One inside the same headless WebView: fetches each repo's
     *  manifest.json at runtime (6h cache in localStorage), runs its
     *  scrapers unmodified through the same fetch/cheerio bindings, and
     *  dedupes by scraper id + stream URL. All-in-One is already covered
     *  by ALL_NUVIO_PROVIDERS below, so the bridge seeds the other five
     *  repos (Ivadz, Gowaru, mo7AmMeD64, Liet, saimuel — ~106 scrapers).
     *  Fail-soft per scraper (25s cap) and per repo (45s total budget).
     *  Users can add repos at runtime via localStorage["nuvio_repos"]. */
    public static final String PROVIDER_NUVIO = "nuvio";
    /** v1.39.0: every Nuvio provider (65 = the 66 files in
     *  NuvioPlugin/All-in-One-Nuvio/providers, minus fibwatch and
     *  torrentio which Cahaya already has as a bundled scraper /
     *  an addon, plus the local movieboxtv which has no upstream
     *  file). Priority providers first — MovieBox, VidRock, DesiFlix,
     *  4khdhub, PlayIMDb — then the rest alphabetically; they all
     *  run in one batch and land in the picker's "More" column
     *  (each stream's info line shows its provider id, so the
     *  source is identifiable). Provider JS is downloaded at
     *  runtime, never bundled (no LICENSE upstream). Two are
     *  known-dead/slow and fail soft: playimdb (backend returns
     *  no stream_urls) and netmirror (~47 s). */
    public static final String[] ALL_NUVIO_PROVIDERS = {
            "moviebox", "movieboxtv", "vidrock", "desiflix",
            "4khdhub", "playimdb",
            "1shows", "allanime", "allmovieland", "allwish",
            "anidb", "anikototv", "anime-sama", "animedekho",
            "animekai", "animepahe", "animesalt", "animetsu",
            "animeworld", "animezey", "anizone", "castle",
            "cineby", "cinefreak", "cinemacity", "ctgmovies",
            "dahmermovies", "dahmermovies-4k", "dooflix",
            "einthusan", "goated", "gramcinema", "hdghartv",
            "hdhub4u", "hianime", "hindmoviez", "kisskh",
            "kurage", "mapple", "moonflix", "movieblast",
            "movies4u", "moviesdrive", "movieshunt", "moviesmod",
            "movix", "nakios", "netmirror", "onlykdrama",
            "peachify", "persianstremio", "purstream", "reanime",
            "showbox", "topcartoons", "uhdmovies", "vegamovies",
            "videasy", "vidfast", "vidlink", "vidlove",
            "vidsrc", "vixsrc", "xpass", "zinkmovies",
            // v1.50.0: multi-repo bridge (local res/raw provider) — adds
            // the Nuvio repos outside All-in-One. Lands in the "More"
            // column like the rest of the Nuvio batch.
            "nuvio",
    };
    /** v1.39.0: true when a StreamItem source is one of the Nuvio
     *  providers — used by the picker to route everything that is
     *  not a priority provider into the "More" column. */
    public static boolean isNuvioProvider(String src) {
        if (src == null) return false;
        for (String p : ALL_NUVIO_PROVIDERS) {
            if (p.equals(src)) return true;
        }
        return false;
    }
    private final String providerId;
    private final String providerUrl;
    private static final String UA =
            "Mozilla/5.0 (Linux; Android 11; B866F) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    public interface Callback {
        void onResult(List<StreamItem> streams);
        void onError(String message);
    }

    /** v1.26.0: home-rows mode — returns the provider's getHomeRows()
     *  JSON verbatim (rows of titles), not StreamItems. */
    public interface HomeRowsCallback {
        void onResult(String json);
        void onError(String message);
    }

    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newCachedThreadPool();
    private WebView webView;
    private java.io.File logFile;
    private Callback pending;
    private HomeRowsCallback homePending;
    private boolean homeRowsMode;
    // v1.47.0: filtered-catalog mode — runs the provider's
    // getFilteredList() (MovieBox /subject-api/list) and returns the
    // items JSON via HomeRowsCallback, like home-rows mode.
    private boolean filterMode;
    private String filterChannelId;
    private String filterCountry;
    private String filterYear;
    private String filterGenre;
    private String filterSort;
    private int filterPage;
    private int filterPerPage;
    // v1.48.4: subject-detail mode — runs the provider's
    // getSubjectDetail() (MovieBox /subject-api/get) and returns
    // the detail JSON via HomeRowsCallback.
    private boolean subjectMode;
    private String subjectId;
    private int tmdbId;
    private String jsType;
    private int season;
    private int episode;
    private String title;
    private int year;
    private boolean finished;

    public JsScraperRunner(Activity activity, String providerId) {
        this.activity = activity;
        this.providerId = providerId;
        this.providerUrl = UPSTREAM_BASE + providerId + ".js";
    }

    /** File log: box logcat rotates in ~1 min and logd itself crashed
     *  on 2026-10-24, so diagnosis cannot rely on logcat. Every step
     *  below is also appended to getExternalFilesDir/js-scraper.log,
     *  which survives and is pullable via adb shell cat. */
    private void fileLog(String s) {
        try {
            if (logFile == null) {
                java.io.File dir = activity.getExternalFilesDir(null);
                if (dir == null) return;
                logFile = new java.io.File(dir, "js-scraper.log");
            }
            java.io.FileWriter w = new java.io.FileWriter(logFile, true);
            w.write(System.currentTimeMillis() + " " + s + "\n");
            w.close();
        } catch (Exception ignored) { }
    }

    /** Runs the provider for one title. Must be called on the main thread.
     *  title/year come from Cinemeta meta; MovieBox searches by title
     *  (its TMDB step is dead — key redacted upstream), the other
     *  providers ignore the extra args. */
    public void run(int tmdbId, String type, int season, int episode,
            String title, int year, Callback cb) {
        fileLog("RUN " + providerId + " tmdbId=" + tmdbId + " type=" + type
                + " season=" + season + " episode=" + episode
                + " title=" + title + " year=" + year);
        this.tmdbId = tmdbId;
        this.jsType = "series".equals(type) ? "tv" : "movie";
        this.season = season;
        this.episode = episode;
        this.title = title;
        this.year = year;
        this.pending = cb;
        // v1.26.4: the MovieBox providers search by title/year and
        // never use tmdbId, so they run without a moviedb_id (a
        // fallback Details has none). 4khdhub/PlayIMDb still need it.
        boolean needsTmdbId = !PROVIDER_MOVIEBOX.equals(providerId)
                && !PROVIDER_MOVIEBOX_TV.equals(providerId);
        if (tmdbId <= 0 && needsTmdbId) {
            fail("no moviedb_id in Cinemeta meta");
            return;
        }
        startWebView();
    }

    /** v1.26.0: run the provider's getHomeRows() (no title — the rows
     *  are the provider's own home lists). Same headless WebView as
     *  run(); the result arrives as raw JSON via HomeRowsCallback. */
    public void runHomeRows(HomeRowsCallback cb) {
        fileLog("RUN HOME " + providerId);
        this.homeRowsMode = true;
        this.homePending = cb;
        startWebView();
    }

    /** v1.47.0: run the provider's getFilteredList(channelId, country,
     *  year, genre, sort, page, perPage) — the MovieBox filter catalog.
     *  Same headless WebView as runHomeRows(); the result arrives as
     *  raw JSON (a flat array of items) via HomeRowsCallback. */
    public void runFilteredList(String channelId, String country, String year,
            String genre, String sort, int page, int perPage, HomeRowsCallback cb) {
        fileLog("RUN FILTER " + providerId + " ch=" + channelId + " country=" + country
                + " year=" + year + " genre=" + genre + " sort=" + sort + " page=" + page);
        this.filterMode = true;
        this.filterChannelId = channelId;
        this.filterCountry = country;
        this.filterYear = year;
        this.filterGenre = genre;
        this.filterSort = sort;
        this.filterPage = page;
        this.filterPerPage = perPage;
        this.homePending = cb;
        startWebView();
    }

    /** v1.48.4: run the provider's getSubjectDetail(subjectId) —
     *  one MovieBox subject's title/year/episode count. The result
     *  arrives as raw JSON (an object, or "null") via
     *  HomeRowsCallback, like filtered-list mode. */
    public void runSubjectDetail(String subjectId, HomeRowsCallback cb) {
        fileLog("RUN SUBJECT " + providerId + " id=" + subjectId);
        this.subjectMode = true;
        this.subjectId = subjectId;
        this.homePending = cb;
        startWebView();
    }

    /** Shared headless-WebView setup for run() and runHomeRows().
     *  Must be called on the main thread. */
    private void startWebView() {
        try {
            webView = new WebView(activity);
            fileLog("WebView created");
        } catch (Throwable t) {
            fail("WebView unavailable: " + t.getMessage());
            return;
        }
        try {
            WebSettings s = webView.getSettings();
            s.setJavaScriptEnabled(true);
            s.setDomStorageEnabled(true);
            s.setAllowFileAccess(false);
            s.setAllowContentAccess(false);
            webView.setVisibility(View.INVISIBLE);
            webView.addJavascriptInterface(new Bridge(), "CahayaBridge");
            webView.setWebViewClient(new WebViewClient() {
                @Override
                public void onPageFinished(WebView view, String url) {
                    injectBootstrapAndRun();
                }
            });
            // Attach 1x1 so JS runs in a real window context.
            ViewGroup decor = (ViewGroup) activity.getWindow().getDecorView();
            decor.addView(webView, new ViewGroup.LayoutParams(1, 1));
            webView.loadDataWithBaseURL("https://localhost/",
                    "<html><head><meta charset='utf-8'></head><body></body></html>",
                    "text/html", "UTF-8", null);
            // v1.44.0: no timeout on provider load, at the user's
            // word. A slow provider now runs until it returns or
            // errors instead of being cut off (the picker is
            // progressive, so a slow provider never blocks it —
            // it just appends its column when it lands). The
            // loading indicator stays up while any provider is
            // still running.
        } catch (Throwable t) {
            fail("WebView setup failed: " + t.getMessage());
        }
    }

    private void injectBootstrapAndRun() {
        io.execute(new Runnable() {
            @Override public void run() {
                final String shim = readRaw(R.raw.cheerio_shim);
                // v1.21.0/1.22.0: MovieBox + MovieBox TV are bundled (res/raw),
                // the others are downloaded from upstream at runtime as before.
                final String provider = PROVIDER_MOVIEBOX.equals(providerId)
                        ? readRaw(R.raw.moviebox_provider)
                        : PROVIDER_MOVIEBOX_TV.equals(providerId)
                        ? readRaw(R.raw.moviebox_tv_provider)
                        : PROVIDER_NUVIO.equals(providerId)
                        ? readRaw(R.raw.nuvio_provider)
                        : httpGet(providerUrl);
                main.post(new Runnable() {
                    @Override public void run() {
                        if (finished || webView == null) return;
                        if (shim == null) { fail("cheerio shim resource missing"); return; }
                        if (provider == null) { fail("provider download failed"); return; }
                        fileLog("shim bytes=" + shim.length()
                                + " provider bytes=" + provider.length());
                        webView.evaluateJavascript(BOOTSTRAP_JS, null);
                        webView.evaluateJavascript(shim, null);
                        String load = "window.__providerExports = window.__loadProvider("
                                + JSONObject.quote(provider) + ");";
                        webView.evaluateJavascript(load, null);
                        // v1.26.0: home-rows mode calls getHomeRows()
                        // and returns the raw rows JSON instead of streams.
                        // v1.47.0: filtered-list mode calls
                        // getFilteredList() the same way.
                        String call;
                        if (subjectMode) {
                            call = "(function(){ try { var p = window.__providerExports.getSubjectDetail("
                                    + JSONObject.quote(subjectId != null ? subjectId : "") + ");"
                                    + " Promise.resolve(p).then(function(detail){"
                                    + "   try { CahayaBridge.onHomeRows(JSON.stringify(detail || null)); }"
                                    + "   catch (e) { CahayaBridge.onError('stringify: ' + e.message); } })"
                                    + " .catch(function(e){ CahayaBridge.onError(e && e.message ? e.message : String(e)); });"
                                    + " } catch (e) { CahayaBridge.onError(e.message); } })();";
                        } else if (filterMode) {
                            call = "(function(){ try { var p = window.__providerExports.getFilteredList("
                                    + JSONObject.quote(filterChannelId != null ? filterChannelId : "2") + ", "
                                    + JSONObject.quote(filterCountry != null ? filterCountry : "") + ", "
                                    + JSONObject.quote(filterYear != null ? filterYear : "") + ", "
                                    + JSONObject.quote(filterGenre != null ? filterGenre : "") + ", "
                                    + JSONObject.quote(filterSort != null ? filterSort : "ForYou") + ", "
                                    + filterPage + ", " + filterPerPage + ");"
                                    + " Promise.resolve(p).then(function(items){"
                                    + "   try { CahayaBridge.onHomeRows(JSON.stringify(items || [])); }"
                                    + "   catch (e) { CahayaBridge.onError('stringify: ' + e.message); } })"
                                    + " .catch(function(e){ CahayaBridge.onError(e && e.message ? e.message : String(e)); });"
                                    + " } catch (e) { CahayaBridge.onError(e.message); } })();";
                        } else if (homeRowsMode) {
                            call = "(function(){ try { var p = window.__providerExports.getHomeRows();"
                                    + " Promise.resolve(p).then(function(rows){"
                                    + "   try { CahayaBridge.onHomeRows(JSON.stringify(rows || [])); }"
                                    + "   catch (e) { CahayaBridge.onError('stringify: ' + e.message); } })"
                                    + " .catch(function(e){ CahayaBridge.onError(e && e.message ? e.message : String(e)); });"
                                    + " } catch (e) { CahayaBridge.onError(e.message); } })();";
                        } else {
                            call = "(function(){ try { var p = window.__providerExports.getStreams("
                                    + tmdbId + ", " + JSONObject.quote(jsType) + ", "
                                    + season + ", " + episode + ", "
                                    + JSONObject.quote(title != null ? title : "") + ", " + year + ");"
                                    + " Promise.resolve(p).then(function(streams){"
                                    + "   try { CahayaBridge.onStreams(JSON.stringify(streams || [])); }"
                                    + "   catch (e) { CahayaBridge.onError('stringify: ' + e.message); } })"
                                    + " .catch(function(e){ CahayaBridge.onError(e && e.message ? e.message : String(e)); });"
                                    + " } catch (e) { CahayaBridge.onError(e.message); } })();";
                        }
                        webView.evaluateJavascript(call, null);
                    }
                });
            }
        });
    }

    private static final String BOOTSTRAP_JS =
            "window.__fetchSeq = 0; window.__fetchPending = {};"
            + "window.__fetchDeliver = function(id, status, ok, bodyText, headersJson) {"
            + "  var p = window.__fetchPending[id]; if (!p) return; delete window.__fetchPending[id];"
            + "  var hdrs = {}; try { hdrs = JSON.parse(headersJson || '{}'); } catch (e) {}"
            + "  var resp = { ok: !!ok, status: status,"
            + "    headers: { get: function(name) {"
            + "      var k = String(name).toLowerCase();"
            + "      for (var h in hdrs) { if (String(h).toLowerCase() === k) return hdrs[h]; }"
            + "      return null; } },"
            + "    text: function () { return Promise.resolve(bodyText); },"
            + "    json: function () { try { return Promise.resolve(JSON.parse(bodyText)); }"
            + "      catch (e) { return Promise.reject(e); } } };"
            + "  p.resolve(resp); };"
            + "window.__fetchReject = function(id, msg) {"
            + "  var p = window.__fetchPending[id]; if (!p) return; delete window.__fetchPending[id];"
            + "  p.reject(new Error(msg)); };"
            + "window.fetch = function(url, options) { return new Promise(function(resolve, reject) {"
            + "  var id = ++window.__fetchSeq; window.__fetchPending[id] = { resolve: resolve, reject: reject };"
            + "  try { CahayaBridge.fetch(id, String(url), JSON.stringify(options || {})); }"
            + "  catch (e) { reject(e); } }); };"
            // v1.48.2: MP4 resolution probe. The binary work happens in
            // Java (capped range read + tkhd scan); only the integer
            // height crosses back. 8s JS-side timeout -> 0 (caller
            // keeps the backend label). Never fetch MP4s through
            // window.fetch: the text bridge quotes whole bodies on
            // the main thread (v1.48.1 ANR).
            + "window.__probeSeq = 0; window.__probePending = {};"
            + "window.__probeDeliver = function(id, h) { var p = window.__probePending[id];"
            + "  if (!p) return; delete window.__probePending[id]; p(h | 0); };"
            + "window.__probeHeight = function(url, headers) { return new Promise(function(resolve) {"
            + "  var id = ++window.__probeSeq; window.__probePending[id] = resolve;"
            + "  setTimeout(function() { if (window.__probePending[id]) {"
            + "    delete window.__probePending[id]; resolve(0); } }, 8000);"
            + "  try { CahayaBridge.probeHeight(id, String(url), JSON.stringify(headers || {})); }"
            + "  catch (e) { delete window.__probePending[id]; resolve(0); } }); };"
            + "window.__loadProvider = function(code) {"
            + "  var module = { exports: {} }; var exports = module.exports;"
            + "  function require(name) {"
            + "    if (name === 'cheerio-without-node-native') return window.__cheerio;"
            + "    throw new Error('unsupported require: ' + name); }"
            + "  eval(code); return module.exports; };"
            + "(function(){ console.log = function() { try { var s = [];"
            + "  for (var i = 0; i < arguments.length; i++) { try { s.push(String(arguments[i])); }"
            + "  catch (e) { s.push('[obj]'); } } CahayaBridge.log(s.join(' ')); } catch (e) {} };"
            + "  console.error = console.log; })();";

    private class Bridge {
        @JavascriptInterface
        public void log(String msg) {
            Log.d(TAG, msg);
            fileLog("JS: " + msg);
        }

        @JavascriptInterface
        public void fetch(final int id, final String url, final String optionsJson) {
            io.execute(new Runnable() {
                @Override public void run() {
                    String method = "GET";
                    String body = null;
                    JSONObject headers = new JSONObject();
                    try {
                        JSONObject o = new JSONObject(optionsJson);
                        if (o.has("method")) method = o.optString("method", "GET");
                        if (o.has("headers")) headers = o.optJSONObject("headers");
                        if (o.has("body")) body = o.optString("body", null);
                    } catch (Exception ignored) { }
                    HttpURLConnection c = null;
                    try {
                        c = (HttpURLConnection) new URL(url).openConnection();
                        c.setRequestMethod(method);
                        c.setConnectTimeout(15000);
                        c.setReadTimeout(30000);
                        c.setRequestProperty("User-Agent", UA);
                        if (headers != null) {
                            java.util.Iterator<String> keys = headers.keys();
                            while (keys.hasNext()) {
                                String k = keys.next();
                                c.setRequestProperty(k, headers.optString(k));
                            }
                        }
                        if (body != null) {
                            c.setDoOutput(true);
                            byte[] b = body.getBytes(StandardCharsets.UTF_8);
                            c.getOutputStream().write(b);
                        }
                        int status = c.getResponseCode();
                        InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
                        final String text = in == null ? "" : readAll(in);
                        final boolean ok = status >= 200 && status < 300;
                        // v1.21.0: pass response headers back — MovieBox
                        // reads its anonymous token from the x-user header.
                        final JSONObject hdrs = new JSONObject();
                        try {
                            java.util.Map<String, java.util.List<String>> hf = c.getHeaderFields();
                            if (hf != null) {
                                for (java.util.Map.Entry<String, java.util.List<String>> e : hf.entrySet()) {
                                    if (e.getKey() == null) continue;
                                    java.util.List<String> vals = e.getValue();
                                    if (vals != null && !vals.isEmpty()) {
                                        hdrs.put(e.getKey(), vals.get(0));
                                    }
                                }
                            }
                        } catch (Exception ignored) { }
                        fileLog("fetch " + url + " -> " + status
                                + " bytes=" + text.length());
                        // v1.48.2: quote on this io thread, not the
                        // main thread — quoting a large body on main
                        // froze the UI into an ANR (v1.48.1).
                        final String js = "window.__fetchDeliver(" + id + ", " + status + ", "
                                + (ok ? "true" : "false") + ", "
                                + JSONObject.quote(text) + ", "
                                + JSONObject.quote(hdrs.toString()) + ");";
                        main.post(new Runnable() {
                            @Override public void run() {
                                if (finished || webView == null) return;
                                webView.evaluateJavascript(js, null);
                            }
                        });
                    } catch (final Exception e) {
                        final String js = "window.__fetchReject(" + id + ", "
                                + JSONObject.quote(String.valueOf(e.getMessage())) + ");";
                        main.post(new Runnable() {
                            @Override public void run() {
                                if (finished || webView == null) return;
                                webView.evaluateJavascript(js, null);
                            }
                        });
                    } finally {
                        if (c != null) c.disconnect();
                    }
                }
            });
        }

        /**
         * v1.48.2: real MP4 video height for the MovieBox providers.
         * Reads at most the first 2MB (Range request, hard cap),
         * scans the tkhd box here in Java, and posts back only the
         * integer height. Binary bodies must never go through
         * fetch(): the text bridge quotes whole bodies, which froze
         * the main thread into an ANR in v1.48.1.
         */
        @JavascriptInterface
        public void probeHeight(final int id, final String url, final String headersJson) {
            io.execute(new Runnable() {
                @Override public void run() {
                    int h = 0;
                    HttpURLConnection c = null;
                    try {
                        c = (HttpURLConnection) new URL(url).openConnection();
                        c.setConnectTimeout(8000);
                        c.setReadTimeout(10000);
                        c.setRequestProperty("User-Agent", UA);
                        try {
                            JSONObject headers = new JSONObject(headersJson);
                            java.util.Iterator<String> keys = headers.keys();
                            while (keys.hasNext()) {
                                String k = keys.next();
                                c.setRequestProperty(k, headers.optString(k));
                            }
                        } catch (Exception ignored) { }
                        c.setRequestProperty("Range", "bytes=0-2097151");
                        int status = c.getResponseCode();
                        if (status == 200 || status == 206) {
                            InputStream in = c.getInputStream();
                            byte[] buf = new byte[2097152];
                            int total = 0, n;
                            while (total < buf.length
                                    && (n = in.read(buf, total, buf.length - total)) != -1) {
                                total += n;
                            }
                            h = mp4Height(buf, total);
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (c != null) c.disconnect();
                    }
                    final int fh = h;
                    main.post(new Runnable() {
                        @Override public void run() {
                            if (finished || webView == null) return;
                            webView.evaluateJavascript(
                                    "window.__probeDeliver(" + id + ", " + fh + ");", null);
                        }
                    });
                }
            });
        }

        /** Height from an MP4 tkhd box (last 8 bytes: width/height
         *  as 16.16 fixed point). 0 when no plausible tkhd found. */
        private static int mp4Height(byte[] b, int len) {
            for (int i = 4; i + 4 <= len; i++) {
                if (b[i] == 0x74 && b[i + 1] == 0x6b && b[i + 2] == 0x68 && b[i + 3] == 0x64) {
                    long size = ((b[i - 4] & 0xffL) << 24) | ((b[i - 3] & 0xffL) << 16)
                            | ((b[i - 2] & 0xffL) << 8) | (b[i - 1] & 0xffL);
                    if (size < 16 || i - 4 + size > len) continue;
                    int wOff = (int) (i - 4 + size - 8);
                    int hOff = (int) (i - 4 + size - 4);
                    long w = (((b[wOff] & 0xffL) << 24) | ((b[wOff + 1] & 0xffL) << 16)
                            | ((b[wOff + 2] & 0xffL) << 8) | (b[wOff + 3] & 0xffL)) / 65536;
                    long h = (((b[hOff] & 0xffL) << 24) | ((b[hOff + 1] & 0xffL) << 16)
                            | ((b[hOff + 2] & 0xffL) << 8) | (b[hOff + 3] & 0xffL)) / 65536;
                    if (w > 0 && h >= 144 && h <= 4320) return (int) h;
                }
            }
            return 0;
        }

        @JavascriptInterface
        public void onStreams(final String json) {
            main.post(new Runnable() {
                @Override public void run() {
                    if (finished) return;
                    List<StreamItem> out = new ArrayList<>();
                    try {
                        JSONArray arr = new JSONArray(json);
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject s = arr.optJSONObject(i);
                            if (s == null) continue;
                            String u = s.optString("url", "");
                            if (u.isEmpty()) continue;
                            String t = s.optString("title", "");
                            if (t.isEmpty()) t = s.optString("name", "Stream");
                            String q = s.optString("quality", "");
                            if (!q.isEmpty() && !t.contains(q)) t = t + " " + q;
                            StreamItem item = new StreamItem(u, t, providerId);
                            JSONObject h = s.optJSONObject("headers");
                            if (h != null) {
                                item.headers = new java.util.HashMap<>();
                                java.util.Iterator<String> keys = h.keys();
                                while (keys.hasNext()) {
                                    String k = keys.next();
                                    item.headers.put(k, h.optString(k));
                                }
                            }
                            // v1.34.0: provider-attached subtitles (MovieBox's
                            // own captions). Each entry: {url, language, name}.
                            org.json.JSONArray subsArr = s.optJSONArray("subtitles");
                            if (subsArr != null && subsArr.length() > 0) {
                                item.subtitles = new java.util.ArrayList<>();
                                for (int si = 0; si < subsArr.length(); si++) {
                                    org.json.JSONObject sc = subsArr.optJSONObject(si);
                                    if (sc == null) continue;
                                    String su = sc.optString("url", "");
                                    if (su.isEmpty()) continue;
                                    item.subtitles.add(new com.patrisius.cahaya.addon.SubtitleItem(
                                            su, sc.optString("language", "en"),
                                            sc.optString("name", "")));
                                }
                            }
                            out.add(item);
                        }
                    } catch (Exception e) {
                        Log.d(TAG, "stream JSON parse failed: " + e.getMessage());
                    }
                    fileLog("onStreams count=" + out.size());
                    final List<StreamItem> raw = out;
                    // Resolve download-page URLs to direct file links
                    // before the picker shows them: HubCloud pages and
                    // pixeldrain /u/ pages return HTML to mpv, which
                    // then ends the file silently. Unresolvable
                    // HubCloud rows are dropped, not shown as dead rows.
                    io.execute(new Runnable() {
                        @Override public void run() {
                            final List<StreamItem> resolved = resolveAll(raw);
                            fileLog("resolved count=" + resolved.size());
                            main.post(new Runnable() {
                                @Override public void run() {
                                    Callback cb = pending;
                                    finish();
                                    if (cb != null) cb.onResult(resolved);
                                }
                            });
                        }
                    });
                }
            });
        }

    private List<StreamItem> resolveAll(List<StreamItem> in) {
        final StreamItem[] results = new StreamItem[in.size()];
        final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(in.size());
        for (int i = 0; i < in.size(); i++) {
            final int idx = i;
            final StreamItem s = in.get(i);
            io.execute(new Runnable() {
                @Override public void run() {
                    try {
                        results[idx] = resolveOne(s);
                    } finally {
                        latch.countDown();
                    }
                }
            });
        }
        try {
            latch.await(45, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception ignored) { }
        List<StreamItem> out = new ArrayList<>();
        for (int i = 0; i < results.length; i++) {
            if (results[i] != null) out.add(results[i]);
        }
        return out;
    }

    private StreamItem resolveOne(StreamItem s) {
        String url = s.url;
        String host = "";
        try {
            host = new URL(url).getHost().toLowerCase();
        } catch (Exception ignored) { }
        if (host.equals("pixeldrain.dev") && url.contains("/u/")) {
            String direct = url.replace("/u/", "/api/file/");
            int q = direct.indexOf('?');
            if (q >= 0) direct = direct.substring(0, q);
            fileLog("resolve pixeldrain " + url + " -> " + direct);
            return copyWithUrl(s, direct);
        }
        if (host.contains("hubcloud")) {
            String direct = followHubCloud(url);
            if (direct != null) {
                fileLog("resolve hubcloud " + url + " -> " + direct);
                return copyWithUrl(s, direct);
            }
            fileLog("drop hubcloud (unresolved) " + url);
            return null;
        }
        return s;
    }

    private StreamItem copyWithUrl(StreamItem s, String url) {
        StreamItem r = new StreamItem(url, s.title, s.source, s.fileIdx);
        r.seeders = s.seeders;
        r.size = s.size;
        r.headers = s.headers;
        r.subtitles = s.subtitles;
        return r;
    }

    private String queryParam(String url, String key) {
        try {
            String q = new URL(url).getQuery();
            if (q == null) return null;
            for (String pair : q.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0 && java.net.URLDecoder.decode(pair.substring(0, eq), "UTF-8").equals(key)) {
                    return java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** Follows the HubCloud redirect chain (hubcloud -> workers.dev
     *  -> download page with a ?link= direct file URL) and returns
     *  that direct URL, or null if the chain ends in HTML. */
    private String followHubCloud(String url) {
        String cur = url;
        for (int i = 0; i < 5; i++) {
            String link = queryParam(cur, "link");
            if (link != null) return link;
            if (cur.contains("googleusercontent.com")) return cur;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(cur).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(10000);
                c.setReadTimeout(10000);
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Referer", cur);
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303
                        || code == 307 || code == 308) {
                    String loc = c.getHeaderField("Location");
                    if (loc == null) return null;
                    cur = new URL(new URL(cur), loc).toString();
                    continue;
                }
                return null;
            } catch (Exception e) {
                return null;
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return null;
    }

        @JavascriptInterface
        public void onHomeRows(final String json) {
            main.post(new Runnable() {
                @Override public void run() {
                    if (finished) return;
                    fileLog("onHomeRows bytes=" + json.length());
                    HomeRowsCallback cb = homePending;
                    finish();
                    if (cb != null) cb.onResult(json);
                }
            });
        }

        @JavascriptInterface
        public void onError(final String message) {
            main.post(new Runnable() {
                @Override public void run() { fail(message); }
            });
        }
    }

    private void fail(String message) {
        if (finished) return;
        Log.d(TAG, "JS scraper failed: " + message);
        fileLog("FAIL: " + message);
        Callback cb = pending;
        HomeRowsCallback hcb = homePending;
        finish();
        if (cb != null) cb.onError(message);
        if (hcb != null) hcb.onError(message);
    }

    private void finish() {
        finished = true;
        if (webView != null) {
            try {
                ViewGroup parent = (ViewGroup) webView.getParent();
                if (parent != null) parent.removeView(webView);
                webView.destroy();
            } catch (Throwable ignored) { }
            webView = null;
        }
        io.shutdownNow();
    }

    private String readRaw(int resId) {
        try {
            InputStream in = activity.getResources().openRawResource(resId);
            return readAll(in);
        } catch (Exception e) {
            Log.d(TAG, "readRaw failed: " + e.getMessage());
            return null;
        }
    }

    private String httpGet(String urlStr) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(urlStr).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", UA);
            if (c.getResponseCode() != 200) return null;
            return readAll(c.getInputStream());
        } catch (Exception e) {
            Log.d(TAG, "httpGet failed: " + e.getMessage());
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private String readAll(InputStream in) throws Exception {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[8192];
        int n;
        // v1.48.2: cap at 16MB chars. Providers fetch JSON/HTML;
        // nothing legitimate is near this. An unbounded read of a
        // binary body is what ANR'd v1.48.1.
        while ((n = r.read(buf)) != -1) {
            sb.append(buf, 0, n);
            if (sb.length() > 16 * 1024 * 1024) {
                fileLog("readAll truncated at 16MB");
                break;
            }
        }
        return sb.toString();
    }
}

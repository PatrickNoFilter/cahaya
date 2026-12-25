/**
 * Nuvio plugin bridge provider for Cahaya.
 *
 * Runs Nuvio JS plugin repos (manifest.json + scraper files, the format used
 * by NuvioMedia/NuvioTV's PluginRuntime) inside Cahaya's WebView runtime and
 * maps their streams into Cahaya's provider format.
 *
 * Nuvio scraper contract (mirrors NuvioTV app/src/full/.../PluginRuntime.kt):
 *   module.exports = { name, getStreams }  (or a global getStreams)
 *   getStreams(tmdbId, mediaType, season, episode) -> Promise<Stream[]>
 *   Stream fields used: url, externalUrl, ytId, infoHash, quality,
 *   qualityValue, title, name, headers, subtitles
 *   Available bindings: fetch, console, require('crypto-js'), __native_fetch,
 *   __parse_url, __cheerio_load/select/find/text/html/inner_html/attr/next/prev,
 *   __get_scraper_id, __get_scraper_settings, __get_tmdb_api_key, __get_call_args
 *
 * Cahaya contract: getStreams(tmdbId, type, season, episode, title, year)
 *   type "series" is normalized to "tv".
 *   Returns [{url, title, quality, headers, subtitles, name}]. Fail-soft.
 *
 * Notes / disclosures:
 *   - Unlike the bundled providers (loaded from res/raw, never downloaded),
 *     this bridge DOWNLOADS plugin code from plugin repos at runtime. That is
 *     the point of the integration; repos are seeded below and extensible via
 *     localStorage key "nuvio_repos" (JSON array of {name, url}).
 *   - crypto-js is lazily loaded from jsdelivr (Nuvio bundles it as a WebJar);
 *     if the CDN fails, scrapers that need CryptoJS fail individually, the
 *     rest still run.
 *   - EXTERNAL_DEX repos (compiled CloudStream Kotlin extensions) are skipped:
 *     they need a DexClassLoader, which a WebView cannot run.
 *   - Scraper settings UI is not wired: __get_scraper_settings returns "{}"
 *     so hasSettings scrapers run with defaults.
 */

// ---------------- config ----------------
var SEED_REPOS = [
  // All-in-One Nuvio is NOT seeded here: Cahaya's JsScraperRunner already
  // runs its 65 providers (NuvioPlugin/All-in-One-Nuvio). These five repos
  // add the ~106 scrapers outside that list. Users can add more at runtime
  // via localStorage["nuvio_repos"].
  { name: "Ivadz Nuvio Repo", url: "https://raw.githubusercontent.com/Ivadzf/ivadz-nuvio-repo/main/manifest.json" },
  { name: "Gowaru (FR)", url: "https://raw.githubusercontent.com/Gowaru/gowaru-nuvio-providers/main/manifest.json" },
  { name: "mo7AmMeD64", url: "https://raw.githubusercontent.com/mo7AmMeD64/nuvio-plugins/main/manifest.json" },
  { name: "Liet Nuvio (BR)", url: "https://raw.githubusercontent.com/lawlietbr/liet-nuvio/main/manifest.json" },
  { name: "saimuel (BR)", url: "https://raw.githubusercontent.com/saimuelbr/saimuel-nuvio-repo/main/manifest.json" }
];
var REPOS_LS_KEY = "nuvio_repos";
var CACHE_PREFIX = "nuvio_cache_v1_";
var CACHE_TTL_MS = 6 * 3600 * 1000;      // 6h manifest/scraper code cache
var SCRAPER_TIMEOUT_MS = 25000;          // per-scraper cap (Nuvio uses 60s; we are tighter)
var TOTAL_BUDGET_MS = 45000;             // whole-bridge budget per getStreams call
var MAX_SCRAPERS_PER_CALL = 12;          // budget on scraper count, repos in seed order
var MAX_OUTPUT_STREAMS = 60;
var CRYPTOJS_CDN = "https://cdn.jsdelivr.net/npm/crypto-js@4.2.0/crypto-js.min.js";
var TMDB_API_KEY = "";                   // set to a TMDB v3 key to help scrapers that look it up

// ---------------- small utils ----------------
function nuvioLog() { try { console.log.apply(console, ["[nuvio]"].concat([].slice.call(arguments))); } catch (e) {} }

function lsGet(key) { try { var v = window.localStorage.getItem(key); return v == null ? null : v; } catch (e) { return null; } }
function lsSet(key, val) { try { window.localStorage.setItem(key, val); return true; } catch (e) { return false; } }

function memCacheGet(key) {
  var m = window.__nuvioMemCache || (window.__nuvioMemCache = {});
  var e = m[key];
  if (e && Date.now() - e.t < CACHE_TTL_MS) return e.d;
  return null;
}
function memCacheSet(key, val) {
  var m = window.__nuvioMemCache || (window.__nuvioMemCache = {});
  m[key] = { t: Date.now(), d: val };
}

// Cached JSON fetch: memory -> localStorage -> network. Never throws.
async function cachedJson(url) {
  var key = CACHE_PREFIX + url;
  var mem = memCacheGet(key);
  if (mem !== null) return mem;
  var raw = lsGet(key);
  if (raw) {
    try {
      var env = JSON.parse(raw);
      if (env && Date.now() - env.t < CACHE_TTL_MS) { memCacheSet(key, env.d); return env.d; }
    } catch (e) {}
  }
  var res = await fetch(url, { headers: { "Accept": "application/json" } });
  if (!res.ok) throw new Error("HTTP " + res.status + " " + url);
  var text = await res.text();
  var data = JSON.parse(text);
  memCacheSet(key, data);
  lsSet(key, JSON.stringify({ t: Date.now(), d: data }));
  return data;
}

// ---------------- crypto-js lazy load ----------------
function ensureCryptoJs() {
  return new Promise(function (resolve) {
    if (window.CryptoJS) return resolve(window.CryptoJS);
    var s = document.createElement("script");
    s.src = CRYPTOJS_CDN;
    var done = false;
    var finish = function () { if (!done) { done = true; resolve(window.CryptoJS || null); } };
    s.onload = finish;
    s.onerror = finish;
    setTimeout(finish, 8000); // fail-soft: proceed without CryptoJS
    (document.head || document.documentElement).appendChild(s);
  });
}

// ---------------- Nuvio runtime shim ----------------
// Mirrors NuvioTV PluginRuntime bindings so unmodified Nuvio scrapers run.
function makeScraperFactory(code) {
  var docs = [];    // docId -> Document
  var elems = {};   // elementId -> Element
  var docSeq = 0;

  function registerDoc(html) {
    var doc;
    try { doc = new DOMParser().parseFromString(html, "text/html"); }
    catch (e) { doc = new DOMParser().parseFromString("<html><body></body></html>", "text/html"); }
    var id = "d" + (docSeq++);
    docs.push({ id: id, doc: doc });
    if (docs.length > 8) docs.shift(); // mirror the runtime's 8-doc cap
    return id;
  }
  function getDoc(id) { for (var i = 0; i < docs.length; i++) if (docs[i].id === id) return docs[i].doc; return null; }
  function registerElems(docId, list, prefix) {
    var ids = [];
    for (var i = 0; i < list.length; i++) {
      var eid = docId + ":" + prefix + i + ":" + (i ^ list.length);
      elems[eid] = list[i];
      ids.push(eid);
    }
    return ids;
  }
  // querySelectorAll with a :contains("X") fallback (jsoup-compatible selectors)
  function selectIn(root, selector) {
    if (!selector) return [];
    var m = selector.match(/:contains\(\s*["']?([^"')]+)["']?\s*\)/);
    var base = selector;
    if (m) base = selector.replace(/:contains\(\s*["']?[^"')]+["']?\s*\)/, "");
    base = base.trim() || "*";
    var list;
    try { list = Array.prototype.slice.call(root.querySelectorAll(base)); }
    catch (e) { list = Array.prototype.slice.call(root.querySelectorAll("*")); }
    if (m) {
      var needle = m[1].toLowerCase();
      list = list.filter(function (el) { return (el.textContent || "").toLowerCase().indexOf(needle) >= 0; });
    }
    return list;
  }

  var shim = {
    __cheerio_load: function (html) { return registerDoc(String(html == null ? "" : html)); },
    __cheerio_select: function (docId, selector) {
      var doc = getDoc(String(docId || ""));
      if (!doc) return "[]";
      return JSON.stringify(registerElems(String(docId), selectIn(doc, String(selector || "")), "sel"));
    },
    __cheerio_find: function (docId, elementId, selector) {
      var el = elems[String(elementId || "")];
      if (!el) return "[]";
      return JSON.stringify(registerElems(String(docId || ""), selectIn(el, String(selector || "")), "find"));
    },
    __cheerio_text: function (_docId, elementIds) {
      var ids = splitIds(elementIds);
      var texts = [];
      for (var i = 0; i < ids.length; i++) if (elems[ids[i]]) texts.push(elems[ids[i]].textContent || "");
      return texts.join(" ");
    },
    __cheerio_html: function (docId, elementId) {
      if (elementId) { var el = elems[String(elementId)]; return el ? el.innerHTML : ""; }
      var doc = getDoc(String(docId || "")); return doc ? doc.documentElement.outerHTML : "";
    },
    __cheerio_inner_html: function (_docId, elementId) { var el = elems[String(elementId || "")]; return el ? el.innerHTML : ""; },
    __cheerio_attr: function (_docId, elementId, attrName) {
      var el = elems[String(elementId || "")];
      if (!el) return "__UNDEFINED__";
      var v = el.getAttribute(String(attrName || ""));
      return (v == null || v === "") ? "__UNDEFINED__" : v;
    },
    __cheerio_next: function (docId, elementId) {
      var el = elems[String(elementId || "")];
      if (!el || !el.nextElementSibling) return "__NONE__";
      var next = el.nextElementSibling;
      var eid = String(docId || "") + ":next:" + (next.tagName || "x") + Math.random().toString(36).slice(2, 8);
      elems[eid] = next;
      return eid;
    },
    __cheerio_prev: function (docId, elementId) {
      var el = elems[String(elementId || "")];
      if (!el || !el.previousElementSibling) return "__NONE__";
      var prev = el.previousElementSibling;
      var eid = String(docId || "") + ":prev:" + (prev.tagName || "x") + Math.random().toString(36).slice(2, 8);
      elems[eid] = prev;
      return eid;
    },
    __parse_url: function (urlString) {
      // Mirrors NuvioTV parseUrl: JSON string with protocol/host/hostname/port/pathname/search/hash
      try {
        var u = new URL(String(urlString || ""));
        return JSON.stringify({
          protocol: u.protocol,
          host: u.port ? (u.hostname + ":" + u.port) : u.hostname,
          hostname: u.hostname,
          port: u.port || "",
          pathname: u.pathname || "/",
          search: u.search ? u.search : "",
          hash: u.hash ? u.hash : ""
        });
      } catch (e) {
        return JSON.stringify({ protocol: "", host: "", hostname: "", port: "", pathname: "/", search: "", hash: "" });
      }
    }
  };
  function splitIds(v) {
    if (Array.isArray(v)) return v.map(String);
    return String(v || "").replace(/[\[\]"]/g, "").split(",").filter(function (s) { return s.length > 0; });
  }

  // cheerio global, mirroring NuvioTV's polyfill (built on the __cheerio_*
  // bindings above): cheerio.load(html) -> $ ; $(sel) -> wrapper with
  // each/find/text/html/attr/first/get/map/eq/length. Some scrapers use the
  // global, others require('cheerio') — both land here.
  // Register raw DOM elements under fresh ids and return a wrapper over them.
  function registerDomElems(docId, list, prefix) {
    var ids = [];
    for (var i = 0; i < list.length; i++) {
      var eid = docId + ":" + prefix + i + ":" + Math.random().toString(36).slice(2, 8);
      elems[eid] = list[i];
      ids.push(eid);
    }
    return wrapIds(docId, ids);
  }
  function wrapIds(docId, ids) {
    var wrapper = {
      _docId: docId, _elementIds: ids, length: ids.length,
      each: function (cb) { for (var i = 0; i < ids.length; i++) cb.call(wrapIds(docId, [ids[i]]), i, wrapIds(docId, [ids[i]])); return wrapper; },
      find: function (sel) {
        var all = [];
        for (var i = 0; i < ids.length; i++) {
          all = all.concat(JSON.parse(shim.__cheerio_find(docId, ids[i], sel)));
        }
        return wrapIds(docId, all);
      },
      text: function () { return ids.length ? shim.__cheerio_text(docId, ids.join(",")) : ""; },
      html: function () { return ids.length ? shim.__cheerio_inner_html(docId, ids[0]) : ""; },
      attr: function (name) {
        if (!ids.length) return undefined;
        var v = shim.__cheerio_attr(docId, ids[0], name);
        return v === "__UNDEFINED__" ? undefined : v;
      },
      first: function () { return wrapIds(docId, ids.slice(0, 1)); },
      last: function () { return wrapIds(docId, ids.slice(-1)); },
      get: function (i) { return ids[i] != null ? wrapIds(docId, [ids[i]]) : undefined; },
      eq: function (i) { return wrapIds(docId, ids.slice(i, i + 1)); },
      slice: function (a, b) { return wrapIds(docId, ids.slice(a, b)); },
      filter: function (fn) {
        var kept = [];
        for (var i = 0; i < ids.length; i++) {
          if (fn.call(wrapIds(docId, [ids[i]]), i)) kept.push(ids[i]);
        }
        return wrapIds(docId, kept);
      },
      next: function () {
        if (!ids.length) return wrapIds(docId, []);
        var v = shim.__cheerio_next(docId, ids[0]);
        return v === "__NONE__" ? wrapIds(docId, []) : wrapIds(docId, [v]);
      },
      prev: function () {
        if (!ids.length) return wrapIds(docId, []);
        var v = shim.__cheerio_prev(docId, ids[0]);
        return v === "__NONE__" ? wrapIds(docId, []) : wrapIds(docId, [v]);
      },
      children: function (sel) {
        var all = [];
        for (var i = 0; i < ids.length; i++) {
          var el = elems[ids[i]];
          if (!el || !el.children) continue;
          for (var j = 0; j < el.children.length; j++) {
            var c = el.children[j];
            if (!sel || (c.matches && c.matches(sel))) all.push(c);
          }
        }
        return registerDomElems(docId, all, "child");
      },
      parent: function () {
        var all = [];
        for (var i = 0; i < ids.length; i++) {
          var el = elems[ids[i]];
          if (el && el.parentElement) all.push(el.parentElement);
        }
        return registerDomElems(docId, all, "parent");
      },
      closest: function (sel) {
        var all = [];
        for (var i = 0; i < ids.length; i++) {
          var el = elems[ids[i]];
          while (el) {
            if (el.matches && el.matches(sel)) { all.push(el); break; }
            el = el.parentElement;
          }
        }
        return registerDomElems(docId, all, "closest");
      },
      contents: function () {
        var all = [];
        for (var i = 0; i < ids.length; i++) {
          var el = elems[ids[i]];
          if (!el || !el.childNodes) continue;
          for (var j = 0; j < el.childNodes.length; j++) {
            if (el.childNodes[j].nodeType === 1) all.push(el.childNodes[j]);
          }
        }
        return registerDomElems(docId, all, "contents");
      },
      val: function () { return this.attr("value"); },
      prop: function (name) { return this.attr(name); },
      hasClass: function (name) {
        if (!ids.length) return false;
        var el = elems[ids[0]];
        return !!(el && el.classList && el.classList.contains(name));
      },
      map: function (fn) {
        var out = [];
        // jQuery-ish map: callback(index, elementWrapper) with this=elementWrapper
        for (var i = 0; i < ids.length; i++) {
          var w = wrapIds(docId, [ids[i]]);
          out.push(fn.call(w, i, w));
        }
        // the mapped collection keeps .get/.eq/.first/.last; get() with no
        // argument returns the whole collection (jQuery behavior)
        out.get = function (i) { return i == null ? out.slice() : out[i]; };
        out.eq = function (i) { return out[i]; };
        out.first = function () { return out[0]; };
        out.last = function () { return out[out.length - 1]; };
        return out;
      },
      toArray: function () { return ids.map(function (id) { return wrapIds(docId, [id]); }); }
    };
    return wrapper;
  }
  var cheerio = {
    load: function (html) {
      var docId = shim.__cheerio_load(String(html == null ? "" : html));
      var $ = function (selector, context) {
        if (selector && selector._elementIds) return selector; // $(wrapper)
        if (context && context._elementIds && context._elementIds.length) {
          var all = [];
          for (var i = 0; i < context._elementIds.length; i++) {
            all = all.concat(JSON.parse(shim.__cheerio_find(docId, context._elementIds[i], selector)));
          }
          return wrapIds(docId, all);
        }
        return wrapIds(docId, JSON.parse(shim.__cheerio_select(docId, String(selector || ""))));
      };
      $.html = function (el) {
        if (el && el._elementIds && el._elementIds.length) return shim.__cheerio_html(docId, el._elementIds[0]);
        return shim.__cheerio_html(docId, "");
      };
      return $;
    }
  };

  // Build the factory with the canonical parameter order that runScraperWithShim
  // passes arguments in: module, exports, require, console, __native_fetch,
  // __get_scraper_id, __get_scraper_settings, __get_tmdb_api_key, __get_call_args,
  // then the cheerio/URL bindings in shim-object order.
  var names = [
    "module", "exports", "require", "console", "cheerio",
    "__native_fetch", "__get_scraper_id", "__get_scraper_settings",
    "__get_tmdb_api_key", "__get_call_args"
  ].concat(Object.keys(shim));
  var body = code + "\n;return (typeof module !== 'undefined' && module.exports && typeof module.exports.getStreams === 'function') ? module.exports.getStreams : (typeof getStreams === 'function' ? getStreams : null);";
  var factory;
  try { factory = new Function(names.join(","), body); }
  catch (e) { return null; }
  return { factory: factory, shim: shim, cheerio: cheerio };
}

// ---------------- repo / manifest handling ----------------
function getRepos() {
  var repos = SEED_REPOS.slice();
  var extra = lsGet(REPOS_LS_KEY);
  if (extra) {
    try {
      var parsed = JSON.parse(extra);
      if (Array.isArray(parsed)) {
        for (var i = 0; i < parsed.length; i++) {
          var r = parsed[i];
          if (r && typeof r.url === "string" && /^https?:\/\//.test(r.url)) {
            repos.push({ name: r.name || r.url, url: r.url });
          }
        }
      }
    } catch (e) {}
  }
  return repos;
}

async function loadManifest(repoUrl) {
  var m = await cachedJson(repoUrl);
  if (!m || !Array.isArray(m.scrapers)) return null; // Nuvio manifest shape only
  return m;
}

async function loadScraperCode(repoUrl, filename) {
  var base = repoUrl.replace(/\/manifest\.json.*$/, "/");
  var url = base + String(filename || "").replace(/^\/+/, "");
  var key = CACHE_PREFIX + "code_" + url;
  var mem = memCacheGet(key);
  if (mem !== null) return mem;
  var raw = lsGet(key);
  if (raw != null) {
    try {
      var env = JSON.parse(raw);
      if (env && Date.now() - env.t < CACHE_TTL_MS) { memCacheSet(key, env.d); return env.d; }
    } catch (e) {}
  }
  var res = await fetch(url);
  if (!res.ok) throw new Error("HTTP " + res.status + " " + url);
  var code = await res.text();
  memCacheSet(key, code);
  lsSet(key, JSON.stringify({ t: Date.now(), d: code }));
  return code;
}

// ---------------- result mapping ----------------
function qualityOf(s) {
  var q = s.quality;
  if (typeof q === "string" && q) {
    var m = q.match(/(\d{3,4})\s*p/i);
    if (m) return m[1] + "p";
    if (/^\d{3,4}$/.test(q)) return q + "p";
    return q;
  }
  if (typeof s.qualityValue === "number" && s.qualityValue >= 240) return s.qualityValue + "p";
  return undefined;
}

function mapStreams(list, scraper) {
  var out = [];
  for (var i = 0; i < list.length; i++) {
    var s = list[i] || {};
    var url = s.url || s.externalUrl || null;
    if (!url && s.ytId) url = "https://www.youtube.com/watch?v=" + s.ytId;
    if (!url && s.infoHash) url = "magnet:?xt=urn:btih:" + s.infoHash;
    if (!url) continue;
    var subs = [];
    if (Array.isArray(s.subtitles)) {
      for (var j = 0; j < s.subtitles.length; j++) {
        var sub = s.subtitles[j] || {};
        if (sub.url) subs.push({ url: sub.url, language: sub.language || sub.lang || sub.name || "" });
      }
    }
    out.push({
      url: url,
      title: s.title || (scraper.name + " stream"),
      quality: qualityOf(s),
      headers: (s.headers && typeof s.headers === "object") ? s.headers : {},
      subtitles: subs,
      name: s.name || scraper.name || "Nuvio"
    });
  }
  return out;
}

// ---------------- main ----------------
async function getStreams(tmdbId, type, season, episode, title, year) {
  var mediaType = (type === "series" || type === "tv") ? "tv" : "movie";
  var repos = getRepos();
  var deadline = Date.now() + TOTAL_BUDGET_MS;
  var out = [];
  var seenScraperIds = {};
  var seenUrls = {};
  var scraperCount = 0;

  for (var ri = 0; ri < repos.length; ri++) {
    if (Date.now() > deadline || scraperCount >= MAX_SCRAPERS_PER_CALL) break;
    var repo = repos[ri];
    try {
      var manifest = await loadManifest(repo.url);
      if (!manifest) continue;
      for (var si = 0; si < manifest.scrapers.length; si++) {
        if (Date.now() > deadline || scraperCount >= MAX_SCRAPERS_PER_CALL) break;
        var scr = manifest.scrapers[si] || {};
        if (!scr.id || !scr.filename) continue;
        if (scr.enabled === false) continue;
        if (Array.isArray(scr.supportedTypes) && scr.supportedTypes.length &&
            scr.supportedTypes.indexOf(mediaType) < 0) continue;
        if (seenScraperIds[scr.id]) continue;
        seenScraperIds[scr.id] = 1;
        scraperCount++;
        try {
          var code = await loadScraperCode(repo.url, scr.filename);
          var streams = await runScraperWithShim(code, scr, tmdbId, mediaType, season, episode);
          var mapped = mapStreams(streams, { name: scr.name || scr.id });
          for (var mi = 0; mi < mapped.length; mi++) {
            if (out.length >= MAX_OUTPUT_STREAMS) break;
            var u = mapped[mi].url;
            if (seenUrls[u]) continue;
            seenUrls[u] = 1;
            out.push(mapped[mi]);
          }
          nuvioLog(scr.id, "->", mapped.length, "streams");
        } catch (e) {
          nuvioLog("scraper", scr.id, "failed:", e && e.message ? e.message : e);
          if (e && e.stack) nuvioLog(e.stack.split("\n").slice(0, 4).join(" | "));
        }
      }
    } catch (e) {
      nuvioLog("repo", repo.name || repo.url, "failed:", e && e.message ? e.message : e);
    }
  }
  return out;
}

// runScraper with the shim wired (thin wrapper so the factory gets all args)
async function runScraperWithShim(code, scraper, tmdbId, mediaType, season, episode) {
  var built = makeScraperFactory(code);
  if (!built) return [];
  var shim = built.shim;
  var module_ = { exports: {} };
  await ensureCryptoJs();
  var getStreams = built.factory(
    module_, module_.exports,
    function require(name) {
      var n = String(name);
      if (n === "cheerio" || n === "cheerio-without-node-native" || n === "react-native-cheerio") {
        // same cheerio object the global uses (built.closure reaches it via factory scope)
        return built.cheerio;
      }
      if (n.indexOf("crypto") >= 0) return window.CryptoJS || { __stub: true };
      return {};
    },
    console,
    built.cheerio,
    function __native_fetch(url, opts) { return fetch(url, opts); },
    function __get_scraper_id() { return scraper.id; },
    function __get_scraper_settings() { return "{}"; },
    function __get_tmdb_api_key() { return TMDB_API_KEY; },
    function __get_call_args() { return JSON.stringify({ tmdbId: String(tmdbId), mediaType: mediaType, season: season == null ? null : season, episode: episode == null ? null : episode }); },
    shim.__cheerio_load, shim.__cheerio_select, shim.__cheerio_find, shim.__cheerio_text,
    shim.__cheerio_html, shim.__cheerio_inner_html, shim.__cheerio_attr,
    shim.__cheerio_next, shim.__cheerio_prev, shim.__parse_url
  );
  if (typeof getStreams !== "function") return [];
  var result = await Promise.race([
    Promise.resolve(getStreams(String(tmdbId), mediaType, season == null ? null : season, episode == null ? null : episode)),
    new Promise(function (resolve) { setTimeout(function () { resolve(null); }, SCRAPER_TIMEOUT_MS); })
  ]);
  return Array.isArray(result) ? result : [];
}

// Cahaya's JsScraperRunner evals this file via __loadProvider, which reads
// module.exports; the Node smoke harness calls getStreams directly. Guard
// both contexts.
if (typeof module !== "undefined" && module && typeof module.exports === "object") {
  module.exports.getStreams = getStreams;
}

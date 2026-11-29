package org.koitharu.kotatsu.parsers.site.ar

import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.koitharu.kotatsu.parsers.exception.ContentUnavailableException

/** Uses the site's public, same-origin client, not a guessed future cipher. */
internal object DilarWebClient {

    /** Hook the same response parsers used by Dilar's reader before its scripts run. */
    fun buildReaderCaptureScript(releaseId: String, requestId: String): String = """
        (() => {
          const key = ${JSONObject.quote("__dilarPages_$requestId")};
          const wanted = ${JSONObject.quote(releaseId)};
          let release = null;
          const capture = function(result) {
            if (!result || typeof result !== 'object') return;
            if (String(result.id) === wanted) {
              release = {
                storage_key: result.storage_key || (release && release.storage_key),
                media_token: result.media_token || (release && release.media_token)
              };
            }
            const storageKey = result.storage_key || (release && release.storage_key);
            if (release && storageKey && Array.isArray(result.pages) && result.pages.length) {
              const payload = JSON.stringify({
                storage_key: storageKey,
                media_token: result.media_token || release.media_token,
                pages: result.pages
              });
              try { window.top[key] = payload; } catch (_) { window[key] = payload; }
            }
          };
          const parse = JSON.parse;
          JSON.parse = function() {
            const result = parse.apply(this, arguments);
            capture(result);
            return result;
          };
          if (window.Response && Response.prototype.json) {
            const responseJson = Response.prototype.json;
            Response.prototype.json = async function() {
              const result = await responseJson.apply(this, arguments);
              capture(result);
              return result;
            };
          }
        })();
    """.trimIndent()

    /**
     * Prefer the decrypted response captured from the site's own client. When the site
     * decrypts in a way the hooks cannot see, fall back to the page images the reader has
     * rendered (the same https://dilar.tube/uploads/releases/... URLs the site uses). The DOM
     * result is only returned once the image count has stayed the same for two polls.
     */
    fun buildReaderPollScript(requestId: String): String = """
        (function() {
          const key = ${JSONObject.quote("__dilarPages_$requestId")};
          if (window[key]) return window[key];
          try {
            const urlOf = function(img) {
              return img.currentSrc || img.getAttribute('src') || img.getAttribute('data-src') || '';
            };
            const imgs = Array.from(document.querySelectorAll('img'))
              .map(urlOf)
              .filter(function(u) { return u.indexOf('/uploads/releases/') !== -1 && u.indexOf('http') === 0; });
            const state = window[key + '_dom'] || (window[key + '_dom'] = {count: -1, stable: 0, logged: false});
            if (!state.logged && document.querySelectorAll('img').length > 0) {
              state.logged = true;
              const all = Array.from(document.querySelectorAll('img')).map(urlOf);
              console.log('DILARDIAG dom imgs=' + all.length + ' releases=' + imgs.length +
                ' blob=' + all.filter(function(u) { return u.indexOf('blob:') === 0; }).length +
                ' data=' + all.filter(function(u) { return u.indexOf('data:') === 0; }).length +
                ' canvas=' + document.querySelectorAll('canvas').length +
                ' sample=' + (imgs[0] || all[0] || '').split('?')[0]);
            }
            if (imgs.length === 0) { state.count = -1; state.stable = 0; return null; }
            if (imgs.length === state.count) state.stable++; else { state.count = imgs.length; state.stable = 0; }
            if (state.stable < 2) return null;
            const seen = {};
            const pages = [];
            imgs.forEach(function(u) {
              if (seen[u]) return;
              seen[u] = true;
              pages.push({url: u, order: pages.length});
            });
            return JSON.stringify({pages: pages});
          } catch (e) {
            return null;
          }
        })()
    """.trimIndent()

    fun parseCapturedResult(raw: String?, url: String): JSONObject {
        if (!url.contains("/reader/")) {
            throw ContentUnavailableException("Dilar chapter capture must run on the site's reader page")
        }
        if (raw.isNullOrBlank() || raw == "null") {
            throw ContentUnavailableException(
                "Dilar's reader did not return chapter images. Update Android System WebView and refresh the chapter list.",
            )
        }
        val value = runCatching { JSONObject("{\"value\":$raw}").getString("value") }
            .getOrElse {
                throw ContentUnavailableException("Dilar returned an invalid chapter page list")
            }
        val result = runCatching { JSONObject(value) }
            .getOrElse {
                throw ContentUnavailableException("Dilar returned an invalid chapter page list")
            }
        if (result.optJSONArray("pages")?.length() == 0 || !result.has("pages")) {
            throw ContentUnavailableException("Dilar's reader did not return any chapter images")
        }
        if (result.has("epk") && result.has("ct")) {
            throw ContentUnavailableException("Dilar's reader returned encrypted chapter data instead of images")
        }
        return result
    }

    fun buildScript(baseUrl: String, url: String, clientToken: String, freePass: String?, requestId: String): String = """
        (function() {
          const key = ${JSONObject.quote("__dilarRequest_$requestId")};
          let state = window[key];
          // The host may poll just as navigation commits, before module tags
          // are parsed. Wait for the real page rather than caching that race.
          if (!state && document.querySelectorAll('script[type="module"][src]').length === 0) return null;
          if (!state) {
            state = window[key] = {done: false};
            (async function() {
              const base = new URL(${JSONObject.quote(baseUrl)});
              const target = new URL(${JSONObject.quote(url)});
              if (location.origin !== base.origin || target.origin !== base.origin ||
                  !target.pathname.startsWith('/api/chapters/')) {
                throw new Error('Unexpected Dilar request origin');
              }
              // Discover fresh entry URLs from the loaded website, never pin a
              // minified export name or an asset hash. Importing an already
              // loaded ES module reuses its authenticated session/interceptors.
              const entries = Array.from(document.querySelectorAll('script[type="module"][src]'))
                .map(function(node) { return new URL(node.getAttribute('src'), base); })
                .filter(function(entry) { return entry.origin === base.origin; })
                .reverse().slice(0, 8);
              let get = null;
              for (const entry of entries) {
                let module;
                try { module = await import(entry.href); } catch (_) { continue; }
                get = Object.values(module).find(function(value) {
                  return typeof value === 'function' &&
                    /\bmethod\s*:\s*["']GET["']/.test(Function.prototype.toString.call(value));
                });
                if (get) break;
              }
              if (!get) throw new Error('Current Dilar client API was not found');
              const headers = {'X-Client-Token': ${JSONObject.quote(clientToken)}};
              const pass = ${freePass?.let(JSONObject::quote) ?: "null"};
              if (pass) headers['X-Unlock-Free-Chapter'] = pass;
              const controller = new AbortController();
              const timer = setTimeout(function() { controller.abort(); }, 10000);
              try {
                // The current client supplies crypto capabilities, ECDH and
                // authentication, and verifies the response tag itself.
                const data = await get(target.pathname.substring(4) + target.search,
                  {headers: headers, signal: controller.signal, timeout: 10000});
                if (!data || typeof data !== 'object' || Array.isArray(data) ||
                    ('epk' in data && 'ct' in data) || !Array.isArray(data.pages)) {
                  throw new Error('Current Dilar client could not open the chapter');
                }
                state.result = {data: data};
              } finally { clearTimeout(timer); }
            })().catch(function(error) {
              const status = Number(error.status || (error.response && error.response.status) || 0);
              // Do not send credentials or arbitrary site error text into logs.
              state.result = {error: 'Dilar website client could not load this chapter', status: status};
            }).finally(function() { state.done = true; });
          }
          // evaluateJavascript does not await promises. The host polls this
          // synchronous result; it also imposes an overall timeout.
          return state.done ? JSON.stringify(state.result) : null;
        })()
    """.trimIndent()

    fun parseResult(raw: String?, url: String): JSONObject {
        if (raw.isNullOrBlank() || raw == "null") {
            throw ContentUnavailableException("Dilar website client timed out; update Android System WebView or retry")
        }
        // Android's evaluateJavascript JSON-encodes the returned string.
        val result = JSONObject(JSONObject("{\"value\":$raw}").getString("value"))
        if (result.has("error")) {
            val status = result.optInt("status")
            if (status in 400..599) throw HttpStatusException("Dilar browser request rejected", status, url)
            throw ContentUnavailableException("Dilar website client could not load this chapter; browser verification or a source update may be required")
        }
        val data = result.optJSONObject("data")
        if (data == null || (data.has("epk") && data.has("ct")) || data.optJSONArray("pages") == null) {
            throw ContentUnavailableException("Dilar website client did not return a decrypted chapter")
        }
        return data
    }
}

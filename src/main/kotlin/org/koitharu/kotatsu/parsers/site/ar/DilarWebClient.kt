package org.koitharu.kotatsu.parsers.site.ar

import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.koitharu.kotatsu.parsers.exception.ContentUnavailableException
import okhttp3.HttpUrl.Companion.toHttpUrl

internal class DilarChapterUnlockRequired(val readerUrl: String) :
    java.io.IOException("يطلب مصدر Dilar إكمال خطوة فتح هذا الفصل أولًا.")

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
            const id = result.id == null ? (result.release_id == null ? result.releaseId : result.release_id) : result.id;
            if (id != null && String(id) !== wanted) return;
            if (id != null) {
              release = {
                storage_key: result.storage_key || (release && release.storage_key),
                media_token: result.media_token || (release && release.media_token),
                init_team_id: result.init_team_id || (result.teams && result.teams[0] && result.teams[0].id) || (release && release.init_team_id)
              };
              if (release.storage_key) window[key + '_storageKey'] = release.storage_key;
            } else if (!release || !result.storage_key || result.storage_key !== release.storage_key) {
              return;
            }
            const storageKey = result.storage_key || (release && release.storage_key);
            // Protected canvas assets are not ordinary images. The rendered
            // reader supplies its supported fallback URLs separately.
            if (result.assets_enc || result.scheme2 || (result.scheme && result.scheme.id === 2)) return;
            if (release && storageKey && Array.isArray(result.pages) && result.pages.length &&
                result.pages.every(function(page) { return page && typeof page.url === 'string' && page.url && !page.scramble && !page.s2; })) {
              const payload = JSON.stringify({
                storage_key: storageKey,
                media_token: result.media_token || release.media_token,
                init_team_id: release.init_team_id,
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
     * decrypts in a way the hooks cannot see, fall back to the page images the reader renders
     * (URLs under /uploads/releases/, often relative, often lazy). Each poll scrolls the last
     * image into view so lazy pages load, then returns when the number of distinct pages
     * reaches the reader's "n / total" counter, or the list has stopped growing for a while.
     */
    fun buildReaderPollScript(requestId: String): String = """
        (function() {
          const key = ${JSONObject.quote("__dilarPages_$requestId")};
          if (window[key]) return window[key];
          try {
            // /r/<release> is the site's ShortenerCheck route, not an image
            // reader. Give its automatic redirect a short grace period, then
            // hand the official unlock step to the user instead of waiting
            // thirty seconds for images that the server has not authorized.
            if (/^\/r\/[^/]+\/?${'$'}/.test(location.pathname)) {
              const started = window[key + '_unlockStarted'] || (window[key + '_unlockStarted'] = Date.now());
              if (Date.now() - started >= 3000) return JSON.stringify({requires_unlock: true});
              return null;
            }
            // The reader renders protected pages as canvases. Its parent React
            // component already holds the complete ordered page list, including
            // its actual canvas source and decoder. Read those rendered props rather than waiting for img/src
            // nodes that will never exist or scrolling through every canvas.
            const releaseUrl = function(raw) {
              if (typeof raw !== 'string' || !raw) return null;
              try {
                const u = new URL(raw, location.href);
                return u.protocol === 'https:' && u.origin === location.origin &&
                  u.pathname.indexOf('/uploads/releases/') === 0 &&
                  (!window[key + '_storageKey'] || u.pathname.indexOf('/' + window[key + '_storageKey'] + '/') !== -1) ? u.href : null;
              } catch (_) { return null; }
            };
            const roots = Array.from(document.querySelectorAll('canvas[role="img"], img'));
            for (const node of roots) {
              const fiberKey = Object.keys(node).find(function(k) { return k.indexOf('__reactFiber' + '${'$'}') === 0; });
              let fiber = fiberKey && node[fiberKey];
              for (let depth = 0; fiber && depth < 40; depth++, fiber = fiber.return) {
                const props = fiber.memoizedProps;
                if (!props || !Array.isArray(props.pages) || !props.pages.length) continue;
                const pages = props.pages.map(function(page, index) {
                  if (!page || typeof page !== 'object') return null;
                  const url = releaseUrl(page.scramble ? page.src : (page.fallbackSrc || page.src));
                  return url ? {url: url, order: index} : null;
                });
                if (pages.every(function(page) { return page !== null; })) {
                  if (props.pages.some(function(page) { return !!page.scramble; })) {
                    // hq/fallbackSrc may be denied while the real canvas source is
                    // available. Use the same tile order as the authorized reader.
                    // No image downloads or decoder keys are returned here.
                    if (!props.scheme2Key || typeof props.scheme2Key.orderFor !== 'function') continue;
                    const signature = pages.map(function(page) { return page.url; }).join('|');
                    let pending = window[key + '_tiles'];
                    if (!pending || pending.signature !== signature) {
                      pending = window[key + '_tiles'] = {signature: signature, result: null};
                      Promise.all(props.pages.map(function(page, index) {
                        if (!page.scramble) return Promise.resolve(pages[index]);
                        return Promise.resolve(props.scheme2Key.orderFor(page.filename, page.scramble)).then(function(order) {
                          const s = page.scramble;
                          if (!Array.isArray(order) || order.length !== s.c * s.r) throw new Error('Invalid tile order');
                          return {url: pages[index].url, order: index, tiles: {c:s.c, r:s.r, tw:s.tw, th:s.th, order:order}};
                        });
                      })).then(function(result) { pending.result = JSON.stringify({pages: result}); })
                        .catch(function() { pending.result = JSON.stringify({error:'unsupported_page_layout'}); });
                    }
                    return pending.result;
                  }
                  return JSON.stringify({pages: pages});
                }
              }
            }
            const urlOf = function(img) {
              const raw = img.currentSrc || img.getAttribute('src') || img.getAttribute('data-src') || '';
              try { return new URL(raw, location.href).href; } catch (_) { return ''; }
            };
            const els = Array.from(document.querySelectorAll('img')).filter(function(img) {
              return releaseUrl(urlOf(img)) !== null;
            });
            const state = window[key + '_dom'] || (window[key + '_dom'] = {count: -1, stable: 0, logged: 0});
            const urls = [];
            const seen = {};
            const bases = {};
            els.forEach(function(img) {
              const u = urlOf(img);
              if (!u || seen[u]) return;
              seen[u] = true;
              urls.push(u);
              const name = u.split('?')[0].split('/').pop().replace(/\.[a-z0-9]+${'$'}/i, '').replace(/_part\d+${'$'}/i, '');
              bases[name] = true;
            });
            let total = 0;
            const counter = (document.body ? document.body.innerText : '').match(/(\d+)\s*\/\s*(\d+)/g) || [];
            counter.forEach(function(c) {
              const n = parseInt(c.split('/')[1], 10);
              if (n > total && n < 500) total = n;
            });
            if (state.logged < 3 && els.length > 0) {
              state.logged++;
              console.log('DILARDIAG dom poll imgs=' + document.querySelectorAll('img').length +
                ' releases=' + urls.length + ' distinct=' + Object.keys(bases).length + ' total=' + total +
                ' sample=' + (urls[0] || '').split('?')[0]);
            }
            // Load more lazy pages: bring the last known page into view and push every scroller down.
            if (els.length > 0) {
              try { els[els.length - 1].scrollIntoView({block: 'end'}); } catch (_) {}
            }
            try { window.scrollTo(0, document.documentElement.scrollHeight); } catch (_) {}
            Array.from(document.querySelectorAll('*')).forEach(function(el) {
              if (el.scrollHeight > el.clientHeight + 200 && el.clientHeight > 100) {
                const overflow = getComputedStyle(el).overflowY;
                if (overflow === 'auto' || overflow === 'scroll') el.scrollTop = el.scrollHeight;
              }
            });
            if (urls.length === 0) { state.count = -1; state.stable = 0; return null; }
            if (urls.length === state.count) state.stable++; else { state.count = urls.length; state.stable = 0; }
            // The counter counts split pieces (X_part1, X_part2) separately, so compare unique URLs.
            const complete = total > 0 && urls.length >= total;
            if (total > 0 ? !complete : state.stable < 2) return null;
            return JSON.stringify({pages: urls.map(function(u, i) { return {url: u, order: i}; })});
          } catch (e) {
            return null;
          }
        })()
    """.trimIndent()

    /**
     * Runs in an empty same-origin browser document: fetch every listed image with the
     * browser's own network stack and cookies (4 at a time) and hand them back as data URLs keyed
     * by URL. Polled until done.
     */
    fun buildImageBatchScript(urls: List<String>, requestId: String = java.util.UUID.randomUUID().toString()): String = """
        (function() {
          const key = ${JSONObject.quote("__dilarBatch_$requestId")};
          let state = window[key];
          if (!state) {
            state = window[key] = {done: false, out: {}};
            const urls = ${org.json.JSONArray(urls)};
            let next = 0;
            const worker = function() {
              if (next >= urls.length) return Promise.resolve();
              const u = urls[next++];
              return fetch(u, {credentials: 'include', referrer: location.origin + '/'})
                .then(function(r) {
                  if (!r.ok) throw new Error('status ' + r.status);
                  return r.blob();
                })
                .then(function(b) {
                  return new Promise(function(resolve, reject) {
                    const reader = new FileReader();
                    reader.onload = function() { resolve(reader.result); };
                    reader.onerror = function() { reject(new Error('read failed')); };
                    reader.readAsDataURL(b);
                  });
                })
                .then(function(d) { state.out[u] = d; })
                .catch(function(e) { state.out[u] = null; })
                .then(worker);
            };
            Promise.all([worker(), worker(), worker(), worker()]).then(function() { state.done = true; });
          }
          return state.done ? JSON.stringify(state.out) : null;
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
        if (result.optBoolean("requires_unlock")) {
            val reader = url.toHttpUrl()
            val release = reader.queryParameter("release")
                ?.takeIf { it.matches(Regex("[A-Za-z0-9_-]+")) }
                ?: throw ContentUnavailableException("حدّث قائمة فصول Dilar لفتح هذا الفصل.")
            throw DilarChapterUnlockRequired(reader.newBuilder().encodedPath("/r/$release")
                .query(null).fragment(null).build().toString())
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

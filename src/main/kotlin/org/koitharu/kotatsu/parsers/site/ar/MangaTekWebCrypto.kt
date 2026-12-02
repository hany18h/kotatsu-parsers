package org.koitharu.kotatsu.parsers.site.ar

import org.json.JSONObject

/**
 * Run only the current public reader's own client code. Local crypto modes
 * ("proof", "pages") shadow timers and fetch so the copy cannot send requests
 * or start UI. The "turnstile" mode is the one exception: it runs the site's
 * own verification helper exactly as the public reader does for a normal
 * visitor, so it needs the real window, document, timers and fetch.
 */
internal object MangaTekWebCrypto {
    fun buildScript(moduleSource: String, input: JSONObject, requestId: String): String {
        require(moduleSource.length in 1..300_000) { "Unexpected MangaTek client size" }
        var source = moduleSource.removePrefix("\uFEFF").trimStart()
        while (source.startsWith("import{") || source.startsWith("import\"") ||
            source.startsWith("import'") || source.startsWith("import ")) {
            val end = source.indexOf(';')
            require(end in 1..10_000) { "Unexpected MangaTek module import" }
            source = source.substring(end + 1).trimStart()
        }
        source = source.replace(Regex("export\\s*\\{[^}]*\\}\\s*;?\\s*$"), "")
        val functions = Regex("async function ([A-Za-z_$][A-Za-z0-9_$]*)\\(").findAll(source)
            .map { it.groupValues[1] }.distinct().toList()
        require(functions.isNotEmpty()) { "MangaTek client crypto was not found" }
        return """
            (function() {
              const stateKey = ${JSONObject.quote("__mangaTekCrypto_$requestId")};
              let state = window[stateKey];
              if (!state) {
                state = window[stateKey] = {done:false};
                (async function() {
                  if (!window.crypto || !crypto.subtle || typeof WebAssembly === 'undefined')
                    throw new Error('Web crypto unavailable');
                  const input = ${input};
                  // The fetched module is the website's own public ChapterImageViewer.
                  // Imported React/fingerprint functions are not called. Timers and
                  // fetch are shadowed so this copy cannot send requests or start UI.
                  const factory = function(window,setInterval,setTimeout,clearTimeout,fetch) {
                    $source
                    return [${functions.joinToString(",")}];
                  };
                  const noop = function(){return 0;};
                  const noNetwork = function(){throw new Error('Network disabled in crypto bridge');};
                  const interactive = input.mode === 'turnstile';
                  // Use Turnstile's supported interaction-only appearance. The
                  // host keeps a real attached surface, and opens a dialog only
                  // if the widget actually requests visitor interaction.
                  const widgetWindow = interactive ? new Proxy(window, {get:function(target, name) {
                    const value = Reflect.get(target, name, target);
                    if (name !== 'turnstile' || !value) return typeof value === 'function' ? value.bind(target) : value;
                    return new Proxy(value, {get:function(api, method) {
                      if (method !== 'render') {
                        const fn = Reflect.get(api, method, api);
                        return typeof fn === 'function' ? fn.bind(api) : fn;
                      }
                      return function(container, options) {
                        const node = typeof container === 'string' ? document.querySelector(container) : container;
                        if (node && node.parentElement) {
                          let root = node;
                          while (root.parentElement && root.parentElement !== document.body) root = root.parentElement;
                          // Replace the website helper's backdrop with the app's
                          // own host; retain the actual widget and all callbacks.
                          if (root !== node && root.parentElement === document.body) {
                            document.body.appendChild(node);
                            root.remove();
                          }
                          Object.assign(node.style, {position:'fixed',bottom:'16px',right:'16px',maxWidth:'100%'});
                        }
                        const before = options['before-interactive-callback'];
                        const after = options['after-interactive-callback'];
                        return api.render(container, Object.assign({}, options, {
                          appearance:'interaction-only',
                          'before-interactive-callback':function() {
                            window.__kotatsuVerificationNeedsInteraction = true;
                            if (before) before.apply(this, arguments);
                          },
                          'after-interactive-callback':function() {
                            window.__kotatsuVerificationNeedsInteraction = false;
                            if (after) after.apply(this, arguments);
                          }
                        }));
                      };
                    }});
                  }}) : window;
                  // Turnstile mode runs the site's own verification widget for a
                  // chapter that demands it, like the public reader itself; it
                  // needs the real window/document, timers and fetch to do so.
                  const functions = interactive
                    ? factory(widgetWindow, window.setInterval.bind(window), window.setTimeout.bind(window), window.clearTimeout.bind(window), window.fetch.bind(window))
                    : factory({setInterval:noop,setTimeout:noop,clearTimeout:noop},noop,noop,noop,noNetwork);
                  if (input.mode === 'proof') {
                    // Identify a pure two-argument proof helper by its result, not
                    // a rotating minified name. Current clients can compute the
                    // proof directly with WebCrypto. Exclude loops, decoders and
                    // network helpers; only a 64-hex result qualifies as a proof.
                    for (const fn of functions) {
                      const body = Function.prototype.toString.call(fn);
                      if (fn.length !== 2 || /\b(?:for|while)\s*\(|TextDecoder|\bfetch\b/.test(body)) continue;
                      const sample = await fn('mangapeak-probe',1);
                      if (typeof sample === 'string' && /^[a-f0-9]{64}$/i.test(sample)) {
                        const proof = await fn(input.token,input.chapterId);
                        if (typeof proof === 'string' && /^[a-f0-9]{64}$/i.test(proof)) {
                          state.result = {proof:proof}; return;
                        }
                      }
                    }
                    throw new Error('Proof helper unavailable');
                  }
                  if (input.mode === 'turnstile') {
                    // Identify the site's own verification helper by the widget
                    // render it performs (sitekey + callbacks), never by a
                    // rotating minified name, and return only its token.
                    const turnstile = functions.find(function(fn) {
                      const body = Function.prototype.toString.call(fn);
                      return fn.length === 0 && body.indexOf('sitekey') !== -1 && body.indexOf('callback') !== -1;
                    });
                    if (!turnstile) throw new Error('Verification helper unavailable');
                    const token = await turnstile();
                    if (typeof token !== 'string' || token.length < 10) throw new Error('Verification token empty');
                    state.result = {token:token};
                    return;
                  }
                  const decrypt = functions.find(function(fn) {
                    const body = Function.prototype.toString.call(fn);
                    return fn.length === 4 && /\bcrypto\b/.test(body) && /TextDecoder/.test(body);
                  });
                  if (!decrypt) throw new Error('Decrypt helper unavailable');
                  const pages = await decrypt(input.overlay,input.ks,input.token,input.chapterId);
                  if (!Array.isArray(pages) || pages.length === 0) throw new Error('Empty decrypted pages');
                  state.result = {pages:pages};
                })().catch(function(){state.result={error:'MangaTek current client crypto failed'};})
                  .finally(function(){state.done=true;});
              }
              return state.done ? JSON.stringify(state.result) : null;
            })()
        """.trimIndent()
    }
}

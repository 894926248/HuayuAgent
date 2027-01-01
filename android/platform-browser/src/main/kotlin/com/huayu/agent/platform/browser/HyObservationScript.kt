package com.huayu.agent.platform.browser

import org.json.JSONObject

/**
 * Pure JavaScript observation, action, article-extraction, and read-only human-gate detection
 * scripts injected into `HyBrowser` WebViews.
 *
 * Security invariants:
 * - Zero cookie or secret exfiltration (`document.cookie` is never read).
 * - Password fields (`type="password"` or `autocomplete*="password"`) are strictly marked
 *   `protected: true`, their value is stripped, and their child nodes are omitted.
 * - Human verification / CAPTCHA / 2FA / login detection is strictly read-only. The script
 *   NEVER attempts to click, solve, wait out, or bypass any challenge gate.
 */
object HyObservationScript {
    const val BRIDGE_NAME: String = "HyBrowserBridge"

    private fun q(value: String?): String = if (value == null) "null" else JSONObject.quote(value)

    /**
     * Generates the idempotent runtime script installed on each page load.
     * The ephemeral [token] authenticates injected-script callbacks to `@JavascriptInterface`.
     */
    fun bootstrapScript(token: String): String = """
        (function() {
          if (window.__hyBrowser && window.__hyBrowser.version === 1) {
            window.__hyBrowser.updateToken(${q(token)});
            return;
          }
          var BRIDGE_TOKEN = ${q(token)};
          var NEXT_ID = 1;
          var NODE_TO_ID = new WeakMap();
          var ID_TO_NODE = new Map();

          var INTERACTIVE_ROLES = new Set([
            'button','link','textbox','searchbox','checkbox','radio',
            'combobox','listbox','menuitem','menuitemcheckbox','menuitemradio',
            'option','slider','spinbutton','switch','tab','treeitem'
          ]);
          var ROLE_ALIAS = {
            button:'btn', link:'lnk', textbox:'inp', searchbox:'inp',
            checkbox:'chk', radio:'rad', combobox:'sel', listbox:'sel',
            menuitem:'mnu', menuitemcheckbox:'mnu', menuitemradio:'mnu',
            option:'opt', slider:'sld', spinbutton:'num', switch:'sw',
            tab:'tab', treeitem:'tree'
          };

          var MAX_FRAME_DEPTH = 3;
          var MAX_ID_CACHE = 4000;
          var SENSITIVE_AUTOCOMPLETE = ['password', 'new-password', 'current-password', 'one-time-code', 'cc-number', 'cc-csc', 'cc-exp'];
          var SENSITIVE_NAME_RE = /(?:^|[_\-.\s])(password|passwd|passcode|otp|totp|2fa|mfa|cvv|cvc|secret|api[_-]?key|access[_-]?token)(?:$|[_\-.\s])/i;

          function clean(val, maxLen) {
            var limit = maxLen || 120;
            var s = String(val == null ? '' : val).replace(/\s+/g, ' ').trim();
            return s.length > limit ? s.slice(0, limit - 1) + '…' : s;
          }

          function stripUrlQuery(raw) {
            if (!raw) return '';
            try {
              var u = new URL(raw, location.href);
              return u.origin + u.pathname;
            } catch (_) {
              return String(raw).split('?')[0].split('#')[0].slice(0, 140);
            }
          }

          function isVisible(el, win) {
            if (!el || el.nodeType !== 1) return false;
            if (el.hidden || el.getAttribute('aria-hidden') === 'true') return false;
            var style = null;
            try {
              var w = win || window;
              style = w && w.getComputedStyle ? w.getComputedStyle(el) : null;
            } catch (_) { style = null; }
            if (style && (style.display === 'none' || style.visibility === 'hidden')) return false;
            var rect = null;
            try { rect = el.getBoundingClientRect(); } catch (_) { rect = null; }
            if (!rect) return true;
            return rect.width > 0 || rect.height > 0 || el.tagName === 'BODY' || el.tagName === 'HTML';
          }

          function isProtectedInput(el) {
            if (!el || el.nodeType !== 1) return false;
            var protAttr = el.getAttribute ? el.getAttribute('data-hy-protected') : null;
            if (protAttr != null && String(protAttr).toLowerCase() === 'true') return true;
            var tag = (el.tagName || '').toLowerCase();
            if (tag !== 'input' && tag !== 'textarea') return false;
            var type = (el.getAttribute('type') || '').toLowerCase();
            if (type === 'password') return true;
            var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
            if (ac) {
              for (var i = 0; i < SENSITIVE_AUTOCOMPLETE.length; i++) {
                if (ac.indexOf(SENSITIVE_AUTOCOMPLETE[i]) !== -1) return true;
              }
            }
            var fieldName = (el.getAttribute('name') || '') + ' ' + (el.getAttribute('id') || '');
            return !!(fieldName && SENSITIVE_NAME_RE.test(fieldName));
          }

          function isProtectedSubtree(el) {
            var cur = el;
            while (cur && cur.nodeType === 1) {
              if (isProtectedInput(cur)) return true;
              cur = cur.parentNode;
            }
            return false;
          }

          function safeText(el) {
            if (!el || isProtectedSubtree(el)) return '';
            if (el.nodeType === 3) return el.nodeValue || '';
            if (el.nodeType !== 1) return '';
            if (!el.querySelector || !el.querySelector('[data-hy-protected], input, textarea')) {
              return el.innerText || el.textContent || '';
            }
            var clone = el.cloneNode(true);
            var descendants = clone.querySelectorAll ? clone.querySelectorAll('*') : [];
            for (var i = 0; i < descendants.length; i++) {
              if (isProtectedInput(descendants[i]) && descendants[i].parentNode) {
                descendants[i].parentNode.removeChild(descendants[i]);
              }
            }
            return clone.innerText || clone.textContent || '';
          }

          function inferRole(el) {
            if (!el || el.nodeType !== 1) return 'generic';
            var explicit = (el.getAttribute('role') || '').trim().toLowerCase();
            if (explicit) return explicit;
            var tag = el.tagName.toLowerCase();
            if (tag === 'a' && el.hasAttribute('href')) return 'link';
            if (tag === 'button') return 'button';
            if (tag === 'select') return el.multiple ? 'listbox' : 'combobox';
            if (tag === 'textarea') return 'textbox';
            if (tag === 'option') return 'option';
            if (tag === 'h1' || tag === 'h2' || tag === 'h3' || tag === 'h4' || tag === 'h5' || tag === 'h6') return 'heading';
            if (tag === 'li') return 'listitem';
            if (tag === 'p') return 'paragraph';
            if (tag === 'article') return 'article';
            if (tag === 'section') return 'section';
            if (tag === 'tr') return 'row';
            if (tag === 'td') return 'cell';
            if (tag === 'th') return 'columnheader';
            if (tag === 'dialog') return 'dialog';
            if (tag === 'input') {
              var t = (el.getAttribute('type') || 'text').toLowerCase();
              if (t === 'button' || t === 'submit' || t === 'reset' || t === 'image') return 'button';
              if (t === 'checkbox') return 'checkbox';
              if (t === 'radio') return 'radio';
              if (t === 'search') return 'searchbox';
              if (t === 'range') return 'slider';
              if (t === 'number') return 'spinbutton';
              if (t === 'hidden') return 'none';
              return 'textbox';
            }
            return 'generic';
          }

          function accessibleName(el) {
            if (isProtectedSubtree(el)) return '';
            var aria = el.getAttribute('aria-label');
            if (aria) return clean(aria, 160);
            var labelledBy = el.getAttribute('aria-labelledby');
            if (labelledBy) {
              var parts = labelledBy.split(/\s+/).map(function(id) {
                var target = document.getElementById(id);
                return target ? safeText(target) : '';
              }).join(' ');
              if (clean(parts, 160)) return clean(parts, 160);
            }
            if (el.id) {
              try {
                var lbl = document.querySelector('label[for="' + CSS.escape(el.id) + '"]');
                if (lbl && clean(safeText(lbl), 160)) return clean(safeText(lbl), 160);
              } catch (_) {}
            }
            var tag = el.tagName.toLowerCase();
            if (tag === 'input' || tag === 'textarea') {
              return clean(el.getAttribute('placeholder') || el.getAttribute('title') || el.getAttribute('name') || '', 160);
            }
            if (tag === 'img') return clean(el.getAttribute('alt') || '', 160);
            return clean(safeText(el) || el.getAttribute('title') || '', 160);
          }

          function ensureBackendId(el) {
            var existing = NODE_TO_ID.get(el);
            if (existing) return existing;
            if (ID_TO_NODE.size > MAX_ID_CACHE) {
              ID_TO_NODE.forEach(function(node, key) {
                if (!node || !node.isConnected) ID_TO_NODE.delete(key);
              });
            }
            var id = 'n' + (NEXT_ID++);
            NODE_TO_ID.set(el, id);
            ID_TO_NODE.set(id, el);
            try { el.setAttribute('data-hy-node', id); } catch (_) {}
            return id;
          }

          function resolveTarget(ref, selector) {
            if (ref && ID_TO_NODE.has(ref)) {
              var mapped = ID_TO_NODE.get(ref);
              if (mapped && mapped.isConnected) return mapped;
            }
            if (selector) {
              try { return document.querySelector(selector); } catch (_) { return null; }
            }
            return null;
          }

          function detectHumanGate() {
            var url = (location.href || '').toLowerCase();
            var text = clean((document.body && document.body.innerText) || '', 4000).toLowerCase();
            var flags = [];
            var primary = null;

            function record(reason, indicator) {
              if (flags.indexOf(reason) === -1) flags.push(reason);
              if (!primary) primary = { reason: reason, indicator: indicator };
            }

            // 1. Human verification / anti-bot / CAPTCHA (strictly read-only detection)
            var challengeSelectors = [
              'iframe[src*="recaptcha"]',
              'iframe[src*="hcaptcha"]',
              'iframe[src*="challenges.cloudflare.com"]',
              'iframe[src*="arkoselabs"]',
              'iframe[src*="funcaptcha"]',
              'iframe[src*="geetest"]',
              '.cf-turnstile',
              '.g-recaptcha',
              '.h-captcha',
              '[data-sitekey]',
              'altcha-widget'
            ];
            for (var i = 0; i < challengeSelectors.length; i++) {
              try {
                if (document.querySelector(challengeSelectors[i])) {
                  record('captcha_detected', challengeSelectors[i]);
                  break;
                }
              } catch (_) {}
            }
            var challengePhrases = [
              'verify you are human',
              'are you a robot',
              'just a moment...',
              'checking your browser',
              'security verification',
              '人机验证',
              '安全验证',
              '请完成验证'
            ];
            for (var j = 0; j < challengePhrases.length; j++) {
              if (text.indexOf(challengePhrases[j]) !== -1) {
                record('human_verification_required', challengePhrases[j]);
                break;
              }
            }

            // 2. 2FA / OTP verification
            try {
              var otpInput = document.querySelector('input[autocomplete="one-time-code"], input[name*="otp" i], input[name*="totp" i], input[name*="2fa" i]');
              if (otpInput && isVisible(otpInput, window)) {
                record('two_factor_required', 'otp_input');
              }
            } catch (_) {}
            var twoFaPhrases = ['two-factor', '2-step verification', 'verification code', 'authenticator app', '双重验证', '验证码'];
            for (var k = 0; k < twoFaPhrases.length; k++) {
              if (text.indexOf(twoFaPhrases[k]) !== -1 && (url.indexOf('verify') !== -1 || url.indexOf('challenge') !== -1 || url.indexOf('2fa') !== -1 || url.indexOf('mfa') !== -1)) {
                record('two_factor_required', twoFaPhrases[k]);
                break;
              }
            }

            // 3. Login form detection
            try {
              var pwd = document.querySelector('input[type="password"]');
              if (pwd && isVisible(pwd, window)) {
                record('login_required', 'password_input');
              }
            } catch (_) {}

            if (!primary) return null;
            return { reason: primary.reason, indicator: primary.indicator, flags: flags };
          }

          function collectTree(selector, maxNodes) {
            var rootEl = document.body;
            if (selector) {
              try { rootEl = document.querySelector(selector) || document.body; } catch (_) {}
            }
            var nodeCap = Math.max(10, Math.min(2000, Number(maxNodes) || 150)) * 6;
            var totalNodes = 0;
            var hitCap = false;
            var frameSeq = 1;
            var seenDocs = typeof WeakSet !== 'undefined' ? new WeakSet() : null;
            var trees = [];

            function collectFrame(doc, win, frameRoot, frameId, frameUrl, depth) {
              if (!doc || !frameRoot || depth > MAX_FRAME_DEPTH || hitCap) return;
              if (seenDocs) {
                if (seenDocs.has(doc)) return;
                seenDocs.add(doc);
              }
              var nodes = [];
              var rootId = frameId + ':root';

              function walk(el, parentList) {
                if (!el) return;
                if (totalNodes >= nodeCap) {
                  hitCap = true;
                  return;
                }
                if (el.nodeType === 3) {
                  var txt = clean(el.nodeValue, 600);
                  if (txt) {
                    var tid = 't' + (NEXT_ID++);
                    nodes.push({ nodeId: tid, role: 'StaticText', name: txt, ignored: false, properties: [], childIds: [] });
                    parentList.push(tid);
                    totalNodes++;
                  }
                  return;
                }
                if (el.nodeType !== 1 || !isVisible(el, win)) return;
                var tag = (el.tagName || '').toLowerCase();
                if (tag === 'script' || tag === 'style' || tag === 'noscript' || tag === 'svg') return;

                if (tag === 'iframe') {
                  var childFrameId = 'iframe-' + (frameSeq++);
                  var rawSrc = el.getAttribute('src') || '';
                  var safeSrc = stripUrlQuery(rawSrc);
                  var iframeDoc = null;
                  var iframeWin = null;
                  try {
                    iframeWin = el.contentWindow;
                    iframeDoc = el.contentDocument || (iframeWin && iframeWin.document);
                  } catch (_) {
                    iframeDoc = null;
                    iframeWin = null;
                  }
                  if (iframeDoc && iframeDoc.body && depth < MAX_FRAME_DEPTH) {
                    collectFrame(iframeDoc, iframeWin, iframeDoc.body, childFrameId, safeSrc || childFrameId, depth + 1);
                  } else {
                    var mid = ensureBackendId(el);
                    nodes.push({
                      nodeId: mid,
                      backendDOMNodeId: mid,
                      role: 'Iframe',
                      name: clean(el.getAttribute('title') || safeSrc || 'cross-origin frame', 100),
                      ignored: false,
                      properties: [{ name: 'crossOrigin', value: { value: true } }],
                      childIds: []
                    });
                    parentList.push(mid);
                    totalNodes++;
                  }
                  return;
                }

                var role = inferRole(el);
                if (role === 'none') return;
                var isProt = isProtectedInput(el);
                var isInter = INTERACTIVE_ROLES.has(role);
                var bid = ensureBackendId(el);
                var props = [];
                if (isProt) props.push({ name: 'protected', value: { value: true } });
                if (doc.activeElement === el) props.push({ name: 'focused', value: { value: true } });
                if (el.disabled) props.push({ name: 'disabled', value: { value: true } });
                if (el.required) props.push({ name: 'required', value: { value: true } });
                var acAttr = el.getAttribute('autocomplete');
                if (acAttr) props.push({ name: 'autocomplete', value: { value: clean(acAttr, 48) } });
                var nameAttr = el.getAttribute('name');
                if (nameAttr && isProt) props.push({ name: 'name', value: { value: clean(nameAttr, 48) } });
                if (tag === 'input' && (el.type === 'checkbox' || el.type === 'radio')) {
                  props.push({ name: 'checked', value: { value: !!el.checked } });
                }
                if (el.getAttribute('aria-expanded') != null) {
                  props.push({ name: 'expanded', value: { value: el.getAttribute('aria-expanded') } });
                }
                if (el.getAttribute('aria-selected') != null || el.selected === true) {
                  props.push({ name: 'selected', value: { value: el.selected === true || el.getAttribute('aria-selected') === 'true' } });
                }
                if (role === 'heading') {
                  var hLevel = parseInt((tag.replace('h', '') || el.getAttribute('aria-level') || '2'), 10);
                  if (!isNaN(hLevel)) props.push({ name: 'level', value: { value: hLevel } });
                }

                var val = undefined;
                if (!isProt && (tag === 'input' || tag === 'textarea' || tag === 'select')) {
                  val = clean(el.value, 64);
                }
                var name = (!isProt && (isInter || role === 'heading' || role === 'dialog' || role === 'alert' || role === 'status'))
                  ? accessibleName(el)
                  : '';

                var childIds = [];
                if (!isProt && !isInter) {
                  for (var c = 0; c < el.childNodes.length; c++) {
                    walk(el.childNodes[c], childIds);
                    if (hitCap) break;
                  }
                }
                var rec = {
                  nodeId: bid,
                  backendDOMNodeId: bid,
                  role: role,
                  name: name || null,
                  ignored: false,
                  properties: props,
                  childIds: childIds
                };
                if (!isProt && val) rec.value = val;
                nodes.push(rec);
                parentList.push(bid);
                totalNodes++;
              }

              var topChildren = [];
              for (var i = 0; i < frameRoot.childNodes.length; i++) {
                walk(frameRoot.childNodes[i], topChildren);
                if (hitCap) break;
              }
              nodes.unshift({
                nodeId: rootId,
                role: 'RootWebArea',
                name: clean((doc && doc.title) || '', 160),
                ignored: false,
                properties: [],
                childIds: topChildren
              });

              trees.push({
                frame: { frameId: frameId, url: frameUrl },
                tree: { nodes: nodes }
              });
            }

            collectFrame(document, window, rootEl, 'main', location.href, 0);
            return { trees: trees, truncated: hitCap };
          }

          function extractArticle(maxChars) {
            var limit = Math.max(500, Math.min(50000, Number(maxChars) || 12000));
            var main = document.querySelector('article, main, [role="main"]') || document.body;
            var metaAuthor = document.querySelector('meta[name="author"], [rel="author"]');
            var byline = (metaAuthor && !isProtectedSubtree(metaAuthor))
              ? clean(metaAuthor.getAttribute('content') || safeText(metaAuthor), 120)
              : null;
            var raw = '';
            if (main && !isProtectedSubtree(main)) {
              var clone = main.cloneNode(true);
              var drop = clone.querySelectorAll('script, style, nav, footer, header, aside, noscript, input[type="password"], [data-hy-protected="true"]');
              for (var i = 0; i < drop.length; i++) {
                if (drop[i].parentNode) drop[i].parentNode.removeChild(drop[i]);
              }
              var remaining = clone.querySelectorAll ? clone.querySelectorAll('*') : [];
              for (var j = 0; j < remaining.length; j++) {
                if (isProtectedInput(remaining[j]) && remaining[j].parentNode) {
                  remaining[j].parentNode.removeChild(remaining[j]);
                }
              }
              raw = (clone.innerText || clone.textContent || '').replace(/[ \t]+\n/g, '\n').replace(/\n{3,}/g, '\n\n').trim();
            }
            var truncated = raw.length > limit;
            return {
              url: location.href,
              title: clean(document.title || '', 180),
              byline: byline || null,
              content: truncated ? raw.slice(0, limit) : raw,
              charCount: raw.length,
              truncated: truncated
            };
          }

          function dispatchKey(target, keyName) {
            var el = target || document.activeElement || document.body;
            var init = { key: keyName, bubbles: true, cancelable: true };
            el.dispatchEvent(new KeyboardEvent('keydown', init));
            el.dispatchEvent(new KeyboardEvent('keypress', init));
            el.dispatchEvent(new KeyboardEvent('keyup', init));
            if (keyName === 'Enter' && el.form && typeof el.form.requestSubmit === 'function') {
              el.form.requestSubmit();
            }
          }

          window.__hyBrowser = {
            version: 1,
            roleAlias: ROLE_ALIAS,
            updateToken: function(next) { BRIDGE_TOKEN = next; },
            snapshot: function(selector, maxNodes) {
              var collected = collectTree(selector, maxNodes);
              var gate = detectHumanGate();
              return {
                url: location.href,
                title: clean(document.title || '', 160),
                gate: gate,
                challengeFlags: gate && gate.flags ? gate.flags : [],
                treeTruncated: collected.truncated,
                trees: collected.trees
              };
            },
            detectGate: function() {
              return detectHumanGate();
            },
            click: function(ref, selector) {
              if (!ref && !selector) return { ok: false, error: 'Missing target ref or selector' };
              var el = resolveTarget(ref, selector);
              if (!el) return { ok: false, error: 'Target element not found' };
              if (el.disabled) return { ok: false, error: 'Target element is disabled' };
              el.scrollIntoView({ block: 'center', inline: 'nearest' });
              el.focus && el.focus();
              el.click();
              return { ok: true, detail: 'Clicked ' + inferRole(el) };
            },
            type: function(ref, selector, text, clearFirst, submit) {
              if (!ref && !selector) return { ok: false, error: 'Missing target ref or selector' };
              var el = resolveTarget(ref, selector);
              if (!el) return { ok: false, error: 'Target element not found' };
              if (el.disabled || el.readOnly) return { ok: false, error: 'Target element is disabled or read-only' };
              var tag = (el.tagName || '').toUpperCase();
              if (tag !== 'INPUT' && tag !== 'TEXTAREA' && !el.isContentEditable) {
                return { ok: false, error: 'Target element is not editable' };
              }
              el.scrollIntoView({ block: 'center', inline: 'nearest' });
              el.focus && el.focus();
              var nextVal = clearFirst ? String(text) : String((el.isContentEditable ? el.textContent : el.value) || '') + String(text);
              if (el.isContentEditable && tag !== 'INPUT' && tag !== 'TEXTAREA') {
                el.textContent = nextVal;
              } else {
                var proto = tag === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
                var desc = Object.getOwnPropertyDescriptor(proto, 'value');
                if (desc && desc.set) desc.set.call(el, nextVal); else el.value = nextVal;
              }
              el.dispatchEvent(new Event('input', { bubbles: true }));
              el.dispatchEvent(new Event('change', { bubbles: true }));
              if (submit) dispatchKey(el, 'Enter');
              var isProt = isProtectedInput(el);
              return {
                ok: true,
                protected: isProt,
                detail: isProt ? 'Typed [REDACTED]' : 'Typed ' + nextVal.length + ' chars'
              };
            },
            press: function(ref, selector, keyName) {
              var el = (ref || selector) ? resolveTarget(ref, selector) : document.activeElement;
              dispatchKey(el, String(keyName || 'Enter'));
              return { ok: true, detail: 'Pressed ' + String(keyName || 'Enter') };
            },
            select: function(ref, selector, value) {
              var el = resolveTarget(ref, selector);
              if (!el || el.tagName !== 'SELECT') return { ok: false, error: 'Select element not found' };
              var matched = false;
              for (var i = 0; i < el.options.length; i++) {
                var opt = el.options[i];
                if (opt.value === value || clean(opt.text, 120) === value) {
                  el.selectedIndex = i;
                  matched = true;
                  break;
                }
              }
              if (!matched) return { ok: false, error: 'Option not found' };
              el.dispatchEvent(new Event('input', { bubbles: true }));
              el.dispatchEvent(new Event('change', { bubbles: true }));
              return { ok: true, detail: 'Selected option' };
            },
            scroll: function(ref, selector, direction, amountPx) {
              var amount = Math.max(50, Math.min(5000, Number(amountPx) || 600));
              var el = (ref || selector) ? resolveTarget(ref, selector) : null;
              if (el) {
                el.scrollIntoView({ block: 'center', behavior: 'instant' });
                return { ok: true, detail: 'Scrolled to element' };
              }
              if (direction === 'top') window.scrollTo(0, 0);
              else if (direction === 'bottom') window.scrollTo(0, document.documentElement.scrollHeight || 0);
              else if (direction === 'up') window.scrollBy(0, -amount);
              else if (direction === 'left') window.scrollBy(-amount, 0);
              else if (direction === 'right') window.scrollBy(amount, 0);
              else window.scrollBy(0, amount);
              return { ok: true, detail: 'Scrolled ' + direction };
            },
            checkCondition: function(selector, text, urlContains) {
              if (urlContains && (location.href || '').indexOf(urlContains) === -1) return false;
              if (selector) {
                try {
                  var target = document.querySelector(selector);
                  if (!target || !isVisible(target)) return false;
                } catch (_) { return false; }
              }
              if (text) {
                var bodyText = (document.body && document.body.innerText) || '';
                if (bodyText.indexOf(text) === -1) return false;
              }
              return true;
            },
            extractArticle: function(maxChars) {
              return extractArticle(maxChars);
            },
            notifyGateIfNeeded: function() {
              var g = detectHumanGate();
              if (g && window.$BRIDGE_NAME && typeof window.$BRIDGE_NAME.reportNeedsYou === 'function') {
                window.$BRIDGE_NAME.reportNeedsYou(BRIDGE_TOKEN, JSON.stringify({
                  url: location.href,
                  title: clean(document.title || '', 160),
                  reason: g.reason,
                  indicator: g.indicator
                }));
              }
            }
          };
          window.__hyBrowser.notifyGateIfNeeded();
        })();
    """.trimIndent()

    fun snapshotCall(selector: String?, maxNodes: Int): String =
        "JSON.stringify(window.__hyBrowser ? window.__hyBrowser.snapshot(${q(selector)}, $maxNodes) : null)"

    fun detectGateCall(): String =
        "JSON.stringify(window.__hyBrowser ? window.__hyBrowser.detectGate() : null)"

    fun clickCall(ref: String?, selector: String?): String =
        "JSON.stringify(window.__hyBrowser ? window.__hyBrowser.click(${q(ref)}, ${q(selector)}) : {ok:false,error:'bridge_not_ready'})"

    fun typeCall(ref: String?, selector: String?, text: String, clearFirst: Boolean, submit: Boolean): String =
        "JSON.stringify(window.__hyBrowser ? window.__hyBrowser.type(${q(ref)}, ${q(selector)}, ${q(text)}, $clearFirst, $submit) : {ok:false,error:'bridge_not_ready'})"

    fun pressCall(ref: String?, selector: String?, key: String): String =
        "JSON.stringify(window.__hyBrowser ? window.__hyBrowser.press(${q(ref)}, ${q(selector)}, ${q(key)}) : {ok:false,error:'bridge_not_ready'})"

    fun selectCall(ref: String?, selector: String?, value: String): String =
        "JSON.stringify(window.__hyBrowser ? window.__hyBrowser.select(${q(ref)}, ${q(selector)}, ${q(value)}) : {ok:false,error:'bridge_not_ready'})"

    fun scrollCall(ref: String?, selector: String?, direction: HyScrollDirection, amountPx: Int): String =
        "JSON.stringify(window.__hyBrowser ? window.__hyBrowser.scroll(${q(ref)}, ${q(selector)}, ${q(direction.wireName)}, $amountPx) : {ok:false,error:'bridge_not_ready'})"

    fun waitConditionCall(condition: HyWaitCondition): String =
        "JSON.stringify(window.__hyBrowser ? window.__hyBrowser.checkCondition(${q(condition.selector)}, ${q(condition.text)}, ${q(condition.urlContains)}) : false)"

    fun extractArticleCall(maxChars: Int): String =
        "JSON.stringify(window.__hyBrowser ? window.__hyBrowser.extractArticle($maxChars) : null)"
}

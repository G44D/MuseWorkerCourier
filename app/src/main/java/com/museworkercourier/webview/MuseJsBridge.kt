package com.museworkercourier.webview

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import org.json.JSONObject

object MuseJsBridge {

    const val MUSE_URL = "https://muse.ai"

    const val CHECK_READY_JS = """
        (function() {
            return document.querySelector('[data-hatch-shell-hydration-state]') != null &&
                   document.querySelector('textarea') != null;
        })();
    """

    const val CHECK_LOGIN_EXPIRED_JS = """
        (function() {
            var url = (location.href || '').toLowerCase();
            if (url.indexOf('/login') !== -1 || url.indexOf('/auth') !== -1 || url.indexOf('signin') !== -1) {
                return true;
            }
            if (document.querySelector('input[type="password"]')) return true;
            var hasTextarea = !!document.querySelector('textarea');
            if (!hasTextarea) {
                var bodyTxt = (document.body ? document.body.innerText : '') || '';
                if (/(login\s+atau\s+buat\s+akun|gunakan\s+telepon\s+atau\s+email|sign\s*in|log\s*in|create\s*(an\s*)?account|masuk\s*ke\s*akun|continue\s*with\s*google)/i.test(bodyTxt)) {
                    return true;
                }
            }
            return false;
        })();
    """

    const val CHECK_LOGIN_STATE_JS = """
        (function() {
            var url = (location.href || '').toLowerCase();
            var hasShell = document.querySelector('[data-hatch-shell-hydration-state]') != null;
            var hasTextarea = document.querySelector('textarea') != null;
            var hasPwd = document.querySelector('input[type="password"]') != null;
            var bodyTxt = (document.body ? (document.body.innerText || '') : '');
            var loginRe = /(login\s+atau\s+buat\s+akun|gunakan\s+telepon\s+atau\s+email|sign\s*in|log\s*in|create\s*(an\s*)?account|masuk\s*ke\s*akun|continue\s*with\s*google)/i;

            if (url.indexOf('/login') !== -1 || url.indexOf('/auth') !== -1 || url.indexOf('signin') !== -1) {
                return JSON.stringify({ status: 'EXPIRED', reason: 'halaman login (' + url.slice(0, 60) + ')' });
            }
            if (hasPwd) {
                return JSON.stringify({ status: 'EXPIRED', reason: 'halaman login (input password ditemukan)' });
            }
            if (hasShell && hasTextarea) {
                return JSON.stringify({ status: 'LOGIN', reason: 'halaman chat termuat' });
            }
            if (!hasTextarea && loginRe.test(bodyTxt)) {
                return JSON.stringify({ status: 'EXPIRED', reason: 'halaman login (Login atau buat akun / Sign in)' });
            }
            return JSON.stringify({ status: 'LOADING', reason: 'halaman masih memuat' });
        })();
    """

    fun buildFetchSubscriptionActionToWindowJs(varName: String, cachedActionId: String = ""): String {
        val quotedCachedId = JSONObject.quote(cachedActionId.trim())
        return """
            (function(cachedId) {
                window['$varName'] = null;
                if (cachedId) {
                    window.__courierSubActionId = cachedId;
                }
                function formatReset(raw) {
                    if (raw === undefined || raw === null || raw === '') return '';
                    try {
                        var s = String(raw).trim();
                        var ms;
                        if (/^-?\d+(?:\.\d+)?$/.test(s)) {
                            var num = Number(s);
                            ms = num < 100000000000 ? num * 1000 : num;
                        } else {
                            ms = Date.parse(s);
                        }
                        if (isNaN(ms)) return s.slice(0, 16);
                        var jkt = new Date(ms + 7 * 3600 * 1000);
                        var months = ['Jan','Feb','Mar','Apr','Mei','Jun','Jul','Agu','Sep','Okt','Nov','Des'];
                        var hh = String(jkt.getUTCHours());
                        if (hh.length < 2) hh = '0' + hh;
                        var mm = String(jkt.getUTCMinutes());
                        if (mm.length < 2) mm = '0' + mm;
                        return jkt.getUTCDate() + ' ' + months[jkt.getUTCMonth()] + ' ' + hh + '.' + mm;
                    } catch (e) {
                        return '';
                    }
                }
                function sanitizeSnippet(raw) {
                    if (!raw) return '';
                    var s = String(raw).replace(/[\r\n]+/g, ' ');
                    s = s.replace(/("(?:cookie|token|access_token|refresh_token|session|secret|authorization|auth)"\s*:\s*")[^"]*(")/gi, '$1[REDACTED]$2');
                    return s.slice(0, 500);
                }
                function findField(src, namesRe) {
                    var reStr = new RegExp('(?:"|\\\\")(?:' + namesRe + ')(?:"|\\\\")\\s*:\\s*(?:"|\\\\")([^"\\\\]+)(?:"|\\\\")');
                    var mStr = src.match(reStr);
                    if (mStr && mStr[1] !== undefined) return mStr[1].trim();
                    var reNum = new RegExp('(?:"|\\\\")(?:' + namesRe + ')(?:"|\\\\")\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?)');
                    var mNum = src.match(reNum);
                    if (mNum && mNum[1] !== undefined) return mNum[1].trim();
                    return '';
                }
                function parseFlightResponse(txt) {
                    if (!txt) return { display: '', hasPct: false, snippet: '' };
                    var norm = String(txt).replace(/\\"/g, '"');

                    var pctRaw = findField(norm, 'percent_used|percentUsed');
                    var pctNumMatch = pctRaw ? pctRaw.match(/[0-9]+(?:\.[0-9]+)?/) : null;
                    var pctVal = pctNumMatch ? pctNumMatch[0] : '';

                    var rowLabel = findField(norm, 'usage_row_label|usageRowLabel');
                    var rowValueLabel = findField(norm, 'usage_row_value_label|usageRowValueLabel');
                    var quotaStatus = findField(norm, 'quota_status|quotaStatus');
                    var resetRaw = findField(norm, 'resets_at|resetsAt');
                    var topupBal = findField(norm, 'topup_balance|topupBalance');
                    var topupTot = findField(norm, 'topup_total|topupTotal');

                    // Fallback: if percent_used not found, check if usage_row_value_label has a %
                    if (!pctVal && rowValueLabel) {
                        var pctInVal = rowValueLabel.match(/([0-9]+(?:\.[0-9]+)?)\s*%/);
                        if (pctInVal) pctVal = pctInVal[1];
                    }

                    var parts = [];
                    if (pctVal) {
                        parts.push('Used ' + pctVal + '%');
                    }

                    var textLabel = rowLabel || quotaStatus || '';
                    if (textLabel) {
                        var lowerText = textLabel.toLowerCase();
                        var alreadyHasUsed = pctVal && lowerText.indexOf('used ' + pctVal.toLowerCase() + '%') !== -1;
                        if (!alreadyHasUsed) {
                            parts.push(textLabel);
                        }
                    }

                    if (rowValueLabel && !pctVal) {
                        if (!textLabel || textLabel.indexOf(rowValueLabel) === -1) {
                            parts.push(rowValueLabel);
                        }
                    }

                    if (quotaStatus && rowLabel && quotaStatus !== rowLabel && parts.join(' ').indexOf(quotaStatus) === -1) {
                        parts.push(quotaStatus);
                    }

                    if (topupBal && topupTot && Number(topupTot) > 0) {
                        parts.push('Topup ' + topupBal + '/' + topupTot);
                    } else if (topupBal && Number(topupBal) > 0) {
                        parts.push('+Extra ' + topupBal);
                    }

                    var mainLabel = parts.join(' · ').trim();
                    if (!mainLabel) {
                        return { display: '', hasPct: false, snippet: sanitizeSnippet(txt) };
                    }

                    var resetStr = resetRaw ? formatReset(resetRaw) : '';
                    var display = resetStr ? (mainLabel + ' (Reset: ' + resetStr + ')') : mainLabel;
                    return {
                        display: display,
                        hasPct: !!pctVal,
                        snippet: pctVal ? '' : sanitizeSnippet(txt)
                    };
                }
                function findActionId(forceRescan) {
                    if (!forceRescan && window.__courierSubActionId) return Promise.resolve(window.__courierSubActionId);
                    var urls = [];
                    function addUrl(u) {
                        if (!u) return;
                        if (u.indexOf('/') === 0) u = location.origin + u;
                        if (u.indexOf('/_next/static/') !== -1 && u.indexOf('.js') !== -1 && urls.indexOf(u) === -1) {
                            urls.push(u);
                        }
                    }
                    var scripts = document.querySelectorAll('script[src]');
                    for (var i = 0; i < scripts.length; i++) addUrl(scripts[i].src || '');
                    try {
                        var entries = performance.getEntriesByType('resource') || [];
                        for (var j = 0; j < entries.length; j++) addUrl(entries[j].name || '');
                    } catch (e) {}

                    function scanChunks(list) {
                        var idx = 0;
                        var batchSize = 5;
                        function nextBatch() {
                            if (idx >= list.length) return Promise.resolve('');
                            var batch = list.slice(idx, idx + batchSize);
                            idx += batchSize;
                            return Promise.all(batch.map(function(u) {
                                return fetch(u).then(function(r) { return r.text(); }).then(function(code) {
                                    var pos = code.indexOf('fetchSubscriptionAction');
                                    if (pos !== -1) {
                                        var slice = code.slice(Math.max(0, pos - 300), Math.min(code.length, pos + 300));
                                        var m = slice.match(/["']([0-9a-f]{32,64})["']/i);
                                        if (m && m[1]) return m[1];
                                    }
                                    return '';
                                }).catch(function() { return ''; });
                            })).then(function(results) {
                                for (var r = 0; r < results.length; r++) {
                                    if (results[r]) {
                                        window.__courierSubActionId = results[r];
                                        return results[r];
                                    }
                                }
                                return nextBatch();
                            });
                        }
                        return nextBatch();
                    }

                    return scanChunks(urls).then(function(found) {
                        if (found) return found;
                        // Expand search by fetching main HTML page and collecting all /_next/static/*.js chunks
                        return fetch(location.origin + '/', { credentials: 'include' })
                            .then(function(r) { return r.text(); })
                            .then(function(html) {
                                var extra = [];
                                var re = /\/_next\/static\/[^"'\s<>\\]+\.js/g;
                                var match;
                                while ((match = re.exec(html)) !== null) {
                                    var full = location.origin + match[0];
                                    if (urls.indexOf(full) === -1 && extra.indexOf(full) === -1) {
                                        extra.push(full);
                                    }
                                }
                                return scanChunks(extra);
                            })
                            .catch(function() { return ''; });
                    });
                }

                function postAction(targetUrl, actionId) {
                    return fetch(targetUrl, {
                        method: 'POST',
                        credentials: 'include',
                        headers: {
                            'Accept': 'text/x-component',
                            'Content-Type': 'text/plain;charset=UTF-8',
                            'Next-Action': actionId
                        },
                        body: JSON.stringify([{ includeAgreement: true }])
                    }).then(function(resp) {
                        return resp.text().then(function(txt) {
                            return { status: resp.status, ok: resp.ok, text: txt };
                        });
                    });
                }

                function tryPost(actionId) {
                    return postAction(location.origin + '/', actionId).then(function(res1) {
                        var parsed1 = res1.ok ? parseFlightResponse(res1.text) : { display: '', hasPct: false, snippet: '' };
                        if (parsed1.display) {
                            parsed1.actionId = actionId;
                            return { ok: true, value: 'OK_JSON:' + JSON.stringify(parsed1) };
                        }
                        if (location.pathname && location.pathname !== '/') {
                            return postAction(location.origin + location.pathname, actionId).then(function(res2) {
                                var parsed2 = res2.ok ? parseFlightResponse(res2.text) : { display: '', hasPct: false, snippet: '' };
                                if (parsed2.display) {
                                    parsed2.actionId = actionId;
                                    return { ok: true, value: 'OK_JSON:' + JSON.stringify(parsed2) };
                                } else if (!res2.ok) {
                                    return { ok: false, value: 'NONE:http_' + res2.status };
                                } else {
                                    return { ok: false, value: 'NONE_JSON:' + JSON.stringify({ reason: 'empty_parse', snippet: parsed2.snippet || '' }) };
                                }
                            });
                        }
                        if (!res1.ok) {
                            return { ok: false, value: 'NONE:http_' + res1.status };
                        }
                        return { ok: false, value: 'NONE_JSON:' + JSON.stringify({ reason: 'empty_parse', snippet: parsed1.snippet || '' }) };
                    });
                }

                findActionId(false).then(function(actionId) {
                    if (!actionId) {
                        window['$varName'] = 'NONE:no_action_id';
                        return;
                    }
                    return tryPost(actionId).then(function(result) {
                        if (result.ok || !cachedId || actionId !== cachedId) {
                            window['$varName'] = result.value;
                            return;
                        }
                        // Cached action ID failed — re-scan JS chunks once
                        window.__courierSubActionId = '';
                        return findActionId(true).then(function(freshId) {
                            if (!freshId) {
                                window['$varName'] = 'NONE:no_action_id';
                                return;
                            }
                            return tryPost(freshId).then(function(resFresh) {
                                window['$varName'] = resFresh.value;
                            });
                        });
                    });
                }).catch(function(err) {
                    window['$varName'] = 'NONE:' + (err && err.message ? err.message : 'err');
                });
            })($quotedCachedId);
        """.trimIndent()
    }

    fun buildSetPromptJs(prompt: String): String {
        val quoted = JSONObject.quote(prompt)
        return """
            (function(promptText) {
                var ta = document.querySelector('textarea');
                if (!ta) return 'NO_TEXTAREA';
                ta.focus();
                var desc = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value');
                if (desc && desc.set) {
                    desc.set.call(ta, promptText);
                } else {
                    ta.value = promptText;
                }
                ta.dispatchEvent(new Event('input', { bubbles: true }));
                ta.dispatchEvent(new Event('change', { bubbles: true }));
                return 'OK';
            })($quoted);
        """.trimIndent()
    }

    const val CLICK_SEND_JS = """
        (function() {
            function isEnabled(btn) {
                if (!btn) return false;
                if (btn.disabled) return false;
                if (btn.getAttribute('aria-disabled') === 'true') return false;
                return true;
            }

            var selectors = [
                'button[data-testid="hatch-composer-send-button"]',
                '[data-testid="hatch-composer-send-button"]',
                'button[aria-label="Send"]',
                'button[aria-label*="Send" i]',
                'button[aria-label*="Kirim" i]'
            ];

            var candidate = null;
            for (var i = 0; i < selectors.length; i++) {
                var el = document.querySelector(selectors[i]);
                if (el) {
                    candidate = el;
                    break;
                }
            }

            var ta = document.querySelector('textarea');
            var composer = ta ? (ta.closest('form') || (ta.parentElement && ta.parentElement.parentElement) || ta.parentElement) : null;

            if (!candidate && composer) {
                candidate = composer.querySelector('button[type="submit"]');
            }

            if (!candidate && composer) {
                var btns = composer.querySelectorAll('button');
                var skipRe = /(attach|upload|file|image|photo|mic|voice|audio|stop|menu|model|plus|add|lampir|unggah|suara)/i;
                for (var j = btns.length - 1; j >= 0; j--) {
                    var b = btns[j];
                    var aria = b.getAttribute('aria-label') || '';
                    var testId = b.getAttribute('data-testid') || '';
                    if (skipRe.test(aria) || skipRe.test(testId)) continue;
                    if (b.querySelector('svg') || b.type === 'submit') {
                        candidate = b;
                        break;
                    }
                }
            }

            if (!candidate) return 'WAIT_NOT_FOUND';
            if (!isEnabled(candidate)) return 'WAIT_DISABLED';

            candidate.click();
            var label = candidate.getAttribute('data-testid') || candidate.getAttribute('aria-label') || candidate.type || 'composer-btn';
            return 'CLICKED:' + label;
        })();
    """

    const val DIAGNOSE_COMPOSER_JS = """
        (function() {
            var ta = document.querySelector('textarea');
            var composer = ta ? (ta.closest('form') || (ta.parentElement && ta.parentElement.parentElement) || ta.parentElement) : null;
            var btns = document.querySelectorAll('button');
            var btnList = [];
            for (var i = 0; i < Math.min(btns.length, 15); i++) {
                var b = btns[i];
                btnList.push(
                    '[testid=' + (b.getAttribute('data-testid') || '') +
                    ',aria=' + (b.getAttribute('aria-label') || '') +
                    ',type=' + (b.type || '') +
                    ',dis=' + (!!b.disabled) +
                    ',txt=' + ((b.innerText || '').trim().slice(0, 20)) + ']'
                );
            }
            var html = composer ? composer.outerHTML.slice(0, 600) : 'NO_COMPOSER';
            return 'url=' + location.href + ' | buttons=' + btnList.join(';') + ' | composerHtml=' + html;
        })();
    """

    const val START_CHAT_OBSERVER_JS = """
        (function() {
            try {
                if (window.__courierObserver) {
                    window.__courierObserver.disconnect();
                }
                window.__courierMutated = false;
                var target = document.querySelector('main') || document.body;
                if (!target) return 'NO_TARGET';
                window.__courierObserver = new MutationObserver(function() {
                    window.__courierMutated = true;
                });
                window.__courierObserver.observe(target, { childList: true, subtree: true, characterData: true });
                return 'OBSERVER_STARTED';
            } catch (e) {
                return 'ERR:' + e.message;
            }
        })();
    """

    const val DIAGNOSE_CHAT_DOM_JS = """
        (function() {
            var root = document.querySelector('main') || document.body;
            var txt = root ? (root.innerText || '').replace(/\s+/g, ' ').trim() : '';
            var last200 = txt.slice(-200);
            var cBubble = document.querySelectorAll('[class*="hatch-agent-bubble"]').length;
            var cGroup = document.querySelectorAll('div[class*="hatch-chat-group"]').length;
            var cMsg = document.querySelectorAll('[data-testid*="message" i], [class*="message" i], [class*="markdown" i], [class*="prose" i], article').length;
            var mutated = !!window.__courierMutated;
            return 'url=' + location.href + ' | counts(bubble=' + cBubble + ',group=' + cGroup + ',msg=' + cMsg + ') | mutated=' + mutated + ' | last200=' + last200;
        })();
    """

    const val MARK_OLD_BUBBLES_JS = """
        (function() {
            function cleanText(el) {
                if (!el) return '';
                var clone = el.cloneNode(true);
                var noise = clone.querySelectorAll('button, [role="button"], svg, [aria-hidden="true"], textarea');
                for (var i = 0; i < noise.length; i++) {
                    noise[i].remove();
                }
                return (clone.innerText || clone.textContent || '').trim();
            }

            var selectors = [
                '[class*="hatch-agent-bubble"]',
                'div[class*="hatch-chat-group"]',
                '[data-message-author-role="assistant"]',
                '[data-role="assistant"]',
                '[data-testid*="assistant" i]',
                '[data-testid*="message" i]',
                '[class*="assistant" i]',
                '[class*="message" i]',
                '[class*="markdown" i]',
                '[class*="prose" i]',
                'article'
            ];
            var all = document.querySelectorAll(selectors.join(', ') + ', [class*="hatch-user"], [data-testid*="user"]');
            var sigs = [];
            var markedCount = 0;
            for (var i = 0; i < all.length; i++) {
                var el = all[i];
                if (el.closest('nav, header, aside, form') || el.querySelector('textarea')) continue;
                el.setAttribute('data-courier-old', '1');
                markedCount++;
                var t = cleanText(el);
                if (t) sigs.push(t.slice(0, 120));
            }
            var oldImgs = document.querySelectorAll('img');
            for (var m = 0; m < oldImgs.length; m++) {
                oldImgs[m].setAttribute('data-courier-old', '1');
            }
            var oldMedia = document.querySelectorAll('video, canvas, a[href], button, [role="button"]');
            for (var v = 0; v < oldMedia.length; v++) {
                oldMedia[v].setAttribute('data-courier-old', '1');
            }
            var root = document.querySelector('main') || document.body;
            window.__courierOldChatText = root ? (root.innerText || '').replace(/\s+/g, ' ').trim() : '';
            return JSON.stringify({ count: markedCount, sigs: sigs });
        })();
    """

    fun buildPollNewBubbleJs(oldSigsJson: String, prompt: String): String {
        val quotedPromptSnippet = JSONObject.quote(prompt.trim().take(40))
        val quotedFullPrompt = JSONObject.quote(prompt.trim())
        return """
            (function(oldSigs, promptSnippet, fullPrompt) {
                function escapeRe(s) {
                    return String(s).replace(/[.*+?^${'$'}{}()|[\]\\]/g, '\\$&');
                }
                function stripPromptAndLabels(raw, fp) {
                    if (!raw) return '';
                    var t = String(raw).replace(/\s+/g, ' ').trim();
                    if (fp && fp.length >= 2) {
                        var normFp = String(fp).replace(/\s+/g, ' ').trim();
                        var fpRe = new RegExp('(?:^|\\s)(?:Pesan\\s+pengguna|Anda|You|User)\\s*:\\s*' + escapeRe(normFp), 'gi');
                        t = t.replace(fpRe, ' ').trim();
                        if (t === normFp) return '';
                        if (t.indexOf(normFp) === 0) {
                            t = t.slice(normFp.length).trim();
                        }
                        var idxTail = t.lastIndexOf(normFp);
                        if (idxTail > 0 && idxTail >= t.length - normFp.length - 24) {
                            var prefix = t.slice(0, idxTail).replace(/(?:Pesan\s+pengguna|Anda|You|User)\s*:\s*$/i, '').trim();
                            if (prefix) t = prefix;
                        }
                    }
                    t = t.replace(/(?:^|\s)(?:Pesan\s+pengguna|Pesan\s+asisten|Assistant|User|Muse|Boone|Anda|You)\s*:\s*/gi, ' ').trim();
                    t = t.replace(/(?:^|\s)(?:\d{1,2}\s+(?:Jan|Feb|Mar|Apr|Mei|May|Jun|Jul|Agu|Aug|Sep|Okt|Oct|Nov|Des|Dec)(?:\s+\d{4})?(?:\s+\d{1,2}[:.]\d{2})?|\d{1,2}[:.]\d{2}(?:\s*(?:AM|PM))?)(?=\s|$)/gi, ' ').trim();
                    t = t.replace(/\s{2,}/g, ' ').trim();
                    return t;
                }
                function cleanText(el) {
                    if (!el) return '';
                    var target = el;
                    // If el is a broad wrapper, prefer an inner assistant/markdown element that doesn't contain the prompt
                    var inner = el.querySelector('[class*="hatch-agent-bubble"], [data-message-author-role="assistant"], [data-role="assistant"], [class*="assistant" i], [class*="markdown" i], [class*="prose" i]');
                    if (inner && (!fullPrompt || (inner.innerText || '').indexOf(promptSnippet) === -1)) {
                        target = inner;
                    }
                    var clone = target.cloneNode(true);
                    var noise = clone.querySelectorAll('button, [role="button"], svg, [aria-hidden="true"], textarea, time, [data-message-author-role="user"], [data-role="user"], [class*="hatch-user"], [data-testid*="user" i]');
                    for (var i = 0; i < noise.length; i++) {
                        noise[i].remove();
                    }
                    return stripPromptAndLabels((clone.innerText || clone.textContent || '').trim(), fullPrompt);
                }

                var generating = !!(document.querySelector('[data-testid="hatch-composer-stop-button"]') ||
                                    document.querySelector('button[aria-label="Stop"]') ||
                                    document.querySelector('button[aria-label*="Stop" i]') ||
                                    document.querySelector('button[aria-label*="Hentikan" i]'));

                // Find the NEW chat element containing the newly sent prompt (multi-selector, ignoring textarea/nav/old)
                var lastPromptEl = null;
                if (promptSnippet && promptSnippet.length >= 4) {
                    var promptSelectors = 'div[class*="hatch-chat-group"], [class*="hatch-user"], [data-testid*="user"], [data-message-author-role="user"], [data-role="user"], [data-testid*="message" i], [class*="message" i], article, p, div';
                    var groups = document.querySelectorAll(promptSelectors);
                    for (var g = groups.length - 1; g >= 0; g--) {
                        var cel = groups[g];
                        if (cel.getAttribute('data-courier-old') === '1') continue;
                        if (cel.closest('nav, header, aside, form') || cel.querySelector('textarea')) continue;
                        var gt = (cel.innerText || '').trim();
                        if (gt.indexOf(promptSnippet) !== -1 && gt.length < promptSnippet.length + 400) {
                            lastPromptEl = cel;
                            break;
                        }
                    }
                }

                // Multi-selector fallback for assistant messages (specific assistant bubbles first, broader wrappers last)
                var specificSelectors = [
                    '[class*="hatch-agent-bubble"]',
                    '[data-message-author-role="assistant"]',
                    '[data-role="assistant"]',
                    '[data-testid*="assistant" i]',
                    '[class*="assistant" i]'
                ];
                var broadSelectors = [
                    'div[class*="hatch-chat-group"]',
                    '[data-testid*="message" i]',
                    '[class*="markdown" i]',
                    '[class*="prose" i]',
                    'article'
                ];
                var bubbles = [];
                function collectBySelectors(selList) {
                    var list = [];
                    for (var s = 0; s < selList.length; s++) {
                        var found = document.querySelectorAll(selList[s]);
                        if (found && found.length > 0) {
                            for (var f = 0; f < found.length; f++) {
                                var fel = found[f];
                                if (fel.closest('nav, header, aside, form') || fel.querySelector('textarea')) continue;
                                if (list.indexOf(fel) === -1) list.push(fel);
                            }
                        }
                    }
                    return list;
                }
                var specificBubbles = collectBySelectors(specificSelectors);
                var broadBubbles = collectBySelectors(broadSelectors);
                // Check specific assistant bubbles first; only append broad wrappers after them
                bubbles = broadBubbles.concat(specificBubbles);

                var newText = '';
                var hasNew = false;
                var downloadLinks = [];
                var inlineImages = [];
                var inlineVideos = [];
                var hasCanvas = false;
                for (var i = bubbles.length - 1; i >= 0; i--) {
                    var el = bubbles[i];
                    if (el.getAttribute('data-courier-old') === '1') continue;
                    if (lastPromptEl && el !== lastPromptEl) {
                        var pos = lastPromptEl.compareDocumentPosition(el);
                        var isAfter = !!(pos & Node.DOCUMENT_POSITION_FOLLOWING);
                        var isInside = lastPromptEl.contains(el);
                        if (!isAfter && !isInside) continue;
                    }
                    var t = cleanText(el);
                    if (!t) continue;
                    if (promptSnippet && t === promptSnippet) continue;
                    var sig = t.slice(0, 120);
                    if (oldSigs.indexOf(sig) !== -1) continue;
                    hasNew = true;
                    newText = t;

                    var searchRoot = el.closest('div[class*="hatch-chat-group"]') || el;
                    var anchorCandidates = [];
                    var rootAnchors = searchRoot.querySelectorAll('a[href]');
                    for (var ra = 0; ra < rootAnchors.length; ra++) anchorCandidates.push(rootAnchors[ra]);
                    if (lastPromptEl) {
                        var docAnchors = document.querySelectorAll('a[href]');
                        for (var da = 0; da < docAnchors.length; da++) {
                            var dAnchor = docAnchors[da];
                            if (dAnchor.getAttribute('data-courier-old') === '1') continue;
                            if (anchorCandidates.indexOf(dAnchor) !== -1) continue;
                            if (lastPromptEl.compareDocumentPosition(dAnchor) & Node.DOCUMENT_POSITION_FOLLOWING) {
                                anchorCandidates.push(dAnchor);
                            }
                        }
                    }

                    var fileExtRe = /\.(pdf|txt|csv|json|zip|tar|gz|png|jpe?g|webp|gif|svg|webm|mp4|mov|xlsx?|docx?|pptx?|py|js|ts|html|md|xml|apk|bin)(\?|#|$)/i;
                    var mp4NameRe = /([a-zA-Z0-9._-]+\.(mp4|webm|mov))/i;
                    for (var a = 0; a < anchorCandidates.length; a++) {
                        var anchor = anchorCandidates[a];
                        if (anchor.getAttribute('data-courier-old') === '1') continue;
                        var href = anchor.getAttribute('href') || '';
                        if (!href || href.charAt(0) === '#' || href.indexOf('javascript:') === 0) continue;
                        var anchorTxt = (anchor.innerText || anchor.textContent || '').replace(/\s+/g, ' ').trim();
                        var dlAttr = anchor.getAttribute('download') || '';
                        var hasDlAttr = anchor.hasAttribute('download');
                        var isBlobOrData = href.indexOf('blob:') === 0 || href.indexOf('data:') === 0;
                        var isTextDownloadMp4 = /(download|unduh)/i.test(anchorTxt) && /\.(mp4|webm|mov)/i.test(anchorTxt);
                        var isDownloadPath = isTextDownloadMp4 ||
                            /download|export|attachment|\/files\//i.test(href) ||
                            /download|unduh|\.mp4|\.webm|\.mov/i.test(anchorTxt) ||
                            fileExtRe.test(href) ||
                            fileExtRe.test(anchorTxt) ||
                            fileExtRe.test(dlAttr);
                        if (hasDlAttr || isBlobOrData || isDownloadPath) {
                            var nameMatch = anchorTxt.match(mp4NameRe);
                            var extractedName = dlAttr || (nameMatch ? nameMatch[1] : '') || anchorTxt;
                            downloadLinks.push({
                                url: anchor.href || href,
                                name: extractedName,
                                rawText: anchorTxt.slice(0, 120)
                            });
                        }
                    }

                    // Also check clickable cards/buttons whose text contains 'Download' and '.mp4'
                    var cardRoots = [searchRoot];
                    if (lastPromptEl) {
                        var allBtns = document.querySelectorAll('button, [role="button"]');
                        for (var cb = 0; cb < allBtns.length; cb++) {
                            var cBtn = allBtns[cb];
                            if (cBtn.getAttribute('data-courier-old') === '1') continue;
                            if (!(lastPromptEl.compareDocumentPosition(cBtn) & Node.DOCUMENT_POSITION_FOLLOWING)) continue;
                            var cTxt = (cBtn.innerText || cBtn.textContent || '').replace(/\s+/g, ' ').trim();
                            if (/(download|unduh)/i.test(cTxt) && /\.(mp4|webm|mov)/i.test(cTxt)) {
                                var cNameMatch = cTxt.match(mp4NameRe);
                                downloadLinks.push({
                                    url: 'CLICK_CARD:' + (cNameMatch ? cNameMatch[1] : 'video.mp4'),
                                    name: cNameMatch ? cNameMatch[1] : 'video.mp4',
                                    rawText: cTxt.slice(0, 120)
                                });
                            }
                        }
                    }

                    var imgs = searchRoot.querySelectorAll('img');
                    var allNewImgs = [];
                    for (var m = 0; m < imgs.length; m++) {
                        allNewImgs.push(imgs[m]);
                    }
                    if (lastPromptEl) {
                        var docImgs = document.querySelectorAll('img');
                        for (var dm = 0; dm < docImgs.length; dm++) {
                            var dImg = docImgs[dm];
                            if (allNewImgs.indexOf(dImg) !== -1) continue;
                            var dPos = lastPromptEl.compareDocumentPosition(dImg);
                            if (dPos & Node.DOCUMENT_POSITION_FOLLOWING) {
                                allNewImgs.push(dImg);
                            }
                        }
                    }
                    for (var m2 = 0; m2 < allNewImgs.length; m2++) {
                        var img = allNewImgs[m2];
                        if (img.getAttribute('data-courier-old') === '1') continue;
                        var src = img.currentSrc || img.src || '';
                        if (!src) continue;
                        var w = img.naturalWidth || img.width || 0;
                        var h = img.naturalHeight || img.height || 0;
                        var alt = (img.getAttribute('alt') || '').toLowerCase();
                        if (alt.indexOf('avatar') !== -1 || alt.indexOf('logo') !== -1) continue;
                        if (w > 0 && h > 0 && w < 100 && h < 100) continue;
                        inlineImages.push({
                            src: src,
                            width: w,
                            height: h,
                            alt: img.getAttribute('alt') || ''
                        });
                    }

                    // Path 1: Search <video> players inside searchRoot AND any new elements after lastPromptEl (including same-origin iframes)
                    var vidList = [];
                    var vids = searchRoot.querySelectorAll('video');
                    for (var v = 0; v < vids.length; v++) vidList.push(vids[v]);
                    if (lastPromptEl) {
                        var docVids = document.querySelectorAll('video');
                        for (var dv = 0; dv < docVids.length; dv++) {
                            if (vidList.indexOf(docVids[dv]) !== -1) continue;
                            if (lastPromptEl.compareDocumentPosition(docVids[dv]) & Node.DOCUMENT_POSITION_FOLLOWING) {
                                vidList.push(docVids[dv]);
                            }
                        }
                    }
                    var iframes = searchRoot.querySelectorAll('iframe');
                    for (var f = 0; f < iframes.length; f++) {
                        try {
                            if (iframes[f].contentDocument) {
                                var fVids = iframes[f].contentDocument.querySelectorAll('video');
                                for (var fv = 0; fv < fVids.length; fv++) vidList.push(fVids[fv]);
                            }
                        } catch (e) {}
                    }

                    var videoCandidates = [];
                    var avatarRe = /(avatar|profile|boone|mascot|icon|logo|spinner|loading)/i;
                    for (var v2 = 0; v2 < vidList.length; v2++) {
                        var vid = vidList[v2];
                        if (vid.getAttribute('data-courier-old') === '1') continue;
                        var vSrc = vid.currentSrc || vid.src || '';
                        if (!vSrc) {
                            var srcEl = vid.querySelector('source[src]');
                            if (srcEl) vSrc = srcEl.src || srcEl.getAttribute('src') || '';
                        }
                        if (!vSrc) continue;

                        var vw = vid.videoWidth || vid.clientWidth || 0;
                        var vh = vid.videoHeight || vid.clientHeight || 0;
                        var dur = (typeof vid.duration === 'number' && isFinite(vid.duration)) ? vid.duration : 0;
                        var hasControls = !!(vid.hasAttribute('controls') || vid.controls);

                        // Check element & immediate ancestors for avatar/UI markers
                        var metaStr = (vSrc + ' ' + (vid.className || '') + ' ' + (vid.getAttribute('aria-label') || '')).toLowerCase();
                        var p = vid.parentElement;
                        for (var depth = 0; depth < 3 && p && p !== searchRoot; depth++) {
                            metaStr += ' ' + (p.className || '') + ' ' + (p.getAttribute('aria-label') || '') + ' ' + (p.getAttribute('data-testid') || '');
                            p = p.parentElement;
                        }
                        if (avatarRe.test(metaStr)) continue;

                        // Skip small/square looping avatars without player controls (e.g. Boone 480x480 ~5s)
                        if (!hasControls && vw > 0 && vh > 0 && vw === vh && vw <= 512 && dur > 0 && dur < 8.0) continue;
                        if (vw > 0 && vh > 0 && vw < 180 && vh < 180) continue;

                        videoCandidates.push({
                            src: vSrc,
                            width: vw,
                            height: vh,
                            duration: dur,
                            hasControls: hasControls,
                            idx: v2
                        });
                    }
                    // Sort: hasControls first, then longest duration, then largest resolution, then latest in DOM
                    videoCandidates.sort(function(a, b) {
                        if (b.hasControls !== a.hasControls) return b.hasControls ? 1 : -1;
                        if (b.duration !== a.duration) return b.duration - a.duration;
                        var areaA = a.width * a.height;
                        var areaB = b.width * b.height;
                        if (areaB !== areaA) return areaB - areaA;
                        return b.idx - a.idx;
                    });
                    for (var vc = 0; vc < videoCandidates.length; vc++) {
                        inlineVideos.push({
                            src: videoCandidates[vc].src,
                            width: videoCandidates[vc].width,
                            height: videoCandidates[vc].height,
                            duration: videoCandidates[vc].duration
                        });
                    }

                    var canvases = searchRoot.querySelectorAll('canvas, iframe');
                    for (var c = 0; c < canvases.length; c++) {
                        if (canvases[c].getAttribute('data-courier-old') !== '1') {
                            hasCanvas = true;
                            break;
                        }
                    }
                    break;
                }

                // Fallback: compare chat container text before & after prompt
                var promptInText = false;
                var rootEl = document.querySelector('main') || document.body;
                var curChatText = rootEl ? (rootEl.innerText || '').replace(/\s+/g, ' ').trim() : '';
                if (promptSnippet && promptSnippet.length >= 4 && curChatText) {
                    var oldText = window.__courierOldChatText || '';
                    var searchStart = 0;
                    if (oldText && curChatText.indexOf(oldText) === 0) {
                        searchStart = oldText.length;
                    }
                    var pIdx = curChatText.indexOf(promptSnippet, searchStart);
                    if (pIdx === -1 && curChatText.length > oldText.length) {
                        pIdx = curChatText.lastIndexOf(promptSnippet);
                    }
                    if (pIdx !== -1) {
                        promptInText = true;
                        if (!hasNew) {
                            var afterPrompt = curChatText.slice(pIdx + promptSnippet.length).trim();
                            // Strip common trailing composer UI labels
                            afterPrompt = afterPrompt.replace(/\s*(Send|Stop|Kirim pesan|Ask anything|Type a message.*)$/i, '').trim();
                            afterPrompt = stripPromptAndLabels(afterPrompt, fullPrompt);
                            if (afterPrompt.length >= 2) {
                                hasNew = true;
                                newText = afterPrompt;
                            }
                        }
                    }
                }

                return JSON.stringify({
                    totalCount: bubbles.length,
                    hasNew: hasNew,
                    hasPromptInDom: !!lastPromptEl || promptInText,
                    newText: newText,
                    downloadLinks: downloadLinks,
                    inlineImages: inlineImages,
                    inlineVideos: inlineVideos,
                    hasCanvas: hasCanvas,
                    generating: generating
                });
            })($oldSigsJson, $quotedPromptSnippet, $quotedFullPrompt);
        """.trimIndent()
    }

    const val FIND_ATTACH_TARGETS_JS = """
        (function() {
            function describeEl(el) {
                if (!el) return null;
                var r = el.getBoundingClientRect();
                return {
                    tag: el.tagName || '',
                    type: el.type || '',
                    id: el.id || '',
                    className: (typeof el.className === 'string' ? el.className : '').slice(0, 80),
                    aria: el.getAttribute('aria-label') || '',
                    testId: el.getAttribute('data-testid') || '',
                    left: r.left,
                    top: r.top,
                    width: r.width,
                    height: r.height
                };
            }

            var fileInput = document.querySelector('input[type="file"]');
            var attachSelectors = [
                'button[data-testid*="attach" i]',
                'button[data-testid*="upload" i]',
                'button[aria-label*="attach" i]',
                'button[aria-label*="upload" i]',
                'button[aria-label*="file" i]',
                'button[aria-label*="lampir" i]',
                'button[aria-label*="unggah" i]',
                'button[aria-label*="add" i]',
                'button[aria-label*="plus" i]'
            ];
            var attachBtn = null;
            for (var i = 0; i < attachSelectors.length; i++) {
                var b = document.querySelector(attachSelectors[i]);
                if (b && !b.disabled) {
                    var br = b.getBoundingClientRect();
                    if (br.width > 0 && br.height > 0) {
                        attachBtn = b;
                        break;
                    }
                }
            }
            if (!attachBtn) {
                var ta = document.querySelector('textarea');
                var composer = ta ? (ta.closest('form') || (ta.parentElement && ta.parentElement.parentElement) || ta.parentElement) : null;
                if (composer) {
                    var btns = composer.querySelectorAll('button');
                    for (var j = 0; j < btns.length; j++) {
                        var cb = btns[j];
                        var aria = (cb.getAttribute('aria-label') || '').toLowerCase();
                        var tid = (cb.getAttribute('data-testid') || '').toLowerCase();
                        if (aria.indexOf('send') !== -1 || aria.indexOf('kirim') !== -1 || aria.indexOf('stop') !== -1 || tid.indexOf('send') !== -1 || tid.indexOf('stop') !== -1) continue;
                        var cbr = cb.getBoundingClientRect();
                        if (!cb.disabled && cbr.width > 0 && cbr.height > 0) {
                            attachBtn = cb;
                            break;
                        }
                    }
                }
            }

            return JSON.stringify({
                fileInput: describeEl(fileInput),
                attachBtn: describeEl(attachBtn)
            });
        })();
    """

    const val PREPARE_FILE_INPUT_FOR_TAP_JS = """
        (function() {
            var el = document.querySelector('input[type="file"]');
            if (!el) return JSON.stringify({ found: false });
            el.setAttribute('data-prev-style', el.getAttribute('style') || '');
            el.style.position = 'fixed';
            el.style.left = '16px';
            el.style.top = '16px';
            el.style.width = '64px';
            el.style.height = '64px';
            el.style.display = 'block';
            el.style.visibility = 'visible';
            el.style.opacity = '0.01';
            el.style.zIndex = '2147483647';
            el.style.pointerEvents = 'auto';
            var r = el.getBoundingClientRect();
            return JSON.stringify({
                found: true,
                tag: el.tagName || '',
                type: el.type || '',
                id: el.id || '',
                className: (typeof el.className === 'string' ? el.className : '').slice(0, 80),
                left: r.left,
                top: r.top,
                width: r.width,
                height: r.height
            });
        })();
    """

    const val RESTORE_FILE_INPUT_JS = """
        (function() {
            var el = document.querySelector('input[type="file"]');
            if (!el) return;
            if (el.hasAttribute('data-prev-style')) {
                var prev = el.getAttribute('data-prev-style');
                if (prev) el.setAttribute('style', prev);
                else el.removeAttribute('style');
                el.removeAttribute('data-prev-style');
            }
        })();
    """

    const val TRIGGER_FILE_ATTACH_JS = """
        (function() {
            var fileInput = document.querySelector('input[type="file"]');
            if (fileInput) {
                fileInput.click();
                return 'CLICKED_INPUT';
            }
            return 'NO_INPUT';
        })();
    """

    fun buildFetchBlobToWindowJs(blobUrl: String, varName: String): String {
        val quotedUrl = JSONObject.quote(blobUrl)
        return """
            (function(url) {
                window['$varName'] = null;
                fetch(url).then(function(r) { return r.blob(); }).then(function(blob) {
                    var reader = new FileReader();
                    reader.onloadend = function() {
                        window['$varName'] = reader.result || 'ERROR:empty';
                    };
                    reader.onerror = function() {
                        window['$varName'] = 'ERROR:read';
                    };
                    reader.readAsDataURL(blob);
                }).catch(function(err) {
                    window['$varName'] = 'ERROR:' + (err && err.message ? err.message : 'fetch');
                });
            })($quotedUrl);
        """.trimIndent()
    }

    fun buildCaptureImgCanvasToWindowJs(imgSrc: String, varName: String): String {
        val quotedSrc = JSONObject.quote(imgSrc)
        return """
            (function(targetSrc) {
                window['$varName'] = null;
                try {
                    var imgs = document.querySelectorAll('img');
                    var found = null;
                    for (var i = imgs.length - 1; i >= 0; i--) {
                        if ((imgs[i].currentSrc || imgs[i].src || '') === targetSrc) {
                            found = imgs[i];
                            break;
                        }
                    }
                    if (!found) {
                        window['$varName'] = 'ERROR:img_not_found';
                        return;
                    }
                    var w = found.naturalWidth || found.width;
                    var h = found.naturalHeight || found.height;
                    if (!w || !h) {
                        window['$varName'] = 'ERROR:img_zero_size';
                        return;
                    }
                    var canvas = document.createElement('canvas');
                    canvas.width = w;
                    canvas.height = h;
                    var ctx = canvas.getContext('2d');
                    ctx.drawImage(found, 0, 0);
                    window['$varName'] = canvas.toDataURL('image/png');
                } catch (e) {
                    window['$varName'] = 'ERROR:' + (e && e.message ? e.message : 'canvas');
                }
            })($quotedSrc);
        """.trimIndent()
    }

    const val CLICK_CANVAS_PLAY_JS = """
        (function() {
            function getDocs() {
                var docs = [document];
                var iframes = document.querySelectorAll('iframe');
                for (var i = 0; i < iframes.length; i++) {
                    try {
                        if (iframes[i].contentDocument) docs.push(iframes[i].contentDocument);
                    } catch (e) {}
                }
                return docs;
            }
            var playRe = /\b(play|replay|putar|ulangi)\b/i;
            var docs = getDocs();
            for (var d = docs.length - 1; d >= 0; d--) {
                var btns = docs[d].querySelectorAll('button, [role="button"]');
                for (var i = btns.length - 1; i >= 0; i--) {
                    var b = btns[i];
                    if (b.disabled || b.getAttribute('aria-disabled') === 'true') continue;
                    var txt = (b.innerText || '').trim();
                    var aria = (b.getAttribute('aria-label') || '').trim();
                    if (playRe.test(txt) || playRe.test(aria)) {
                        b.click();
                        return 'CLICKED_PLAY:' + (txt || aria);
                    }
                }
            }
            return 'NO_PLAY_BUTTON';
        })();
    """

    const val CHECK_CANVAS_DOWNLOAD_READY_JS = """
        (function() {
            function getDocs() {
                var docs = [document];
                var iframes = document.querySelectorAll('iframe');
                for (var i = 0; i < iframes.length; i++) {
                    try {
                        if (iframes[i].contentDocument) docs.push(iframes[i].contentDocument);
                    } catch (e) {}
                }
                return docs;
            }
            var dlRe = /(download\s*(video|\.webm)?|unduh\s*video)/i;
            var busyRe = /(recording|merekam|preparing|loading|wait|menunggu)/i;
            var docs = getDocs();
            for (var d = docs.length - 1; d >= 0; d--) {
                var doc = docs[d];
                var btns = doc.querySelectorAll('button, a, [role="button"]');
                for (var i = btns.length - 1; i >= 0; i--) {
                    var b = btns[i];
                    var txt = (b.innerText || '').trim();
                    var aria = (b.getAttribute('aria-label') || '').trim();
                    if (dlRe.test(txt) || dlRe.test(aria)) {
                        var isDisabled = !!b.disabled || b.getAttribute('aria-disabled') === 'true' || busyRe.test(txt);
                        var parentTxt = b.parentElement ? (b.parentElement.innerText || '') : '';
                        var hasReady = /\bready\b/i.test(parentTxt) || /\bready\b/i.test(txt);
                        return JSON.stringify({
                            found: true,
                            enabled: !isDisabled,
                            hasReady: hasReady,
                            label: txt || aria
                        });
                    }
                }
            }
            return JSON.stringify({ found: false, enabled: false, hasReady: false, label: '' });
        })();
    """

    const val CLICK_CANVAS_DOWNLOAD_JS = """
        (function() {
            function getDocs() {
                var docs = [document];
                var iframes = document.querySelectorAll('iframe');
                for (var i = 0; i < iframes.length; i++) {
                    try {
                        if (iframes[i].contentDocument) docs.push(iframes[i].contentDocument);
                    } catch (e) {}
                }
                return docs;
            }
            var dlRe = /(download\s*(video|\.webm)?|unduh\s*video)/i;
            var busyRe = /(recording|merekam|preparing|loading|wait|menunggu)/i;
            var docs = getDocs();
            for (var d = docs.length - 1; d >= 0; d--) {
                var btns = docs[d].querySelectorAll('button, a, [role="button"]');
                for (var i = btns.length - 1; i >= 0; i--) {
                    var b = btns[i];
                    var txt = (b.innerText || '').trim();
                    var aria = (b.getAttribute('aria-label') || '').trim();
                    if (dlRe.test(txt) || dlRe.test(aria)) {
                        var isDisabled = !!b.disabled || b.getAttribute('aria-disabled') === 'true' || busyRe.test(txt);
                        if (isDisabled) return 'NOT_READY';
                        b.click();
                        return 'CLICKED_DOWNLOAD:' + (txt || aria);
                    }
                }
            }
            return 'NOT_FOUND';
        })();
    """

    const val AUTO_CLICK_ALLOW_UPLOAD_JS = """
        (function() {
            var allowRe = /^(izinkan|allow|yes,?\s*allow|confirm|setuju)$/i;
            var contextRe = /(unggah|upload|tautan publik|public link|boone|file ini|this file)/i;
            var dialogs = document.querySelectorAll('[role="dialog"], [role="alertdialog"], [aria-modal="true"]');
            for (var d = 0; d < dialogs.length; d++) {
                var dlg = dialogs[d];
                var dText = (dlg.innerText || '');
                if (!contextRe.test(dText)) continue;
                var btns = dlg.querySelectorAll('button, [role="button"]');
                for (var i = 0; i < btns.length; i++) {
                    var b = btns[i];
                    if (b.disabled) continue;
                    var txt = (b.innerText || '').trim();
                    var aria = (b.getAttribute('aria-label') || '').trim();
                    if (allowRe.test(txt) || allowRe.test(aria)) {
                        b.click();
                        return 'CLICKED_ALLOW:' + (txt || aria);
                    }
                }
            }
            // Fallback: check any visible button whose exact text is Izinkan / Allow when upload context text is on page
            if (contextRe.test(document.body ? (document.body.innerText || '') : '')) {
                var allBtns = document.querySelectorAll('button');
                for (var j = 0; j < allBtns.length; j++) {
                    var ab = allBtns[j];
                    if (ab.disabled) continue;
                    var atxt = (ab.innerText || '').trim();
                    if (allowRe.test(atxt)) {
                        ab.click();
                        return 'CLICKED_ALLOW:' + atxt;
                    }
                }
            }
            return 'NO_DIALOG';
        })();
    """

    const val CLICK_VIDEO_DOWNLOAD_CARD_JS = """
        (function() {
            var els = document.querySelectorAll('a[href], button, [role="button"]');
            for (var i = els.length - 1; i >= 0; i--) {
                var el = els[i];
                if (el.getAttribute('data-courier-old') === '1') continue;
                var txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
                if (/(download|unduh)/i.test(txt) && /\.(mp4|webm|mov)/i.test(txt)) {
                    el.click();
                    return 'CLICKED_CARD:' + txt.slice(0, 80);
                }
            }
            return 'NO_CARD';
        })();
    """
}

object WebViewConfigurator {

    @SuppressLint("SetJavaScriptEnabled")
    fun configure(webView: WebView) {
        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true

        // Replace WebView marker "; wv" with standard Chrome Android User-Agent
        val defaultUa = settings.userAgentString ?: ""
        settings.userAgentString = defaultUa.replace("; wv", "")

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)
    }
}

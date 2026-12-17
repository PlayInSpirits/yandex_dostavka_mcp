package ru.playinspirits.yandexedamcp

object DomScriptBuilder {

    fun installPassiveNetworkObserverScript(): String = """
        (function() {
          try {
            if (window.__mcpNetInstalled) return JSON.stringify({ installed: true, reused: true });
            window.__mcpNetInstalled = true;
            window.__mcpNetLog = [];

            function interestingPath(rawUrl) {
              var s = String(rawUrl || '').split('?')[0];
              return /cart|menu|catalog|item|product|retail|address/i.test(s);
            }

            function safePath(rawUrl) {
              try {
                var u = new URL(String(rawUrl || ''), location.origin);
                return u.pathname;
              } catch (e) {
                return String(rawUrl || '').split('?')[0].slice(0, 120);
              }
            }

            function pushEvent(ev) {
              if (!window.__mcpNetLog) window.__mcpNetLog = [];
              if (window.__mcpNetLog.length < 40) window.__mcpNetLog.push(ev);
            }

            var origFetch = window.fetch;
            if (typeof origFetch === 'function') {
              window.fetch = function(input, init) {
                var url = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                var method = ((init && init.method) || (input && input.method) || 'GET').toUpperCase();
                var track = interestingPath(url);
                var p = safePath(url);
                return origFetch.apply(this, arguments).then(function(resp) {
                  if (track) {
                    var status = resp ? resp.status : null;
                    try {
                      resp.clone().json().then(function(data) {
                        var keys = (data && typeof data === 'object' && !Array.isArray(data)) ? Object.keys(data).slice(0, 12) : [];
                        pushEvent({ tsMs: Date.now(), method: method, path: p, status: status, observable: true, responseTopKeys: keys, error: null });
                      }).catch(function() {
                        pushEvent({ tsMs: Date.now(), method: method, path: p, status: status, observable: true, responseTopKeys: [], error: null });
                      });
                    } catch (e) {
                      pushEvent({ tsMs: Date.now(), method: method, path: p, status: status, observable: true, responseTopKeys: [], error: null });
                    }
                  }
                  return resp;
                }).catch(function(err) {
                  if (track) {
                    pushEvent({ tsMs: Date.now(), method: method, path: p, status: null, observable: true, responseTopKeys: [], error: String(err).slice(0, 120) });
                  }
                  throw err;
                });
              };
            }

            var origOpen = XMLHttpRequest.prototype.open;
            var origSend = XMLHttpRequest.prototype.send;
            XMLHttpRequest.prototype.open = function(method, url) {
              this.__mcpMethod = String(method || 'GET').toUpperCase();
              this.__mcpUrl = String(url || '');
              return origOpen.apply(this, arguments);
            };
            XMLHttpRequest.prototype.send = function() {
              var xhr = this;
              var url = xhr.__mcpUrl || '';
              if (interestingPath(url)) {
                xhr.addEventListener('loadend', function() {
                  var keys = [];
                  try {
                    if (xhr.responseText && xhr.responseText[0] === '{') {
                      keys = Object.keys(JSON.parse(xhr.responseText)).slice(0, 12);
                    }
                  } catch (e) {}
                  pushEvent({
                    tsMs: Date.now(),
                    method: xhr.__mcpMethod || 'GET',
                    path: safePath(url),
                    status: xhr.status || null,
                    observable: true,
                    responseTopKeys: keys,
                    error: null
                  });
                });
              }
              return origSend.apply(this, arguments);
            };

            return JSON.stringify({ installed: true, reused: false });
          } catch (e) {
            return JSON.stringify({ installed: false, error: String(e) });
          }
        })();
    """.trimIndent()

    fun drainPassiveNetworkObserverScript(): String = """
        (function() {
          try {
            var items = Array.isArray(window.__mcpNetLog) ? window.__mcpNetLog.slice() : [];
            window.__mcpNetLog = [];
            return JSON.stringify({ events: items });
          } catch (e) {
            return JSON.stringify({ events: [], error: String(e) });
          }
        })();
    """.trimIndent()

    fun sessionAndAddressCheckScript(): String = """
        (function() {
          try {
            var href = String(location.href || '');
            var text = (document.body && document.body.innerText) ? document.body.innerText : '';
            if (href.indexOf('showcaptcha') !== -1 ||
                document.querySelector('.CheckboxCaptcha, [class*="SmartCaptcha"], iframe[src*="captcha"]') ||
                /подтвердите,\s*что\s*запросы\s*отправляли\s*вы|я\s*не\s*робот/i.test(text)) {
              return JSON.stringify({ state: 'CAPTCHA', url: href });
            }
            if (/доступ\s*ограничен|слишком\s*много\s*запросов/i.test(text)) {
              return JSON.stringify({ state: 'RESTRICTED', url: href });
            }
            if (text.trim().length < 40) {
              return JSON.stringify({ state: 'LOADING', url: href });
            }
            var els = Array.from(document.querySelectorAll('button, a'));
            var hasLoginBtn = els.some(function(el) {
              var r = el.getBoundingClientRect();
              if (r.width <= 0 || r.height <= 0 || r.top > 200) return false;
              var t = (el.innerText || '').trim().toLowerCase();
              return t === 'войти' || t === 'log in' || t === 'sign in';
            });
            if (hasLoginBtn) {
              return JSON.stringify({ state: 'NOT_LOGGED_IN', url: href });
            }

            var addrEl = document.querySelector('[data-testid*="address"], [aria-label*="адрес" i], button[class*="address" i], a[class*="address" i]');
            var addrText = addrEl ? (addrEl.innerText || addrEl.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim().slice(0, 80) : '';
            var missingAddr = /укажите\s+адрес|куда\s+доставить|выберите\s+адрес\s+доставки/i.test(addrText || text.slice(0, 600));
            if (missingAddr) {
              return JSON.stringify({
                state: 'ADDRESS_NOT_SET',
                addressText: addrText || 'Укажите адрес',
                url: href
              });
            }

            return JSON.stringify({
              state: 'AUTHORIZED',
              addressText: addrText || 'адрес установлен (не распознан в шапке)',
              url: href
            });
          } catch (e) {
            return JSON.stringify({ state: 'ERROR', detail: String(e) });
          }
        })();
    """.trimIndent()

    fun productCardActionScript(expectedProductId: String, usePointerEvents: Boolean = false): String {
        val safeId = expectedProductId.replace("'", "")
        val dispatchMode = if (usePointerEvents) "true" else "false"
        return """
            (function() {
              try {
                var expectedId = '$safeId';
                var usePointer = $dispatchMode;
                var href = String(location.href || '');
                var bodyText = (document.body && document.body.innerText) ? document.body.innerText : '';

                if (href.indexOf('showcaptcha') !== -1 ||
                    document.querySelector('.CheckboxCaptcha, [class*="SmartCaptcha"], iframe[src*="captcha"]') ||
                    /подтвердите,\s*что\s*запросы\s*отправляли\s*вы|я\s*не\s*робот/i.test(bodyText)) {
                  return JSON.stringify({ state: 'CAPTCHA', productId: expectedId, url: href });
                }
                if (/доступ\s*ограничен|слишком\s*много\s*запросов/i.test(bodyText)) {
                  return JSON.stringify({ state: 'RESTRICTED', productId: expectedId, url: href });
                }

                function isVisible(el) {
                  if (!el) return false;
                  var r = el.getBoundingClientRect();
                  var s = window.getComputedStyle(el);
                  return r.width > 0 && r.height > 0 && s.visibility !== 'hidden' && s.display !== 'none';
                }

                var headerEls = Array.from(document.querySelectorAll('button, a'));
                var hasLoginBtn = headerEls.some(function(el) {
                  var r = el.getBoundingClientRect();
                  if (r.width <= 0 || r.height <= 0 || r.top > 180) return false;
                  var t = (el.innerText || '').trim().toLowerCase();
                  return t === 'войти' || t === 'log in';
                });
                if (hasLoginBtn) {
                  return JSON.stringify({ state: 'AUTH_REQUIRED', productId: expectedId, url: href });
                }

                var addrEl = document.querySelector('[data-testid*="address"], [aria-label*="адрес" i]');
                var addrText = addrEl ? (addrEl.innerText || addrEl.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim().slice(0, 80) : '';
                if (/укажите\s+адрес|куда\s+доставить/i.test(addrText)) {
                  return JSON.stringify({
                    state: 'ADDRESS_REQUIRED',
                    productId: expectedId,
                    addressText: addrText,
                    url: href
                  });
                }

                if (/страница\s*не\s*найдена|товар\s*не\s*найден|такого\s*товара\s*нет/i.test(bodyText)) {
                  return JSON.stringify({ state: 'NOT_FOUND', productId: expectedId, url: href, addressText: addrText });
                }

                var cardRoot =
                  document.querySelector('[data-testid="product-full-card"]') ||
                  document.querySelector('[data-testid="desktop-popup"]') ||
                  document.querySelector('[role="dialog"]');

                if (!cardRoot) {
                  var titleEl = document.querySelector('[data-testid="product-full-card-name"], main h1, h1');
                  if (titleEl && !titleEl.closest('header, nav, [role="navigation"]')) {
                    cardRoot = titleEl.closest('section, article, main') || titleEl.parentElement;
                  }
                }

                if (!cardRoot) {
                  return JSON.stringify({ state: 'WAITING', productId: expectedId, url: href, detail: 'cardRoot not ready' });
                }

                var cardTitleEl = cardRoot.querySelector('[data-testid="product-full-card-name"], h1') || cardRoot;
                var cardTitle = (cardTitleEl.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 80);
                var cardText = (cardRoot.innerText || '').replace(/\s+/g, ' ');

                if (/нет\s*в\s*наличии|товар\s*закончился|разобрали/i.test(cardText)) {
                  return JSON.stringify({
                    state: 'OUT_OF_STOCK',
                    productId: expectedId,
                    cardTitle: cardTitle,
                    addressText: addrText,
                    url: href
                  });
                }

                var decEl = cardRoot.querySelector(
                  '[data-testid="amount-select-decrement"], [data-testid*="decrement"], button[aria-label*="Уменьшить" i], button[aria-label*="Убрать" i]'
                );
                if (decEl && isVisible(decEl)) {
                  var qtyText = (cardRoot.querySelector('[data-testid*="amount"], [data-testid*="counter"]')?.innerText || '').trim();
                  return JSON.stringify({
                    state: 'ALREADY_IN_CART',
                    productId: expectedId,
                    cardTitle: cardTitle,
                    qty: qtyText || '>=1',
                    addressText: addrText,
                    url: href
                  });
                }

                var forbiddenRe = /(перейти\s+в\s+корзину|корзина|оформить|оплат|заказать|перейти\s+к\s+оплате|подтвердить|войти|укажите\s+адрес|куда\s+доставить|удалить|уменьшить|убрать|каталог|поиск)/i;
                var allowTextRe = /^(добавить(\s+[\d\s.,]+₽)?|в\s+корзину(\s+[\d\s.,]+₽)?|\+\s*[\d\s.,]+₽)$/i;
                var preferredIds = ['product-full-card-add-to-cart', 'add-to-cart'];

                var candidates = Array.from(cardRoot.querySelectorAll('button, [role="button"]'));
                var chosen = null;
                var chosenInfo = '';

                for (var i = 0; i < candidates.length; i++) {
                  var el = candidates[i];
                  if (!isVisible(el) || el.disabled) continue;
                  if (el.closest('header, nav, [role="navigation"], footer')) continue;
                  var elHref = (el.getAttribute('href') || (el.closest('a') && el.closest('a').getAttribute('href')) || '').toLowerCase();
                  if (elHref.indexOf('/cart') !== -1 || elHref.indexOf('/checkout') !== -1) continue;

                  var tid = (el.getAttribute('data-testid') || '').toLowerCase();
                  if (tid.indexOf('cart-button') !== -1 || tid.indexOf('checkout') !== -1) continue;

                  var txt = (el.innerText || '').replace(/\s+/g, ' ').trim();
                  var aria = (el.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim();
                  var combined = (txt + ' ' + aria).trim();
                  if (forbiddenRe.test(combined)) continue;

                  if (preferredIds.indexOf(tid) !== -1 || allowTextRe.test(txt) || allowTextRe.test(aria)) {
                    chosen = el;
                    chosenInfo = (tid ? '[data-testid=' + tid + ']' : 'button') + ' "' + (txt || aria).slice(0, 40) + '"';
                    break;
                  }
                }

                if (!chosen) {
                  var debugBtns = candidates.filter(isVisible).slice(0, 6).map(function(b) {
                    return (b.getAttribute('data-testid') || '') + ':' + (b.innerText || b.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim().slice(0, 28);
                  });
                  return JSON.stringify({
                    state: 'WAITING',
                    productId: expectedId,
                    cardTitle: cardTitle,
                    addressText: addrText,
                    url: href,
                    btns: debugBtns
                  });
                }

                chosen.scrollIntoView({ block: 'center' });
                if (usePointer) {
                  var rect = chosen.getBoundingClientRect();
                  var cx = rect.left + rect.width / 2;
                  var cy = rect.top + rect.height / 2;
                  ['pointerdown', 'mousedown', 'pointerup', 'mouseup', 'click'].forEach(function(type) {
                    var Ev = (type.indexOf('pointer') === 0 && typeof PointerEvent === 'function') ? PointerEvent : MouseEvent;
                    chosen.dispatchEvent(new Ev(type, { bubbles: true, cancelable: true, clientX: cx, clientY: cy }));
                  });
                } else {
                  chosen.click();
                }

                return JSON.stringify({
                  state: 'CLICKED',
                  productId: expectedId,
                  cardTitle: cardTitle,
                  matchedElement: chosenInfo,
                  dispatchMode: usePointer ? 'pointer+mouse' : 'click',
                  addressText: addrText,
                  url: href
                });
              } catch (e) {
                return JSON.stringify({ state: 'ERROR', productId: expectedId, detail: String(e) });
              }
            })();
        """.trimIndent()
    }

    fun storeCatalogCardInspectScript(expectedProductId: String): String {
        val safeId = expectedProductId.replace("'", "")
        return """
            (function() {
              try {
                var expectedId = '$safeId';
                var href = String(location.href || '');
                var bodyText = (document.body && document.body.innerText) ? document.body.innerText : '';
                if (/укажите\s+адрес|куда\s+доставить/i.test(bodyText.slice(0, 600))) {
                  return JSON.stringify({ state: 'ADDRESS_REQUIRED', url: href });
                }
                var link = document.querySelector('a[href*="' + expectedId + '"]');
                if (!link) {
                  return JSON.stringify({ state: 'PRODUCT_CARD_NOT_IN_VIEWPORT', url: href });
                }
                var card = link.closest('[data-testid*="product"], article, li') || link.parentElement;
                var btn = card ? card.querySelector('button') : null;
                var btnText = btn ? (btn.innerText || btn.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim() : '';
                if (btn && !/корзин|оформить|удалить|уменьшить|убрать/i.test(btnText) && /(добавить|\+)/i.test(btnText)) {
                  btn.scrollIntoView({ block: 'center' });
                  btn.click();
                  return JSON.stringify({ state: 'CLICKED_IN_STORE', url: href, matchedElement: btnText.slice(0, 40) });
                }
                return JSON.stringify({ state: 'NO_VALID_BUTTON_IN_STORE_CARD', url: href, btnText: btnText.slice(0, 40) });
              } catch (e) {
                return JSON.stringify({ state: 'ERROR', detail: String(e) });
              }
            })();
        """.trimIndent()
    }

    fun openStoreCartDrawerScript(): String = """
        (function() {
          try {
            var href = String(location.href || '');
            var btn = document.querySelector('[data-testid="cart-button"], a[href*="/cart"]');
            if (btn) {
              btn.click();
              return JSON.stringify({ opened: true, method: 'cart-button', url: href });
            }
            var btns = Array.from(document.querySelectorAll('button, a'));
            for (var i = 0; i < btns.length; i++) {
              var t = (btns[i].innerText || '').replace(/\s+/g, ' ').trim();
              if (/корзин/i.test(t)) {
                btns[i].click();
                return JSON.stringify({ opened: true, method: 'text:' + t.slice(0, 30), url: href });
              }
            }
            return JSON.stringify({ opened: false, url: href });
          } catch (e) {
            return JSON.stringify({ opened: false, detail: String(e) });
          }
        })();
    """.trimIndent()

    fun readCartScript(): String = """
        (function() {
          try {
            var href = String(location.href || '');
            var bodyText = (document.body && document.body.innerText) ? document.body.innerText : '';
            if (href.indexOf('showcaptcha') !== -1 ||
                /подтвердите,\s*что\s*запросы\s*отправляли\s*вы|я\s*не\s*робот/i.test(bodyText)) {
              return JSON.stringify({ state: 'CAPTCHA', route: href });
            }
            if (/укажите\s+адрес|куда\s+доставить|выберите\s+адрес\s+доставки/i.test(bodyText.slice(0, 800))) {
              return JSON.stringify({
                state: 'UNREADABLE',
                route: href,
                reason: 'Экран корзины требует указать адрес («Укажите адрес»)'
              });
            }

            var itemNodes = Array.from(document.querySelectorAll('[data-testid="cart-item"], [data-testid*="cart-item"]'));
            var rows = itemNodes.filter(function(node) {
              return !node.parentElement || !node.parentElement.closest('[data-testid="cart-item"]');
            });

            var parsed = [];
            for (var i = 0; i < rows.length; i++) {
              var row = rows[i];
              var nameEl = row.querySelector('[data-testid="cart-item-name"], [class*="name" i], [class*="title" i]') || row;
              var name = (nameEl.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 80);
              if (!name) continue;

              var linkEl = row.querySelector('a[href*="/product/"]');
              var pid = null;
              if (linkEl) {
                var m = (linkEl.getAttribute('href') || '').match(/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i);
                if (m) pid = m[0];
              }

              var qtyEl = row.querySelector('[data-testid*="amount-select-value"], [data-testid*="quantity"], [data-testid*="counter"]');
              var qtyRaw = qtyEl ? (qtyEl.innerText || '').trim() : '';
              var qtyMatch = qtyRaw.match(/\d+/);
              var qty = qtyMatch ? parseInt(qtyMatch[0], 10) : 1;

              parsed.push({ name: name, productId: pid, quantity: qty });
            }

            if (parsed.length > 0) {
              return JSON.stringify({ state: 'ITEMS_READ', route: href, items: parsed });
            }

            if (/корзина\s+пуста|в\s+корзине\s+пока\s+пусто|соберите\s+корзину/i.test(bodyText)) {
              return JSON.stringify({ state: 'EMPTY', route: href, reason: 'явный текст пустой корзины' });
            }

            return JSON.stringify({
              state: 'LOADING',
              route: href,
              snippet: bodyText.replace(/\s+/g, ' ').trim().slice(0, 140)
            });
          } catch (e) {
            return JSON.stringify({ state: 'UNREADABLE', route: String(location.href || ''), reason: String(e) });
          }
        })();
    """.trimIndent()
}

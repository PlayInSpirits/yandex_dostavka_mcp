package ru.playinspirits.yandexedamcp

object DomScriptBuilder {

    fun installPassiveNetworkObserverScript(): String = """
        (function() {
          try {
            if (window.__mcpNetInstalled) return JSON.stringify({ installed: true, reused: true });
            window.__mcpNetInstalled = true;
            window.__mcpNetLog = [];
            window.__mcpLastCart = null;
            window.__mcpLastProduct = null;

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

            function extractTextField(v) {
              if (!v) return '';
              if (typeof v === 'string') return v;
              if (typeof v === 'object') return String(v.value || v.text || v.title || v.name || '');
              return '';
            }

            function extractCartFromPayload(path, data) {
              if (!data || typeof data !== 'object') return;
              if (!/(\/cart\/v\d+\/(full-carts|multi-carts)|\/api\/v\d+\/cart|eats-cart)/i.test(path)) return;
              var rawItems = [];
              var placeSlug = '';

              function collectCartObj(c) {
                if (!c || typeof c !== 'object') return;
                if (!placeSlug && (c.place_slug || (c.place && c.place.slug))) {
                  placeSlug = String(c.place_slug || c.place.slug);
                }
                if (Array.isArray(c.items)) {
                  for (var i = 0; i < c.items.length; i++) {
                    var it = c.items[i];
                    if (!it || typeof it !== 'object') continue;
                    var mi = it.menu_item || it.item || it.product || {};
                    var nm = extractTextField(it.name) || extractTextField(it.title) || extractTextField(mi.name) || extractTextField(mi.title);
                    var pid = it.public_id || mi.public_id || it.origin_id || mi.origin_id || it.item_id || (it.id != null ? String(it.id) : null);
                    var qty = Number(it.quantity || it.count || 1);
                    if (nm || pid) {
                      rawItems.push({ name: String(nm || '').slice(0, 80), productId: pid ? String(pid) : null, quantity: isNaN(qty) ? 1 : qty });
                    }
                  }
                }
              }

              if (data.cart) collectCartObj(data.cart);
              if (Array.isArray(data.carts)) {
                for (var j = 0; j < data.carts.length; j++) {
                  collectCartObj(data.carts[j]);
                }
              }

              // Не перезатираем полные данные (с именами) менее информативным ответом без имён
              var prev = window.__mcpLastCart;
              var hasNames = rawItems.some(function(x) { return x.name && x.name.length > 0; });
              if (prev && prev.items && prev.items.length === rawItems.length && rawItems.length > 0 && !hasNames) {
                var prevHasNames = prev.items.some(function(x) { return x.name && x.name.length > 0; });
                if (prevHasNames && (Date.now() - prev.tsMs) < 15000) return;
              }

              window.__mcpLastCart = {
                tsMs: Date.now(),
                sourcePath: path,
                placeSlug: placeSlug,
                items: rawItems
              };
            }

            function extractProductFromPayload(path, data) {
              if (!data || typeof data !== 'object') return;
              if (!/\/api\/v\d+\/menu\/product/i.test(path)) return;
              var mi = data.menu_item || data.payload || null;
              if (mi && typeof mi === 'object') {
                window.__mcpLastProduct = {
                  tsMs: Date.now(),
                  name: String(mi.name || '').slice(0, 80),
                  publicId: mi.public_id ? String(mi.public_id) : null,
                  available: mi.available !== false && mi.in_stock !== false,
                  placeSlug: (data.place && data.place.slug) ? String(data.place.slug) : ''
                };
              }
            }

            function pushEvent(ev) {
              if (!window.__mcpNetLog) window.__mcpNetLog = [];
              if (window.__mcpNetLog.length < 50) window.__mcpNetLog.push(ev);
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
                        if (status === 200) {
                          extractCartFromPayload(p, data);
                          extractProductFromPayload(p, data);
                        }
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
                  var p = safePath(url);
                  try {
                    if (xhr.responseText && xhr.responseText[0] === '{') {
                      var data = JSON.parse(xhr.responseText);
                      keys = Object.keys(data).slice(0, 12);
                      if (xhr.status === 200) {
                        extractCartFromPayload(p, data);
                        extractProductFromPayload(p, data);
                      }
                    }
                  } catch (e) {}
                  pushEvent({
                    tsMs: Date.now(),
                    method: xhr.__mcpMethod || 'GET',
                    path: p,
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

    fun installManualRecorderScript(): String = """
        (function() {
          try {
            if (window.__mcpManualRecInstalled) return JSON.stringify({ installed: true, reused: true });
            window.__mcpManualRecInstalled = true;
            window.__mcpManualLog = [];

            document.addEventListener('click', function(ev) {
              try {
                if (!ev.isTrusted) return;
                var target = ev.target && ev.target.closest ? ev.target.closest('button, a, [role="button"]') : ev.target;
                if (!target) return;
                var tag = (target.tagName || '').toLowerCase();
                if (tag === 'input' || tag === 'textarea') return;
                var tid = target.getAttribute ? (target.getAttribute('data-testid') || '') : '';
                var aria = target.getAttribute ? (target.getAttribute('aria-label') || '') : '';
                var txt = (target.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 50);
                var inNav = !!(target.closest && target.closest('header, nav, [role="navigation"]'));
                var path = String(location.pathname || '');
                window.__mcpManualLog.push({
                  tsMs: Date.now(),
                  path: path,
                  tag: tag,
                  testId: tid,
                  ariaLabel: aria.slice(0, 50),
                  text: txt,
                  inNav: inNav
                });
                if (window.__mcpManualLog.length > 50) window.__mcpManualLog.shift();
              } catch (e) {}
            }, true);

            return JSON.stringify({ installed: true, reused: false });
          } catch (e) {
            return JSON.stringify({ installed: false, error: String(e) });
          }
        })();
    """.trimIndent()

    fun drainManualRecorderScript(): String = """
        (function() {
          try {
            var items = Array.isArray(window.__mcpManualLog) ? window.__mcpManualLog.slice() : [];
            window.__mcpManualLog = [];
            return JSON.stringify({ steps: items });
          } catch (e) {
            return JSON.stringify({ steps: [], error: String(e) });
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
            var visibleInteractive = els.filter(function(el) {
              var r = el.getBoundingClientRect();
              return r.width > 0 && r.height > 0;
            });
            if (visibleInteractive.length < 3) {
              return JSON.stringify({ state: 'LOADING', url: href });
            }
            var hasLoginBtn = visibleInteractive.some(function(el) {
              var r = el.getBoundingClientRect();
              if (r.top > 200) return false;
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

    fun productCardActionScript(
        expectedProductId: String,
        usePointerEvents: Boolean = false,
        targetQuantity: Int = 1
    ): String {
        val safeId = expectedProductId.replace("'", "")
        val dispatchMode = if (usePointerEvents) "true" else "false"
        val safeTargetQty = targetQuantity.coerceAtLeast(1)
        return """
            (function() {
              try {
                var expectedId = '$safeId';
                var usePointer = $dispatchMode;
                var targetQty = $safeTargetQty;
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

                var titleEl = document.querySelector('[data-testid="product-full-card-name"], main h1, h1');
                var cardTitle = titleEl ? (titleEl.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 80) : '';
                if (!cardTitle && window.__mcpLastProduct && window.__mcpLastProduct.name) {
                  cardTitle = window.__mcpLastProduct.name;
                }
                if (!cardTitle) {
                  return JSON.stringify({ state: 'WAITING', productId: expectedId, url: href, detail: 'product title not ready' });
                }

                if (/нет\s*в\s*наличии|товар\s*закончился|разобрали|будет\s*позже/i.test(bodyText.slice(0, 1500))) {
                  return JSON.stringify({
                    state: 'OUT_OF_STOCK',
                    productId: expectedId,
                    cardTitle: cardTitle,
                    addressText: addrText,
                    url: href
                  });
                }

                // Проверка, сколько уже лежит ЭТОГО товара в корзине (по точному ID в пассивном full-carts/cart).
                var passiveQty = 0;
                if (window.__mcpLastCart && Array.isArray(window.__mcpLastCart.items)) {
                  var existing = window.__mcpLastCart.items.find(function(it) {
                    return it.productId && String(it.productId).toLowerCase() === expectedId.toLowerCase() && it.quantity >= 1;
                  });
                  if (existing) {
                    passiveQty = Number(existing.quantity) || 1;
                    if (passiveQty >= targetQty) {
                      return JSON.stringify({
                        state: 'ALREADY_IN_CART',
                        productId: expectedId,
                        cardTitle: cardTitle,
                        qty: String(passiveQty),
                        addressText: addrText,
                        url: href
                      });
                    }
                  }
                }

                function isInRecommendationCard(el) {
                  if (!el || !el.closest) return false;
                  return !!el.closest('[data-testid*="product-card-v2"], [data-testid="product-card-root"], [data-testid*="carousel" i], [data-testid*="similar" i], [data-testid*="recommend" i]');
                }

                // Счётчик уменьшения ТОЛЬКО у главной карточки (строго вне header/nav и вне мини-карточек рекомендаций!)
                var allDecs = Array.from(document.querySelectorAll(
                  '[data-testid="amount-select-decrement"], [data-testid*="decrement"], button[aria-label*="Уменьшить" i], button[aria-label*="Убрать" i]'
                ));
                var mainDec = allDecs.find(function(el) {
                  if (!isVisible(el)) return false;
                  if (el.closest('header, nav, [role="navigation"]')) return false;
                  if (isInRecommendationCard(el)) return false;
                  var dtid = (el.getAttribute('data-testid') || '').toLowerCase();
                  if (dtid.indexOf('product-card-v2') !== -1) return false;
                  return true;
                });
                if (mainDec) {
                  if (targetQty <= 1) {
                    return JSON.stringify({
                      state: 'ALREADY_IN_CART',
                      productId: expectedId,
                      cardTitle: cardTitle,
                      qty: String(Math.max(1, passiveQty)),
                      addressText: addrText,
                      url: href
                    });
                  }
                  var allIncs = Array.from(document.querySelectorAll(
                    '[data-testid="amount-select-increment"], [data-testid*="increment"], button[aria-label*="Увеличить" i], button[aria-label*="Добавить" i]'
                  ));
                  var mainInc = allIncs.find(function(el) {
                    if (!isVisible(el) || el.disabled) return false;
                    if (el.closest('header, nav, [role="navigation"]')) return false;
                    if (isInRecommendationCard(el)) return false;
                    var dtid = (el.getAttribute('data-testid') || '').toLowerCase();
                    if (dtid.indexOf('product-card-v2') !== -1) return false;
                    return true;
                  });
                  if (mainInc) {
                    mainInc.scrollIntoView({ block: 'center' });
                    mainInc.click();
                    return JSON.stringify({
                      state: 'CLICKED',
                      productId: expectedId,
                      cardTitle: cardTitle,
                      matchedElement: 'main-increment "' + (mainInc.innerText || mainInc.getAttribute('aria-label') || '+').slice(0, 32) + '"',
                      dispatchMode: 'click',
                      qty: String(Math.max(1, passiveQty)),
                      addressText: addrText,
                      url: href
                    });
                  }
                }

                // Ищем главную кнопку добавления САМОГО товара (включая нижнюю фиксированную панель),
                // ЖЁСТКО исключая header, nav, /cart, /checkout, "Перейти в корзину" и мини-карточки рекомендаций (product-card-v2)!
                var forbiddenRe = /(перейти\s+в\s+корзину|корзина|оформить|оплат|заказать|перейти\s+к\s+оплате|подтвердить|войти|укажите\s+адрес|куда\s+доставить|удалить|уменьшить|убрать|каталог|поиск|назад|поделиться|избранн|закрыть)/i;
                var allowTextRe = /^(([\d\s.,]+₽\s*)?(добавить|в\s+корзину)(\s*[\d\s.,]+₽)?|\+(\s*[\d\s.,]+₽)?)$/i;
                var preferredIds = ['product-full-card-add-to-cart', 'add-to-cart'];

                var allCandidates = Array.from(document.querySelectorAll('button, [role="button"]'));
                var chosen = null;
                var chosenInfo = '';
                var fallbackSticky = null;
                var fallbackStickyInfo = '';

                for (var i = 0; i < allCandidates.length; i++) {
                  var el = allCandidates[i];
                  if (!isVisible(el) || el.disabled) continue;
                  if (el.closest('header, nav, [role="navigation"]')) continue;
                  if (isInRecommendationCard(el)) continue;
                  var elHref = (el.getAttribute('href') || (el.closest('a') && el.closest('a').getAttribute('href')) || '').toLowerCase();
                  if (elHref.indexOf('/cart') !== -1 || elHref.indexOf('/checkout') !== -1) continue;

                  var tid = (el.getAttribute('data-testid') || '').toLowerCase();
                  if (tid.indexOf('product-card-v2') !== -1 || tid.indexOf('cart-button') !== -1 || tid.indexOf('checkout') !== -1 || tid.indexOf('close') !== -1 || tid.indexOf('back') !== -1) continue;

                  var txt = (el.innerText || '').replace(/\s+/g, ' ').trim();
                  var aria = (el.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim();
                  var combined = (txt + ' ' + aria).trim();
                  if (forbiddenRe.test(combined)) continue;

                  if (preferredIds.indexOf(tid) !== -1 || allowTextRe.test(txt) || allowTextRe.test(aria) || /(^|\s)(добавить|в\s+корзину)(\s|$)/i.test(combined)) {
                    chosen = el;
                    chosenInfo = (tid ? '[data-testid=' + tid + ']' : el.tagName.toLowerCase()) + ' "' + (txt || aria).slice(0, 44) + '"';
                    break;
                  }

                  var r = el.getBoundingClientRect();
                  if (!fallbackSticky && r.width >= 120 && r.bottom >= (window.innerHeight - 240) && /\d+\s*₽/.test(txt)) {
                    fallbackSticky = el;
                    fallbackStickyInfo = 'sticky-bottom:' + (tid || el.tagName.toLowerCase()) + ' "' + txt.slice(0, 44) + '"';
                  }
                }

                if (!chosen && fallbackSticky) {
                  chosen = fallbackSticky;
                  chosenInfo = fallbackStickyInfo;
                }

                if (!chosen) {
                  var debugBtns = allCandidates.filter(isVisible).slice(0, 15).map(function(b) {
                    var br = b.getBoundingClientRect();
                    return (b.getAttribute('data-testid') || b.tagName.toLowerCase()) +
                      '@y' + Math.round(br.top) +
                      (b.closest('header, nav, [role="navigation"]') ? '[nav]' : '') +
                      ':"' + (b.innerText || b.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim().slice(0, 32) + '"';
                  });
                  return JSON.stringify({
                    state: 'WAITING',
                    productId: expectedId,
                    cardTitle: cardTitle,
                    addressText: addrText,
                    url: href,
                    viewport: window.innerWidth + 'x' + window.innerHeight,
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

    fun collectAvailableStoreProductsScript(limit: Int = 6): String = """
        (function() {
          try {
            var href = String(location.href || '');
            var links = Array.from(document.querySelectorAll('a[href*="/product/"]'));
            var seen = {};
            var result = [];
            for (var i = 0; i < links.length && result.length < $limit; i++) {
              var a = links[i];
              var rawHref = a.getAttribute('href') || '';
              var m = rawHref.match(/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i);
              if (!m) continue;
              var id = m[0].toLowerCase();
              if (seen[id]) continue;

              var card = a.closest('[data-testid*="product-card"], article, li') || a.parentElement;
              if (!card) continue;
              var incBtn = card.querySelector('[data-testid="product-card-v2-counter-increase-btn"], [data-testid="add-to-cart"]');
              var decBtn = card.querySelector('[data-testid="product-card-v2-counter-decrease-btn"], [data-testid*="decrement"]');
              // Берём только товары В НАЛИЧИИ и которых ещё НЕТ в корзине
              if (!incBtn || decBtn) continue;

              var titleEl = card.querySelector('[data-testid*="name"], [data-testid*="title"], h3, h4, span') || a;
              var title = (titleEl.innerText || a.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 64);
              if (!title || /^\d+\s*₽/.test(title)) {
                title = (card.innerText || '').replace(/\s+/g, ' ').replace(/\d[\d\s.,]*₽/g, '').replace(/в\s*корзину/gi, '').trim().slice(0, 64);
              }
              var fullUrl = new URL(rawHref, location.origin).toString().split('?')[0];
              seen[id] = true;
              result.push({ id: id, title: title || ('Товар ' + (result.length + 1)), url: fullUrl });
            }
            return JSON.stringify({ state: result.length > 0 ? 'OK' : 'LOADING', route: href, items: result });
          } catch (e) {
            return JSON.stringify({ state: 'ERROR', detail: String(e) });
          }
        })();
    """.trimIndent()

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

            function extractCartTotals(txt) {
              var clean = (txt || '').replace(/\s+/g, ' ');
              var mDel = clean.match(/доставка[^0-9₽]{0,24}(\d[\d\s\u00a0]*\s*₽|бесплатно)/i);
              var mFee = clean.match(/(?:работа\s+сервиса|сервисный\s+сбор)[^0-9₽]{0,24}(\d[\d\s\u00a0]*\s*₽)/i);
              var mTot = clean.match(/(?:итого|к\s+оплате)\s*[:—-]?\s*(\d[\d\s\u00a0]*\s*₽)/i);
              function parseRubNum(s) {
                if (!s) return null;
                var digits = String(s).replace(/[^\d]/g, '');
                return digits ? parseInt(digits, 10) : null;
              }
              var delVal = mDel ? mDel[1].trim() : null;
              var feeVal = mFee ? mFee[1].trim() : null;
              var totVal = mTot ? mTot[1].trim() : null;
              if (totVal && delVal && parseRubNum(totVal) !== null && parseRubNum(totVal) === parseRubNum(delVal) &&
                  !/к\s+оплате\s*[:—-]?\s*\d/i.test(mTot[0])) {
                totVal = null;
              }
              if (!delVal && !feeVal && !totVal) return null;
              return {
                delivery: delVal,
                serviceFee: feeVal,
                total: totVal
              };
            }

            // 1. Приоритет: фактические данные корзины, пассивно перехваченные из штатного ответа
            // /eats/v1/cart/v2/full-carts или /eats/v1/cart/v2/multi-carts текущей страницы
            if (window.__mcpLastCart && (Date.now() - window.__mcpLastCart.tsMs) < 30000) {
              var netItems = window.__mcpLastCart.items || [];
              if (netItems.length > 0) {
                return JSON.stringify({
                  state: 'ITEMS_READ',
                  route: href + ' [via ' + window.__mcpLastCart.sourcePath + ']',
                  items: netItems,
                  totals: extractCartTotals(bodyText)
                });
              }
              return JSON.stringify({
                state: 'EMPTY',
                route: href + ' [via ' + window.__mcpLastCart.sourcePath + ']',
                reason: 'сервер вернул пустую корзину (' + window.__mcpLastCart.sourcePath + ')'
              });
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
              return JSON.stringify({ state: 'ITEMS_READ', route: href, items: parsed, totals: extractCartTotals(bodyText) });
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

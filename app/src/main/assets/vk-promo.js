(() => {
  // VK sometimes overlays an "install/open the VK app" promo over login and
  // call-join pages. It has no use inside Submarine (the native WebRTC path is
  // already the app), so close only that promo. Never touch login fields,
  // CAPTCHA, QR or the join button.
  if (window.__submarinePromoGuard) return;
  window.__submarinePromoGuard = true;

  const visible = el => {
    if (!el || el.disabled) return false;
    const rect = el.getBoundingClientRect();
    if (rect.width < 4 || rect.height < 4) return false;
    const style = getComputedStyle(el);
    return style.visibility !== 'hidden' && style.display !== 'none' && style.pointerEvents !== 'none';
  };
  const promo = /(установить|установите|скачать|скачайте)\s+приложени|открыть\s+в\s+приложении|перейти\s+в\s+приложение|install\s+(the\s+)?app|open\s+in\s+app/i;
  const closeText = /^(закрыть|close|×|✕|✖|x|не сейчас|позже|продолжить в браузере|остаться в браузере|not now|later|continue in browser)$/i;
  const closeAny = root => {
    const nodes = [...root.querySelectorAll('[aria-label],[title],button,[role="button"],a,span,div')];
    for (const el of nodes) {
      if (!visible(el)) continue;
      const labels = [el.getAttribute('aria-label'), el.getAttribute('title'), el.textContent];
      if (labels.some(label => closeText.test((label || '').trim()))) {
        el.click();
        return true;
      }
    }
    return false;
  };
  const dismiss = () => {
    const bodyText = ((document.body && document.body.innerText) || '').slice(0, 30000);
    if (!promo.test(bodyText)) return;
    const candidates = [...document.querySelectorAll('[role="dialog"], [class*="promo" i], [class*="install" i], [class*="app" i], [class*="modal" i], [class*="overlay" i]')];
    for (const el of candidates) {
      if (!visible(el)) continue;
      const text = (el.innerText || '').trim();
      if (!text || text.length > 1200 || !promo.test(text)) continue;
      if (closeAny(el)) return;
    }
  };
  const clearTopStrip = () => {
    const width = innerWidth;
    for (const el of document.querySelectorAll('header,div,section')) {
      const r = el.getBoundingClientRect();
      if (r.top > 8 || r.height < 16 || r.height > 110 || r.width < width * 0.75) continue;
      if (el.querySelector('input,textarea,button,[role="button"]')) continue;
      const bg = getComputedStyle(el).backgroundColor;
      const m = bg.match(/rgba?\((\d+),\s*(\d+),\s*(\d+)/);
      if (!m) continue;
      const rr = Number(m[1]), gg = Number(m[2]), bb = Number(m[3]);
      if (bb > rr + 20 && bb > gg + 10) {
        el.style.setProperty('display', 'none', 'important');
      }
    }
  };

  const clean = () => { dismiss(); clearTopStrip(); };
  document.addEventListener('DOMContentLoaded', clean, true);
  setTimeout(clean, 300);
  setTimeout(clean, 1200);
  try {
    new MutationObserver(clean).observe(document, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ['class', 'style', 'hidden', 'aria-hidden']
    });
  } catch (_) {}
  setInterval(clean, 1500);
})();

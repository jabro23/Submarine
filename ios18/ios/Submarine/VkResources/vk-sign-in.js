(() => {
  if (window.__submarineLoginSettle) return;
  window.__submarineLoginSettle = true;

  const optionalSetup = /(настроить вход без пароля|вход без пароля и кода|set up passwordless sign.in)/i;
  const decline = /^(отмена|закрыть|не сейчас|позже|отказаться|продолжить в браузере|cancel|close|not now|later|continue in browser|×|✕|✖)$/i;
  const visible = element => {
    if (!element || element.disabled || element.getAttribute('aria-disabled') === 'true') return false;
    const rect = element.getBoundingClientRect();
    const style = getComputedStyle(element);
    return rect.width >= 4 && rect.height >= 4 && style.display !== 'none'
      && style.visibility !== 'hidden' && style.pointerEvents !== 'none';
  };
  const publish = () => {
    try { window.webkit.messageHandlers.VKLoginReady.postMessage(true); } catch (_) {}
  };
  const finish = () => {
    window.__submarineDismissAppPromo?.();
    const dialogs = [...document.querySelectorAll('[role="dialog"], [aria-modal="true"], [class*="modal" i], [class*="popup" i]')];
    for (const dialog of dialogs) {
      if (!visible(dialog)) continue;
      const text = dialog.innerText || '';
      if (text.length > 2000 || !optionalSetup.test(text)) continue;
      const reject = [...dialog.querySelectorAll('button, [role="button"], a, [aria-label]')].find(element =>
        visible(element) && [element.getAttribute('aria-label'), element.textContent]
          .some(label => decline.test((label || '').trim())));
      if (reject) { reject.click(); return false; }
    }
    const input = [...document.querySelectorAll('input[type="tel"],input[type="password"],input[type="email"],input[type="text"]')]
      .some(visible);
    const verification = /captcha|challenge|validate/i.test(location.pathname)
      || [...document.querySelectorAll('iframe')].some(frame => visible(frame) && /captcha|challenge/i.test(frame.src));
    return input || verification;
  };

  let attempts = 0;
  const timer = setInterval(() => {
    if (finish() || ++attempts >= 24) {
      clearInterval(timer);
      publish();
    }
  }, 250);
})();

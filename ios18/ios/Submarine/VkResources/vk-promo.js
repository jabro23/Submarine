(() => {
  if (window.__submarinePromoGuard) return;
  window.__submarinePromoGuard = true;

  const appPromo = /(установ(?:ить|ите)|скача(?:ть|йте)|загруз(?:ить|ите))[^.!?\n]{0,40}(приложени[ея]|вконтакте|\bvk\b)|(?:открыть|перейти|продолжить)[^.!?\n]{0,20}в приложени[еи]|(?:войти|вход)\s+(?:через|в)\s+(?:мобильное\s+)?приложени[еи]|вход без пароля и кода|(?:install|download|get)[^.!?\n]{0,25}(?:app|vk)|(?:open in|sign in (?:with|through)) (?:the )?app/i;
  const dismissLabel = /^(закрыть(?: окно| баннер)?|нет,? спасибо|не сейчас|не нужно|не устанавливать|позже|отмена|продолжить (?:в браузере|без приложения)|остаться в браузере|close(?: dialog| banner)?|dismiss|cancel|not now|later|continue in (?:the )?browser|×|✕|✖|х|x)$/i;
  const closeControl = /(^|[_ -]|[a-z])(?:[Cc]lose|[Dd]ismiss)(?:$|[_ -]|[A-Z])/;
  const scopes = '[role="dialog"],[aria-modal="true"],[class*="install" i],[class*="smartbanner" i],'
    + '[class*="promo" i],[class*="modal" i],[class*="popup" i],[class*="overlay" i],aside,header';
  const skip = 'input:not([type="hidden"]),textarea,[contenteditable="true"],iframe[src*="captcha" i],'
    + 'iframe[src*="challenge" i],img[alt*="qr" i],canvas[aria-label*="qr" i]';
  const appLinks = 'a[href^="vk:"],a[href^="vkapp:"],a[href^="itms-apps:"],a[href*="apps.apple.com/"],a[href*="play.google.com/"]';
  const controls = 'button,[role="button"],a,[aria-label],[title],[data-testid],[data-test-id],'
    + '[tabindex],[class*="close" i],[class*="dismiss" i],[class*="cross" i],svg,span,div';
  const tapped = new WeakMap();

  function visible(element) {
    if (!element || element.disabled || element.getAttribute('aria-disabled') === 'true') return false;
    const rect = element.getBoundingClientRect();
    const computed = getComputedStyle(element);
    return rect.width >= 4 && rect.height >= 4 && computed.visibility !== 'hidden' && computed.display !== 'none';
  }

  function dismissPromo() {
    document.querySelectorAll('meta[name="apple-itunes-app"]').forEach(meta => meta.remove());
    const candidates = new Set([...document.querySelectorAll(scopes)].reverse());

    // The mobile login can attach its app prompt to a generic container outside its modal.
    for (const label of document.querySelectorAll('h1,h2,h3,p,button,a,span,div')) {
      if (label.children.length > 0) continue;
      const text = (label.textContent || '').trim();
      if (text.length > 140 || !appPromo.test(text) || !visible(label)) continue;
      let parent = label.parentElement;
      for (let depth = 0; parent && parent !== document.body && depth < 6; depth++) {
        candidates.add(parent);
        parent = parent.parentElement;
      }
    }

    for (const candidate of candidates) {
      if (!visible(candidate) || candidate.querySelector(skip)) continue;
      const title = (candidate.innerText || '').trim();
      const outbound = candidate.querySelector(appLinks);
      if (title.length > 1300 || (!appPromo.test(title) && !outbound)) continue;

      const dismiss = [...candidate.querySelectorAll(controls)].find(element => {
        if (!visible(element) || (element.textContent || '').trim().length > 72) return false;
        const labels = [element.getAttribute('aria-label'), element.getAttribute('title'), element.textContent];
        const identifiers = ['data-testid', 'data-test-id', 'class', 'id'].map(name => element.getAttribute(name) || '');
        return labels.some(label => dismissLabel.test((label || '').trim()))
          || identifiers.some(name => closeControl.test(name));
      });
      if (dismiss) {
        const button = dismiss.closest('button,[role="button"],a') || dismiss;
        if (Date.now() - (tapped.get(button) || 0) < 1200) continue;
        tapped.set(button, Date.now());
        if (typeof button.click === 'function') button.click();
        else button.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true }));
        return;
      }
      if (outbound && appPromo.test(title) && candidate.matches(scopes)) {
        candidate.style.setProperty('display', 'none', 'important');
        return;
      }
    }
  }

  window.__submarineDismissAppPromo = dismissPromo;

  let pending = 0;
  function schedule() {
    if (!pending) pending = setTimeout(() => { pending = 0; dismissPromo(); }, 80);
  }
  document.addEventListener('DOMContentLoaded', schedule, {once: true});
  new MutationObserver(schedule).observe(document, {
    childList: true,
    subtree: true,
    attributes: true,
    attributeFilter: ['class', 'style', 'hidden', 'aria-hidden']
  });
  window.addEventListener('pageshow', schedule);
  setTimeout(schedule, 300);
  setTimeout(schedule, 1200);
  schedule();
})();

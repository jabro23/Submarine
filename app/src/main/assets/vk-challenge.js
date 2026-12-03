(() => {
  let sent = false;
  let currentTarget;
  let focusRequested = true;
  const vkIdChallenge = ['id.vk.ru', 'id.vk.com'].includes(location.hostname) &&
    location.pathname === '/not_robot_captcha';
  let restoreDialog;
  let fittedDialog;
  function fitVkIdDialog() {
    const dialog = document.querySelector('[role="dialog"]');
    if (!focusRequested || dialog !== fittedDialog) {
      restoreDialog?.();
      restoreDialog = null;
      fittedDialog = null;
    }
    if (!focusRequested || !dialog || !dialog.offsetWidth || !dialog.offsetHeight) return;
    if (!fittedDialog) {
      fittedDialog = dialog;
      const saved = [];
      function set(element, property, value) {
        const style = element.style;
        saved.push([style, property, style.getPropertyValue(property), style.getPropertyPriority(property)]);
        style.setProperty(property, value, 'important');
      }
      set(dialog.parentElement, 'justify-content', 'center');
      set(dialog.parentElement, 'background-color', '#1c1d20');
      set(dialog, 'align-self', 'center');
      set(dialog, 'margin', '0');
      set(dialog, 'scale', '1');
      const resize = new ResizeObserver(fitVkIdDialog);
      resize.observe(dialog);
      restoreDialog = () => {
        resize.disconnect();
        for (const [style, property, value, priority] of saved)
          style.setProperty(property, value, priority);
      };
    }
    const scale = Math.min((innerWidth - 24) / dialog.offsetWidth,
      (innerHeight - 24) / dialog.offsetHeight, 2.5);
    dialog.style.setProperty('scale', String(Math.max(0.1, scale)), 'important');
  }
  if (vkIdChallenge) {
    new MutationObserver(fitVkIdDialog).observe(document, {childList:true, subtree:true});
  }

  let centered;
  function positionPanel() {
    let panel = currentTarget;
    if (panel?.tagName !== 'IFRAME') {
      while (panel && panel !== document.body) {
        const rect = panel.getBoundingClientRect();
        if (rect.width >= 240 && rect.height >= 180 && rect.height < 650) break;
        panel = panel.parentElement;
      }
    }
    if (!focusRequested || !panel || panel === document.body) panel = null;
    if (centered === panel) return;
    centered?.removeAttribute('data-submarine-centered');
    centered = panel;
    if (!panel) return;
    if (!document.getElementById('submarine-center-style')) {
      const style = document.createElement('style');
      style.id = 'submarine-center-style';
      style.textContent = '[data-submarine-centered]{position:fixed!important;inset:auto!important;top:50%!important;left:50%!important;translate:none!important;transform:translate(-50%,-50%)!important;margin:0!important;z-index:2147483647!important;box-shadow:0 0 0 200vmax #1c1d20!important}';
      document.documentElement.appendChild(style);
    }
    panel.setAttribute('data-submarine-centered', '');
  }
  function centerTarget() {
    if (vkIdChallenge) { fitVkIdDialog(); return; }
    positionPanel();
    if (focusRequested && currentTarget?.isConnected)
      currentTarget.scrollIntoView({block:'center',inline:'nearest',behavior:'instant'});
  }
  window.submarineFocusChallenge = function (enabled) {
    focusRequested = enabled;
    for (const frame of document.querySelectorAll('iframe')) {
      frame.contentWindow?.postMessage({submarineChallengeLayout: !!enabled}, '*');
    }
    requestAnimationFrame(centerTarget);
  };
  // The compact dialog animates its height after VK displays the verification.
  window.addEventListener('resize', centerTarget);
  window.visualViewport?.addEventListener('resize', centerTarget);
  window.addEventListener('message', event => {
    if (window !== parent && event.source === parent && typeof event.data?.submarineChallengeLayout === 'boolean')
      window.submarineFocusChallenge(event.data.submarineChallengeLayout);
    if (event.data?.submarineVisibleFrame === true) {
      const frame = Array.from(document.querySelectorAll('iframe')).find(el => el.contentWindow === event.source && shown(el));
      if (frame && /^https:\/\/([\w-]+\.)*vk\.(com|ru)$/.test(event.origin)) {
        currentTarget = frame;
        centerTarget();
        if (window !== parent) parent.postMessage({submarineVisibleFrame:true}, '*');
      }
    }
  });
  function shown(el) {
    const box = el.getBoundingClientRect();
    return box.width > 5 && box.height > 5 && getComputedStyle(el).visibility === 'visible';
  }
  function find() {
    if (sent || !document.body) return;
    if (window === window.top) {
      const notices = document.querySelectorAll('[role="alert"],[role="alertdialog"],h1,h2,main p');
      if (Array.from(notices).some(el => shown(el) && /срок действия ссылки на звонок ист[её]к|ссылка на звонок (устарела|недействительна)|(?:call|invitation) link (?:has )?expired/i.test(el.innerText))) {
        sent = true;
        window.SubmarineChallenge?.postMessage('expiredLink');
        return;
      }
    }
    const frame = Array.from(document.querySelectorAll('iframe')).find(el =>
      shown(el) && /captcha|id\.vk\.(com|ru).*challenge/i.test(el.src+' '+el.title));
    let target = vkIdChallenge ? document.querySelector('[role="dialog"]') : frame;
    if (target && !shown(target)) target = null;
    if (!target && /не робот|not a robot/i.test(document.body.innerText)) {
      target = Array.from(document.querySelectorAll('label,button,span,p,div')).find(el =>
        el.children.length < 2 && el.textContent.length < 100 &&
        /не робот|not a robot/i.test(el.textContent) && shown(el));
    }
    if (!target) return;
    currentTarget = target;
    window.submarineFocusChallenge(focusRequested);
    sent = true;
    if (window !== parent) parent.postMessage({submarineVisibleFrame:true}, '*');
    window.SubmarineChallenge?.postMessage('visible');
  }
  function scan() {
    if (sent && currentTarget && (!currentTarget.isConnected || !shown(currentTarget))) {
      window.SubmarineChallenge?.postMessage('hidden');
      currentTarget = null;
      sent = false;
    }
    find();
  }
  // Removal and style changes are detected before the next paint.
  new MutationObserver(scan).observe(document, {
    childList:true, subtree:true, attributes:true,
    attributeFilter:['style','class','hidden']
  });
  setInterval(scan, 250);
  window.addEventListener('pagehide', () => {
    if (sent && currentTarget) window.SubmarineChallenge?.postMessage('hidden');
  });
})();
(() => {
  // Silence the setup page only. Native WebRTC calls have their own audio path.
  const mute = media => { media.muted = true; };
  document.addEventListener('play', e => {
    if (e.target instanceof HTMLMediaElement) mute(e.target);
  }, true);
  const play = HTMLMediaElement.prototype.play;
  HTMLMediaElement.prototype.play = function() { mute(this); return play.call(this); };
  if (window.AudioNode) {
    const connect = AudioNode.prototype.connect;
    AudioNode.prototype.connect = function(target, ...args) {
      if (target === this.context.destination) {
        const silent = this.context.createGain();
        silent.gain.value = 0;
        connect.call(silent, target);
        return connect.call(this, silent, ...args);
      }
      return connect.call(this,target,...args);
    };
  }
  const signalChallenge = () => {
    try { SubmarineLab.postMessage(JSON.stringify({kind:'challenge'})); } catch (_) {}
  };
  const signalLogin = stage => {
    try { SubmarineLab.postMessage(JSON.stringify({kind:'login',stage,url:location.href})); } catch (_) {}
  };
  if (/captcha/i.test(location.pathname)) signalChallenge();
  const topFrame = window === top;
  const visible = item => item.getClientRects().length && !item.disabled;
  // VK may ask for an SMS code, the last digits of a caller number, a password or a QR scan.
  // Signal the stage to the native dialog without reading any field values or secrets.
  let loginAnnounced = false;
  const detectLogin = () => {
    if (loginAnnounced) return;
    const text = ((document.body && document.body.innerText) || '').slice(0, 12000);
    let stage = '';
    if (/(qr[- ]?код|куар|отсканир)/i.test(text)) stage = 'qr';
    else if (/(последн[а-яё]*\s+(6|шесть)\s*цифр|номер\s+звонящего)/i.test(text)) stage = 'digits';
    else if (/(код\s+из\s+(смс|sms)|sms[- ]?код|код\s+подтверждения)/i.test(text)) stage = 'sms';
    else if (/(войти\s+в\s+vk|вход\s+в\s+vk|вход\s+без\s+пароля|авториз)/i.test(text)) stage = 'login';
    else {
      const fields = [...document.querySelectorAll('input')].filter(visible);
      if (fields.some(i => /(код|code|sms|смс|телефон|phone|пароль|password|номер)/i.test(
          (i.placeholder || '') + ' ' + (i.getAttribute('aria-label') || '') + ' ' + (i.name || '')))) stage = 'login';
    }
    if (!stage) return;
    loginAnnounced = true;
    signalLogin(stage);
  };
  setTimeout(detectLogin, 250);
  document.addEventListener('DOMContentLoaded', detectLogin);
  new MutationObserver(detectLogin).observe(document, {childList:true,subtree:true,attributes:true});
  if (!topFrame || !location.pathname.startsWith('/call/join/')) return;
  let attempts = 0;
  const joinLabel = /^(присоединиться(?: к звонку)?|join(?: (?:the )?call)?)$/i;
  const challengeVisible = () => [...document.querySelectorAll('iframe')].some(frame =>
    /captcha|challenge/i.test(frame.src + ' ' + frame.title) && visible(frame));
  const timer = setInterval(() => {
    if (window.submarineManual || ++attempts > 45) { clearInterval(timer); return; }
    if (loginAnnounced || challengeVisible()) return;
    if (window.submarineSignedIn) {
      const join = [...document.querySelectorAll('button,[role="button"]')].find(button => {
        if (!visible(button) || button.matches(':disabled,[aria-disabled="true"]')) return false;
        if (!joinLabel.test((button.getAttribute('aria-label') || button.textContent).trim())) return false;
        const bounds = button.getBoundingClientRect();
        return button.contains(document.elementFromPoint(bounds.left + bounds.width/2, bounds.top + bounds.height/2));
      });
      if (join) { clearInterval(timer); join.click(); }
      return;
    }
    const input = [...document.querySelectorAll('input')].find(i =>
      visible(i) && /ваше имя|your name/i.test(i.placeholder || i.getAttribute('aria-label') || ''));
    if (!input) return;
    if (!input.value) {
      const number = crypto.getRandomValues(new Uint32Array(1))[0] % 100000;
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(input,'Гость ' + number);
      input.dispatchEvent(new Event('input',{bubbles:true}));
      input.dispatchEvent(new Event('change',{bubbles:true}));
    }
    const join = [...document.querySelectorAll('button,[role=button]')].find(b =>
      visible(b) && !b.matches(':disabled,[aria-disabled="true"]') && joinLabel.test(b.textContent.trim()));
    if (join && input.value) { clearInterval(timer); join.click(); }
  }, 350);
  // Observe VK's challenge without changing hit testing or the page layout.
  let announced = false;
  const detectChallenge = () => {
    if (announced || window.submarineManual) return;
    const frames = document.querySelectorAll('iframe');
    for (const frame of frames) {
      const rect = frame.getBoundingClientRect();
      const style = getComputedStyle(frame);
      if (/captcha/i.test(frame.src+' '+frame.title) && rect.width > 30 && rect.height > 30 &&
          style.visibility !== 'hidden' && style.display !== 'none') {
        announced=true;
        signalChallenge();
        break;
      }
    }
  };
  new MutationObserver(detectChallenge).observe(document,{
    childList:true,subtree:true,attributes:true,attributeFilter:['src','class','hidden','style']
  });
})();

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
  if (/captcha/i.test(location.pathname)) signalChallenge();
  if (window !== top || !location.pathname.startsWith('/call/join/')) return;
  const visible = item => item.getClientRects().length && !item.disabled;
  let attempts = 0;
  const timer = setInterval(() => {
    if (window.submarineManual || ++attempts > 45) { clearInterval(timer); return; }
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
      visible(b) && /^(присоединиться|join)$/i.test(b.textContent.trim()));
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

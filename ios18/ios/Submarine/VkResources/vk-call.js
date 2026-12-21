(() => {
  if (window.__submarineLab) return;
  window.__submarineLab = true;
  const notify = data => { try { SubmarineLab.postMessage(JSON.stringify(data)); } catch (_) {} };
  let last = '', refresh = null, busy = false;
  const servers = value => {
    if (!value) return;
    const list = Array.isArray(value) ? value : [value];
    const valid = list.filter(s => s && s.username && s.credential && s.urls);
    if (!valid.length) return;
    const serialized = JSON.stringify(valid);
    if (serialized === last) return;
    last = serialized;
    notify({kind:'servers', servers:valid});
  };
  const inspect = data => {
    if (!data || typeof data !== 'object') return;
    if (data.turn_server) servers(data.turn_server);
    if (data.iceServers) servers(data.iceServers);
    if (data.response) inspect(data.response);
  };
  const RealPC = window.RTCPeerConnection;
  if (RealPC) {
    const set = RealPC.prototype.setConfiguration;
    RealPC.prototype.setConfiguration = function(config) { const result = set.call(this, config); servers(config && config.iceServers); return result; };
    window.RTCPeerConnection = new Proxy(RealPC, {construct(target, args) {
      const pc = Reflect.construct(target, args);
      servers(args[0] && args[0].iceServers);
      return pc;
    }});
  }
  const realFetch = window.fetch.bind(window);
  const remember = (url, body) => {
    try {
      const u = new URL(url, location.href);
      if (u.origin === 'https://calls.okcdn.ru' && u.pathname === '/fb.do' &&
          typeof body === 'string' && new URLSearchParams(body).get('method') === 'vchat.joinConversationByLink') {
        refresh = {url:u.href, body};
        notify({kind:'refreshRequest',body});
      }
    } catch (_) {}
  };
  window.fetch = async function(input, options) {
    const response = await realFetch(input, options);
    const url = typeof input === 'string' ? input : input.url;
    if (url && url.includes('calls.okcdn.ru/fb.do')) {
      remember(url, options && options.body);
      response.clone().json().then(inspect).catch(() => {});
    }
    return response;
  };
  const open = XMLHttpRequest.prototype.open, send = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function(method, url, ...rest) { this.__labUrl = String(url); return open.call(this, method, url, ...rest); };
  XMLHttpRequest.prototype.send = function(body) {
    if ((this.__labUrl || '').includes('calls.okcdn.ru/fb.do')) {
      remember(this.__labUrl, body);
      this.addEventListener('load', () => { try { inspect(this.responseType === 'json' ? this.response : JSON.parse(this.responseText)); } catch (_) {} });
    }
    return send.call(this, body);
  };
})();

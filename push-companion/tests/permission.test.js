const fs=require('node:fs'),vm=require('node:vm'),assert=require('node:assert/strict'),{webcrypto,createECDH}=require('node:crypto');
const src=fs.readFileSync(require('node:path').join(__dirname, '../site/app.js'),'utf8');
const pk=createECDH('prime256v1');pk.generateKeys();const publicKey=pk.getPublicKey();
const code=Buffer.from(JSON.stringify({version:1,secret:Buffer.alloc(32,2).toString('base64url'),publicKey:publicKey.toString('base64url'),nonce:'a'.repeat(32),expires:Date.now()+60000})).toString('base64url');
async function scenario(mode,installed=true){
 const nodes=new Map(),callbacks={},notification={permission:'default',requestPermission(){throw Error('separate prompt must not be used')}};let active=false,calls=0;
 const sub={endpoint:'https://web.push.apple.com/test',options:{applicationServerKey:publicKey},getKey:k=>k==='auth'?new Uint8Array(16):publicKey};
 const reg={pushManager:{getSubscription:async()=>null,subscribe(opts){assert(active,'subscribe must occur synchronously in tap');calls++;assert.equal(opts.userVisibleOnly,true);if(mode==='grant'){notification.permission='granted'; return Promise.resolve(sub)};if(mode==='deny')notification.permission='denied';if(mode==='network'||mode==='granted-denied')notification.permission='granted';return Promise.reject(Object.assign(new Error('test'),{name:mode==='network'?'AbortError':'NotAllowedError'}));}}};
 const node=id=>{if(!nodes.has(id))nodes.set(id,{value:'',hidden:true,addEventListener:(type,cb)=>callbacks[id+':'+type]=cb,focus(){}});return nodes.get(id)};
 vm.runInNewContext(src,{document:{visibilityState:'visible',getElementById:node,addEventListener(){}},window:{PushManager(){},Notification:notification,addEventListener(){}},navigator:{standalone:installed,serviceWorker:{register:async()=>reg,ready:Promise.resolve(reg)}},Notification:notification,crypto:webcrypto,location:{search:''},localStorage:{getItem:()=>null},matchMedia:()=>({matches:installed}),Date,TextDecoder,TextEncoder,URLSearchParams,URL,atob,btoa});
 await new Promise(resolve=>setImmediate(resolve)); if(!installed){assert.equal(node('install').hidden,false);assert.equal(calls,0);return;}
 node('code').value=code;active=true;const done=callbacks['subscribe:click']();active=false;await done;assert.equal(calls,1);
 if(mode==='grant')assert.match(node('finish').href,/^submarine:\/\/push\/register\?/);else if(mode==='deny')assert.match(node('error').textContent,/Если пункта нет/);else if(mode==='network')assert.match(node('error').textContent,/AbortError/);else if(mode==='granted-denied')assert.match(node('error').textContent,/Уведомления разрешены, но iOS не создала подписку/);else assert.match(node('error').textContent,/Разрешение ещё не получено/);
}
(async()=>{for(const m of ['grant','deny','dismiss','network','granted-denied'])await scenario(m);await scenario('grant',false);console.log('PASS: direct gesture, granted, denied, dismissed, subscription error, browser installation hint');})().catch(e=>{console.error(e);process.exitCode=1});

async function checkModernPush(fallback, rejectBoth = false) {
  const elements = new Map(), callbacks = {}, requests = [];
  let tapped = false;
  const notification = { permission: 'granted' };
  const sub = {
    endpoint: 'https://web.push.apple.com/test',
    options: { applicationServerKey: publicKey },
    getKey: name => name === 'auth' ? new Uint8Array(16) : publicKey
  };
  const blocked = () => Promise.reject(Object.assign(new Error('User denied push permission'), { name: 'NotAllowedError' }));
  const modern = {
    getSubscription: async () => null,
    subscribe() {
      assert(tapped);
      requests.push('window');
      return fallback ? blocked() : Promise.resolve(sub);
    }
  };
  const registration = {
    scope: 'https://example.test/',
    pushManager: {
      getSubscription: async () => null,
      subscribe() {
        requests.push('worker');
        return rejectBoth ? blocked() : Promise.resolve(sub);
      }
    }
  };
  const node = id => {
    if (!elements.has(id)) elements.set(id, { value: '', hidden: true, addEventListener: (type, cb) => callbacks[id + ':' + type] = cb });
    return elements.get(id);
  };
  vm.runInNewContext(src, {
    document: { visibilityState: 'visible', getElementById: node, addEventListener() {} },
    window: { PushManager() {}, pushManager: modern, Notification: notification, addEventListener() {} },
    navigator: { standalone: true, serviceWorker: { register: async () => registration, ready: Promise.resolve(registration) } },
    Notification: notification, crypto: webcrypto, location: { search: '' }, localStorage: { getItem: () => null },
    matchMedia: () => ({ matches: true }), Date, TextDecoder, TextEncoder, URLSearchParams, URL, atob, btoa
  });
  await new Promise(resolve => setImmediate(resolve));
  node('code').value = code;
  tapped = true;
  const done = callbacks['subscribe:click']();
  tapped = false;
  await done;
  assert.deepEqual(requests, fallback ? ['window', 'worker'] : ['window']);
  if (rejectBoth) {
    assert.equal(node('finish').hidden, true);
    assert.match(node('error').textContent, /Web Push \/ Service Worker: NotAllowedError/);
  } else {
    assert.match(node('finish').href, /^submarine:\/\/push\/register\?/);
  }
}
(async () => {
  await checkModernPush(false);
  await checkModernPush(true);
  await checkModernPush(true, true);
  console.log('PASS: modern WebKit route, fallback, and two failed routes remain unregistered');
})().catch(error => { console.error(error); process.exitCode = 1; });

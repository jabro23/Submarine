const vm = require('node:vm');
const fs = require('node:fs');
const assert = require('node:assert/strict');
const root = require('node:path').join(__dirname, '../site/') + '/';
const handlers = {}, notices = [], badges = [], values = new Map();
const self = {navigator: {setAppBadge: async n => badges.push(n), clearAppBadge: async () => badges.push(0)},
  addEventListener: (event, handler) => handlers[event] = handler,
  registration: {scope:'https://submarine.example/', showNotification: async (title, options) => notices.push({title,options})},
  clients: {matchAll: async () => [], openWindow: async () => {}}};
const caches = {open: async () => ({match: async k => values.get(k)?.clone(), put: async (k,v) => values.set(k,v.clone())})};
vm.runInNewContext(fs.readFileSync(root+'sw.js','utf8'), {self,caches,Response,URL,Date,Promise,Number});
async function push(data) {let done; handlers.push({data:{json:()=>data},waitUntil:p=>done=p}); await done;}
(async()=>{
 const stamp=Date.now();
 await push({kind:'wake',event:'a',expires:stamp+120000});
 await push({kind:'wake',event:'a',expires:stamp+120000});
 assert.deepEqual(badges,[1]);
 await push({kind:'badge',event:'b',badge:5,badgeAt:stamp+1});
 assert.equal(badges.at(-1),5); assert.equal(notices.at(-1).options.silent,true);
 await push({kind:'call',event:'c',expires:stamp+25002}); assert.equal(badges.at(-1),6);
 await push({kind:'badge',event:'d',badge:2,badgeAt:stamp+3}); assert.equal(badges.at(-1),2);
 await push({kind:'badge',event:'old',badge:9,badgeAt:stamp+2}); assert.equal(badges.at(-1),2);
 await push({kind:'badge',event:'e',badge:0,badgeAt:stamp+4}); assert.equal(badges.at(-1),0);
 await push({kind:'test',event:'t',expires:stamp+120000}); assert.equal(badges.at(-1),0);
 const handoff = async at => {
   let done;
   handlers.message({source:{url:self.registration.scope}, data:{kind:'opened',at}, waitUntil:p=>done=p});
   await done;
 };
 const before=Math.max(Date.now(),stamp+6);
 await new Promise(resolve=>setTimeout(resolve,10));
 await push({kind:'wake',event:'f',expires:before+119999});
 await push({kind:'wake',event:'g',expires:before+120001});
 const noticesBeforeOpen = notices.length;
 await handoff(before);
 assert.equal(badges.at(-1),1); assert.equal(notices.length,noticesBeforeOpen);
 await handoff(before+2);
 assert.equal(badges.at(-1),0);
 await push({kind:'wake',event:'f',expires:before+119999});
 assert.equal(badges.at(-1),0);
 await push({kind:'badge',event:'stale',badge:4,badgeAt:before+1});
 assert.equal(badges.at(-1),0);
 assert.equal(notices.length,noticesBeforeOpen+2);
 await push({kind:'wake',event:'h',expires:before+120003});
 assert.equal(badges.at(-1),1);
 // The launch attempt occurs before service worker readiness, and on reactivation.
 const elements = new Map(), events={}, writes=[], clears=[], posted=[];
 const location={search:'',set href(v){writes.push(v)}};
 const document={visibilityState:'visible',getElementById:id=>{if(!elements.has(id))elements.set(id,{href:id==='open'?'submarine://push/open':'',addEventListener:(type,cb)=>events[id+':'+type]=cb});return elements.get(id)},addEventListener:(type,cb)=>events[type]=cb};
 const window={PushManager:function(){},Notification:function(){},addEventListener:(type,cb)=>events[type]=cb};
 const fakeDate={now:()=>stamp};
 vm.runInNewContext(fs.readFileSync(root+'app.js','utf8'),{document,window,location,localStorage:{getItem:k=>k==='submarineHandoff'?'2':'1',setItem(){}}, navigator:{standalone:true,clearAppBadge:async()=>clears.push('clear'),serviceWorker:{controller:{postMessage:value=>posted.push(value)},register:()=>new Promise(()=>{})}},matchMedia:()=>({matches:true}),Date:fakeDate,TextDecoder,TextEncoder,URLSearchParams});
 assert.deepEqual(writes,['submarine://push/open']);
 assert.equal(clears.length,1); assert.equal(posted[0].kind,'opened'); assert.equal(posted[0].at,stamp);
 fakeDate.now=()=>stamp+2000; events.visibilitychange(); assert.equal(writes.length,1); assert.equal(clears.length,1);
 fakeDate.now=()=>stamp+16000; events.visibilitychange(); assert.equal(writes.length,2);
 location.search='?call=1'; fakeDate.now=()=>stamp+18000; events.visibilitychange();
 assert.equal(writes.at(-1),'submarine://push/open?call=1');
 assert.equal(clears.length,3);
 events['open:click'](); assert.equal(clears.length,4); assert.equal(posted.length,4);
 events['settings:click'](); events['open:click'](); assert.equal(clears.length,4);
 console.log('PWA badge: incoming, deduplication, snapshot, stale update, zero, test; native launch and resume verified.');
})().catch(error=>{console.error(error);process.exitCode=1});

async function checkPairingUI() {
  const {webcrypto} = require('node:crypto');
  const elements = new Map(), callbacks = {}, storage = new Map();
  const publicKey = new Uint8Array(65).fill(1);
  const encode = bytes => Buffer.from(bytes).toString('base64url');
  const code = encode(Buffer.from(JSON.stringify({version:1, secret:encode(new Uint8Array(32).fill(2)), publicKey:encode(publicKey), nonce:'a'.repeat(32), expires:Date.now()+60000})));
  const subscription = {endpoint:'https://web.push.apple.com/test', options:{applicationServerKey:publicKey}, getKey:key=>key==='auth'?new Uint8Array(16):publicKey};
  const registration = {scope:'https://submarine.example/',pushManager:{getSubscription:async()=>subscription,subscribe:async()=>subscription}};
  const node = id => {if(!elements.has(id)) elements.set(id,{value:'',hidden:true,addEventListener:(type,cb)=>callbacks[id+':'+type]=cb,focus(){}});return elements.get(id)};
  const document = {visibilityState:'visible',getElementById:node,addEventListener(){}};
  const notification = {permission:'granted'};
  const context={document,sessionStorage:{getItem:()=>null,setItem(){},removeItem(){}},window:{PushManager(){},Notification:notification,addEventListener(){}},navigator:{standalone:true,clipboard:{readText:async()=>code},serviceWorker:{register:async()=>registration,ready:Promise.resolve(registration)}},Notification:notification,crypto:webcrypto,location:{search:''},localStorage:{getItem:k=>storage.get(k),setItem:(k,v)=>storage.set(k,v)},matchMedia:()=>({matches:true}),Date,TextDecoder,TextEncoder,URL,URLSearchParams,atob,btoa};
  vm.runInNewContext(fs.readFileSync(root+'app.js','utf8'),context);
  await new Promise(resolve=>setImmediate(resolve));
  await callbacks['paste:click'](); assert.equal(node('code').value,code);
  await callbacks['subscribe:click'](); assert.equal(node('code-controls').hidden,true); assert.equal(node('finish').hidden,false,node('error').textContent); assert.match(node('finish').href,/^submarine:\/\/push\/register\?/);
  callbacks['finish:click'](); assert.equal(node('connect').hidden,true); assert.equal(node('settings').hidden,false); assert.equal(storage.get('submarineConfigured'),'1'); assert.equal(storage.get('submarineHandoff'),'2');
  callbacks['settings:click'](); assert.equal(node('code-controls').hidden,false); assert.equal(node('finish').hidden,true);
  console.log('PWA pairing: paste, successful subscription, hide input and reconfigure verified.');
}
checkPairingUI().catch(error=>{console.error(error);process.exitCode=1});

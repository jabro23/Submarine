'use strict';
const CACHE = 'submarine-push-v16';
const BADGE_CACHE = 'submarine-badge-state-v1';
let badgeQueue = Promise.resolve();
const FILES = ['./', 'index.html', 'app.js', 'app.css', 'manifest.webmanifest', 'icon-192.png', 'icon-512.png'];
self.addEventListener('install', event => event.waitUntil(caches.open(CACHE).then(cache => cache.addAll(FILES)).then(() => self.skipWaiting())));
self.addEventListener('activate', event => event.waitUntil(caches.keys().then(keys => Promise.all(keys.filter(key => key.startsWith('submarine-push-') && key !== CACHE).map(key => caches.delete(key)))).then(() => self.clients.claim())));
self.addEventListener('fetch', event => {
  if (event.request.method !== 'GET' || new URL(event.request.url).origin !== self.location.origin) return;
  event.respondWith(fetch(event.request).catch(async () => (await caches.match(event.request, { ignoreSearch: true })) || (event.request.mode === 'navigate' ? await caches.match('./') : Response.error())));
});
async function updateBadge(data) {
  if (!['wake', 'call', 'badge', 'opened'].includes(data.kind) ||
      (data.kind !== 'opened' && typeof data.event !== 'string')) return;
  const limit = count => Math.max(0, Math.min(9999, count));
  const cache = await caches.open(BADGE_CACHE);
  const key = new URL('__badge', self.registration.scope).href;
  const stored = await cache.match(key);
  const state = stored ? await stored.json() : { count: 0, snapshotAt: 0, pending: [] };
  if (data.kind === 'opened') {
    // Drop only the events displayed before the handoff. A newer snapshot wins.
    if (!Number.isSafeInteger(data.at) || data.at < state.snapshotAt || data.at > Date.now()) return;
    state.count = 0;
    state.snapshotAt = data.at;
    state.pending = state.pending.filter(item => item.at > data.at);
  } else if (data.kind === 'badge') {
    if (!Number.isInteger(data.badge) || data.badge < 0 || data.badge > 9999 || !Number.isFinite(data.badgeAt)) return;
    if (data.badgeAt < state.snapshotAt) return;
    state.count = data.badge;
    state.snapshotAt = data.badgeAt;
    state.pending = state.pending.filter(item => item.at > state.snapshotAt);
  } else {
    const at = Number(data.expires) - (data.kind === 'call' ? 25000 : 120000);
    if (!Number.isFinite(at) || at <= state.snapshotAt || state.pending.some(item => item.event === data.event)) return;
    state.pending.push({ event: data.event, at });
    state.pending = state.pending.slice(-9999);
  }
  const count = limit(state.count + state.pending.length);
  await cache.put(key, new Response(JSON.stringify(state), { headers: { 'Content-Type': 'application/json' } }));
  if (count === 0 && typeof self.navigator?.clearAppBadge === 'function') await self.navigator.clearAppBadge();
  else if (typeof self.navigator?.setAppBadge === 'function') await self.navigator.setAppBadge(count);
  else throw new Error('Badging API unavailable in service worker');
}
self.addEventListener('message', event => {
  if (event.data?.kind !== 'opened' || !event.source?.url?.startsWith(self.registration.scope)) return;
  badgeQueue = badgeQueue.catch(() => {}).then(() => updateBadge(event.data));
  event.waitUntil(badgeQueue);
});
self.addEventListener('push', event => {
  let data = {};
  try { data = event.data?.json() || {}; } catch (_) {}
  const call = data.kind === 'call';
  const live = call && Number(data.expires) > Date.now();
  const title = call ? (live ? 'Входящий звонок' : 'Пропущенный звонок') : 'Submarine';
  const summary = data.kind === 'badge';
  const body = call ? (live ? 'Откройте Submarine, чтобы ответить.' : 'Откройте Submarine, чтобы посмотреть звонок.') :
    data.kind === 'test' ? 'Тестовое уведомление Relay получено.' : summary ?
      (data.badge === 0 ? 'Все события прочитаны.' : 'Счётчик непрочитанных обновлён.') : 'Есть новые события. Откройте Submarine.';
  const notice = self.registration.showNotification(title, {
      body, icon: 'icon-192.png', tag: call ? `call-${data.event || Date.now()}` : 'submarine-wake',
      silent: summary, data: { call: live }
  });
  // Apply the count after WebKit has presented the notification.
  badgeQueue = badgeQueue.catch(() => {}).then(async () => {
    await notice.catch(() => {});
    await updateBadge(data);
  });
  event.waitUntil(Promise.allSettled([notice, badgeQueue]));
});
self.addEventListener('notificationclick', event => {
  const call = event.notification.data?.call === true;
  event.notification.close();
  event.waitUntil(self.clients.matchAll({ type: 'window', includeUncontrolled: true }).then(async clients => {
    const page = clients.find(client => client.url.startsWith(self.registration.scope));
    const target = new URL(call ? './?call=1' : './', self.registration.scope).href;
    if (page) {
      const opened = await page.navigate(target);
      if (opened) await opened.focus();
      else await self.clients.openWindow(target);
    } else await self.clients.openWindow(target);
  }));
});

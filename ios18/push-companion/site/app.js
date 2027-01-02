'use strict';
const node = id => document.getElementById(id);
const decoder = new TextDecoder();
const encoder = new TextEncoder();
const installed = matchMedia('(display-mode: standalone)').matches || navigator.standalone === true;
const encode64 = value => btoa(String.fromCharCode(...new Uint8Array(value))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
function decode64(value) {
  if (!/^[A-Za-z0-9_-]+$/.test(value)) throw new Error('Неверный код подключения.');
  return Uint8Array.from(atob(value.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - value.length % 4) % 4)), c => c.charCodeAt(0));
}
function showError(message) {
  node('error').textContent = message;
  node('error').hidden = !message;
}
function showCall() {
  node('status').textContent = 'Входящий звонок. Откройте приложение, чтобы ответить.';
  node('open').textContent = 'Открыть и ответить';
  node('open').href = 'submarine://push/open?call=1';
}
let lastNativeOpen = Number(localStorage.getItem('submarineLastLaunch')) || 0;
let configuring = false;
let registration;
function openNative() {
  const now = Date.now();
  if (configuring) return;
  // A quick return from the native app must leave the settings reachable,
  // even when WebKit has recreated the page. A new call still opens immediately.
  const call = new URLSearchParams(location.search).get('call') === '1';
  const elapsed = now - lastNativeOpen;
  if (elapsed >= 0 && elapsed < (call ? 1200 : 15000)) return;
  localStorage.setItem('submarineLastLaunch', String(now));
  lastNativeOpen = now;
  location.href = node('open').href;
}
async function restoreBadge() {
  if (!installed || !registration?.scope || !window.caches) return;
  const cache = await window.caches.open('submarine-badge-state-v1');
  const response = await cache.match(new URL('__badge', registration.scope).href);
  if (!response) return;
  const state = await response.json();
  if (!Number.isInteger(state.count) || !Array.isArray(state.pending)) return;
  const count = Math.min(9999, Math.max(0, state.count + state.pending.length));
  if (count === 0 && typeof navigator.clearAppBadge === 'function') await navigator.clearAppBadge();
  else if (typeof navigator.setAppBadge === 'function') await navigator.setAppBadge(count);
  else throw new Error('Badging API unavailable');
}
function openOnLaunch() {
  if (!installed || localStorage.getItem('submarineConfigured') !== '1' || document.visibilityState !== 'visible') return;
  restoreBadge().catch(() => showError('Не удалось обновить значок. Проверьте «Настройки» → «Уведомления» → «Submarine» → «Наклейки».'));
  if (new URLSearchParams(location.search).get('call') === '1') showCall();
  openNative();
}
// Try the native URL immediately on home-screen launch, before waiting for the service worker.
// If iOS requires an explicit gesture, the Open Submarine link remains visible.
openOnLaunch();
window.addEventListener('pageshow', openOnLaunch);
document.addEventListener('visibilitychange', openOnLaunch);
function readCode(value) {
  if (value.length > 1024) throw new Error('Неверный код подключения.');
  const data = JSON.parse(decoder.decode(decode64(value.trim())));
  if (data.version !== 1 || decode64(data.secret).length !== 32 || decode64(data.publicKey).length !== 65 || !/^[a-f0-9]{32}$/.test(data.nonce)) {
    throw new Error('Неверный код подключения.');
  }
  if (Date.now() >= data.expires) throw new Error('Код устарел. Получите новый в Submarine.');
  return data;
}
let subscription;
let pushManager;
function permissionError(error, diagnostic = '') {
  if (!installed) return 'Откройте Submarine с экрана «Домой». В iOS 26 при добавлении включите «Открыть как веб-приложение».';
  if (Notification.permission === 'denied') {
    return 'iOS отклонила запрос уведомлений. Откройте Настройки → Приложения → Submarine → Уведомления → Допуск уведомлений. Также проверьте общий раздел «Уведомления». Если пункта нет, удалите только иконку спутника, добавьте сайт заново как веб-приложение и повторите запрос.';
  }
  if (Notification.permission === 'default') {
    return 'Разрешение ещё не получено. Нажмите кнопку снова и подтвердите системный запрос iOS. Если окно не появляется, проверьте, что спутник открыт как веб-приложение с экрана «Домой».';
  }
  if (Notification.permission === 'granted' && error.name === 'NotAllowedError') {
    return 'Уведомления разрешены, но iOS не создала подписку Web Push. Закройте спутник, откройте его с экрана «Домой» и повторите. На симуляторе сервис Web Push может быть недоступен.' + diagnostic;
  }
  return `Не удалось создать подписку Web Push (${error.name || 'ошибка'}). Проверьте соединение и повторите.` + diagnostic;
}
async function initialize() {
  if (!installed) {
    node('status').textContent = 'Уведомления на экране «Домой»';
    node('install').hidden = false;
    return;
  }
  if (!('serviceWorker' in navigator) || !('PushManager' in window) || !('Notification' in window)) {
    showError('Web Push недоступен в этой версии iOS. Требуется iOS 16.4 или новее.');
    return;
  }
  try {
    await navigator.serviceWorker.register('sw.js', { scope: './' });
    registration = await navigator.serviceWorker.ready;
    pushManager = registration.pushManager;
    // On iOS 18.4+ the document and a root-scoped worker share the same subscription.
    if (registration.scope && new URL(registration.scope).pathname === '/' && window.pushManager?.subscribe) {
      try {
        subscription = await window.pushManager.getSubscription();
        pushManager = window.pushManager;
      } catch (_) {
        subscription = await pushManager.getSubscription();
      }
    } else {
      subscription = await pushManager.getSubscription();
    }
    const complete = Boolean(subscription && localStorage.getItem('submarineConfigured') === '1');
    node('connect').hidden = complete;
    node('settings').hidden = !complete;
    node('status').textContent = complete ? 'Подписка сохранена. Проверьте подтверждение Relay в Submarine.' : 'Подключите уведомления';
    node('subscribe').disabled = false;
    const call = new URLSearchParams(location.search).get('call') === '1';
    if (call) showCall();
    if (complete) openOnLaunch();
  } catch (_) {
    showError('Не удалось запустить сервис уведомлений. Проверьте HTTPS и подключение.');
  }
}
node('settings').addEventListener('click', () => {
  configuring = true;
  node('connect').hidden = false;
  node('code-controls').hidden = false;
  node('finish').hidden = true;
  node('settings').hidden = true;
  node('status').textContent = 'Подключите уведомления';
});
node('paste').addEventListener('click', async () => {
  showError('');
  try {
    const value = (await navigator.clipboard.readText()).trim();
    if (!value) throw new Error('empty');
    node('code').value = value;
  } catch (_) {
    node('code').focus();
    showError('Нажмите и удерживайте поле, затем выберите «Вставить» в меню iOS.');
  }
});
node('subscribe').addEventListener('click', async () => {
  const button = node('subscribe');
  showError('');
  button.disabled = true;
  try {
    const pair = readCode(node('code').value);
    if (!registration || !pushManager) throw new Error('Подождите загрузки сервиса уведомлений.');
    if (subscription && encode64(subscription.options.applicationServerKey) !== pair.publicKey) {
      await subscription.unsubscribe();
      subscription = null;
      throw new Error('Прежняя подписка отключена. Нажмите «Разрешить уведомления» ещё раз, чтобы подключить новый сервер.');
    }
    const previous = Notification.permission;
    const options = { userVisibleOnly: true, applicationServerKey: decode64(pair.publicKey) };
    try {
      // WebKit can request permission during subscribe itself. Keep it directly in the tap handler.
      if (!subscription || previous !== 'granted') {
        subscription = null;
        subscription = await pushManager.subscribe(options);
      }
    } catch (error) {
      let failure = error;
      const attempts = [pushManager === window.pushManager ? 'Web Push' : 'Service Worker'];
      if (pushManager !== registration.pushManager && Notification.permission === 'granted') {
        try {
          subscription = await registration.pushManager.subscribe(options);
          pushManager = registration.pushManager;
        } catch (secondError) {
          failure = secondError;
          attempts.push('Service Worker');
        }
      }
      if (!subscription) {
        const detail = String(failure.message || failure.name || '').replace(/https?:\/\/\S+/g, '[URL]').slice(0, 180);
        throw new Error(permissionError(failure, `\n${attempts.join(' / ')}: ${failure.name || 'Error'}${detail ? ' — ' + detail : ''}.`));
      }
    }
    const value = { endpoint: subscription.endpoint, p256dh: encode64(subscription.getKey('p256dh')), auth: encode64(subscription.getKey('auth')) };
    const secret = await crypto.subtle.importKey('raw', decode64(pair.secret), 'AES-GCM', false, ['encrypt']);
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const sealed = await crypto.subtle.encrypt({ name: 'AES-GCM', iv, additionalData: encoder.encode(pair.nonce) }, secret, encoder.encode(JSON.stringify(value)));
    const bytes = new Uint8Array(iv.length + sealed.byteLength);
    bytes.set(iv); bytes.set(new Uint8Array(sealed), iv.length);
    node('code').value = '';
    node('code-controls').hidden = true;
    node('finish').href = `submarine://push/register?nonce=${pair.nonce}&box=${encode64(bytes)}`;
    node('finish').hidden = false;
    node('status').textContent = 'Уведомления разрешены. Завершите подключение в Submarine.';
  } catch (error) {
    showError(error instanceof Error && error.message ? error.message : 'Не удалось подписаться на уведомления.');
  } finally { button.disabled = false; }
});
node('finish').addEventListener('click', () => {
  configuring = false;
  lastNativeOpen = Date.now();
  localStorage.setItem('submarineLastLaunch', String(lastNativeOpen));
  localStorage.setItem('submarineConfigured', '1');
  node('connect').hidden = true;
  node('settings').hidden = false;
  node('status').textContent = 'Проверьте подтверждение Relay в Submarine.';
});
initialize();

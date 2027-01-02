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
  clearBadgeOnOpen();
  location.href = node('open').href;
}
function clearBadgeOnOpen() {
  if (!installed || configuring || localStorage.getItem('submarineConfigured') !== '1') return;
  const message = { kind: 'opened', at: Date.now() };
  // Keep the handoff in the original tap. Waiting for the worker here can lose the user gesture.
  try {
    const worker = navigator.serviceWorker?.controller || registration?.active;
    if (worker) worker.postMessage(message);
    else navigator.serviceWorker?.ready?.then(ready => ready.active?.postMessage(message)).catch(() => {});
  } catch (_) {}
  try {
    const cleared = navigator.clearAppBadge ? navigator.clearAppBadge() : navigator.setAppBadge?.(0);
    cleared?.catch(() => {});
  } catch (_) {}
}
node('open').addEventListener('click', () => {
  if (node('open').href.startsWith('submarine://push/open')) clearBadgeOnOpen();
});
function openOnLaunch() {
  if (!installed || localStorage.getItem('submarineConfigured') !== '1' || document.visibilityState !== 'visible') return;
  // Older versions saved "configured" before the native app received the subscription.
  // Leave their settings accessible until the user completes a new handoff.
  if (localStorage.getItem('submarineHandoff') !== '2' && new URLSearchParams(location.search).get('call') !== '1') return;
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
// Save only the stage, never the connection code or subscription keys.
const attemptKey = 'submarinePushAttempt';
function stage(value) {
  try {
    if (value) sessionStorage.setItem(attemptKey, value);
    else sessionStorage.removeItem(attemptKey);
  } catch (_) {}
}
function interruptedStage() {
  try { return sessionStorage.getItem(attemptKey); } catch (_) { return null; }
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
    node('status').textContent = complete
      ? 'Подписка сохранена на этом устройстве. В Submarine проверьте отметку «Relay подтвердил подписку Web Push».'
      : 'Подключите уведомления';
    node('subscribe').disabled = false;
    const call = new URLSearchParams(location.search).get('call') === '1';
    if (call) showCall();
    if (complete && localStorage.getItem('submarineHandoff') !== '2' && !call) {
      node('status').textContent = 'Проверьте подписку в Submarine. Если Relay её не подтвердил, нажмите «Настроить уведомления заново».';
    }
    if (interruptedStage()) {
      showError('WebKit прервал подключение на этапе «' + interruptedStage() + '». Вставьте код повторно.');
      stage(null);
    }
    if (complete) openOnLaunch();
  } catch (_) {
    showError('Не удалось запустить сервис уведомлений. Проверьте HTTPS и подключение.');
  }
}
node('settings').addEventListener('click', () => {
  configuring = true;
  localStorage.setItem('submarineHandoff', '0');
  node('connect').hidden = false;
  node('code-controls').hidden = false;
  node('finish').hidden = true;
  if (node('retry')) node('retry').hidden = true;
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
async function sealTransfer(pair, value) {
  const secret = await crypto.subtle.importKey('raw', decode64(pair.secret), 'AES-GCM', false, ['encrypt']);
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const sealed = await crypto.subtle.encrypt({ name: 'AES-GCM', iv, additionalData: encoder.encode(pair.nonce) }, secret, encoder.encode(JSON.stringify(value)));
  const bytes = new Uint8Array(iv.length + sealed.byteLength);
  bytes.set(iv); bytes.set(new Uint8Array(sealed), iv.length);
  return `submarine://push/register?nonce=${pair.nonce}&box=${encode64(bytes)}`;
}

node('subscribe').addEventListener('click', async () => {
  const button = node('subscribe');
  showError('');
  node('open').href = 'submarine://push/open';
  node('open').textContent = 'Открыть Submarine';
  button.disabled = true;
  try {
    const pair = readCode(node('code').value);
    stage('проверка подписки');
    if (!registration || !pushManager) throw new Error('Подождите загрузки сервиса уведомлений.');
    if (subscription && !subscription.endpoint) subscription = null;
    if (subscription && encode64(subscription.options.applicationServerKey) !== pair.publicKey) {
      stage('смена ключа подписки');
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
        stage('получение адреса Web Push');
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
    if (!subscription.endpoint && pushManager !== registration.pushManager) {
      // WebKit can resolve the document subscription with an empty endpoint.
      // Check the worker's subscription before reporting a failed registration.
      stage('запрос подписки Service Worker');
      const worker = registration.pushManager;
      const candidate = await worker.getSubscription() ||
        (Notification.permission === 'granted' ? await worker.subscribe(options) : null);
      if (candidate?.endpoint && encode64(candidate.options.applicationServerKey) === pair.publicKey) {
        subscription = candidate;
        pushManager = worker;
      }
    }
    if (!subscription.endpoint) {
      subscription = null;
      const report = node('open');
      report.href = await sealTransfer(pair, { problem: 'empty-endpoint' });
      report.textContent = 'Проверить связь с Relay в Submarine';
      throw new Error('WebKit вернул пустой адрес доставки. Повторите подключение. Если ошибка сохраняется в симуляторе, проверьте Web Push на физическом iPhone.');
    }
    stage('проверка адреса доставки');
    const endpoint = new URL(subscription.endpoint);
    if (endpoint.protocol !== 'https:' || !endpoint.hostname.endsWith('.push.apple.com')) {
      throw new Error('WebKit не предоставил адрес Apple Web Push. Проверьте подключение на физическом iPhone.');
    }
    const value = { endpoint: subscription.endpoint, p256dh: encode64(subscription.getKey('p256dh')), auth: encode64(subscription.getKey('auth')) };
    const transfer = await sealTransfer(pair, value);
    node('code').value = '';
    node('code-controls').hidden = true;
    node('finish').href = transfer;
    node('finish').hidden = false;
    localStorage.setItem('submarineHandoff', '0');
    if (node('retry')) node('retry').hidden = true;
    node('status').textContent = 'Уведомления разрешены. Завершите подключение в Submarine.';
  } catch (error) {
    showError(error instanceof Error && error.message ? error.message : 'Не удалось подписаться на уведомления.');
  } finally { stage(null); button.disabled = false; }
});
node('finish').addEventListener('click', () => {
  configuring = false;
  lastNativeOpen = Date.now();
  localStorage.setItem('submarineLastLaunch', String(lastNativeOpen));
  localStorage.setItem('submarineConfigured', '1');
  localStorage.setItem('submarineHandoff', '2');
  node('connect').hidden = true;
  node('settings').hidden = false;
  node('status').textContent = 'Проверьте в Submarine отметку «Relay подтвердил подписку Web Push». Если приложение не открылось, повторите передачу.';
  // A blocked custom URL must not require a new Apple subscription.
  if (node('retry')) {
    node('retry').href = node('finish').href;
    node('retry').hidden = false;
  }
});
initialize();

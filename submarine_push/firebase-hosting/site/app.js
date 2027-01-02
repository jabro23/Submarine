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
function showError(message) { node('error').textContent = message; }
function showCall() {
  node('status').textContent = 'Входящий звонок. Откройте приложение, чтобы ответить.';
  node('open').textContent = 'Открыть и ответить';
  node('open').href = 'submarine://push/open?call=1';
}
let lastNativeOpen = 0;
let configuring = false;
function openNative() {
  const now = Date.now();
  if (now - lastNativeOpen < 1200 || configuring) return;
  lastNativeOpen = now;
  location.href = node('open').href;
}
function openOnLaunch() {
  if (!installed || localStorage.getItem('submarineConfigured') !== '1' || document.visibilityState !== 'visible') return;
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
let registration;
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
    const subscription = await registration.pushManager.getSubscription();
    const complete = Boolean(subscription && localStorage.getItem('submarineConfigured') === '1');
    node('connect').hidden = complete;
    node('settings').hidden = !complete;
    node('status').textContent = complete ? 'Готов к получению уведомлений' : 'Подключите уведомления';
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
    if (!registration) throw new Error('Подождите загрузки сервиса уведомлений.');
    // Request permission within the explicit button gesture.
    if (Notification.permission !== 'granted' && await Notification.requestPermission() !== 'granted') {
      throw new Error('Разрешите уведомления для Submarine в настройках iOS.');
    }
    let subscription = await registration.pushManager.getSubscription();
    if (subscription && encode64(subscription.options.applicationServerKey) !== pair.publicKey) {
      await subscription.unsubscribe();
      subscription = null;
    }
    if (!subscription) subscription = await registration.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: decode64(pair.publicKey) });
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
  localStorage.setItem('submarineConfigured', '1');
  node('connect').hidden = true;
  node('settings').hidden = false;
  node('status').textContent = 'Проверьте подтверждение Relay в Submarine.';
});
initialize();

(() => {
  if (window !== top || !['https://vk.ru', 'https://vk.com'].includes(location.origin) ||
      !location.pathname.startsWith('/call/join/') || window.submarineGuestNameInstalled) return;
  window.submarineGuestNameInstalled = true;
  const guest = 'Гость ' + (10000 + crypto.getRandomValues(new Uint32Array(1))[0] % 90000);
  let submitted = false;
  let userEdited = false;
  function guestField(input) {
    return input instanceof HTMLInputElement && ['text', 'search'].includes(input.type) &&
      /ваше имя|your name|имя гостя|guest name/i.test([input.placeholder, input.getAttribute('aria-label'),
        ...Array.from(input.labels || [], label => label.textContent)].join(' '));
  }
  document.addEventListener('input', event => {
    if (event.isTrusted && guestField(event.target)) userEdited = true;
  }, true);
  function fill() {
    const input = Array.from(document.querySelectorAll('input')).find(field =>
      guestField(field) && !field.readOnly && !field.disabled && field.getClientRects().length);
    if (!input || submitted) return;

    if (!input.value && !userEdited) {
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(input,guest);
      input.dispatchEvent(new Event('input',{bubbles:true}));
      input.dispatchEvent(new Event('change',{bubbles:true}));
    }
    const join = Array.from(document.querySelectorAll('button,[role=button]')).find(button =>
      /^(присоединиться|join)$/i.test(button.textContent.trim()) &&
      !button.disabled && button.getAttribute('aria-disabled') !== 'true' &&
      button.getClientRects().length && getComputedStyle(button).visibility === 'visible');
    if (join && input.value.trim()) {
      submitted = true;
      observer.disconnect();
      join.click();
    }
  }
  const observer = new MutationObserver(fill);
  observer.observe(document,{subtree:true,childList:true,attributes:true,
    attributeFilter:['placeholder','aria-label','disabled','aria-disabled','readonly','hidden','class','style']});
  fill();
})();

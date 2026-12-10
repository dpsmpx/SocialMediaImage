(() => {
  'use strict';
  const api = '/_site/activity.php';
  const id = () => [...crypto.getRandomValues(new Uint8Array(16))].map(n => n.toString(16).padStart(2, '0')).join('');
  const local = document.documentElement.lang === 'ru';
  const contact = document.querySelector('[data-contact-form]');
  if (contact) {
    let message = id();
    contact.addEventListener('submit', async event => {
      event.preventDefault();
      const button = contact.querySelector('button');
      const output = contact.querySelector('output');
      button.disabled = true;
      try {
        const result = await fetch(api + '?op=contact', {method: 'POST', credentials: 'omit', headers: {'Content-Type': 'application/json'},
          body: JSON.stringify({message, text: contact.elements.text.value, fax: contact.elements.fax.value})});
        if (!result.ok) throw Error();
        contact.reset();
        message = id();
        output.textContent = local ? 'Обращение принято.' : 'Message received.';
      } catch {
        output.textContent = local ? 'Отправка не завершилась. Текст сохранён в форме.' : 'Sending failed. Your text is still in the form.';
      } finally { button.disabled = false; }
    });
  }
  const counters = document.querySelector('[data-site-metrics]');
  if (!counters) return;
  const page = counters.dataset.siteMetrics;
  const visit = id();
  let visitor = id();
  try {
    const stored = localStorage.getItem('dpsmpx-visitor');
    if (/^[a-f0-9]{32}$/.test(stored || '')) visitor = stored;
    else localStorage.setItem('dpsmpx-visitor', visitor);
  } catch { /* Для браузера без локального хранилища ID ограничен текущей страницей. */ }
  const headings = [...document.querySelectorAll('main h1, main h2, main h3')];
  const totals = {};
  let previous = performance.now(), section = 's0', active = false;
  function update() {
    const now = performance.now();
    const elapsed = Math.floor(now - previous);
    if (active && elapsed > 0 && elapsed <= 3000) totals[section] = (totals[section] || 0) + elapsed;
    previous = now;
    active = !document.hidden && document.hasFocus();
    if (!active) return;
    const needle = innerHeight * 0.4;
    let index = headings.length - 1;
    while (index >= 0 && headings[index].getBoundingClientRect().top > needle) index--;
    section = 's' + (index + 1);
  }
  function render(stats) {
    counters.querySelector('[data-visitors]').textContent = Number(stats.visitors).toLocaleString();
    const seconds = Math.floor(stats.milliseconds / 1000);
    counters.querySelector('[data-duration]').textContent = `${Math.floor(seconds / 3600)}:${String(Math.floor(seconds / 60) % 60).padStart(2, '0')}:${String(seconds % 60).padStart(2, '0')}`;
  }
  async function send(leaving = false) {
    try {
      const result = await fetch(api + '?op=activity', {method: 'POST', credentials: 'omit', keepalive: leaving,
        headers: {'Content-Type': 'application/json'}, body: JSON.stringify({visitor, visit, page, sections: totals})});
      if (result.ok && !leaving) render(await result.json());
    } catch { /* Следующая отправка передаст те же накопительные суммы. */ }
  }
  update();
  void send();
  setInterval(update, 1000);
  setInterval(() => { if (!document.hidden) void send(); }, 15000);
  document.addEventListener('visibilitychange', () => { update(); if (document.hidden) void send(true); });
  window.addEventListener('focus', update);
  window.addEventListener('blur', update);
  window.addEventListener('pagehide', () => { update(); void send(true); });
})();

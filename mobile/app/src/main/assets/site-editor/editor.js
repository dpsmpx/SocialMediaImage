'use strict';

const $ = id => document.getElementById(id);
const frame = $('preview');
const form = $('form');
const preset = () => ({ version: 1, pages: {}, navigation: {}, palette: {} });
let state, route = '/', panel = null, pendingTitle = '', busy = false, rememberedScroll = 0;

function el(tag, text = '', className = '') {
  const node = document.createElement(tag);
  if (text) node.textContent = text;
  if (className) node.className = className;
  return node;
}
function button(label, fn, className = '') {
  const node = el('button', label, className);
  node.type = 'button';
  node.addEventListener('click', fn);
  return node;
}
function showStatus(text, error = false) {
  $('status').textContent = text;
  $('status').toggleAttribute('data-error', error);
}
function tools() {
  for (const id of ['page', 'add', 'nav', 'theme', 'route']) $(id).disabled = busy || !state;
  $('reload').disabled = busy;
  $('undo').disabled = busy || !state?.undo;
  const presentation = state?.presentation;
  $('approve').disabled = busy || !!state?.errors.length || !presentation || !!presentation.approved ||
    !['pages', 'navigation', 'palette', 'footer'].some(key => Object.keys(presentation[key] || {}).length);
  $('save').disabled = busy;
}
function send(command, data = {}, description = 'Сохраняем и пересобираем страницу…') {
  if (busy) return;
  if (!['close', 'pick_image'].includes(command)) {
    busy = true;
    showStatus(description);
    tools();
  }
  const request = {command, data: {...data, revision: state?.revision}};
  if (window.siteEditorTransport) window.siteEditorTransport(request);
  else window.prompt('smi-editor', JSON.stringify(request));
}
function dirty() {
  if (panel) panel.dirty = true;
}
function guard() {
  return !busy && (!panel?.dirty || window.confirm('Закрыть несохранённые изменения?'));
}
function dismiss() {
  panel?.revert?.();
  panel = null;
  $('panel').hidden = true;
  frame.contentDocument?.querySelector('.smi-active')?.classList.remove('smi-active');
}
function openPanel(title, save, draw) {
  if (!guard()) return;
  dismiss();
  panel = {save, dirty: false};
  $('panel-title').textContent = title;
  $('panel-actions').hidden = !save;
  $('panel').hidden = false;
  form.replaceChildren();
  draw(panel);
}
function confirmAction(title, explanation, action) {
  openPanel(title, null, () => form.append(el('p', explanation), button('Подтвердить', action, 'primary')));
}
function showPage(path, keepScroll = false) {
  if (!state?.pages[path]) return;
  rememberedScroll = keepScroll ? frame.contentWindow?.scrollY || 0 : 0;
  route = path;
  $('route').value = route;
  frame.src = route + '?preview=' + state.version;
}
function selectRoute(path) {
  if (path === route) return;
  if (!guard()) {
    $('route').value = route;
    return;
  }
  dismiss();
  showPage(path);
}
function enter() {
  send('editor_open', {}, 'Собираем рабочую копию…');
}

window.siteEditorReceive = function (result) {
  if (result.kind === 'image') {
    panel?.image?.(result.token);
    return;
  }
  busy = false;
  if (result.kind === 'failure') {
    showStatus(result.message || 'Действие не завершилось', true);
    tools();
    return;
  }
  if (result.kind === 'editor_variant') {
    drawVariant(result.data);
    tools();
    return;
  }
  if (result.kind === 'editor_source') {
    drawSource(result.data, sourceRequest);
    tools();
    return;
  }
  state = result.data;
  $('route').replaceChildren();
  for (const [path, page] of Object.entries(state.pages)) {
    const option = el('option', `${page.title} · ${path}`);
    option.value = path;
    $('route').append(option);
  }
  const expanded = requestedRoute && state.pages[requestedRoute] ? requestedRoute : (state.pages[route] ? route : '/');
  requestedRoute = '';
  dismiss();
  if (state.errors.length) showStatus(state.errors.slice(0, 3).join('\n'), true);
  else if (result.kind === 'editor_open') showStatus('Нажмите текст или ✎ на странице, чтобы открыть его настройки.');
  else if (result.kind === 'editor_approve_presentation') showStatus('Оформление одобрено для следующей сборки выпуска.');
  else if (result.kind === 'editor_approve_variant') showStatus('Материал проверен и одобрен для сборки выпуска.');
  else if (result.kind === 'editor_save_variant') showStatus('Веб-вариант сохранён. Чтобы выпустить эту версию, проверьте и одобрите её.');
  else showStatus(result.kind === 'editor_undo' ? 'Последнее изменение отменено.' : 'Сохранено в рабочей копии.');
  showPage(expanded, expanded === route);
  tools();
};
let requestedRoute = '', sourceRequest = null;

frame.addEventListener('load', () => {
  const doc = frame.contentDocument;
  if (!doc?.head || !state?.pages[route]) return;
  const stylesheet = doc.createElement('link');
  stylesheet.rel = 'stylesheet';
  stylesheet.href = '/_studio/frame.css';
  doc.head.append(stylesheet);
  frame.contentWindow.scrollTo(0, rememberedScroll);
  const page = state.pages[route];
  for (const section of doc.querySelectorAll('[data-smi-section]')) {
    const id = section.dataset.smiSection;
    const meta = page.sections.find(entry => entry.id === id);
    const edit = doc.createElement('button');
    edit.type = 'button';
    edit.className = 'smi-edit';
    edit.textContent = '✎';
    edit.setAttribute('aria-label', `Редактировать: ${meta?.label || 'секция'}`);
    section.prepend(edit);
    section.addEventListener('click', event => {
      if (event.target.closest('a')) return;
      if (id.startsWith('s-')) drawSection(id);
      else if (page.entry && (route !== '/' && route !== '/en/' || section.querySelector('.lead') && event.target.closest('.hero'))) {
        openVariant(page.entry);
      } else drawPage(id);
      if (panel || busy) {
        doc.querySelector('.smi-active')?.classList.remove('smi-active');
        section.classList.add('smi-active');
        requestAnimationFrame(() => section.scrollIntoView({block: 'center'}));
      }
    });
  }
  doc.addEventListener('click', event => {
    const anchor = event.target.closest('a[href]');
    if (!anchor) return;
    event.preventDefault();
    const raw = anchor.getAttribute('href');
    let target;
    try { target = new URL(raw, frame.src); } catch { return; }
    if (target.hash && target.pathname === route) {
      doc.getElementById(decodeURIComponent(target.hash.slice(1)))?.scrollIntoView();
    } else if (state.pages[target.pathname] && (raw.startsWith('/') && !raw.startsWith('//') || target.hostname === 'dpsmpx.com')) {
      selectRoute(target.pathname);
    } else showStatus('Ссылка сохранена в предпросмотре. Для редактирования нажмите ✎ рядом с секцией.');
  });
  doc.addEventListener('submit', event => event.preventDefault());
  doc.querySelector('.site-footer')?.addEventListener('click', event => {
    if (!event.target.closest('a')) drawFooter();
  });
});

function labelled(label, node) {
  const wrapper = el('label', '', 'field');
  wrapper.append(el('span', label), node);
  return wrapper;
}
function input(label, value, change, options = {}) {
  const node = el(options.multiline ? 'textarea' : 'input');
  if (options.multiline) node.rows = options.rows || 3;
  else node.type = options.type || 'text';
  if (options.placeholder) node.placeholder = options.placeholder;
  if (options.limit) node.maxLength = options.limit;
  node.value = value ?? '';
  node.addEventListener('input', () => { change(node.value); dirty(); });
  return labelled(label, node);
}
function check(label, value, change) {
  const wrapper = el('label', '', 'check');
  const node = el('input');
  node.type = 'checkbox';
  node.checked = !!value;
  node.addEventListener('change', () => { change(node.checked); dirty(); });
  wrapper.append(node, el('span', label));
  return wrapper;
}
function select(label, value, choices, change) {
  const node = el('select');
  for (const [key, title] of choices) {
    const option = el('option', title);
    option.value = key;
    node.append(option);
  }
  node.value = value ?? '';
  node.addEventListener('change', () => {
    const previous = panel;
    change(node.value);
    if (previous === panel) dirty();
  });
  return labelled(label, node);
}
function presentation() {
  return structuredClone(state?.presentation || preset());
}
function optionsFor(value, path = route) {
  return value.pages[path] ??= {};
}

function liveText(node, controls) {
  if (!node) return () => {};
  const original = node.textContent;
  const previous = controls.revert;
  controls.revert = () => { previous?.(); node.textContent = original; };
  return value => { node.textContent = value; };
}
function present(value, extra = {}) {
  send('editor_save_presentation', {value, ...extra});
}
function move(list, index, offset) {
  const other = index + offset;
  if (other < 0 || other >= list.length) return;
  [list[index], list[other]] = [list[other], list[index]];
  dirty();
}
function openVariant(ids) {
  if (!guard()) return;
  dismiss();
  send('editor_variant', {ids}, 'Открываем веб-вариант…');
}
function openSource(kind, key, title) {
  if (!guard()) return;
  dismiss();
  sourceRequest = {kind, key};
  pendingTitle = title;
  send('editor_source', sourceRequest, 'Открываем данные раздела…');
}

function drawPage(active) {
  const page = state.pages[route];
  const model = presentation();
  const info = optionsFor(model);
  const isMaterial = page.entry && route !== '/' && route !== '/en/';
  openPanel('Страница', isMaterial ? null : () => present(model), () => {
    form.append(el('p', route, 'hint'));
    if (page.entry) form.append(button(route === '/' || route === '/en/' ? 'Материал «Обо мне»' : 'Текст и оформление материала', () => openVariant(page.entry), 'primary'));
    if (!isMaterial) {
      if (route !== '/' && route !== '/en/') form.append(input('Заголовок', info.title || page.title, v => { info.title = v; }, {limit: 160}));
      form.append(input('Описание для поиска', info.description || page.description, v => { info.description = v; }, {multiline: true, limit: 320}));
      if (info.created) form.append(check('Показывать в меню', info.menu, v => { info.menu = v; }));
      const sections = page.sections.filter(section => !section.fixed);
      const order = info.order = sections.map(section => section.id);
      const list = el('div', '', 'list');
      function draw() {
        list.replaceChildren();
        for (const [index, id] of order.entries()) {
          const section = sections.find(item => item.id === id);
          const row = el('div', '', 'list-item');
          const hidden = (info.hidden || []).includes(id);
          const title = el('span', `${id === active ? '● ' : ''}${section.label}${hidden ? ' · скрыта' : ''}`);
          row.append(title, button('↑', () => { move(order, index, -1); draw(); }), button('↓', () => { move(order, index, 1); draw(); }),
            button(hidden ? 'Показать' : 'Скрыть', () => {
              info.hidden = hidden ? info.hidden.filter(key => key !== id) : [...(info.hidden || []), id];
              dirty(); draw();
            }));
          if (id.startsWith('s-')) row.append(button('✎', () => drawSection(id)));
          list.append(row);
        }
      }
      draw();
      if (sections.length) form.append(el('strong', 'Секции'), list);
      form.append(button('Добавить секцию', () => drawSection()));
      if (info.created) form.append(button('Удалить страницу', () => confirmAction('Удаление страницы', 'Страница и её секции будут убраны из рабочей копии.', () => {
        delete model.pages[route];
        present(model);
      })));
    }
    const pid = route.match(/^\/(?:en\/)?projects\/([^/]+)\/$/)?.[1];
    if (pid && state.projects[pid]) form.append(button('Данные проекта', () => openSource('project', pid, state.projects[pid])));
    if (route === '/' || route === '/en/') form.append(button('Ссылки и контакт на главной', () => openSource('home', null, 'Ссылки главной')));
    if (route === '/path/' || route === '/en/path/') form.append(button('Станции и цель', () => openSource('path', null, 'Данные «Пути»')));
    if (route === '/ecosystem/') form.append(button('Роли и стадии', () => openSource('ecosystem', null, 'Данные «Экосистемы»')));
    form.append(button('Подвал сайта', drawFooter));
    const tools = el('details');
    tools.append(el('summary', 'Факты и адреса сайта'),
      select('Публичный факт', '', [['', 'Выбрать факт'], ...state.facts.map(f => [f.id, `${f.id} · ${f.statement}`])],
        value => { if (value) openSource('fact', value, `Факт ${value}`); }),
      select('Адрес площадки', '', [['', 'Выбрать ссылку'], ...state.links.map(l => [l.id, `${l.id} · ${l.url}`])],
        value => { if (value) openSource('link', value, `Ссылка ${value}`); }));
    form.append(tools);
  });
}

function drawSection(id) {
  const model = presentation();
  const info = optionsFor(model);
  const list = info.sections ??= [];
  const block = list.find(b => b.id === id) || {id: 's-' + crypto.randomUUID().replaceAll('-', '').slice(0, 16), title: '', text: ''};
  if (!id) list.push(block);
  const order = info.order ??= state.pages[route].sections.filter(s => !s.fixed).map(s => s.id);
  if (!order.includes(block.id)) order.push(block.id);
  let token = '', allowed = false;
  const save = () => {
    if (token && !allowed) { showStatus('Подтвердите право на размещение изображения.', true); return; }
    present(model, token ? {imageToken: token, path: route, section: block.id} : {});
  };
  openPanel(id ? 'Секция страницы' : 'Новая секция', save, controls => {
    const heading = id && frame.contentDocument?.querySelector(`[data-smi-section="${id}"] .site-extra h2`);
    const updateTitle = liveText(heading, controls);
    form.append(input('Заголовок секции', block.title, v => { block.title = v; updateTitle(v); }, {limit: 160}),
      input('Текст', block.text, v => { block.text = v; }, {multiline: true, rows: 4, limit: 12000}));
    const photo = el('div', '', 'card');
    const status = el('p', block.image ? 'Изображение сохранено.' : 'Изображение не выбрано.', 'hint');
    controls.image = value => {
      if (!value) return;
      token = value;
      status.textContent = 'Изображение выбрано. Добавьте описание и сохраните.';
      dirty();
    };
    photo.append(status, button('Выбрать изображение', () => send('pick_image')),
      input('Описание изображения', block.alt, v => { block.alt = v; }, {limit: 240}),
      check('У меня есть право опубликовать выбранное изображение', false, v => { allowed = v; }));
    if (block.image) photo.append(button('Убрать изображение', () => {
      delete block.image; token = ''; status.textContent = 'Изображение будет убрано при сохранении.'; dirty();
    }));
    form.append(photo, input('Подпись ссылки', block.button, v => { block.button = v; }, {limit: 100}),
      input('Адрес ссылки', block.url, v => { block.url = v; }, {placeholder: 'https://… или /projects/'}));
    if (id) form.append(button('Удалить секцию', () => confirmAction('Удаление секции', 'Секция будет убрана из рабочей копии.', () => {
      info.sections = list.filter(b => b.id !== id);
      info.order = order.filter(key => key !== id);
      info.hidden = (info.hidden || []).filter(key => key !== id);
      present(model);
    })));
  });
}
function newPage() {
  const model = presentation();
  const data = {part: '', title: '', lang: state.pages[route].lang, menu: true, description: ''};
  openPanel('Новая страница', () => {
    const part = data.part.trim();
    if (!/^[a-z0-9][a-z0-9-]*$/.test(part)) { showStatus('Адрес — латинские буквы, цифры и дефис.', true); return; }
    const path = `${data.lang === 'en' ? '/en' : ''}/${part}/`;
    if (state.pages[path]) { showStatus('Такой адрес уже занят.', true); return; }
    model.pages[path] = {created: true, title: data.title, description: data.description, menu: data.menu, sections: []};
    requestedRoute = path;
    present(model);
  }, () => form.append(input('Заголовок', '', v => { data.title = v; }, {limit: 160}),
    input('Адрес', '', v => { data.part = v; }, {placeholder: 'novyi-razdel'}),
    select('Язык', data.lang, [['ru', 'Русский'], ['en', 'English']], v => { data.lang = v; }),
    input('Описание', '', v => { data.description = v; }, {multiline: true, limit: 320}),
    check('Показывать в меню', true, v => { data.menu = v; })));
}

function newArticle() {
  const article = {slug: '', title: '', objective: '', lang: state.pages[route].lang, audience: 'developers'};
  openPanel('Новая статья', () => {
    article.slug = article.slug.trim();
    if (!/^[a-z0-9][a-z0-9-]*$/.test(article.slug)) { showStatus('Адрес — латинские буквы, цифры и дефис.', true); return; }
    requestedRoute = `${article.lang === 'en' ? '/en' : ''}/articles/${article.slug}/`;
    send('editor_create_article', article);
  }, () => form.append(input('Заголовок', '', v => { article.title = v; }, {limit: 160}),
    input('Адрес', '', v => { article.slug = v; }, {placeholder: 'novaya-statya', limit: 80}),
    input('Что должен понять или сделать читатель', '', v => { article.objective = v; }, {multiline: true, limit: 500}),
    select('Язык', article.lang, [['ru', 'Русский'], ['en', 'English']], v => { article.lang = v; }),
    select('Читатели', article.audience, [['developers', 'Разработчики'], ['players', 'Игроки'], ['technical', 'Техническая аудитория'],
      ['ai_developers', 'Разработчики ИИ'], ['collaborators', 'Соавторы'], ['professional', 'Специалисты']], v => { article.audience = v; })));
}

function drawMenu() {
  const model = presentation();
  let lang = state.pages[route].lang;
  const list = el('div', '', 'list');
  function draw() {
    const original = state.menu[lang] || [];
    const prior = model.navigation[lang] || [];
    const order = model.navigation[lang] = [...prior.filter(item => original.some(link => link.path === item.path)),
      ...original.filter(link => !prior.some(item => item.path === link.path)).map(link => ({path: link.path, label: '', hidden: false}))];
    list.replaceChildren();
    for (const [index, item] of order.entries()) {
      const row = el('div', '', 'card');
      const origin = original.find(link => link.path === item.path);
      row.append(input(`${origin.label} · ${item.path}`, item.label, v => { item.label = v; }, {placeholder: origin.label, limit: 60}));
      const controls = el('div', '', 'row');
      controls.append(button('↑', () => { move(order, index, -1); draw(); }), button('↓', () => { move(order, index, 1); draw(); }));
      if (!['/', '/en/'].includes(item.path)) controls.append(check('Скрыть', item.hidden, v => { item.hidden = v; }));
      row.append(controls); list.append(row);
    }
  }
  openPanel('Меню сайта', () => present(model), () => {
    form.append(select('Язык меню', lang, [['ru', 'Русский'], ['en', 'English']], v => { lang = v; draw(); }), list);
    draw();
  });
}
function drawTheme() {
  const model = presentation();
  const names = {ink: 'Фон', graphite: 'Панели', line: 'Границы', mist: 'Вторичный текст', paper: 'Текст',
    human: 'Акцент', ai: 'ИИ', verified: 'Проверено'};
  openPanel('Тема сайта', () => present(model), () => {
    for (const mode of ['dark', 'light']) {
      const group = el('details');
      group.open = mode === 'dark';
      group.append(el('summary', mode === 'dark' ? 'Тёмная палитра' : 'Светлая палитра'));
      const entries = el('div', '', 'row');
      for (const [key, color] of Object.entries(state.palette[mode])) {
        const field = input(names[key] || key, color, v => { (model.palette[mode] ??= {})[key] = v; }, {type: 'color'});
        field.classList.add('option');
        entries.append(field);
      }
      group.append(entries); form.append(group);
    }
    form.append(el('p', 'После сохранения генератор проверит читаемость текста на обоих фонах.', 'hint'));
  });
}

function drawFooter() {
  const model = presentation();
  const lang = state.pages[route].lang;
  const footer = (model.footer ??= {})[lang] ??= {};
  openPanel('Подвал сайта', () => present(model), () => form.append(
    input('Дополнительный текст', footer.text, value => { footer.text = value; }, {multiline: true, limit: 240}),
    input('Подпись ссылки', footer.label, value => { footer.label = value; }, {limit: 100}),
    input('Адрес ссылки', footer.url, value => { footer.url = value; }, {placeholder: 'https://… или /projects/'})));
}

const labels = {statement: 'Утверждение', allowed_wording: 'Формулировки', evidence: 'Источники',
  source: 'Источник', date: 'Дата', ref: 'Ссылка или коммит', verification: 'Уровень проверки', kind: 'Тип',
  title: 'Заголовок', name: 'Название', ru: 'Русский', en: 'English', stations: 'Станции', texts: 'Тексты',
  description: 'Описание проекта', features: 'Особенности проекта', goals: 'Цели', goal: 'Цель', nodes: 'Узлы', fact: 'Факт', idx: 'Номер формулировки (с 0)', milestone: 'Веха',
  social_links: 'Публичные ссылки', contact: 'Контакт', projects: 'Проекты', tagline: 'Короткое описание (факт)',
  status: 'Статус', stages: 'Стадии', roles: 'Роли', links: 'Ссылки', label: 'Подпись', order: 'Порядок',
  page: 'Показывать страницу проекта', facts: 'Факты проекта', weight: 'Роль проекта', former_names: 'Предыдущие названия',
  url: 'Адрес', link: 'Адрес площадки', id: 'Идентификатор', when: 'Период', date_to: 'До', started: 'Начало работы',
  merged: 'Вошли в другой проект', plan: 'Запланировано', cores: 'Ядра', domains: 'Направления', group: 'Группа'};
function fieldLabel(key) { return labels[key] || state.projects[key] || key; }
function drawSource(result, request) {
  const model = result.value;
  const facts = state.facts.map(f => [f.id, `${f.id} · ${f.statement}`]);
  const links = state.links.map(link => [link.id, `${link.id} · ${link.url}`]);
  function editor(value, key, set, parentKey) {
    const title = fieldLabel(key);
    if (typeof value === 'boolean') return check(title, value, set);
    if (Array.isArray(value)) {
      const group = el('details');
      group.append(el('summary', `${title} · ${value.length}`));
      const items = el('div', '', 'tree');
      function draw() {
        items.replaceChildren();
        for (let i = 0; i < value.length; i++) {
          const card = el('div', '', 'card');
          card.append(editor(value[i], `${i + 1}`, v => { value[i] = v; }, key));
          const controls = el('div', '', 'row');
          controls.append(button('↑', () => { move(value, i, -1); draw(); }), button('↓', () => { move(value, i, 1); draw(); }),
            button('Удалить', () => { value.splice(i, 1); dirty(); draw(); }));
          card.append(controls); items.append(card);
        }
      }
      draw();
      group.append(items, button('Добавить строку', () => {
        let next = '';
        if (key === 'stations') next = {id: '', title: {ru: '', en: ''}, texts: [{fact: ''}]};
        else if (key === 'evidence') next = {kind: 'decision', source: '', date: '', verification: 'decision'};
        else if (['texts', 'cores', 'domains'].includes(key)) next = key === 'texts' ? {fact: ''} : {title: {ru: '', en: ''}, text: {fact: ''}};
        else if (key === 'facts' && request.kind === 'project' && parentKey === '') next = {label: '', facts: ['']};
        else if (key === 'links') next = {id: '', ru: '', en: ''};
        else if (key === 'social_links') next = {link: '', ru: '', en: ''};
        value.push(next); dirty(); draw();
      }));
      return group;
    }
    if (value && typeof value === 'object') {
      const group = el('details');
      group.open = Object.keys(value).length <= 3;
      group.append(el('summary', title), tree(value, key));
      return group;
    }
    if (key === 'fact' || key === 'tagline' || key === 'status' && request.kind === 'project' || ['stages', 'roles', 'facts', 'description', 'features'].includes(parentKey)) {
      const opts = [['', 'Выбрать факт'], ...facts];
      if (value && !opts.some(([id]) => id === value)) opts.push([value, value]);
      return select(title, value, opts, set);
    }
    if (key === 'link' || key === 'contact' || key === 'id' && parentKey === 'links' || typeof value === 'string' && value.startsWith('L-')) {
      return select(title, value, [['', 'Выбрать ссылку'], ...links], set);
    }
    if (request.kind === 'project' && key === 'weight') return select(title, value,
      [['primary', 'Главный'], ['secondary', 'Остальные'], ['background', 'Фоновый'], ['archive', 'Архив']], set);
    if (request.kind === 'project' && key === 'label') return select(title, value,
      [['technology', 'Технологии'], ['platforms', 'Площадки'], ['status', 'Состояние'], ['scale', 'Масштаб'],
        ['code', 'Код'], ['plan', 'План']], set);
    if (typeof value === 'number') return input(title, value, v => set(Number(v)), {type: 'number'});
    return input(title, value, set, {multiline: key === 'statement' || String(value || '').length > 120});
  }
  function tree(value, key = '') {
    const group = el('div', '', 'tree');
    for (const [field, current] of Object.entries(value)) group.append(editor(current, field, v => { value[field] = v; }, key));
    return group;
  }
  openPanel(pendingTitle, () => send('editor_save_source', {...request, value: model}), () => form.append(tree(model)));
}

const blockTypes = [['para', 'Абзац'], ['h2', 'Заголовок'], ['h3', 'Подзаголовок'], ['list', 'Список'], ['pre', 'Схема / текст с отступами']];
const tokenPattern = /\{\{(?:fact|figure|link|release|progress):[^{}]+\}\}/g;
function chip(token) {
  const node = el('span', token.slice(2, -2).replace(/^fact:/, 'Факт · ').replace(/^figure:/, 'График · '), 'token');
  node.contentEditable = 'false';
  node.dataset.token = token;
  return node;
}
function inlineNodes(spans) {
  const fragment = document.createDocumentFragment();
  for (const span of spans) {
    const inner = document.createDocumentFragment();
    let last = 0;
    for (const match of span.text.matchAll(tokenPattern)) {
      inner.append(document.createTextNode(span.text.slice(last, match.index)), chip(match[0]));
      last = match.index + match[0].length;
    }
    inner.append(document.createTextNode(span.text.slice(last)));
    const tag = {bold: 'strong', italic: 'em', code: 'code', link: 'a'}[span.kind];
    if (!tag) { fragment.append(inner); continue; }
    const node = el(tag);
    if (tag === 'a') node.dataset.address = span.url;
    node.append(inner);
    fragment.append(node);
  }
  return fragment;
}
function readInline(root) {
  const spans = [];
  function read(nodes, kind = 'text', url = '') {
    function add(text, current = kind, address = url) {
      if (!text) return;
      const previous = spans.at(-1);
      if (previous?.kind === current && previous.url === address) previous.text += text;
      else spans.push({kind: current, text, url: address});
    }
    for (const node of nodes) {
      if (node.nodeType === Node.TEXT_NODE) add(node.textContent.replace(/[\r\n\u00a0]/g, ' '));
      else if (node instanceof HTMLElement) {
        if (node.dataset.token) { add(node.dataset.token); continue; }
        if (node.tagName === 'BR') { add(' '); continue; }
        const style = {STRONG: 'bold', B: 'bold', EM: 'italic', I: 'italic', CODE: 'code', A: 'link'}[node.tagName];
        read(node.childNodes, style || kind, style === 'link' ? (node.dataset.address || node.getAttribute('href') || '') : url);
      }
    }
  }
  read(root.childNodes);
  return spans;
}
function emptyBlock(kind = 'para') {
  return {kind: kind.startsWith('h') ? 'heading' : kind, level: kind.startsWith('h') ? Number(kind[1]) : 0, lines: [[]]};
}
function drawVariant(data) {
  const blocks = data.blocks;
  let focused = null, caret = null, imageToken = '', allowed = false;
  const body = el('div', '', 'list');
  const toolbar = el('div', '', 'row');
  function updateCaret() {
    const selection = document.getSelection();
    if (focused && selection?.rangeCount && focused.contains(selection.anchorNode) && focused.contains(selection.focusNode)) {
      caret = selection.getRangeAt(0).cloneRange();
    }
  }
  function insert(node, wrap = false) {
    if (!focused?.isConnected) { showStatus('Выберите текстовый блок.', true); return; }
    focused.focus();
    let region = caret;
    if (!region || !focused.contains(region.commonAncestorContainer)) {
      region = document.createRange(); region.selectNodeContents(focused); region.collapse(false);
    }
    if (wrap && region.collapsed) { showStatus('Сначала выделите текст.', true); return; }
    if (wrap) node.textContent = region.toString();
    region.deleteContents(); region.insertNode(node); region.setStartAfter(node); region.collapse(true);
    const selection = document.getSelection(); selection.removeAllRanges(); selection.addRange(region);
    updateCaret(); focused.dispatchEvent(new Event('input'));
  }
  for (const [label, tag] of [['Жирный', 'strong'], ['Курсив', 'em'], ['Моно', 'code']]) {
    toolbar.append(button(label, () => insert(el(tag), true)));
  }
  function draw(open = 0) {
    body.replaceChildren();
    focused = null; caret = null;
    for (const [index, block] of blocks.entries()) {
      const wrapper = el('details');
      const kind = block.kind === 'heading' ? `h${block.level}` : block.kind;
      const blockTitle = blockTypes.find(([value]) => value === kind)?.[1];
      const text = block.lines.flat().map(span => span.text).join('').slice(0, 76);
      const summary = el('summary', `${blockTitle}${text ? ` · ${text}` : ''}`);
      wrapper.open = index === open;
      const inner = el('div', '', 'doc-block');
      inner.append(select('Вид блока', kind, blockTypes, value => {
        const next = emptyBlock(value);
        if (next.kind === 'list') next.lines = block.lines;
        else if (next.kind === 'pre') next.lines = [[{kind: 'text', text: block.lines.map(line => line.map(span => span.text).join('')).join('\n'), url: ''}]];
        else next.lines = [block.lines.flatMap((line, i) => i ? [{kind: 'text', text: ' ', url: ''}, ...line] : line)];
        blocks[index] = next;
        draw(index);
      }));
      if (block.kind === 'pre') {
        inner.append(input('Текст с отступами', block.lines[0]?.[0]?.text || '', value => {
          block.lines = [[{kind: 'text', text: value, url: ''}]];
        }, {multiline: true, rows: 5}));
      } else {
        for (const [i, line] of block.lines.entries()) {
          const editor = el('div', '', 'rich');
          editor.contentEditable = 'true';
          editor.setAttribute('role', 'textbox');
          editor.setAttribute('aria-label', block.kind === 'list' ? `Пункт ${i + 1}` : blockTitle);
          editor.append(inlineNodes(line));
          editor.addEventListener('focus', () => { focused = editor; updateCaret(); });
          editor.addEventListener('keyup', updateCaret);
          editor.addEventListener('pointerup', updateCaret);
          editor.addEventListener('blur', updateCaret);
          editor.addEventListener('keydown', event => { if (event.key === 'Enter') event.preventDefault(); });
          editor.addEventListener('paste', event => {
            event.preventDefault();
            if (event.clipboardData) insert(document.createTextNode(event.clipboardData.getData('text/plain').replace(/\s*\n\s*/g, ' ')));
          });
          editor.addEventListener('input', () => { block.lines[i] = readInline(editor); dirty(); });
          inner.append(editor);
          if (block.kind === 'list' && block.lines.length > 1) inner.append(button('Убрать пункт', () => { block.lines.splice(i, 1); dirty(); draw(index); }));
        }
        if (block.kind === 'list') inner.append(button('Добавить пункт', () => { block.lines.push([]); dirty(); draw(index); }));
      }
      const actions = el('div', '', 'row');
      actions.append(button('↑ Блок', () => { move(blocks, index, -1); draw(Math.max(0, index - 1)); }),
        button('↓ Блок', () => { move(blocks, index, 1); draw(Math.min(blocks.length - 1, index + 1)); }),
        button('Удалить блок', () => { blocks.splice(index, 1); dirty(); draw(Math.min(index, blocks.length - 1)); }));
      inner.append(actions);
      wrapper.append(summary, inner);
      body.append(wrapper);
    }
  }
  const save = () => {
    if (imageToken && !allowed) { showStatus('Подтвердите право на размещение изображения.', true); return; }
    send('editor_save_variant', {ids: data.ids, sha: data.sha, title: data.title, summary: data.summary,
      blocks, alts: data.alts, media: data.media, ...(imageToken ? {imageToken} : {})});
  };
  openPanel('Материал на сайте', save, controls => {
    const heading = !['/', '/en/'].includes(route) && frame.contentDocument?.querySelector('main h1');
    const updateTitle = liveText(heading, controls);
    form.append(input('Заголовок материала', data.title, v => { data.title = v; updateTitle(v); }, {limit: 160}),
      input('Подводка / описание', data.summary, v => { data.summary = v; }, {multiline: true, limit: 300}));
    const media = el('details');
    media.append(el('summary', 'Изображения'));
    const picture = el('div', '', 'list');
    function showMedia() {
      picture.replaceChildren();
      if (imageToken) picture.append(el('p', 'Выбрана новая обложка', 'hint'));
      for (const [i, file] of data.media.entries()) {
        picture.append(input(`Описание · ${file.split('/').at(-1)}`, data.alts[i], v => { data.alts[i] = v; }, {limit: 240}));
      }
      if (imageToken && !data.media.length) picture.append(input('Описание обложки', data.alts[0], v => { data.alts[0] = v; }, {limit: 240}));
    }
    controls.image = token => { if (token) { imageToken = token; showMedia(); dirty(); } };
    media.append(picture, button('Заменить или добавить обложку', () => send('pick_image')),
      check('У меня есть право опубликовать выбранное изображение', false, v => { allowed = v; }),
      button('Убрать обложку', () => { imageToken = ''; data.media.shift(); data.alts.shift(); dirty(); showMedia(); }));
    showMedia();
    form.append(media, el('p', 'В открытом блоке можно выделить текст и применить форматирование.', 'hint'), toolbar);
    const insertions = el('details');
    let address = '', caption = '', fact = '', figure = '';
    insertions.append(el('summary', 'Ссылка, факт или график'),
      input('Подпись ссылки', '', v => { caption = v; }), input('Адрес ссылки', '', v => { address = v; }),
      button('Вставить ссылку', () => {
        if (!/^(?:https?:\/\/[^\s]+|\/(?!\/)[^\s]+)$/.test(address)) { showStatus('Укажите адрес ссылки.', true); return; }
        const node = el('a', caption || address); node.dataset.address = address; insert(node);
      }),
      select('Факт', '', [['', 'Выбрать факт'], ...state.facts.map(f => [f.id, `${f.id} · ${f.statement}`])], v => { fact = v; }),
      button('Вставить факт', () => { if (fact) insert(chip(`{{fact:${fact}}}`)); }),
      select('График', '', [['', 'Выбрать график'], ...state.figures.map(key => [key, key])], v => { figure = v; }),
      button('Добавить график отдельным блоком', () => {
        if (!figure) return;
        const block = emptyBlock(); block.lines = [[{kind: 'text', text: `{{figure:${figure}}}`, url: ''}]];
        blocks.push(block); dirty(); draw(blocks.length - 1);
      }));
    form.append(insertions, body);
    const add = el('div', '', 'row');
    add.append(button('＋ Абзац', () => { blocks.push(emptyBlock()); dirty(); draw(blocks.length - 1); }),
      button('＋ Заголовок', () => { blocks.push(emptyBlock('h2')); dirty(); draw(blocks.length - 1); }),
      button('＋ Список', () => { blocks.push(emptyBlock('list')); dirty(); draw(blocks.length - 1); }));
    form.append(add);
    if (!data.approved) form.append(button('Проверить и одобрить сохранённую версию', () => {
      if (panel?.dirty) { showStatus('Сначала сохраните текущие изменения.', true); return; }
      confirmAction('Одобрение материала', 'Этот текст и изображения будут одобрены для сборки выпуска сайта.',
        () => send('editor_approve_variant', {ids: data.ids, sha: data.sha}, 'Проверяем веб-вариант…'));
    }));
    draw();
  });
}

$('route').addEventListener('change', event => selectRoute(event.target.value));
$('back').addEventListener('click', () => { if (guard()) send('close'); });
$('reload').addEventListener('click', () => { if (guard()) enter(); });
$('close').addEventListener('click', () => { if (guard()) dismiss(); });
$('save').addEventListener('click', () => panel?.save?.());
$('page').addEventListener('click', () => drawPage());
$('add').addEventListener('click', () => openPanel('Добавить на сайт', null, () => {
  const page = state.pages[route];
  form.append(button('Новую страницу', newPage, 'primary'), button('Новую статью', newArticle));
  if (!page.entry || route === '/' || route === '/en/') form.append(button('Секцию на этой странице', () => drawSection()));
  else form.append(button('Блок текста в материале', () => openVariant(page.entry)));
}));
$('nav').addEventListener('click', drawMenu);
$('theme').addEventListener('click', drawTheme);
$('approve').addEventListener('click', () => confirmAction('Одобрение оформления',
  'Страницы, секции, изображения, меню и палитра будут одобрены для следующей сборки выпуска.',
  () => send('editor_approve_presentation')));
$('undo').addEventListener('click', () => confirmAction('Отмена изменения', 'Рабочая копия вернётся к предыдущему сохранению.', () => send('editor_undo')));
window.siteEditorBack = function () {
  if (!guard()) return true;
  if (panel) { dismiss(); return true; }
  return false;
};
tools();
enter();

(function () {
  'use strict';
  const $view = document.getElementById('view');
  const $sheet = document.getElementById('sheet');
  const $box = $sheet.firstElementChild;

  // Builds elements with text nodes only, so imported web content is never parsed as HTML.
  function el(tag, props, ...kids) {
    const node = document.createElement(tag);
    for (const [k, v] of Object.entries(props || {})) {
      if (k.startsWith('on')) node.addEventListener(k.slice(2), v);
      else if (k in node) node[k] = v;
      else node.setAttribute(k, v);
    }
    node.append(...kids.flat().filter(k => k !== null && k !== undefined && k !== false));
    return node;
  }
  const btn = (text, onclick, className = '') => el('button', { type: 'button', onclick, className }, text);
  const photo = (name, className) => el('img', { src: '/images/' + name, className: className || '', alt: '' });
  const newId = () => Date.now().toString(36) + Math.random().toString(36).slice(2, 8);
  const lines = (text) => text.split('\n').map(s => s.trim()).filter(Boolean);

  let toastTimer;
  window.toast = (message) => {
    const t = document.getElementById('toast');
    t.textContent = message;
    t.hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { t.hidden = true; }, 3500);
  };

  let recipes;
  try {
    recipes = JSON.parse(Native.load() || '[]');
  } catch (e) {
    $view.append(el('h1', null, 'Could not read your recipes'), el('p', null, 'Nothing has been changed. Close the app and try again.'));
    return;
  }
  const save = () => { if (!Native.save(JSON.stringify(recipes))) toast('Could not save. Is the phone full?'); };
  const find = (id) => recipes.find(r => r.id === id);

  let screen = { name: 'list' };
  let query = '';

  function go(next) {
    screen = next;
    closeSheet();
    Native.keepScreenOn(next.name === 'cook');
    render();
    scrollTo(0, 0);
  }
  function render() {
    $view.replaceChildren();
    ({ list: renderList, recipe: renderRecipe, edit: renderEditor, cook: renderCook })[screen.name]();
  }

  function openSheet(...content) {
    $box.replaceChildren(...content.flat());
    $sheet.hidden = false;
  }
  function closeSheet() {
    $sheet.hidden = true;
    pending = null; // closing the sheet cancels an import in progress
  }
  $sheet.addEventListener('click', (e) => { if (e.target === $sheet) closeSheet(); });

  const confirmSheet = (question, action, onYes) =>
    openSheet(el('p', null, question), btn(action, () => { closeSheet(); onYes(); }, 'danger'), btn('Cancel', closeSheet));

  window.goBack = () => {
    if (!$sheet.hidden) { closeSheet(); return true; }
    if (screen.name === 'list') return false;
    if (screen.name === 'edit') leaveEditor();
    else if (screen.name === 'cook') go({ name: 'recipe', id: screen.id });
    else go({ name: 'list' });
    return true;
  };

  // ---- List ----
  function renderList() {
    const results = el('div');
    const fill = () => {
      const words = query.toLowerCase().split(/\s+/).filter(Boolean);
      const shown = recipes
        .filter(r => { const hay = [r.title, ...r.ingredients].join(' ').toLowerCase(); return words.every(w => hay.includes(w)); })
        .sort((a, b) => a.title.localeCompare(b.title));
      results.replaceChildren(...shown.map(r => el('button', { className: 'card', type: 'button', onclick: () => go({ name: 'recipe', id: r.id }) },
        r.photos.length ? photo(r.photos[0], 'thumb') : el('span', { className: 'thumb' }, '🍲'),
        el('span', null, el('strong', null, r.title), el('br'),
          el('span', { className: 'dim' }, r.totalTime || r.cookTime || `${r.ingredients.length} ingredients`)))));
      if (!shown.length) results.append(el('p', { className: 'dim' }, recipes.length ? 'No matches.' : 'No recipes yet. Add one, or share a recipe page from your browser to this app.'));
    };
    fill();
    $view.append(
      el('h1', null, 'Recipes'),
      el('input', { type: 'search', placeholder: 'Search by name or ingredient', value: query, oninput: (e) => { query = e.target.value; fill(); } }),
      results,
      btn('+ Add', addSheet, 'primary fab'));
  }

  function addSheet() {
    openSheet(el('h2', null, 'Add a recipe'), btn('Import from a web link', () => importSheet(''), 'primary'), btn('Write it myself', () => edit(blank())));
  }

  // ---- Import ----
  let pending = null; // the request whose answer we are still waiting for
  const imageWaiters = {};

  function importSheet(url, message) {
    const input = el('input', { type: 'url', placeholder: 'https://…', value: url });
    const start = () => {
      const address = Logic.firstUrl(input.value.trim()) || (/^[^\s/]+\.[^\s]+$/.test(input.value.trim()) ? 'https://' + input.value.trim() : '');
      if (!address) return toast('Paste a web link first');
      startImport(address);
    };
    openSheet(el('h2', null, 'Import from the web'), message ? el('p', null, message) : null, input,
      btn('Import', start, 'primary'), message ? btn('Write it myself', () => edit({ ...blank(), source: url })) : null);
  }

  function startImport(url) {
    openSheet(el('p', null, 'Importing…'), btn('Cancel', closeSheet));
    pending = { id: newId(), url };
    Native.fetchPage(url, pending.id);
  }

  window.onFetched = (id, html, error) => {
    if (!pending || pending.id !== id) return;
    const { url } = pending;
    if (html === null) return importSheet(url, error);
    const doc = new DOMParser().parseFromString(html, 'text/html'); // inert: scripts and images do not load
    const data = Logic.parseRecipe([...doc.querySelectorAll('script[type="application/ld+json"]')].map(s => s.textContent));
    const meta = (p) => doc.querySelector(`meta[property="${p}"]`)?.getAttribute('content') || '';
    const draft = { ...blank(), source: url, ...(data || { title: Logic.clean(meta('og:title') || doc.title) }) };
    const image = draft.image || meta('og:image');
    delete draft.image;
    const notice = data ? 'Check the imported recipe, then save.' : 'This page has no recipe data. Copy in the ingredients and steps.';
    const finish = (name) => { if (name) draft.photos = [name]; edit(draft, notice); };
    let absolute = '';
    try { if (image) absolute = new URL(image, url).href; } catch { /* bad image link: import without it */ }
    if (!absolute) return finish(null);
    imageWaiters[id] = (name) => {
      if (pending && pending.id === id) finish(name);
      else if (name) Native.deleteImage(name); // cancelled meanwhile
    };
    Native.downloadImage(absolute, id);
  };
  window.onImage = (id, name) => { const f = imageWaiters[id]; delete imageWaiters[id]; if (f) f(name); };

  window.onShared = () => {
    const text = Native.takeShared();
    if (!text) return;
    const url = Logic.firstUrl(text);
    if (!url) return toast('No web link in what you shared');
    if (screen.name === 'edit') confirmSheet('Discard the recipe you are editing and import this one?', 'Discard and import', () => { discardDraft(); go({ name: 'list' }); startImport(url); });
    else { if (screen.name === 'cook') go({ name: 'recipe', id: screen.id }); startImport(url); }
  };

  // ---- Recipe ----
  function scaleState(r) {
    const base = r.servings || 1;
    const target = r.target || base;
    return { base, target, factor: target / base };
  }
  function stepServings(r, direction) {
    const { base, target } = scaleState(r);
    let next;
    if (r.servings) next = Math.max(1, target + direction);
    else { // no serving count: scale by multiplier instead
      const steps = [0.25, 0.5, 0.75, 1, 1.5, 2, 2.5, 3, 4, 5, 6, 8];
      next = steps[Math.min(steps.length - 1, Math.max(0, steps.indexOf(target) + direction))];
    }
    r.target = next === base ? undefined : next;
    save();
    const y = scrollY;
    render();
    scrollTo(0, y);
  }

  const ingredientList = (r, checked) => el('ul', { className: 'ingredients' }, r.ingredients.map((line, i) =>
    el('li', { className: checked.has(i) ? 'done' : '', onclick: (e) => { checked.has(i) ? checked.delete(i) : checked.add(i); e.currentTarget.classList.toggle('done'); } },
      Logic.scaleIngredient(line, scaleState(r).factor))));

  function renderRecipe() {
    const r = find(screen.id);
    if (!r) return go({ name: 'list' });
    const { target, factor } = scaleState(r);
    const checked = screen.checked || (screen.checked = new Set());
    const gallery = r.photos.length ? el('div', { className: 'photos' }, r.photos.map(n => photo(n))) : null;
    const current = () => Math.round(gallery.scrollLeft / gallery.clientWidth) || 0;
    const times = [r.prepTime && `Prep ${r.prepTime}`, r.cookTime && `Cook ${r.cookTime}`, r.totalTime && `Total ${r.totalTime}`].filter(Boolean).join(' · ');
    $view.append(...[
      gallery,
      el('h1', null, r.title),
      times ? el('div', { className: 'dim' }, times) : null,
      r.photos.length > 1 ? el('div', { className: 'dim' }, `${r.photos.length} photos. Swipe the picture to see them.`) : null,
      el('div', { className: 'row', style: 'margin-top:12px' },
        btn('+ Photo', () => openSheet(
          btn('Take a picture', () => { closeSheet(); Native.addPhoto(r.id, 'camera'); }, 'primary'),
          btn('Choose from gallery', () => { closeSheet(); Native.addPhoto(r.id, 'gallery'); }))),
        r.photos.length ? btn('Photo options', () => photoSheet(r, current())) : null),
      el('div', { className: 'stepper' },
        btn('−', () => stepServings(r, -1)),
        el('strong', null, r.servings ? `${target} serving${target === 1 ? '' : 's'}` : `${target}× recipe`),
        btn('+', () => stepServings(r, 1))),
      factor !== 1 ? el('div', { className: 'note' }, 'Amounts are scaled, but amounts written inside the steps are not. Check cook time and pan size, and adjust salt, spices and leavening to taste.') : null,
      el('h2', null, 'Ingredients'),
      ingredientList(r, checked),
      el('h2', null, 'Steps'),
      el('ol', { className: 'steps' }, r.steps.map(s => el('li', null, s))),
      r.notes ? el('h2', null, 'Notes') : null,
      r.notes ? el('div', { className: 'note' }, r.notes) : null,
      /^https?:\/\//i.test(r.source) ? el('p', null, el('a', { href: r.source, style: 'color:var(--accent)' }, 'Original page')) : null,
      el('div', { className: 'row', style: 'margin-top:24px' },
        btn('Edit', () => edit(r)),
        btn('Delete', () => confirmSheet(`Delete "${r.title}"?`, 'Delete', () => {
          r.photos.forEach(n => Native.deleteImage(n));
          recipes = recipes.filter(x => x !== r);
          save();
          go({ name: 'list' });
        }), 'danger'),
        btn('← All recipes', () => go({ name: 'list' }))),
      r.steps.length ? btn('Start cooking', () => go({ name: 'cook', id: r.id, step: 0, checked }), 'primary fab') : null,
    ].filter(Boolean));
  }

  function photoSheet(r, i) {
    const name = r.photos[i];
    openSheet(
      el('p', null, `Photo ${i + 1} of ${r.photos.length}${i === 0 ? ' (cover)' : ''}`),
      i > 0 ? btn('Make this the cover', () => { r.photos.splice(i, 1); r.photos.unshift(name); save(); go(screen); }) : null,
      btn('Remove this photo', () => { r.photos.splice(i, 1); save(); Native.deleteImage(name); go(screen); }, 'danger'),
      btn('Cancel', closeSheet));
  }

  window.onPhotos = () => {
    let added = null;
    for (const batch of JSON.parse(Native.takePhotos())) {
      const r = find(batch.recipe);
      if (batch.failed) toast(`${batch.failed} photo(s) could not be added`);
      if (!r) { batch.names.forEach(n => Native.deleteImage(n)); continue; }
      r.photos.push(...batch.names);
      if (batch.names.length) added = r;
    }
    if (!added) return;
    save();
    if (screen.name === 'list') go({ name: 'recipe', id: added.id });
    else if (screen.name === 'recipe') render();
  };

  // ---- Editor ----
  function blank() {
    return { id: newId(), title: '', servings: 4, ingredients: [], steps: [], prepTime: '', cookTime: '', totalTime: '', notes: '', source: '', photos: [] };
  }
  function edit(recipe, notice) {
    go({ name: 'edit', draft: structuredClone(recipe), notice, dirty: false });
  }
  function discardDraft() {
    // Only an unsaved import owns a downloaded photo that nothing else refers to.
    if (!find(screen.draft.id)) screen.draft.photos.forEach(n => Native.deleteImage(n));
  }
  function leaveEditor() {
    const leave = () => { discardDraft(); go(find(screen.draft.id) ? { name: 'recipe', id: screen.draft.id } : { name: 'list' }); };
    if (screen.dirty || (screen.notice && !find(screen.draft.id))) confirmSheet('Discard your changes?', 'Discard', leave);
    else leave();
  }

  function renderEditor() {
    const d = screen.draft;
    const field = (label, value, set, rows, type) => [
      el('label', null, label),
      el(rows ? 'textarea' : 'input', { ...(rows ? { rows } : { type: type || 'text' }), value, oninput: (e) => { screen.dirty = true; set(e.target.value); } }),
    ];
    const saveDraft = () => {
      d.title = d.title.trim();
      if (!d.title) return toast('Give the recipe a title');
      d.ingredients = d.ingredients.map(s => s.trim()).filter(Boolean);
      d.steps = d.steps.map(s => s.trim()).filter(Boolean);
      d.servings = Math.max(0, Math.round(d.servings) || 0);
      delete d.target;
      const i = recipes.findIndex(r => r.id === d.id);
      if (i < 0) recipes.push(d);
      else recipes[i] = { ...d, photos: recipes[i].photos }; // photos may have arrived while editing
      save();
      go({ name: 'recipe', id: d.id });
    };
    $view.append(...[
      el('h1', null, find(d.id) ? 'Edit recipe' : 'New recipe'),
      screen.notice ? el('div', { className: 'note' }, screen.notice) : null,
      d.photos.length ? el('div', { className: 'row', style: 'margin-top:12px' }, photo(d.photos[0], 'thumb')) : null,
      ...field('Title', d.title, v => { d.title = v; }),
      ...field('Servings (0 if unknown)', d.servings, v => { d.servings = +v; }, 0, 'number'),
      ...field('Prep time', d.prepTime, v => { d.prepTime = v; }),
      ...field('Cook time', d.cookTime, v => { d.cookTime = v; }),
      ...field('Total time', d.totalTime, v => { d.totalTime = v; }),
      ...field('Ingredients, one per line', d.ingredients.join('\n'), v => { d.ingredients = lines(v); }, 10),
      ...field('Steps, one per line', d.steps.join('\n'), v => { d.steps = lines(v); }, 10),
      ...field('Notes', d.notes, v => { d.notes = v; }, 3),
      find(d.id) ? null : el('p', { className: 'dim' }, 'You can add your own photos after saving.'),
      el('div', { className: 'row', style: 'margin-top:20px' }, btn('Cancel', leaveEditor), el('span', { className: 'grow' }), btn('Save', saveDraft, 'primary')),
    ].filter(Boolean));
  }

  // ---- Cook mode ----
  function renderCook() {
    const r = find(screen.id);
    const i = screen.step;
    const move = (d) => { screen.step += d; render(); scrollTo(0, 0); };
    $view.append(
      el('div', { className: 'row' },
        el('span', { className: 'grow dim' }, `${r.title} · Step ${i + 1} of ${r.steps.length}`),
        btn('Ingredients', () => openSheet(el('h2', null, 'Ingredients'), ingredientList(r, screen.checked), btn('Close', closeSheet))),
        btn('✕', () => go({ name: 'recipe', id: r.id, checked: screen.checked }))),
      el('div', { className: 'cook-step' }, r.steps[i]),
      el('div', { className: 'row' }, Logic.findTimers(r.steps[i]).map(t => btn(`⏱ Start ${t.label}`, () => {
        toast(Native.startTimer(t.seconds, r.title) ? `Timer started in your clock app: ${t.label}` : 'Could not start a timer on this phone');
      }))),
      el('div', { className: 'cook-nav' },
        el('button', { type: 'button', disabled: i === 0, onclick: () => move(-1) }, 'Back'),
        i === r.steps.length - 1
          ? btn('Done', () => go({ name: 'recipe', id: r.id }), 'primary')
          : btn('Next', () => move(1), 'primary')));
  }

  render();
  window.onPhotos();
  window.onShared();
})();

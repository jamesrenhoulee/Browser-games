// Pure functions: ingredient scaling, duration parsing, schema.org Recipe import.
(function (root) {
  'use strict';

  const GLYPHS = { '½': 1/2, '⅓': 1/3, '⅔': 2/3, '¼': 1/4, '¾': 3/4, '⅕': 1/5, '⅖': 2/5, '⅗': 3/5, '⅘': 4/5,
                   '⅙': 1/6, '⅚': 5/6, '⅛': 1/8, '⅜': 3/8, '⅝': 5/8, '⅞': 7/8 };
  const G = Object.keys(GLYPHS).join('');
  // "1 1/2", "1/2", "1½", "½", "2.5", "2,5", "1,000"
  const NUM = `(?:\\d+[ \\u00a0-]+\\d+\\s*[/⁄]\\s*\\d+|\\d+\\s*[/⁄]\\s*\\d+|\\d*\\s*[${G}]|\\d{1,3}(?:,\\d{3})+(?!\\d)|\\d+(?:[.,]\\d+)?)`;
  const QTY = `(${NUM})(?:(\\s*(?:-|–|—|to|or)\\s*)(${NUM}))?`;

  function toNumber(s) {
    s = s.trim();
    let m = s.match(new RegExp(`^(\\d*)\\s*([${G}])$`));
    if (m) return (m[1] ? +m[1] : 0) + GLYPHS[m[2]];
    m = s.match(/^(?:(\d+)[\s-]+)?(\d+)\s*[/⁄]\s*(\d+)$/);
    if (m) return +m[3] ? (m[1] ? +m[1] : 0) + m[2] / m[3] : NaN;
    if (/^\d{1,3}(,\d{3})+$/.test(s)) return +s.replace(/,/g, '');
    return +s.replace(',', '.');
  }

  const UNITS = {
    tsp: ['tsp', 'tsps', 'teaspoon', 'teaspoons'],
    tbsp: ['tbsp', 'tbsps', 'tbs', 'tablespoon', 'tablespoons'],
    cup: ['cup', 'cups'],
    oz: ['oz', 'ounce', 'ounces'],
    lb: ['lb', 'lbs', 'pound', 'pounds'],
    g: ['g', 'gram', 'grams'],
    kg: ['kg', 'kilogram', 'kilograms'],
    ml: ['ml', 'milliliter', 'milliliters', 'millilitre', 'millilitres'],
    l: ['l', 'liter', 'liters', 'litre', 'litres'],
  };
  const UNIT_OF = {};
  for (const [u, names] of Object.entries(UNITS)) for (const n of names) UNIT_OF[n] = u;
  const METRIC = { g: 1, kg: 1, ml: 1, l: 1 };
  const UNIT_RE = Object.keys(UNIT_OF).sort((a, b) => b.length - a.length).join('|');

  const FRACTIONS = [[0, ''], [1/8, '⅛'], [1/4, '¼'], [1/3, '⅓'], [3/8, '⅜'], [1/2, '½'], [5/8, '⅝'], [2/3, '⅔'], [3/4, '¾'], [7/8, '⅞'], [1, '']];

  function fmtFraction(v) {
    if (v >= 20) return String(Math.round(v));
    const whole = Math.floor(v), rest = v - whole;
    let best = FRACTIONS[0];
    for (const f of FRACTIONS) if (Math.abs(rest - f[0]) < Math.abs(rest - best[0])) best = f;
    const w = whole + (best[0] === 1 ? 1 : 0);
    const out = (w ? String(w) : '') + best[1];
    return out || String(+v.toPrecision(2));
  }
  function fmtDecimal(v) {
    if (v >= 100) return String(Math.round(v));
    if (v >= 10) return String(+v.toFixed(1));
    return String(+v.toFixed(2));
  }
  const isClean = (v) => FRACTIONS.some(f => Math.abs((v % 1) - f[0]) < 0.01);

  // Move to a friendlier unit, but only when the result can be measured accurately.
  function convert(v, u) {
    if (u === 'tsp' && v >= 3 && isClean(v / 3)) return convert(v / 3, 'tbsp');
    if (u === 'tbsp' && v >= 4 && isClean(v / 16)) return [v / 16, 'cup'];
    if (u === 'tbsp' && v < 1) return [v * 3, 'tsp'];
    if (u === 'cup' && v < 0.245) return convert(v * 16, 'tbsp');
    if (u === 'g' && v >= 1000) return [v / 1000, 'kg'];
    if (u === 'kg' && v < 1) return [v * 1000, 'g'];
    if (u === 'ml' && v >= 1000) return [v / 1000, 'l'];
    if (u === 'l' && v < 1) return [v * 1000, 'ml'];
    return [v, u];
  }
  function unitLabel(u, v, original) {
    if (u === 'cup') return v > 1 ? 'cups' : 'cup';
    if (u === 'lb') return v > 1 && /s$/.test(original) ? 'lbs' : 'lb';
    return u;
  }

  // Scales a quantity (or range) with the unit that follows it.
  function scaleMeasure(a, sep, b, unitWord, factor) {
    const unit = unitWord ? UNIT_OF[unitWord.toLowerCase().replace(/\.$/, '')] : null;
    let x = toNumber(a) * factor, y = b ? toNumber(b) * factor : null;
    if (!isFinite(x) || (b && !isFinite(y))) return null;
    let out = unit;
    if (unit) {
      const [cv, cu] = convert(y ?? x, unit);
      if (cu !== unit) {
        const r = cv / (y ?? x);
        x *= r; if (y !== null) y *= r;
        out = cu;
      }
    }
    const fmt = METRIC[out] ? fmtDecimal : fmtFraction;
    const qty = fmt(x) + (y !== null ? sep + fmt(y) : '');
    if (!unit) return qty;
    return qty + ' ' + unitLabel(out, y ?? x, unitWord.toLowerCase());
  }

  const LEAD = new RegExp(`^(\\s*(?:about|approximately|approx\\.?|roughly|heaping|scant)?\\s*)${QTY}(\\s*)((?:${UNIT_RE})(?![a-z])\\.?)?`, 'i');
  const INNER = new RegExp(`${QTY}(\\s*)-?((?:${UNIT_RE})(?![a-z])\\.?)`, 'gi');
  const PLUS = new RegExp(`(\\s(?:plus|\\+|and)\\s+)${QTY}(\\s*)((?:${UNIT_RE})(?![a-z])\\.?)`, 'gi');

  function scaleIngredient(line, factor) {
    if (factor === 1) return line;
    const m = line.match(LEAD);
    if (!m) return line;
    const [all, pre, a, sep, b, space, unitWord] = m;
    const head = scaleMeasure(a, sep, b, unitWord, factor);
    if (head === null) return line;
    let rest = line.slice(all.length);
    if (unitWord) {
      // "1 cup (240 ml)" and "1 cup plus 2 tbsp" scale together; "1 (14 oz) can" does not.
      const again = (s, a2, sep2, b2, sp, u2) => scaleMeasure(a2, sep2 || '', b2, u2, factor) ?? s;
      rest = rest.replace(/\(([^)]*)\)/g, (p, inner) =>
        /\beach\b/i.test(inner) ? p : '(' + inner.replace(INNER, again) + ')');
      rest = rest.replace(/^(\s*\/\s*)([^(,]+)/, (s, slash, alt) => slash + alt.replace(INNER, again));
      rest = rest.replace(PLUS, (s, joint, a2, sep2, b2, sp, u2) => {
        const v = scaleMeasure(a2, sep2 || '', b2, u2, factor);
        return v === null ? s : joint + v;
      });
    }
    return pre + head + (unitWord ? '' : space) + rest;
  }

  // Durations mentioned in a step, for timer buttons. Ranges use the lower bound.
  function findTimers(step) {
    const re = new RegExp(`(${NUM})(?:\\s*(?:-|–|to|or)\\s*(?:${NUM}))?[\\s-]*(hours?|hrs?|minutes?|mins?|seconds?|secs?)(?![a-z])(?:\\s*(?:and\\s*)?(\\d+)\\s*(minutes?|mins?))?`, 'gi');
    const out = [];
    for (const m of step.matchAll(re)) {
      const unit = m[2][0].toLowerCase();
      let s = toNumber(m[1]) * (unit === 'h' ? 3600 : unit === 'm' ? 60 : 1);
      if (unit === 'h' && m[3]) s += +m[3] * 60;
      s = Math.round(s);
      if (s > 0 && s <= 86400) out.push({ label: m[0].trim(), seconds: s });
    }
    return out;
  }

  // ---- Import ----
  const ENTITIES = { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'", nbsp: ' ', deg: '°', frac12: '½', frac14: '¼', frac34: '¾', ndash: '–', mdash: '—', rsquo: '’', lsquo: '‘', rdquo: '”', ldquo: '“', hellip: '…' };
  function clean(v) {
    if (typeof v !== 'string' && typeof v !== 'number') return '';
    let s = String(v);
    for (let i = 0; i < 2; i++) { // some sites double-encode
      s = s.replace(/&(#x?[0-9a-f]+|[a-z0-9]+);/gi, (all, e) => {
        if (e[0] !== '#') return ENTITIES[e.toLowerCase()] ?? all;
        const code = e[1].toLowerCase() === 'x' ? parseInt(e.slice(2), 16) : +e.slice(1);
        return code <= 0x10ffff ? String.fromCodePoint(code) : all;
      });
    }
    return s.replace(/<br\s*\/?>|<\/(p|li)>/gi, ' ').replace(/<[^>]*>/g, '').replace(/\s+/g, ' ').trim();
  }
  const list = (v) => v == null ? [] : Array.isArray(v) ? v : [v];
  const isRecipe = (o) => list(o && o['@type']).some(t => /(^|\/)Recipe$/.test(String(t)));

  function findRecipeNode(data, depth = 0) {
    if (!data || typeof data !== 'object' || depth > 8) return null;
    if (isRecipe(data)) return data;
    for (const child of Object.values(data)) {
      const hit = findRecipeNode(child, depth + 1);
      if (hit) return hit;
    }
    return null;
  }

  function steps(v) {
    if (typeof v === 'string') return v.split(/\n|<\/(?:p|li)>|<br\s*\/?>/i).map(clean).filter(Boolean);
    return list(v).flatMap(s => {
      if (typeof s === 'string') return steps(s);
      if (!s || typeof s !== 'object') return [];
      if (s.itemListElement) {
        const inner = steps(s.itemListElement), name = clean(s.name);
        return name && inner.length ? [`${name}:`, ...inner] : inner;
      }
      return [clean(s.text || s.name)].filter(Boolean);
    });
  }

  function duration(v) {
    const m = String(list(v)[0] ?? '').match(/^P(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:\d+S)?)?$/i);
    if (!m) return '';
    const total = (+m[1] || 0) * 1440 + (+m[2] || 0) * 60 + (+m[3] || 0);
    const h = Math.floor(total / 60), min = total % 60;
    return [h && `${h} hr`, min && `${min} min`].filter(Boolean).join(' ');
  }

  function servings(v) {
    for (const item of list(v)) {
      const n = parseInt(String(item).match(/\d+/)?.[0], 10);
      if (n > 0 && n <= 1000) return n;
    }
    return 0;
  }

  function imageUrl(v) {
    for (const item of list(v)) {
      const u = typeof item === 'string' ? item : item && (item.url || item.contentUrl);
      if (typeof u === 'string' && u) return u;
    }
    return '';
  }

  // jsonTexts: contents of every <script type="application/ld+json"> on the page.
  function parseRecipe(jsonTexts) {
    for (const text of jsonTexts) {
      let data;
      // Raw newlines inside strings are a common site bug that breaks JSON.parse.
      try { data = JSON.parse(text.replace(/[\u0000-\u001f]+/g, ' ')); } catch { continue; }
      const r = findRecipeNode(data);
      if (!r) continue;
      return {
        title: clean(r.name),
        servings: servings(r.recipeYield),
        ingredients: list(r.recipeIngredient || r.ingredients).map(clean).filter(Boolean),
        steps: steps(r.recipeInstructions),
        prepTime: duration(r.prepTime),
        cookTime: duration(r.cookTime),
        totalTime: duration(r.totalTime),
        image: imageUrl(r.image),
      };
    }
    return null;
  }

  const firstUrl = (text) => (String(text).match(/https?:\/\/[^\s<>"']+/i)?.[0] || '').replace(/[.,)\]]+$/, '');

  root.Logic = { scaleIngredient, findTimers, parseRecipe, firstUrl, clean };
  if (typeof module !== 'undefined') module.exports = root.Logic;
})(typeof window !== 'undefined' ? window : globalThis);

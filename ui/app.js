import { startRays } from './rays.js';
import { call, onEvent, win, pickFolder, confirmDialog, isTauri, mockPolls } from './bridge.js';

const $ = (s) => document.querySelector(s);
const el = (tag, attrs = {}, ...kids) => {
  const n = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (v == null || v === false) continue;
    if (k === 'class') n.className = v;
    else if (k === 'html') n.innerHTML = v;
    else if (k.startsWith('on')) n.addEventListener(k.slice(2), v);
    else n.setAttribute(k, v === true ? '' : v);
  }
  for (const k of kids.flat()) if (k != null && k !== false) n.append(k.nodeType ? k : document.createTextNode(k));
  return n;
};

const ICON = {
  stop: '<rect x="4" y="4" width="8" height="8" rx="1.6"/>',
  folder: '<path d="M1.8 4.2c0-.7.5-1.2 1.2-1.2h3l1.4 1.5H13c.7 0 1.2.5 1.2 1.2v6.1c0 .7-.5 1.2-1.2 1.2H3c-.7 0-1.2-.5-1.2-1.2z"/>',
  trash: '<path d="M2.8 4.4h10.4M6.2 4.4V3h3.6v1.4M4.2 4.4l.6 9h6.4l.6-9"/>',
  x: '<path d="M4.5 4.5l7 7M11.5 4.5l-7 7"/>',
  redo: '<path d="M13 8a5 5 0 1 1-1.5-3.6M13 2.8v2.6h-2.6"/>',
  list: '<path d="M3 4.5h10M3 8h10M3 11.5h10"/>',
  play: '<path d="M5 3.5l7 4.5-7 4.5z"/>',
  usb: '<path d="M8 1.5v10M8 1.5l-1.6 2M8 1.5l1.6 2M8 9.5L4.5 7V5.2M8 8l3.5-2.2V4"/><circle cx="8" cy="13" r="1.5"/>',
  qr: '<rect x="2.5" y="2.5" width="4" height="4" rx=".6"/><rect x="9.5" y="2.5" width="4" height="4" rx=".6"/><rect x="2.5" y="9.5" width="4" height="4" rx=".6"/><path d="M9.5 9.5h1.5v1.5M13.5 9.5v4h-4"/>',
};
const icon = (name) => el('span', { html: `<svg class="ico" viewBox="0 0 16 16" aria-hidden="true">${ICON[name]}</svg>` }).firstChild;
const button = (label, onclick, { kind = '', ico } = {}) => el('button', { class: `chip ${kind}`, onclick }, ico ? icon(ico) : null, label);

// ---------------------------------------------------------------------------
// formatting
// ---------------------------------------------------------------------------

const fmtBytes = (n) => {
  if (!n) return '0 B';
  const u = ['B', 'KB', 'MB', 'GB', 'TB'];
  const i = Math.min(u.length - 1, Math.floor(Math.log(n) / Math.log(1024)));
  const v = n / 1024 ** i;
  return `${v >= 100 || i === 0 ? Math.round(v) : v.toFixed(1)} ${u[i]}`;
};
const fmtDur = (s) => (s < 60 ? `${Math.max(1, Math.round(s))} s` : s < 3600 ? `${Math.round(s / 60)} min` : `${(s / 3600).toFixed(1)} h`);
const plural = (n, w) => `${n} ${w}${n === 1 ? '' : 's'}`;
const pad2 = (n) => String(n).padStart(2, '0');
const esc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));

const ACTIVE = new Set(['RECEIVING', 'READY_TO_EXTRACT', 'EXTRACTING']);

function describe(b) {
  switch (b.status) {
    case 'RECEIVING': {
      const pct = b.total_bytes ? Math.floor((b.received_bytes / b.total_bytes) * 100) : 0;
      return { label: `Receiving · ${pct}%`, tone: '' };
    }
    case 'READY_TO_EXTRACT':
    case 'EXTRACTING': return { label: 'Extracting', tone: '' };
    case 'EXTRACTED': return { label: 'Extracted', tone: 'ok' };
    case 'COMPLETED': return { label: b.plain_files ? 'Saved' : 'All parts in', tone: 'ok' };
    case 'CORRUPT_PARTS': {
      const idx = b.corrupt_parts.map((n) => b.parts.find((p) => p.part_name === n)?.part_index).filter(Boolean);
      return { label: idx.length === 1 ? `Part ${pad2(idx[0])}` : `${plural(idx.length || 1, 'part')} broken`, tone: 'bad' };
    }
    case 'PASSWORD_REQUIRED': return { label: 'Needs password', tone: 'warn' };
    case 'WRONG_PASSWORD': return { label: 'Wrong password', tone: 'warn' };
    case 'MISSING_PARTS': return { label: 'Parts missing', tone: 'warn' };
    case 'EXTRACTOR_MISSING': return { label: 'Needs 7-Zip', tone: 'warn' };
    case 'STOPPED': return { label: 'Stopped', tone: 'warn' };
    default: return { label: 'Error', tone: 'bad' };
  }
}

// ---------------------------------------------------------------------------
// state
// ---------------------------------------------------------------------------

const S = {
  snap: null,
  view: 'receive',
  selected: null,
  checked: new Set(),
  showParts: false,
  usb: null,
  phoneSeenAt: 0,
  lastLog: {},
  hidden: false,
  phoneFilter: null,     // device id, when two or more phones have transfers here
  prevPart: new Map(),     // "batch::part" -> status, to animate only real transitions
  prevBatch: new Map(),    // batch id -> status
  rate: { id: null, bytes: 0, t: 0, bps: 0 },
};
const tiles = { batch: null, els: new Map() };
let rays = null;

async function refresh() {
  try {
    S.snap = await call('snapshot');
  } catch (e) {
    toast(`Couldn't read the receiver state: ${e}`);
    return;
  }
  const ids = S.snap.batches.map((b) => b.batch_id);
  if (S.phoneFilter && !deviceById(S.phoneFilter)) S.phoneFilter = null;
  // With a phone chosen, only its transfers can be the one on screen.
  const pool = S.snap.batches.filter(inFilter);
  if (S.selected && !pool.some((b) => b.batch_id === S.selected)) S.selected = null;
  if (!S.selected && pool.length) {
    const pick = [...pool].reverse().find((b) => b.status !== 'EXTRACTED' && b.status !== 'COMPLETED');
    S.selected = (pick ?? pool[pool.length - 1]).batch_id;
  }
  for (const key of [...S.checked]) if (!ids.includes(key.split('::')[0])) S.checked.delete(key);
  trackRate();
  render();
}

let refreshTimer = 0;
const scheduleRefresh = (ms = 150) => {
  clearTimeout(refreshTimer);
  refreshTimer = setTimeout(refresh, ms);
};
const selectedBatch = () => S.snap?.batches.find((b) => b.batch_id === S.selected) ?? null;

function trackRate() {
  const b = selectedBatch();
  const r = S.rate;
  const now = performance.now();
  if (!b || b.status !== 'RECEIVING') { r.id = null; r.bps = 0; return; }
  if (r.id !== b.batch_id) { Object.assign(r, { id: b.batch_id, bytes: b.received_bytes, t: now, bps: 0 }); return; }
  const dt = (now - r.t) / 1000;
  if (dt < 0.4) return;
  const inst = Math.max(0, (b.received_bytes - r.bytes) / dt);
  r.bps = r.bps ? r.bps * 0.7 + inst * 0.3 : inst;
  r.bytes = b.received_bytes;
  r.t = now;
}

// ---------------------------------------------------------------------------
// render
// ---------------------------------------------------------------------------

function render() {
  if (!S.snap) return;
  renderStatus();
  renderRail();
  renderScene();
  renderHead();
  renderDetail();
  renderPair();
  renderSettings();
  renderFooter();
  rememberStatuses();
}

// The phone that was here most recently (within five minutes), if it told us who it is.
const recentDevice = () => (S.snap?.devices ?? [])
  .filter((d) => Date.now() - d.last_seen < 5 * 60e3)
  .sort((a, b) => b.last_seen - a.last_seen)[0];

const HERE_MS = 5 * 60e3;
const deviceById = (id) => (S.snap?.devices ?? []).find((d) => d.id === id) ?? null;
const inFilter = (b) => !S.phoneFilter || b.device_id === S.phoneFilter;
const via = (transport) => (transport === 'USB' ? 'USB' : 'Wi-Fi');

/** Every phone worth choosing between: here right now, or with transfers in the list. */
function phoneChoices() {
  const now = Date.now();
  const list = [];
  for (const d of S.snap?.devices ?? []) {
    const count = S.snap.batches.filter((b) => b.device_id === d.id).length;
    const here = now - d.last_seen < HERE_MS;
    if (here || count) list.push({ id: d.id, name: d.name || 'Phone', how: via(d.transport), here, count, seen: d.last_seen });
  }
  list.sort((a, b) => b.seen - a.seen);
  // A phone that is plugged in but has not talked to Tessura yet is only known by its model.
  if (S.usb?.state === 'ready' && !list.some((p) => p.here && p.how === 'USB')) {
    list.push({ id: null, name: S.usb.model || 'Phone', how: 'USB', here: true, count: 0, plugged: true });
  }
  return list;
}

function phoneLabel() {
  const b = selectedBatch();
  if (b?.device_name) return b.device_name;
  const chosen = deviceById(S.phoneFilter);
  if (chosen) return chosen.name || 'Phone';
  if (S.usb?.state === 'ready') return S.usb.model || 'Phone';
  if (b && ACTIVE.has(b.status)) return b.transport === 'USB' ? 'Phone on USB' : 'Phone on Wi-Fi';
  const recent = recentDevice();
  if (recent) return recent.name || 'Phone';
  if (Date.now() - S.phoneSeenAt < 5 * 60e3) return 'Phone';
  return null;
}

function renderStatus() {
  const pill = $('#link-status');
  const text = pill.querySelector('.status-text');
  const active = S.snap.batches.find((b) => ACTIVE.has(b.status));
  let state = 'idle';
  let label = 'Waiting for phone';
  const choices = phoneChoices();
  const shown = selectedBatch();
  const chosen = deviceById(S.phoneFilter);
  const hereNow = (id) => choices.some((p) => p.id === id && p.here);
  if (active) {
    state = 'busy';
    label = active.status === 'RECEIVING' ? `Receiving ${active.group_name}` : `Extracting ${active.group_name}`;
  } else if (shown?.device_name) {
    // the phone that sent what is on screen, and how it sent it
    state = hereNow(shown.device_id) ? 'ready' : 'idle';
    label = `${shown.device_name} on ${via(shown.transport)}`;
  } else if (chosen) {
    state = hereNow(chosen.id) ? 'ready' : 'idle';
    label = `${chosen.name || 'Phone'} on ${via(chosen.transport)}`;
  } else if (choices.filter((p) => p.here).length > 1) {
    state = 'ready';
    label = `${choices.filter((p) => p.here).length} phones here`;
  } else if (S.usb?.state === 'ready') {
    state = 'ready';
    label = `${S.usb.model || 'Phone'} on USB`;
  } else if (recentDevice() || Date.now() - S.phoneSeenAt < 5 * 60e3) {
    state = 'ready';
    label = `${recentDevice()?.name || 'Phone'} connected`;
  } else if (S.usb?.state === 'unauthorized') {
    state = 'warn';
    label = 'Allow USB debugging';
  }
  pill.dataset.state = state;
  if (choices.length > 1) pill.dataset.menu = '1'; else delete pill.dataset.menu;
  pill.title = choices.length > 1 ? 'Choose a phone' : 'Connection';
  text.textContent = label;
  if (!$('#phone-menu').hidden) renderPhoneMenu();
  rays?.setIntensity(state === 'busy' ? 1.35 : 1);
}

/** Look at one phone's transfers (null = all of them). */
function choosePhone(id) {
  S.phoneFilter = id;
  const first = [...S.snap.batches].reverse().find((b) => !id || b.device_id === id);
  S.selected = first ? first.batch_id : null;
  $('#phone-menu').hidden = true;
  $('#link-status').setAttribute('aria-expanded', 'false');
  setView('receive');
  render();
}

function renderPhoneMenu() {
  const choices = phoneChoices();
  const row = (label, small, checked, onclick, disabled = false) => el('button', {
    role: 'menuitemradio', 'aria-checked': String(checked), disabled: disabled || null, onclick,
  }, label, el('small', {}, small));
  $('#phone-menu').replaceChildren(
    row('All phones', plural(S.snap.batches.length, 'transfer'), !S.phoneFilter, () => choosePhone(null)),
    ...choices.map((p) => row(
      p.name,
      p.plugged
        ? 'USB · plugged in, has not sent anything yet'
        : `${p.how} · ${p.here ? 'here now' : `seen ${seenAgo(p.seen)}`}${p.count ? ` · ${plural(p.count, 'transfer')}` : ''}`,
      S.phoneFilter === p.id && !p.plugged,
      () => choosePhone(p.id),
      p.plugged,
    )));
}

function renderRail() {
  const rail = $('#rail');
  const all = [...S.snap.batches].reverse();
  $('.recv').classList.toggle('is-empty', all.length === 0);
  rail.replaceChildren(el('div', { class: 'h' }, 'Transfers'));
  const phones = new Map(all.filter((b) => b.device_id).map((b) => [b.device_id, b.device_name || 'Phone']));
  const chosen = deviceById(S.phoneFilter);
  if (chosen && !phones.has(chosen.id)) phones.set(chosen.id, chosen.name || 'Phone');
  if (phones.size >= 2) {
    const pick = (id) => choosePhone(id);
    rail.append(el('div', { class: 'phone-filter', role: 'group', 'aria-label': 'Show transfers from' },
      el('button', { class: 'chip', 'aria-pressed': String(!S.phoneFilter), onclick: () => pick(null) }, 'All'),
      [...phones].map(([id, name]) => el('button', { class: 'chip', 'aria-pressed': String(S.phoneFilter === id), onclick: () => pick(id) }, name))));
  }
  const list = S.phoneFilter ? all.filter((b) => b.device_id === S.phoneFilter) : all;
  if (S.phoneFilter && !list.length) rail.append(el('div', { class: 'note', style: 'padding: 4px 12px' }, 'Nothing from this phone yet.'));
  for (const b of list) {
    const d = describe(b);
    const minis = b.parts.slice(0, 12).map((p) => {
      const cls = b.status === 'EXTRACTED' || p.status === 'VERIFIED' ? 'f' : p.status === 'CORRUPT' ? 'x' : p.received_bytes > 0 ? 'p' : '';
      return el('i', { class: cls });
    });
    rail.append(el('button', {
      class: 'rail-item',
      'aria-current': String(b.batch_id === S.selected),
      onclick: () => { S.selected = b.batch_id; S.checked.clear(); S.showParts = false; render(); },
    }, el('b', {}, b.group_name),
      phones.size >= 2 && !S.phoneFilter && b.device_name ? el('small', { class: 'from' }, b.device_name) : null,
      el('small', { 'data-tone': d.tone }, el('span', { class: 'mini' }, minis), d.label)));
  }
}

// --- mosaic --------------------------------------------------------------

function layoutFor(n) {
  const W = 270, H = 200;
  let best = { cols: 3, size: 84, gap: 9 };
  let bestSize = 0;
  for (let cols = 1; cols <= Math.min(Math.max(n, 1), 10); cols++) {
    const rows = Math.ceil(Math.max(n, 1) / cols);
    const gap = cols > 6 ? 5 : cols > 4 ? 7 : 9;
    const size = Math.floor(Math.min((W - gap * (cols - 1)) / cols, (H - gap * (rows - 1)) / rows, 84));
    if (size >= bestSize) { bestSize = size; best = { cols, size, gap }; } // ties: prefer a wider, single-row look
  }
  return best;
}

function makeTile(label) {
  const t = el('div', { class: 'tile empty' });
  t.innerHTML = `<div class="fill"></div><div class="sweep"></div>
    <svg class="crack" viewBox="0 0 84 84" preserveAspectRatio="none"><path d="M8 18 L30 34 L24 46 L46 52 L42 64 L76 74"/></svg>
    <svg class="check" viewBox="0 0 18 18"><path d="M3.5 9.5 L7.5 13 L14.5 5"/></svg>
    <span class="num">${label}</span><span class="pct"></span>`;
  return t;
}
function restart(node, cls) { node.classList.remove(cls); void node.offsetWidth; node.classList.add(cls); }

const MAX_TILES = 40;

function renderScene() {
  const b = selectedBatch();
  const mosaic = $('#mosaic');
  const phone = $('#phone');
  const label = phoneLabel();
  phone.classList.toggle('off', !label);
  $('#phone-cap').textContent = label ?? 'No phone yet';
  const receiving = b?.status === 'RECEIVING';
  $('#beam').classList.toggle('off', !receiving);
  syncMovers(receiving);

  if (!b) {
    if (tiles.batch !== '__idle') {
      tiles.batch = '__idle';
      tiles.els.clear();
      const L = layoutFor(6);
      setLayout(mosaic, L);
      mosaic.replaceChildren(...Array.from({ length: 6 }, () => makeTile('')));
    }
    $('#mosaic-cap').textContent = '';
    return;
  }

  const parts = b.parts;
  const shown = parts.length > MAX_TILES ? parts.slice(0, MAX_TILES - 1) : parts;
  if (tiles.batch !== b.batch_id || tiles.els.size !== shown.length) {
    tiles.batch = b.batch_id;
    tiles.els.clear();
    const L = layoutFor(shown.length + (parts.length > shown.length ? 1 : 0));
    setLayout(mosaic, L);
    const nodes = shown.map((p) => {
      const t = makeTile(pad2(p.part_index));
      if (L.size < 52) t.classList.add('small');
      tiles.els.set(p.part_name, t);
      return t;
    });
    if (parts.length > shown.length) nodes.push(el('div', { class: 'tile more' }, `+${parts.length - shown.length}`));
    mosaic.replaceChildren(...nodes);
  }

  const extracted = b.status === 'EXTRACTED';
  for (const p of shown) {
    const t = tiles.els.get(p.part_name);
    const pct = p.size_bytes ? Math.min(100, (p.received_bytes / p.size_bytes) * 100) : 0;
    const verified = p.status === 'VERIFIED' || extracted;
    const bad = p.status === 'CORRUPT';
    const fill = bad ? 0 : verified ? 100 : pct;
    t.querySelector('.fill').style.height = `${fill}%`;
    t.classList.toggle('lit', fill >= 45);
    t.classList.toggle('empty', fill === 0 && !bad);
    t.classList.toggle('verified', verified && !bad);
    t.classList.toggle('bad', bad);
    t.classList.toggle('live', p.status === 'RECEIVING');
    t.classList.toggle('stopped', p.status === 'STOPPED');
    t.querySelector('.pct').textContent = p.status === 'RECEIVING' ? `${Math.floor(pct)}%` : '';

    // animate only transitions we actually watched happen
    const prev = S.prevPart.get(`${b.batch_id}::${p.part_name}`);
    if (prev !== undefined && prev !== p.status) {
      if (p.status === 'VERIFIED') partLanded(t);
      if (p.status === 'CORRUPT') partBroke(t);
    }
  }

  const prevB = S.prevBatch.get(b.batch_id);
  const won = (s) => s === 'EXTRACTED' || (s === 'COMPLETED' && !b.auto_extract);
  // The phone launches its rocket when the PC has the last part; it lands here at that same moment.
  const allIn = (s) => ['READY_TO_EXTRACT', 'EXTRACTING', 'EXTRACTED', 'COMPLETED'].includes(s);
  if (prevB !== undefined && prevB !== b.status) {
    const els = shown.map((p) => tiles.els.get(p.part_name));
    const wonNow = won(b.status) && !won(prevB);
    if (prevB === 'RECEIVING' && allIn(b.status)) rocketLand(() => wonNow && winAll(els));
    else if (wonNow) winAll(els);
  }

  $('#mosaic-cap').textContent = '';
}

function setLayout(mosaic, L) {
  mosaic.style.setProperty('--cols', L.cols);
  mosaic.style.setProperty('--size', `${L.size}px`);
  mosaic.style.setProperty('--gap', `${L.gap}px`);
}

function rememberStatuses() {
  for (const b of S.snap.batches) {
    S.prevBatch.set(b.batch_id, b.status);
    for (const p of b.parts) S.prevPart.set(`${b.batch_id}::${p.part_name}`, p.status);
  }
}

// --- notification settings (the notifications themselves are sent from Rust) ---

// [key, label, hint]
const NOTIFY = [
  ['extracted', 'Transfer extracted', 'Everything arrived and unpacked'],
  ['failed', 'A part failed', 'Checksum error, the phone needs to resend'],
  ['password', 'Password needed', 'An archive is encrypted'],
  ['stopped', 'Transfer stopped', 'Connection dropped, or cancelled on the phone'],
  ['part', 'Each part received', 'One per verified part; can get chatty'],
  ['phone', 'Phone connected', 'When a phone links over USB or Wi-Fi'],
  ['away', "Only when you're not looking", 'Skip them while Tessura is in front'],
];

function renderNotifySettings() {
  const prefs = S.snap.notify ?? {};
  $('#notify-on').setAttribute('aria-checked', String(Boolean(prefs.on)));
  $('#notify-list').querySelectorAll('.tg').forEach((t) => {
    t.setAttribute('aria-checked', String(Boolean(prefs[t.dataset.k])));
    t.disabled = !prefs.on;
  });
}

function wireNotifySettings() {
  const flip = async (key) => {
    await call('set_pref', { key, value: !(S.snap?.notify ?? {})[key] });
    scheduleRefresh(0);
  };
  $('#notify-list').replaceChildren(...NOTIFY.map(([k, label, hint]) => el('div', { class: 'notify-opt' },
    el('span', {}, label, el('small', {}, hint)),
    el('button', { class: 'tg', role: 'switch', 'aria-label': label, 'data-k': k, onclick: () => flip(k) }))));
  $('#notify-on').addEventListener('click', () => flip('on'));
  $('#low-space').addEventListener('click', async () => {
    await call('set_low_space', { value: !S.snap?.low_space });
    scheduleRefresh(0);
  });
  $('#notify-test').addEventListener('click', () => call('test_toast'));
}

// --- movers: parts travelling along the light ----------------------------

let moverTimer = 0;
function syncMovers(on) {
  const want = on && !S.hidden && !matchMedia('(prefers-reduced-motion: reduce)').matches;
  if (want && !moverTimer) {
    spawnMover();
    moverTimer = setInterval(spawnMover, 800);
  } else if (!want && moverTimer) {
    clearInterval(moverTimer);
    moverTimer = 0;
  }
}
function spawnMover() {
  const m = el('span', { class: 'mover' });
  $('#scene').append(m);
  m.addEventListener('animationend', () => {
    m.remove();
    const live = $('#mosaic .tile.live');
    if (live) restart(live, 'absorb');
  });
}

// --- moments: landed, won, broke -----------------------------------------

function particles(x, y, n, kind) {
  if (matchMedia('(prefers-reduced-motion: reduce)').matches) return;
  const scene = $('#scene');
  for (let i = 0; i < n; i++) {
    const fall = kind === 'fall';
    const a = fall ? Math.PI / 2 + (Math.random() - 0.5) * 1.4 : Math.random() * Math.PI * 2;
    const dist = fall ? 50 + Math.random() * 50 : 70 + Math.random() * 110;
    const bit = el('span', { class: `bit ${kind}` });
    bit.style.left = `${x}px`;
    bit.style.top = `${y}px`;
    bit.style.setProperty('--dx', `${Math.cos(a) * dist * (fall ? 0.5 : 1)}px`);
    bit.style.setProperty('--dy', `${Math.sin(a) * dist + (fall ? 30 : 0)}px`);
    bit.style.setProperty('--r', `${Math.random() * 360 - 180}deg`);
    bit.style.setProperty('--s', `${fall ? 4 + Math.random() * 5 : 5 + Math.random() * 7}px`);
    bit.style.setProperty('--d', `${fall ? 0.8 : 0.8 + Math.random() * 0.5}s`);
    if (fall) bit.style.setProperty('--c', 'rgba(241,145,145,.9)');
    else if (Math.random() < 0.25) bit.style.setProperty('--c', '#7fd3a8');
    scene.append(bit);
    bit.addEventListener('animationend', () => bit.remove());
  }
}
function centerOf(node) {
  const r = node.getBoundingClientRect();
  const s = $('#scene').getBoundingClientRect();
  return [r.left - s.left + r.width / 2, r.top - s.top + r.height / 2];
}
function flash(kind) { restart($('#flash'), kind); }

function partLanded(t) {
  restart(t, 'won');
  const [x, y] = centerOf(t);
  particles(x, y, 7, 'burst');
}
function partBroke(t) {
  restart(t, 'breaking');
  flash('fail');
  const [x, y] = centerOf(t);
  setTimeout(() => particles(x, y + 10, 9, 'fall'), 120);
}
function rocketLand(done) {
  if (matchMedia('(prefers-reduced-motion: reduce)').matches) return done();
  const r = el('div', { class: 'rocket land', html: '<div class="nose"></div><div class="seg"></div><div class="seg"></div><div class="fins"></div><div class="flame"></div>' });
  $('#scene').append(r);
  let landed = false;
  const land = () => {
    if (landed) return;
    landed = true;
    r.remove();
    flash('win');
    const m = $('#mosaic').getBoundingClientRect();
    const s = $('#scene').getBoundingClientRect();
    particles(m.left - s.left + 20, m.top - s.top + m.height / 2, 22, 'burst');
    done();
  };
  r.addEventListener('animationend', (e) => e.target === r && land());
  setTimeout(land, 1100); // if animations are throttled (window in the background), still finish
}

function winAll(list) {
  list.forEach((t, i) => setTimeout(() => t && restart(t, 'won'), i * 110));
  setTimeout(() => {
    flash('win');
    const m = $('#mosaic').getBoundingClientRect();
    const s = $('#scene').getBoundingClientRect();
    particles(m.left - s.left + m.width / 2, m.top - s.top + m.height / 2, 34, 'burst');
    restart($('#head'), 'rise');
  }, list.length * 110 + 250);
}

// --- headline, stats, actions ---------------------------------------------

function greetingWord() {
  const h = new Date().getHours();
  return h < 5 ? 'Good evening' : h < 12 ? 'Good morning' : h < 18 ? 'Good afternoon' : 'Good evening';
}

function renderHead() {
  const b = selectedBatch();
  const g = $('#greeting');
  const h = $('#headline');
  const stats = [];
  const actions = [];
  let showPw = false;

  if (!b) {
    const name = S.snap.user_name ? `, ${S.snap.user_name.charAt(0).toUpperCase()}${S.snap.user_name.slice(1)}` : '';
    g.textContent = `${greetingWord()}${name}`;
    const from = deviceById(S.phoneFilter)?.name;
    h.innerHTML = from ? `I'm <strong>ready to receive</strong> from ${esc(from)}` : "I'm <strong>ready to receive</strong> from your phone";
    stats.push('Plug in with USB, or scan the pairing code once');
    actions.push(button('Pair phone', () => setView('pair'), { kind: 'solid', ico: 'qr' }));
    actions.push(button('Check USB', (e) => checkUsb(e.currentTarget, '#recv-note'), { ico: 'usb' }));
  } else {
    g.textContent = b.group_name;
    const others = b.parts.filter((p) => p.status === 'VERIFIED').length;
    const showParts = button(S.showParts ? 'Hide parts' : 'Show parts', () => { S.showParts = !S.showParts; renderDetail(); renderHead(); }, { kind: 'ghost', ico: 'list' });
    switch (b.status) {
      case 'RECEIVING': {
        h.innerHTML = `<strong>${fmtBytes(b.received_bytes)}</strong> of ${fmtBytes(b.total_bytes)} is here`;
        const bps = S.rate.id === b.batch_id ? S.rate.bps : 0;
        if (bps > 0) {
          stats.push(`<b>${(bps / 1048576).toFixed(1)} MB/s</b> over ${b.transport === 'USB' ? 'USB' : 'Wi-Fi'}`);
          stats.push(`<b>${fmtDur((b.total_bytes - b.received_bytes) / bps)}</b> left`);
        }
        if (b.auto_extract) stats.push('Extracts when the last part lands');
        actions.push(button('Stop', () => act('stop', { batchId: b.batch_id }, 'Stopped.'), { ico: 'stop' }), showParts);
        break;
      }
      case 'READY_TO_EXTRACT':
      case 'EXTRACTING':
        h.innerHTML = '<strong>Extracting</strong>, hang tight';
        stats.push(esc(S.lastLog[b.batch_id] || `${plural(b.parts.length, 'part')} verified`));
        actions.push(button('Stop', () => act('stop', { batchId: b.batch_id }, 'Stopped.'), { ico: 'stop' }), showParts);
        break;
      case 'EXTRACTED':
        h.innerHTML = '<strong>Extracted</strong> and ready to play';
        stats.push(`${fmtBytes(b.total_bytes)} in ${esc(b.extract_dir)}`);
        if (b.files_checked) stats.push(`${b.files_checked.toLocaleString('en')} file${b.files_checked === 1 ? '' : 's'} checked`);
        if (b.low_space) stats.push('Parts were freed while it unpacked');
        if (b.transfer_action === 'CUT') stats.push('The phone can delete its copies now');
        actions.push(button('Open folder', () => call('reveal', { path: b.extract_dir }), { kind: 'solid', ico: 'folder' }));
        // low space mode already removed the parts
        if (!b.low_space) actions.push(button('Delete the parts', () => removeParts(b.parts.map((p) => ({ batch_id: b.batch_id, part_name: p.part_name })), true), { ico: 'trash' }));
        actions.push(showParts);
        break;
      case 'COMPLETED':
        if (b.plain_files) {
          // a video, an app, a script: nothing to unpack, it was saved as it is
          h.innerHTML = '<strong>Saved</strong> on this PC';
          stats.push(`${fmtBytes(b.total_bytes)} in ${esc(b.extract_dir)}`);
          if (b.transfer_action === 'CUT') stats.push('The phone can delete its copy now');
          actions.push(button('Open folder', () => call('reveal', { path: b.extract_dir }), { kind: 'solid', ico: 'folder' }));
          break;
        }
        h.innerHTML = '<strong>All parts</strong> arrived and check out';
        stats.push(`${plural(b.parts.length, 'part')} · ${fmtBytes(b.total_bytes)}`);
        actions.push(button('Extract now', () => extract(b), { kind: 'solid', ico: 'play' }), showParts);
        break;
      case 'CORRUPT_PARTS': {
        const idx = b.corrupt_parts.map((n) => b.parts.find((p) => p.part_name === n)?.part_index).filter(Boolean);
        const one = idx.length === 1;
        if (b.error_detail?.includes('Low space mode')) {
          // unpacking failed after low space mode had freed parts: those must come again
          h.innerHTML = '<strong>Unpacking failed</strong> partway through';
          stats.push(`${plural(idx.length || 1, 'part')} had already been freed and ${idx.length === 1 ? 'has' : 'have'} to be sent again`);
        } else {
          h.innerHTML = one ? `<strong>Part ${pad2(idx[0])}</strong> failed its checksum` : `<strong>${plural(idx.length || 1, 'part')}</strong> failed their checksum`;
          stats.push(`The other ${plural(others, 'part')} ${others === 1 ? 'is' : 'are'} fine`);
        }
        if (b.transfer_action === 'CUT') stats.push('The phone keeps its copies until this is fixed');
        actions.push(button(one ? `Get part ${pad2(idx[0])} again` : 'Get them again', () => resend(b), { kind: 'solid', ico: 'redo' }), showParts);
        break;
      }
      case 'PASSWORD_REQUIRED':
      case 'WRONG_PASSWORD':
        h.innerHTML = b.status === 'WRONG_PASSWORD' ? "That password <strong>didn't work</strong>" : 'This archive needs <strong>its password</strong>';
        stats.push('Type it here, or send it again from the phone');
        showPw = true;
        actions.push(showParts);
        break;
      case 'MISSING_PARTS':
        h.innerHTML = 'Some parts are <strong>missing</strong>';
        stats.push(esc(b.error_detail || 'Send the missing parts from the phone, then extract.'));
        actions.push(button('Extract again', () => extract(b), { ico: 'play' }), showParts);
        break;
      case 'EXTRACTOR_MISSING':
        h.innerHTML = 'This needs <strong>7-Zip</strong> to extract';
        stats.push('Install 7-Zip from 7-zip.org, or put 7z.exe in the tools folder, then extract again');
        actions.push(button('Extract again', () => extract(b), { kind: 'solid', ico: 'play' }), button('Settings', () => setView('settings'), { kind: 'ghost' }));
        break;
      case 'STOPPED':
        h.innerHTML = '<strong>Stopped</strong>';
        stats.push(`${fmtBytes(b.received_bytes)} of ${fmtBytes(b.total_bytes)} received. The phone can resume.`);
        actions.push(button('Extract what arrived', () => extract(b), { ico: 'play' }), showParts);
        break;
      default:
        h.innerHTML = 'Something <strong>went wrong</strong>';
        stats.push(esc(b.error_detail || 'Extraction failed.'));
        actions.push(button('Try again', () => extract(b), { kind: 'solid', ico: 'redo' }), showParts);
    }
  }
  $('#stats').innerHTML = stats.map((s) => `<span>${s}</span>`).join('');
  $('#actions').replaceChildren(...actions);
  const pw = $('#pw-form');
  if (pw.hidden === showPw) {
    pw.hidden = !showPw;
    if (showPw) $('#password').focus();
  }
}

// --- parts table (Show parts) ---------------------------------------------

function renderDetail() {
  const box = $('#detail');
  const b = selectedBatch();
  if (!b || !S.showParts) { box.hidden = true; return; }
  box.hidden = false;
  box.replaceChildren();

  const allKeys = b.parts.map((p) => `${b.batch_id}::${p.part_name}`);
  const allChecked = allKeys.length > 0 && allKeys.every((k) => S.checked.has(k));
  const head = el('tr', {},
    el('th', {}, el('input', { type: 'checkbox', class: 'check', 'aria-label': 'Select all parts', checked: allChecked,
      onchange: (e) => { allKeys.forEach((k) => (e.target.checked ? S.checked.add(k) : S.checked.delete(k))); renderDetail(); } })),
    el('th', {}, 'Part'), el('th', { class: 'num' }, 'Size'), el('th', { class: 'num' }, 'Received'), el('th', {}, 'Status'));
  const rows = b.parts.map((p) => {
    const key = `${b.batch_id}::${p.part_name}`;
    const status = b.status === 'EXTRACTED' && p.status === 'VERIFIED' ? 'EXTRACTED' : p.status;
    const label = { VERIFIED: 'Verified', EXTRACTED: 'Extracted', CORRUPT: 'Broken', RECEIVING: 'Receiving', PENDING: 'Waiting', STOPPED: 'Stopped' }[status] ?? status;
    return el('tr', { class: S.checked.has(key) ? 'is-selected' : '' },
      el('td', {}, el('input', { type: 'checkbox', class: 'check', 'aria-label': `Select ${p.part_name}`, checked: S.checked.has(key),
        onchange: (e) => { e.target.checked ? S.checked.add(key) : S.checked.delete(key); renderDetail(); } })),
      el('td', {},
        el('span', { class: 'name' }, p.part_name),
        p.error_detail ? el('span', { class: 'err' }, p.error_detail)
          : p.actual_sha256 ? el('span', { class: 'hash', title: p.actual_sha256 }, `SHA-256 ${p.actual_sha256.slice(0, 16)}…`) : null),
      el('td', { class: 'num' }, fmtBytes(p.size_bytes)),
      el('td', { class: 'num' }, fmtBytes(p.received_bytes)),
      el('td', {}, el('span', { class: 'badge', 'data-s': status }, label)));
  });
  box.append(el('table', { class: 'parts' }, el('thead', {}, head), el('tbody', {}, rows)));

  const picked = [...S.checked].filter((k) => k.startsWith(`${b.batch_id}::`)).map((k) => ({ batch_id: b.batch_id, part_name: k.split('::')[1] }));
  box.append(el('div', { class: 'detail-foot' },
    el('div', { class: 'row-actions' },
      button('Show in folder', () => call('reveal', { path: b.staging_dir }), { kind: 'ghost', ico: 'folder' })),
    el('div', { class: 'row-actions' },
      el('button', { class: 'chip ghost', disabled: !picked.length, onclick: () => removeParts(picked, false) }, icon('x'), 'Remove from list'),
      el('button', { class: 'chip danger', disabled: !picked.length, onclick: () => removeParts(picked, true) }, icon('trash'), picked.length ? `Delete ${plural(picked.length, 'file')}` : 'Delete files'))));
}

// --- other tabs -------------------------------------------------------------

function renderPair() {
  const p = S.snap.pairing;
  $('#pair-address').textContent = `${p.host}:${p.port}`;
  $('#pair-name').textContent = p.pc_name;
  $('#pair-key').textContent = `${p.token.slice(0, 6)}…${p.token.slice(-4)}`;
  const m = S.snap.qr;
  const q = 2;
  const n = m.length + q * 2;
  let d = '';
  m.forEach((row, r) => row.forEach((on, c) => { if (on) d += `M${c + q} ${r + q}h1v1h-1z`; }));
  const svg = $('#qr');
  svg.setAttribute('viewBox', `0 0 ${n} ${n}`);
  svg.innerHTML = `<path d="${d}" fill="#05070d"/>`;

  const devices = [...(S.snap.devices ?? [])].sort((a, b) => b.last_seen - a.last_seen);
  $('#phones-block').hidden = devices.length === 0;
  $('#phones').replaceChildren(...devices.map((d) => el('li', {},
    el('div', {},
      el('b', {}, d.name || 'Phone'),
      el('small', {}, `${d.paired ? 'Has its own key' : d.transport === 'USB' ? 'Seen over USB' : 'Using the shared code'} · ${seenAgo(d.last_seen)}`)),
    el('button', { class: 'chip ghost', onclick: () => forgetPhone(d) }, 'Remove'))));
}

const seenAgo = (ms) => {
  const sec = (Date.now() - ms) / 1000;
  return sec < 90 ? 'here now' : sec < 3600 ? `${Math.round(sec / 60)} min ago` : sec < 86400 ? `${Math.round(sec / 3600)} h ago` : new Date(ms).toLocaleDateString(undefined, { day: 'numeric', month: 'short' });
};

async function forgetPhone(d) {
  const ok = await confirmDialog(
    d.paired ? `${d.name || 'This phone'} will have to scan the code again before it can send. Other phones are not affected.`
      : `${d.name || 'This phone'} is taken off the list. It can still connect over USB.`,
    `Remove ${d.name || 'this phone'}?`, 'Remove', { danger: d.paired });
  if (!ok) return;
  await call('forget_device', { deviceId: d.id });
  scheduleRefresh(0);
}

function renderUpdate() {
  const up = S.snap.update;
  $('#update-on').setAttribute('aria-checked', String(Boolean(S.snap.update_check)));
  const get = $('#update-get');
  get.hidden = !up;
  get.disabled = Boolean(S.updating);
  // With an installer on the release, one click installs it; without, the click opens the page.
  // If installing failed, the next click opens the page so the update is never out of reach.
  get.textContent = up?.installer && !S.updateFailed ? 'Install' : 'Get it';
  $('#update-note').textContent = S.updating
    ? `Getting Tessura ${up?.version || ''}. It will close and open again by itself.`
    : up
      ? `${S.updateFailed ? S.updateFailed + ' ' : ''}Tessura ${up.version} is out. You have ${S.snap.version}.`
      : S.updateNote || (S.snap.update_check
        ? 'Looks on GitHub for a newer Tessura when it starts, and tells you. It installs only when you say so.'
        : 'Off: Tessura does not look for newer versions, and shows no update notice.');
  $('#about-note').textContent = `Tessura ${S.snap.version}. Made by ${S.snap.made_by || 'Vuks1n'}.`;
  $('#about-repo').textContent = (S.snap.repo_url || '').replace('https://', '') || 'Project page';
  const foot = $('#footer-update');
  foot.hidden = !up;
  foot.disabled = Boolean(S.updating);
  if (up) foot.textContent = S.updating ? `Getting ${up.version}…` : `Update to ${up.version}`;
}

function renderSettings() {
  renderUpdate();
  $('#low-space').setAttribute('aria-checked', String(Boolean(S.snap.low_space)));
  $('#low-space-note').textContent = `${fmtBytes(S.snap.free_space_bytes ?? 0)} free right now. `
    + (S.snap.low_space ? 'On for every game.' : 'Off, but it turns itself on for any game that would not fit otherwise.');
  $('#set-extract').textContent = S.snap.extract_dir;
  $('#set-staging').textContent = S.snap.staging_dir;
  const t = S.snap.tools;
  const row = (name, path, missing) => el('li', {},
    el('span', { class: 'badge', 'data-s': path ? 'VERIFIED' : 'STOPPED' }, name),
    el('span', { class: path ? 'mono' : 'note' }, path ?? missing));
  $('#set-tools').replaceChildren(
    row('7-Zip', t.seven_zip, 'Not found. Needed for .rar and .7z; plain .zip works without it.'),
    row('UnRAR', t.unrar, 'Optional. Needed for low space mode on .rar, and names a broken .rar part most precisely.'),
    row('ADB', t.adb, 'Not found. Needed for the USB cable connection.'));
  $('#set-tools-dir').textContent = t.dir ? `Drop helpers into ${t.dir}` : '';
  renderNotifySettings();
}

function renderFooter() {
  const p = S.snap.pairing;
  $('#footer-listen').textContent = `Listening on ${p.host}:${p.port}`;
  $('#footer-version').textContent = `Tessura ${S.snap.version}`;
}

// ---------------------------------------------------------------------------
// actions
// ---------------------------------------------------------------------------

let toastTimer = 0;
function toast(msg) {
  const t = $('#toast');
  t.textContent = msg;
  t.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => (t.hidden = true), 3600);
}
function note(sel, msg, tone = '') {
  const n = $(sel);
  n.textContent = msg;
  n.dataset.tone = tone;
}
async function busy(btn, fn) {
  btn.disabled = true;
  btn.classList.add('is-busy');
  try { return await fn(); } finally { btn.disabled = false; btn.classList.remove('is-busy'); }
}
async function act(cmd, args, msg) {
  try {
    await call(cmd, args);
    if (msg) toast(msg);
  } catch (e) {
    toast(String(e));
  }
  scheduleRefresh(0);
}
async function extract(b, password = null) {
  try {
    await call('extract', { batchId: b.batch_id, password });
    note('#recv-note', '');
  } catch (err) {
    note('#recv-note', String(err), 'bad');
  }
  scheduleRefresh(0);
}
async function resend(b) {
  const done = await call('resend_corrupt', { batchId: b.batch_id });
  toast(done.length ? `Deleted ${done.join(', ')}. The phone sends ${done.length === 1 ? 'it' : 'them'} again.` : 'Nothing to delete.');
  scheduleRefresh(0);
}
async function removeParts(parts, deleteFiles) {
  if (deleteFiles) {
    const ok = await confirmDialog(
      `Delete ${plural(parts.length, 'part file')} from this PC? Extracted files stay. This can't be undone.`,
      'Delete part files', 'Delete', { danger: true });
    if (!ok) return;
  }
  const n = await call('remove_parts', { parts, deleteFiles });
  parts.forEach((p) => S.checked.delete(`${p.batch_id}::${p.part_name}`));
  toast(deleteFiles ? `Deleted ${plural(n, 'file')}.` : `Removed ${plural(n, 'part')} from the list. Files stay on disk.`);
  scheduleRefresh(0);
}
async function checkUsb(btn, target) {
  await busy(btn, async () => {
    S.usb = await call('check_usb');
    const tone = S.usb.state === 'ready' ? 'ok' : S.usb.state === 'no_adb' || S.usb.state === 'no_device' ? '' : 'warn';
    note(target, S.usb.message, tone);
    if (target !== '#usb-message') note('#usb-message', S.usb.message, tone);
    renderStatus();
    renderScene();
  });
}
async function speedTest(btn, target) {
  await busy(btn, async () => {
    const useUsb = S.usb?.state === 'ready';
    note(target, useUsb ? 'Timing the USB cable…' : 'Checking speed…');
    if (useUsb) {
      const r = await call('usb_speed_test');
      if (!r.success) return note(target, r.error, 'bad');
      const eta = Math.round((10 * 1024) / Math.max(r.megabytes_per_sec, 0.1));
      note(target, `USB: ${r.megabytes_per_sec.toFixed(1)} MB/s (${Math.round(r.megabits_per_sec)} Mbps). A 10 GB archive takes about ${fmtDur(eta)}.`, 'ok');
    } else {
      const r = await call('lan_speed_check');
      if (r.source === 'phone') {
        const eta = Math.round((10 * 1024) / Math.max(r.megabytes_per_sec, 0.1));
        note(target, `Wi-Fi: ${r.megabytes_per_sec.toFixed(1)} MB/s, measured by your phone. A 10 GB archive takes about ${fmtDur(eta)}.`, 'ok');
      } else {
        note(target, `This PC can take in ${Math.round(r.megabytes_per_sec)} MB/s, so it won't slow things down. For the real Wi-Fi speed, tap Check speed on your phone.`);
      }
    }
  });
}
async function chooseExtractFolder() {
  const path = await pickFolder(S.snap?.extract_dir);
  if (!path) return;
  await call('set_extract_dir', { path });
  toast(`Archives now extract to ${path}`);
  scheduleRefresh(0);
}
function setView(view) {
  S.view = view;
  document.querySelectorAll('.tab').forEach((t) => t.setAttribute('aria-selected', String(t.dataset.view === view)));
  document.querySelectorAll('.view').forEach((v) => {
    const on = v.id === `view-${view}`;
    v.hidden = !on;
    v.classList.toggle('is-active', on);
  });
}

// ---------------------------------------------------------------------------
// wiring
// ---------------------------------------------------------------------------

function wire() {
  document.querySelectorAll('.tab').forEach((t) => t.addEventListener('click', () => setView(t.dataset.view)));
  $('.tabs').addEventListener('keydown', (e) => {
    if (!['ArrowLeft', 'ArrowRight'].includes(e.key)) return;
    const tabs = [...document.querySelectorAll('.tab')];
    const i = tabs.findIndex((t) => t.dataset.view === S.view);
    const next = tabs[(i + (e.key === 'ArrowRight' ? 1 : tabs.length - 1)) % tabs.length];
    setView(next.dataset.view);
    next.focus();
  });
  // One phone: the pill is a shortcut to pairing. Two or more: it opens the list to choose from.
  $('#link-status').addEventListener('click', (e) => {
    const menu = $('#phone-menu');
    if (phoneChoices().length < 2) return setView('pair');
    e.stopPropagation();
    menu.hidden = !menu.hidden;
    $('#link-status').setAttribute('aria-expanded', String(!menu.hidden));
    if (!menu.hidden) renderPhoneMenu();
  });
  document.addEventListener('click', (e) => {
    if (!e.target.closest('#phone-menu')) $('#phone-menu').hidden = true;
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') $('#phone-menu').hidden = true;
  });

  $('#update-on').addEventListener('click', async () => {
    await call('set_update_check', { value: !S.snap?.update_check });
    scheduleRefresh(0);
  });
  $('#update-check').addEventListener('click', async () => {
    S.updateNote = 'Looking…';
    renderSettings();
    try {
      const found = await call('check_update_now');
      S.updateNote = found ? '' : `Tessura ${S.snap.version} is the newest.`;
    } catch (err) {
      S.updateNote = String(err);
    }
    scheduleRefresh(0);
  });
  const getUpdate = async () => {
    const up = S.snap?.update;
    if (!up || S.updating) return;
    if (!up.installer || S.updateFailed) return call('open_url', { url: up.url });
    S.updating = true;
    S.updateFailed = '';
    renderUpdate();
    try {
      await call('install_update'); // on success the app closes; the installer opens it again
    } catch (err) {
      S.updating = false;
      S.updateFailed = String(err);
      renderUpdate();
    }
  };
  $('#update-get').addEventListener('click', getUpdate);
  $('#footer-update').addEventListener('click', getUpdate);
  $('#about-repo').addEventListener('click', () => call('open_url', { url: S.snap.repo_url }));

  document.querySelector('[data-win="min"]').addEventListener('click', win.minimize);
  document.querySelector('[data-win="max"]').addEventListener('click', win.toggleMaximize);
  document.querySelector('[data-win="close"]').addEventListener('click', win.close);

  $('#pw-form').addEventListener('submit', (e) => {
    e.preventDefault();
    const b = selectedBatch();
    const pw = $('#password').value.trim();
    if (!b || !pw) return note('#recv-note', 'Type the archive password first.', 'bad');
    $('#password').value = '';
    extract(b, pw);
  });

  $('#pair-speed').addEventListener('click', (e) => speedTest(e.currentTarget, '#pair-note'));
  $('#pair-rotate').addEventListener('click', async () => {
    const ok = await confirmDialog('Phones that have their own key keep working. Anything still using the old code has to scan the new one.', 'Make a new pairing code?', 'Make new code');
    if (!ok) return;
    await call('new_pair_key');
    note('#pair-note', 'New key made. Scan the code again on your phone.', 'ok');
    scheduleRefresh(0);
  });
  $('#usb-check').addEventListener('click', (e) => checkUsb(e.currentTarget, '#usb-message'));
  $('#usb-speed').addEventListener('click', (e) => speedTest(e.currentTarget, '#usb-speed-note'));

  $('#set-extract-change').addEventListener('click', chooseExtractFolder);
  $('#set-extract-open').addEventListener('click', () => call('reveal', { path: S.snap.extract_dir }));
  $('#set-staging-open').addEventListener('click', () => call('reveal', { path: S.snap.staging_dir }));
  $('#footer-extract').addEventListener('click', () => call('reveal', { path: S.snap.extract_dir }));
  $('#footer-staging').addEventListener('click', () => call('reveal', { path: S.snap.staging_dir }));
  $('#quit-app').addEventListener('click', () => call('quit_app'));
  wireNotifySettings();

  $('#clear-list').addEventListener('click', async () => {
    const n = await call('clear_all', { deleteFiles: false });
    toast(`Cleared ${plural(n, 'part')} from the list. Files stay on disk.`);
    scheduleRefresh(0);
  });
  $('#clear-delete').addEventListener('click', async () => {
    const ok = await confirmDialog("Every received part file is deleted from this PC. Extracted files are kept. This can't be undone.", 'Delete all received parts?', 'Delete', { danger: true });
    if (!ok) return;
    const n = await call('clear_all', { deleteFiles: true });
    toast(`Deleted ${plural(n, 'part file')}.`);
    scheduleRefresh(0);
  });

  onEvent(({ type, payload }) => {
    switch (type) {
      case 'client_connected': S.phoneSeenAt = Date.now(); scheduleRefresh(); break;
      case 'update_available': scheduleRefresh(0); break;
      case 'batch_cancelled': toast(`${payload.group_name} was cancelled on the phone.`); scheduleRefresh(0); break;
      case 'space_short': toast(`Not enough space for ${payload.group_name}: it needs ${fmtBytes(payload.needed_bytes)}, ${fmtBytes(payload.free_space_bytes)} free.`); break;
      case 'toast_ping':
      case 'tray_shown':
      case 'tray_hidden':
        break;
      case 'batch_created': S.selected = payload.batch_id; S.phoneSeenAt = Date.now(); S.showParts = false; scheduleRefresh(0); break;
      case 'extraction_log':
        if (payload.line?.trim()) S.lastLog[payload.batch_id] = payload.line.trim().slice(0, 120);
        scheduleRefresh(400);
        break;
      case 'extraction_finished': delete S.lastLog[payload.batch_id]; scheduleRefresh(0); break;
      case 'part_progress': S.phoneSeenAt = Date.now(); scheduleRefresh(250); break;
      default: scheduleRefresh();
    }
  });
}

// boot
rays = startRays($('.rays'));
wire();
refresh();
// Preview only: ?view=settings (or pair) opens on that tab, so a screen can be linked or captured.
if (!isTauri) { const v = new URLSearchParams(location.search).get("view"); if (v) setView(v); }
if (mockPolls) setInterval(refresh, 400);
if (isTauri) {
  call('check_usb').then((u) => { S.usb = u; renderStatus(); renderScene(); note('#usb-message', u.message, u.state === 'ready' ? 'ok' : ''); }).catch(() => {});
  // While something is moving, poll lightly too, so speed and time-left stay current.
  setInterval(() => { if (!S.hidden && S.snap?.batches.some((b) => ACTIVE.has(b.status))) scheduleRefresh(0); }, 1000);
}

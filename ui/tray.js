// Tray status card: the transfer that matters right now, its part tiles, speed and time left.
import { call, onEvent, isTauri, mockPolls } from './bridge.js';

const $ = (s) => document.querySelector(s);
const ACTIVE = new Set(['RECEIVING', 'READY_TO_EXTRACT', 'EXTRACTING']);
const fmtBytes = (n) => {
  if (!n) return '0 B';
  const u = ['B', 'KB', 'MB', 'GB', 'TB'];
  const i = Math.min(u.length - 1, Math.floor(Math.log(n) / Math.log(1024)));
  const v = n / 1024 ** i;
  return `${v >= 100 || i === 0 ? Math.round(v) : v.toFixed(1)} ${u[i]}`;
};
const fmtDur = (s) => (s < 60 ? `${Math.max(1, Math.round(s))} s` : s < 3600 ? `${Math.round(s / 60)} min` : `${(s / 3600).toFixed(1)} h`);
const ago = (ms) => {
  const s = (Date.now() - ms) / 1000;
  return s < 60 ? 'just now' : s < 3600 ? `${Math.round(s / 60)} min ago` : `${Math.round(s / 3600)} h ago`;
};
const pad2 = (n) => String(n).padStart(2, '0');
const esc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));

// The card's window is created on the first tray click, so the page always loads while showing
// (its first `tray_shown` event fires before this script can hear it).
let visible = true;
const rate = { id: null, bytes: 0, t: 0, bps: 0 };

function pick(batches) {
  return [...batches].reverse().find((b) => ACTIVE.has(b.status)) ?? batches[batches.length - 1] ?? null;
}

function track(b) {
  const now = performance.now();
  if (!b || b.status !== 'RECEIVING') { rate.id = null; rate.bps = 0; return; }
  if (rate.id !== b.batch_id) { Object.assign(rate, { id: b.batch_id, bytes: b.received_bytes, t: now, bps: 0 }); return; }
  const dt = (now - rate.t) / 1000;
  if (dt < 0.4) return;
  const inst = Math.max(0, (b.received_bytes - rate.bytes) / dt);
  rate.bps = rate.bps ? rate.bps * 0.7 + inst * 0.3 : inst;
  rate.bytes = b.received_bytes;
  rate.t = now;
}

function tiles(b) {
  const box = $('#tiles');
  box.replaceChildren();
  if (!b) {
    for (let k = 0; k < 6; k++) box.append(Object.assign(document.createElement('i'), { className: 'empty' }));
    return;
  }
  const max = 7;
  const shown = b.parts.length > max ? b.parts.slice(0, max - 1) : b.parts;
  for (const p of shown) {
    const i = document.createElement('i');
    const pct = p.size_bytes ? Math.min(100, (p.received_bytes / p.size_bytes) * 100) : 0;
    const fill = p.status === 'CORRUPT' ? 0 : p.status === 'VERIFIED' || b.status === 'EXTRACTED' ? 100 : pct;
    if (p.status === 'CORRUPT') i.className = 'x';
    else if (p.status === 'RECEIVING') i.className = 'live';
    else if (fill === 0) i.className = 'empty';
    const f = document.createElement('span');
    f.className = 'f';
    f.style.height = `${fill}%`;
    i.append(f);
    box.append(i);
  }
  if (b.parts.length > shown.length) {
    const more = document.createElement('i');
    more.className = 'more';
    more.textContent = `+${b.parts.length - shown.length}`;
    box.append(more);
  }
}

async function refresh() {
  let snap;
  try { snap = await call('snapshot'); } catch { return; }
  const b = pick(snap.batches);
  track(b);
  const dot = $('#dot');
  const meta = [];
  let state = 'Waiting for phone';
  let tone = '';

  if (!b) {
    $('#g').textContent = 'Nothing arriving';
    $('#h').innerHTML = '<strong>Ready</strong> to receive';
    meta.push(`Listening on ${esc(snap.pairing.host)}:${snap.pairing.port}`);
  } else {
    $('#g').textContent = b.group_name;
    switch (b.status) {
      case 'RECEIVING':
        state = b.device_name ? `From ${b.device_name}` : b.transport === 'USB' ? 'Receiving over USB' : 'Receiving over Wi-Fi';
        tone = 'busy';
        $('#h').innerHTML = `<strong>${fmtBytes(b.received_bytes)}</strong> of ${fmtBytes(b.total_bytes)} is here`;
        if (rate.bps > 0) {
          meta.push(`<b>${(rate.bps / 1048576).toFixed(1)} MB/s</b>`);
          meta.push(`<b>${fmtDur((b.total_bytes - b.received_bytes) / rate.bps)}</b> left`);
        }
        if (b.auto_extract) meta.push('then extracts');
        break;
      case 'READY_TO_EXTRACT':
      case 'EXTRACTING':
        state = 'Extracting'; tone = 'busy';
        $('#h').innerHTML = '<strong>Extracting</strong>, hang tight';
        meta.push(`${b.parts.length} parts verified`);
        break;
      case 'EXTRACTED':
        state = 'Done'; tone = 'ok';
        $('#h').innerHTML = '<strong>Extracted</strong> and ready to play';
        meta.push(`${fmtBytes(b.total_bytes)} · ${ago(b.created_at)}`);
        break;
      case 'COMPLETED':
        state = 'All in'; tone = 'ok';
        $('#h').innerHTML = '<strong>All parts</strong> arrived';
        meta.push('Open Tessura to extract');
        break;
      case 'CORRUPT_PARTS': {
        const idx = b.corrupt_parts.map((n) => b.parts.find((p) => p.part_name === n)?.part_index).filter(Boolean);
        state = 'Needs a part again'; tone = 'bad';
        $('#h').innerHTML = idx.length === 1 ? `<strong>Part ${pad2(idx[0])}</strong> failed its checksum` : `<strong>${idx.length} parts</strong> failed their checksum`;
        meta.push('Open Tessura to get it again');
        break;
      }
      case 'PASSWORD_REQUIRED':
      case 'WRONG_PASSWORD':
        state = 'Needs password'; tone = 'warn';
        $('#h').innerHTML = 'This archive needs <strong>its password</strong>';
        meta.push('Open Tessura to type it');
        break;
      case 'STOPPED':
        state = 'Stopped'; tone = 'warn';
        $('#h').innerHTML = '<strong>Stopped</strong>';
        meta.push(`${fmtBytes(b.received_bytes)} of ${fmtBytes(b.total_bytes)} received`);
        break;
      default:
        state = 'Problem'; tone = 'bad';
        $('#h').innerHTML = 'Something <strong>went wrong</strong>';
        meta.push('Open Tessura for details');
    }
  }
  $('#state').textContent = state;
  dot.dataset.tone = tone;
  tiles(b);
  $('#meta').innerHTML = meta.map((m) => `<span>${m}</span>`).join('');
}

$('#open').addEventListener('click', () => call('open_main_from_tray'));
$('#quit').addEventListener('click', () => call('quit_app'));
document.addEventListener('keydown', (e) => { if (e.key === 'Escape') call('close_tray_popup'); });

// Behave like a menu: clicking anywhere else closes the card. The grace period ignores the
// focus shuffle Windows does while the card is opening.
let shownAt = performance.now();
window.addEventListener('blur', () => {
  if (!isTauri || !visible || performance.now() - shownAt < 500) return;
  // focus can blink away and straight back while Windows closes the tray flyout
  setTimeout(() => { if (visible && !document.hasFocus()) call('close_tray_popup'); }, 150);
});

onEvent(({ type }) => {
  if (type === 'tray_shown') { visible = true; shownAt = performance.now(); refresh(); restart(); return; }
  if (type === 'tray_hidden') { visible = false; return; }
  if (visible) refresh();
});

// Poll only while the card is on screen (for speed / time left).
function restart() { $('#card').style.animation = 'none'; void $('#card').offsetWidth; $('#card').style.animation = ''; }
setInterval(() => { if (visible) refresh(); }, mockPolls ? 400 : 1000);
refresh();

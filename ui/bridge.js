// Talks to the Rust side through Tauri. Opened in a plain browser (design preview),
// it serves mock data instead: add ?state=empty|receiving|corrupt|done to the URL.

const T = window.__TAURI__;
export const isTauri = Boolean(T?.core?.invoke);

// An app, not a browser: no WebView menu (Inspect, Print, Save image…) except in text fields,
// no reload / print / find / devtools keys, no dragging images out.
document.addEventListener('contextmenu', (e) => { if (!e.target.closest('input, textarea')) e.preventDefault(); });
document.addEventListener('dragstart', (e) => e.preventDefault());
document.addEventListener('keydown', (e) => {
  const k = e.key.toLowerCase();
  const ctrl = e.ctrlKey || e.metaKey;
  if (['f5', 'f7', 'f12'].includes(k) || (ctrl && 'rpfgsuj'.includes(k) && k.length === 1) || (ctrl && e.shiftKey && 'ic'.includes(k) && k.length === 1)) e.preventDefault();
});

export async function call(cmd, args = {}) {
  if (isTauri) return T.core.invoke(cmd, args);
  return mock(cmd, args);
}

export function onEvent(handler) {
  if (isTauri) T.event.listen('tessura', (e) => handler(e.payload));
}

export const win = {
  minimize: () => isTauri && T.window.getCurrentWindow().minimize(),
  toggleMaximize: () => isTauri && T.window.getCurrentWindow().toggleMaximize(),
  close: () => (isTauri ? T.window.getCurrentWindow().close() : window.close()),
};

export async function pickFolder(defaultPath) {
  if (!isTauri) return null;
  return T.dialog.open({ directory: true, multiple: false, defaultPath, title: 'Choose where archives get extracted' });
}

// In-app confirm, styled like the rest of the UI (the native Windows box looked out of place).
export function confirmDialog(message, title, okLabel, { danger = false } = {}) {
  const dlg = document.getElementById('confirm');
  dlg.querySelector('#confirm-title').textContent = title;
  dlg.querySelector('#confirm-text').textContent = message;
  dlg.querySelector('#confirm-ok').textContent = okLabel;
  dlg.classList.toggle('is-danger', danger);
  dlg.returnValue = '';
  return new Promise((resolve) => {
    dlg.addEventListener('close', () => resolve(dlg.returnValue === 'ok'), { once: true });
    dlg.showModal();
    dlg.querySelector('#confirm-cancel').focus();
  });
}

// ---------------------------------------------------------------------------
// Mock (browser preview only)
// ---------------------------------------------------------------------------

const GB = 1024 ** 3;
const now = Date.now();
const T0 = Date.now();
export const mockPolls = !isTauri && /state=live/.test(location.search);
const sha = (s) => Array.from({ length: 64 }, (_, i) => '0123456789abcdef'[(s.charCodeAt(i % s.length) * (i + 7)) % 16]).join('');
const part = (name, idx, size, status, recv = size, extra = {}) => ({
  part_name: name, part_index: idx, size_bytes: size, received_bytes: recv,
  expected_sha256: sha(name), actual_sha256: status === 'PENDING' ? null : sha(name),
  status, error_detail: '', resend_count: 0, ...extra,
});

function mockBatches(kind) {
  const elden = {
    batch_id: 'b-starfall', group_name: 'starfall', transfer_action: 'CUT', auto_extract: true, transport: 'USB',
    status: 'CORRUPT_PARTS', corrupt_parts: ['starfallpart05.rar'],
    error_detail: 'Checksum/CRC error in volume(s): starfallpart05.rar', can_delete_mobile_source: false,
    created_at: now - 26 * 60e3, extract_dir: 'C:\\Users\\you\\Downloads\\Tessura\\Extracted\\starfall',
    parts: [1, 2, 3, 4, 5, 6].map((i) => part(`starfallpart0${i}.rar`, i, 4 * GB, i === 5 ? 'CORRUPT' : 'VERIFIED', 4 * GB,
      i === 5 ? { error_detail: 'Checksum error in Data02.bdt' } : {})),
  };
  const skyline = {
    batch_id: 'b-skyline', group_name: 'skyline', transfer_action: 'COPY', auto_extract: true, transport: 'LAN',
    status: 'EXTRACTED', corrupt_parts: [], error_detail: '', can_delete_mobile_source: true,
    created_at: now - 3 * 3600e3, extract_dir: 'C:\\Users\\you\\Downloads\\Tessura\\Extracted\\skyline',
    parts: [1, 2, 3].map((i) => part(`skylinepart${i}.zip`, i, 1.2 * GB, 'VERIFIED')),
  };
  const gta = {
    batch_id: 'b-gta', group_name: 'harbor-nights', transfer_action: 'CUT', auto_extract: true, transport: 'USB',
    status: 'RECEIVING', corrupt_parts: [], error_detail: '', can_delete_mobile_source: false,
    created_at: now - 4 * 60e3, extract_dir: '',
    parts: [
      part('harbor-nights.7z.001', 1, 2 * GB, 'VERIFIED'),
      part('harbor-nights.7z.002', 2, 2 * GB, 'RECEIVING', 1.13 * GB),
      part('harbor-nights.7z.003', 3, 1.4 * GB, 'PENDING', 0),
    ],
  };
  const done = { ...elden, status: 'EXTRACTED', corrupt_parts: [], error_detail: '', can_delete_mobile_source: true,
    parts: elden.parts.map((p) => ({ ...p, status: 'VERIFIED', error_detail: '' })) };

  // ?state=live : a 3-part transfer that arrives over ~10 s, then extracts (exercises the win animation)
  const t = (Date.now() - T0) / 1000;
  const liveParts = [1, 2, 3].map((i) => {
    const start = (i - 1) * 3.2 + 0.6;
    const f = Math.max(0, Math.min(1, (t - start) / 3.2));
    return part(`harbor-nights.7z.00${i}`, i, 1.8 * GB, f >= 1 ? 'VERIFIED' : f > 0 ? 'RECEIVING' : 'PENDING', f * 1.8 * GB);
  });
  const allIn = liveParts.every((p) => p.status === 'VERIFIED');
  const live = { ...gta, parts: liveParts, created_at: T0,
    status: !allIn ? 'RECEIVING' : t < 11.6 ? 'EXTRACTING' : 'EXTRACTED', can_delete_mobile_source: allIn && t >= 11.6 };
  // ?state=livefail : six parts in, then extraction finds part 05 broken (exercises the fail animation)
  const failNow = t > 2;
  const liveFail = { ...elden, status: failNow ? 'CORRUPT_PARTS' : 'EXTRACTING', corrupt_parts: failNow ? ['starfallpart05.rar'] : [],
    parts: elden.parts.map((p) => (p.part_index === 5 ? (failNow ? p : { ...p, status: 'VERIFIED', error_detail: '' }) : p)) };

  const all = { empty: [], receiving: [skyline, gta], corrupt: [skyline, gta, elden], done: [skyline, done], live: [skyline, live], livefail: [skyline, liveFail] };
  const list = all[kind] ?? all.corrupt;
  return list.map((b) => ({
    ...b,
    total_bytes: b.parts.reduce((s, p) => s + p.size_bytes, 0),
    received_bytes: b.parts.reduce((s, p) => s + p.received_bytes, 0),
    device_id: b.transport === 'USB' ? 'dev-pixel' : 'dev-galaxy', device_name: b.transport === 'USB' ? 'Pixel 8' : 'Galaxy S24',
    files_checked: b.status === 'EXTRACTED' ? 1204 : 0, low_space: b.status === 'EXTRACTED',
    has_password: false, staging_dir: 'C:\\Users\\you\\Downloads\\Tessura\\Staging\\' + b.group_name,
  }));
}

let mockLowSpace = false;
let mockUpdateCheck = true;
function mock(cmd) {
  const kind = new URLSearchParams(location.search).get('state') || 'corrupt';
  const wait = (v, ms = 500) => new Promise((r) => setTimeout(() => r(v), ms));
  switch (cmd) {
    case 'snapshot': {
      const n = 33;
      const qr = Array.from({ length: n }, (_, r) => Array.from({ length: n }, (_, c) => {
        const finder = (rr, cc) => rr < 7 && cc < 7 && (rr === 0 || rr === 6 || cc === 0 || cc === 6 || (rr > 1 && rr < 5 && cc > 1 && cc < 5));
        if (r < 7 && c < 7) return finder(r, c);
        if (r < 7 && c >= n - 7) return finder(r, c - (n - 7));
        if (r >= n - 7 && c < 7) return finder(r - (n - 7), c);
        if (r < 8 && c < 8 || r < 8 && c >= n - 8 || r >= n - 8 && c < 8) return false;
        return ((r * 7 + c * 13 + r * c) % 5) < 2;
      }));
      return wait({
        version: '2.1.1', user_name: 'alex',
        pairing: { host: '192.168.1.42', port: 54820, pc_name: 'DESKTOP-TESSURA', token: 'a94f82c10e7b4d319c28e501f6308d12' },
        qr, batches: mockBatches(kind),
        devices: [
          { id: 'dev-pixel', name: 'Pixel 8', paired: true, last_seen: Date.now() - 20e3, transport: 'USB' },
          { id: 'dev-galaxy', name: 'Galaxy S24', paired: true, last_seen: Date.now() - 3 * 3600e3, transport: 'LAN' },
        ],
        notify: { on: true, extracted: true, failed: true, password: true, stopped: true, part: false, phone: false, away: true },
        low_space: mockLowSpace, free_space_bytes: 11.4 * 1024 ** 3,
        update: kind === 'update' && mockUpdateCheck ? { version: '2.2.0', url: 'https://github.com/Vuks1n/tessura/releases/latest', installer: 'https://github.com/Vuks1n/tessura/releases/download/v2.2.0/Tessura-Setup-2.2.0.exe' } : null,
        update_check: mockUpdateCheck, repo_url: 'https://github.com/Vuks1n/tessura', made_by: 'Vuks1n',
        staging_dir: 'C:\\Users\\you\\Downloads\\Tessura\\Staging',
        extract_dir: 'C:\\Users\\you\\Downloads\\Tessura\\Extracted',
        tools: { seven_zip: 'C:\\Program Files\\7-Zip\\7z.exe', unrar: null, adb: 'C:\\Tessura\\tools\\adb.exe', dir: 'C:\\Tessura\\tools' },
        last_speed_mb_s: null,
      }, mockPolls ? 0 : 60);
    }
    case 'check_usb':
      return wait({ state: 'ready', authorized: true, connected: true, model: 'Pixel 8', tunnel_active: true,
        message: 'Pixel 8 connected over USB. Tunnel open on port 54820.' }, 700);
    case 'usb_speed_test':
      return wait({ success: true, megabytes_per_sec: 38.4, megabits_per_sec: 322.1 }, 1400);
    case 'lan_speed_check':
      return wait({ source: 'loopback', megabytes_per_sec: 912.4 }, 900);
    case 'take_toasts':
      return wait([
        { tone: 'ok', title: '<strong>harbor-nights</strong> is extracted and ready to play', tiles: ['f', 'f', 'f'],
          actions: [{ label: 'Open folder', cmd: 'reveal', solid: true }, { label: 'Open Tessura', cmd: 'x' }] },
        { tone: 'bad', title: '<strong>Part 05</strong> of starfall failed its checksum', tiles: ['f', 'f', 'f', 'f', 'x', 'f'],
          actions: [{ label: 'Get it again', cmd: 'x', solid: true }, { label: 'Open Tessura', cmd: 'x' }] },
        { tone: 'warn', title: 'Connection dropped on <strong>skyline.zip.002</strong>', sub: 'The phone can resume where it left off' },
      ], 100);
    case 'set_low_space': mockLowSpace = !mockLowSpace; return wait(true, 50);
    case 'set_update_check': mockUpdateCheck = !mockUpdateCheck; return wait(true, 50);
    case 'install_update': return new Promise((_, no) => setTimeout(() => no('This is the preview: nothing is installed here.'), 2500));
    case 'check_update_now': return wait(kind === 'update' ? { version: '2.2.0', url: 'https://github.com/Vuks1n/tessura/releases/latest', installer: 'https://github.com/Vuks1n/tessura/releases/download/v2.2.0/Tessura-Setup-2.2.0.exe' } : null, 600);
    case 'extract': return wait('b-starfall');
    case 'resend_corrupt': return wait(['starfallpart05.rar']);
    case 'new_pair_key': return wait({ host: '192.168.1.42', port: 54820, pc_name: 'DESKTOP-TESSURA', token: 'f00dfeed0e7b4d319c28e501f6301234' });
    default: return wait(true, 200);
  }
}

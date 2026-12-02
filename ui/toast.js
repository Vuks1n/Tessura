// Notification cards. The main window builds each toast ({tone, title, sub, tiles, actions})
// and Rust queues it; this page pulls the queue, shows up to 3, and reports its height.
import { call, onEvent } from './bridge.js';

const stack = document.getElementById('stack');
const MAX = 3; // each card lives 6 s: the .life bar animation in toast.html is the timer

function fit() {
  // let Rust size and place the window to exactly the cards (0 hides it)
  requestAnimationFrame(() => call('toast_resize', { height: stack.children.length ? stack.offsetHeight : 0 }));
}

function dismiss(card) {
  if (card.classList.contains('out')) return;
  card.classList.add('out');
  setTimeout(() => { card.remove(); fit(); }, 260);
}

function add(t) {
  const card = document.createElement('section');
  card.className = 't';
  card.setAttribute('role', 'status');
  card.innerHTML = `
    <div class="top"><i class="dot" data-tone="${t.tone || ''}"></i>Tessura · now
      <button class="close" aria-label="Close"><svg viewBox="0 0 10 10"><path d="M1.5 1.5l7 7M8.5 1.5l-7 7"/></svg></button></div>
    <h4>${t.title}</h4>
    ${t.sub ? `<p class="sub"></p>` : ''}
    ${t.tiles?.length ? `<div class="tiles">${t.tiles.slice(0, 16).map((c) => `<i class="${c}"></i>`).join('')}</div>` : ''}
    <div class="acts"></div>
    <div class="life"></div>`;
  if (t.sub) card.querySelector('.sub').textContent = t.sub;
  const acts = card.querySelector('.acts');
  for (const a of t.actions || []) {
    const b = document.createElement('button');
    b.textContent = a.label;
    if (a.solid) b.className = 'solid';
    b.addEventListener('click', () => { call(a.cmd, a.args || {}).catch(() => {}); dismiss(card); });
    acts.append(b);
  }
  if (!acts.children.length) acts.remove();
  card.querySelector('.close').addEventListener('click', () => dismiss(card));
  // the shrinking line at the bottom is the timer; hovering pauses it
  card.querySelector('.life').addEventListener('animationend', () => dismiss(card));
  stack.append(card);
  while (stack.children.length > MAX) stack.firstElementChild.remove();
  fit();
}

async function pull() {
  const list = await call('take_toasts').catch(() => []);
  list.forEach(add);
}

onEvent(({ type }) => { if (type === 'toast_ping') pull(); });
pull();

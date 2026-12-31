'use strict';
const $ = id => document.getElementById(id);
let store = {}; try { store = localStorage; } catch { }
const token = location.hash.slice(1) || store.k || '';
if (location.hash) { store.k = token; history.replaceState(null, '', '/'); }   // kode tidak tertinggal di riwayat
const me = store.id || (store.id = Array.from(crypto.getRandomValues(new Uint8Array(8)), b => b.toString(16).padStart(2, '0')).join(''));
const ua = navigator.userAgent;
const name = /iPhone/.test(ua) ? 'iPhone' : /iPad/.test(ua) ? 'iPad' : /Android/.test(ua) ? 'HP Android' : /Mac/.test(ua) ? 'MacBook' : 'Laptop';

let lostAt = 0, closed = false;
// Privasi: kamera dan mic perangkat ini tidak boleh menyala tanpa TV.
function release() { if (camStream) stopCam(); if (micStream) stopMic(); }
setInterval(() => { if (lostAt && Date.now() - lostAt > 10000) release(); }, 1000);
let ws, alive = 0, retry = 500, state = null, denied = false;
const send = o => ws && ws.readyState === 1 && ws.send(JSON.stringify(o));

function connect() {
  ws = new WebSocket(`wss://${location.host}/ws`);
  ws.binaryType = 'arraybuffer';
  const mine = ws;
  ws.onopen = () => { ws.send(`hi\n${token}\n${me}\n${name}`); alive = Date.now(); };
  ws.onmessage = e => {
    if (ws !== mine) return;
    if (!state) offer();
    alive = Date.now(); retry = 500; lostAt = 0; closed = false;
    const m = JSON.parse(e.data);
    if (m.t === 'state') { state = m; draw(); }
    else if (m.t === 'cam') camOrder(m);
    else if (m.t === 'mic') { micOn = m.on; roles(); }
    else if (m.t === 'key') wantKey = true;
    else if (m.t === 'note') note(m.text);
    else if (m.t === 'bye') { release(); $('link').textContent = 'Aplikasi di TV ditutup. Kamera dan mic perangkat ini sudah dimatikan.'; closed = true; }
  };
  ws.onclose = e => {
    if (ws !== mine) return;
    state = null; camOn = false; micOn = false; document.querySelector('main').hidden = true;
    if (e.code === 4001) { denied = true; $('link').textContent = 'Kode tidak cocok. Scan ulang QR di layar TV.'; return; }
    if (!lostAt) lostAt = Date.now();
    if (!closed) $('link').textContent = 'Terputus, menyambung lagi…';
    setTimeout(connect, retry); retry = Math.min(5000, retry * 1.6);
  };
}
setInterval(() => { if (!denied && ws && ws.readyState === 1 && Date.now() - alive > 6000) ws.close(); }, 1000);

// ---------- tampilan
let noteTimer;
function note(t) { $('note').textContent = t; clearTimeout(noteTimer); noteTimer = setTimeout(() => $('note').textContent = '', 6000); }
function draw() {
  document.querySelector('main').hidden = false;
  $('link').textContent = 'Tersambung ke TV';
  $('rec').className = state.recording ? 'on' : '';
  $('rec').firstChild.textContent = state.recording ? 'Berhenti ' + state.time : 'Rekam';
  $('mute').className = state.muted ? 'on' : '';
  $('mute').firstChild.textContent = state.muted ? 'Mic mati' : 'Mic nyala';
  $('ask').hidden = !state.ask; $('askText').textContent = state.ask || ''; $('yes').textContent = state.yes || ''; $('no').textContent = state.no || '';
  const d = $('diag'); d.textContent = '';
  for (const x of state.diag) {
    const li = document.createElement('li'), i = document.createElement('i'), b = document.createElement('span'), s = document.createElement('span');
    i.className = x.level; b.textContent = x.label; s.textContent = x.text; li.append(i, b, s); d.append(li);
  }
  const box = $('set');
  for (const s of state.settings) {
    let el = document.getElementById('s-' + s.id);
    if (!el) {
      const l = document.createElement('label'), t = document.createElement('span');
      el = document.createElement('select'); el.id = 's-' + s.id; t.textContent = s.label;
      el.onchange = () => { send({ t: 'set', id: s.id, v: el.value }); el.blur(); };
      l.append(t, el); box.append(l);
    }
    if (document.activeElement === el) continue;                 // jangan mengganti pilihan yang sedang dibuka
    const want = JSON.stringify(s.options);
    if (el.dataset.o !== want) { el.dataset.o = want; el.replaceChildren(...s.options.map(o => new Option(o.label, o.v))); }
    el.value = s.value; el.disabled = !!s.locked;
  }
}
document.querySelectorAll('[data-do]').forEach(b => b.onclick = () => send({ t: 'do', id: b.dataset.do }));
addEventListener('keydown', e => {
  if (e.ctrlKey || e.metaKey || e.altKey || e.repeat || e.target.tagName === 'SELECT') return;
  const id = { f: 'photo', r: 'record', m: 'mute', p: 'pip' }[e.key.toLowerCase()];
  if (id) { send({ t: 'do', id }); return; }
  const list = [...document.querySelectorAll('button:not([hidden]),select:not(:disabled)')].filter(x => x.offsetParent);
  const step = { ArrowDown: 1, ArrowRight: 1, ArrowUp: -1, ArrowLeft: -1 }[e.key];
  if (step && list.length) { e.preventDefault(); list[(list.indexOf(document.activeElement) + step + list.length) % list.length].focus(); }
});

// ---------- jadi kamera dan mic
let camStream, micStream, audio, camOn = false, micOn = false, order = { w: 1920, h: 1080, fps: 30 }, facing = 'environment';
let enc, encKey = '', wantKey = true, frames = 0, skipped = 0, lastKey = 0, bitrate = 0, maxRate = 0, calm = 0, wake, loop = 0, failed = false;

const offer = () => send({ t: 'offer', cam: !!camStream, mic: !!micStream });
function roles() {
  $('cam').className = camStream ? 'on' : ''; $('cam').firstChild.textContent = camStream ? 'Berhenti jadi kamera' : 'Jadikan kamera';
  $('mic').className = micStream ? 'on' : ''; $('mic').firstChild.textContent = micStream ? 'Berhenti jadi mic' : 'Jadikan mic';
  $('swap').hidden = !camStream || !/Android|iPhone|iPad/.test(ua);
  $('view').hidden = !camStream;
  const live = [camStream && (camOn ? 'kamera sedang tampil di TV' : 'kamera siap, belum dipilih di TV'), micStream && (micOn ? 'mic sedang dipakai TV' : 'mic siap, belum dipakai TV')].filter(Boolean);
  $('roles').textContent = live.length ? 'Status: ' + live.join(', ') + '. Biarkan layar ini terbuka.' : 'Jadikan HP atau laptop ini kamera atau mic untuk TV.';
}
async function stayAwake() {
  try { if ((camStream || micStream) && !wake) { wake = await navigator.wakeLock.request('screen'); wake.onrelease = () => wake = null; } } catch { }
}
document.addEventListener('visibilitychange', () => { if (!document.hidden) { stayAwake(); wantKey = true; } });

async function openCam() {
  if (camStream) camStream.getTracks().forEach(t => t.stop());
  camStream = await navigator.mediaDevices.getUserMedia({ video: { width: { ideal: order.w }, height: { ideal: order.h }, frameRate: { ideal: order.fps }, facingMode: { ideal: facing } } });
  camStream.getVideoTracks()[0].onended = () => { stopCam(); note('Kamera dihentikan oleh perangkat.'); };
  $('view').srcObject = camStream; await $('view').play();
  wantKey = true;
}
function stopCam() { if (camStream) camStream.getTracks().forEach(t => t.stop()); camStream = null; camOn = false; loop++; if (enc && enc.state !== 'closed') enc.close(); enc = null; encKey = ''; offer(); roles(); }
$('cam').onclick = async () => {
  if (camStream) return stopCam();
  if (!window.VideoEncoder || !$('view').requestVideoFrameCallback) return note('Browser ini belum mendukung kirim kamera. Pakai Chrome versi terbaru.');
  try { failed = false; await openCam(); offer(); roles(); stayAwake(); } catch (e) { camStream = null; roles(); note('Kamera tidak bisa dibuka: ' + e.message); }
};
$('swap').onclick = async () => { facing = facing === 'user' ? 'environment' : 'user'; try { await openCam(); } catch (e) { note(e.message); } };

async function camOrder(m) {
  const changed = m.w !== order.w || m.h !== order.h || m.fps !== order.fps;
  order = m.on ? { w: m.w, h: m.h, fps: m.fps } : order;
  const start = m.on && !camOn; camOn = m.on && !!camStream;
  if (camOn && changed) try { await camStream.getVideoTracks()[0].applyConstraints({ width: { ideal: m.w }, height: { ideal: m.h }, frameRate: { ideal: m.fps } }); } catch { }
  if (camOn && start) { wantKey = true; const id = ++loop, v = $('view'); const tick = () => { if (id !== loop) return; try { grab(v); } catch (e) { broken(e); } v.requestVideoFrameCallback(tick); }; v.requestVideoFrameCallback(tick); }
  roles();
}
function broken(e) { if (!failed) { failed = true; note('Pengiriman gambar gagal: ' + e.message); } if (enc && enc.state !== 'closed') enc.close(); enc = null; encKey = ''; wantKey = true; }

const PROFILES = ['avc1.640034', 'avc1.640033', 'avc1.640028', 'avc1.4d0033', 'avc1.42e033', 'avc1.42e028', 'avc1.42e01f'];
let choosing = false;
async function setup(w, h) {
  if (choosing) return; choosing = true;
  try {
    maxRate = bitrate = Math.round(Math.min(16e6, Math.max(1.5e6, w * h * order.fps * 0.12)));
    for (const hardwareAcceleration of ['prefer-hardware', 'no-preference']) for (const codec of PROFILES) {
      const cfg = { codec, width: w, height: h, bitrate, framerate: order.fps, latencyMode: 'realtime', hardwareAcceleration, avc: { format: 'annexb' } };
      let ok = false; try { ok = (await VideoEncoder.isConfigSupported(cfg)).supported; } catch { }
      if (!ok) continue;
      if (enc && enc.state !== 'closed') enc.close();
      const mine = enc = new VideoEncoder({ output: c => { if (enc === mine) ship(c); }, error: broken });
      enc.configure(cfg); enc.cfg = cfg; encKey = w + 'x' + h; wantKey = true;
      send({ t: 'cfg', w, h });
      return;
    }
    broken(new Error('perangkat ini tidak punya encoder H.264'));
    stopCam();
  } finally { choosing = false; }
}
function grab(v) {
  if (!camOn || ws.readyState !== 1) return;
  const w = v.videoWidth & ~1, h = v.videoHeight & ~1;
  if (!w || !h) return;
  frames++;
  if (encKey !== w + 'x' + h) { setup(w, h); return; }
  // Jaringan tertinggal: lewati gambar SEBELUM dikodekan, jadi gambar berikutnya tetap utuh dan jeda tidak menumpuk.
  if (ws.bufferedAmount > Math.max(40000, bitrate / 8 * 0.12) || enc.encodeQueueSize > 2) { skipped++; calm = 0; return; }
  const f = new VideoFrame(v, { timestamp: performance.now() * 1000, visibleRect: { x: 0, y: 0, width: w, height: h } });
  const key = wantKey || performance.now() - lastKey > 4000;
  try { enc.encode(f, { keyFrame: key }); } finally { f.close(); }
  if (key) { wantKey = false; lastKey = performance.now(); }
}
function pack(kind, key, time, size) { const b = new Uint8Array(10 + size); b[0] = kind; b[1] = key ? 1 : 0; new DataView(b.buffer).setFloat64(2, time); return b; }
function ship(c) { if (!camOn || ws.readyState !== 1) return; const b = pack(1, c.type === 'key', c.timestamp / 1000, c.byteLength); c.copyTo(b.subarray(10)); ws.send(b); }

setInterval(() => {                                              // laporan per detik dan penyesuaian bitrate
  if (!camOn) { frames = skipped = 0; return; }
  send({ t: 'st', fps: frames, skip: skipped });
  let r = bitrate;
  if (skipped > 2) r = Math.max(maxRate * 0.15, bitrate * 0.7); else if (++calm > 5) r = Math.min(maxRate, bitrate * 1.15);
  if (enc && enc.state === 'configured' && Math.abs(r - bitrate) > maxRate * 0.03) { bitrate = Math.round(r); enc.cfg.bitrate = bitrate; try { enc.configure(enc.cfg); wantKey = true; } catch (e) { broken(e); } }
  frames = skipped = 0;
}, 1000);

function stopMic() { if (micStream) micStream.getTracks().forEach(t => t.stop()); micStream = null; if (audio) audio.close(); audio = null; micOn = false; offer(); roles(); }
$('mic').onclick = async () => {
  if (micStream) return stopMic();
  try {
    micStream = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true } });
    audio = new AudioContext({ sampleRate: 48000 });
    await audio.audioWorklet.addModule('/mic.js');
    const node = new AudioWorkletNode(audio, 'mic', { numberOfOutputs: 0, channelCount: 1, channelCountMode: 'explicit' });
    node.port.onmessage = e => { if (!micOn || ws.readyState !== 1 || ws.bufferedAmount > 400000) return; const b = pack(2, false, performance.now(), e.data.byteLength); b.set(new Uint8Array(e.data), 10); ws.send(b); };
    audio.createMediaStreamSource(micStream).connect(node); await audio.resume();
    offer(); roles(); stayAwake();
  } catch (e) { stopMic(); note('Mic tidak bisa dibuka: ' + e.message); }
};
connect();

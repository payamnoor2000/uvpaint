(() => {
  'use strict';
  const $ = s => document.querySelector(s);
  const DEMO = new URLSearchParams(location.search).has('demo');
  const store = {
    get(k, d) { try { const v = localStorage.getItem('uvp_' + k); return v === null ? d : JSON.parse(v); } catch (e) { return d; } },
    set(k, v) { try { localStorage.setItem('uvp_' + k, JSON.stringify(v)); } catch (e) {} }
  };
  const S = { mode: 'rgb', thr: store.get('thr', 5), sound: store.get('snd', true), srv: store.get('srv', ''), tok: store.get('tok', ''),
    veh: store.get('veh', ''), pan: store.get('pan', ''), session: Math.random().toString(36).slice(2, 10) };
  const counts = { confirmed: 0, ignored: 0 };
  const v = $('#v'), ov = $('#ov'), octx = ov.getContext('2d');
  const work = document.createElement('canvas'), wctx = work.getContext('2d', { willReadFrequently: true });
  const tracker = new Analyzer.Tracker();
  let stream = null, track = null, last = null, audio = null, running = false, locked = false, torch = false;
  const queue = []; let current = null;
  const sleep = ms => new Promise(r => setTimeout(r, ms));
  const fa = n => String(n).replace(/\d/g, d => '۰۱۲۳۴۵۶۷۸۹'[d]);
  const base = () => (S.srv || '').replace(/\/+$/, '');

  /* ---------- server ---------- */
  async function api(path, opts = {}, tries = 4) {
    let err;
    for (let i = 0; i < tries; i++) {
      try {
        const r = await fetch(base() + path, { ...opts, headers: { ...(S.tok ? { 'X-Token': S.tok } : {}), ...(opts.headers || {}) } });
        if (r.status >= 400 && r.status < 500) throw Object.assign(new Error('http ' + r.status), { fatal: true });
        if (!r.ok) throw new Error('http ' + r.status);
        return await r.json();
      } catch (e) { err = e; if (e.fatal) break; await sleep(1500 * (i + 1)); }
    }
    throw err;
  }
  async function ping() {
    try { const r = await fetch(base() + '/api/health', { cache: 'no-store' }); $('#dot').className = r.ok ? 'on' : 'off'; }
    catch (e) { $('#dot').className = 'off'; }
  }

  /* ---------- camera ---------- */
  function demoStream() {
    const c = document.createElement('canvas'); c.width = 640; c.height = 360; const x = c.getContext('2d'); let t = 0;
    const draw = () => {
      t++; const uv = S.mode === 'uv', L = uv ? 40 : 120;
      const img = x.createImageData(640, 360), d = img.data;
      const px = 300 + Math.sin(t / 40) * 6, py = 150;
      for (let j = 0; j < 360; j++) for (let i = 0; i < 640; i++) {
        let l = L + 20 * i / 640; if (i > px && i < px + 90 && j > py && j < py + 70) l *= uv ? 1.5 : 1.0;
        const n = (Math.random() - .5) * 6, k = (j * 640 + i) * 4;
        const tint = (!uv && i > px && i < px + 90 && j > py && j < py + 70) ? [1.18, .95, .85] : (uv ? [.5, .5, 1.2] : [1, .9, .8]);
        d[k] = l * tint[0] + n; d[k + 1] = l * tint[1] + n; d[k + 2] = l * tint[2] + n; d[k + 3] = 255;
      }
      x.putImageData(img, 0, 0); setTimeout(draw, 66);
    };
    draw(); return c.captureStream(15);
  }
  async function startCamera() {
    $('#err').textContent = '';
    try {
      if (DEMO) stream = demoStream();
      else {
        if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) throw new Error('secure');
        stream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: { ideal: 'environment' }, width: { ideal: 1280 }, height: { ideal: 720 } }, audio: false });
      }
    } catch (e) {
      $('#err').textContent = e.message === 'secure' ? 'دوربین فقط روی HTTPS (یا localhost) کار می‌کند.'
        : e.name === 'NotAllowedError' ? 'اجازه دوربین داده نشد. از تنظیمات مرورگر اجازه را فعال کنید.'
        : e.name === 'NotFoundError' ? 'دوربینی پیدا نشد.' : 'دوربین باز نشد: ' + (e.name || e.message);
      return false;
    }
    v.srcObject = stream; await v.play();
    track = stream.getVideoTracks()[0];
    const caps = (track.getCapabilities && track.getCapabilities()) || {};
    $('#bTorch').hidden = !caps.torch;
    $('#bLock').hidden = !(caps.exposureMode && caps.exposureMode.includes('manual'));
    try { if (navigator.wakeLock) navigator.wakeLock.request('screen').catch(() => {}); } catch (e) {}
    return true;
  }
  $('#bTorch').onclick = async () => { torch = !torch; try { await track.applyConstraints({ advanced: [{ torch }] }); } catch (e) { torch = !torch; } };
  $('#bLock').onclick = async () => {
    locked = !locked;
    try {
      const s = track.getSettings(), adv = locked ? { exposureMode: 'manual', whiteBalanceMode: 'manual' } : { exposureMode: 'continuous', whiteBalanceMode: 'continuous' };
      if (locked && s.exposureTime) adv.exposureTime = s.exposureTime; if (locked && s.iso) adv.iso = s.iso;
      await track.applyConstraints({ advanced: [adv] });
    } catch (e) { locked = !locked; }
    $('#bLock').textContent = locked ? 'آزاد کردن نوردهی' : 'قفل نوردهی';
  };

  /* ---------- analysis loop ---------- */
  function tick() {
    if (running && v.readyState >= 2 && v.videoWidth) {
      const W = 320, H = Math.round(320 * v.videoHeight / v.videoWidth);
      if (work.width !== W || work.height !== H) { work.width = W; work.height = H; }
      wctx.drawImage(v, 0, 0, W, H);
      const res = Analyzer.analyze(wctx.getImageData(0, 0, W, H), S.mode, { thr: S.thr });
      const t = tracker.update(res.boxes, res.quality.ok);
      last = { res, tracks: t.tracks }; draw(); hint(res, t.tracks);
      t.alarms.forEach(onAlarm);
    }
    setTimeout(tick, 150);
  }
  function rect() { // where the video frame is drawn inside the element (object-fit: contain)
    const cw = ov.clientWidth, ch = ov.clientHeight, vw = v.videoWidth || 16, vh = v.videoHeight || 9, s = Math.min(cw / vw, ch / vh);
    return { x: (cw - vw * s) / 2, y: (ch - vh * s) / 2, w: vw * s, h: vh * s };
  }
  function draw() {
    const dpr = devicePixelRatio || 1;
    if (ov.width !== ov.clientWidth * dpr) { ov.width = ov.clientWidth * dpr; ov.height = ov.clientHeight * dpr; }
    octx.setTransform(dpr, 0, 0, dpr, 0, 0); octx.clearRect(0, 0, ov.clientWidth, ov.clientHeight);
    if (!last) return; const r = rect();
    for (const t of last.tracks) {
      if (t.hits < 2) continue;
      const col = t.status === 'confirmed' ? '#34D399' : t.status === 'ignored' ? '#9AA3B2' : '#FFC400';
      const x = r.x + t.box.x * r.w, y = r.y + t.box.y * r.h, w = t.box.w * r.w, h = t.box.h * r.h;
      octx.lineWidth = 3; octx.strokeStyle = col; octx.strokeRect(x, y, w, h);
      octx.font = '14px sans-serif'; const txt = t.info.label; const tw = octx.measureText(txt).width + 12;
      octx.fillStyle = '#000c'; octx.fillRect(x, Math.max(0, y - 24), tw, 22);
      octx.fillStyle = col; octx.textBaseline = 'middle'; octx.direction = 'rtl'; octx.textAlign = 'left';
      octx.fillText(txt, x + 6, Math.max(0, y - 24) + 11);
    }
  }
  function hint(res, tracks) {
    const q = res.quality.hints; let a = '', t = 'بدنه را آهسته اسکن کنید';
    if (q.length) { a = q[0].arrow || ''; t = q[0].text; }
    else if (res.wide) t = 'بخش بزرگی از تصویر تغییر کرده؛ احتمالاً نور یا زاویه است';
    else if (tracks.some(x => x.hits >= 2 && !x.alarmed)) t = 'ناحیه مشکوک… دوربین را ثابت نگه دارید';
    $('#arrow').textContent = a; $('#htext').textContent = t;
  }

  /* ---------- alarm / card ---------- */
  function beep() {
    if (!S.sound) return;
    try { navigator.vibrate && navigator.vibrate([120, 60, 120]); } catch (e) {}
    try { if (!audio) audio = new (window.AudioContext || window.webkitAudioContext)(); const o = audio.createOscillator(), g = audio.createGain();
      o.frequency.value = 880; g.gain.value = .12; o.connect(g); g.connect(audio.destination); o.start(); o.stop(audio.currentTime + .15); } catch (e) {}
  }
  async function onAlarm(t) {
    const vw = v.videoWidth, vh = v.videoHeight, sc = Math.min(1, 1600 / Math.max(vw, vh));
    const c = document.createElement('canvas'); c.width = Math.round(vw * sc); c.height = Math.round(vh * sc);
    c.getContext('2d').drawImage(v, 0, 0, c.width, c.height);
    const blob = await new Promise(r => c.toBlob(r, 'image/jpeg', 0.85));
    const f = { t, blob, url: URL.createObjectURL(blob), box: { ...t.box }, info: { ...t.info }, mode: S.mode, quality: { ...last.res.quality, hints: last.res.quality.hints.map(h => h.code) },
      state: 'uploading', id: null, llm: null };
    f.up = upload(f); f.up.catch(() => {}); beep(); queue.push(f); if (!current) next();
  }
  async function upload(f) {
    const fd = new FormData();
    fd.append('image', f.blob, 'frame.jpg'); fd.append('mode', f.mode === 'uv' ? 'uv365' : 'rgb'); fd.append('score', f.info.score);
    fd.append('box', JSON.stringify(f.box)); fd.append('kind', f.info.kind); fd.append('label', f.info.label);
    fd.append('quality', JSON.stringify(f.quality)); fd.append('session', S.session); fd.append('vehicle', S.veh); fd.append('panel', S.pan);
    try { const r = await api('/api/findings', { method: 'POST', body: fd }); f.id = r.id; f.llm = r.llm; f.state = 'ok'; }
    catch (e) { f.state = 'fail'; throw e; }
    if (current === f) showLlm(f);
    pollLlm(f); // the server runs the LLM in the background
  }
  async function pollLlm(f) {
    for (let i = 0; i < 45 && f.llm && f.llm.status === 'pending'; i++) {
      await sleep(2000);
      try { const r = await api('/api/findings/' + f.id, {}, 1); f.llm = r.llm; if (current === f) showLlm(f); } catch (e) {}
    }
    if (f.llm && f.llm.status === 'pending') { f.llm = { error: 'timeout' }; if (current === f) showLlm(f); }
  }
  function showLlm(f) {
    const el = $('#llm');
    if (f.state === 'fail') el.textContent = 'ارسال به سرور ناموفق بود؛ تصمیم شما محلی می‌ماند و ثبت نمی‌شود.';
    else if (f.state === 'uploading') el.textContent = 'در حال ارسال به سرور…';
    else if (!f.llm || f.llm.status === 'disabled') el.textContent = 'بررسی دوم AI روی سرور فعال نیست.';
    else if (f.llm.status === 'pending') el.textContent = 'بررسی دوم AI در حال انجام است…';
    else if (f.llm.error) el.textContent = 'بررسی دوم AI انجام نشد (' + f.llm.error + ').';
    else if (f.llm.assessment) el.textContent = 'نظر دوم AI: ' + f.llm.assessment + (f.llm.next_step ? ' — پیشنهاد: ' + f.llm.next_step : '');
    else el.textContent = 'نظر دوم AI: ' + (f.llm.raw || '');
  }
  function next() {
    current = queue.shift() || null; const card = $('#card');
    if (!current) { card.hidden = true; return; }
    const f = current;
    $('#cimg').src = f.url; const b = $('#cbox').style;
    b.left = f.box.x * 100 + '%'; b.top = f.box.y * 100 + '%'; b.width = f.box.w * 100 + '%'; b.height = f.box.h * 100 + '%';
    $('#clabel').textContent = f.info.label;
    $('#cmeta').textContent = (f.mode === 'uv' ? 'UV365' : 'نور معمولی') + ' · شدت ناهنجاری ' + fa(f.info.score.toFixed(1)) + ' · فقط مشکوک است، قطعی نیست';
    const small = f.box.w * f.box.h < 0.035;
    $('#chint').textContent = small ? 'ناحیه کوچک است؛ نزدیک‌تر شوید یا زوم کنید، سپس تصمیم بگیرید.' : f.mode === 'uv' ? 'شدت چراغ UV و فاصله را کمی تغییر دهید و دوباره مقایسه کنید.' : 'زاویه را حدود ۳۰° عوض کنید تا بازتاب اثر نگذارد.';
    showLlm(f); card.hidden = false;
  }
  async function decide(kind) {
    const f = current; if (!f) return;
    f.t.status = kind; counts[kind]++;
    $('#cnt').textContent = fa(counts.confirmed) + ' ثبت · ' + fa(counts.ignored) + ' نادیده';
    const label = kind === 'confirmed' ? $('#csel').value : null;
    f.up.then(() => api(`/api/findings/${f.id}/decision`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ decision: kind, label }) }))
      .catch(() => { $('#htext').textContent = 'ثبت تصمیم روی سرور ناموفق بود'; });
    URL.revokeObjectURL(f.url); next();
  }
  $('#bOk').onclick = () => decide('confirmed'); $('#bNo').onclick = () => decide('ignored');

  /* ---------- ui ---------- */
  function setMode(m) {
    S.mode = m; tracker.reset(); last = null; draw();
    $('#mRgb').setAttribute('aria-pressed', m === 'rgb'); $('#mUv').setAttribute('aria-pressed', m === 'uv');
    $('#htext').textContent = m === 'uv' ? 'محیط را تاریک کنید، چراغ UV365 را از ۲۰–۴۰ سانتی‌متر بتابانید' : 'بدنه را آهسته اسکن کنید';
  }
  $('#mRgb').onclick = () => setMode('rgb'); $('#mUv').onclick = () => setMode('uv');
  const dlg = $('#set');
  function openSet() { $('#sSrv').value = S.srv; $('#sTok').value = S.tok; $('#sVeh').value = S.veh; $('#sPan').value = S.pan; $('#sThr').value = S.thr; $('#thrv').textContent = fa(S.thr); $('#sSnd').checked = S.sound; dlg.showModal(); }
  $('#bSet').onclick = openSet; $('#bSet2').onclick = openSet; $('#sThr').oninput = e => ($('#thrv').textContent = fa(e.target.value));
  dlg.addEventListener('close', () => {
    if (dlg.returnValue !== 'ok') return;
    S.srv = $('#sSrv').value.trim(); S.tok = $('#sTok').value.trim(); S.veh = $('#sVeh').value.trim(); S.pan = $('#sPan').value.trim();
    S.thr = parseFloat($('#sThr').value) || 5; S.sound = $('#sSnd').checked;
    store.set('srv', S.srv); store.set('tok', S.tok); store.set('veh', S.veh); store.set('pan', S.pan); store.set('thr', S.thr); store.set('snd', S.sound); ping();
  });

  /* ---------- settings helpers for beginners ---------- */
  const form = () => ({ srv: $('#sSrv').value.trim().replace(/\/+$/, ''), tok: $('#sTok').value.trim() });
  $('#sTest').onclick = async () => {
    const m = $('#sMsg'), f = form(); m.textContent = 'در حال بررسی…';
    try {
      const h = await (await fetch(f.srv + '/api/health', { cache: 'no-store' })).json();
      const r = await fetch(f.srv + '/api/findings?limit=1', { headers: f.tok ? { 'X-Token': f.tok } : {} });
      m.textContent = 'سرور پاسخ می‌دهد (نسخه ' + h.version + '). ' + (r.status === 401 ? 'توکن اشتباه است ✗' : r.ok ? 'توکن درست است ✓' : 'خطا ' + r.status) +
        ' · بررسی دوم AI: ' + (h.llm || 'خاموش');
    } catch (e) { m.textContent = 'به سرور وصل نشد. آدرس و اینترنت را بررسی کنید.'; }
  };
  async function download(path, name, type, btn) {
    const m = $('#sMsg'), f = form(); btn.disabled = true; m.textContent = 'در حال دانلود…';
    try {
      const r = await fetch(f.srv + path, { headers: f.tok ? { 'X-Token': f.tok } : {} });
      if (!r.ok) throw new Error(r.status);
      const blob = await r.blob(), a = document.createElement('a');
      a.href = URL.createObjectURL(type === 'text/csv' ? new Blob(['\ufeff', blob], { type }) : blob); a.download = name;
      document.body.appendChild(a); a.click(); a.remove();
      m.textContent = 'فایل ' + name + ' دانلود شد (' + fa(Math.round(blob.size / 1024)) + ' کیلوبایت).';
    } catch (e) { m.textContent = 'دانلود ناموفق بود' + (e.message === '401' ? ' (توکن اشتباه است)' : '') + '.'; }
    btn.disabled = false;
  }
  $('#sCsv').onclick = e => download('/api/export.csv', 'findings.csv', 'text/csv', e.target);
  $('#sZip').onclick = e => download('/api/export.zip', 'findings.zip', 'application/zip', e.target);
  $('#go').onclick = async () => {
    if (audio === null) { try { audio = new (window.AudioContext || window.webkitAudioContext)(); } catch (e) {} }
    if (await startCamera()) { $('#start').hidden = true; running = true; }
  };
  if ('serviceWorker' in navigator && !DEMO) navigator.serviceWorker.register('sw.js').catch(() => {});
  window.__app = { S, counts, setMode, get current() { return current; } }; // test hook
  ping(); setInterval(ping, 20000); tick();
})();

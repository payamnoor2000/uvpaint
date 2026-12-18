/* Paint-anomaly analyzer (on-device, no model). Works in browser and Node.
   Idea: compare each grid cell with the median of its neighbours (robust z-score). */
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.Analyzer = factory();
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';
  function median(a) {
    if (!a.length) return 0;
    const s = Float64Array.from(a).sort(); const m = s.length >> 1;
    return s.length % 2 ? s[m] : (s[m - 1] + s[m]) / 2;
  }
  const FLOORS = [0.03, 0.008, 0.008, 0.08];
  const FEAT = { uv: ['fl', 'cb', 'cr'], rgb: ['lum', 'cb', 'cr', 'tex'] };
  function describe(mode, k, sign) {
    const f = FEAT[mode][k];
    if (mode === 'uv') {
      if (f === 'fl') return sign > 0
        ? { kind: 'uv_bright', label: 'فلورسانس شدیدتر از اطراف' }
        : { kind: 'uv_dark', label: 'ناحیه تیره‌تر زیر UV' };
      return { kind: 'uv_tint', label: 'تغییر طیف فلورسانس' };
    }
    if (f === 'lum') return { kind: 'rgb_lum', label: 'اختلاف روشنایی نسبت به اطراف' };
    if (f === 'tex') return { kind: 'rgb_texture', label: 'اختلاف بافت سطح' };
    return { kind: 'rgb_color', label: 'اختلاف رنگ نسبت به اطراف' };
  }

  function analyze(img, mode, o) {
    mode = mode === 'uv' ? 'uv' : 'rgb';
    o = Object.assign({ cols: 16, thr: 5, minCells: 2, maxFrac: 0.4, blurMin: 0.03 }, o || {});
    const W = img.width, H = img.height, d = img.data;
    const cols = o.cols, cw = W / cols, rows = Math.max(3, Math.round(H / cw)), chh = H / rows, N = cols * rows;
    const gray = new Float32Array(W * H);
    const st = Array.from({ length: N }, () => ({ n: 0, u: 0, gl: 0, sL: 0, sL2: 0, sR: 0, sG: 0, sB: 0 }));
    let glT = 0, sumL = 0, gx = 0, gy = 0;
    for (let y = 0; y < H; y++) {
      const ry = Math.min(rows - 1, Math.floor(y / chh));
      for (let x = 0; x < W; x++) {
        const i = (y * W + x) * 4, r = d[i], g = d[i + 1], b = d[i + 2];
        const l = 0.299 * r + 0.587 * g + 0.114 * b;
        gray[y * W + x] = l; sumL += l;
        const c = st[ry * cols + Math.min(cols - 1, Math.floor(x / cw))];
        c.n++;
        if (r >= 248 || g >= 248 || b >= 248) { c.gl++; glT++; gx += x; gy += y; }
        else { c.u++; c.sL += l; c.sL2 += l * l; c.sR += r; c.sG += g; c.sB += b; }
      }
    }
    // ---- quality ----
    const meanL = sumL / (W * H), glare = glT / (W * H);
    let ls = 0, ls2 = 0, lc = 0;
    for (let y = 1; y < H - 1; y++) for (let x = 1; x < W - 1; x++) {
      const p = y * W + x;
      const v = 4 * gray[p] - gray[p - 1] - gray[p + 1] - gray[p - W] - gray[p + W];
      ls += v; ls2 += v * v; lc++;
    }
    const lapVar = lc ? ls2 / lc - (ls / lc) * (ls / lc) : 0;
    const sharp = Math.sqrt(Math.max(0, lapVar)) / (meanL + 10);
    const hints = [];
    if (sharp < o.blurMin) hints.push({ code: 'blur', text: 'تصویر نامتمرکز است؛ دست را ثابت نگه دارید و کمی صبر کنید' });
    if (glare > 0.03) {
      const cx = gx / glT / W;
      hints.push({ code: 'glare', soft: glare <= 0.08, arrow: cx < 0.5 ? '→' : '←',
        text: 'بازتاب شدید؛ زاویه دوربین را حدود ۳۰° ' + (cx < 0.5 ? 'به راست' : 'به چپ') + ' تغییر دهید' });
    }
    if (mode === 'uv') {
      if (meanL > 120) hints.push({ code: 'bright', text: 'نور زیاد است؛ چراغ UV را دورتر کنید یا شدت را کم کنید' });
      else if (meanL < 1.5) hints.push({ code: 'dark', text: 'تصویر بسیار تاریک است؛ چراغ UV را نزدیک‌تر کنید یا نوردهی را بالا ببرید' });
    } else {
      if (meanL < 35) hints.push({ code: 'dark', text: 'نور کم است؛ به محیط روشن‌تر بروید' });
      else if (meanL > 210) hints.push({ code: 'bright', text: 'تصویر بیش‌ازحد روشن است؛ نوردهی را کم کنید' });
    }
    const blocking = hints.some(h => !h.soft);
    const quality = { ok: !blocking, sharp, meanL, glare, hints };

    // ---- per-cell features ----
    const K = mode === 'uv' ? 3 : 4, F = new Array(N).fill(null);
    for (let i = 0; i < N; i++) {
      const c = st[i];
      if (!c.n || c.gl / c.n > 0.25 || c.u < c.n * 0.5) continue;
      const mL = c.sL / c.u;
      if (mL < (mode === 'uv' ? 1.5 : 12)) continue;
      const s = c.sR + c.sG + c.sB + 1;
      const f = [Math.log(mL + (mode === 'uv' ? 4 : 8)), (c.sB - (c.sR + c.sG) / 2) / s, (c.sR - c.sG) / s];
      if (K === 4) f.push(Math.log(Math.sqrt(Math.max(0, c.sL2 / c.u - mL * mL)) + 2));
      F[i] = f;
    }
    const dev = new Array(N).fill(null); const per = Array.from({ length: K }, () => []);
    for (let r = 0; r < rows; r++) for (let c = 0; c < cols; c++) {
      const i = r * cols + c; if (!F[i]) continue;
      const nb = [];
      for (let dr = -2; dr <= 2; dr++) for (let dc = -2; dc <= 2; dc++) {
        if (!dr && !dc) continue;
        const rr = r + dr, cc = c + dc;
        if (rr < 0 || cc < 0 || rr >= rows || cc >= cols) continue;
        const f = F[rr * cols + cc]; if (f) nb.push(f);
      }
      if (nb.length < 5) continue;
      dev[i] = F[i].map((v, k) => v - median(nb.map(f => f[k])));
      dev[i].forEach((v, k) => per[k].push(v));
    }
    const scored = per[0].length;
    const out = { boxes: [], quality, scored, wide: false };
    if (scored < 12) return out;
    const scale = per.map((a, k) => {
      const m = median(a);
      return Math.max(1.4826 * median(a.map(v => Math.abs(v - m))), FLOORS[k]);
    });
    const score = new Float32Array(N), kb = new Int8Array(N), sg = new Int8Array(N), flag = new Uint8Array(N);
    let nFlag = 0;
    for (let i = 0; i < N; i++) {
      if (!dev[i]) continue;
      let best = 0, bk = 0;
      dev[i].forEach((v, k) => { const z = Math.abs(v) / scale[k]; if (z > best) { best = z; bk = k; } });
      score[i] = best; kb[i] = bk; sg[i] = dev[i][bk] >= 0 ? 1 : -1;
      if (best >= o.thr) { flag[i] = 1; nFlag++; }
    }
    if (nFlag > o.maxFrac * scored) { out.wide = true; return out; }
    const seen = new Uint8Array(N);
    for (let i = 0; i < N; i++) {
      if (!flag[i] || seen[i]) continue;
      const q = [i]; seen[i] = 1; const cells = [];
      while (q.length) {
        const p = q.pop(); cells.push(p);
        const pr = (p / cols) | 0, pc = p % cols;
        for (let dr = -1; dr <= 1; dr++) for (let dc = -1; dc <= 1; dc++) {
          const rr = pr + dr, cc = pc + dc; if (rr < 0 || cc < 0 || rr >= rows || cc >= cols) continue;
          const j = rr * cols + cc; if (flag[j] && !seen[j]) { seen[j] = 1; q.push(j); }
        }
      }
      if (cells.length < o.minCells && score[i] < o.thr * 1.8) continue;
      let mnr = 1e9, mxr = -1, mnc = 1e9, mxc = -1, top = cells[0];
      for (const p of cells) {
        const pr = (p / cols) | 0, pc = p % cols;
        mnr = Math.min(mnr, pr); mxr = Math.max(mxr, pr); mnc = Math.min(mnc, pc); mxc = Math.max(mxc, pc);
        if (score[p] > score[top]) top = p;
      }
      const ds = describe(mode, kb[top], sg[top]);
      out.boxes.push({ x: mnc / cols, y: mnr / rows, w: (mxc - mnc + 1) / cols, h: (mxr - mnr + 1) / rows,
        score: +score[top].toFixed(2), cells: cells.length, kind: ds.kind, label: ds.label });
    }
    out.boxes.sort((a, b) => b.score - a.score);
    if (out.boxes.length && out.boxes[0].w * out.boxes[0].h < 0.035 && out.boxes[0].score < o.thr * 2)
      hints.push({ code: 'zoom', text: 'ناحیه کوچک است؛ برای بررسی دقیق‌تر زوم کنید یا نزدیک‌تر شوید' });
    return out;
  }

  function iou(a, b) {
    const x1 = Math.max(a.x, b.x), y1 = Math.max(a.y, b.y), x2 = Math.min(a.x + a.w, b.x + b.w), y2 = Math.min(a.y + a.h, b.y + b.h);
    const i = Math.max(0, x2 - x1) * Math.max(0, y2 - y1);
    const u = a.w * a.h + b.w * b.h - i;
    return u > 0 ? i / u : 0;
  }

  class Tracker {
    constructor(o) { this.o = Object.assign({ iou: 0.3, alarmHits: 4, maxMiss: 3 }, o || {}); this.tracks = []; this.nextId = 1; }
    reset() { this.tracks = []; }
    update(boxes, qualityOk) {
      const T = this.tracks; T.forEach(t => (t.matched = false));
      for (const b of boxes) {
        let best = null, bi = 0;
        for (const t of T) { if (t.matched) continue; const v = iou(t.box, b); if (v > bi) { bi = v; best = t; } }
        if (best && bi >= this.o.iou) {
          best.matched = true; best.hits++; best.miss = 0;
          for (const k of ['x', 'y', 'w', 'h']) best.box[k] = 0.5 * best.box[k] + 0.5 * b[k];
          best.info = b;
        } else T.push({ id: this.nextId++, box: { x: b.x, y: b.y, w: b.w, h: b.h }, info: b, hits: 1, miss: 0, matched: true, alarmed: false, status: 'new' });
      }
      for (const t of T) if (!t.matched) t.miss++;
      this.tracks = T.filter(t => t.miss <= this.o.maxMiss);
      const alarms = [];
      for (const t of this.tracks) if (!t.alarmed && t.hits >= this.o.alarmHits && qualityOk) { t.alarmed = true; alarms.push(t); }
      return { tracks: this.tracks, alarms };
    }
  }
  return { analyze, Tracker, iou };
});

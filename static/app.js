'use strict';

let stream = null;
let inspectionId = null;
let lastAnalysis = null;
let liveScanRunning = false;
let liveRequestInFlight = false;
let liveTimer = null;
let liveFrameNumber = 0;
let trackerTimer = null;
let activeTrackers = [];
let lastLiveResult = null;
let latestFrameId = null;

const $ = id => document.getElementById(id);
const TRACK_WIDTH = 320;
const TRACK_SAMPLE_SIZE = 12;
const LIVE_RETRY_MS = 700;
const TRACK_INTERVAL_MS = 120;

async function api(url, opts = {}) {
  opts.headers = {
    ...(opts.headers || {}),
    'X-App-Access': localStorage.getItem('uv_access_code') || ''
  };
  const response = await fetch(url, opts);
  let data = {};
  try { data = await response.json(); } catch {}
  if (!response.ok) throw new Error(data.detail || data.error || `HTTP ${response.status}`);
  return data;
}

function setState(id, message) {
  const element = $(id);
  if (element) element.textContent = message;
}

function ensureLiveControls() {
  let button = $('startLiveScan');
  if (!button) {
    button = document.createElement('button');
    button.id = 'startLiveScan';
    button.className = 'live-scan-button';
    button.textContent = 'شروع اسکن زنده';
    button.disabled = true;
    $('capture').insertAdjacentElement('afterend', button);
  }
  button.addEventListener('click', toggleLiveScan);

  if (!$('liveScanState')) {
    const state = document.createElement('p');
    state.id = 'liveScanState';
    state.className = 'live-state muted';
    state.textContent = 'اسکن زنده هنوز شروع نشده است.';
    button.insertAdjacentElement('afterend', state);
  }
}

ensureLiveControls();

$('accessCode').value = localStorage.getItem('uv_access_code') || '';
$('saveAccess').onclick = () => {
  localStorage.setItem('uv_access_code', $('accessCode').value.trim());
  alert('کد دسترسی در این مرورگر ذخیره شد.');
};

async function refreshHealth() {
  try {
    const health = await api('/api/health');
    $('health').textContent = JSON.stringify(health, null, 2);
    $('net').textContent = 'اتصال برقرار';
    $('net').style.color = '#5bd6a0';
  } catch (error) {
    $('health').textContent = 'خطا: ' + error.message;
    $('net').textContent = 'عدم اتصال';
  }
}

$('newInspection').onclick = async () => {
  try {
    const data = await api('/api/inspections', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ label: $('inspectionLabel').value })
    });
    inspectionId = data.inspection_id;
    setState('inspectionState', 'بازرسی فعال: ' + inspectionId);
    $('capture').disabled = !stream;
    $('startLiveScan').disabled = !stream;
    refreshHistory();
  } catch (error) {
    alert('ایجاد بازرسی ناموفق: ' + error.message);
  }
};

$('mode').onchange = () => {
  $('uvNotice').hidden = $('mode').value !== 'UV365';
  clearLiveTrackers();
};
$('panel').onchange = clearLiveTrackers;

$('startCamera').onclick = async () => {
  try {
    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
      throw new Error('این مرورگر دسترسی دوربین را پشتیبانی نمی‌کند.');
    }
    stream = await navigator.mediaDevices.getUserMedia({
      video: {
        facingMode: { ideal: 'environment' },
        width: { ideal: 1280 },
        height: { ideal: 960 },
        frameRate: { ideal: 24, max: 30 }
      },
      audio: false
    });
    $('video').srcObject = stream;
    $('video').hidden = false;
    $('snapshot').hidden = true;
    $('cameraPlaceholder').hidden = true;
    $('startCamera').disabled = true;
    $('stopCamera').disabled = false;
    $('capture').disabled = !inspectionId;
    $('startLiveScan').disabled = !inspectionId;
    clearLiveTrackers();
    await $('video').play().catch(() => {});
    setState('liveScanState', 'دوربین آماده است. برای شروع تحلیل متناوب، «شروع اسکن زنده» را بزنید.');
  } catch (error) {
    stream = null;
    alert('دسترسی دوربین ممکن نشد. مجوز دوربین و HTTPS را بررسی کنید. ' + error.message);
  }
};

$('stopCamera').onclick = () => {
  stopLiveScan('دوربین خاموش شد.');
  if (stream) stream.getTracks().forEach(track => track.stop());
  stream = null;
  $('video').srcObject = null;
  $('snapshot').hidden = true;
  $('cameraPlaceholder').hidden = false;
  $('startCamera').disabled = false;
  $('stopCamera').disabled = true;
  $('capture').disabled = true;
  $('startLiveScan').disabled = true;
};

function captureVideoFrame(maxDimension = 1024) {
  const video = $('video');
  if (!video.videoWidth || !video.videoHeight) return null;
  const scale = Math.min(1, maxDimension / Math.max(video.videoWidth, video.videoHeight));
  const canvas = document.createElement('canvas');
  canvas.width = Math.max(1, Math.round(video.videoWidth * scale));
  canvas.height = Math.max(1, Math.round(video.videoHeight * scale));
  const context = canvas.getContext('2d', { alpha: false });
  context.drawImage(video, 0, 0, canvas.width, canvas.height);
  return canvas;
}

function canvasToBlob(canvas, quality = 0.76) {
  return new Promise(resolve => canvas.toBlob(resolve, 'image/jpeg', quality));
}

function drawManualBox(box) {
  const canvas = $('overlay');
  const snapshot = $('snapshot');
  const width = snapshot.naturalWidth;
  const height = snapshot.naturalHeight;
  if (!width || !height) {
    snapshot.onload = () => drawManualBox(box);
    return;
  }
  canvas.width = width;
  canvas.height = height;
  const context = canvas.getContext('2d');
  context.clearRect(0, 0, width, height);
  if (!box) return;
  context.strokeStyle = '#ff4242';
  context.lineWidth = Math.max(3, width / 300);
  context.strokeRect(
    box.x_min * width,
    box.y_min * height,
    (box.x_max - box.x_min) * width,
    (box.y_max - box.y_min) * height
  );
}

$('capture').onclick = async () => {
  if (!inspectionId || !stream) return;
  stopLiveScan('اسکن زنده برای ثبت دستی متوقف شد.');
  $('startLiveScan').disabled = true;
  const frameCanvas = captureVideoFrame(1600);
  if (!frameCanvas) {
    alert('دوربین هنوز آماده نیست');
    return;
  }
  const blob = await canvasToBlob(frameCanvas, 0.88);
  if (!blob) {
    $('startLiveScan').disabled = !stream || !inspectionId;
    alert('ساخت تصویر ناموفق بود');
    return;
  }
  $('snapshot').src = frameCanvas.toDataURL('image/jpeg', 0.9);
  $('snapshot').hidden = false;
  $('video').hidden = true;

  const form = new FormData();
  form.append('image', blob, 'capture.jpg');
  form.append('mode', $('mode').value);
  form.append('panel_code', $('panel').value);
  form.append('live_mode', 'false');

  $('capture').disabled = true;
  setState('analysisState', 'تصویر ارسال شد؛ در انتظار پاسخ مدل بینایی…');
  $('result').replaceChildren();
  try {
    const data = await api(`/api/inspections/${inspectionId}/analyze`, {
      method: 'POST',
      body: form
    });
    lastAnalysis = data;
    renderManualResult(data);
    refreshHistory();
  } catch (error) {
    setState('analysisState', 'تحلیل ناموفق: ' + error.message);
    alert('خطای تحلیل: ' + error.message);
  } finally {
    $('capture').disabled = !stream || !inspectionId;
  }
};

function addParagraph(parent, text, className = '') {
  if (!text) return;
  const paragraph = document.createElement('p');
  if (className) paragraph.className = className;
  paragraph.textContent = text;
  parent.append(paragraph);
}

function renderTextOnlyReview(parent, result) {
  const card = document.createElement('article');
  card.className = 'finding';
  const heading = document.createElement('h3');
  heading.textContent = 'توصیف متنی مدل، نیازمند بررسی کارشناس';
  card.append(heading);
  const rawText = result.raw_text_fa ||
    (result.findings && result.findings[0] && result.findings[0].observation_fa) ||
    result.overall_observation_fa;
  addParagraph(card, rawText);
  const finding = result.findings && result.findings[0];
  if (finding) {
    addParagraph(card, 'اقدام پیشنهادی: ' + finding.recommended_action_fa);
    addParagraph(card, 'محدودیت: ' + finding.limitations_fa, 'muted');
  }
  parent.append(card);
}

function renderManualResult(data) {
  const result = data.result || {};
  setState('analysisState', `تحلیل با ${data.provider} / ${data.model} | ${data.mode} | ${data.panel_code}`);
  $('video').hidden = true;
  $('snapshot').hidden = false;
  $('result').replaceChildren();
  if (result.response_type === 'text_only_review') {
    renderTextOnlyReview($('result'), result);
    return;
  }

  addParagraph($('result'), result.overall_observation_fa || result.overall_status);
  const findings = Array.isArray(result.findings) ? result.findings : [];
  if (!findings.length) {
    addParagraph(
      $('result'),
      result.overall_status === 'no_observation'
        ? 'در این فریم مورد قابل گزارش مشاهده نشد.'
        : 'کیفیت تصویر برای ارزیابی کافی نیست.',
      'muted'
    );
    return;
  }

  findings.forEach((finding, index) => {
    const card = document.createElement('article');
    card.className = 'finding';
    const heading = document.createElement('h3');
    heading.textContent = finding.title_fa;
    card.append(heading);
    const tag = document.createElement('span');
    tag.className = 'tag';
    tag.textContent = finding.visual_clarity;
    card.append(tag);
    addParagraph(card, finding.observation_fa);
    if (finding.possible_causes_fa && finding.possible_causes_fa.length) {
      addParagraph(card, 'علت‌های احتمالی: ' + finding.possible_causes_fa.join('، '));
    }
    addParagraph(card, 'اقدام پیشنهادی: ' + finding.recommended_action_fa);
    addParagraph(card, 'محدودیت: ' + finding.limitations_fa);

    if (data.analysis_id) {
      const actions = document.createElement('div');
      actions.className = 'decision';
      [
        ['confirmed', 'تأیید کارشناس', 'ok'],
        ['rejected', 'رد یافته', 'bad'],
        ['recheck', 'بررسی مجدد', 'secondary']
      ].forEach(([value, label, className]) => {
        const button = document.createElement('button');
        button.className = className;
        button.textContent = label;
        button.onclick = () => saveDecision(data.analysis_id, index, value);
        actions.append(button);
      });
      card.append(actions);
    }
    $('result').append(card);
    if (finding.bbox_norm) drawManualBox(finding.bbox_norm);
  });
}

function toggleLiveScan() {
  if (liveScanRunning) {
    stopLiveScan('اسکن زنده متوقف شد.');
  } else {
    startLiveScan();
  }
}

function startLiveScan() {
  if (!inspectionId || !stream) {
    alert('ابتدا دوربین را روشن و یک بازرسی ایجاد کنید.');
    return;
  }
  if (!$('video').videoWidth) {
    alert('دوربین هنوز آماده نشده است.');
    return;
  }
  liveScanRunning = true;
  $('startLiveScan').textContent = 'توقف اسکن زنده';
  $('startLiveScan').classList.add('is-running');
  $('capture').disabled = true;
  $('video').hidden = false;
  $('snapshot').hidden = true;
  $('cameraPlaceholder').hidden = true;
  $('result').replaceChildren();
  liveFrameNumber = 0;
  latestFrameId = null;
  clearLiveTrackers();
  startTrackerLoop();
  setState('liveScanState', 'اسکن زنده فعال است؛ فریم‌ها به‌صورت متوالی و بدون درخواست هم‌زمان تحلیل می‌شوند.');
  scanNextFrame();
}

function stopLiveScan(message = 'اسکن زنده متوقف شد.') {
  liveScanRunning = false;
  if (liveTimer) clearTimeout(liveTimer);
  liveTimer = null;
  if ($('startLiveScan')) {
    $('startLiveScan').textContent = 'شروع اسکن زنده';
    $('startLiveScan').classList.remove('is-running');
    $('startLiveScan').disabled = !stream || !inspectionId;
  }
  if ($('capture')) $('capture').disabled = !stream || !inspectionId;
  stopTrackerLoop();
  clearLiveTrackers();
  if ($('liveScanState')) setState('liveScanState', message);
}

function scheduleLiveScan(delayMs) {
  if (liveTimer) clearTimeout(liveTimer);
  liveTimer = setTimeout(() => {
    liveTimer = null;
    scanNextFrame();
  }, delayMs);
}

async function scanNextFrame() {
  if (!liveScanRunning || liveRequestInFlight) return;
  if (!stream || !$('video').videoWidth) {
    scheduleLiveScan(500);
    return;
  }

  const frameCanvas = captureVideoFrame(1024);
  if (!frameCanvas) {
    scheduleLiveScan(500);
    return;
  }
  const blob = await canvasToBlob(frameCanvas, 0.72);
  if (!blob || !liveScanRunning) {
    scheduleLiveScan(500);
    return;
  }

  liveRequestInFlight = true;
  liveFrameNumber += 1;
  const frameId = `${Date.now()}-${liveFrameNumber}`;
  latestFrameId = frameId;
  const startedAt = performance.now();
  const form = new FormData();
  form.append('image', blob, `live-${liveFrameNumber}.jpg`);
  form.append('mode', $('mode').value);
  form.append('panel_code', $('panel').value);
  form.append('live_mode', 'true');
  form.append('frame_id', frameId);

  setState('liveScanState', `در حال تحلیل فریم ${liveFrameNumber}… دوربین روشن می‌ماند.`);
  try {
    const data = await api(`/api/inspections/${inspectionId}/analyze`, {
      method: 'POST',
      body: form
    });
    if (!liveScanRunning || data.frame_id !== latestFrameId) return;

    const clientElapsed = Math.round(performance.now() - startedAt);
    lastLiveResult = data;
    renderLiveResult(data, clientElapsed);
    const findings = data.result && Array.isArray(data.result.findings) ? data.result.findings : [];
    const located = findings.filter(item => item && item.bbox_norm);
    if (located.length && data.result.response_type !== 'text_only_review') {
      const initialized = initializeLiveTrackers(frameCanvas, located);
      if (initialized) {
        setState('liveScanState', `فریم ${liveFrameNumber} تحلیل شد (${(clientElapsed / 1000).toFixed(1)} ثانیه). ناحیه‌های مکان‌یابی‌شده با ردیابی تصویری دنبال می‌شوند.`);
      } else {
        setState('liveScanState', `فریم ${liveFrameNumber} تحلیل شد، اما تطبیق ناحیه با تصویر جاری مطمئن نبود؛ مرزبندی پنهان ماند.`);
      }
    } else {
      clearLiveTrackers();
      if (data.result.response_type === 'text_only_review') {
        setState('liveScanState', `فریم ${liveFrameNumber} پاسخ متنی داشت؛ مدل مختصات ناحیه ارائه نکرد، بنابراین کادری رسم نشد.`);
      } else {
        setState('liveScanState', `فریم ${liveFrameNumber} تحلیل شد (${(clientElapsed / 1000).toFixed(1)} ثانیه). ناحیه قابل مرزبندی گزارش نشد.`);
      }
    }
  } catch (error) {
    if (liveScanRunning) {
      const waitMs = /QUOTA|429/.test(error.message) ? 5000 : 1800;
      setState('liveScanState', `خطای تحلیل فریم ${liveFrameNumber}: ${error.message}. تلاش بعدی پس از مکث انجام می‌شود.`);
      scheduleLiveScan(waitMs);
      return;
    }
  } finally {
    liveRequestInFlight = false;
  }

  if (liveScanRunning && !liveTimer) scheduleLiveScan(LIVE_RETRY_MS);
}

function renderLiveResult(data, clientElapsed) {
  const result = data.result || {};
  setState(
    'analysisState',
    `Live Scan | ${data.provider} / ${data.model} | ${data.mode} | ${data.panel_code} | فریم ${data.frame_id || '-'} | ${clientElapsed} ms`
  );
  $('result').replaceChildren();

  if (result.response_type === 'text_only_review') {
    renderTextOnlyReview($('result'), result);
    addParagraph($('result'), 'این پاسخ متن آزاد است و برای آن مرزبندی مکانی ساخته نشده است.', 'muted');
    return;
  }

  if (result.overall_observation_fa) {
    addParagraph($('result'), result.overall_observation_fa);
  }
  const findings = Array.isArray(result.findings) ? result.findings : [];
  if (!findings.length) {
    addParagraph(
      $('result'),
      result.overall_status === 'no_observation'
        ? 'در این فریم ناهنجاری قابل گزارش مشاهده نشد.'
        : 'کیفیت این فریم برای ارزیابی کافی نیست.',
      'muted'
    );
    return;
  }

  findings.forEach(finding => {
    const card = document.createElement('article');
    card.className = 'finding live-finding';
    const heading = document.createElement('h3');
    heading.textContent = finding.title_fa || 'ناحیه قابل بررسی';
    card.append(heading);
    const tag = document.createElement('span');
    tag.className = 'tag';
    tag.textContent = finding.visual_clarity || 'نامشخص';
    card.append(tag);
    addParagraph(card, finding.observation_fa);
    addParagraph(
      card,
      finding.bbox_norm
        ? 'مختصات ناحیه از مدل دریافت شد؛ کادر فقط در صورت تطبیق قابل اعتماد تصویر نمایش داده می‌شود.'
        : 'مدل مختصات ناحیه را مشخص نکرد؛ بنابراین مرزبندی روی تصویر انجام نمی‌شود.',
      'muted'
    );
    $('result').append(card);
  });
}

function grayFrameFromCanvas(sourceCanvas) {
  const width = TRACK_WIDTH;
  const height = Math.max(1, Math.round(TRACK_WIDTH * sourceCanvas.height / sourceCanvas.width));
  const canvas = document.createElement('canvas');
  canvas.width = width;
  canvas.height = height;
  const context = canvas.getContext('2d', { willReadFrequently: true });
  context.drawImage(sourceCanvas, 0, 0, width, height);
  const rgba = context.getImageData(0, 0, width, height).data;
  const gray = new Uint8Array(width * height);
  for (let i = 0, j = 0; i < rgba.length; i += 4, j += 1) {
    gray[j] = Math.round(0.299 * rgba[i] + 0.587 * rgba[i + 1] + 0.114 * rgba[i + 2]);
  }
  return { gray, width, height };
}

function normalizeSamples(samples) {
  let mean = 0;
  for (const value of samples) mean += value;
  mean /= samples.length;
  let variance = 0;
  for (const value of samples) variance += (value - mean) * (value - mean);
  const deviation = Math.sqrt(variance / samples.length);
  if (deviation < 4) return null;
  const normalized = new Float32Array(samples.length);
  for (let i = 0; i < samples.length; i += 1) normalized[i] = (samples[i] - mean) / deviation;
  return normalized;
}

function samplePatch(gray, frameWidth, x, y, patchWidth, patchHeight) {
  const values = new Float32Array(TRACK_SAMPLE_SIZE * TRACK_SAMPLE_SIZE);
  let k = 0;
  for (let sy = 0; sy < TRACK_SAMPLE_SIZE; sy += 1) {
    const py = y + Math.min(patchHeight - 1, Math.floor((sy + 0.5) * patchHeight / TRACK_SAMPLE_SIZE));
    for (let sx = 0; sx < TRACK_SAMPLE_SIZE; sx += 1) {
      const px = x + Math.min(patchWidth - 1, Math.floor((sx + 0.5) * patchWidth / TRACK_SAMPLE_SIZE));
      values[k++] = gray[py * frameWidth + px];
    }
  }
  return values;
}

function matchPatch(frame, tracker, search, step) {
  const maxX = frame.width - tracker.patchWidth;
  const maxY = frame.height - tracker.patchHeight;
  const startX = Math.max(0, Math.floor(search.minX));
  const startY = Math.max(0, Math.floor(search.minY));
  const endX = Math.min(maxX, Math.floor(search.maxX));
  const endY = Math.min(maxY, Math.floor(search.maxY));
  const sampleCount = TRACK_SAMPLE_SIZE * TRACK_SAMPLE_SIZE;
  const candidate = new Float32Array(sampleCount);
  let best = { score: -1, x: -1, y: -1 };

  for (let y = startY; y <= endY; y += step) {
    for (let x = startX; x <= endX; x += step) {
      let mean = 0;
      let k = 0;
      for (let sy = 0; sy < TRACK_SAMPLE_SIZE; sy += 1) {
        const py = y + Math.min(tracker.patchHeight - 1, Math.floor((sy + 0.5) * tracker.patchHeight / TRACK_SAMPLE_SIZE));
        for (let sx = 0; sx < TRACK_SAMPLE_SIZE; sx += 1) {
          const px = x + Math.min(tracker.patchWidth - 1, Math.floor((sx + 0.5) * tracker.patchWidth / TRACK_SAMPLE_SIZE));
          const value = frame.gray[py * frame.width + px];
          candidate[k++] = value;
          mean += value;
        }
      }
      mean /= sampleCount;
      let variance = 0;
      for (let i = 0; i < sampleCount; i += 1) {
        const centered = candidate[i] - mean;
        variance += centered * centered;
      }
      const deviation = Math.sqrt(variance / sampleCount);
      if (deviation < 4) continue;
      let correlation = 0;
      for (let i = 0; i < sampleCount; i += 1) {
        correlation += ((candidate[i] - mean) / deviation) * tracker.template[i];
      }
      correlation /= sampleCount;
      if (correlation > best.score) best = { score: correlation, x, y };
    }
  }
  return best;
}

function initializeLiveTrackers(referenceCanvas, findings) {
  const reference = grayFrameFromCanvas(referenceCanvas);
  const currentCanvas = captureVideoFrame(1024);
  if (!currentCanvas) return false;
  const current = grayFrameFromCanvas(currentCanvas);
  const created = [];

  for (const finding of findings.slice(0, 2)) {
    const box = finding.bbox_norm;
    if (!box) continue;
    const bx = box.x_min * reference.width;
    const by = box.y_min * reference.height;
    const bw = (box.x_max - box.x_min) * reference.width;
    const bh = (box.y_max - box.y_min) * reference.height;
    if (bw < 2 || bh < 2) continue;

    const patchWidth = Math.min(80, Math.max(18, Math.round(bw * 1.7)));
    const patchHeight = Math.min(80, Math.max(18, Math.round(bh * 1.7)));
    const centerX = bx + bw / 2;
    const centerY = by + bh / 2;
    const patchX = Math.max(0, Math.min(reference.width - patchWidth, Math.round(centerX - patchWidth / 2)));
    const patchY = Math.max(0, Math.min(reference.height - patchHeight, Math.round(centerY - patchHeight / 2)));
    const template = normalizeSamples(samplePatch(
      reference.gray, reference.width, patchX, patchY, patchWidth, patchHeight
    ));
    if (!template) continue;

    const tracker = {
      template,
      patchWidth,
      patchHeight,
      offsetX: bx - patchX,
      offsetY: by - patchY,
      boxWidth: bw,
      boxHeight: bh,
      x: patchX,
      y: patchY,
      score: 0,
      misses: 0,
      label: finding.title_fa || 'ناحیه مشکوک'
    };
    const match = matchPatch(current, tracker, {
      minX: 0, minY: 0, maxX: current.width - patchWidth, maxY: current.height - patchHeight
    }, 2);
    if (match.score >= 0.72) {
      tracker.x = match.x;
      tracker.y = match.y;
      tracker.score = match.score;
      created.push(tracker);
    }
  }

  activeTrackers = created;
  drawLiveOverlay();
  return created.length > 0;
}

function startTrackerLoop() {
  if (trackerTimer) clearInterval(trackerTimer);
  trackerTimer = setInterval(updateLiveTrackers, TRACK_INTERVAL_MS);
}

function stopTrackerLoop() {
  if (trackerTimer) clearInterval(trackerTimer);
  trackerTimer = null;
}

function updateLiveTrackers() {
  if (!liveScanRunning || !activeTrackers.length || !$('video').videoWidth) {
    drawLiveOverlay();
    return;
  }
  const currentCanvas = captureVideoFrame(TRACK_WIDTH);
  if (!currentCanvas) return;
  const current = grayFrameFromCanvas(currentCanvas);

  activeTrackers = activeTrackers.filter(tracker => {
    const radius = 26;
    const match = matchPatch(current, tracker, {
      minX: tracker.x - radius,
      minY: tracker.y - radius,
      maxX: tracker.x + radius,
      maxY: tracker.y + radius
    }, 2);
    if (match.score < 0.66) {
      tracker.misses += 1;
      return tracker.misses < 4;
    }
    tracker.x = match.x;
    tracker.y = match.y;
    tracker.score = match.score;
    tracker.misses = 0;
    return true;
  });
  drawLiveOverlay();
}

function drawLiveOverlay() {
  const video = $('video');
  const canvas = $('overlay');
  if (!video.videoWidth || !video.videoHeight) return;
  if (canvas.width !== video.videoWidth || canvas.height !== video.videoHeight) {
    canvas.width = video.videoWidth;
    canvas.height = video.videoHeight;
  }
  const context = canvas.getContext('2d');
  context.clearRect(0, 0, canvas.width, canvas.height);
  if (!liveScanRunning || !activeTrackers.length) return;

  activeTrackers.forEach((tracker, index) => {
    const scaleX = canvas.width / TRACK_WIDTH;
    const scaleY = canvas.height / Math.max(1, Math.round(TRACK_WIDTH * video.videoHeight / video.videoWidth));
    const x = (tracker.x + tracker.offsetX) * scaleX;
    const y = (tracker.y + tracker.offsetY) * scaleY;
    const width = tracker.boxWidth * scaleX;
    const height = tracker.boxHeight * scaleY;
    context.lineWidth = Math.max(3, canvas.width / 360);
    context.strokeStyle = index === 0 ? '#ff3f50' : '#ffc247';
    context.fillStyle = index === 0 ? 'rgba(255,63,80,0.14)' : 'rgba(255,194,71,0.14)';
    context.fillRect(x, y, width, height);
    context.strokeRect(x, y, width, height);
    const label = `${tracker.label} | تطبیق ${(tracker.score * 100).toFixed(0)}٪`;
    context.font = `${Math.max(13, canvas.width / 55)}px Tahoma, Arial`;
    const labelWidth = Math.min(canvas.width - x, context.measureText(label).width + 14);
    const labelY = Math.max(0, y - 30);
    context.fillStyle = index === 0 ? '#b62535' : '#93620c';
    context.fillRect(x, labelY, labelWidth, 27);
    context.fillStyle = '#ffffff';
    context.fillText(label, x + 7, labelY + 19, Math.max(20, labelWidth - 10));
  });
}

function clearLiveTrackers() {
  activeTrackers = [];
  const canvas = $('overlay');
  if (canvas) {
    const context = canvas.getContext('2d');
    context.clearRect(0, 0, canvas.width, canvas.height);
  }
}

async function saveDecision(analysisId, index, decision) {
  try {
    await api(`/api/analyses/${analysisId}/decisions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ finding_index: index, decision })
    });
    alert('تصمیم کارشناس ثبت شد.');
  } catch (error) {
    alert('ثبت تصمیم ناموفق: ' + error.message);
  }
}

$('refreshHistory').onclick = refreshHistory;

async function refreshHistory() {
  if (!inspectionId) return;
  try {
    const rows = await api(`/api/inspections/${inspectionId}/history`);
    $('history').replaceChildren();
    rows.forEach(row => {
      const paragraph = document.createElement('p');
      paragraph.className = 'muted';
      paragraph.textContent =
        `${new Date(row.created_at).toLocaleString('fa-IR')} | ${row.mode} | ${row.panel_code} | ${row.result.overall_status}`;
      $('history').append(paragraph);
    });
  } catch (error) {
    $('history').textContent = error.message;
  }
}

if ('serviceWorker' in navigator) {
  window.addEventListener('load', () => {
    navigator.serviceWorker.register('/sw.js').catch(() => {});
  });
}

refreshHealth();

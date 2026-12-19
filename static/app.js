let stream = null, inspectionId = null, lastAnalysis = null;
const $ = id => document.getElementById(id);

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
  $(id).textContent = message;
}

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
    refreshHistory();
  } catch (error) {
    alert('ایجاد بازرسی ناموفق: ' + error.message);
  }
};

$('mode').onchange = () => {
  $('uvNotice').hidden = $('mode').value !== 'UV365';
};

$('startCamera').onclick = async () => {
  try {
    stream = await navigator.mediaDevices.getUserMedia({
      video: {
        facingMode: { ideal: 'environment' },
        width: { ideal: 1280 },
        height: { ideal: 960 }
      },
      audio: false
    });
    $('video').srcObject = stream;
    $('video').hidden = false;
    $('snapshot').hidden = true;
    $('overlay').getContext('2d').clearRect(0, 0, $('overlay').width, $('overlay').height);
    $('cameraPlaceholder').hidden = true;
    $('startCamera').disabled = true;
    $('stopCamera').disabled = false;
    $('capture').disabled = !inspectionId;
  } catch (error) {
    alert('دسترسی دوربین ممکن نشد. مجوز دوربین و HTTPS را بررسی کنید. ' + error.message);
  }
};

$('stopCamera').onclick = () => {
  if (stream) stream.getTracks().forEach(track => track.stop());
  stream = null;
  $('video').srcObject = null;
  $('snapshot').hidden = true;
  $('cameraPlaceholder').hidden = false;
  $('startCamera').disabled = false;
  $('stopCamera').disabled = true;
  $('capture').disabled = true;
};

function drawBox(box) {
  const canvas = $('overlay');
  const snapshot = $('snapshot');
  const width = snapshot.naturalWidth;
  const height = snapshot.naturalHeight;
  if (!width || !height) {
    snapshot.onload = () => drawBox(box);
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
  const video = $('video');
  if (!video.videoWidth) {
    alert('دوربین هنوز آماده نیست');
    return;
  }

  const canvas = document.createElement('canvas');
  const scale = Math.min(1, 1600 / Math.max(video.videoWidth, video.videoHeight));
  canvas.width = Math.round(video.videoWidth * scale);
  canvas.height = Math.round(video.videoHeight * scale);
  canvas.getContext('2d').drawImage(video, 0, 0, canvas.width, canvas.height);

  const blob = await new Promise(resolve => canvas.toBlob(resolve, 'image/jpeg', 0.88));
  $('snapshot').src = canvas.toDataURL('image/jpeg', 0.9);
  $('snapshot').hidden = false;
  $('video').hidden = true;

  if (!blob) {
    alert('ساخت تصویر ناموفق بود');
    return;
  }

  const form = new FormData();
  form.append('image', blob, 'capture.jpg');
  form.append('mode', $('mode').value);
  form.append('panel_code', $('panel').value);

  $('capture').disabled = true;
  setState('analysisState', 'تصویر ارسال شد؛ در انتظار پاسخ مدل بینایی…');
  $('result').replaceChildren();

  try {
    const data = await api(`/api/inspections/${inspectionId}/analyze`, {
      method: 'POST',
      body: form
    });
    lastAnalysis = data;
    renderResult(data);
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

function renderTextOnlyReview(data, result) {
  const card = document.createElement('article');
  card.className = 'finding';

  const heading = document.createElement('h3');
  heading.textContent = 'توصیف متنی مدل، نیازمند بررسی کارشناس';
  card.append(heading);

  const tag = document.createElement('span');
  tag.className = 'tag';
  tag.textContent = 'نیازمند بررسی';
  card.append(tag);

  // Render the model's text once only. Do not repeat it as summary + finding.
  const rawText = result.raw_text_fa ||
    (result.findings && result.findings[0] && result.findings[0].observation_fa) ||
    result.overall_observation_fa;
  addParagraph(card, rawText);

  const finding = result.findings && result.findings[0];
  if (finding) {
    addParagraph(card, 'اقدام پیشنهادی: ' + finding.recommended_action_fa);
    addParagraph(card, 'محدودیت: ' + finding.limitations_fa, 'muted');
  }

  $('result').append(card);
}

function renderResult(data) {
  const result = data.result || {};
  setState(
    'analysisState',
    `تحلیل با ${data.provider} / ${data.model} | ${data.mode} | ${data.panel_code}`
  );
  $('result').replaceChildren();

  if (result.response_type === 'text_only_review') {
    renderTextOnlyReview(data, result);
    return;
  }

  addParagraph($('result'), result.overall_observation_fa || result.overall_status);

  const findings = Array.isArray(result.findings) ? result.findings : [];
  if (!findings.length) {
    const message = result.overall_status === 'no_observation'
      ? 'در این فریم مورد قابل گزارش مشاهده نشد.'
      : 'کیفیت تصویر برای ارزیابی کافی نیست.';
    addParagraph($('result'), message, 'muted');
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
    $('result').append(card);

    if (finding.bbox_norm) drawBox(finding.bbox_norm);
  });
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

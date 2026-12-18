# سند سطح ۳: مشخصات پیاده‌سازی PWA و سرور هوشرنگ

نسخه سند: 1.0.0  
وضعیت: مبنای پیاده‌سازی MVP آزمایشی  
تاریخ: 2026-12-18

## 1. محدوده تحویل

این نسخه یک وب‌اپ PWA فارسی و یک Backend مبتنی بر FastAPI است. PWA و API از یک دامنه و یک سرویس اجرا می‌شوند تا تنظیم CORS و انتشار رایگان ساده باشد. PWA با `getUserMedia` دوربین اصلی گوشی Android را باز می‌کند، فریم را JPEG می‌سازد و برای تحلیل می‌فرستد. سرور تصویر را به Cloudflare Workers AI (یا در حالت جایگزین به Gemini API) می‌فرستد و پاسخ ساختاریافته را ذخیره می‌کند.

موارد خارج از محدوده: تشخیص قطعی رنگ‌شدگی/OEM، اندازه‌گیری ضخامت رنگ، تشخیص شیمیایی پوشش، ردیابی عیب در حرکت، تشخیص خودکار روشن بودن چراغ UV، حساب‌های کاربری چندنقشی، پرداخت و استقرار تولیدی.

## 2. فناوری‌های تثبیت‌شده

- Frontend: HTML5، CSS، JavaScript بدون فریم‌ورک، PWA Manifest و Service Worker.
- Camera: `navigator.mediaDevices.getUserMedia`، `HTMLVideoElement` و `HTMLCanvasElement`.
- Backend: Python 3.11+، FastAPI، Uvicorn.
- Database: SQLite در نسخه تست؛ PostgreSQL برای نسخه ماندگار بعدی.
- Image validation: Pillow.
- HTTP client: HTTPX async.
- LLM پیش‌فرض: Cloudflare Workers AI با مدل بینایی `@cf/meta/llama-3.2-11b-vision-instruct`؛ Provider جایگزین: Gemini Developer API از طریق Interactions API.
- Hosting: Render Free برای تست؛ بدون تضمین ماندگاری داده یا uptime.

## 3. ساختار سورس

```text
uv-paint-pwa/
  app/
    __init__.py
    main.py
  static/
    index.html
    style.css
    app.js
    manifest.webmanifest
    sw.js
    icon.svg
    icon-192.png
    icon-512.png
  tests/
    test_api.py
  requirements.txt
  pytest.ini
  render.yaml
  README_FA.md
  IMPLEMENTATION_SPEC_FA.md
```

### 3.1 `app/main.py`

مالک API، اعتبارسنجی ورودی، فراخوانی LLM، ذخیره داده و سرو فایل‌های PWA است.

توابع و مسئولیت‌ها:
- `db()`: اتصال SQLite، فعال‌سازی Foreign Key و ایجاد جدول‌ها در صورت نبود.
- `now()`: تولید timestamp با timezone UTC.
- `startup()`: آماده‌سازی دیتابیس هنگام راه‌اندازی.
- `health()`: پاسخ زنده بودن API، provider و وضعیت وجود کلید.
- `config()`: ارائه تنظیمات مجاز رابط.
- `create_inspection(payload)`: ساخت بازرسی.
- `list_inspections()`: فهرست حداکثر ۵۰ بازرسی اخیر.
- `analyze(...)`: اعتبارسنجی فایل، اجرای Provider، اعتبارسنجی یافته‌ها و ذخیره تحلیل.
- `save_decision(...)`: ثبت تصمیم کارشناس برای index یافته.
- `history(inspection_id)`: تاریخچه تحلیل‌های یک بازرسی.
- `index()`, `manifest()`, `sw()`, `assets()`: ارائه PWA.
- `access_code_guard`: در صورت تنظیم `APP_ACCESS_CODE`، حفاظت از مسیرهای تغییر‌دهنده داده با هدر `X-App-Access`.

### 3.2 قراردادهای API

| Method | Path | ورودی | پاسخ موفق |
|---|---|---|---|
| GET | `/api/health` | ندارد | وضعیت، Provider، مدل، تنظیم بودن کلید |
| GET | `/api/config` | ندارد | حالت‌ها، پنل‌ها، محدودیت حجم |
| POST | `/api/inspections` | JSON: `label` | `inspection_id`, `status` |
| GET | `/api/inspections` | ندارد | آرایه بازرسی‌ها |
| POST | `/api/inspections/{id}/analyze` | Multipart: `image`, `mode`, `panel_code` | شناسه تحلیل و نتیجه LLM |
| POST | `/api/analyses/{id}/decisions` | JSON: `finding_index`, `decision`, `comment?` | شناسه تصمیم و status |
| GET | `/api/inspections/{id}/history` | ندارد | تاریخچه تحلیل‌ها |

مقادیر مجاز `mode`: `RGB`, `UV365`.  
مقادیر مجاز تصمیم: `confirmed`, `rejected`, `recheck`.  
مقادیر مجاز پنل: `hood`, `roof`, `trunk`, `front_left_fender`, `front_right_fender`, `rear_left_fender`, `rear_right_fender`, `front_left_door`, `front_right_door`, `rear_left_door`, `rear_right_door`, `front_bumper`, `rear_bumper`, `other`.

### 3.3 خطاهای API

- 401: کد دسترسی ارائه نشده یا نادرست است.
- 404: بازرسی یا تحلیل پیدا نشد.
- 413: فایل بزرگ‌تر از `MAX_IMAGE_BYTES`.
- 415: محتوای فایل تصویر معتبر نیست.
- 422: mode، panel یا decision نامعتبر؛ ابعاد تصویر کمتر از حداقل.
- 429: سهمیه Provider تمام شده است.
- 502: خطای Provider یا خروجی مدل غیرقابل‌خواندن.
- 503: اعتبارنامه Provider تنظیم نشده یا Provider نامعتبر است.
- 504: Timeout یا خطای شبکه در فراخوانی مدل.

## 4. قرارداد داده

### `inspections`
- `id TEXT PRIMARY KEY`: UUID.
- `label TEXT`: عنوان نمایشی.
- `status TEXT`: در این نسخه `active`.
- `created_at TEXT`: UTC ISO-8601.

### `analyses`
- `id TEXT PRIMARY KEY`: UUID.
- `inspection_id TEXT`: کلید خارجی به inspections.
- `mode TEXT`: RGB یا UV365.
- `panel_code TEXT`: کد پنل.
- `image_sha256 TEXT`: هش فایل ورودی؛ تصویر خام نگهداری نمی‌شود.
- `provider TEXT`, `model TEXT`: منشأ تحلیل.
- `result_json TEXT`: پاسخ ساختاریافته LLM.
- `created_at TEXT`: UTC ISO-8601.

### `decisions`
- `id TEXT PRIMARY KEY`: UUID.
- `analysis_id TEXT`: کلید خارجی به analyses.
- `finding_index INTEGER`: شماره یافته در آرایه نتیجه.
- `decision TEXT`: confirmed/rejected/recheck.
- `comment TEXT`: توضیح اختیاری.
- `created_at TEXT`: زمان ثبت.

## 5. قرارداد خروجی LLM

ریشه JSON:
- `overall_status`: `findings_available | no_observation | insufficient_image`.
- `image_quality`: `acceptable | limited | unsuitable`.
- `overall_observation_fa`: شرح کلی فارسی.
- `findings`: آرایه حداکثر ۳ یافته.

هر یافته:
- `category`: یکی از دسته‌های ثابت تعریف‌شده در `SCHEMA`.
- `title_fa`, `observation_fa`: عنوان و مشاهده.
- `possible_causes_fa`: آرایه علت‌های احتمالی، نه تشخیص قطعی.
- `visual_clarity`: clear/ambiguous/weak.
- `bbox_norm`: کادر نرمال‌شده ۰ تا ۱ یا null.
- `recommended_action_fa`: اقدام بعدی.
- `limitations_fa`: محدودیت تفسیر.

برای RGB فقط شواهد ظاهری نور معمولی توصیف می‌شود. برای UV365 فقط الگوی فلورسانس قابل مشاهده توصیف می‌شود. مدل حق ندارد OEM، رنگ‌شدگی قطعی، ضخامت رنگ یا ترکیب شیمیایی را از یک عکس استنتاج کند.

## 6. ماژول‌های Frontend

### `index.html`
صفحه واحد با بخش‌های دسترسی آزمایشی، ایجاد بازرسی، تنظیم نور و پنل، دوربین، نتیجه تحلیل، تاریخچه و سلامت سرویس.

### `app.js`
- `api(url, opts)`: wrapper درخواست‌های HTTP؛ هدر کد دسترسی را اضافه می‌کند.
- `refreshHealth()`: وضعیت سرور.
- `newInspection` handler: ایجاد بازرسی و ذخیره شناسه جاری در حافظه صفحه.
- `startCamera` handler: درخواست دوربین پشت با `facingMode: environment`.
- `stopCamera` handler: توقف تمام MediaStream tracks.
- `capture` handler: رسم فریم روی canvas، تولید JPEG، ساخت FormData و ارسال به endpoint تحلیل.
- `drawBox(bbox)`: ترسیم Bounding Box روی snapshot همان فریم، نه روی جریان زنده.
- `renderResult(data)`: نمایش یافته‌ها با `textContent` برای جلوگیری از تزریق HTML.
- `saveDecision(id,index,decision)`: ثبت تصمیم کارشناس.
- `refreshHistory()`: بارگذاری تاریخچه.
- Service Worker registration: نصب و cache فایل‌های static.

### قواعد دوربین
- فقط HTTPS یا localhost مجاز است.
- صدای دوربین فعال نمی‌شود.
- تصویر ارسالی از فریم فعلی با JPEG quality 0.88 ساخته می‌شود.
- ضلع بلند تصویر به حداکثر ۱۶۰۰ پیکسل محدود می‌شود.
- بعد از پاسخ، تصویر تحلیل‌شده به‌صورت snapshot ثابت نمایش داده می‌شود و کادر مدل روی همان تصویر ترسیم می‌شود.
- تغییر پنل و حالت نور قبل از Capture اعمال می‌شود.
- اپلیکیشن وضعیت فیزیکی روشن بودن UV را نمی‌خواند؛ کاربر مسئول روشن کردن چراغ است.

## 7. PWA و نصب

- `manifest.webmanifest`: نام فارسی، RTL، نمایش standalone و آیکون 192/512.
- `sw.js`: cache-first برای فایل‌های استاتیک؛ درخواست‌های `/api/` هرگز cache نمی‌شوند.
- نصب Android: بازکردن URL HTTPS در Chrome، منوی سه‌نقطه، Install app یا Add to Home screen.
- مجوز دوربین در اولین استفاده توسط مرورگر درخواست می‌شود.

## 8. تنظیمات محیطی

| متغیر | پیش‌فرض | شرح |
|---|---|---|
| `AI_PROVIDER` | cloudflare | `cloudflare`، `gemini` یا `demo` |
| `CLOUDFLARE_ACCOUNT_ID` | خالی | Account ID حساب Cloudflare |
| `CLOUDFLARE_API_TOKEN` | خالی | Token دسترسی Workers AI |
| `CLOUDFLARE_MODEL` | `@cf/meta/llama-3.2-11b-vision-instruct` | مدل بینایی Cloudflare |
| `GEMINI_API_KEY` | خالی | کلید خصوصی Gemini API برای Provider جایگزین |
| `GEMINI_MODEL` | gemini-3.5-flash-lite | مدل قابل تنظیم |
| `DATABASE_PATH` | `./data.sqlite3` | مسیر SQLite |
| `MAX_IMAGE_BYTES` | 5242880 | حداکثر ۵ MiB |
| `APP_ACCESS_CODE` | خالی | رمز مشترک برای محافظت از endpointهای بازرسی |
| `CORS_ORIGINS` | `*` | فهرست Originهای مجاز، جداشده با کاما |

در استقرار عمومی، `APP_ACCESS_CODE` باید حتماً تنظیم شود. کد دسترسی صرفاً محافظ سبک آزمایشی است و جایگزین احراز هویت کاربرمحور، rate limit و مجوزدهی چندمستاجری نیست.

## 9. الگوریتم تحلیل سمت سرور

1. بررسی mode و panel.
2. خواندن حداکثر ۵ MiB + یک بایت برای تشخیص فایل بزرگ.
3. Decode و verify تصویر با Pillow.
4. کنترل حداقل ابعاد 320×240.
5. بررسی وجود بازرسی فعال.
6. ساخت Prompt مستقل بر اساس RGB یا UV365.
7. ارسال تصویر base64 و Prompt به `POST /v1beta/interactions` با `response_format` از نوع JSON Schema و `store=false`.
8. بررسی HTTP status و parsing JSON.
9. کنترل تعداد یافته‌ها و پاک‌سازی bbox خارج از محدوده.
10. ذخیره نتیجه، provider، model، هش تصویر و زمان.
11. بازگرداندن نتیجه به PWA.

این نسخه تحلیل را در همان درخواست HTTP انجام می‌دهد تا روی پلن رایگان بدون Worker مجزا قابل اجرا باشد. برای تولید باید به صف Job و Worker مستقل منتقل شود.

**قید منطقه‌ای Gemini:** طبق شرایط رسمی Google، اگر API Client در اختیار کاربران EEA، سوئیس یا بریتانیا قرار می‌گیرد، فقط Paid Services مجاز است؛ سهمیه رایگان برای عرضه اپ به کاربران این مناطق گزینه مجاز نیست. در مناطق دیگر نیز باید شرایط و صلاحیت Free Tier بررسی شود. Provider پیش‌فرض این تحویل Cloudflare Workers AI است که برای Workers Free سهمیه ۱۰٬۰۰۰ Neurons در روز دارد؛ مدل Llama 3.2 11B Vision از ورودی تصویر پشتیبانی می‌کند و پیش از اولین استفاده باید مجوز Meta پذیرفته شود. برای Free Tier، در صورت شمول شرایط Unpaid Services، داده ارسالی و خروجی می‌تواند برای بهبود خدمات استفاده شود و بازبین انسانی ممکن است آن را پردازش کند؛ از داده شخصی، محرمانه، پلاک و تصاویر مشتری استفاده نشود. در EEA شرایط پردازش داده Paid برای همه خدمات از جمله سهمیه رایگان اعمال می‌شود، اما این موضوع محدودیت عرضه API Client را به سهمیه رایگان برنمی‌دارد.

## 10. آزمون‌ها و معیار پذیرش

### Backend
- health endpoint باید 200 و status=ok بدهد.
- ایجاد بازرسی باید UUID برگرداند.
- Demo باید نتیجه ساختاریافته قابل نمایش بدهد و صرفاً برای آزمون UI باشد.
- تصویر نامعتبر باید 415 بدهد.
- mode نامعتبر باید 422 بدهد.
- بازرسی ناشناخته باید 404 بدهد.
- ثبت تصمیم باید رکورد ایجاد کند.
- history باید تحلیل ثبت‌شده را بازگرداند.
- اگر APP_ACCESS_CODE تنظیم شده باشد، endpointهای تغییردهنده داده بدون هدر صحیح باید 401 بدهند.

### Frontend
- فایل JavaScript باید با `node --check static/app.js` از نظر syntax معتبر باشد.
- صفحه اصلی، manifest و service worker باید 200 بدهند.
- روی Android واقعی باید مجوز دوربین، دوربین پشت، گرفتن snapshot، ارسال و نمایش نتیجه بررسی شود.

### AI Provider
آزمون واقعی Cloudflare یا Gemini فقط پس از قراردادن اعتبارنامه معتبر و پذیرش شرایط Provider قابل انجام است. در این محیط اعتبارنامه Cloudflare و Gemini وجود ندارد؛ بنابراین اتصال واقعی سرویس‌دهنده، سهمیه حساب و کیفیت تشخیص تصویری به‌عنوان آزمون انجام‌نشده ثبت می‌شود. Interactions API رابط توصیه‌شده فعلی Gemini است؛ نمونه رسمی آن ورودی تصویر را به‌صورت `type=image` و `mime_type` می‌پذیرد و خروجی متنی را در گام `model_output` برمی‌گرداند. تست Demo، آزمون اتصال LLM محسوب نمی‌شود.

## 11. استقرار رایگان آزمایشی

Render Free Web Service را از GitHub متصل کنید. Build:
`pip install -r requirements.txt`

Start:
`uvicorn app.main:app --host 0.0.0.0 --port $PORT`

Environment:
- `AI_PROVIDER=gemini`
- `GEMINI_API_KEY=<secret>`
- `GEMINI_MODEL=gemini-3.5-flash-lite`
- `APP_ACCESS_CODE=<long-random-secret>`
- `DATABASE_PATH=/tmp/uvpaint.sqlite3`

این استقرار برای تست است. Render Free پس از ۱۵ دقیقه بی‌درخواستی sleep می‌کند و فایل‌سیستم محلی آن ماندگار نیست. بنابراین SQLite و تاریخچه ممکن است با restart یا spin-down از دست بروند. Free Postgres Render نیز ۳۰ روزه است. این سرویس برای داده واقعی مشتری و استفاده تجاری مناسب نیست.

## 12. بدهی فنی و کارهای الزامی قبل از Production

1. مهاجرت SQLite به PostgreSQL پایدار با backup.
2. احراز هویت واقعی، مدیریت کاربران و مالکیت داده.
3. Rate limiting و سقف مصرف API به تفکیک دستگاه.
4. صف durable و Worker مستقل.
5. ثبت audit trail و idempotency key.
6. رمزنگاری داده حساس و سیاست نگهداری/حذف.
7. آزمون Android روی گوشی‌های مرجع و مرورگرهای واقعی.
8. آزمون دقت LLM با مجموعه تصاویر برچسب‌خورده واقعی RGB/UV365.
9. آزمون صحت bbox و خطای تصویر/preview.
10. بررسی شرایط دسترسی، حریم خصوصی و مجاز بودن استفاده از Gemini API در محل بهره‌برداری.
11. افزودن نمایش و دانلود فریم تحلیل‌شده با کادر و گزارش بازرسی.
12. تفکیک کامل داده‌های Demo از داده‌های واقعی.

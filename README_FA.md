# هوشرنگ PWA + FastAPI (نسخه آزمایشی)

## معماری و فایل‌ها
- `app/main.py`: API، اعتبارسنجی تصویر، اتصال واقعی Gemini، SQLite و ثبت تصمیم.
- `static/index.html`: صفحات PWA و فرم‌ها.
- `static/app.js`: دوربین، ثبت فریم، ارتباط API، نمایش یافته و ثبت تصمیم.
- `static/style.css`: رابط فارسی واکنش‌گرا.
- `static/manifest.webmanifest`: مشخصات نصب PWA.
- `static/sw.js`: کش فایل‌های رابط؛ API کش نمی‌شود.
- `tests/test_api.py`: آزمون‌های API و PWA.

## مدل LLM
Provider پیش‌فرض `cloudflare` و مدل پیش‌فرض `@cf/meta/llama-3.2-11b-vision-instruct` است. این یک LLM بینایی چندوجهی واقعی از Meta است که از طریق Cloudflare Workers AI اجرا می‌شود و تصویر واقعی به آن ارسال می‌شود. سهمیه رایگان Workers AI برابر ۱۰٬۰۰۰ Neurons در روز است؛ پس از عبور از سهمیه در پلن Free درخواست‌ها متوقف می‌شوند و برای ادامه باید تا ریست روزانه صبر کنید یا پلن پولی انتخاب کنید. این سهمیه نامحدود نیست. مدل برای اولین استفاده نیازمند پذیرش مجوز Meta است.

برای ساخت اعتبارنامه: حساب Cloudflare بسازید، وارد داشبورد Workers AI شوید، گزینه Use REST API را انتخاب کنید، API Token مخصوص Workers AI بسازید و Account ID را بردارید. سپس یک بار مجوز مدل را با درخواست `prompt: "agree"` طبق راهنمای رسمی Cloudflare بپذیرید. نمونه فرمان PowerShell (مقادیر را با اطلاعات خودتان جایگزین کنید):

```powershell
$headers = @{ Authorization = "Bearer YOUR_CLOUDFLARE_API_TOKEN" }
$body = @{ prompt = "agree" } | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri "https://api.cloudflare.com/client/v4/accounts/YOUR_ACCOUNT_ID/ai/run/@cf/meta/llama-3.2-11b-vision-instruct" -Headers $headers -ContentType "application/json" -Body $body
``` Account ID و Token را فقط در متغیرهای محیطی سرور قرار دهید؛ هرگز در JavaScript یا PWA قرار ندهید.

Provider جایگزین `gemini` نیز در کد باقی مانده است و با `GEMINI_API_KEY` کار می‌کند، اما برای این استقرار، Cloudflare انتخاب پیش‌فرض است.

برای دریافت کلید: وارد Google AI Studio شوید، یک API key بسازید و دسترسی Free Tier پروژه را بررسی کنید. رایگان بودن به واجد شرایط بودن حساب/پروژه و سهمیه مدل وابسته است؛ ممکن است برای برخی پروژه‌ها Free Tier فعال نباشد. بدون فعال‌کردن Billing، در صورت پایان سهمیه درخواست با خطای 429 رد می‌شود و هزینه خودکار ایجاد نمی‌شود. سهمیه را در AI Studio بررسی کنید.

**محدودیت مهم منطقه‌ای:** شرایط رسمی Google می‌گوید اگر API Client را برای کاربران منطقه اقتصادی اروپا (EEA)، سوئیس یا بریتانیا عرضه می‌کنید، باید از Paid Services استفاده شود. بنابراین اگر این PWA در آلمان/EEA برای کاربر قابل استفاده باشد، نباید آن را با سهمیه رایگان Gemini راه‌اندازی کنید؛ پروژه باید به Paid Service واجد شرایط تبدیل شود. برای استفاده از سهمیه رایگان در مناطق دیگر نیز صلاحیت حساب و شرایط همان منطقه را بررسی کنید. در برخی شرایط رایگان، Google ممکن است محتوای ورودی و خروجی را برای بهبود خدمات پردازش کند؛ تصاویر مشتری، پلاک، چهره یا داده محرمانه را برای تست ارسال نکنید. فقط تصاویر آزمایشی فاقد اطلاعات شناسایی استفاده کنید.

## اجرای محلی در Windows
1. Python 3.11 یا جدیدتر نصب کنید.
2. ZIP را Extract کنید.
3. در پوشه پروژه CMD باز کنید.
4. اجرا کنید:

```bat
py -m venv .venv
.venv\Scripts\activate
pip install -r requirements.txt
set AI_PROVIDER=cloudflare
set CLOUDFLARE_ACCOUNT_ID=شناسه_حساب
set CLOUDFLARE_API_TOKEN=توکن_Workers_AI
set CLOUDFLARE_MODEL=@cf/meta/llama-3.2-11b-vision-instruct
set APP_ACCESS_CODE=یک_رمز_تصادفی_طولانی
uvicorn app.main:app --host 0.0.0.0 --port 8000
```

5. در کامپیوتر `http://127.0.0.1:8000` را باز کنید. دوربین در localhost مجاز است.
6. برای موبایل باید سرویس از طریق HTTPS باز شود. آدرس IP محلی با HTTP معمولی معمولاً برای getUserMedia امن محسوب نمی‌شود.

## انتشار رایگان آزمایشی روی Render
1. یک حساب Render و GitHub بسازید.
2. یک مخزن GitHub جدید بسازید و محتویات این پوشه را در آن آپلود کنید.
3. در Render گزینه New > Web Service را انتخاب و مخزن را متصل کنید.
4. Runtime را Python انتخاب کنید.
5. Build Command: `pip install -r requirements.txt`
6. Start Command: `uvicorn app.main:app --host 0.0.0.0 --port $PORT`
7. در Environment این متغیرها را اضافه کنید:
   - `AI_PROVIDER` = `cloudflare`
   - `CLOUDFLARE_ACCOUNT_ID` = شناسه حساب Cloudflare
   - `CLOUDFLARE_API_TOKEN` = توکن Workers AI
   - `CLOUDFLARE_MODEL` = `@cf/meta/llama-3.2-11b-vision-instruct`
   - `APP_ACCESS_CODE` = یک رمز طولانی و تصادفی که فقط خودتان می‌دانید (برای محافظت از سهمیه LLM)
   - `DATABASE_PATH` = `/tmp/uvpaint.sqlite3`
8. پلن Free را انتخاب و Deploy کنید.
9. پس از Deploy آدرس HTTPS با دامنه `onrender.com` دریافت می‌کنید. همان را با Android Chrome باز کنید.
10. در کادر «کد دسترسی سرور» همان APP_ACCESS_CODE را وارد و ذخیره کنید.
11. از منوی Chrome گزینه Install app یا Add to Home screen را انتخاب کنید.

## تست بدون API Key
در تنظیمات Render مقدار `AI_PROVIDER=demo` بگذارید. این حالت فقط جریان دوربین/رابط/ثبت یافته/تصمیم را آزمایش می‌کند و تشخیص تصویر انجام نمی‌دهد. برای تحلیل واقعی مقدار `AI_PROVIDER=cloudflare` و اعتبارنامه معتبر Cloudflare لازم است. برای استفاده از Gemini به‌عنوان جایگزین، `AI_PROVIDER=gemini` و `GEMINI_API_KEY` را تنظیم کنید.

## تست‌ها
```bash
pytest -q
```
تست‌های موجود: سلامت، سرو PWA، ایجاد بازرسی، تحلیل Demo، ثبت تصمیم، تاریخچه، اعتبارسنجی mode، فایل تصویری نامعتبر و بازرسی ناشناخته.

## محدودیت‌های مهم نسخه آزمایشی
- دیتابیس SQLite روی Render Free در `/tmp` یا دیسک محلی ماندگار نیست و ممکن است با restart/sleep/redeploy پاک شود. فقط برای تست جریان کار است. اگر `APP_ACCESS_CODE` تعیین کرده‌اید، کد را در PWA وارد کنید.
- Render Free بعد از ۱۵ دقیقه بی‌درخواستی خاموش می‌شود؛ اولین درخواست بعدی ممکن است حدود یک دقیقه زمان بگیرد.
- سهمیه Workers AI رایگان روزانه ۱۰٬۰۰۰ Neurons است و بعد از مصرف در پلن Free درخواست‌ها رد می‌شوند. Gemini Free نیز فقط در صورت صلاحیت حساب/منطقه در دسترس است و برای برخی مناطق از جمله عرضه API Client به کاربران EEA، استفاده از Paid Services الزامی است.
- این نسخه درخواست تحلیل را هم‌زمان پردازش می‌کند؛ برای MVP رایگان از Worker جداگانه استفاده نشده است.
- پس از تحلیل، تصویر ثابت همان فریم ارسالی نمایش داده می‌شود و کادر تقریبی مدل روی همان Snapshot ترسیم می‌شود؛ کادر خروجی مدل، اندازه‌گیری دقیق مرز عیب نیست.
- اپلیکیشن فعلاً احراز هویت/مدیریت کاربران و مجوز تجاری ندارد. لینک عمومی را فقط برای تست شخصی استفاده کنید.
- تشخیص LLM، حتی با پاسخ ساختاریافته، تضمین صحت کارشناسی ندارد. از آن برای حکم قطعی رنگ‌شدگی/OEM استفاده نکنید.

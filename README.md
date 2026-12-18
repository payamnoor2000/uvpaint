# بازرس رنگ بدنه — نسخه ۰.۲ (کاملاً رایگان)

**راهنمای قدم‌به‌قدم برای تازه‌کارها: فایل `GUIDE-fa.md`**

وب‌اپ PWA (دوربین زنده، RGB / UV365، کادر هشدار، ثبت تصمیم کارشناس) + سرور FastAPI + بررسی دوم با LLM.

## اجرا روی ویندوز و تست در Firefox
1. Python 3.10+ را نصب کنید (python.org؛ گزینه Add to PATH).
2. پوشه را از زیپ خارج کنید و روی `run.bat` دوبار کلیک کنید.
3. Firefox روی `http://localhost:8000` باز می‌شود. «شروع دوربین» را بزنید (وب‌کم لپ‌تاپ کار می‌کند).
4. بدون دوربین: `http://localhost:8000/?demo=1` (تصویر ساختگی با ناحیه مشکوک).
دستی: `pip install -r server/requirements.txt` سپس `cd server && uvicorn main:app --port 8000`.
نکته: Firefox دسکتاپ نصب PWA ندارد؛ داخل تب کار می‌کند. localhost برای دوربین «امن» حساب می‌شود.

## LLM رایگان (فایل `.env`، یکی را انتخاب کنید)
- `LLM_PROVIDER=mock` (پیش‌فرض): متن ثابت، بدون AI، فقط برای تست جریان.
- Gemini (رایگان با سقف نرخ): کلید از aistudio.google.com → `GEMINI_API_KEY=...` و `LLM_PROVIDER=gemini`.
  مدل با `GEMINI_MODEL` عوض می‌شود. خطر: Google ممکن است داده‌های سطح رایگان را برای بهبود محصولش استفاده کند؛ پلاک و صورت را ارسال نکنید.
- Ollama (رایگان، محلی، داده بیرون نمی‌رود): `ollama pull gemma3:4b` سپس `OLLAMA_MODEL=gemma3:4b`. روی CPU کند است.
- Claude (پولی، اختیاری): `ANTHROPIC_API_KEY`.
سرور LLM را در پس‌زمینه اجرا می‌کند و نتیجه چند ثانیه بعد روی کارت دیده می‌شود.

## استقرار رایگان (Hugging Face دیگر برای Docker رایگان نیست)
Render (فایل `render.yaml`) یا اجرا روی کامپیوتر خودتان + تونل رایگان Cloudflare. جزئیات در `GUIDE-fa.md`. روی میزبان عمومی حتماً `APP_TOKEN` بگذارید
و در اپ (⚙) وارد کنید. دیسک رایگان موقت است؛ `/api/export.csv` را مرتب بگیرید.

## تست
    node tests/test_analyzer.js
    cd server && pytest -q tests

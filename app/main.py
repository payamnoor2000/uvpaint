import os
import io
import re
import json
import uuid
import sqlite3
import base64
import hashlib
import logging
import time
from contextlib import asynccontextmanager
from datetime import datetime, timezone
from pathlib import Path
from typing import Optional

import httpx
from PIL import Image, UnidentifiedImageError
from fastapi import FastAPI, UploadFile, File, Form, HTTPException, Request
from fastapi.responses import FileResponse
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel, Field

ROOT = Path(__file__).resolve().parent.parent
STATIC = ROOT / "static"
DB_PATH = os.getenv("DATABASE_PATH", str(ROOT / "data.sqlite3"))
MAX_BYTES = int(os.getenv("MAX_IMAGE_BYTES", "5242880"))
MODEL = os.getenv("GEMINI_MODEL", "gemini-3.5-flash-lite")
PROVIDER = os.getenv("AI_PROVIDER", "cloudflare").lower()
API_KEY = os.getenv("GEMINI_API_KEY", "")
CF_ACCOUNT_ID = os.getenv("CLOUDFLARE_ACCOUNT_ID", "")
CF_API_TOKEN = os.getenv("CLOUDFLARE_API_TOKEN", "")
CF_MODEL = os.getenv("CLOUDFLARE_MODEL", "@cf/meta/llama-3.2-11b-vision-instruct")

logger = logging.getLogger("uvpaint")


@asynccontextmanager
async def lifespan(app):
    con = db()
    con.close()
    yield


app = FastAPI(title="UV Paint Inspector API", version="1.2.0", lifespan=lifespan)
app.add_middleware(
    CORSMiddleware,
    allow_origins=os.getenv("CORS_ORIGINS", "*").split(","),
    allow_methods=["*"],
    allow_headers=["*"],
)


@app.middleware("http")
async def access_code_guard(request: Request, call_next):
    code = os.getenv("APP_ACCESS_CODE", "")
    if code and request.url.path.startswith(("/api/inspections", "/api/analyses")):
        if request.headers.get("x-app-access", "") != code:
            from fastapi.responses import JSONResponse
            return JSONResponse({"detail": "ACCESS_CODE_REQUIRED"}, status_code=401)
    return await call_next(request)


PANEL_CODES = {
    "hood", "roof", "trunk", "front_left_fender", "front_right_fender",
    "rear_left_fender", "rear_right_fender", "front_left_door",
    "front_right_door", "rear_left_door", "rear_right_door",
    "front_bumper", "rear_bumper", "other"
}
MODES = {"RGB", "UV365"}
ALLOWED_CATEGORIES = {
    "color_appearance_difference", "surface_texture_irregularity",
    "fluorescence_pattern_irregularity", "surface_residue_suspected",
    "scratch_or_mark", "reflection_or_glare", "image_quality_issue",
    "other_observable_irregularity"
}

SCHEMA = {
    "type": "object",
    "properties": {
        "overall_status": {"type": "string", "enum": ["findings_available", "no_observation", "insufficient_image"]},
        "image_quality": {"type": "string", "enum": ["acceptable", "limited", "unsuitable"]},
        "overall_observation_fa": {"type": "string"},
        "findings": {
            "type": "array",
            "items": {
                "type": "object",
                "properties": {
                    "category": {"type": "string", "enum": sorted(ALLOWED_CATEGORIES)},
                    "title_fa": {"type": "string"},
                    "observation_fa": {"type": "string"},
                    "possible_causes_fa": {"type": "array", "items": {"type": "string"}},
                    "visual_clarity": {"type": "string", "enum": ["clear", "ambiguous", "weak"]},
                    "bbox_norm": {"anyOf": [
                        {"type": "object", "properties": {
                            "x_min": {"type": "number"}, "y_min": {"type": "number"},
                            "x_max": {"type": "number"}, "y_max": {"type": "number"}
                        }, "required": ["x_min", "y_min", "x_max", "y_max"]},
                        {"type": "null"}
                    ]},
                    "recommended_action_fa": {"type": "string"},
                    "limitations_fa": {"type": "string"}
                },
                "required": [
                    "category", "title_fa", "observation_fa", "possible_causes_fa",
                    "visual_clarity", "bbox_norm", "recommended_action_fa", "limitations_fa"
                ]
            }
        }
    },
    "required": ["overall_status", "image_quality", "overall_observation_fa", "findings"]
}


def validate_result(result):
    if not isinstance(result, dict):
        raise HTTPException(502, "AI_OUTPUT_INVALID")
    if result.get("overall_status") not in {"findings_available", "no_observation", "insufficient_image"}:
        raise HTTPException(502, "AI_OUTPUT_INVALID")
    if result.get("image_quality") not in {"acceptable", "limited", "unsuitable"}:
        raise HTTPException(502, "AI_OUTPUT_INVALID")
    if not isinstance(result.get("overall_observation_fa"), str):
        raise HTTPException(502, "AI_OUTPUT_INVALID")
    findings = result.get("findings")
    if not isinstance(findings, list) or len(findings) > 3:
        raise HTTPException(502, "AI_OUTPUT_INVALID")
    required = {
        "category", "title_fa", "observation_fa", "possible_causes_fa",
        "visual_clarity", "bbox_norm", "recommended_action_fa", "limitations_fa"
    }
    for finding in findings:
        if not isinstance(finding, dict) or not required.issubset(finding):
            raise HTTPException(502, "AI_OUTPUT_INVALID")
        if finding.get("category") not in ALLOWED_CATEGORIES:
            raise HTTPException(502, "AI_OUTPUT_INVALID")
        if finding.get("visual_clarity") not in {"clear", "ambiguous", "weak"}:
            raise HTTPException(502, "AI_OUTPUT_INVALID")
        if not all(isinstance(finding.get(k), str) for k in (
            "title_fa", "observation_fa", "recommended_action_fa", "limitations_fa"
        )):
            raise HTTPException(502, "AI_OUTPUT_INVALID")
        if not isinstance(finding.get("possible_causes_fa"), list):
            raise HTTPException(502, "AI_OUTPUT_INVALID")
    return result


def deduplicate_model_prose(value: str) -> str:
    """Remove repeated labeled observations while preserving distinct model statements."""
    text = value.replace("**", "").replace("\r", "").strip()
    text = re.sub(r"```(?:json|text)?", "", text, flags=re.IGNORECASE).replace("```", "").strip()
    # Workers AI commonly returns one paragraph with asterisks as pseudo-bullets.
    parts = re.split(r"\s*\*\s*|\n+", text)
    kept = []
    seen_content = set()
    for part in parts:
        part = re.sub(r"\s+", " ", part).strip(" \t-*•")
        if not part:
            continue
        # Compare the substantive text, ignoring labels such as "مشاهده کلی:" and "نتیجه:".
        content = re.sub(
            r"^(?:بررسی تصویر|کیفیت تصویر|مشاهده کلی|مشاهده جزئی|مشاهده|نتیجه)\s*[:：]\s*",
            "", part
        ).strip()
        key = re.sub(r"[\s،؛,.!?؟:]+", "", content).casefold()
        if key and key in seen_content:
            continue
        if key:
            seen_content.add(key)
        kept.append(part)
    return "\n".join(kept).strip()


def db():
    con = sqlite3.connect(DB_PATH)
    con.row_factory = sqlite3.Row
    con.execute("PRAGMA foreign_keys=ON")
    con.executescript("""
    CREATE TABLE IF NOT EXISTS inspections(id TEXT PRIMARY KEY, label TEXT, status TEXT NOT NULL, created_at TEXT NOT NULL);
    CREATE TABLE IF NOT EXISTS analyses(id TEXT PRIMARY KEY, inspection_id TEXT NOT NULL REFERENCES inspections(id) ON DELETE CASCADE, mode TEXT NOT NULL, panel_code TEXT NOT NULL, image_sha256 TEXT NOT NULL, provider TEXT NOT NULL, model TEXT NOT NULL, result_json TEXT NOT NULL, created_at TEXT NOT NULL);
    CREATE TABLE IF NOT EXISTS decisions(id TEXT PRIMARY KEY, analysis_id TEXT NOT NULL REFERENCES analyses(id) ON DELETE CASCADE, finding_index INTEGER NOT NULL, decision TEXT NOT NULL, comment TEXT, created_at TEXT NOT NULL);
    """)
    return con


def now():
    return datetime.now(timezone.utc).isoformat()


def current_model():
    return CF_MODEL if PROVIDER == "cloudflare" else MODEL


def llm_configured():
    if PROVIDER == "cloudflare":
        return bool(CF_ACCOUNT_ID and CF_API_TOKEN)
    return bool(API_KEY) if PROVIDER == "gemini" else True


@app.get("/api/health")
def health():
    return {"status": "ok", "provider": PROVIDER, "model": current_model(), "llm_configured": llm_configured()}


@app.get("/api/config")
def config():
    return {
        "modes": ["RGB", "UV365"], "panels": sorted(PANEL_CODES),
        "max_image_bytes": MAX_BYTES, "provider": PROVIDER,
        "model": current_model(), "llm_configured": llm_configured(),
        "live_scan": True, "live_scan_strategy": "sequential_frames_no_overlap"
    }


class InspectionIn(BaseModel):
    label: str = Field(default="بازرسی جدید", max_length=120)


@app.post("/api/inspections")
def create_inspection(payload: InspectionIn):
    ident = str(uuid.uuid4())
    con = db()
    con.execute("INSERT INTO inspections VALUES(?,?,?,?)", (ident, payload.label, "active", now()))
    con.commit()
    con.close()
    return {"inspection_id": ident, "status": "active"}


@app.get("/api/inspections")
def list_inspections():
    con = db()
    rows = con.execute("SELECT * FROM inspections ORDER BY created_at DESC LIMIT 50").fetchall()
    con.close()
    return [dict(row) for row in rows]


@app.post("/api/inspections/{inspection_id}/analyze")
async def analyze(
    inspection_id: str,
    image: UploadFile = File(...),
    mode: str = Form(...),
    panel_code: str = Form(...),
    live_mode: bool = Form(False),
    frame_id: str = Form("")
):
    request_started = time.perf_counter()
    if mode not in MODES:
        raise HTTPException(422, "INVALID_MODE")
    if panel_code not in PANEL_CODES:
        raise HTTPException(422, "INVALID_PANEL")

    raw = await image.read(MAX_BYTES + 1)
    if len(raw) > MAX_BYTES:
        raise HTTPException(413, "IMAGE_TOO_LARGE")
    try:
        im = Image.open(io.BytesIO(raw))
        im.verify()
        im = Image.open(io.BytesIO(raw))
        width, height = im.size
    except (UnidentifiedImageError, OSError):
        raise HTTPException(415, "IMAGE_INVALID")
    if width < 320 or height < 240:
        raise HTTPException(422, "IMAGE_TOO_SMALL")

    con = db()
    inspection = con.execute(
        "SELECT * FROM inspections WHERE id=? AND status='active'", (inspection_id,)
    ).fetchone()
    con.close()
    if not inspection:
        raise HTTPException(404, "INSPECTION_NOT_FOUND")

    response_type = "structured_analysis"

    if PROVIDER == "demo":
        if live_mode:
            # Demo mode must never paint a fabricated detection box over a live vehicle image.
            result = {
                "overall_status": "no_observation",
                "image_quality": "acceptable",
                "overall_observation_fa": "حالت آزمایشی فعال است؛ تحلیل واقعی فریم انجام نمی‌شود.",
                "findings": []
            }
            response_type = "demo_simulation"
        else:
            result = {
                "overall_status": "findings_available",
                "image_quality": "acceptable",
                "overall_observation_fa": "حالت آزمایشی: این نتیجه از تصویر استخراج نشده است.",
                "findings": [{
                    "category": "other_observable_irregularity",
                    "title_fa": "نمونه آزمایشی",
                    "observation_fa": "این یافته صرفاً برای آزمون رابط کاربری تولید شده و تشخیص واقعی نیست.",
                    "possible_causes_fa": [],
                    "visual_clarity": "weak",
                    "bbox_norm": {"x_min": 0.2, "y_min": 0.2, "x_max": 0.7, "y_max": 0.7},
                    "recommended_action_fa": "برای تحلیل واقعی، کلید ارائه‌دهنده هوش مصنوعی را تنظیم کنید.",
                    "limitations_fa": "نتیجه شبیه‌سازی‌شده است."
                }]
            }

    elif PROVIDER == "cloudflare":
        if not CF_ACCOUNT_ID or not CF_API_TOKEN:
            raise HTTPException(503, "CLOUDFLARE_CREDENTIALS_NOT_CONFIGURED")

        prompt = (
            "You are a careful visual inspection assistant for automotive paint and bodywork. "
            f"Imaging mode: {mode}. Vehicle panel: {panel_code}. "
            + ("Describe only visible fluorescence patterns under 365nm UV. Fluorescence alone cannot prove repaint or material identity. "
               if mode == "UV365" else
               "Describe only visible appearance and surface irregularities in ordinary RGB light. ")
            + "Never claim factory originality, definite repaint, paint thickness, or chemical composition from one image. "
            "Consider glare, dirt, polish, wax, exposure, focus and angle as alternative explanations. "
            "If image quality is insufficient use overall_status insufficient_image. "
            "If no visible reportable issue, use no_observation and empty findings. "
            "Keep overall_observation_fa to one concise sentence summarizing the frame. "
            "Do not repeat that sentence in findings. Each finding must describe one distinct visible issue. "
            "For a visible localized irregularity, return a tight normalized bbox_norm around the actual affected region. "
            "Do not invent a bbox: use null when the location cannot be reliably localized. "
            "For live scanning, avoid vague claims; return no_observation with an empty findings array when no reportable irregularity is visible. "
            "Return ONLY valid JSON, no markdown, matching this exact structure: "
            + json.dumps({
                "overall_status": "findings_available|no_observation|insufficient_image",
                "image_quality": "acceptable|limited|unsuitable",
                "overall_observation_fa": "یک خلاصه فارسی کوتاه و غیرتکراری",
                "findings": [{
                    "category": "one allowed category", "title_fa": "فارسی",
                    "observation_fa": "فارسی و فقط شامل جزئیات افزوده",
                    "possible_causes_fa": ["فارسی"], "visual_clarity": "clear|ambiguous|weak",
                    "bbox_norm": {"x_min": 0.1, "y_min": 0.1, "x_max": 0.5, "y_max": 0.5},
                    "recommended_action_fa": "فارسی", "limitations_fa": "فارسی"
                }]
            }, ensure_ascii=False)
            + " Allowed categories: " + ", ".join(sorted(ALLOWED_CATEGORIES))
            + ". Maximum 3 findings. bbox_norm may be null; otherwise coordinates must be normalized 0..1. Write all user-facing text in Persian."
        )
        mime = image.content_type if image.content_type in ("image/jpeg", "image/png", "image/webp") else "image/jpeg"
        image_data = f"data:{mime};base64,{base64.b64encode(raw).decode()}"
        url = f"https://api.cloudflare.com/client/v4/accounts/{CF_ACCOUNT_ID}/ai/run/{CF_MODEL}"
        body = {
            "messages": [
                {"role": "system", "content": prompt},
                {"role": "user", "content": "این تصویر را مطابق دستورالعمل بررسی کن."}
            ],
            "image": image_data, "temperature": 0.1, "max_tokens": 1400
        }
        try:
            async with httpx.AsyncClient(timeout=75) as client:
                resp = await client.post(url, json=body, headers={"Authorization": f"Bearer {CF_API_TOKEN}"})
            if resp.status_code == 429:
                logger.warning("Cloudflare Workers AI quota/rate response: status=%s request_id=%s body=%s",
                               resp.status_code, resp.headers.get("cf-ray") or resp.headers.get("cf-request-id", "unknown"),
                               resp.text[:1500])
                raise HTTPException(429, "CLOUDFLARE_AI_QUOTA_EXCEEDED")
            if resp.status_code >= 400:
                logger.error("Cloudflare Workers AI HTTP error: status=%s request_id=%s body=%s",
                             resp.status_code, resp.headers.get("cf-ray") or resp.headers.get("cf-request-id", "unknown"),
                             resp.text[:1500])
                raise HTTPException(502, "CLOUDFLARE_AI_PROVIDER_ERROR")
            data = resp.json()
            if data.get("success") is False:
                logger.error("Cloudflare Workers AI returned success=false: request_id=%s errors=%s",
                             resp.headers.get("cf-ray") or resp.headers.get("cf-request-id", "unknown"),
                             json.dumps(data.get("errors", []), ensure_ascii=False)[:1500])
                raise HTTPException(502, "CLOUDFLARE_AI_PROVIDER_ERROR")

            result_obj = data.get("result")
            raw_output = result_obj.get("response") if isinstance(result_obj, dict) else None
            if raw_output is None or raw_output == "":
                raise ValueError("Missing Cloudflare model response")

            if isinstance(raw_output, dict):
                result = raw_output
            elif isinstance(raw_output, str):
                text = raw_output.strip()
                if text.startswith("```"):
                    text = text.split("\n", 1)[-1]
                    if text.rstrip().endswith("```"):
                        text = text.rstrip()[:-3].strip()
                try:
                    result = json.loads(text)
                except json.JSONDecodeError:
                    cleaned = deduplicate_model_prose(text)
                    logger.warning("Cloudflare model returned prose instead of JSON; preserving as review-only text.")
                    response_type = "text_only_review"
                    result = {
                        "overall_status": "findings_available",
                        "image_quality": "limited",
                        "overall_observation_fa": "",
                        "raw_text_fa": cleaned,
                        "findings": [{
                            "category": "other_observable_irregularity",
                            "title_fa": "توصیف متنی مدل، نیازمند بررسی کارشناس",
                            "observation_fa": cleaned,
                            "possible_causes_fa": [],
                            "visual_clarity": "ambiguous",
                            "bbox_norm": None,
                            "recommended_action_fa": "این توصیف را صرفاً به‌عنوان سرنخ اولیه بررسی کنید؛ از پنل و زاویه مناسب عکس تکمیلی بگیرید و یافته را شخصاً تأیید یا رد کنید.",
                            "limitations_fa": "مدل پاسخ را در قالب JSON ساختاریافته برنگرداند؛ بنابراین هیچ عیب مشخص، محل عیب یا نتیجه قطعی از متن استخراج نشده است."
                        }]
                    }
            else:
                raise ValueError(f"Unsupported Cloudflare response type: {type(raw_output).__name__}")

        except HTTPException:
            raise
        except httpx.TimeoutException:
            logger.exception("Cloudflare Workers AI request timed out")
            raise HTTPException(504, "CLOUDFLARE_AI_TIMEOUT")
        except httpx.RequestError:
            logger.exception("Cloudflare Workers AI network request failed")
            raise HTTPException(504, "CLOUDFLARE_AI_NETWORK_ERROR")
        except Exception:
            logger.exception("Unexpected Cloudflare Workers AI analysis failure")
            raise HTTPException(502, "AI_OUTPUT_INVALID")

    elif PROVIDER == "gemini":
        if not API_KEY:
            raise HTTPException(503, "GEMINI_API_KEY_NOT_CONFIGURED")
        prompt = (
            "نقش: دستیار مشاهده بصری کارشناسی رنگ و بدنه خودرو. این تصویر فقط یک فریم موبایل است. "
            f"حالت تصویربرداری: {mode}. پنل: {panel_code}. "
            + ("فقط الگوی فلورسانس قابل مشاهده زیر UV365 را توصیف کن؛ شدت فلورسانس به‌تنهایی اثبات مواد یا رنگ‌شدگی نیست. "
               if mode == "UV365" else
               "فقط عیوب و تفاوت‌های ظاهری قابل مشاهده در نور معمولی RGB را توصیف کن. ")
            + "هرگز اصالت کارخانه‌ای، رنگ‌شدگی قطعی، ضخامت رنگ یا ترکیب شیمیایی را نتیجه‌گیری نکن. "
            "بازتاب، آلودگی، پولیش، واکس، نوردهی، فوکوس و زاویه را به‌عنوان علت جایگزین لحاظ کن. "
            "اگر تصویر ناکافی است insufficient_image بده. اگر مورد قابل مشاهده‌ای نیست findings خالی و no_observation بده. "
            "خلاصه را در یک جمله کوتاه بنویس و آن را در یافته‌ها تکرار نکن. هر یافته باید یک ناهنجاری مجزا باشد. "
            "برای هر ناهنجاری قابل مکان‌یابی، bbox_norm دقیق و نرمال‌شده نسبت به همین تصویر برگردان. "
            "اگر محل دقیق قابل تعیین نیست bbox_norm را null قرار بده و مختصات نساز. "
            "حداکثر 3 یافته. فارسی بنویس."
        )
        mime = image.content_type if image.content_type in ("image/jpeg", "image/png", "image/webp") else "image/jpeg"
        body = {
            "model": MODEL,
            "input": [
                {"type": "text", "text": prompt},
                {"type": "image", "data": base64.b64encode(raw).decode(), "mime_type": mime}
            ],
            "response_format": {"type": "text", "mime_type": "application/json", "schema": SCHEMA},
            "store": False
        }
        try:
            async with httpx.AsyncClient(timeout=75) as client:
                resp = await client.post(
                    "https://generativelanguage.googleapis.com/v1beta/interactions",
                    json=body, headers={"x-goog-api-key": API_KEY}
                )
            if resp.status_code == 429:
                raise HTTPException(429, "GEMINI_QUOTA_EXCEEDED")
            if resp.status_code >= 400:
                raise HTTPException(502, "GEMINI_PROVIDER_ERROR")
            data = resp.json()
            text = None
            for step in data.get("steps", []):
                if step.get("type") == "model_output":
                    for part in step.get("content", []):
                        if part.get("type") == "text":
                            text = part.get("text")
            if not text:
                raise ValueError("Missing model_output text")
            result = json.loads(text)
        except HTTPException:
            raise
        except (httpx.TimeoutException, httpx.RequestError):
            raise HTTPException(504, "GEMINI_TIMEOUT_OR_NETWORK_ERROR")
        except Exception:
            raise HTTPException(502, "AI_OUTPUT_INVALID")
    else:
        raise HTTPException(503, "UNKNOWN_AI_PROVIDER")

    result = validate_result(result)

    for finding in result.get("findings", []):
        bbox = finding.get("bbox_norm")
        if bbox is not None:
            try:
                vals = [float(bbox[k]) for k in ("x_min", "y_min", "x_max", "y_max")]
                if not all(0 <= v <= 1 for v in vals) or vals[0] >= vals[2] or vals[1] >= vals[3]:
                    finding["bbox_norm"] = None
            except Exception:
                finding["bbox_norm"] = None

    # Live frames are intentionally not written to the history table. Otherwise a short
    # scan would create hundreds of near-duplicate database rows. Manual captures retain
    # the existing persistence and expert-decision workflow.
    result["response_type"] = response_type
    result["frame_id"] = frame_id or None
    server_elapsed_ms = round((time.perf_counter() - request_started) * 1000)
    aid = None
    if not live_mode:
        aid = str(uuid.uuid4())
        sha = hashlib.sha256(raw).hexdigest()
        con = db()
        con.execute(
            "INSERT INTO analyses VALUES(?,?,?,?,?,?,?,?,?)",
            (aid, inspection_id, mode, panel_code, sha, PROVIDER, current_model(),
             json.dumps(result, ensure_ascii=False), now())
        )
        con.commit()
        con.close()
    return {
        "analysis_id": aid, "inspection_id": inspection_id, "mode": mode,
        "panel_code": panel_code, "provider": PROVIDER, "model": current_model(),
        "live_mode": live_mode, "frame_id": frame_id or None,
        "server_elapsed_ms": server_elapsed_ms, "result": result
    }


class DecisionIn(BaseModel):
    finding_index: int = Field(ge=0, le=2)
    decision: str
    comment: Optional[str] = Field(default=None, max_length=1000)


@app.post("/api/analyses/{analysis_id}/decisions")
def save_decision(analysis_id: str, payload: DecisionIn):
    if payload.decision not in {"confirmed", "rejected", "recheck"}:
        raise HTTPException(422, "INVALID_DECISION")
    con = db()
    row = con.execute("SELECT result_json FROM analyses WHERE id=?", (analysis_id,)).fetchone()
    if not row:
        con.close()
        raise HTTPException(404, "ANALYSIS_NOT_FOUND")
    findings = json.loads(row["result_json"]).get("findings", [])
    if payload.finding_index >= len(findings):
        con.close()
        raise HTTPException(422, "FINDING_INDEX_OUT_OF_RANGE")
    did = str(uuid.uuid4())
    con.execute(
        "INSERT INTO decisions VALUES(?,?,?,?,?,?)",
        (did, analysis_id, payload.finding_index, payload.decision, payload.comment, now())
    )
    con.commit()
    con.close()
    return {"decision_id": did, "status": "saved", "decision": payload.decision}


@app.get("/api/inspections/{inspection_id}/history")
def history(inspection_id: str):
    con = db()
    rows = con.execute(
        "SELECT id,mode,panel_code,provider,model,result_json,created_at FROM analyses WHERE inspection_id=? ORDER BY created_at DESC",
        (inspection_id,)
    ).fetchall()
    con.close()
    return [{**dict(row), "result": json.loads(row["result_json"])} for row in rows]


@app.get("/", include_in_schema=False)
def index():
    return FileResponse(STATIC / "index.html")


@app.get("/manifest.webmanifest", include_in_schema=False)
def manifest():
    return FileResponse(STATIC / "manifest.webmanifest", media_type="application/manifest+json")


@app.get("/sw.js", include_in_schema=False)
def sw():
    return FileResponse(STATIC / "sw.js", media_type="application/javascript")


@app.get("/{asset_path:path}", include_in_schema=False)
def assets(asset_path: str):
    path = (STATIC / asset_path).resolve()
    if not str(path).startswith(str(STATIC.resolve())) or not path.is_file():
        raise HTTPException(404)
    return FileResponse(path)

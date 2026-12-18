"""Paint-inspection server: stores flagged frames, optional LLM second opinion, expert decisions."""
import asyncio, base64, csv, hmac, io, json, os, sqlite3, tempfile, time, uuid, zipfile
from collections import deque
from contextlib import closing
from pathlib import Path
from typing import Literal, Optional

import httpx
from fastapi import BackgroundTasks, Depends, FastAPI, File, Form, Header, HTTPException, Query, UploadFile
from fastapi.responses import FileResponse, JSONResponse, Response, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field

def load_env():
    """Tiny .env reader (no dependency) so Windows users can just edit a file."""
    for p in (Path.cwd() / ".env", Path(__file__).resolve().parent.parent / ".env"):
        if p.is_file():
            for line in p.read_text(encoding="utf-8").splitlines():
                line = line.strip()
                if line and not line.startswith("#") and "=" in line:
                    k, v = line.split("=", 1)
                    os.environ.setdefault(k.strip(), v.strip().strip('"').strip("'"))


load_env()
VERSION = "0.2.0"
MAX_IMAGE = 4 * 1024 * 1024
MODES = {"rgb", "uv365"}
SCHEMA = """CREATE TABLE IF NOT EXISTS findings(
 id TEXT PRIMARY KEY, created REAL, session TEXT, vehicle TEXT, panel TEXT, mode TEXT,
 score REAL, kind TEXT, label TEXT, box TEXT, quality TEXT, image TEXT, llm TEXT,
 decision TEXT DEFAULT 'pending', decision_label TEXT, note TEXT, decided REAL)"""


def _img_ok(b: bytes) -> Optional[str]:
    if b[:3] == b"\xff\xd8\xff":
        return "image/jpeg"
    if b[:8] == b"\x89PNG\r\n\x1a\n":
        return "image/png"
    return None


PROMPT = (
    "You assist a professional car-body paint inspector. The image is a frame of a vehicle body taken with a phone "
    "camera in mode '{mode}' ({modedesc}). An on-device detector flagged a region (normalized box x={x:.2f}, y={y:.2f}, "
    "w={w:.2f}, h={h:.2f}) as '{label}'. Say whether that region really looks different from the surrounding paint and "
    "what could cause it (repaint, filler, polishing, dirt, reflection, lighting). Do NOT draw conclusions about the "
    "vehicle's accident history. Reply with ONLY a JSON object, in Persian, with keys: assessment (string), "
    "confidence (number 0..1), possible_causes (list of strings), next_step (string)."
)


def provider() -> Optional[str]:
    """off | mock | gemini (free tier) | anthropic (paid) | ollama (local, free). Explicit LLM_PROVIDER wins."""
    e = os.environ.get
    p = (e("LLM_PROVIDER") or "").lower()
    if p == "off":
        return None
    if p in ("mock", "gemini", "anthropic", "ollama"):
        return p
    if e("GEMINI_API_KEY"):
        return "gemini"
    if e("ANTHROPIC_API_KEY"):
        return "anthropic"
    if e("OLLAMA_MODEL"):
        return "ollama"
    return None


def _json_from(out: str) -> dict:
    a, z = out.find("{"), out.rfind("}")
    try:
        r = json.loads(out[a:z + 1]); return r if isinstance(r, dict) else {"raw": out[:2000]}
    except ValueError:
        return {"raw": out[:2000]}


_calls: deque = deque()


def _allowed() -> bool:  # keeps a free-tier quota from being burnt by accident
    lim = int(os.environ.get("LLM_MAX_PER_MIN", "20")); now = time.time()
    while _calls and now - _calls[0] > 60:
        _calls.popleft()
    if len(_calls) >= lim:
        return False
    _calls.append(now); return True


async def llm_review(image: bytes, mime: str, meta: dict) -> Optional[dict]:
    prov = provider()
    if not prov:
        return None
    if prov == "mock":
        return {"assessment": "پاسخ آزمایشی (بدون AI): فقط برای تست جریان برنامه است.", "confidence": 0.0,
                "possible_causes": [], "next_step": "ناحیه را با چشم و در صورت نیاز با ضخامت‌سنج بررسی کنید."}
    if not _allowed():
        return {"error": "rate_limited"}
    box = meta["box"]; b64 = base64.b64encode(image).decode(); e = os.environ.get
    text = PROMPT.format(mode=meta["mode"], label=meta["label"], x=box["x"], y=box["y"], w=box["w"], h=box["h"],
                         modedesc="365nm UV fluorescence photo" if meta["mode"] == "uv365" else "normal light")
    async with httpx.AsyncClient(timeout=float(e("LLM_TIMEOUT", "60"))) as c:
        if prov == "gemini":
            model = e("GEMINI_MODEL", "gemini-3.8-flash")
            r = await c.post(f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent",
                             headers={"x-goog-api-key": e("GEMINI_API_KEY", "")},
                             json={"contents": [{"parts": [{"inline_data": {"mime_type": mime, "data": b64}}, {"text": text}]}],
                                   "generationConfig": {"responseMimeType": "application/json", "maxOutputTokens": 1500}})
            r.raise_for_status()
            parts = (r.json().get("candidates") or [{}])[0].get("content", {}).get("parts", [])
            out = "".join(p.get("text", "") for p in parts)
        elif prov == "ollama":
            r = await c.post(e("OLLAMA_URL", "http://localhost:11434").rstrip("/") + "/api/chat",
                             json={"model": e("OLLAMA_MODEL", ""), "stream": False, "format": "json",
                                   "messages": [{"role": "user", "content": text, "images": [b64]}]})
            r.raise_for_status()
            out = r.json().get("message", {}).get("content", "")
        else:
            r = await c.post("https://api.anthropic.com/v1/messages",
                             headers={"x-api-key": e("ANTHROPIC_API_KEY", ""), "anthropic-version": "2023-06-01"},
                             json={"model": e("LLM_MODEL", "claude-sonnet-5-5"), "max_tokens": 600,
                                   "messages": [{"role": "user", "content": [
                                       {"type": "image", "source": {"type": "base64", "media_type": mime, "data": b64}},
                                       {"type": "text", "text": text}]}]})
            r.raise_for_status()
            out = "".join(b.get("text", "") for b in r.json().get("content", []) if b.get("type") == "text")
    return _json_from(out)


class Decision(BaseModel):
    decision: Literal["confirmed", "ignored"]
    label: Optional[str] = Field(None, max_length=80)
    note: Optional[str] = Field(None, max_length=500)


def create_app(data_dir=None, token=None, static_dir=None) -> FastAPI:
    data = Path(data_dir or os.environ.get("DATA_DIR", "data")); (data / "images").mkdir(parents=True, exist_ok=True)
    token = os.environ.get("APP_TOKEN", "") if token is None else token
    db_path = data / "findings.db"
    with closing(sqlite3.connect(db_path)) as c:
        c.execute(SCHEMA); c.commit()

    def db():
        c = sqlite3.connect(db_path); c.row_factory = sqlite3.Row; return c

    def auth(x_token: str = Header(default="")):
        if token and not hmac.compare_digest(x_token, token):
            raise HTTPException(401, "invalid token")

    app = FastAPI(title="Paint inspection server", version=VERSION)
    app.state.llm = llm_review

    @app.middleware("http")
    async def headers(request, call_next):
        r = await call_next(request)
        r.headers["X-Content-Type-Options"] = "nosniff"
        r.headers["Permissions-Policy"] = "camera=(self)"
        return r

    def row(r, full=False):
        d = dict(r)
        for k in ("box", "quality", "llm"):
            d[k] = json.loads(d[k]) if d.get(k) else None
        d["has_image"] = bool(d.pop("image", None))
        return d

    @app.get("/api/health")
    def health():
        return {"ok": True, "version": VERSION, "auth": bool(token), "llm": provider()}

    async def run_llm(fid, raw, mime, meta):
        """Runs after the response is sent, so a slow/free LLM never blocks the inspector."""
        try:
            res = await asyncio.wait_for(app.state.llm(raw, mime, meta), float(os.environ.get("LLM_TIMEOUT", "60")) + 5)
            res = res if res is not None else {"status": "disabled"}
        except Exception as e:  # never leak exception text (may contain keys/URLs)
            code = getattr(getattr(e, "response", None), "status_code", None)
            res = {"error": type(e).__name__ + (f" {code}" if code else "")}
        with closing(db()) as c:
            c.execute("UPDATE findings SET llm=? WHERE id=?", (json.dumps(res), fid)); c.commit()

    @app.post("/api/findings", dependencies=[Depends(auth)])
    async def create_finding(
        background: BackgroundTasks, image: UploadFile = File(...), mode: str = Form(...), score: float = Form(...), box: str = Form(...),
        kind: str = Form(""), label: str = Form(""), quality: str = Form("{}"), session: str = Form(""),
        vehicle: str = Form(""), panel: str = Form("")):
        if mode not in MODES:
            raise HTTPException(422, "mode must be rgb or uv365")
        if not (0 <= score <= 1000):
            raise HTTPException(422, "bad score")
        try:
            b = json.loads(box); q = json.loads(quality or "{}")
            assert all(isinstance(b[k], (int, float)) and -0.01 <= b[k] <= 1.01 for k in "xywh") and isinstance(q, dict)
        except Exception:
            raise HTTPException(422, "bad box/quality json")
        raw = await image.read(MAX_IMAGE + 1)
        if len(raw) > MAX_IMAGE:
            raise HTTPException(413, "image too large")
        mime = _img_ok(raw)
        if not mime:
            raise HTTPException(400, "image must be JPEG or PNG")
        fid = uuid.uuid4().hex
        fname = f"{fid}.{'jpg' if mime == 'image/jpeg' else 'png'}"
        (data / "images" / fname).write_bytes(raw)
        meta = {"mode": mode, "label": label[:200], "box": b}
        pending = {"status": "pending"}
        with closing(db()) as c:
            c.execute("INSERT INTO findings(id,created,session,vehicle,panel,mode,score,kind,label,box,quality,image,llm)"
                      " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                      (fid, time.time(), session[:40], vehicle[:80], panel[:80], mode, score, kind[:40], label[:200],
                       json.dumps(b), json.dumps(q), fname, json.dumps(pending)))
            c.commit()
        background.add_task(run_llm, fid, raw, mime, meta)
        return {"id": fid, "llm": pending}

    @app.get("/api/findings", dependencies=[Depends(auth)])
    def list_findings(decision: Optional[Literal["pending", "confirmed", "ignored"]] = None,
                      limit: int = Query(100, ge=1, le=500)):
        with closing(db()) as c:
            q = "SELECT * FROM findings" + (" WHERE decision=?" if decision else "") + " ORDER BY created DESC LIMIT ?"
            rows = c.execute(q, ((decision, limit) if decision else (limit,))).fetchall()
        return [row(r) for r in rows]

    def get_row(fid):
        with closing(db()) as c:
            r = c.execute("SELECT * FROM findings WHERE id=?", (fid,)).fetchone()
        if not r:
            raise HTTPException(404, "not found")
        return r

    @app.get("/api/findings/{fid}", dependencies=[Depends(auth)])
    def one(fid: str):
        return row(get_row(fid))

    @app.get("/api/findings/{fid}/image", dependencies=[Depends(auth)])
    def image(fid: str):
        r = get_row(fid); p = data / "images" / r["image"]
        return FileResponse(p, media_type="image/png" if p.suffix == ".png" else "image/jpeg")

    @app.post("/api/findings/{fid}/decision", dependencies=[Depends(auth)])
    def decide(fid: str, d: Decision):
        get_row(fid)
        with closing(db()) as c:
            c.execute("UPDATE findings SET decision=?,decision_label=?,note=?,decided=? WHERE id=?",
                      (d.decision, d.label, d.note, time.time(), fid)); c.commit()
        return {"id": fid, "decision": d.decision}

    @app.get("/api/export.csv", dependencies=[Depends(auth)])
    def export():
        cols = ["id", "created", "session", "vehicle", "panel", "mode", "score", "kind", "label", "box", "decision",
                "decision_label", "note", "decided", "llm"]
        buf = io.StringIO(); w = csv.writer(buf); w.writerow(cols)
        with closing(db()) as c:
            for r in c.execute("SELECT * FROM findings ORDER BY created"):
                w.writerow([("'" + str(r[k]) if isinstance(r[k], str) and r[k][:1] in "=+-@\t\r" else ("" if r[k] is None else r[k])) for k in cols])
        return Response(buf.getvalue(), media_type="text/csv; charset=utf-8",
                        headers={"Content-Disposition": "attachment; filename=findings.csv"})

    @app.get("/api/export.zip", dependencies=[Depends(auth)])
    def export_zip():
        """CSV + all saved images in one file (free hosts lose their disk when they sleep: download after each session)."""
        tmp = tempfile.SpooledTemporaryFile(max_size=20 * 1024 * 1024)
        with zipfile.ZipFile(tmp, "w", zipfile.ZIP_STORED) as z:
            z.writestr("findings.csv", export().body)
            with closing(db()) as c:
                for r in c.execute("SELECT image FROM findings").fetchall():
                    p = data / "images" / r["image"]
                    if p.exists():
                        z.write(p, "images/" + r["image"])
        tmp.seek(0)
        return StreamingResponse(iter(lambda: tmp.read(65536), b""), media_type="application/zip",
                                 headers={"Content-Disposition": "attachment; filename=findings.zip"})

    sd = Path(static_dir or Path(__file__).resolve().parent.parent / "static")
    if not sd.exists():
        sd = Path(__file__).resolve().parent / "static"
    if sd.exists():
        app.mount("/", StaticFiles(directory=sd, html=True), name="static")
    return app


app = create_app()

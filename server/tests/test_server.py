import io, json, sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import pytest
from fastapi.testclient import TestClient
from PIL import Image
from main import create_app

def jpg(color=(120, 80, 60)):
    b = io.BytesIO(); Image.new("RGB", (64, 36), color).save(b, "JPEG"); return b.getvalue()

FORM = dict(mode="uv365", score="7.5", box=json.dumps(dict(x=.2, y=.3, w=.1, h=.1)), kind="uv_bright", label="x",
            quality="{}", session="s1", vehicle="Peugeot 206", panel="door")

@pytest.fixture
def client(tmp_path):
    return TestClient(create_app(tmp_path, token="", static_dir=Path(__file__).resolve().parents[2] / "static"))

def post(c, files=None, **over):
    f = {**FORM, **over}
    return c.post("/api/findings", data=f, files=files or {"image": ("f.jpg", jpg(), "image/jpeg")})

def test_health_and_static(client):
    assert client.get("/api/health").json()["ok"]
    assert client.get("/analyzer.js").status_code == 200

def test_full_flow(client):
    r = post(client); assert r.status_code == 200, r.text
    fid = r.json()["id"]
    L = client.get("/api/findings").json(); assert len(L) == 1 and L[0]["decision"] == "pending" and L[0]["box"]["x"] == .2
    assert client.get(f"/api/findings/{fid}/image").content[:3] == b"\xff\xd8\xff"
    assert client.post(f"/api/findings/{fid}/decision", json=dict(decision="confirmed", label="repaint", note="n")).status_code == 200
    assert client.get(f"/api/findings?decision=confirmed").json()[0]["decision_label"] == "repaint"
    assert client.get("/api/findings?decision=pending").json() == []
    assert client.post(f"/api/findings/{fid}/decision", json=dict(decision="ignored")).status_code == 200  # can change mind
    assert "ignored" in client.get("/api/export.csv").text

def test_validation(client):
    assert post(client, mode="x").status_code == 422
    assert post(client, box="notjson").status_code == 422
    assert post(client, box=json.dumps(dict(x=5, y=0, w=1, h=1))).status_code == 422
    assert post(client, score="abc").status_code == 422
    assert post(client, files={"image": ("a.jpg", b"GIF89a....", "image/jpeg")}).status_code == 400
    assert post(client, files={"image": ("a.jpg", jpg() + b"0" * (4 * 1024 * 1024), "image/jpeg")}).status_code == 413
    assert client.post("/api/findings/nope/decision", json=dict(decision="confirmed")).status_code == 404
    assert client.post("/api/findings/nope/decision", json=dict(decision="maybe")).status_code == 422
    assert client.get("/api/findings?limit=0").status_code == 422

def test_auth(tmp_path):
    c = TestClient(create_app(tmp_path, token="secret"))
    assert c.get("/api/health").json()["auth"] is True
    assert c.get("/api/findings").status_code == 401
    assert c.get("/api/findings", headers={"X-Token": "bad"}).status_code == 401
    assert c.get("/api/findings", headers={"X-Token": "secret"}).status_code == 200
    assert c.post("/api/findings", data=FORM, files={"image": ("f.jpg", jpg(), "image/jpeg")}).status_code == 401

def llm_of(c, fid):
    return c.get(f"/api/findings/{fid}").json()["llm"]

def test_llm_runs_in_background_and_is_stored(tmp_path):
    app = create_app(tmp_path, token=""); c = TestClient(app)
    async def ok(*a): return {"assessment": "x", "confidence": .5}
    app.state.llm = ok
    r = post(c).json(); assert r["llm"] == {"status": "pending"}
    assert llm_of(c, r["id"])["assessment"] == "x"

def test_llm_none_means_disabled(client):
    fid = post(client).json()["id"]; assert llm_of(client, fid) == {"status": "disabled"}

def test_llm_errors_never_break_upload_or_leak(tmp_path):
    app = create_app(tmp_path, token=""); c = TestClient(app)
    async def boom(*a): raise RuntimeError("secret-key-in-message")
    app.state.llm = boom; r = post(c); assert r.status_code == 200
    out = llm_of(c, r.json()["id"]); assert out == {"error": "RuntimeError"} and "secret" not in json.dumps(out)

def test_provider_selection(monkeypatch):
    import main
    for k in ("LLM_PROVIDER", "GEMINI_API_KEY", "ANTHROPIC_API_KEY", "OLLAMA_MODEL"): monkeypatch.delenv(k, raising=False)
    assert main.provider() is None
    monkeypatch.setenv("OLLAMA_MODEL", "x"); assert main.provider() == "ollama"
    monkeypatch.setenv("ANTHROPIC_API_KEY", "k"); assert main.provider() == "anthropic"
    monkeypatch.setenv("GEMINI_API_KEY", "k"); assert main.provider() == "gemini"
    monkeypatch.setenv("LLM_PROVIDER", "off"); assert main.provider() is None
    monkeypatch.setenv("LLM_PROVIDER", "mock"); assert main.provider() == "mock"

import httpx as _httpx
REAL_CLIENT = _httpx.AsyncClient

def _mock_http(monkeypatch, handler):
    import main, httpx
    real = REAL_CLIENT
    monkeypatch.setattr(main.httpx, "AsyncClient", lambda **kw: real(transport=httpx.MockTransport(handler), **kw))

def _run(monkeypatch, tmp_path, env):
    for k in ("LLM_PROVIDER", "GEMINI_API_KEY", "ANTHROPIC_API_KEY", "OLLAMA_MODEL"): monkeypatch.delenv(k, raising=False)
    for k, v in env.items(): monkeypatch.setenv(k, v)
    c = TestClient(create_app(tmp_path, token="")); return llm_of(c, post(c).json()["id"]), c

def test_gemini_request_and_response(tmp_path, monkeypatch):
    import httpx; seen = {}
    def h(req):
        seen["url"] = str(req.url); seen["key"] = req.headers["x-goog-api-key"]; seen["b"] = json.loads(req.content)
        return httpx.Response(200, json={"candidates": [{"content": {"parts": [{"text": 'x {"assessment":"g","confidence":0.6} y'}]}}]})
    _mock_http(monkeypatch, h)
    out, c = _run(monkeypatch, tmp_path, {"GEMINI_API_KEY": "gk", "GEMINI_MODEL": "m1"})
    assert out == {"assessment": "g", "confidence": 0.6}
    assert seen["url"].endswith("/models/m1:generateContent") and seen["key"] == "gk"
    parts = seen["b"]["contents"][0]["parts"]; assert parts[0]["inline_data"]["mime_type"] == "image/jpeg" and "text" in parts[1]
    assert c.get("/api/health").json()["llm"] == "gemini"

def test_ollama_request_and_response(tmp_path, monkeypatch):
    import httpx; seen = {}
    def h(req):
        seen["url"] = str(req.url); seen["b"] = json.loads(req.content)
        return httpx.Response(200, json={"message": {"content": '{"assessment":"o","confidence":0.4}'}})
    _mock_http(monkeypatch, h)
    out, _ = _run(monkeypatch, tmp_path, {"OLLAMA_MODEL": "gemma3:4b"})
    assert out["assessment"] == "o" and seen["url"] == "http://localhost:11434/api/chat"
    assert seen["b"]["messages"][0]["images"] and seen["b"]["stream"] is False

def test_anthropic_request_and_response(tmp_path, monkeypatch):
    import httpx; seen = {}
    def h(req):
        seen["h"] = req.headers; seen["b"] = json.loads(req.content)
        return httpx.Response(200, json={"content": [{"type": "text", "text": '{"assessment":"a"}'}]})
    _mock_http(monkeypatch, h)
    out, _ = _run(monkeypatch, tmp_path, {"ANTHROPIC_API_KEY": "k"})
    assert out == {"assessment": "a"} and seen["h"]["x-api-key"] == "k" and seen["b"]["messages"][0]["content"][0]["type"] == "image"

def test_provider_http_error_and_non_json(tmp_path, monkeypatch):
    import httpx
    _mock_http(monkeypatch, lambda req: httpx.Response(429, json={"error": "quota"}))
    out, _ = _run(monkeypatch, tmp_path, {"GEMINI_API_KEY": "gk"}); assert out == {"error": "HTTPStatusError 429"}
    _mock_http(monkeypatch, lambda req: httpx.Response(200, json={"message": {"content": "no json here"}}))
    out, _ = _run(monkeypatch, tmp_path, {"OLLAMA_MODEL": "m"}); assert out == {"raw": "no json here"}

def test_mock_provider_needs_no_network(tmp_path, monkeypatch):
    out, _ = _run(monkeypatch, tmp_path, {"LLM_PROVIDER": "mock"}); assert "آزمایشی" in out["assessment"]

def test_env_file_loader(tmp_path, monkeypatch):
    import main
    (tmp_path / ".env").write_text('# c\nFOO_X="bar"\nBAZ_Y=1\n', encoding="utf-8")
    monkeypatch.chdir(tmp_path); monkeypatch.delenv("FOO_X", raising=False); monkeypatch.setenv("BAZ_Y", "keep")
    main.load_env(); import os; assert os.environ["FOO_X"] == "bar" and os.environ["BAZ_Y"] == "keep"
    monkeypatch.delenv("FOO_X", raising=False)

def test_csv_injection_neutralised(client):
    post(client, label="=HYPERLINK(\"http://x\")")
    assert "'=HYPERLINK" in client.get("/api/export.csv").text


def test_export_zip_contains_csv_and_images(tmp_path):
    import zipfile
    c = TestClient(create_app(tmp_path, token="tk"))
    h = {"X-Token": "tk"}
    for _ in range(2):
        assert c.post("/api/findings", data=FORM, files={"image": ("f.jpg", jpg(), "image/jpeg")}, headers=h).status_code == 200
    assert c.get("/api/export.zip").status_code == 401
    r = c.get("/api/export.zip", headers=h); assert r.status_code == 200
    z = zipfile.ZipFile(io.BytesIO(r.content)); names = z.namelist()
    assert "findings.csv" in names and len([n for n in names if n.startswith("images/")]) == 2
    assert z.testzip() is None and z.read(next(n for n in names if n.startswith("images/")))[:3] == b"\xff\xd8\xff"

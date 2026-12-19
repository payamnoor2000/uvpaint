import os, io, json, uuid, sqlite3, base64, hashlib, logging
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
    con=db(); con.close()
    yield

app = FastAPI(title="UV Paint Inspector API", version="1.0.0", lifespan=lifespan)
app.add_middleware(CORSMiddleware, allow_origins=os.getenv("CORS_ORIGINS", "*").split(","), allow_methods=["*"], allow_headers=["*"])

@app.middleware("http")
async def access_code_guard(request: Request, call_next):

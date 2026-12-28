"""
Local HTTP front for the TTS engines (tts_core.py), used by docker compose.

On AWS the same engines run as a Lambda function instead (lambda_function.py).
"""

from fastapi import FastAPI, HTTPException
from fastapi.responses import Response
from pydantic import BaseModel, Field

import tts_core

app = FastAPI(title="Board Game Rule Assistant TTS", docs_url=None, redoc_url=None)


class SynthesizeRequest(BaseModel):
    text: str = Field(min_length=1)
    # 1.0 is the voice's natural pace; >1 slows down, which helps for rules text.
    length_scale: float = Field(default=1.06, ge=0.5, le=2.0)
    # False while the backend knows Gemini's daily quota is spent.
    allow_gemini: bool = True
    gemini_model: str | None = None
    gemini_voice: str | None = None


@app.get("/health")
def health() -> dict:
    return {"status": "UP", "gemini": tts_core.GEMINI_ENABLED}


@app.post("/synthesize")
def synthesize(request: SynthesizeRequest) -> Response:
    try:
        mp3, engine, blocked_until = tts_core.synthesize(
            request.text, request.length_scale, request.allow_gemini, request.gemini_model, request.gemini_voice,
        )
    except tts_core.NothingToSay as error:
        raise HTTPException(status_code=400, detail=str(error)) from error
    except tts_core.TextTooLong as error:
        raise HTTPException(status_code=413, detail=str(error)) from error
    headers = {"X-TTS-Engine": engine}
    if blocked_until:
        headers["X-Gemini-Blocked-Until"] = str(blocked_until)
    return Response(content=mp3, media_type="audio/mpeg", headers=headers)

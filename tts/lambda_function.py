"""
AWS Lambda entry point for the TTS engines (tts_core.py).

The backend invokes this synchronously from one of its background runs with the
summary text and an S3 location. The MP3 is written straight to the bucket, so
only a small JSON reply travels back (a Lambda response is capped at 6 MB).
"""

import logging

import boto3

import tts_core

LOG = logging.getLogger("tts")
LOG.setLevel(logging.INFO)

_s3 = boto3.client("s3")


def handler(event: dict, _context) -> dict:
    text = event.get("text") or ""
    bucket, key = event.get("bucket"), event.get("key")
    if not bucket or not key:
        return {"error": "bucket and key are required"}
    try:
        mp3, engine, blocked_until = tts_core.synthesize(
            text,
            float(event.get("length_scale") or 1.06),
            bool(event.get("allow_gemini", True)),
            event.get("gemini_model"),
            event.get("gemini_voice"),
        )
    except (tts_core.NothingToSay, tts_core.TextTooLong) as error:
        return {"error": str(error)}
    _s3.put_object(Bucket=bucket, Key=key, Body=mp3, ContentType="audio/mpeg")
    LOG.info("Stored %d bytes of narration at s3://%s/%s (%s)", len(mp3), bucket, key, engine)
    return {
        "engine": engine,
        "content_type": "audio/mpeg",
        "bytes": len(mp3),
        "gemini_blocked_until": blocked_until,
    }

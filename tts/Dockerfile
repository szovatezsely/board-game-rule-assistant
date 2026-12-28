# ---------------------------------------------------------------------------
# Local TTS service (docker compose): FastAPI in front of tts_core.py.
# ---------------------------------------------------------------------------
FROM python:3.12-slim AS service

WORKDIR /app

RUN apt-get update \
    && apt-get install --no-install-recommends -y curl ca-certificates \
    && rm -rf /var/lib/apt/lists/*

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

# Bake the voice into the image so a fresh `docker compose up` needs no
# runtime download and the container works with no outbound network at all.
ARG PIPER_VOICE=hu_HU-anna-medium
ARG PIPER_VOICE_URL=https://huggingface.co/rhasspy/piper-voices/resolve/main/hu/hu_HU/anna/medium
RUN mkdir -p /models \
    && curl -fSL "${PIPER_VOICE_URL}/${PIPER_VOICE}.onnx" -o "/models/${PIPER_VOICE}.onnx" \
    && curl -fSL "${PIPER_VOICE_URL}/${PIPER_VOICE}.onnx.json" -o "/models/${PIPER_VOICE}.onnx.json"

COPY tts_core.py app.py ./

ENV PIPER_MODEL=/models/hu_HU-anna-medium.onnx
EXPOSE 8200

# One worker: Piper holds a non-thread-safe ONNX session per process.
CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8200", "--workers", "1"]

# ---------------------------------------------------------------------------
# AWS Lambda package (deploy/aws/deploy.sh copies /package out and zips it).
# Built for the x86_64 python3.12 runtime. Piper, onnxruntime, numpy and the
# voice come to about 215 MB unpacked, inside Lambda's 250 MB limit for a zip,
# so no container registry is needed.
# ---------------------------------------------------------------------------
FROM service AS lambda-package

COPY requirements-lambda.txt .
RUN pip install --no-cache-dir --only-binary=:all: \
        --platform manylinux2014_x86_64 --platform manylinux_2_28_x86_64 \
        --python-version 3.12 --implementation cp \
        --target /package -r requirements-lambda.txt \
    && rm -rf /package/bin \
    && find /package -type d -name "__pycache__" -prune -exec rm -rf {} + \
    && find /package -type d -name "tests" -prune -exec rm -rf {} + \
    # Only Hungarian is spoken: drop the other languages' pronunciation
    # dictionaries (English stays for loanwords) and the lazily loaded Hebrew
    # model, which leaves headroom under the 250 MB limit.
    && find /package/piper/espeak-ng-data -maxdepth 1 -name "*_dict" ! -name "hu_dict" ! -name "en_dict" -delete \
    && rm -rf /package/piper/hebrew \
    && mkdir -p /package/models \
    && cp /models/* /package/models/ \
    && cp tts_core.py /package/ \
    && du -sh /package
COPY lambda_function.py /package/

# Just the package, for `docker build --output`.
FROM scratch AS lambda-export
COPY --from=lambda-package /package /package

# CineVault AniWorld provider sidecar.
#
# Internal-only: publishes no host port and is reached exclusively by
# `cinevault-backend` over the private `cinevault_internal` Docker network.
#
# Chromium (via patchright) is required because a few hosters (notably VOE)
# gate stream extraction behind a browser challenge. That is what makes this
# image ~1.2-1.6 GB; the plain API surface alone would need ~200 MB.

FROM python:3.12-slim

ENV PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    ANIWORLD_INSTALL_FOLDER=/data \
    HOME=/home/aniworld

RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        ca-certificates \
        curl \
        ffmpeg \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

COPY requirements.txt ./
RUN pip install -r requirements.txt

# Browser runtime for CAPTCHA/challenge-gated hosters (patchright = playwright fork).
RUN patchright install --with-deps chromium

COPY app.py ./

RUN useradd --create-home --uid 10001 aniworld \
    && mkdir -p /data \
    && chown -R aniworld:aniworld /data /home/aniworld /app

USER aniworld

EXPOSE 8095

HEALTHCHECK --interval=30s --timeout=10s --start-period=40s --retries=3 \
    CMD curl -fsS http://127.0.0.1:8095/ >/dev/null || exit 1

CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8095", "--timeout-keep-alive", "75"]

# CineVault AnimeTosho DDL resolver sidecar.
#
# Internal-only: publishes no host port and is reached exclusively by
# `cinevault-backend` over the private `cinevault_internal` Docker network.
#
# A real Chromium (via patchright) is required because GoFile, BuzzHeavier,
# AkiraBox and MultiUp all gate downloads behind a JS challenge, Turnstile or
# an SPA. That is what makes this image ~1.2-1.6 GB.

FROM python:3.12-slim

# Install Chromium into a shared path (as root) that the runtime user can read.
ENV PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    PLAYWRIGHT_BROWSERS_PATH=/ms-playwright

RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        ca-certificates \
        curl \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

COPY requirements.txt ./
RUN pip install -r requirements.txt

RUN patchright install --with-deps chromium \
    && chmod -R 755 /ms-playwright

COPY app.py ./

RUN useradd --create-home --uid 10002 resolver \
    && chown -R resolver:resolver /app

USER resolver

# Keep runtime home inside the image (browser path is already set globally).
ENV HOME=/home/resolver

EXPOSE 8097

HEALTHCHECK --interval=30s --timeout=10s --start-period=40s --retries=3 \
    CMD curl -fsS http://127.0.0.1:8097/ >/dev/null || exit 1

CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8097", "--timeout-keep-alive", "75"]

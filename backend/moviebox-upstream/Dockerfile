# Dedicated Dockerfile for deploying solo12345689/moviebox-internal-api on CineVault's
# private `cinevault_internal` Docker network (port 8000, NOT publicly exposed).
#
# Built using context `${MOVIEBOX_REPO_PATH:-/opt/moviebox-internal-api}` from docker-compose.ec2.yml.
# Intentionally omits ffmpeg transcoding; Android Media3 streams directly from CDN URLs.

FROM python:3.12-slim

WORKDIR /app

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10002 --create-home moviebox

COPY requirements.txt* ./
RUN if [ -f requirements.txt ]; then \
      pip install --no-cache-dir -r requirements.txt; \
    else \
      pip install --no-cache-dir fastapi uvicorn[standard] httpx; \
    fi

COPY --chown=moviebox:moviebox . .

# The upstream lazily writes `local_history.json` beside its sources, and WORKDIR
# itself is created root-owned. Make /app writable by the runtime user.
RUN chown -R moviebox:moviebox /app

USER moviebox

ENV PYTHONUNBUFFERED=1
ENV HOST=0.0.0.0
ENV PORT=8000

# Internal service port ONLY — never publish directly to the public internet.
EXPOSE 8000

HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
  CMD curl -fsS http://127.0.0.1:8000/openapi.json || curl -fsS http://127.0.0.1:8000/health || exit 1

CMD ["uvicorn", "moviebox_api_server:app", "--host", "0.0.0.0", "--port", "8000"]

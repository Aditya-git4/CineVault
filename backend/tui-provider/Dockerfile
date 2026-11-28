# syntax=docker/dockerfile:1
# Multi-stage AMD64 build for CineVault optional headless Rust provider service.
# Contains NO terminal UI (Ratatui), NO local media players (mpv/VLC), and NO ffmpeg transcoding.

FROM rust:1.85-slim AS builder

WORKDIR /usr/src/app
RUN apt-get update && apt-get install -y --no-install-recommends pkg-config ca-certificates && rm -rf /var/lib/apt/lists/*

COPY Cargo.toml ./
COPY src ./src

RUN cargo build --release --locked 2>/dev/null || cargo build --release

FROM debian:bookworm-slim AS runtime

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 --create-home cinevault

WORKDIR /app
COPY --from=builder /usr/src/app/target/release/cinevault-tui-provider /usr/local/bin/cinevault-tui-provider
COPY LICENSE-MIT LICENSE-APACHE NOTICE ./

USER cinevault

ENV TUI_HOST=0.0.0.0
ENV TUI_PORT=8090
ENV RUST_LOG=info

# Internal service port only — never publish directly to the public internet.
EXPOSE 8090

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
  CMD curl -fsS http://127.0.0.1:8090/healthz || exit 1

CMD ["cinevault-tui-provider"]

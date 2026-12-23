# syntax=docker/dockerfile:1.7
# Pavlok relay server — Rust (axum) 版。他の duxca サービス（river / webrtc）と
# 同じく、ビルダーは rust:1.96.0-trixie、実行側は debian:trixie-slim の
# マルチステージ構成にする。
FROM rust:1.96.0-trixie AS builder

WORKDIR /app

COPY . .

RUN \
  --mount=type=cache,target=/usr/local/cargo/registry,sharing=locked \
  --mount=type=cache,target=/app/target,sharing=locked \
  cargo build --locked --release && \
  cp target/release/pavlok-relay /pavlok-relay

FROM debian:trixie-slim

WORKDIR /app

# 外向きの TLS 接続は行わない（待ち受け専用で、TLS は前段の Cloudflare
# Tunnel が終端する）ため、CA 証明書は入れない。
COPY --from=builder /pavlok-relay /app/pavlok-relay

LABEL org.opencontainers.image.source="https://github.com/duxca/pavlok.duxca.com"

# コンテナ内では全インターフェースで待ち受ける。
# 公開範囲は compose.yaml 側の 127.0.0.1 バインドで絞る
ENV LISTEN_HOST=0.0.0.0 \
    LISTEN_PORT=17611
EXPOSE 17611

USER 10001:10001
CMD ["/app/pavlok-relay"]

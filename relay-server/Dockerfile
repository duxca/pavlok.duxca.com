# Pavlok relay server — Python 標準ライブラリのみで動作する
FROM python:3.12-slim

RUN useradd --system --no-create-home --uid 10001 pavlok
WORKDIR /app
COPY server.py /app/server.py

# コンテナ内では全インターフェースで待ち受ける。
# 公開範囲は compose.yaml 側の 127.0.0.1 バインドで絞る
ENV LISTEN_HOST=0.0.0.0 \
    LISTEN_PORT=17611
EXPOSE 17611

USER pavlok
CMD ["python3", "/app/server.py"]

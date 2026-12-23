# Pavlok リレーサーバ

Pavlok ブリッジアプリと Muse の間を中継する自前 HTTP サーバ。本体は Rust（axum）実装の `src/main.rs` で、Docker コンテナとして duxca 上で稼働し、`https://pavlok.duxca.com` で公開している。プロトコル仕様（エンドポイント、認証、seq と有効期限の意味論）は当初の Python 実装 `server.py` と互換に保ってあり、`server.py` は systemd 側の巻き戻し用として残してある。送信側クライアントは `publish.py`。

デプロイは GitHub Actions（`.github/workflows/deploy.yml`）が担い、main への PR がマージされたときにだけ走る。配置先や資格情報、巻き戻し手順などの運用記録は、このリポジトリの外にある DEPLOY.md にまとめている。

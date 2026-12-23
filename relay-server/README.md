# Pavlok リレーサーバ

Pavlok ブリッジアプリと Muse の間を中継する自前 HTTP サーバ。`server.py` が本体で、Python 標準ライブラリのみで動作する。duxca 上では Docker コンテナとして稼働し、`https://pavlok.duxca.com` で公開している。

デプロイは GitHub Actions（`.github/workflows/deploy.yml`）が担い、main への PR がマージされたときにだけ走る。配置先や資格情報、巻き戻し手順などの運用記録は、このリポジトリの外にある DEPLOY.md にまとめている。

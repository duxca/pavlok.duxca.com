# pavlok.duxca.com

Pavlok 2 をインターネット経由で操作するための自前リレーと、Android 側ブリッジアプリのリポジトリ。

## 構成

| ディレクトリ | 内容 |
|---|---|
| `relay-server/` | コマンド配送サーバ。publish された命令（ping / zap / vibrate / beep）をキューに保持し、ブリッジが long poll で受け取り、ack で成否を返す。Python 標準ライブラリのみ |
| `bridge-app/` | Android ブリッジアプリ。BLE で Pavlok 2 と接続を維持し、リレーを購読して命令を実行する。localhost API（127.0.0.1:17603、トークン認証つき）も持つ |

## 秘密情報の扱い

トークンや署名鍵の実値は、このリポジトリには一切含まれない。

- サーバのトークンは `server.env`（雛形: `relay-server/server.env.example`）から環境変数で渡す
- クライアントのトークンは `client.env`（雛形: `relay-server/client.env.example`）に置く
- ブリッジの接続先デバイスは、アプリの外部ファイル領域に置く `device.txt`（雛形: `bridge-app/device.txt.example`）で指定する。リレーの購読トークンは同じ領域の `relay-token.txt`、localhost API のトークンは `token.txt`
- アプリの署名鍵 `bridge.keystore` はリポジトリに入れない。ビルド時は環境変数 `PAVLOK_KEYSTORE_PASSWORD` でパスワードを渡す

## サーバの動かし方

Docker を使う場合（推奨）:

```sh
cd relay-server
cp server.env.example server.env   # 実値に書き換え、chmod 600
docker compose up -d --build
```

systemd を使う場合は `relay-server/pavlok-relay.service` を配置する。サーバは既定で 127.0.0.1:17611 で待ち受ける。前段に HTTPS のリバースプロキシやトンネルを置く前提の構成である。

クライアントは `publish.py` を使う。

```sh
cp client.env.example client.env   # 実値に書き換え、chmod 600
python3 publish.py ping
python3 publish.py zap 30
python3 publish.py state
```

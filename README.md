# OMLight

OI.Share 代替の軽量カメラアプリ。公開 OPC プロトコルのクリーンルーム実装。

カメラの Wi-Fi につないで、写真の一覧・保存・撮影ができる。余計な機能なし。

## 使い方

1. カメラの Wi-Fi に接続 (カメラの液晶に表示される SSID)
2. アプリを開く → 自動で接続
3. 写真タブで選んで保存、撮影タブでリモート撮影

[リリース](https://github.com/nico2525nn/omlight/releases)から APK を入手。

## 特徴

- カメラ通信だけカメラ Wi-Fi に流し、普段の通信を邪魔しない
- バックグラウンド転送 (中断しても後で再開できる)
- 転送の完全性保証 (サイズ・形式検証、壊れたファイルは保存しない)
- RAW (ORF) 含め原本のまま保存

## 対応機種

- E-M5 Mark II: 実機確認済み
- その他 OM-D / PEN / OM 系: 仕組み上は対応 (未検証、報告歓迎)

## 開発

```sh
cd omlight
./gradlew :app:assembleDebug          # ビルド
./gradlew :app:testDebugUnitTest      # テスト
python3 mockcam.py --port 8080       # モックカメラ (エミュレータ用)
```

## カメラ調査 (Termux OK)

```sh
python3 camprobe.py                  # 読み取り専用の全取得
python3 camprobe.py --shoot          # テスト撮影あり
python3 camprobe.py --live 30        # ライブビュー30枚
python3 camprobe.py --deep           # カメラ設定も取得
```

カメラの Wi-Fi につないで実行。結果は `camprobe-日時/` に保存。
stdlib のみ、pip 不要。

詳細は [`OMLight_OPC_Protocol_Guide_JA.md`](OMLight_OPC_Protocol_Guide_JA.md)。

## 構成

```
opc/        プロトコル層 (Android 非依存・JVM テスト可)
            OpcHttp      HTTP 輸送 (UA ネゴシエーション、503 再試行、キャンセル可能)
            CameraProfile  command list から機種差を接続時に一度だけ決定
            ModeGate     PLAY/REC/SHUTTER のモード排他 (同モードは共有、別モードは待つ)
            OpcCamera    一覧・サムネ・プレビュー・撮影・ライブビュー・プロパティ
net/        カメラ Wi-Fi の発見・参加・ソケットのバインド
session/    接続の唯一の持ち主。リンク断を検知して自動再接続
transfer/   保存キュー (ジャーナル付き)、Range 再開、検証、MediaStore 公開
ui/         Compose (Material 3 Expressive)
```

## 純正との整合

純正 OI.Share v1.5 (APK 静的解析、[`research/apk_protocol_gap_report_JA.md`](research/apk_protocol_gap_report_JA.md)) に合わせている:

- 接続順は `get_caminfo` (応答確認・3 回再試行) → `get_connectmode` → `get_commandlist` → `switch_cammode?mode=play` → `set_utctimediff`。ワンタイム接続では最後の 2 つを送らない
- UA は `OI.Share v2` 固定。命令は `switch_cammode` / `starttake` / `ctrlzoom` 系のみ (純正に無い AIR 系の命令は使わない)
- 撮影可否は `get_connectmode` / `switch_cammode` / `exec_takemotion` / `exec_takemisc` / `get_camprop` が全て一覧にあるかで判定
- `playmodeonly_private` では `set_timeout` を約 300 秒ごとに送る
- カメラの QR (`OIS1/2/3`) と WPA3 に対応
- 版数 2.20 の機種だけ DIR などを URL エンコードする

実機未確認: シャッターの 1st2ndpush 方式、TCP 65000 のイベント、BLE (未実装)。

## 入れない CGI

以下は危険・無意味のため使わない:

| CGI | 理由 |
|---|---|
| `fwup_*` | ファームウェア更新。失敗=文鎮化。純正に任せる |
| `send_agpsassistdata`, `update_agpsassistdata` | A-GPS 書き込み。効果不明・副作用あり |
| `clear_cameralogdata` | カメラ内ログ消去。消す理由がない |
| MySet 書き戻し | 検証できないバイナリをカメラ設定に書くため保留 |

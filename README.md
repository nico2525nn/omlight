# OMLight

OM SYSTEM / OLYMPUS カメラ用の軽量 Wi-Fi アプリ（OI.Share 代替）。
カメラの Wi-Fi につないで、写真の一覧・保存・リモート撮影ができます。

APK は [Releases](https://github.com/nico2525nn/omlight/releases) から。Android 10 以降。

## できること

- 写真・RAW (ORF)・動画を原本のまま保存（バックグラウンド転送、中断しても続きから再開）
- ライブビューを見ながらリモート撮影（露出・ISO・WB・ズーム・セルフタイマー）
- カメラの QR コードで接続（WPA3 対応）
- カメラ通信だけをカメラ Wi-Fi に流すので、スマホの普段の通信はそのまま

## 対応機種

E-M5 Mark II で実機確認済み。ほかの OM-D / PEN / OM SYSTEM 機も同じ仕組みで動く想定です（動作報告歓迎）。

## 開発

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest
python3 tools/mockcam.py --port 8080   # エミュレータ用の偽カメラ
python3 tools/camprobe.py              # 実機の応答を収集（カメラ Wi-Fi 上で実行）
```

## 動作環境・ビルド要件

- Android 8.0（API 26）以上。target/compileSdk 36
- JDK 17、Android Gradle Plugin 8.13.2、Kotlin 2.2.10、Gradle 8.14.3（wrapper同梱）

## 権限

カメラWi-Fiへの接続と転送のために以下を使います。

- 位置情報・付近のWi-Fiデバイス：カメラのWi-Fiアクセスポイントへの接続（Androidの仕様上必要。位置情報の収集には使いません）
- カメラ：接続用QRコードの読み取り
- 通知・フォアグラウンドサービス：バックグラウンド転送の継続と進捗表示
- ネットワーク状態の変更・WakeLock：カメラ通信のルーティング維持と転送中のスリープ防止

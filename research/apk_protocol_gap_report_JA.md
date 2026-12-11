# OI.Share v1.5.0（versionCode 157）純正 APK と OMLight の通信差分調査レポート（改訂版）

- 作成日: 2026-12-11（改訂）
- 対象 APK: `com.omdigitalsolutions.oishare_v157.apk`（sha256 `bf5cbf075c76116c1ca3c05c586962fecd11096970f8ecd68ad3e695add329bf`、20,423,505 バイト）
  - manifest: versionName 1.5.0 / versionCode 157 / minSdk 30 / targetSdk 36 / package `com.omdigitalsolutions.oishare`
  - 単一の `classes.dex`（sha256 `596035c7e7a7b6f09bd59348cf4055f6743fc6ec3e574e0d19a9199e58e3aea7`）
- 対象 OMLight（現行）: **HEAD `0648d90`**（「Rewrite: layered protocol/session/transfer core + M3 Expressive UI」）。作業ツリーはクリーン。
  - 比較の出典として前版 **`8754219`**（`cam/` 配下の旧実装）を使う。旧版の行番号は「前版」と明記する。
- 前回版との関係: 初版は `8754219` を基準に書いた。その後のコミット `0648d90` で `cam/` は `opc/`・`session/`・`transfer/`・`net/` に置き換わり、初版の指摘の一部は解消、一部は残存、一部は形を変えて残っている。本版は現行 `0648d90` 基準で状況を更新した。
- 注意: `0648d90` のツリーには、この研究レポートの作成途中版（`research/apk_protocol_gap_report_JA.md`）が含まれている。コミットは私が行ったものではない。本版（現在のファイル）は未コミットで、`0648d90` の版とは内容が異なる。
- 方法: jadx 1.5.7 で `classes.dex` をデコンパイル（APK は実行していない）。dex の文字列テーブル抽出、主要クラスの手読み、OMLight（`0648d90` と `8754219`）との突き合わせ。コードは転載せず、プロトコル上の事実（CGI 名、パラメータ、順序、ポート、フォーマット、分岐条件）のみ記述する。
- 凡例:
  - **[確認]** … 純正 APK の文字列またはコードで確認した（根拠を併記）。
  - **[推定]** … 状況証拠からの推定。
  - **[未確認]** … 実機または別資料が必要。
  - 現行の状況欄: **解消** / **一部解消** / **残存** / **新規** / **該当なし（機能削除）**
- クラス名は jadx の出力名（R8 による難読化名を含む）で記す。例: `J2.b#d1` は `J2/b.java` の `d1()`。
- OMLight の参照は `omlight/app/src/main/java/com/omlight/` からの相対パス（例: `opc/OpcCamera.kt`）。

---

## 1. 要約

### 1.1 結論

1. 純正の接続は「`get_connectmode` →（`get_caminfo` で接続確認）→ `get_commandlist` → 条件付きで `switch_cammode?mode=play` → `set_utctimediff`」の一本道。分岐は **接続モード（`connectmode` の文字列: `private` / `onetime` / `playmodeonly_private`）** と **`caminfo` / `commandlist` の機能フラグ** で行い、機種名での分岐はほぼ無い（特例 1 件 `SH-2`、UI 表示 1 件 `OM-3` 系・`PEN`）。
2. 純正 APK には `OlympusCameraKit`、`start_pushevent`、`stop_pushevent`、`switch_cameramode`、`newstarttake`、`newstartmovietake`、`newstopmovietake`、`newctrlzoom`、`changelvqty`、`playmaintenance`、`exec_protect`、`get_imageinfo`、`get_movplaytime`、`switch_commpath` が **1 件も無い**（dex 文字列 0 件）。`0648d90` にはこのうち `start_pushevent` / `stop_pushevent`・`switch_cameramode`・`newstarttake` / `newstartmovietake`・`newctrlzoom`・`playmaintenance`・`exec_protect`・`get_movplaytime`・`OlympusCameraKit` が残っている（4.5 節）。
3. 純正の対応判定は、commandlist に `get_connectmode` / `switch_cammode` / `exec_takemotion` / `exec_takemisc` / `get_camprop` の 5 語が全て含まれるかで行い、欠けると「サポート外」（リモコン/レリーズ画面の入口）。`0648d90` の能力判定は「一覧が空なら何でも許可」の方針で、この 5 語の判定は無い。
4. Wi-Fi 参加は WifiNetworkSpecifier 一本（minSdk 30）。`NET_CAPABILITY_INTERNET` を外す点は `0648d90` で対応済み。WPA3-SAE、BSSID、カメラ QR の `OIS1/2/3` 形式は未対応。
5. イベント通知は、純正では CGI で開始せず、シャッターモード成功後に **`192.168.0.10:65000` へ直接 TCP 接続** する（フレームヘッダ 4 バイト）。`0648d90` は 65000 を採用したが、開始は `start_pushevent` を宣言する機種に限られ、既知の OM-D 系 commandlist（fixture 2 種）には宣言が無いため、実際には開始されない。ヘッダも 6 バイトのまま。
6. BLE は純正が実装している（電源 ON、パスコード、リモコンモード、BLE シャッター）。`0648d90` も未実装。
7. 純正は HTTP を単一キューで直列化する。`0648d90` は最大 4 並列（直列ではない）。

### 1.2 不足点トップ 10（現行 `0648d90` 基準、優先度順）

優先度: **P0** = 確定バグ・データ破損。**P1** = 機種・モードによって失敗しうる。**P2** = 診断・品質・効率。

| 順 | 優先度 | 状況 | 不足・誤り | 影響 | 現行の根拠（0648d90） | 純正の根拠 |
|---|---|---|---|---|---|---|
| 1 | P1 | 残存 | One-Time（`onetime`）接続でも `switch_cammode?mode=play` と `set_utctimediff` を送る。純正は onetime でこの 2 つを省略する。 | ワンタイム接続で接続失敗の恐れ（要実機確認） | `opc/OpcCamera.kt` の `connect()`（`gate.with(PLAY)`、`syncClock()`）。`opc/ModeGate.kt` に onetime の例外なし | `J2.a#u0`、`J2.a#A0`、`J2.d#B` |
| 2 | P1 | 残存（形を変えた） | イベント受信が実質無効。開始は `start_pushevent` を宣言する機種のみ（既知の OM-D 系 fixture には宣言なし）。フレームは 6 バイトヘッダ（純正は 4 バイト）。シャッターモード後の 65000 直結は未実装。 | イベント（撮影完了、AF 結果など）が届かない。届いても誤解析の恐れ | `opc/OpcCamera.kt` の `events()`（`profile.pushEvents` 条件）、`opc/PushEvents.kt:44`（`ByteArray(6)`）、`session/CameraSession.kt:201-214` | `RemoconReleaseActivity#E2` / `#m2`、`p071r2.d`、`#C2` |
| 3 | P1 | 残存 | 方言の残骸（AIR 系の名前）。`takeMotion` は `starttake` の HTTP エラー（503 を含む）で `newstarttake` へ切り替える。ほかに `switch_cameramode`、`playmaintenance`（AIR 判定時）、`exec_protect`（UI の保護ボタンから呼ばれる）、`get_movplaytime`（秒数のフォールバック）、`start_pushevent` / `stop_pushevent`、`newctrlzoom`、`newstartmovietake`。 | 404 や拒否で失敗、保護は確実に失敗、503 時の誤った切替 | `opc/OpcCamera.kt:267-283`（`takeMotion`）、`opc/CameraProfile.kt:62-63, 75-81, 84, 103-104, 111`、`ui/gallery/ViewerScreen.kt:165,170` | 純正の dex に 0 件（付録 B） |
| 4 | P1 | 残存 | 能力判定が「一覧が空なら許可」（`Capabilities.allows`）。必須 5 語の判定と版数（`<version>`）による分岐が無い。 | 非対応機で中途半端に動く。版数により画面の対応が変わる純正の挙動を再現できない | `opc/Capabilities.kt:20-33`、`opc/CameraProfile.kt:66-123`（版数を参照しない） | `p011c2.F#X`、`RemoconActivity#checkSupportVersion`、`RemoconActivity#Y1` |
| 5 | P1 | 残存 | UA の切替。handshake の失敗（タイムアウト、400〜404）で `OlympusCameraKit` に切り替える。純正は全 HTTP で `OI.Share v2` 固定。 | 応答が不安定な機種での不要な再試行。純正と違う UA を送る | `opc/OpcHttp.kt:74-90`（`handshake()`）、`opc/Models.kt:19-20`（`UA_SPEC`） | `oishare.a#c`（UA は `http://192.168.0.10/` で始まる URL のみ） |
| 6 | P1 | 残存 | 動画ストリーム停止後の Wi-Fi 起こしが無い（`WifiWakeupAtUdpStop=need` の機種）。keep-alive は接続時に 1 回だけ、全モードで送る。純正は `playmodeonly_private` かつ `set_timeout` 対応時のみ約 300 秒ごと。 | 機種依存で停止後の応答不能、長い転送中の切断の恐れ | `opc/OpcCamera.kt` の `keepAlive()`（525-528）。wake の処理は無い | `I2.i#l` / `#i` / `#h`、`trans.b`（状態 3 の 1 秒後） |
| 7 | P1 | 一部解消 | Wi-Fi 参加の不足: WPA3-SAE（セキュリティ種別 2）と BSSID に未対応。カメラ QR の `OIS1/2/3` を解釈しない（`net/WifiQr.kt` は `WIFI:` のみ）。 | QR から接続できない。WPA3 の機種で接続できない恐れ | `net/CameraNetwork.kt:111-113`（`setWpa2Passphrase` のみ）、`net/WifiQr.kt:17-66` | `J2.e#W`、`com.omdigitalsolutions.oishare.f#b`、`J2.e#Y` |
| 8 | P1 | 新規（不整合） | `playmodeonly_private` が `ConnectMode.UNKNOWN` になる。純正の `C()` / `D()` 相当の扱い（手順 4 の省略、電源 OFF の `withble`、keep-alive の条件）が効かない。 | 当該モードの機種で keep-alive や電源 OFF の挙動が純正と違う | `opc/Models.kt:47-52`（`ConnectMode.of`） | `J2.d#C`、`J2.d#D`、`I2.i#h` |
| 9 | P1 | 残存 | シャッターの既定が 2 段式（`1stpush` → `2ndpush` → `2ndrelease` → `1strelease`）。純正の既定（非ラッチ時）は `1st2ndpush` → `2nd1strelease`。 | 一部の機種で押下が効かない、または遅い恐れ（要実機比較） | `opc/OpcCamera.kt:289-303`（`shutterRelease`） | `RemoconReleaseActivity#R2` / `#(1401 行付近)`、`#y2` |
| 10 | P2 | 残存 | 非 200 応答の本文を読まない。`HttpStatusException` は本文を持たない。`<errorcode>` を読むのは 200 の本文だけ。 | 失敗原因が失われ、現場での診断ができない | `opc/OpcErrors.kt:13-21`、`opc/OpcHttp.kt:105-109` | `oishare.a`（非 200 の本文から `<errorcode>`）、`track.b#f` |

P2 の残りの項目（トップ 10 外）: 同時実行（最大 4、純正は直列、`opc/OpcHttp.kt:193`）。一覧の DCF フィルタ（`100__TSB` 除外、名前の正規表現）が無い（`opc/OpcCamera.kt:90-108`）。サムネイルの `X-Movie-Stream` / `X-GPS-Tag` / `X-Exceed-4GB` を読まない（`opc/OpcCamera.kt:117-125`）。`X-Exceed-4GB` の動画の除外が無い。プレビューは `size=1920`（純正は 1024）で、RAW の対応フラグを見ない（`opc/OpcCamera.kt:131-152`）。`caminfo` のフラグは `CameraInfo.raw` に保存されるが、どこでも使っていない（`opc/OpcParse.kt:158-161`）。EXIF 先頭と再開ダウンロードは `Range` を使う（純正は使わない、実機で要確認）。接続時の順序が純正と違う（純正は `get_caminfo` が最初）。BLE は未実装。保護ボタンが UI に出ている（`ui/gallery/ViewerScreen.kt:165,170`）。

### 1.3 前版（`8754219`）からの変化

| 前版の指摘 | 0648d90 での状況 | 根拠 |
|---|---|---|
| マイセット送信のバイナリ破損（P0） | **該当なし（機能削除）**。`myset` の参照は 0 件。 | `git grep -i myset HEAD -- omlight/app/src/main/java` が 0 件 |
| `changelvqty` を呼ぶ | **解消**（参照 0 件） | 同上 |
| `get_imageinfo` を呼ぶ | **解消**（コメントのみ） | `opc/PhotoInfo` 相当の注釈（`media/PhotoInfo.kt:10`） |
| 削除の前に管理モードへ切り替える | **一部解消**。PRIVATE 経路では `PLAY` のまま（`adminMode()` は AIR 判定時のみ `MAINTENANCE`） | `opc/OpcCamera.kt:229-246` |
| Wi-Fi 参加で `INTERNET` を外さない | **解消**（`removeCapability(NET_CAPABILITY_INTERNET)`） | `net/CameraNetwork.kt:116` |
| Wi-Fi 参加が無期限に待つ | **一部解消**（60 秒で打ち切り。純正は 30 秒） | `net/CameraNetwork.kt:131` |
| 読み取りの 503 を扱わない | **解消**（読み取りのみ、4 回まで再試行） | `opc/OpcHttp.kt:174-184` |
| 接続の再試行・Wi-Fi 喪失時の再接続がない | **解消**（バックオフ 1・2・4・8 秒で再接続、Wi-Fi 喪失を監視） | `session/CameraSession.kt:217-233`、`:248` |
| `caminfo` を model だけ取る | **一部解消**（全体を `raw` に保存。ただし使っていない） | `opc/OpcParse.kt:158-161` |
| ライブビュー RTP の JPEG 開始位置 | 維持。拡張長の誤申告に対して SOI を探す処理を追加 | `opc/RtpJpegAssembler.kt:25-43` |
| 同時実行 | 変化（OkHttp の既定 5 → 上限 4） | `opc/OpcHttp.kt:46-49, 193` |
| 映像停止後の Wi-Fi 起こし | 残存 | 6.2 の 6 を参照 |

---

## 2. 純正の接続シーケンス（機種・モード別）

### 2.1 主要クラス（早見、純正 APK）

| クラス（jadx 名） | 役割 | 根拠 |
|---|---|---|
| `J2.c` | 接続ヘルパ。常に `J2.b` を生成する | `J2/c.java` |
| `J2.b` | 接続フロー本体（`d1` で開始、`g1` / `f1` / `e0` / `a0` / `i1` / `z0` と続く） | `J2/b.java` |
| `J2.a` | 基底。各 CGI 呼び出し（`O`、`w0`、`y0`、`s0`、`u0`、`n0`、`b0`、`A0`）とコールバック（`r`、`s`、`d`、`t`、`n`、`u`） | `J2/a.java` |
| `J2.e` | Wi-Fi 参加（WifiNetworkSpecifier）。`OIShareApplication#Q` が生成する唯一の実装 | `J2/e.java`、`OIShareApplication.java:819-826` |
| `J2.d` | Wi-Fi 状態とモードの述語（`B()`=onetime、`C()`=playmodeonly_private、`D()`=private または playmodeonly_private） | `J2/d.java:322-346` |
| `com.omdigitalsolutions.oishare.a` | HTTP クライアント（`HttpURLConnection`） | `oishare/a.java` |
| `OIShareApplication` | `E0()`=プロセスを Wi-Fi に束縛、`q0()`=解除、`l0()`=版数 2.20 の判定 | `OIShareApplication.java:665-687`、`1127-1131`、`1034-1040` |
| `p011c2.l` | `<caminfo>` のパーサ（機能フラグ保持） | `p011c2/l.java` |
| `p011c2.k` | `<commandlist>` のパーサ（`<version>`、`<support>`、cgi ごとの引数） | `p011c2/k.java` |
| `p011c2.F` | `get_commandlist` の判定（`X`）と版数の正規化（`p`） | `p011c2/F.java:478-530`、`1502-` |
| `I2.i` | keep-alive（`set_timeout`）と Wi-Fi 起こし（`get_connectmode` 300 ms） | `I2/i.java` |

### 2.2 Wi-Fi 参加（minSdk 30 のため、実質この経路だけ）

[確認] `J2.e#W` / `#b` / `#c`、`J2.e#Y`（BSSID 検索）、`OIShareApplication#E0`

1. QR 由来の値を保存する: SSID（`str.wifi.camera.ssid`）、パスフレーズ（`str.wifi.camera.password`）、セキュリティ種別（`str.wifi.Security.Type`）、BLE 名（`str.bleName`）、BLE パスコード（`str.blePass`）。
2. `WifiNetworkSpecifier.Builder().setSsid(ssid)` を作る。セキュリティ種別が 2 で、端末が `isWpa3SaeSupported()` を真に返す場合は `setWpa3Passphrase`。それ以外は `setWpa2Passphrase`。
3. 条件付き（SDK 31 以上、かつ保存済み BSSID が空）で BSSID を探す。`startScan()` の後、`getScanResults()` から SSID 一致の BSSID を取る（`ACCESS_FINE_LOCATION` が必要）。見つからなければ 5 秒後に再試行し、最大 3 回まで。BSSID が得られた場合は `setBssid()` を指定する。
4. `NetworkRequest.Builder()` で `addTransportType(WIFI)`、`removeCapability(INTERNET)`、`setNetworkSpecifier(spec)` を指定する。
5. 接続要求は 3 秒の遅延の後に発行し、`requestNetwork(req, cb, 30000)`（30 秒で打ち切り）。
6. `onAvailable` の 1 秒後に `OIShareApplication#E0()` を呼ぶ。`E0()` は全ネットワークから TRANSPORT_WIFI のものを選び（最後に見つかったもの）、**`bindProcessToNetwork(wifi)`** でプロセス全体を束縛する（ソケット単位ではない）。
7. `onUnavailable` では失敗（-1）を返し、保存した BSSID を空にする。
8. SDK 31 以上で `onCapabilitiesChanged` が来たとき、SSID 一致かつ BSSID 有効なら BSSID を保存する。

### 2.3 HTTP ハンドシェイク（順序・タイムアウト・再試行）

[確認] `J2.b#d1`（開始）→ `J2.a#O` → 以降のコールバックの連鎖。

| 順 | 呼び出し | 方法 | タイムアウト | 再試行 | 実行条件 | 成功判定 | 次へ |
|---|---|---|---|---|---|---|---|
| 0 | `E0()`（束縛） | — | — | — | 接続開始時 | — | 1 |
| 1 | `get_caminfo.cgi` | GET | 3 秒 | 最大 3 回（2 秒待機） | 常に | 本文に `<caminfo>` と `</caminfo>` がある | 2 |
| 2 | `get_connectmode.cgi` | GET | 3 秒 | なし | 常に | `<connectmode>` を保存（空でも次へ進む） | 3 |
| 3 | `get_commandlist.cgi` | GET | 10 秒 | なし | 常に | `<version>` を抽出、commandlist を保存 | 4 |
| 4 | `switch_cammode.cgi?mode=maintenance` | GET | 10 秒 | — | commandlist に `fwup_updatemode` と `fwup_update` があり、connectmode が `playmodeonly_private` でない | 5（ファームウェア確認は移植しない） | 5 |
| 5 | `switch_cammode.cgi?mode=cameralog` | GET | 10 秒 | — | カメラごとに最後の取得から 24 時間を超えた場合 | 6（カメラログは移植しない） | 6 |
| 6 | `switch_cammode.cgi?mode=play` | GET | 10 秒 | — | connectmode が `onetime` でない | 7 | 7 |
| 7 | `set_utctimediff.cgi?utctime=…&diff=…` | GET | 3 秒 | なし | connectmode が `onetime` でない | 失敗しても接続は成立 | 8 |
| 8 | 接続完了 | — | — | — | — | Wi-Fi 切断の監視を登録（TRANSPORT_WIFI の NetworkCallback） | — |

補足:
- `get_caminfo` は接続確認を兼ねる。`J2.a#r.c` は `<caminfo>` が無ければ成功扱いにしない。
- 手順 4 と 5 は移植しない方針（ファームウェア更新・カメラログ）。ただし手順 4 の条件（`playmodeonly_private` を除外する）は他の判定にも関わるため記録しておく。
- 手順 3 の結果が空でも接続は続く。接続の成否は主に手順 1 で決まる。
- 対応可否（リモコンなど機能画面の入口）は、接続後に `RemoconActivity#checkSupportVersion` で判定される。接続そのものは成立させる [確認]。

**現行（0648d90）との差:** 現行の `OpcCamera.connect()` は `get_connectmode`（UA 切替あり）→ `get_commandlist` → `get_caminfo` → `gate.with(PLAY)` → `set_utctimediff` → `set_timeout` の順。`get_caminfo` が最初ではない。手順 4 と 5 は無い。connectmode の空判定のみで接続を成立させ、版数と必須 5 語の判定は無い。

### 2.4 接続モード別の分岐

[確認] 文字列 `private`、`onetime`、`playmodeonly_private` のみが dex に存在する。`OPC` と `shared` は存在しない（dex 文字列 0 件）。

| connectmode | 判定述語 | 手順 4（fwup 確認） | 手順 6（play 切替） | 手順 7（時刻同期） | keep-alive（`set_timeout`） | 電源 OFF | 根拠 |
|---|---|---|---|---|---|---|---|
| `private` | `D()` | 条件次第 | 送る | 送る | 送らない（条件外） | `exec_pwoff.cgi` | `J2.d#D`、`J2.a#f0`、`J2.a#A0` |
| `playmodeonly_private` | `C()` かつ `D()` | 省略 | 送る | 送る | 送る（commandlist に `set_timeout` があるとき、約 300 秒ごと） | `commandlist` に `exec_pwoff` の `withble` があれば `exec_pwoff.cgi?mode=withble` | `J2.d#C`、`I2.i#h`、`OIShareApplication#W0` |
| `onetime` | `B()` | 条件次第 | **送らない** | **送らない** | 送らない | `exec_pwoff.cgi` | `J2.d#B`、`J2.a#u0`、`J2.a#A0` |
| その他・未知 | — | 条件次第 | 送る | 送る | 送らない | `exec_pwoff.cgi` | 推定（述語に一致しない場合は private と同等に扱われる） |

補足:
- `playmodeonly_private` は、ファームウェア確認（手順 4）の省略、電源 OFF の `withble` 指定、keep-alive の条件で `private` と異なる [確認: `J2.a#f0`、`OIShareApplication#W0`、`I2.i#h`]。
- `onetime` のときは、一覧に `get_rsvimglist.cgi`（共有予約画像）を使う [確認: `HomeActivity` と `ImageTransListActivity` の `get_rsvimglist` 呼び出し]。現行も `library()` で同じ（`opc/OpcCamera.kt:101-106`）。

### 2.5 切断・監視・keep-alive・Wi-Fi 起こし

- 切断監視: `J2.b#j1` が TRANSPORT_WIFI の NetworkCallback を登録し、喪失時に `J2.b#k1` が解除する [確認]。現行は `session/CameraSession.kt` の `net.watch` で喪失を監視し、バックオフで再接続する。
- Wi-Fi 喪失時は `OIShareApplication#C0(null)`、`#z0(false)` などで状態を初期化する [確認]。
- keep-alive（`I2.i`）:
  - 判定 `h()`: 接続中、かつ connectmode が `playmodeonly_private`、かつ commandlist に `set_timeout` がある。
  - 周期: 600 秒の半分（300 秒）ごとに `set_timeout.cgi?timeoutsec=1800`（3 秒タイムアウト）。HTTP が混み合っている場合は 150 秒後に先送り [確認]。
- Wi-Fi 起こし（`I2.i#l`）: `lVarA.s()`（`WifiWakeupAtUdpStop == "need"`）が真のとき `get_connectmode.cgi` を 300 ミリ秒のタイムアウトで送る。送るタイミングは、動画ストリームの状態が 3 に入ってから 1 秒後 [確認: `trans.b` の状態 3 の分岐]。ライブビューの停止で同じ処理が走るかは確認できていない [未確認]。

**現行との差:** keep-alive は接続時に 1 回・全モードで送る（`opc/OpcCamera.kt:525-528`）。wake 処理は無い。

---

## 3. 機種判定と機種別差分テーブル

### 3.1 純正の判定入力

| 入力 | 取得元 | 用途 | 現行 0648d90 の扱い |
|---|---|---|---|
| 接続モード | `get_connectmode.cgi` の `<connectmode>` | 手順 4、6、7、keep-alive、電源 OFF の分岐 | `ConnectMode.of()` で PRIVATE / ONETIME / OPC / UNKNOWN。`playmodeonly_private` は UNKNOWN |
| 版数（`<version>`） | `get_commandlist.cgi` | リモコン画面の振り分け、版数ゲート | 解析する（`Capabilities.version`）が、判定に使わない |
| 命令の存在（部分一致） | `get_commandlist.cgi` | 対応判定（5 語）、機能フラグ | 能力の木で判定。対応判定の 5 語は無い |
| 機能フラグ | `get_caminfo.cgi`（`<caminfo>` の子要素） | RAW 表示、Wi-Fi 起こし、POST 上限、BLE 機能 など | `CameraInfo.raw` に保存するだけで使わない |
| 機種名 `<model>` | `get_caminfo.cgi` | 表示と `wifiNetName` のみ | 表示に使う（`CameraProfile.model`） |
| `<type>` = `compact` | `get_caminfo.cgi` | リモコン画面に compact フラグを渡す | 使わない |
| SSID タグ `-P-` / `-O-` | 接続中 SSID | UI の分類と「覚えるかどうか」の判定 | 未確認（確認: `net/` と `ui/` の SSID 判定） |
| QR のセキュリティ種別 | QR（OIS3 の 3 番目） | WPA3 か WPA2 かの選択 | QR 非対応のため無し |

ID 番号（機種 ID）による判定は存在しない。ファームウェア版数による分岐は `commandlist` の `<version>` のみ（ファームウェア版数の取得は `fwup_getversions` で、移植対象外）。

### 3.2 `<version>`（commandlist の版数）によるリモコン画面の振り分け

[確認] `RemoconActivity#checkSupportVersion`、`RemoconActivity#Y1`、`p011c2.F#p`

- 純正が既知とする版数: 5.50、5.30、5.20、5.00、4.50、4.40、4.20、4.10、4.00、3.20、3.10、3.00、2.60、2.50、2.40、2.30、2.20、2.10、2.00。それ以外の値は `9.99`（未知）として扱う。`<version>` の欠落は別扱い（下の箇条書き）。
- 画面の振り分け（撮影モード「リモコン」= control、「レリーズ」= release）:

| 版数 | control（リモコン） | release（レリーズ） | 補足 |
|---|---|---|---|
| 5.50 〜 2.60（modern 群） | `RemoconV26Activity` | `RemoconReleaseActivity`。BLE フラグ時は `RemoconReleaseBleActivity` | E-M5 II 相当の fixture は 4.00 |
| 2.50 | `RemoconV25Activity` | `RemoconReleaseActivity` | |
| 2.40 | `RemoconV24Activity` | `RemoconReleaseActivity` | |
| 2.30 | `RemoconV23Activity` | `RemoconReleaseActivity` | |
| 2.20 | `RemoconV22Activity` | `RemoconReleaseActivity` | `OIShareApplication#l0()`（2.20 のとき DIR と utctime を URL エンコード） |
| 2.10 | `RemoconV21Activity` | `RemoconV21Activity`（release の区分なし） | |
| その他（2.00 を含む） | `RemoconV20Activity` | `RemoconV20Activity` | |

- 版数の上限: `BaseFragmentActivity#z0()` は「アプリの版数（major.minor）+ 4.0 ≥ カメラの版数」を要求する。アプリ 1.5 のため、カメラ版数は 5.50 以下が必要（超えると「アプリを更新」ダイアログ）。
- `<version>` が無い commandlist では、版数は更新されない（`p011c2.F#X` が早期に return する）。その結果、リモコン画面では HTTP エラーの表示になる [確認]。
- fixture: `omlight/app/src/test/resources/em5_commandlist.xml` の版数は 4.00（前後に改行と空白あり。純正は `trim()` で扱う）。`em10_commandlist.xml` の版数は 2.20。

### 3.3 commandlist の機能フラグ（`p011c2.F#X` の判定）

| 機能 | 純正の判定条件 | 用途 | 現行 0648d90 |
|---|---|---|---|
| 対応判定（必須 5 語） | `get_connectmode`、`switch_cammode`、`exec_takemotion`、`exec_takemisc`、`get_camprop` の全部が含まれる | 欠けるとリモコン入口で「サポート外」 | 無し（`Capabilities.allows` は未知なら真） |
| AF ロック | `assignaflock` と `releaseaflock` の両方がある | AF ロック操作の有無 | `CameraProfile.afLock`（`assignaflock` の有無で判定） |
| スクリーンネイル | `get_screennail` がある | RAW のプレビュー取得 | `preview()` の試行順で使う（`caps.allows`） |
| SVGA | `lvqty` の候補に `0800x0600` がある | ライブビューの解像度選択 | 候補一覧に入るが、既定は 640 |
| フル動画 | `startmovietake` の下に `<cmd3 name="liveview">` がある | 動画撮影の機能差 | 無し |
| 動画スルー | `MovieThroughStart` と `MovieThroughStop` の両方がある | 動画スルー画 | 無し（前版にはあった） |
| 動画設定 | `propname` の下に `CompSet1` がある | 動画設定の UI | 無し |
| keep-alive | `set_timeout` がある | 上記 keep-alive | `keepAlive()` が使う（接続時 1 回） |
| 電源 OFF の BLE 指定 | `exec_pwoff` の引数に `withble` がある | `exec_pwoff.cgi?mode=withble` | 無し |
| 縮小画像のエラー付き版 | `get_resizeimg_witherr` がある | 縮小画像の取得 | `preview()` で使う |

注: `ImageTransListActivity` は `get_exif`、`get_movfileinfo`、`exec_movietrimresize`、`get_resizeimg_witherr` を、マイセット画面（`settings.myset.a`）は `send_partialmysetdata` を、commandlist の存在で判定する [確認]。現行はマイセット機能を持たない。

### 3.4 `<caminfo>`（`get_caminfo.cgi`）の機能フラグ（`p011c2.l`）

| タグ | 型・値 | 純正での使い方 | 現行 0648d90 |
|---|---|---|---|
| `<model>` | 文字列 | 表示、`wifiNetName` に保存 | `CameraInfo.model` |
| `<type>` | `compact` | `W()`（リモコン画面に compact を渡す） | 無し（`raw` にはある） |
| `<extmediaslot>` | 文字列 | `g()`（スロット関連、用途は未確定） | 無し（`CameraProfile.dualSlot` は `set_playtargetslot` の有無） |
| `<DoubleslotSupport>` | `available` | `j()`（2 スロット対応） | 無し |
| `<GetRawImageSupport>` | `available` 等 | `j0()`。偽のとき RAW のプレビューを取得せず、プレースホルダを表示 | 無し（常に試行） |
| `<GetImageScreennailSupport>` | 値 | 取得のみ（参照箇所は未確認） | 無し |
| `<MaxPostBodySize>` | 整数 | マイセット送信のチャンク上限（`min` で使用） | 無し（マイセット機能なし） |
| `<LiveCompLimitMinute>` | 整数 | ライブコンポジットの上限分（`e()`） | 無し |
| `<RecommendedIsoLowerLimit>` | 整数 | ISO 下限の推奨（`d()`） | 無し |
| `<WifiWakeupAtUdpStop>` | `need` | `s()`。動画ストリーム停止後の Wi-Fi 起こし | **無し（残存）** |
| `<MovieThroughInfoDisplay>` | `available` | `o()` | 無し |
| `<movieisomanual>`、`<moviePASMSettingAvailable>`、`<mysetCasC1>`、`<wbChangeableOnScnLightTrail>`、`<MISOAExpComp>`、`<HighResolutionSoundPlay>` | `available` 等 | UI の分岐（詳細は未確認） | 無し |
| `<BleFunction>` / `<BleFunctionDetailList><Func>` | `BleLocation`、`BleShutter` | `G0()`（BLE 位置情報）、`H0()`（BLE シャッター）の表示判定 | 無し（BLE 未実装） |
| `<SerialNumberList><Serial>` | 文字列 | 用途未確定 | 無し |

現行では、これらは `CameraInfo.raw`（`opc/OpcParse.kt:158-161`）に入っている。取り出して使う口を作れば、残りの多くは容易に対応できる。

### 3.5 機種名（`<model>`）の扱い

[確認] 機種名の文字列比較は次の 3 箇所だけ。

- `RemoconActivity`: `wifiNetName` が `SH-2` のとき、ライブコンポジット撮影で露出の最小値を指定しない。
- `p099y2.b#b`: 文字列が `OM-3`、`OM-3ASTRO`、`PEN` のときだけ「プロファイルライブラリ」の項目を表示する。対象は `str.PairingCameraName`（UI のみ）。
- 上記以外に機種名で通信を変える箇所はない。

現行は機種名で分岐していない（表示のみ）。

### 3.6 機種別挙動差の一覧（純正 → 現行 0648d90）

| 差分 | 純正の挙動 | 現行 0648d90 | 影響（推定を含む） |
|---|---|---|---|
| One-Time の扱い | play 切替と時刻同期を送らない | 送る | One-Time 機で接続失敗の恐れ |
| 版数による画面 | 版数で 5 種類に振り分け | 版数を使わない | 旧版数機で操作項目が合わない |
| 能力の未知 | 必須 5 語が揃わないと「サポート外」 | 未知は許可（判定なし） | 非対応機で中途半端な動作 |
| RAW プレビュー | `GetRawImageSupport` で可否 | 常に `get_screennail` を試す | 非対応機で無駄な失敗 |
| Wi-Fi 起こし | `WifiWakeupAtUdpStop=need` で、動画ストリーム停止後 1 秒後に 300 ms の probe | なし | 機種依存の応答不能 |
| keep-alive | `playmodeonly_private` かつ `set_timeout` 対応時のみ、約 300 秒ごと | 全機種で接続時 1 回 | 長時間の転送で切断の恐れ |
| 縮小画像サイズ | 1024 を使う（設定由来の値もあり） | 1920 | 機種の許容値によって失敗の恐れ |
| 4 GB 超の動画 | `X-Exceed-4GB` で転送対象から除外 | 扱わない | 大容量動画で失敗の恐れ |
| BLE 機能 | `BleFunction` で BLE 位置情報・BLE シャッターを表示 | 未実装 | BLE 機種で機能欠落 |
| 機種名による特例 | `SH-2`（露出の最小値） | なし | SH-2 のライブコンポジット |
| 接続モード `playmodeonly_private` | D()/C() で private と区別 | UNKNOWN | keep-alive・電源 OFF の差 |

---

## 4. CGI ごとの差分表（現行 0648d90 基準）

凡例: **OK** = 純正と同じ（主要パラメータが一致）。**修正** = 方法・条件・引数のいずれかが違う。**削除** = 純正に無い名前。**要確認** = 実機で判断が必要。**不移植** = 方針により移植しない。

### 4.1 接続・状態

| CGI | 純正の使い方（方法・主パラメータ・タイムアウト・条件） | 現行 0648d90 | 判定と推奨 |
|---|---|---|---|
| `get_caminfo.cgi` | GET、3 秒（接続時）、10 秒（再取得）。`<caminfo>` の存在で成功判定。最初に呼ぶ | `OpcCamera.connect()` の 3 番目。失敗は既定値で続行（`OpcParse.camInfo`） | 修正: 最初に呼ぶ。`<caminfo>` の有無で成否。フラグを使う |
| `get_connectmode.cgi` | GET、3 秒。`<connectmode>`。値は private / onetime / playmodeonly_private。Wi-Fi 起こしで 300 ms | `OpcHttp.handshake()` の 1 番目。空でなければ受理。UA の切替あり | 修正: `playmodeonly_private` の扱い、UA 切替の撤去、Wi-Fi 起こし |
| `get_commandlist.cgi` | GET、10 秒。`<version>`、`<support>`、cgi と引数。必須 5 語で対応判定 | `connect()` の 2 番目（`OpcParse.capabilities`）。失敗は空の能力で続行 | 修正: 必須 5 語と版数の判定 |
| `switch_cammode.cgi?mode=play` | GET、10 秒。接続時。onetime は送らない | `connect()` の `gate.with(PLAY)`（onetime でも送る） | 修正: onetime で省略 |
| `set_utctimediff.cgi` | GET、3 秒。`utctime`（UTC、`yyyyMMdd'T'HHmmss`）と `diff`（`+HHMM`）。onetime は送らない | `OpcCamera.syncClock()`（対応時のみ、失敗は無視）。形式は一致 | 修正: onetime で省略 |
| `set_timeout.cgi?timeoutsec=1800` | GET、3 秒。playmodeonly_private かつ `set_timeout` 対応のときのみ。約 300 秒ごと | `OpcCamera.keepAlive()`（対応時、接続時に 1 回、全モード） | 修正: 条件と周期 |
| `get_cameraloginfo.cgi`、`get_partialcameralogdata.cgi`、`clear_cameralogdata.cgi` | 接続時の日次処理（`switch_cammode?mode=cameralog` の後） | 無し | 不移植（`clear` は方針どおり）。`get_*` は要判断 |
| `switch_cammode.cgi?mode=maintenance` | ファームウェア確認の前だけ | 無し | 不移植 |
| `fwup_*`（7 種）、`update_agpsassistdata.cgi`、`send_agpsassistdata.cgi` | 更新系 | 無し | 不移植（方針どおり） |
| `get_state.cgi` | 純正に無い（dex の一致は `android:target_state` の一部） | 無し（前版にはあった） | 解消 |
| `switch_commpath.cgi` | 純正に無い | 無し | — |
| `exec_pwoff.cgi` | GET、5 秒。`playmodeonly_private` かつ `withble` 引数があるとき `?mode=withble`（それ以外は `exec_pwoff.cgi`） | `OpcCamera.powerOff()` → `exec_pwoff.cgi`（`fireAndForget`） | 修正: `withble` の条件（任意） |
| `exec_reboot.cgi` | GET。ファームウェア・プロファイル・マイセットの操作で使う | 無し | 不要（要判断） |
| `check_mountmedia.cgi` 等の状態 CGI | GET（commandlist による） | 無し | 不要（要判断） |

### 4.2 モード・撮影・ライブビュー

| CGI | 純正の使い方 | 現行 0648d90 | 判定と推奨 |
|---|---|---|---|
| `switch_cammode.cgi?mode=rec&lvqty=<WxH>` | GET、10 秒（V21）。ライブビュー前 | `ModeGate` の `setMode(REC)` で `lvqty`（既定 `0640x0480`、`CameraProfile.liveviewSize`） | OK |
| `switch_cammode.cgi?mode=shutter` | GET、シャッター操作の前。成功後に TCP 65000 の受信を開始（90 秒タイムアウト） | `CameraProfile.shutterMode`（`exec_shutter` と mode=shutter の宣言がある場合）。65000 の受信は開始しない | 修正: シャッター成功後に 65000 へ接続する |
| `switch_cammode.cgi?mode=play` | GET、10 秒。再生・撮影後に戻す | `ModeGate` の切替 | OK |
| `switch_cameramode.cgi` | 純正に無い（AIR 方言） | `CameraProfile.modeCgi`（宣言時のみ） | 削除 |
| `switch_cameramode.cgi?mode=playmaintenance`（`playmaintenance`） | 純正に無い | `CamMode.MAINTENANCE`（AIR 判定時のみ使用） | 削除 |
| `exec_shutter.cgi?com=1st2ndpush` / `2nd1strelease`（既定） | GET。押下で `1st2ndpush`、離すと `2nd1strelease`（非ラッチ時） | 無し | 修正: 既定にする候補（実機比較） |
| `exec_shutter.cgi?com=1stpush` / `2ndpush` / `2ndrelease` / `1strelease` | ラッチ時の 2 段操作。順序規則あり（後述） | `shutterRelease()`: 1stpush → 2ndpush → 2ndrelease → 1strelease（既定） | 修正（既定の順序、9 の項目） |
| `exec_takemotion.cgi?com=starttake[&point=XXXXxYYYY]` | GET。単写（AF 点付きは 4 桁ゼロ埋め `%04dx%04d`） | `takeMotion()`（HTTP エラーで `newstarttake` へ切替え、503 を含む） | 修正: 切替えの削除（3 の項目） |
| `exec_takemotion.cgi?com=takeready[&point=…]` | GET。測光・AF の準備 | `takePicture()` 内で `canTakeReady` の時のみ | OK |
| `exec_takemotion.cgi?com=stoptake` | 純正で 3 箇所で使用（連写停止と推定） | 無し | 要確認 |
| `exec_takemotion.cgi?com=startmovietake` / `stopmovietake` | GET。動画の開始と停止 | `movie()`（`CameraProfile.movieStartCom`、AIR 判定時は `newstart…`） | 修正: AIR 分岐の削除 |
| `exec_takemotion.cgi?com=newstartmovietake` / `newstopmovietake` | 純正に無い | AIR 判定時のみ | 削除 |
| `exec_takemotion.cgi?com=assignafframe&point=` / `releaseafframe` | GET。AF 枠の固定と解除 | `afLock()` / `afRelease()` | OK |
| `exec_takemotion.cgi?com=assignaflock&point=` / `releaseaflock` | GET。AF・AE ロック（両方が commandlist にある場合のみ） | `afLock()`（`AfLock.ASSIGN_AFLOCK`） | OK |
| `exec_takemisc.cgi?com=startliveview&port=<UDP>` | GET、10 秒（V21）・5 秒（V20）。UDP は事前に bind したエフェメラルポート | `liveView()`（`sock.localPort` を渡す、`opc/OpcCamera.kt:402`） | OK |
| `exec_takemisc.cgi?com=stopliveview` | GET、5 秒 | `liveView()` の終了時（`opc/OpcCamera.kt:431`） | OK |
| `exec_takemisc.cgi?com=getrecview` / `getlastjpg` | GET、5 秒（getrecview）・15 秒（getlastjpg） | `lastShot()`（両方を順に試す、`opc/OpcCamera.kt:313`） | OK |
| `exec_takemisc.cgi?com=ctrlzoom&move=telemove｜widemove｜teleterm｜wideterm｜off` | GET、ズーム操作 | `zoom()` / `zoomToEnd()`（`CameraProfile.Zoom.CTRLZOOM`） | OK |
| `exec_takemisc.cgi?com=newctrlzoom&ctrl=start｜stop&dir=…&method=contnormal` | 純正に無い | `Zoom.NEWCTRLZOOM`（未知の能力のとき AIR 判定時に使用） | 削除 |
| `exec_takemisc.cgi?com=digitalzoomshift`（引数なしの経路あり） | GET、5 秒 | 無し | 要確認 |
| `exec_takemisc.cgi?com=supermacroaflock&func=lock｜release` | GET | 無し | 要確認（必要なら追加） |
| `exec_takemisc.cgi?com=OneTouchLight&switch=on｜off` | GET、5 秒 | 無し | 要確認（必要なら追加） |
| `exec_takemisc.cgi?com=MovieThroughStart` / `MovieThroughStop` | GET | 無し | 要確認（必要なら追加） |
| `exec_takemisc.cgi?com=GetMovieSetting` / `GetShortMoviesAlbumInfo` | GET | 無し | 不要（要判断） |
| `set_takemode.cgi?com=normal｜selftimer` | GET、5 秒 | `selfTimer()`（`canSelfTimer`） | OK |
| `get_camprop.cgi?com=desc&propname=desclist` | GET。プロパティ一覧 | `props()`（`canProps`） | OK |
| `get_camprop.cgi?com=get&propname=X` / `com=check&propname=X` | GET。個別の値、対応の確認（5 秒） | 無し | 要確認（必要なら追加） |
| `set_camprop.cgi?com=set&propname=X` | POST、本文は `text/plain;charset=utf-8` の XML（`<?xml version="1.0"?>\r\n<set>\r\n<value>…</value>\r\n</set>\r\n`） | `setProp()`（`opc/OpcCamera.kt:447-457`、`OpcHttp.post` で同形式） | OK |

純正のシャッター順序規則（`RemoconReleaseActivity#y2` で検査）: 前提は `switch_cammode?mode=shutter`。`1stpush` → `1strelease` または `2ndpush`。`2ndpush` → `2ndrelease` または `2nd1strelease`。`1st2ndpush` → `2ndrelease` または `2nd1strelease`。`2nd1strelease` → `1stpush` または `1st2ndpush`。`2ndrelease` → `1strelease` または `2ndpush`。`1strelease` → `1stpush` または `1st2ndpush`。

### 4.3 画像一覧・サムネイル・プレビュー・原本・動画

| CGI | 純正の使い方 | 現行 0648d90 | 判定と推奨 |
|---|---|---|---|
| `get_imglist.cgi?DIR=<dir>` | GET（既定は `DIR=/DCIM` から再帰）。DIR は URL エンコードしない（version 2.20 のみエンコード）。先頭行はヘッダとして読み飛ばす | `OpcCamera.library()`（`/DCIM` から再帰、MAX_DIRS 512、MAX_FILES 20000）。`OpcParse.imgList` は `VER_` 行を除く | 修正: DCF フィルタ（名前の正規表現、`100__TSB` 除外）、2.20 のエンコード |
| `get_rsvimglist.cgi` | GET。共有予約画像（onetime） | `library()` で onetime かつ `get_rsvimglist` 対応のとき追加 | OK |
| `get_thumbnail.cgi?DIR=<path>` | GET。ヘッダ `X-Rotation-Info`、`X-Movie-Sec`、`X-Movie-Size`、`X-Movie-Stream`、`X-GPS-Tag`、`X-Exceed-4GB` を読む | `thumbnail()`（`X-Rotation-Info`、`X-Movie-Size`、`X-Movie-Sec` のみ） | 修正: `X-Movie-Stream`、`X-GPS-Tag`、`X-Exceed-4GB` を読む |
| `get_screennail.cgi?DIR=<path>` | GET。RAW のプレビュー（`GetRawImageSupport` が真のとき） | `preview()` が最初に試す（`caps.allows`）。RAW の判定は無い | 修正: RAW は対応フラグで分岐 |
| `get_resizeimg.cgi?DIR=<path>&size=1024` | GET。`get_resizeimg_witherr` が commandlist にあればそちら | `preview()` は `size=1920` | 修正: 1024 を既定に、または許容値から選ぶ |
| `get_resizeimg_witherr.cgi` | 上記のエラー付き版 | `preview()` で試す（`size=1920`） | 修正（同上） |
| `/<path>`（原本の直接取得） | GET。先頭の `/` を除く。`Range` は使わない | `original(path, from)` が `openEndedFrom` で `Range` を付ける（再開）。`originalHead()` は `Range: bytes=0-65535`（EXIF） | 要確認: `Range` は純正に例がない。206 と 200 の扱いは既にある |
| `get_exif.cgi?DIR=<path>` | GET。commandlist に `get_exif` があるとき | `photoInfo()` が `http.bytes("get_exif.cgi")`（対応は問わない） | 一部: 判定を入れるとよい |
| `get_imageinfo.cgi` | 純正に無い | 無し（コメントのみ） | 解消 |
| `get_movfileinfo.cgi?DIR=<path>` | GET。commandlist に `get_movfileinfo` があるとき | `movieMeta()`（`has` で判定） | OK |
| `get_movplaytime.cgi?DIR=<path>` | 純正に無い | `movieMeta()` の秒数フォールバック（`caps.allows`） | 削除。秒数は `X-Movie-Sec` を使う |
| `exec_erase.cgi?DIR=<path>` | GET、5 秒。削除の直前にカメラのモード切替は見当たらない（端末側の一時ファイル削除のみ） | `delete()`（`canErase` で判定、`adminMode()` は AIR 判定時のみ MAINTENANCE） | 一部解消。AIR の分岐を削除 |
| `exec_protect.cgi` | 純正に無い | `protect()`（`canProtect`。UI の保護ボタンから呼ばれる） | 削除（ボタンを隠す） |
| `exec_movietrimresize.cgi?DIR=&starttimestamp=&stoptimestamp=&resizeparam=` | GET。commandlist に存在するとき | 無し | 要判断（動画の切り出しを移植するか） |
| `get_trimresizeprocstatus.cgi` / `cancel_trimresize.cgi` | 進捗・取り消し | 無し | 要判断 |
| `start_moviestream.cgi?DIR=&startsec=&audiocodec=pcm&audiosample=24&audiochannel=1&videocodec=jpeg&videoquality=vga&videorate=10` | GET、5 秒 | 無し（映像ストリームは未移植） | 要判断（移植するなら純正のパラメータを付ける） |
| `start_moviestreamts.cgi?DIR=&starttimestamp=…` | GET。タイムスタンプ版 | 無し | 要判断 |
| `ready_moviestream.cgi?audiomethod=tcp&videomethod=udp&audioport=65001&videoport=<UDP>` | 音声あり。映像 UDP はエフェメラル | 無し | 要判断 |
| `stop_moviestream.cgi` / `exit_moviestream.cgi` / `get_moviestreaminfo.cgi` | 停止と状態 | 無し | 要判断 |
| `get_dcffilenum.cgi`、`get_unusedcapacity.cgi` | GET、30 秒（既定） | `freeBytes()`（対応時のみ） | OK |
| `get_playtargetslot.cgi` / `set_playtargetslot.cgi?targetslot=1｜2` | GET。デュアルスロット | `playSlot()` / `setPlaySlot()`（`dualSlot` で判定） | OK |

画像一覧の DCF 名フィルタ（純正 `ImageTransListActivity` の `get_imglist` 応答処理）:
- 1 行目はヘッダとして読み飛ばす。
- 行は `dir,file,size,attr,date,time`。
- ディレクトリ判定は attr の 0x10 ビット。
- 名前（2 番目のフィールド）は正規表現 `^\d{3}\w{5}$` に一致し、先頭 3 桁が 100 以上であること。`100__TSB` は除外する [確認]。

### 4.4 マイセット・GPS・ログ・その他

| CGI | 純正の使い方 | 現行 0648d90 | 判定と推奨 |
|---|---|---|---|
| `request_getmysetdata.cgi` / `get_mysetdatasize.cgi` / `get_partialmysetdata.cgi` / `set_mysetdatasize.cgi` / `send_partialmysetdata.cgi` / `request_restoremysetdata.cgi` | マイセットの退避と復元（`send_partialmysetdata` は POST の生バイト、`application/octet-stream`、timeout 1 秒、長さ `min(MaxPostBodySize, 残り)`） | 機能ごと無し（`myset` の参照 0 件） | 該当なし（機能削除）。再実装する場合は前版の 6.1 の注意に従う |
| `req_storegpsinfo.cgi?mode=<new｜append>&date=<…>` | POST、本文はテキスト（`text/plain`） | 無し | 要判断（日付の扱いを含む） |
| `req_attachexifgps.cgi` | POST、本文はテキスト。GPS ログのリストから取り出した文字列をそのまま送る（`track.b` の `f11921k`） | 無し | 要判断（純正の本文形式は未確定） |
| `check_gpsrecording.cgi`、`get_gpsloglist.cgi`、`get_gpsdivunit.cgi`、`check_snsrecording.cgi`、`get_snsloglist.cgi`、`get_agpsinfo.cgi` | GET（GPS 関連、commandlist による） | 無し | 不要（要判断） |
| `check_mountmedia.cgi` | GET | 無し | 不要（要判断） |
| `set_timeout.cgi` | 上記 keep-alive | `keepAlive()` | 修正（2.5 参照） |
| `set_utctimediff.cgi` | 上記 | `syncClock()` | 修正（onetime で省略） |
| `start_pushevent.cgi`、`stop_pushevent.cgi` | 純正に無い | `events()` が `start_pushevent.cgi?port=65000`、終了時に `stop_pushevent.cgi`（宣言時のみ） | 削除（シャッターモード後の 65000 接続に置き換える） |

### 4.5 純正に無い名前（現行 0648d90 に残っているもの）

[確認] 純正の dex 文字列は 0 件。現行の参照は `omlight/app/src/main/java/com/omlight/` 内。

| 名前 | 種別 | 現行の参照 | 推奨 |
|---|---|---|---|
| `start_pushevent.cgi` / `stop_pushevent.cgi` | CGI | `opc/OpcCamera.kt`（`events()`）、`opc/CameraProfile.kt:109` | 削除（65000 直結へ） |
| `switch_cameramode.cgi` | CGI（AIR 方言） | `opc/CameraProfile.kt:63, 70, 78, 112` | 削除 |
| `newstarttake`（`exec_takemotion`） | 方言 | `opc/CameraProfile.kt:77, 102`、`opc/OpcCamera.kt:279`（HTTP エラー時の切替え） | 削除（切替えも削除） |
| `newstartmovietake` / `newstopmovietake` | 方言 | `opc/CameraProfile.kt:103-104` | 削除 |
| `newctrlzoom`（`exec_takemisc`） | 方言 | `opc/CameraProfile.kt:84-85` | 削除 |
| `exec_protect.cgi` | CGI | `opc/OpcCamera.kt:236-244`、`opc/CameraProfile.kt:111`、`ui/gallery/ViewerScreen.kt:165,170`、`ui/gallery/GalleryViewModel.kt:270` | 削除（UI の保護操作を隠す） |
| `get_movplaytime.cgi` | CGI | `opc/OpcCamera.kt:201-208`（フォールバック） | 削除 |
| `playmaintenance` | モード | `opc/Models.kt:33`、`opc/CameraProfile.kt:112`（AIR 判定時のみ） | 削除 |
| `OlympusCameraKit` | UA | `opc/Models.kt:20`、`opc/OpcHttp.kt:82`（handshake の切替え） | 削除 |
| `OPC` | connectmode の値 | `opc/Models.kt:42-43, 50`、`opc/CameraProfile.kt:79`（AIR 判定） | 削除（純正の connectmode に無い） |

前版にあって現行で解消したもの: `changelvqty`、`get_imageinfo`、`get_state`、AIR 方言の `delete` 管理モード（PRIVATE 経路では使わない）。

### 4.6 純正が使い、現行が使っていない CGI

| CGI | 純正の用途 | 移植の必要性 |
|---|---|---|
| `get_connectmode.cgi`（300 ms の Wi-Fi 起こし） | `WifiWakeupAtUdpStop=need` の機種で動画ストリーム停止後に送る | 高（2.5 参照） |
| `switch_cammode.cgi?mode=shutter` の成功後に TCP 65000 へ接続 | 機種に関係なくイベント受信 | 高（5.3 参照） |
| `exec_takemotion.cgi?com=stoptake` | 停止（連写の停止と推定） | 要確認 |
| `get_camprop.cgi?com=get` / `com=check` | プロパティの値と対応の確認 | 要確認 |
| `exec_pwoff.cgi?mode=withble` | playmodeonly_private + `withble` 引数のとき | 中 |
| `get_resizeimg.cgi?DIR=…&size=1024`（既定） | 縮小画像の既定サイズ | 高（4.3 参照） |
| `get_screennail.cgi` の RAW 判定（`GetRawImageSupport`） | RAW の可否で分岐 | 中 |
| 動画ストリーム（`ready_moviestream` / `start_moviestream[ts]`） | 動画の再生（映像は UDP、音声は TCP 65001） | 要判断 |
| BLE 関連の全て（5.7 参照） | BLE 電源 ON、パスコード、リモコン、シャッター | 要確認（機種の要件次第） |
| `exec_shuttermisc` / `get_activate` | 純正に無い（fixture にのみ存在する名前） | 不要 |

---

## 5. イベント / ライブビュー / 転送 / BLE / Wi-Fi の詳細

### 5.1 HTTP 層

[確認] `oishare.a#c`（リクエスト処理）、`oishare.a#A` / `#y` / `#z` / `#s` / `#u` / `#v` / `#x`（送信の種類）、`oishare.a#q` / `#B`（直列キュー）

| 項目 | 純正 | 現行 0648d90（`opc/OpcHttp.kt`） | 差分と推奨 |
|---|---|---|---|
| クライアント | `HttpURLConnection` | OkHttp 4.12.0（`OkHttpClient`、`OpcHttp.kt:44-56`） | 同等。既定ヘッダが異なる（`Accept-Encoding: gzip` など） |
| メソッド | 本文なし → GET。本文あり → POST | `get()` は GET、`post()` は POST（`OpcHttp.kt:129-142`） | OK |
| User-Agent | `OI.Share v2` を、URL が `http://192.168.0.10/` で始まる場合のみ設定 | 既定 `OI.Share v2`。handshake の失敗で `OlympusCameraKit` に切替え、失敗時は戻す（`OpcHttp.kt:74-90`） | 修正: 切替えの撤去、`OI.Share v2` 固定 |
| Host | 明示しない（HttpURLConnection が付与） | `HttpUrl` の host から自動（`OpcHttp.kt:58-63`） | OK |
| Content-Type（テキスト送信） | 既定 `text/plain;charset=utf-8` | `OpcHttp.TEXT_PLAIN`（`post` で使用、`OpcCamera.kt:451`） | OK |
| Content-Type（バイナリ送信） | `application/octet-stream` | `post(body: ByteArray, contentType)` は任意の型を受けるが、バイナリ送信の呼び出しは無い | 再実装時は `application/octet-stream` を使う |
| 直列化 | 単一キュー（同時に 1 件） | 最大 4 並列（`MAX_PARALLEL = 4`、`OpcHttp.kt:46-49, 193`） | 修正: カメラ宛てを直列化するか検討（撮影と読み取りの競合） |
| 接続・読み取りタイムアウト | 指定がなければ 30 秒。ウォッチドッグは接続タイムアウト + 1 秒 | 接続 6 秒、読み取り 15 秒、書き込み 10 秒（既定） | 同等。ただし主要コマンドの値を純正に合わせるとよい |
| リダイレクト | 追従する（FlashAir のリダイレクトは失敗扱い） | 既定 | OK |
| キャッシュ | 無効 | 設定なし（OkHttp の既定でキャッシュ無し） | OK |
| 応答の成功判定 | HTTP 200 のみ | `isSuccessful`（2xx、`OpcHttp.kt:105-109`） | 要確認（202 などの扱い） |
| 非 200 応答の本文 | 読み、`<errorcode>` を取り出す | 読まない（`HttpStatusException` は本文を持たない、`OpcErrors.kt:13-17`） | 修正（10 の項目） |
| 再試行 | `get_caminfo` の失敗（エラー応答を含む）で最大 3 回、2 秒待機。他は再試行しない | 読み取り（`text` / `bytes`）の 503 のみ最大 4 回、400 ms × 回数で待機（`OpcHttp.kt:174-184`）。接続失敗は OkHttp の再試行 | 一部解消。手順 1 の再試行は無い |

送信の種類（純正の `oishare.a` の API）:
- GET（本文なし）、POST（テキスト）、POST（バイナリ）、PUT（クラウド向け。カメラ宛てには使わない）。
- クラウド向けの `x-api-key` と `X-OISHARE-CLIENT` ヘッダは、カメラ宛ての通信には付かない [確認: `x-api-key` の値はカメラログのアップロード先と A-GPS のクラウド向け]。

### 5.2 Wi-Fi（QR、SSID、BSSID、バインド）

#### 5.2.1 カメラ QR の形式（純正 `com.omdigitalsolutions.oishare.f#b`）

[確認] 先頭フィールドで形式を決める。区切りは `,`（最大 7 フィールド）。

| 形式 | フィールド | 内容 |
|---|---|---|
| `OIS1,<ssid>,<pass>` | 3 | 通常の Wi-Fi（セキュリティ種別は既定 1） |
| `OIS2,1,<ssid>,<pass>` | 4 | 同上（OIS2 の書式） |
| `OIS2,3,<ssid>,<pass>,<ssid2>,<pass2>` | 6 | 2 組目は BLE 名と BLE パスコード |
| `OIS3,1,<sec>,<ssid>,<pass>` | 5 | `<sec>` は整数。2 は WPA3-SAE の候補 |
| `OIS3,3,<sec>,<ssid>,<pass>,<bleName>,<blePass>` | 7 | 2 組目は BLE 名とパスコード |

- 各フィールドは文字置換表で変換してから使う（5.2.2 参照）。
- 2 組目が無い（または空）場合、`OIS2`/`OIS3` の n=3 は 1 組目だけの扱い（OIS1 相当）になる [確認]。

**現行（0648d90）:** `net/WifiQr.kt` は `WIFI:` 形式のみを解釈する（`WifiQr.parse`）。`OIS*` は解釈しない。前版からの変化は無い。

#### 5.2.2 文字置換表（検証済み）

[確認] 純正の static 初期化子に 70 組の対応がある。解析して次を確認した（付録 B）。
- 70 組、すべて自己逆写像（同じ表で復号できる）。
- A〜V は和 151 の鏡像（A↔V、B↔U …）。W〜Z は数字 9〜6 と対応（W↔9、X↔8、Y↔7、Z↔6）。
- a〜z は和 219 の鏡像（a↔z、b↔y …）。
- 数字と記号は次の対応: `0↔/`、`1↔-`、`2↔+`、`3↔*`、`4↔%`、`5↔$`。`,↔,`、空白↔空白。
- 表に無い文字は **黙って除去される**（`a(String)` の挙動）。よって、この 70 文字の集合の外にある文字（例: `.`、`_`、`!`、`#`、`@`、`&`）は QR から失われる。カメラ側もこの集合の範囲でパスフレーズを作る、と推定 [推定]。

#### 5.2.3 SSID の構造（純正 `f#b` の分解）

[確認] SSID を `-` で分割し、最後の要素を個体 ID、その直前を種別、それ以外を機種の接頭辞として扱う。
- 種別 `P` を含む SSID（`-P-`）は private、`O`（`-O-`）は one-time と判定（`J2.a#J0`、`WifiSelectActivity`）。
- 接頭辞の例: `OM-…`、`OLYMPUS-…`（実値は未確認 [推定]）。

#### 5.2.4 WifiNetworkSpecifier とバインド

- 純正: 2.2 節の手順。`removeCapability(INTERNET)`、30 秒の打ち切り、3 秒の初期遅延、`bindProcessToNetwork`（プロセス全体）。
- 現行（0648d90、`net/CameraNetwork.kt`）:
  - `join()`（108-136 行）: `setSsid` と `setWpa2Passphrase`（116 行の `removeCapability(INTERNET)` は対応済み）。`requestNetwork` の後、`withTimeoutOrNull(60_000)`（131 行）で待つ。
  - 未対応: WPA3（`setWpa3Passphrase`、`isWpa3SaeSupported`）、BSSID（`setBssid`、位置情報による検索）、3 秒の初期遅延。
  - 束縛: `bindSocket` による**ソケット単位**（プロセス全体は束縛しない。`net/CameraNetwork.kt:61` のコメントに設計方針あり）。純正との差だが、設計として妥当。

#### 5.2.5 Wi-Fi 接続後の検証

- 純正は接続直後に `get_caminfo.cgi` で応答を確認し、`<caminfo>` の有無で成否を決める（3 秒、最大 3 回の再試行）。
- 現行は `find()` / `join()` が 80 番ポートの TCP 接続を試す（`probe()`、最大 3〜5 回）。HTTP の応答確認は `OpcCamera.connect()` の 1 番目（`get_connectmode`）で行う。

### 5.3 イベント（TCP 65000）

[確認] `RemoconReleaseActivity#E2`（HTTP 送信）、`#m2`（受信の生成）、`p071r2.d`（TCP 受信）、`#C2`（フレーム解析）、`#B2`（種別の処理）。

| 項目 | 純正 | 現行 0648d90 |
|---|---|---|
| 開始の CGI | なし（`start_pushevent` は dex に無い） | `start_pushevent.cgi?port=65000`（`profile.pushEvents` の宣言がある場合のみ） |
| 開始の条件 | `switch_cammode.cgi?mode=shutter` の成功（HTTP 200）後 | `CameraSession.install()` で接続時に `events()` を収集開始（宣言が無ければ何もしない） |
| 接続先 | `192.168.0.10:65000`（TCP）。接続は 2 回まで試行 | `EVENT_PORT = 65000`（`opc/Models.kt:23`）。接続は最大 10 回、間隔を広げて再試行（`PushEvents.kt:62-77`） |
| 読み取り | `available()` によるポーリング。読んだバイト列を解析 | `readFully` で 6 バイトのヘッダを読む（`PushEvents.kt:44`） |
| ヘッダ | 4 バイト: [0] = アプリ識別子（1 バイト）、[1] = イベント種別（1 バイト）、[2..3] = 長さ（符号付き 16 ビット、ビッグエンディアン）。[4..] = 長さ分のペイロード | 6 バイト: u16 appId、u16 eventId、u16 len（BE）（`PushEvents.kt:44-51`） |
| 複数フレーム | 1 回の読み取りに複数フレームが入りうる。`length += 4 + payloadLen` で進める | 1 フレームずつ |
| 種別 | 1 = XML（`camerastate`、`takewaitstate`）、3 = ダイアログ表示（`Y2`。切断系と推定 [推定]） | `PushEvent` の定数（AF_RESULT=101 など、仕様書由来、純正の値とは未照合） |
| 停止 | 内部の終了トークン文字列（`PUSHNOTICE_FNISH`）で読み取りを止める（カメラの値ではない） | `stop_pushevent.cgi`（終了時、`events()` の finally） |
| 利用 | — | `CameraSession` が `CAPTURE_DONE` / `MOVIE_STOPPED` で `libraryChanged` を発火する |
| BLE 版 | BLE の通知 `05A02050…` がこの役割。ただし `RemoconReleaseBleActivity#B2`、`#C2` はログを出すだけ | 無し |

`takewaitstate` の既知の値（純正の `B2` の分岐）: `normal`、`exposuring`、`processed`、`exposured`、`focused`、`notfocusing`、`processing`、`normalstate`、`movieonly`。`camerastate` は `takewait` と `nottakewait`。

機種差: 65000 を開くかどうかは、機種ごとの応答を APK から判定できない [未確認]。

### 5.4 ライブビュー（UDP / RTP 風）

[確認] `RemoconV21Activity#af`（開始）、`RemoconV20Activity`（停止・受信の各所）、`jp.olympusimaging.olypare.rtp.UdpAsyncTask`、`P2.a`（受信とフレーム組立）、`OlyLiveviewCtrl`

- 開始: UDP ソケットをエフェメラルポートで作る → 実際のポート番号を取得 → `exec_takemisc.cgi?com=startliveview&port=<N>`（10 秒 / 5 秒）。
- 事前の撮影モード: `switch_cammode.cgi?mode=rec&lvqty=<WxH>`（V20 は 3203 行、V21 は 19226 行）。
- 停止: `exec_takemisc.cgi?com=stopliveview`（5 秒）。

現行（0648d90）: `OpcCamera.liveView()`（`opc/OpcCamera.kt:392-440`）が `DatagramSocket` を link で bind し、`startliveview&port=<sock.localPort>`（402 行）、停止は 431 行。受信は `RtpJpegAssembler`（`opc/RtpJpegAssembler.kt`）。停滞の検知は `LIVEVIEW_STALL_MS = 10_000`。

- 解像度: `lvqty` は commandlist の `switch_cammode` の `rec` 配下にある `cmd2 lvqty` の候補から選ぶ。E-M10 相当の fixture では `0320x0240` と `0640x0480`（`rec` と `shutter` の下）。`0800x0600`（SVGA）は純正が commandlist の有無を判定する [確認]。`changelvqty` は純正に無い [確認]。サイズ変更の方法は rec の再切替と推定 [推定]。現行は `CameraProfile.liveviewSize`（既定 640、無ければ候補の先頭）。

パケット形式（純正 `P2.a#b`、`#d`、`#g` の読み取り）:
- 先頭 12 バイト: byte0 の上位 2 ビットが V = 2。byte0 の bit4 が X（拡張あり。フレーム先頭に付く）。byte1 の bit7 が M（フレームの終端）。
- offset 2: 連番（u16 BE）。offset 4: タイムスタンプ（u32 BE）。
- 拡張（X が 1 のとき）: offset 12 がプロファイル、offset 14 が語数（u16 BE）。拡張の大きさは `語数 × 4` バイト。
- JPEG の開始位置は `16 + 4 × 語数`。JPEG は `FFD8` で始まり `FFD9` で終わる。
- 拡張の中身は TLV（型 u16、語数 u16、値）の列。純正は型 1、3、4、5、8、9、10、12、16、17、18、106、200 を読む（AF 枠や露出などの付随情報と推定）。

現行の状況:
- V = 2 の確認、X ビットと語数による JPEG 開始位置、連番の欠落でフレームを捨てる処理、M ビットでの組み立て、FFD9 の確認は純正と整合する。
- 追加: 拡張長の誤申告に備えて、12 バイト目以降の 512 バイト以内で SOI（`FFD8FF`）を探す（`RtpJpegAssembler.kt:32-43`）。
- TLV は読まない（AF 枠などの機能は未対応）。
- `startliveview` の port は受信側の bind ポートを使う（純正と同じ）。
- ライブビュー停止後の Wi-Fi 起こしは、純正では確認できていない（2.5 節の注記参照）。

### 5.5 映像ストリーム（動画の再生）

[確認] `trans.b`（準備・開始・停止）、`O2.d`（受信）

- 準備（映像 UDP、音声 TCP）: `ready_moviestream.cgi?audiomethod=tcp&videomethod=udp&audioport=65001&videoport=<UDP>`。音声なしのとき: `ready_moviestream.cgi?videomethod=udp&videoport=<UDP>`。音声 TCP は固定 65001。映像 UDP はエフェメラル（`O2.d#E(0)`）。
- 開始: `start_moviestream.cgi?DIR=<path>&startsec=<秒>&audiocodec=pcm&audiosample=24&audiochannel=1&videocodec=jpeg&videoquality=vga&videorate=10`（音声なしのとき `audio*` を省く）。
  - タイムスタンプ版: `start_moviestreamts.cgi?DIR=<path>&starttimestamp=<…>&…`。
- 停止: `stop_moviestream.cgi`（commandlist による）、`exit_moviestream.cgi`。

現行（0648d90）: 映像ストリームは未移植（`start_moviestream` の参照は 0 件）。前版には `movieStreamReady` / `movieStreamStart` があったが、UI からは使われていなかった。

### 5.6 画像一覧・サムネイル・プレビュー・RAW・動画・大容量

[確認] `trans.ImageTransListActivity` の各メソッド（`S7`、`R7`、`U7`、`V7`、`C0640k`、`C0642l`、`J`、`#N`、`#a1` など）

#### 一覧

- `get_imglist.cgi?DIR=/DCIM`（再帰的に子ディレクトリを要求）。DIR は通常そのまま付ける。version 2.20 のときだけ URL エンコードする（`OIShareApplication#l0()`）。
- 応答: 改行（CR を除去）で分割。先頭行はヘッダとして読み飛ばす。行は `dir,file,size,attr,date,time`。
- ディレクトリ判定: attr の 0x10。
- DCF フィルタ: 名前（2 番目のフィールド）が `^\d{3}\w{5}$` に一致し、番号 100 以上。`100__TSB` を除外。
- ソート: 逆順 → 独自の比較子。

現行: `OpcCamera.library()`（`opc/OpcCamera.kt:90-108`）は `/DCIM` から全ディレクトリを再帰する（DCF フィルタ無し）。`OpcParse.imgList`（`opc/OpcParse.kt:22-34`）は `VER_` 行を除く。属性の hidden・system・volume は除外する（前版の `OpcParse` の挙動を継承）。

#### サムネイル

- `get_thumbnail.cgi?DIR=<path>`。応答ヘッダ:

| ヘッダ | 値 | 純正の扱い |
|---|---|---|
| `X-Rotation-Info` | 1、3、6、8（EXIF の向き） | 3 は 180 度、6 は 90 度、8 は 270 度 |
| `X-Movie-Sec` | 秒数（整数） | 動画の長さ |
| `X-Movie-Size` | `WxH` | 動画の解像度 |
| `X-Movie-Stream` | `ok` など | 映像ストリームの可否（`ok` を真とする） |
| `X-GPS-Tag` | `1` | 位置情報付きの写真 |
| `X-Exceed-4GB` | `1` | 4 GB 超の動画。転送キューから除外 |

- 現行は `X-Rotation-Info`、`X-Movie-Size`、`X-Movie-Sec` のみ読む（`opc/OpcCamera.kt:117-125`）。`X-Movie-Stream`、`X-GPS-Tag`、`X-Exceed-4GB` は読まない。

#### プレビュー

- 非 RAW（JPEG、動画）: `get_resizeimg.cgi?DIR=<path>&size=1024`。`get_resizeimg_witherr.cgi` が commandlist にあればそちらを使う。
- RAW: `GetRawImageSupport` が真のときだけ `get_screennail.cgi?DIR=<path>`。偽のときは取得せず、プレースホルダを表示する。
- size の既定は 1024（純正の `U7(path, "1024")` は 2 箇所）。設定由来の別の値も経路によっては使う（未確認）。
- fixture（E-M5 II 相当）の許容値は 1024、1600、1920、2048。

現行: `preview()`（`opc/OpcCamera.kt:131-152`）は `get_screennail` → `get_resizeimg_witherr`（対応時） → `get_resizeimg` の順で、いずれも `size=1920`。RAW の判定は無い。

#### 原本（元ファイル）

- `GET http://192.168.0.10/<path>`（先頭の `/` を除く）。
- 純正は `Range` ヘッダを使わない（dex の `Range` 文字列 0 件）。全体を取得する。
- 現行は `original(path, from)` が再開に `Range: bytes=N-` を付け、EXIF の先頭取得に `Range: bytes=0-65535` を使う（`opc/OpcCamera.kt:181-195`、`224-227`）。機種での挙動は未確認 [未確認]。

#### 動画

- 情報: `get_movfileinfo.cgi?DIR=<path>`（commandlist に存在するとき）。長さは `X-Movie-Sec` を使い、`get_movplaytime` は使わない。
- トリム: `exec_movietrimresize.cgi?DIR=&starttimestamp=&stoptimestamp=&resizeparam=`。進捗は `get_trimresizeprocstatus.cgi`、取り消しは `cancel_trimresize.cgi`。
- 映像ストリーム: 5.5 節（現行は未移植）。

現行: `movieMeta()`（`opc/OpcCamera.kt:198-218`）はサムネイルのヘッダを先に使い、無ければ `get_movplaytime`（非純正）と `get_movfileinfo` で補う。

#### 大容量

- `X-Exceed-4GB: 1` の動画は純正の転送キューから除外する（`ImageTransListActivity` の `onComplete` 内）。現行は扱わない。
- 原本の取得は一括（`Range` なし）。

#### 削除

- `exec_erase.cgi?DIR=<path>`（5 秒）。削除の直前の処理は端末側の一時ファイル削除（`#J6`）だけで、カメラのモード切替は見当たらない [確認: `ImageTransListActivity#K6`、`#ea`、`#J6`]。
- 現行: `GalleryViewModel` の削除から `OpcCamera.delete()`（`exec_erase.cgi`）を呼ぶ（`opc/OpcCamera.kt:229-234`）。PRIVATE 経路では PLAY のまま。

### 5.7 BLE

[確認] `N2.a`（GATT と広告の解析）、`N2.c`（スキャン）、`N2.d`（スキャンの抽象）、`M2.a`（広告の解釈結果）、`M2.b`（コマンド）、`e.java`（状態機械）、`trans.BlePowOnActivity`（電源 ON の画面）、`RemoconReleaseBleActivity`（BLE シャッター）、`device.BluetoothSettingActivity`（BLE 名とパスコードの保存）

現行: BLE は未実装（`0648d90` の `omlight/` に BLE の参照なし。`git grep` の `BLE` 2 件は `IMMUTABLE` の部分一致）。

#### UUID（GATT）

| 用途 | UUID | 備考 |
|---|---|---|
| サービス | `ADC505F9-4E58-4B71-B8CA-983BB8C73E4F` | スキャンフィルタに必須 |
| 特性 A（コマンド） | `82F949B4-F5DC-4CF3-AB3C-FD9FD4017B68` | 書き込み。通知の先頭が `0x05` のときだけ正常と扱う（`g0`） |
| 特性 B（応答） | `B7A8015C-CB94-4EFA-BDA2-B7921FA9951F` | 通知の先頭 `0x04` が応答。アプリは `0x02`（ACK）か `0x03`（NACK）を書き戻す（`q0`、`t0`） |
| 特性 C（イベント） | `05A02050-0860-4919-8ADD-9801FBA8B6ED` | 通知。`t(value)` で上位に渡す |
| CCCD | `00002902-0000-1000-8000-00805f9b34fb` | 3 特性の通知を有効化（`u0`） |

#### 広告（AD 構造）の判定

[確認] `N2.a#V`（AD を走査）、`#X`（UUID 判定）、`#Y`（製造者データ）

- AD 型 `0x07`（128 ビット UUID 一覧）: 16 バイトを 16 進の小文字で連結した文字列が `4f3ec7b83b98cab8714b584ef905c5ad` と一致すること。
- AD 型 `0xFF`（製造者データ）: 長さが 8 バイトであること。
  - [0..1]（LE）が 1232（0x04D0）または 2545（0x09F1）。
  - [2..3]（LE）が 1。
  - [4] は機種・状態の値（`M2.a#u`）。
  - [5] はフラグ。bit 0x01 → `e`、0x02 → `f`、0x04 → `d`、0x08 → `b`、0x20 → `c`（用途は未確定）。
- 端末名が空でないこと。
- 上記の全てを満たす広告だけを候補にする。

#### スキャンと接続

- スキャン: `ScanFilter`（端末名: 任意、アドレス: 任意、サービス UUID: 必須）。スキャン結果の処理に 5 秒のタイマー（`N2.a#e0`）。
- 接続: `connectGatt(context, autoConnect=false, callback)`。接続開始の 20 秒後に打ち切り（`N2.a#a0`）。
- GATT の手順: 接続 → `discoverServices()` → 特性 A、B、C の取得 → CCCD の書き込みで通知を有効化。
- 初期化: 位置情報サービスが無効なら初期化が失敗する（独自コード 131、`M2.b#o`、`#s` = `isLocationEnabled`）。

#### コマンドフレーム

[確認] `M2.b#u`（フレーム生成）、`CallableC0050b#call`（応答の照合）

| 位置 | 内容 |
|---|---|
| 0 | `0x01`（要求） |
| 1 | 連番（送信ごとに 1 増える） |
| 2 | payload の長さ + 3 |
| 3 | グループ（コマンド ID の上位バイト） |
| 4 | `0x01` 固定 |
| 5 | サブコマンド（コマンド ID の下位バイト） |
| 6 .. 5+n | payload（n バイト） |
| 6+n | チェックサム = (グループ + 1 + サブ + Σpayload) の下位 8 ビット |
| 7+n | `0x00` |

- 全長は payload + 8 バイト。
- 応答（特性 B の通知）: [0] = `0x04`、[1] = 連番、[3] = グループ、[5] = サブ、[6] = 結果コード（0 が成功）。

#### コマンド ID（グループ・サブ）と呼び出し元

[確認] `M2.b#CallableC0050b#call` の振り分け。用途は呼び出し元からの推定を含む。

| ID（16 進） | グループ・サブ | payload | 用途 | 呼び出し元 |
|---|---|---|---|---|
| 0x0C02 | 0x0C・0x02 | UTF-8 の文字列（パスコード） | パスコード認証（`j(String)`） | `e.java#d.run` |
| 0x0F01 | 0x0F・0x01 | `[2]` | 電源 ON（`y(timeout)`、ログは「電源ON開始」） | `e.java`（`RunnableC0150e`） |
| 0x1D01 | 0x1D・0x01 | `[mode]` | リモコンモード（`M(mode, timeout)`）。電源 ON 画面は `mode=2` | `trans.BlePowOnActivity#c.run` |
| 0x040F | 0x04・0x0F | `[n]`（シャッター） | BLE シャッター（`z`） | `RemoconReleaseBleActivity#K3` |
| 0x0410 | 0x04・0x10 | `[n]` | 用途未確定（`v`） | — |
| 0x6801〜0x6803 | 0x68・0x01〜0x03 | 任意 | 用途未確定（`D`、`C`、`B`） | — |
| 0x6901〜0x6903 | 0x69・0x01〜0x03 | 任意 | 用途未確定（`K`、`I`、`H`） | — |
| 0x6A01 | 0x6A・0x01 | `[0 または 1]` | 用途未確定（`E`） | — |
| 0x6B01 | 0x6B・0x01 | 任意 | 用途未確定（`G`） | — |

BLE シャッターの対応（`RemoconReleaseBleActivity#K3`）: HTTP の `exec_shutter` 値と BLE の payload の対応は次のとおり。`1stpush` = 1、`1strelease` = 2、`2ndpush` = 3、`2ndrelease` = 4、`1st2ndpush` = 5、`2nd1strelease` = 6（コマンド 0x040F の payload）。

#### BLE 電源 ON の流れ（`trans.BlePowOnActivity`、`e.java`）

1. QR の 2 組目（OIS2 / OIS3 で n = 3）、または BLE 設定画面の入力から、`str.bleName` と `str.blePass` を保存する。
2. 端末名（と任意のアドレス）と、サービス UUID でスキャンし、候補に接続する。
3. パスコードを送る（0x0C02）。結果 0 なら次へ。
4. 電源 ON またはリモコンモードを送る（0x1D01 の payload 2 を `M(2, 10 s)` で。電源 ON 画面の経路）。結果 0 なら成功として次へ（約 5.5 秒後に次の画面）。
5. 成功後は Wi-Fi 側の検出と接続へ進む（通常の経路）。
- 補足 [推定]: `e.java#H()` は、広告のフラグのビット 0x04 と 0x08 が要求値と一致するまで次へ進まない。

BLE 機能の有無: caminfo の `BleFunctionDetailList/Func` に `BleLocation`（`G0()`）と `BleShutter`（`H0()`）。どの機種がどちらを持つかは APK からは判定できない [未確認]。

### 5.8 応答 XML とエラー

[確認] `oishare.a` の非 200 応答処理、`J2.a` の各コールバック、`track.b#f`

- 成功: HTTP 200（純正）。
- 非 200: 本文を読み、`<errorcode>NNNN</errorcode>` を探す。
  - `4001` は `f8235c = 4001`。GPS 系の `track.b` で「再試行可」の判定に使う（`onComplete` の分岐）。
  - `1000` は `get_dcffilenum.cgi` の場合だけ `1000`。
  - 他の値の意味は未確定。
- 結果語: `<result>ok</result>` / `<result>ng</result>` が多数（リモコン画面の判定）。撮影結果は `<take>ok|ng</take>` と `<affocus>`。
- 接続の判定語: `<caminfo>`（get_caminfo）、`<connectmode>`（get_connectmode）、`<version>`（get_commandlist）。

現行（0648d90）:
- `opc/OpcParse.kt:checkOk` 相当（`OpcParse.checkOk`）は 2xx の本文の `errorcode`、`take`、`result` を読み、`CameraErrorException`（`opc/OpcErrors.kt:20-21`）と `TakeFailedException`（同 24-25）を投げる。
- 非 2xx は `HttpStatusException(cgi, code)`（同 13-17）で、本文を読まない。503 は `isBusy`、404 は `isNotFound`。
- したがって、純正が非 200 の本文から取り出す `<errorcode>`（4001、1000）は現行では取れない。

---

## 6. 現行実装の具体的な修正提案（0648d90 基準）

凡例: 変更の対象は `0648d90` のファイル。優先度は 1.2 節に揃えた。着手前に作業ツリーの最新版を確認すること。

### 6.1 P1（機種・モードで失敗しうる）

1. **One-Time 接続で PLAY 切替と時刻同期を省く**
   - 対象: `opc/OpcCamera.kt` の `connect()`（`gate.with(CamMode.PLAY) {}` と `syncClock()`）、`session/CameraSession.kt`（`open()`）。
   - 変更: `ConnectMode.ONETIME` のとき、`gate.with(PLAY)` と `syncClock()` を実行しない。`library()` の `get_rsvimglist` は残す（既に対応している）。
   - 検証: One-Time 接続の実機ログ（7.1 の 1）。

2. **イベント受信を純正の方式にする**
   - 対象: `opc/PushEvents.kt`（フレーム形式）、`opc/OpcCamera.kt` の `events()`（開始条件）、`session/CameraSession.kt`（`install()` の収集）、`opc/CameraProfile.kt:109`（`pushEvents`）。
   - 変更:
     - フレームのヘッダを 4 バイト（appId 1、event 1、len 2 BE）に変える（`PushEvents.kt:44-51`）。
     - 開始の条件を「`switch_cammode?mode=shutter` の成功後」にする。`start_pushevent` の宣言には依存しない。接続先は 65000（`EVENT_PORT`）。
     - シャッターモードを離れたら受信を止める（`stop_pushevent` は呼ばない）。
   - 検証: 6.2 のフレーム分割テスト、実機での 65000 の応答確認（7.1 の 3）。

3. **方言の残骸（AIR 系の名前）を除く**
   - 対象: `opc/OpcCamera.kt:267-283`（`takeMotion` の HTTP エラー時の切替え。`newstarttake` への切替えを削除）、`opc/CameraProfile.kt:62-63, 70, 75-81, 84-85, 102-104, 111-112`（AIR 判定、`switch_cameramode`、`newctrlzoom`、`newstart…movietake`、`exec_protect`、`playmaintenance`）、`opc/Models.kt:33, 42-43, 50`（`MAINTENANCE`、`OPC`）、`opc/OpcCamera.kt:201-208`（`get_movplaytime` のフォールバック）、`ui/gallery/ViewerScreen.kt:165,170`（保護操作）。
   - 変更:
     - `takeMotion` は `starttake` だけを使う。エラーは呼び出し側へ返す（503 は busy として扱う）。
     - AIR 判定を削除する。方言は `starttake` と `ctrlzoom` に固定する。
     - `protect` と保護の UI を削除（または非表示）する。
     - 秒数は `X-Movie-Sec` のみにする（`get_movplaytime` は使わない）。

4. **能力判定を純正の 5 語と版数に合わせる**
   - 対象: `opc/Capabilities.kt:20-33`（`allows` の未知は真）、`opc/CameraProfile.kt:66-123`、`opc/OpcParse.kt:167-245`（`version` の解析は済み）。
   - 変更:
     - `get_connectmode`、`switch_cammode`、`exec_takemotion`、`exec_takemisc`、`get_camprop` の全存在を「対応」の条件にする。欠けたら「非対応」を UI に出す（接続は成立させてよい）。
     - 版数（`<version>`）を `CameraProfile` に持たせ、リモコン機能の入口で純正の振り分け（3.2）に使う。
     - 「未知は試行してよい」は残してよいが、UI の機能表示は「非対応」扱いとする。
   - 検証: fixture（E-M5 II 相当 4.00、E-M10 相当 2.20）の判定結果が純正と同じになること（6.2）。

5. **UA の切替えを撤去する**
   - 対象: `opc/OpcHttp.kt:74-90`（`handshake()`）、`opc/Models.kt:19-20`（`UA_SPEC`）。
   - 変更: `OI.Share v2` 固定。handshake の再試行は同じ UA で行う。`OlympusCameraKit` の定数は削除する。
   - 注意: 純正は UA を切り替えない。切替えで相手の状態が変わる恐れがある。

6. **動画停止後の Wi-Fi 起こしと keep-alive の条件**
   - 対象: `opc/OpcCamera.kt`（`keepAlive()` 525-528、動画関連の停止処理）、`session/CameraSession.kt`。
   - 変更:
     - `caps.caminfo` の `WifiWakeupAtUdpStop` が `need` のとき、動画ストリーム（移植する場合）の停止の 1 秒後に `get_connectmode.cgi` を 300 ミリ秒のタイムアウトで送る（ライブビューの停止後にも必要かは実機で確認）。
     - `set_timeout.cgi?timeoutsec=1800` は connectmode が `playmodeonly_private` かつ `set_timeout` 対応のときだけ、約 300 秒ごとに送る。接続時 1 回のみにしない。

7. **Wi-Fi 参加の不足を埋める（WPA3、BSSID、QR）**
   - 対象: `net/CameraNetwork.kt:108-136`（`join`）、`net/WifiQr.kt`。
   - 変更:
     - セキュリティ種別 2 かつ `isWpa3SaeSupported()` のとき `setWpa3Passphrase`。
     - 任意機能として、SDK 31 以上で BSSID を検索して `setBssid`（位置情報権限が必要。失敗しても接続は続ける）。
     - `OIS1` / `OIS2` / `OIS3` の解析と、5.2.2 の置換表（表に無い文字は除去）を追加する。`WIFI:` の解析は残す。2 組目（BLE 名とパスコード）を保持できる型にする。
   - 検証: 6.2 の置換表テスト。実機の QR（7.1 の 11）。

8. **`playmodeonly_private` を正しく扱う**
   - 対象: `opc/Models.kt:47-52`（`ConnectMode.of`）、`opc/OpcCamera.kt`（keep-alive の条件）。
   - 変更: `"playmodeonly_private"` を `ConnectMode` の値として追加する（private 系として扱い、keep-alive の条件に使う）。`UNKNOWN` のままにしない。

9. **シャッターの既定の順序を実機で比べる**
   - 対象: `opc/OpcCamera.kt:289-303`（`shutterRelease`）。
   - 変更: 純正の既定（`1st2ndpush` → `2nd1strelease`）を実機で試す。失敗したら 2 段式（現行）に戻す設定を入れる。

### 6.2 P2（診断・品質・効率）

10. **非 200 応答の本文を読む**
    - 対象: `opc/OpcErrors.kt:13-17`（`HttpStatusException`）、`opc/OpcHttp.kt:105-109`（`open`）。
    - 変更: 非 2xx の本文を読み、`<errorcode>` を取り出して例外に入れる。`4001` と `1000` の扱いは、意味が確定するまでログに残す。

11. **同時実行の方針を決める**
    - 対象: `opc/OpcHttp.kt:46-49, 193`（`MAX_PARALLEL = 4`）。
    - 変更: 純正は単一キュー。現行は 4 並列。撮影・ライブビュー・読み取りの競合を避けるため、カメラ宛ては 1〜2 並列にするか、撮影系だけ直列化する。

12. **画像一覧のフィルタとヘッダの扱い**
    - 対象: `opc/OpcCamera.kt:90-108`（`library`、`listDir`）、`opc/OpcParse.kt:22-34`（`imgList`）。
    - 変更:
      - ディレクトリ名（名前、2 番目のフィールド）が `^\d{3}\w{5}$`（番号 100 以上）のものだけ再帰する。`100__TSB` を除外する（縮小画像用と推定、要確認）。
      - version 2.20 の場合のみ `DIR` を URL エンコードする。`diff=+0900` の `+` は、純正（2.20 以外）と同じく生で送るのが基本。OkHttp の `addQueryParameter` が `+` を素通しするかは要確認 [推定]。

13. **サムネイルの追加ヘッダと 4 GB 超**
    - 対象: `opc/OpcCamera.kt:117-125`（`thumbnail`）、`opc/Models.kt:82-96`（`Thumb`）。
    - 変更: `X-Movie-Stream`、`X-GPS-Tag`、`X-Exceed-4GB` を読む。`X-Exceed-4GB: 1` の動画は転送対象から外し、UI に理由を出す。

14. **プレビューの既定サイズと RAW 分岐**
    - 対象: `opc/OpcCamera.kt:131-152`（`preview`）、`opc/OpcParse.kt`（`GetRawImageSupport` を読む口）。
    - 変更: `size` の既定を 1024 にする（許容値は commandlist の `get_resizeimg` の候補から選ぶ）。RAW は `GetRawImageSupport` が真のときだけ `get_screennail` を使う。偽のときは取得せず、プレースホルダを返す。

15. **`caminfo` のフラグを使う口を作る**
    - 対象: `opc/OpcParse.kt:158-161`（`camInfo`）、`opc/Models.kt:98-102`（`CameraInfo`）、`opc/CameraProfile.kt`（`resolve`）。
    - 変更: `raw` の値を `CameraProfile` の型付きの値（`wifiWakeupAtUdpStop`、`maxPostBodySize`、`rawSupport`、`compact`、`bleFunctions`）に変換する。

16. **Range の使用を見直す（要実機確認）**
    - 対象: `opc/OpcCamera.kt:181-195`（`originalHead`、EXIF 先頭 `Range: bytes=0-65535`）、`224-227`（`original`、再開）、`transfer/Downloader.kt:51-65`（再開と 206・416）。
    - 変更: 純正は `Range` を使わない。実機で 206 が返るかを確認する。返らない機種では常に先頭から取得する（既存の 200 の分岐で動く）。EXIF の先頭取得は、`Range` が効かない機種では 200 の全量が送られてくる。現行は先頭 64 KiB で読み切って閉じるので、通信量の点は実害が小さい。`get_exif` を優先する案を検討する。

17. **接続時の順序（純正と揃える）**
    - 対象: `opc/OpcCamera.kt` の `connect()`。
    - 変更: `get_caminfo` を最初に送り、`<caminfo>` の有無で接続確認を行う（純正の手順 1）。その後 `get_connectmode`、`get_commandlist`。

18. **BLE（機種要件の確認後）**
    - 新規モジュール（例: `ble/`）として分離する。最初は読み取り（スキャンと広告の解析）だけを実機で確認する。
    - 電源 ON（0x0F01 / 0x1D01）、パスコード（0x0C02）、BLE シャッター（0x040F）の順で実装する。
    - 位置情報サービスが無効なら 131 相当のエラーを出す。

### 6.3 テストで確かめられること（実機不要）

- **置換表**: 純正の 70 組を使い、`decode(encode(x)) == x` と、表に無い文字の除去を確認する。
- **判定の fixture**: `em5_commandlist.xml`（版数 4.00）と `em10_commandlist.xml`（版数 2.20）に対し、必須 5 語の判定、版数の正規化（`4.00` と `2.20`）、2.20 の URL エンコード分岐が純正どおりになること。
- **イベントのフレーム**（修正後）: 4 バイトヘッダ（appId 1、event 1、len 2 BE）の分割と連結。1 回の読み取りに 2 フレームが入る場合を含む。
- **RTP**: JPEG の開始位置（`16 + 4 × 語数`）、連番の欠落で捨てる処理、M ビットの終端、SOI の探索。
- **リスト解析**: ヘッダ行の読み飛ばし、`100__TSB` の除外、名前の正規表現のフィルタ。
- **UA**: handshake が `OI.Share v2` だけを送ること（切替えが無いこと）。
- **One-Time**: onetime の `connect()` が PLAY 切替と時刻同期を送らないこと（モックのリクエストログで確認）。

### 6.4 前版の提案で、現行では不要になったもの

- マイセット送信のバイト列の修正（機能削除）。
- `changelvqty` の削除（既に無い）。
- `get_imageinfo` の削除（既に無い）。
- 削除の管理モード（PRIVATE では不要。AIR 判定時のみ残っている）。

---

## 7. 未確定事項と実機での確かめ方

### 7.1 未確定事項（優先度順）

1. **One-Time 接続で `switch_cammode?mode=play` が拒否されるか**（現行の `connect()` の挙動）。確かめ: One-Time 接続（SSID に `-O-`）で現行 OMLight を実行し、ログを取る。
2. **`<version>` が無い commandlist の実在**。fixture は 4.00 と 2.20 で、欠落の例はない。純正は版数未設定として扱う。確かめ: 実機の `get_commandlist.cgi` の生データを保存する。
3. **TCP 65000 の応答形式**（4 バイトヘッダの実在、開くタイミング、シャッターモード以外で開くか）。確かめ: `switch_cammode?mode=shutter` の後に 65000 へ接続し、受信バイトを 64 バイトまで保存する。
4. **`start_pushevent` を宣言する機種の有無**。確かめ: 機種ごとに commandlist を保存し、宣言の有無を見る（純正 APK には無い）。
5. **`WifiWakeupAtUdpStop=need` の対象機種と、ライブビュー停止後にも Wi-Fi 起こしが必要か**。確かめ: `caminfo` の生データを保存し、ライブビュー停止後と動画ストリーム停止後の応答（wake probe の有無）を比較する。
6. **`MaxPostBodySize` の値（機種別）**。確かめ: `caminfo` の値を保存する（マイセット機能を再実装する場合の前提）。
7. **`Range` 応答（206）の有無**（純正は未使用）。確かめ: 原本の GET に `Range: bytes=1000-` を送り、206 と `Content-Range` を確認する。
8. **シャッターの 2 段式と 1 ショット式の機種差**。確かめ: 同一機種で `1st2ndpush` → `2nd1strelease` と 2 段式の両方を試し、撮影結果を比較する（撮影は破壊的ではないが、カメラ側の状態を変える）。
9. **BLE の必要性と広告フラグ**（5 バイト目、6 バイト目の意味。0x6801〜0x6B01 の用途）。確かめ: BLE 機能を持つ機種で広告を保存し、フラグの変化を観察する。コマンドの送信は 7.4 の手順による。
10. **`digitalzoomshift` の `dir` 引数**（純正は引数なしの経路がある）。確かめ: 引数あり・なしで応答を比較する。
11. **カメラ QR の実物と置換表の結果**。確かめ: カメラの液晶に表示される QR を読み取り、`OIS` の形式と復号後の SSID を比較する（パスフレーズは保存しない）。
12. **`get_resizeimg` の許容サイズ**（機種別）。確かめ: commandlist の `get_resizeimg` の候補を保存する。
13. **4 GB 超の動画の挙動**。確かめ: 4 GB を超える動画がある場合に `X-Exceed-4GB` を読んで応答を保存する。
14. **`100__TSB` ディレクトリの中身**。確かめ: 一覧の応答を保存し、中身が縮小画像かを確認する。
15. **`get_camprop` の `com=check` と `com=get` の用途**。確かめ: 主要プロパティで応答を保存する。
16. **`0648d90` で残る非純正 CGI の実機での応答**（`start_pushevent`、`exec_protect`、`get_movplaytime`、`switch_cameramode`）。確かめ: fixture にない名前で 404 かどうか、副作用が無いかを確認する（`exec_protect` は状態を変えるため、呼ばずに確認する）。

### 7.2 `camprobe.py` に足すべき項目

現状の `camprobe.py` は UA を両方試す（`probe_ua`）。純正の挙動に合わせて次を足す。読み取り専用のものと、状態を変えるもの（`--allow-write` が必要）を分ける。

| 追加項目 | 種類 | 内容 | 期待される出力 |
|---|---|---|---|
| `--order` | 読み取り | `get_caminfo` → `get_connectmode` → `get_commandlist` の順に送り、各応答を保存する。UA は `OI.Share v2` のみ（UA の総当たりはしない） | 各応答の本文と HTTP ステータス |
| `--caps` | 読み取り | `caminfo` のフラグ（`model`、`type`、`WifiWakeupAtUdpStop`、`MaxPostBodySize`、`GetRawImageSupport`、`BleFunctionDetailList`）を抽出して表示 | フラグの一覧 |
| `--require5` | 読み取り | commandlist に `get_connectmode`、`switch_cammode`、`exec_takemotion`、`exec_takemisc`、`get_camprop` が含まれるかを判定。`<version>` の値を正規化して表示 | 対応 / 非対応、版数 |
| `--absent` | 読み取り（呼ばない） | commandlist に `start_pushevent`、`exec_protect`、`get_movplaytime`、`switch_cameramode`、`newstarttake` が含まれるかだけを確認（呼び出しはしない） | 含まれる / 含まれない |
| `--event65000` | 状態変更あり | `switch_cammode?mode=shutter` → 65000 へ接続 → 受信バイトを 64 バイトまで保存 → `switch_cammode?mode=play` で戻す | 受信バイトの 16 進ダンプ |
| `--thumb-headers` | 読み取り | `get_thumbnail` を動画と写真の両方に送り、`X-Movie-Sec`、`X-Movie-Size`、`X-Movie-Stream`、`X-GPS-Tag`、`X-Exceed-4GB`、`X-Rotation-Info` を表示 | ヘッダの一覧 |
| `--resize-sizes` | 読み取り | commandlist の `get_resizeimg` の `size` 候補を表示。`size=1024` の応答長を記録 | 候補と応答長 |
| `--rtp-dump` | 状態変更あり（ライブビューの開始と停止を伴う） | `startliveview` の後、最初の 3 パケットの先頭 16 バイトと拡張の語数を保存。TLV の型を列挙 | 先頭バイトとの対応表 |
| `--wake-probe` | 状態変更あり（ライブビューの開始と停止を伴う） | 映像停止の 1 秒後に `get_connectmode`（300 ms）。その後 N 秒待って `get_caminfo` が応答するかを記録 | 応答の有無と時間 |
| `--range-check` | 読み取り | 原本に `Range: bytes=1000-` を送り、206 と `Content-Range` を記録 | ステータスとヘッダ |

注意: `start_pushevent`、`exec_protect`、`exec_erase`、`set_camprop`、`exec_pwoff`、`exec_reboot`、`starttake`、BLE の電源・モード系は、確認用の既定の動作に含めない。

### 7.3 モック・ユニットテストで確かめられること

6.3 を参照。`mockcam.py` には次を足すと確認しやすい。
- `Content-Type` とボディのバイト列をログに出す（POST の検証）。
- `start_pushevent` を 404 にする（OMLight 側の挙動の確認）。
- 65000 番の TCP 待ち受けを追加し、4 バイトヘッダのフレームを送る（イベント受信の検証）。
- `switch_cammode?mode=shutter` の後に 65000 へ接続する動きを再現する。

### 7.4 破壊的・状態変更を伴う確認（明示的な許可が必要）

次の操作は、テスト用の使い捨てのデータとカメラ設定を使い、明示的な許可（`--allow-write` など）があるときだけ行う。
- `exec_erase.cgi`（削除）、`exec_protect.cgi`（保護）、`set_camprop.cgi`（設定変更）
- `request_restoremysetdata.cgi`（マイセットの書き込み）
- `exec_pwoff.cgi`、`exec_reboot.cgi`（電源）
- `starttake`、`startmovietake`（撮影。カメラの記録を増やす）
- BLE の 0x0F01、0x1D01、0x0C02、0x040F（電源、モード、パスコード、シャッター）

---

## 付録 A. 再現手順

1. APK を新規の空ディレクトリに展開する（APK は実行しない）。
   ```
   mkdir apk_x && unzip -q com.omdigitalsolutions.oishare_v157.apk -d apk_x
   ```
2. jadx 1.5.7 で `classes.dex` をデコンパイルする（GitHub Releases の `jadx-1.5.7.zip`）。
   ```
   jadx -j 8 -d jadx_out --show-bad-code apk_x/classes.dex
   ```
   - 出力中の ERROR は 15 件（一部のメソッドのみ失敗）。
3. dex の文字列を抽出する。
   ```
   strings -n 3 apk_x/classes.dex > dex_strings.txt
   ```
4. CGI 名を数える（68 件）。
   ```
   grep -oE '[A-Za-z0-9_]+\.cgi' dex_strings.txt | sed 's/\.cgi$//' | sort -u | wc -l
   ```
5. 名前の有無（dex）と、OMLight の参照（HEAD）を突き合わせる。
   ```
   grep -c -F -- 'start_pushevent' dex_strings.txt
   git grep -n -F 'start_pushevent' HEAD -- omlight/app/src/main/java
   ```
6. 文字置換表の検証。`com/omdigitalsolutions/oishare/f.java` の static 初期化子の `map.put('x', 'y')` を正規表現で抽出し、70 組で、自己逆写像（`m[m[a]] == a`）であることを確認する。
7. マイセット送信のバイト化け（前版の P0）の再現: 0x00〜0xFF の列を ISO-8859-1 で文字列化し、UTF-8 で符号化すると長さが変わることを確認する。

## 付録 B. 検証ログ（主要な件数）

| 検査 | 結果 |
|---|---|
| dex の文字列 0 件 | `OlympusCameraKit`、`start_pushevent`、`stop_pushevent`、`switch_cameramode`、`newstarttake`、`newstartmovietake`、`newstopmovietake`、`newctrlzoom`、`changelvqty`、`playmaintenance`、`exec_protect`、`get_imageinfo`、`get_movplaytime`、`switch_commpath`、`get_activate`、`exec_shuttermisc`、`eventport`、`OPC`（connectmode の値として） |
| dex の文字列 1 件以上 | `starttake`（6）、`get_connectmode`（2）、`connectmode`（6）、`private`（6）、`onetime`（1）、`playmodeonly_private`（1）、`assignaflock`（1）、`releaseaflock`（1）、`telemove` / `widemove` / `teleterm` / `wideterm`（各 1）、`exec_takemisc`（15）、`pushEventExecution` / `receivePushEvent`（各 1、ログ文字列のみ） |
| `.cgi` 名 | 68 種。現行の `omlight/` が参照していない純正の名前は 10 種で、fwup 7 種、`send_agpsassistdata`、`update_agpsassistdata`、`clear_cameralogdata`（方針どおり不移植） |
| 純正の `Range` | 0 件（HTTP ヘッダとして） |
| 純正の `bindProcessToNetwork` | `OIShareApplication#E0`（Wi-Fi の束縛）と `#q0`（解除） |
| 0648d90 での参照数 | `myset` 0、`changelvqty` 0、`get_imageinfo` 1（コメントのみ）、`WifiWakeupAtUdpStop` 0、`MaxPostBodySize` 0、`GetRawImageSupport` 0、`BleFunction` 0、`OIS1/2/3` 0、`setWpa3Passphrase` 0、`setBssid` 0、`start_moviestream` 0、`start_pushevent` 5、`exec_protect` 4、`newstarttake` 等 8、`switch_cameramode` 2、`playmaintenance` 5、`OlympusCameraKit` 2、`set_timeout` 2、`Range` 14、`errorcode` 3 |
| マイセット送信の再現（Python） | 320 バイト → 482 バイト。0x80 以上の 162 バイトが 2 バイトに化ける（前版の経路。0648d90 では機能削除） |
| 置換表（純正の static 初期化子） | 70 組。全て自己逆写像。A〜V は和 151 の鏡像（22 組）、W〜Z は数字 9〜6 に対応、a〜z は和 219 の鏡像（26 組）、記号と数字は `0↔/`、`1↔-`、`2↔+`、`3↔*`、`4↔%`、`5↔$`、`,↔,`、空白↔空白 |
| APK の sha256 | `bf5cbf075c76116c1ca3c05c586962fecd11096970f8ecd68ad3e695add329bf` |
| classes.dex の sha256 | `596035c7e7a7b6f09bd59348cf4055f6743fc6ec3e574e0d19a9199e58e3aea7` |
| 純正の版数（既知の一覧） | 5.50、5.30、5.20、5.00、4.50、4.40、4.20、4.10、4.00、3.20、3.10、3.00、2.60、2.50、2.40、2.30、2.20、2.10、2.00 |
| fixture の commandlist（OMLight の test/resources） | E-M5 II 相当: 版数 4.00、`get_resizeimg` の size 候補 1024 / 1600 / 1920 / 2048、`start_pushevent` なし。E-M10 相当: 版数 2.20、`start_pushevent` なし、`exec_shuttermisc` あり（純正 APK には無い名前） |

## 付録 C. 限界

- 実機で未検証。すべて静的解析（jadx のデコンパイルと dex の文字列）に基づく。
- R8 による難読化のため、一部のメソッド名や値の意味は推定（[推定] と記載）。フラグの意味は呼び出し元からの推定を含む。
- 現行 0648d90 の確認は、関数の一覧、grep、主要ファイルの読解に基づく。`ui/` と `transfer/` の全体は精読していない（[未確認] と記載した箇所）。
- 本レポートは APK の挙動の事実（CGI 名、パラメータ、順序、ポート、フォーマット、分岐条件）だけを記述し、純正のコードは転載していない。
- 純正が呼ぶ名前が OMLight にとって安全かどうかは、実機で確かめるまで判断しない（7.4）。
- 本ファイルは未コミット。リポジトリの HEAD（0648d90）に含まれているのは作成途中の版。

# OI.Share v1.5.0（versionCode 157）純正 APK と OMLight の通信差分調査レポート

- 作成日: 2026-12-11
- 対象 APK: `com.omdigitalsolutions.oishare_v157.apk`（sha256 `bf5cbf075c76116c1ca3c05c586962fecd11096970f8ecd68ad3e695add329bf`、20,423,505 バイト）
  - manifest: versionName 1.5.0 / versionCode 157 / minSdk 30 / targetSdk 36 / package `com.omdigitalsolutions.oishare`
  - 単一の `classes.dex`（sha256 `596035c7e7a7b6f09bd59348cf4055f6743fc6ec3e574e0d19a9199e58e3aea7`）
- 対象 OMLight: コミット `8754219`（version 0.13.1 / code 21）の内容を基準に読解。
  - 作業ツリーは並行リファクタ中（`cam/` の削除、`net/` `opc/` `session/` `transfer/` `media/` への移動が進行）。このため現行コードの引用は **HEAD 版（`git show HEAD:...`）** で行い、WIP で既に変わっている点は「WIP 注記」として別に示す。
- 方法: jadx 1.5.7 で `classes.dex` をデコンパイル（APK は実行していない）。dex の文字列テーブル抽出、主要クラスの手読み、OMLight との突き合わせ。コードは転載せず、プロトコル上の事実（CGI 名、パラメータ、順序、ポート、フォーマット、分岐条件）のみ記述する。
- 凡例:
  - **[確認]** … 純正 APK の文字列またはコードで確認した（根拠を併記）。
  - **[推定]** … 状況証拠からの推定。
  - **[未確認]** … 実機または別資料が必要。
- クラス名は jadx の出力名（R8 による難読化名を含む）で記す。例: `J2.b#d1` は `J2/b.java` の `d1()`。

---

## 1. 要約

### 1.1 結論

1. 純正の接続は「`get_caminfo` → `get_connectmode` → `get_commandlist` →（条件付きで）`switch_cammode?mode=play` → `set_utctimediff`」の一本道。分岐は **接続モード（`connectmode` の文字列）** と **`caminfo` / `commandlist` の機能フラグ** で行い、機種名での分岐はほぼ無い（特例 2 件と UI 表示のみ）。
2. 純正 APK には次の名前が **1 件も無い**（dex 文字列で 0 件）: `OlympusCameraKit`、`start_pushevent`、`stop_pushevent`、`switch_cameramode`、`newstarttake`、`newstartmovietake`、`newstopmovietake`、`newctrlzoom`、`changelvqty`、`playmaintenance`、`exec_protect`、`get_imageinfo`、`get_movplaytime`、`switch_commpath`。OMLight はこれらの一部を呼んでおり、AIR 系の推測由来の経路が OM-D 系の実機で意味を持つ根拠は APK からは得られない。
3. 純正が扱う方言は OI.Share 系のみ（`starttake` / `ctrlzoom` / `switch_cammode` / `exec_shutter`）。対応判定は commandlist に `get_connectmode` / `switch_cammode` / `exec_takemotion` / `exec_takemisc` / `get_camprop` の 5 語が全て含まれるかで行う（判定はリモコン/レリーズ画面の入口）。
4. Wi-Fi 参加は WifiNetworkSpecifier 一本（minSdk 30）。`NET_CAPABILITY_INTERNET` を外し、30 秒で打ち切り、セキュリティ種別に応じて WPA3-SAE / WPA2 を使い分ける。カメラの QR は **`OIS1` / `OIS2` / `OIS3` 形式**（文字置換あり）で、OMLight の `WIFI:` 解析では読めない。
5. イベント通知は CGI で開始せず、シャッターモードへの切替成功後に **`192.168.0.10:65000` へ直接 TCP 接続** する。フレームヘッダは **4 バイト**（OMLight の想定は 6 バイト）。
6. BLE は純正が実装している（電源 ON、パスコード、リモコンモード、BLE シャッター）。OMLight は未実装。BLE が必要な機種の範囲は APK からは確定できない。
7. 純正は HTTP を単一キューで直列化する。OMLight は直列化していない（OkHttp 既定で同一ホストへ最大 5 並列）。

### 1.2 不足点トップ 10（優先度順）

優先度: **P0** = 確定バグ、またはデータ破損・接続不能の高いリスク。**P1** = 機種・モードによって失敗しうる。**P2** = 診断・品質。

| 順 | 優先度 | 不足・誤り | 影響 | 根拠（純正 / 現行 HEAD） |
|---|---|---|---|---|
| 1 | P0 | マイセット復元の POST 本体が破損する。`mysetSendChunk` がバイト列を ISO-8859-1 で文字列化し、`text/plain;charset=utf-8` で送るため、0x80 以上のバイトが 2 バイトに化ける（再現: 320 バイト → 482 バイト）。チャンク長も 64 KiB 固定で `MaxPostBodySize` を無視している。 | マイセット復元データの破損、カメラ側の拒否 | 純正: `settings.myset.a#o` が生バイトを `application/octet-stream` で送り、長さは `min(MaxPostBodySize, 残り)`。現行: `OpcClient.kt:1326-1339`、`ui/CamViewModel.kt:345-350`、`OpcTransport.kt:129-141` |
| 2 | P1 | One-Time（`onetime`）接続でも `switch_cammode?mode=play` と `set_utctimediff` を送る。純正は `onetime` でこの 2 つを省略する。 | シェア用ワンタイム接続で接続が失敗する恐れ（要実機確認） | 純正: `J2.a#u0`、`J2.a#A0`、`J2.d#B`（onetime 判定）。現行: `OpcClient.kt:41-75`、`cam/CamSession.kt:64` |
| 3 | P1 | イベント経路が純正と別物。現行は `start_pushevent` で任意ポートを開き、6 バイトヘッダ（u16 × 3）を読む。純正は CGI を呼ばず `192.168.0.10:65000` へ直接接続し、ヘッダは 4 バイト（1 + 1 + u16 BE）。 | 現行のイベント受信は機種を問わず動かない、または誤解析する恐れ | 純正: `RemoconReleaseActivity#E2` / `#m2`、`p071r2.d`、`#C2`。現行: `EventReceiver.kt:118-133`、`OpcClient.kt:177-201`、`ui/CamViewModel.kt:590-597` |
| 4 | P1 | 純正に存在しない CGI・方言・モードを呼ぶ: `start_pushevent`、`switch_cameramode`、`newstarttake`、`newstartmovietake` / `newstopmovietake`、`newctrlzoom`、`changelvqty`、`exec_protect`、`get_imageinfo`、`get_movplaytime`、`get_state`、管理モード `playmaintenance`。 | 404 や拒否で失敗する。保護ボタンは確実に失敗する。管理モードの往復は純正に根拠がない。 | dex 文字列 0 件（付録 B）。現行: `OpcClient.kt:82-102`、`501-517`、`689-695`、`736-744`、`960-973`、`989-998`、`345-351`、`1134-1142`、`ui/CamViewModel.kt:1062-1068` |
| 5 | P1 | 接続の成否判定が緩い。commandlist が空でも `supports()` が真を返し、`<version>` 欠落や必須 5 語の欠落を検出しない。 | 非対応機で中途半端に接続し、誤った CGI を送る | 純正: `p011c2.F#X`、`RemoconActivity#checkSupportVersion`。現行: `OpcModels.kt:89-95`、`OpcClient.kt:41-75` |
| 6 | P1 | UA を切り替える。現行は handshake のタイムアウトや 400〜404 で `OlympusCameraKit` に切り替える。純正は全 HTTP で `OI.Share v2` 固定（APK に `OlympusCameraKit` は無い）。 | 不要な切替で、応答が不安定な機種での再試行が増える | 純正: `oishare.a#c`（UA 設定は `http://192.168.0.10/` で始まる URL のみ）。現行: `OpcTransport.kt:143-158`、`175-183`、`OpcModels.kt:13-21` |
| 7 | P1 | Wi-Fi 起こしが未実装。`caminfo` の `WifiWakeupAtUdpStop=need` の機種では、純正は動画ストリーム（UDP）の停止の 1 秒後に `get_connectmode`（300 ms）を送る（ライブビュー停止後に同じ処理が必要かは未確認）。keep-alive も純正は `playmodeonly_private` かつ `set_timeout` 対応時に限り約 300 秒ごとに送る。現行は全機種で接続時に 1 回だけ。 | 機種依存で、停止後の応答不能や切断が起きる恐れ | 純正: `I2.i#l` / `#i` / `#h`、`trans.b`（what=2 のハンドラ）、`J2.a` の `l#s`。現行: `OpcClient.kt:1542-1547`、`cam/CamSession.kt:66-69` |
| 8 | P1 | Wi-Fi 参加（Android 10 以上の経路）が不足。`requestCameraAp` は無期限に待つ（純正は 30 秒）。WPA3（セキュリティ種別 2）と BSSID に未対応。カメラ QR の `OIS1/2/3` を解釈せず、`WIFI:` だけを解釈する。 | 接続画面が止まる。QR から接続できない。 | 純正: `J2.e#W` / `#b.run` / `#c`、`com.omdigitalsolutions.oishare.f#b`。現行: `cam/CameraNetwork.kt:150-183`、`cam/WifiQr.kt:17-66`（WIP 版は INTERNET 除去済み、注記参照） |
| 9 | P2 | 非 200 応答の本文に含まれる `<errorcode>` を読まない。純正は読み、`4001`（GPS 系で再試行判定に使用）と `1000`（`get_dcffilenum`）を区別する。現行 `statusError` は HTTP コードのみ。 | 失敗原因が失われ、現場での診断ができない | 純正: `oishare.a`（非 200 時の本文解析）、`track.b#f`。現行: `OpcTransport.kt:221-223` |
| 10 | P2 | BLE が未実装。純正は BLE で電源 ON（`0x0F01` / `0x1D01`）、パスコード（`0x0C02`）、BLE シャッター（`0x040F`）を行い、機能の有無は `caminfo` の `BleFunction` で示す。BLE が接続の前提になる機種の有無は未確認。 | BLE 前提の機種で Wi-Fi が立ち上がらない恐れ（要実機確認） | 純正: `N2.a`、`N2.c`、`M2.b`、`trans.BlePowOnActivity`、`e.java`。現行: なし |

その他の重要点（トップ 10 外）: 画像一覧で DCF 名フィルタ（`^\d{3}\w{5}$`、`100__TSB` 除外）がない（P2）。`X-Exceed-4GB` の動画を純正は転送対象から除外するが、現行は扱わない（P2）。HTTP を直列化していない（P1）。`Range` による再開・EXIF 先頭取得は純正に例がなく、実機での検証が必要（P2）。

---

## 2. 純正の接続シーケンス（機種・モード別）

### 2.1 主要クラス（早見）

| クラス（jadx 名） | 役割 | 根拠 |
|---|---|---|
| `J2.c` | 接続ヘルパ。常に `J2.b` を生成する | `J2/c.java` |
| `J2.b` | 接続フロー本体（`d1` で開始、`g1`/`f1`/`e0`/`a0`/`i1`/`z0` と続く） | `J2/b.java` |
| `J2.a` | 基底。各 CGI 呼び出し（`O`, `w0`, `y0`, `s0`, `u0`, `n0`, `b0`, `A0`）とコールバック（`r`, `s`, `d`, `t`, `n`, `u`） | `J2/a.java` |
| `J2.e` | Wi-Fi 参加（WifiNetworkSpecifier）。`OIShareApplication#Q` が生成する唯一の実装 | `J2/e.java`、`OIShareApplication.java:819-826` |
| `J2.d` | Wi-Fi 状態とモードの述語（`B()`=onetime、`C()`=playmodeonly_private、`D()`=private または playmodeonly_private） | `J2/d.java:322-346` |
| `com.omdigitalsolutions.oishare.a` | HTTP クライアント（`HttpURLConnection` を使用） | `oishare/a.java` |
| `OIShareApplication` | `E0()`=プロセスを Wi-Fi に束縛、`q0()`=解除 | `OIShareApplication.java:665-687`、`1127-1131` |
| `p011c2.l` | `<caminfo>` のパーサ（機能フラグ保持） | `p011c2/l.java` |
| `p011c2.k` | `<commandlist>` のパーサ（`<version>`、`<support>`、cgi ごとの引数） | `p011c2/k.java` |
| `p011c2.F` | `get_commandlist` の判定（`X`）と版数の正規化（`p`） | `p011c2/F.java:478-530`、`1502-` |
| `I2.i` | keep-alive（`set_timeout`）と Wi-Fi 起こし（`get_connectmode` 300 ms） | `I2/i.java` |

### 2.2 Wi-Fi 参加（minSdk 30 のため、実質常にこの経路）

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
| 1 | `get_caminfo.cgi` | GET | 3 s | 最大 3 回（2 秒待機） | 常に | 本文に `<caminfo>` と `</caminfo>` がある | 2 |
| 2 | `get_connectmode.cgi` | GET | 3 s | なし | 常に | `<connectmode>` を保存（空でも次へ進む） | 3 |
| 3 | `get_commandlist.cgi` | GET | 10 s | なし | 常に | `<version>` を抽出、commandlist を保存 | 4 |
| 4 | `switch_cammode.cgi?mode=maintenance` | GET | 10 s | — | commandlist に `fwup_updatemode` と `fwup_update` があり、connectmode が `playmodeonly_private` でない | 5 へ（ファームウェア確認は移植しない） | 5 |
| 5 | `switch_cammode.cgi?mode=cameralog` | GET | 10 s | — | カメラごとに最後の取得から 24 時間を超えた場合 | 6 へ（カメラログは移植しない） | 6 |
| 6 | `switch_cammode.cgi?mode=play` | GET | 10 s | — | connectmode が `onetime` でない | 7 | 7 |
| 7 | `set_utctimediff.cgi?utctime=…&diff=…` | GET | 3 s | なし | connectmode が `onetime` でない | 失敗しても接続は成立 | 8 |
| 8 | 接続完了 | — | — | — | — | Wi-Fi 切断の監視を登録（TRANSPORT_WIFI の NetworkCallback） | — |

補足:
- `get_caminfo` は接続確認を兼ねる。`J2.a#r.c` は `<caminfo>` が無ければ成功扱いにしない。
- 手順 4 と 5 は OMLight では移植しない方針（ファームウェア更新・カメラログ）。ただし手順 4 の判定条件（`playmodeonly_private` を除外する）は、他の判定にも関わるため記録しておく。
- 手順 3 の結果が空でも接続は続く。接続の成否は主に手順 1 で決まる。
- 対応可否（リモコンなど機能画面の入口）は、接続後に `RemoconActivity#checkSupportVersion` で判定される。接続そのものは成立させる [確認]。

### 2.4 接続モード別の分岐

[確認] 文字列 `private`、`onetime`、`playmodeonly_private` のみが dex に存在する。`OPC` と `shared` は存在しない（dex 文字列 0 件）。

| connectmode | 判定述語 | 手順 4（fwup 確認） | 手順 6（play 切替） | 手順 7（時刻同期） | keep-alive（`set_timeout`） | 電源 OFF | 根拠 |
|---|---|---|---|---|---|---|---|
| `private` | `D()` | 条件次第 | 送る | 送る | 送らない（条件外） | `exec_pwoff.cgi` | `J2.d#D`、`J2.a#f0`、`J2.a#A0` |
| `playmodeonly_private` | `C()` かつ `D()` | 省略 | 送る | 送る | 送る（commandlist に `set_timeout` があるとき、約 300 秒ごと） | `commandlist` に `exec_pwoff` の `withble` があれば `exec_pwoff.cgi?mode=withble` | `J2.d#C`、`I2.i#h`、`OIShareApplication#W0` |
| `onetime` | `B()` | 条件次第 | **送らない** | **送らない** | 送らない | `exec_pwoff.cgi` | `J2.d#B`、`J2.a#u0`、`J2.a#A0` |
| その他・未知 | — | 条件次第 | 送る | 送る | 送らない | `exec_pwoff.cgi` | 推定（述語に一致しない場合は private と同等に扱われる） |

補足:
- `playmodeonly_private` は、ファームウェア確認（手順 4）を省略する点でのみ `private` と異なる [確認: `J2.a#f0`]。
- `onetime` のときは、リモコン画面で `get_rsvimglist.cgi`（共有予約画像の一覧）を使う [確認: `HomeActivity` の `get_rsvimglist` 呼び出し]。

### 2.5 切断・監視・keep-alive

- 切断監視: `J2.b#j1` が TRANSPORT_WIFI の NetworkCallback を登録し、喪失時に `J2.b#k1` が解除する [確認]。
- Wi-Fi 喪失時は `OIShareApplication#C0(null)`、`#z0(false)` などで状態を初期化する [確認]。
- keep-alive（`I2.i`）:
  - 判定 `h()`: 接続中かつ connectmode が `playmodeonly_private`、かつ commandlist に `set_timeout` がある。
  - 周期: 600 秒の半分（300 秒）ごとに `set_timeout.cgi?timeoutsec=1800`（3 秒タイムアウト）。HTTP が混み合っている場合は 150 秒後に先送り [確認]。
- Wi-Fi 起こし（`I2.i#l`）: `lVarA.s()`（`WifiWakeupAtUdpStop == "need"`）が真のとき `get_connectmode.cgi` を 300 ミリ秒のタイムアウトで送る。送るタイミングは、動画ストリームの状態が 3 に入ってから 1 秒後 [確認: `trans.b` の状態 3 の分岐]。ライブビューの停止で同じ処理が走るかは確認できていない [未確認]。

---

## 3. 機種判定と機種別差分テーブル

### 3.1 純正の判定入力

| 入力 | 取得元 | 用途 |
|---|---|---|
| 接続モード | `get_connectmode.cgi` の `<connectmode>` | 手順 4、6、7、keep-alive、電源 OFF の分岐 |
| 版数（`<version>`） | `get_commandlist.cgi` | リモコン画面の振り分け、版数ゲート |
| 命令の存在（部分一致） | `get_commandlist.cgi` | 対応判定（5 語）、機能フラグ |
| 機能フラグ | `get_caminfo.cgi`（`<caminfo>` の子要素） | RAW 表示、Wi-Fi 起こし、POST 上限、BLE 機能 など |
| 機種名 `<model>` | `get_caminfo.cgi` | 表示と `wifiNetName` のみ（通信分岐には使わない） |
| `<type>` = `compact` | `get_caminfo.cgi` | リモコン画面に compact フラグを渡す |
| SSID タグ `-P-` / `-O-` | 接続中 SSID | UI の分類と「覚えるかどうか」の判定 |
| QR のセキュリティ種別 | QR（OIS3 の 3 番目） | WPA3 か WPA2 かの選択 |

ID 番号（機種 ID）による判定は存在しない。ファームウェア版数による分岐は `commandlist` の `<version>` のみ（ファームウェア版数の取得は `fwup_getversions` で、移植対象外）。

### 3.2 `<version>`（commandlist の版数）によるリモコン画面の振り分け

[確認] `RemoconActivity#checkSupportVersion`、`RemoconActivity#Y1`、`p011c2.F#p`

- 純正が既知とする版数: 5.50、5.30、5.20、5.00、4.50、4.40、4.20、4.10、4.00、3.20、3.10、3.00、2.60、2.50、2.40、2.30、2.20、2.10、2.00。それ以外（欠落を含む）は `9.99`（未知）として扱う。
- 画面の振り分け（撮影モード「リモコン」= control、「レリーズ」= release）:

| 版数 | control（リモコン） | release（レリーズ） | 補足 |
|---|---|---|---|
| 5.50 〜 2.60（modern 群） | `RemoconV26Activity` | `RemoconReleaseActivity`。BLE フラグ時は `RemoconReleaseBleActivity` | E-M5 II 相当の fixture は 4.00 |
| 2.50 | `RemoconV25Activity` | `RemoconReleaseActivity` | |
| 2.40 | `RemoconV24Activity` | `RemoconReleaseActivity` | |
| 2.30 | `RemoconV23Activity` | `RemoconReleaseActivity` | |
| 2.20 | `RemoconV22Activity` | `RemoconReleaseActivity` | `OIShareApplication#l0()`（2.20 のとき DIR と utctime を URL エンコード）|
| 2.10 | `RemoconV21Activity` | `RemoconV21Activity`（release の区分なし） | |
| その他（2.00 を含む） | `RemoconV20Activity` | `RemoconV20Activity` | |

- 版数の上限: `BaseFragmentActivity#z0()` は「アプリの版数（major.minor）+ 4.0 ≥ カメラの版数」を要求する。アプリ 1.5 のため、カメラ版数は 5.50 以下が必要（超えると「アプリを更新」ダイアログ）。
- `<version>` が無い commandlist では、版数は更新されない（`p011c2.F#X` が早期に return する）。その結果、リモコン画面では HTTP エラーの表示になる [確認]。
- fixture: `omlight/app/src/test/resources/em5_commandlist.xml` の版数は 4.00（前後に改行と空白あり、純正は `trim()` で扱う）。`em10_commandlist.xml` の版数は 2.20。

### 3.3 commandlist の機能フラグ（`p011c2.F#X` の判定）

| 機能 | 純正の判定条件 | 用途 | OMLight（HEAD） |
|---|---|---|---|
| 対応判定（必須 5 語） | `get_connectmode`、`switch_cammode`、`exec_takemotion`、`exec_takemisc`、`get_camprop` の全部が含まれる | 欠けるとリモコン入口で「サポート外」 | 判定なし（`supports()` は未知なら真）|
| AF ロック | `assignaflock` と `releaseaflock` の両方がある | AF ロック操作の有無 | `assignAfLock` が部分的に判定 |
| スクリーンネイル | `get_screennail` がある | RAW のプレビュー取得 | `preview()` で判定 |
| SVGA | `lvqty` の候補に `0800x0600` がある | ライブビューの解像度選択 | 未使用 |
| フル動画 | `startmovietake` の下に `<cmd3 name="liveview">` がある | 動画撮影の機能差 | 未使用 |
| 動画スルー | `MovieThroughStart` と `MovieThroughStop` の両方がある | 動画スルー画 | `movieThrough()` |
| 動画設定 | `propname` の下に `CompSet1` がある | 動画設定の UI | 未使用 |
| keep-alive | `set_timeout` がある | 上記 keep-alive | 判定なし（全機種で 1 回送る） |
| 電源 OFF の BLE 指定 | `exec_pwoff` の引数に `withble` がある | `exec_pwoff.cgi?mode=withble` | 未使用 |
| 縮小画像のエラー付き版 | `get_resizeimg_witherr` がある | 縮小画像の取得 | `preview()` で判定 |

注: `oishare` の `ImageTransListActivity` は、`get_exif`、`get_movfileinfo`、`exec_movietrimresize`、`get_resizeimg_witherr`、`send_partialmysetdata` を commandlist の存在で判定する [確認]。

### 3.4 `<caminfo>`（`get_caminfo.cgi`）の機能フラグ（`p011c2.l`）

| タグ | 型・値 | 純正での使い方 | OMLight |
|---|---|---|---|
| `<model>` | 文字列 | 表示、`wifiNetName` に保存 | 取得（`camInfo().model`） |
| `<type>` | `compact` | `W()`（リモコン画面に compact を渡す） | 未取得 |
| `<extmediaslot>` | 文字列 | `g()`（スロット関連、用途は未確定） | 未取得 |
| `<DoubleslotSupport>` | `available` | `j()`（2 スロット対応） | 未取得 |
| `<GetRawImageSupport>` | `available` 等 | `j0()`。偽のとき RAW のプレビューを取得せず、プレースホルダを表示 | 未取得（常に試行） |
| `<GetImageScreennailSupport>` | 値 | 取得のみ（参照箇所は未確認） | 未取得 |
| `<MaxPostBodySize>` | 整数 | マイセット送信のチャンク上限（`min` で使用） | **未取得（64 KiB 固定）** |
| `<LiveCompLimitMinute>` | 整数 | ライブコンポジットの上限分（`e()`） | 未取得 |
| `<RecommendedIsoLowerLimit>` | 整数 | ISO 下限の推奨（`d()`） | 未取得 |
| `<WifiWakeupAtUdpStop>` | `need` | `s()`。映像ストリーム停止後の Wi-Fi 起こし | **未対応** |
| `<MovieThroughInfoDisplay>` | `available` | `o()` | 未取得 |
| `<movieisomanual>`、`<moviePASMSettingAvailable>`、`<mysetCasC1>`、`<wbChangeableOnScnLightTrail>`、`<MISOAExpComp>`、`<HighResolutionSoundPlay>` | `available` 等 | UI の分岐（詳細は未確認） | 未取得 |
| `<BleFunction>` / `<BleFunctionDetailList><Func>` | `BleLocation`、`BleShutter` | `G0()`（BLE 位置情報）、`H0()`（BLE シャッター）の表示判定 | 未対応（BLE 未実装） |
| `<SerialNumberList><Serial>` | 文字列 | 用途未確定 | 未取得 |

### 3.5 機種名（`<model>`）の扱い

[確認] 機種名の文字列比較は次の 3 箇所だけ。

- `RemoconActivity`: `wifiNetName` が `SH-2` のとき、ライブコンポジット撮影で露出の最小値を指定しない。
- `p099y2.b#b`: 文字列が `OM-3`、`OM-3ASTRO`、`PEN` のときだけ「プロファイルライブラリ」の項目を表示する。対象は `str.PairingCameraName`（UI のみ）。
- 上記以外に機種名で通信を変える箇所はない。

### 3.6 機種別挙動差の一覧（純正 → 現行）

| 差分 | 純正の挙動 | 現行 OMLight | 影響（推定を含む） |
|---|---|---|---|
| One-Time の扱い | play 切替と時刻同期を送らない | 送る | One-Time 機で接続失敗の恐れ |
| 版数による画面 | 版数で 5 種類に振り分け | 版数を使わない | 旧版数機で操作項目が合わない |
| RAW プレビュー | `GetRawImageSupport` で可否 | 常に `get_screennail` を試す | 非対応機で無駄な失敗 |
| Wi-Fi 起こし | `WifiWakeupAtUdpStop=need` で 1 秒後に 300 ms 間の probe | なし | 機種依存の応答不能 |
| keep-alive | `playmodeonly_private` かつ `set_timeout` 対応時のみ | 全機種で接続時 1 回 | 長時間の転送で切断の恐れ |
| POST チャンク上限 | `MaxPostBodySize` を使う | 64 KiB 固定 | 上限の小さい機種で復元が失敗 |
| 縮小画像サイズ | 1024 を使う（設定由来の値もあり） | 1920 | 機種の許容値によって失敗の恐れ |
| 4 GB 超の動画 | `X-Exceed-4GB` で転送対象から除外 | 扱わない | 大容量動画で失敗の恐れ |
| BLE 機能 | `BleFunction` で BLE 位置情報・BLE シャッターを表示 | 未実装 | BLE 機種で機能欠落 |
| 機種名による特例 | `SH-2`（露出の最小値） | なし | SH-2 のライブコンポジット |

---

## 4. CGI ごとの差分表

凡例: **OK** = 純正と同じ（主要パラメータが一致）。**修正** = 方法・条件・引数のいずれかが違う。**削除** = 純正に無い名前。**要確認** = 実機で判断が必要。**不移植** = 方針により移植しない。

### 4.1 接続・状態

| CGI | 純正の使い方（方法・主パラメータ・タイムアウト・条件） | 現行 OMLight（HEAD） | 判定と推奨 |
|---|---|---|---|
| `get_caminfo.cgi` | GET、3 秒（接続時）、10 秒（再取得）。`<caminfo>` の存在で成功判定。最初に呼ぶ | `OpcClient.connect()` の 3 番目（`OpcParse.camInfo`、model と maker のみ） | 修正: 最初に呼ぶ。`<caminfo>` を必須化。フラグを全部保持 |
| `get_connectmode.cgi` | GET、3 秒。`<connectmode>`。値は private / onetime / playmodeonly_private。Wi-Fi 起こしで 300 ms | `connect()` の 1 番目。空でなければ受理 | 修正: 分岐を値で行う。Wi-Fi 起こしを追加。UA 切替を撤去 |
| `get_commandlist.cgi` | GET、10 秒。`<version>`、`<support>`、cgi と引数。必須 5 語で対応判定 | `connect()` の 2 番目（`capabilityDoc`） | 修正: 必須 5 語と版数の判定を追加 |
| `switch_cammode.cgi?mode=play` | GET、10 秒。接続時。onetime は送らない | `connect()` の末尾で `setMode(PLAY)`（onetime でも送る） | 修正: onetime で省略 |
| `set_utctimediff.cgi` | GET、3 秒。`utctime`（UTC、`yyyyMMdd'T'HHmmss`）と `diff`（`+HHMM`）。onetime は送らない | `CamSession` で `syncClock()`（失敗は無視） | 修正: onetime で省略。形式は一致 |
| `set_timeout.cgi?timeoutsec=1800` | GET、3 秒。playmodeonly_private かつ `set_timeout` 対応のときのみ。約 300 秒ごと | `CamSession` で接続後に 1 回（全機種） | 修正: 条件と周期 |
| `get_cameraloginfo.cgi`、`get_partialcameralogdata.cgi`、`clear_cameralogdata.cgi` | 接続時の日次処理（`switch_cammode?mode=cameralog` の後） | `cameraLogInfo()`、`cameraLogChunk()` は定義のみ（UI から未使用） | 不移植（`clear` は方針どおり）。`get_*` は要判断 |
| `switch_cammode.cgi?mode=maintenance` | ファームウェア確認の前だけ | 使用しない | 不移植 |
| `fwup_*`（7 種）、`update_agpsassistdata.cgi`、`send_agpsassistdata.cgi` | 更新系 | 使用しない | 不移植（方針どおり） |
| `get_state.cgi` | 純正に無い（dex の一致は `android:target_state` の一部） | `camState()` を定義（UI から未使用） | 削除 |
| `switch_commpath.cgi` | 純正に無い | 使用しない | — |
| `exec_pwoff.cgi` | GET、5 秒。onetime 以外。`playmodeonly_private` かつ `withble` 引数があるとき `?mode=withble` | `powerOff()` は `exec_pwoff.cgi` のみ | 修正: `withble` の条件 |
| `exec_reboot.cgi` | GET。ファームウェア・プロファイル・マイセットの操作で使う | `reboot()`（UI から未使用の可能性） | OK（要確認） |

### 4.2 モード・撮影・ライブビュー

| CGI | 純正の使い方 | 現行 OMLight（HEAD） | 判定と推奨 |
|---|---|---|---|
| `switch_cammode.cgi?mode=rec&lvqty=<WxH>` | GET、10 秒（V21）。ライブビュー前 | `setMode(REC)` で `lvqty` を付ける（既定 `0640x0480`） | OK |
| `switch_cammode.cgi?mode=shutter` | GET、シャッター操作の前。成功後に TCP 65000 の受信を開始（90 秒タイムアウト） | `useShutter()` で shutter モード | OK（イベント開始のトリガを追加） |
| `switch_cammode.cgi?mode=play` | GET、10 秒。再生・撮影後に戻す | `setMode(PLAY)` | OK |
| `switch_cameramode.cgi` | 純正に無い（AIR 方言） | `setMode` の分岐で使用 | 削除 |
| `switch_cammode.cgi?mode=playmaintenance`（`playmaintenance`） | 純正に無い | `inAdmin()`（`switch_cameramode` 経路のみ） | 削除 |
| `exec_shutter.cgi?com=1st2ndpush` / `2nd1strelease`（既定） | GET。押下で `1st2ndpush`、離すと `2nd1strelease`（非ラッチ時） | `shutterTake()` は `1stpush` → `2ndpush` → `2ndrelease` → `1strelease`（2 段式） | 修正: 純正の既定を試す。2 段式は代替 |
| `exec_shutter.cgi?com=1stpush` / `2ndpush` / `2ndrelease` / `1strelease` | ラッチ時の 2 段操作。順序規則あり（後述） | 上記の 2 段式で使用 | OK |
| `exec_takemotion.cgi?com=starttake[&point=XXXXxYYYY]` | GET。単写（AF 点付きは 4 桁ゼロ埋め `%04dx%04d`） | `takeOnce()`（`takeCom()` の方言で選ぶ） | OK（`newstarttake` の分岐は削除） |
| `exec_takemotion.cgi?com=takeready[&point=…]` | GET。測光・AF の準備 | `takeReady()` | OK |
| `exec_takemotion.cgi?com=stoptake` | 純正で 3 箇所で使用（連写停止と推定） | 使用しない | 要確認（用途の確認） |
| `exec_takemotion.cgi?com=startmovietake` / `stopmovietake` | GET。動画の開始と停止 | `movieCom(true/false)` | OK |
| `exec_takemotion.cgi?com=newstartmovietake` / `newstopmovietake` | 純正に無い | AIR 経路で使用 | 削除 |
| `exec_takemotion.cgi?com=assignafframe&point=` / `releaseafframe` | GET。AF 枠の固定と解除 | `assignAf()` / `releaseAf()` | OK |
| `exec_takemotion.cgi?com=assignaflock&point=` / `releaseaflock` | GET。AF・AE ロック（両方が commandlist にある場合のみ） | `assignAfLock()` / `releaseAfLock()` | OK |
| `exec_takemisc.cgi?com=startliveview&port=<UDP>` | GET、10 秒（V21）・5 秒（V20）。UDP は事前に bind したエフェメラルポート | `startLiveview(port)` | OK |
| `exec_takemisc.cgi?com=stopliveview` | GET、5 秒 | `stopLiveview()` | OK |
| `exec_takemisc.cgi?com=getrecview` / `getlastjpg` | GET、5 秒（getrecview）・15 秒（getlastjpg） | `recview()`（両方を順に試す） | OK |
| `exec_takemisc.cgi?com=ctrlzoom&move=telemove｜widemove｜teleterm｜wideterm｜off` | GET、ズーム操作 | `zoomStart()`、`zoomEnd()`、`zoomStop()` の旧方言で使用 | OK |
| `exec_takemisc.cgi?com=newctrlzoom&ctrl=start｜stop&dir=…&method=contnormal` | 純正に無い | 新方言で使用 | 削除 |
| `exec_takemisc.cgi?com=digitalzoomshift`（引数なしの経路あり） | GET、5 秒 | `digitalZoomShift()` は `dir=tele｜wide` を付ける | 要確認（純正の経路は引数なし） |
| `exec_takemisc.cgi?com=supermacroaflock&func=lock｜release` | GET | `supermacroAfLock()` | OK |
| `exec_takemisc.cgi?com=supermacromfinaflock&move=telemove｜widemove` | GET | `supermacroMf()` | OK |
| `exec_takemisc.cgi?com=OneTouchLight&switch=on｜off` | GET、5 秒 | `oneTouchLight()` | OK |
| `exec_takemisc.cgi?com=MovieThroughStart` / `MovieThroughStop` | GET | `movieThrough()` | OK |
| `exec_takemisc.cgi?com=GetMovieSetting` | GET | `movieSetting()` | OK |
| `exec_takemisc.cgi?com=GetShortMoviesAlbumInfo` | GET | `shortMoviesAlbum()` | OK |
| `set_takemode.cgi?com=normal｜selftimer` | GET、5 秒 | `selfTimer()` | OK |
| `get_camprop.cgi?com=desc&propname=desclist` | GET。プロパティ一覧 | `camPropList()` | OK |
| `get_camprop.cgi?com=get&propname=X` | GET。個別の値 | 未使用 | 要確認（必要なら追加） |
| `get_camprop.cgi?com=check&propname=X` | GET、5 秒。個別プロパティの対応確認 | 未使用 | 要確認（必要なら追加） |
| `set_camprop.cgi?com=set&propname=X` | POST、本文は `text/plain;charset=utf-8` の XML（`<?xml version="1.0"?>\r\n<set>\r\n<value>…</value>\r\n</set>\r\n`） | `setCamProp()` で同形式 | OK |

純正のシャッター順序規則（`RemoconReleaseActivity#y2` で検査）: 前提は `switch_cammode?mode=shutter`。`1stpush` → `1strelease` または `2ndpush`。`2ndpush` → `2ndrelease` または `2nd1strelease`。`1st2ndpush` → `2ndrelease` または `2nd1strelease`。`2nd1strelease` → `1stpush` または `1st2ndpush`。`2ndrelease` → `1strelease` または `2ndpush`。`1strelease` → `1stpush` または `1st2ndpush`。

### 4.3 画像一覧・サムネイル・プレビュー・原本・動画

| CGI | 純正の使い方 | 現行 OMLight（HEAD） | 判定と推奨 |
|---|---|---|---|
| `get_imglist.cgi?DIR=<dir>` | GET（既定は `DIR=/DCIM` から再帰）。DIR は URL エンコードしない（version 2.20 のみエンコード）。先頭行はヘッダとして読み飛ばす | `imgList(dir)`（`VER_` 行を除外、属性の hidden・system・volume を除外） | 修正: ディレクトリ名フィルタ（後述）、2.20 のエンコード |
| `get_rsvimglist.cgi` | GET。共有予約画像（onetime） | `reserveList()` | OK |
| `get_thumbnail.cgi?DIR=<path>` | GET。ヘッダ `X-Rotation-Info`、`X-Movie-Sec`、`X-Movie-Size`、`X-Movie-Stream`、`X-GPS-Tag`、`X-Exceed-4GB` を読む | `thumbnail()`（`X-Rotation-Info`、`X-Movie-Size`、`X-Movie-Sec`） | 修正: `X-Movie-Stream`、`X-GPS-Tag`、`X-Exceed-4GB` を読む |
| `get_screennail.cgi?DIR=<path>` | GET。RAW のプレビュー（`GetRawImageSupport` が真のとき） | `preview()` が最初に試す（RAW 判定なし） | 修正: RAW は対応フラグで分岐 |
| `get_resizeimg.cgi?DIR=<path>&size=1024` | GET。`get_resizeimg_witherr` が commandlist にあればそちら | `preview()` で `size=1920` | 修正: 1024 を既定に、または許容値から選ぶ |
| `get_resizeimg_witherr.cgi` | 上記のエラー付き版 | `preview()` で試す | OK |
| `/<path>`（原本の直接取得） | GET。先頭の `/` を除く。`Range` は使わない | `original()`、`originalFrom()`（`Range: bytes=N-`） | 要確認: `Range` は純正に例がない。`200` 応答への対応は既にある |
| `get_exif.cgi?DIR=<path>` | GET。commandlist に `get_exif` があるときのみ | `photoInfo()` は常に試す | OK（判定を追加するとよい） |
| `get_imageinfo.cgi` | 純正に無い | `photoInfo()` のフォールバック | 削除 |
| `get_movfileinfo.cgi?DIR=<path>` | GET。commandlist に `get_movfileinfo` があるとき | `movieInfo()`（UI から使用） | OK |
| `get_movplaytime.cgi?DIR=<path>` | 純正に無い | `movieSeconds()`（UI から使用） | 削除。秒数は `X-Movie-Sec` を使う |
| `exec_erase.cgi?DIR=<path>` | GET、5 秒。削除の直前にカメラのモード切替は見当たらない（端末側の一時ファイル削除のみ） | `delete()` は `inAdmin()` を通す。PRIVATE 経路では切替なし、AIR 経路では `playmaintenance` に切替 | 修正: `inAdmin()` 経由をやめる。確認 UI は維持 |
| `exec_protect.cgi` | 純正に無い | `protect()`（UI の保護ボタンから使用） | 削除（ボタンも隠す） |
| `exec_movietrimresize.cgi?DIR=&starttimestamp=&stoptimestamp=&resizeparam=` | GET。commandlist に存在するとき | `movieTrimStart()` | OK（UI 未使用） |
| `get_trimresizeprocstatus.cgi` | 進捗の取得 | `trimStatus()` | OK（UI 未使用） |
| `cancel_trimresize.cgi?DIR=` | 取り消し（パラメータは推定） | `trimCancel()` | OK（要確認） |
| `start_moviestream.cgi?DIR=&startsec=&audiocodec=pcm&audiosample=24&audiochannel=1&videocodec=jpeg&videoquality=vga&videorate=10` | GET、5 秒 | `movieStreamStart(path, false)` は `DIR` のみ | 修正: 純正のパラメータを付ける（UI 未使用） |
| `start_moviestreamts.cgi?DIR=&starttimestamp=…` | GET。タイムスタンプ版 | `movieStreamStart(path, true)` は `DIR` のみ | 修正（UI 未使用） |
| `ready_moviestream.cgi?audiomethod=tcp&videomethod=udp&audioport=65001&videoport=<UDP>` | 音声あり。映像 UDP はエフェメラル | `movieStreamReady()`（音声なし版のみ） | 要確認（UI 未使用） |
| `stop_moviestream.cgi` / `exit_moviestream.cgi` | 停止（commandlist による） | `movieStreamStop()` | OK |
| `get_moviestreaminfo.cgi` | 状態の取得 | `movieStreamInfo()`（UI 未使用） | OK |
| `get_dcffilenum.cgi`、`get_unusedcapacity.cgi` | GET、30 秒（既定） | `dcfFileNum()`、`freeBytes()` | OK |
| `get_playtargetslot.cgi` / `set_playtargetslot.cgi?targetslot=1｜2` | GET。デュアルスロット | `playSlot()` / `setPlaySlot()` | OK |

画像一覧の DCF 名フィルタ（純正 `ImageTransListActivity` の `get_imglist` 応答処理）:
- 1 行目はヘッダとして読み飛ばす。
- 行は `dir,file,size,attr,date,time`。
- ディレクトリ判定は attr の 0x10 ビット。
- ディレクトリ名（`dir` の末尾要素）は正規表現 `^\d{3}\w{5}$` に一致し、先頭 3 桁が 100 以上であること。`100__TSB` は除外する。

### 4.4 マイセット・GPS・ログ・その他

| CGI | 純正の使い方 | 現行 OMLight（HEAD） | 判定と推奨 |
|---|---|---|---|
| `request_getmysetdata.cgi?mode=<m>&kind=current` | GET | `mysetBeginGet(mode)` | OK |
| `get_mysetdatasize.cgi?kind=current` | GET | `mysetSize()` | OK |
| `get_partialmysetdata.cgi?kind=current&offset=&size=` | GET | `mysetChunk(off, 65536)`（UI から使用） | OK（上限は `MaxPostBodySize` に合わせる） |
| `get_mysetname.cgi?mode=` | GET | `mysetName(mode)` | OK |
| `set_mysetdatasize.cgi?size=` | GET | `mysetBeginRestore(size)` | OK |
| `send_partialmysetdata.cgi?offset=&size=` | **POST、本文は生バイト、`application/octet-stream`、timeout 1 秒。長さは `min(MaxPostBodySize, 残り)`** | `mysetSendChunk()` は文字列化して `text/plain;charset=utf-8` で送る（**バグ**） | **修正（P0）** |
| `request_restoremysetdata.cgi?action=restore` | GET | `mysetCommitRestore()` | OK |
| `get_mysetbackupstate.cgi`、`get_mysetrestorestate.cgi`、`get_mysetdatamodekind.cgi` | GET | `mysetBackupState()` 等（UI 未使用） | OK |
| `req_storegpsinfo.cgi?mode=<new｜append>&date=<…>` | POST、本文はテキスト（`text/plain`） | `storeGpsLog(nmea)` は `mode=append` のみ（`date` なし、UI 未使用） | 修正: `date` を付ける（要確認） |
| `req_attachexifgps.cgi` | POST、本文はテキスト。GPS ログのリストから取り出した文字列をそのまま送る（`track.b` の `f11921k`） | `attachGps()` が `<gps><dir><lat><lon>` を組み立てる（UI 未使用） | 要確認: 純正の本文形式は未確定。現行の XML は推測 |
| `check_gpsrecording.cgi`、`get_gpsloglist.cgi`、`get_gpsdivunit.cgi`、`check_snsrecording.cgi`、`get_snsloglist.cgi`、`get_agpsinfo.cgi` | GET（GPS 関連、commandlist による） | 定義のみ（UI 未使用） | 不要（要判断） |
| `check_mountmedia.cgi` | GET | `mountMedia()`（UI 未使用） | OK |
| `set_timeout.cgi` | 上記 keep-alive | `extendTimeout()` | 修正（2.3、2.5 参照） |
| `set_utctimediff.cgi` | 上記 | `syncClock()` | 修正（onetime で省略） |
| `start_pushevent.cgi`、`stop_pushevent.cgi` | 純正に無い | `startEvents()`、`stopEvents()`、`idle()` から使用 | 削除（TCP 65000 方式に置換） |

### 4.5 純正に無い名前（OMLight だけが参照する名前）

[確認] dex 文字列 0 件。OMLight の参照箇所は HEAD の `omlight/app/src/main/java/com/omlight/cam/` と `ui/` にある。

| 名前 | 種別 | OMLight の参照 | 推奨 |
|---|---|---|---|
| `start_pushevent.cgi` / `stop_pushevent.cgi` | CGI | `OpcClient.kt:177-201`、`CamViewModel.kt:594` | 削除。TCP 65000 方式へ |
| `switch_cameramode.cgi` | CGI（AIR 方言） | `OpcClient.kt:100`、`114`、`961-970` | 削除 |
| `newstarttake`（`exec_takemotion`） | 方言 | `OpcClient.kt:503`、`538`、`OpcParse` 周辺 | 削除 |
| `newstartmovietake` / `newstopmovietake` | 方言 | `OpcClient.kt:512-515` | 削除 |
| `newctrlzoom`（`exec_takemisc`） | 方言 | `OpcClient.kt:754-761`、`795-801` | 削除 |
| `changelvqty` | `exec_takemisc` | `OpcClient.kt:689-695` | 削除（サイズ変更は rec の再切替） |
| `exec_protect.cgi` | CGI | `OpcClient.kt:989-998`、`CamViewModel.kt:1062-1068` | 削除（UI の保護ボタンを隠す） |
| `get_imageinfo.cgi` | CGI | `OpcClient.kt:345-351` | 削除 |
| `get_movplaytime.cgi` | CGI | `OpcClient.kt:1134-1142`、`CamViewModel.kt:963` | 削除（`X-Movie-Sec` を使う） |
| `get_state.cgi` | CGI | `OpcClient.kt:204-212`（UI 未使用） | 削除 |
| `playmaintenance` | モード | `OpcClient.kt:960-973` | 削除 |
| `OlympusCameraKit` | UA | `OpcTransport.kt:152`、`OpcModels.kt:21` | 削除 |
| `OPC` | connectmode の値（方言判定） | `OpcClient.kt:88`（`connectmode == "OPC"`） | 削除（純正の connectmode に無い） |

### 4.6 純正が使い、OMLight が使っていない CGI

| CGI | 純正の用途 | 移植の必要性 |
|---|---|---|
| `get_connectmode.cgi`（300 ms の Wi-Fi 起こし） | `WifiWakeupAtUdpStop=need` の機種で映像ストリーム停止後に送る | 高（2.5、5.2 参照） |
| `switch_cammode.cgi?mode=shutter` の成功後に TCP 65000 へ接続 | 機種に関係なくイベント受信 | 高（5.3 参照） |
| `exec_takemotion.cgi?com=stoptake` | 停止（連写の停止と推定） | 要確認 |
| `get_camprop.cgi?com=get` / `com=check` | プロパティの値と対応の確認 | 要確認 |
| `exec_pwoff.cgi?mode=withble` | playmodeonly_private + `withble` 引数のとき | 中 |
| `get_resizeimg.cgi&size=1024`（既定） | 縮小画像の既定サイズ | 高（4.3 参照） |
| `get_screennail.cgi` の RAW 判定 | `GetRawImageSupport` で分岐 | 中 |
| `exec_shuttermisc` / `get_activate` | 純正に無い（fixture にのみ存在する名前） | 不要 |
| BLE 関連の全て（5.7 参照） | BLE 電源 ON、パスコード、リモコン、シャッター | 要確認（機種の要件次第） |

---

## 5. イベント / ライブビュー / 転送 / BLE / Wi-Fi の詳細

### 5.1 HTTP 層

[確認] `oishare.a#c`（リクエスト処理）、`oishare.a#A`/`#y`/`#z`/`#s`/`#u`/`#v`/`#x`（送信の種類）、`oishare.a#q`/`#B`（直列キュー）

| 項目 | 純正 | 現行（HEAD） | 差分と推奨 |
|---|---|---|---|
| クライアント | `HttpURLConnection` | OkHttp 4.12.0 | 同等。既定ヘッダが異なる（`Accept-Encoding: gzip` など） |
| メソッド | 本文なし → GET。本文あり → POST | 同じ（`post()` を使う） | OK |
| User-Agent | `OI.Share v2` を、URL が `http://192.168.0.10/` で始まる場合のみ設定 | 既定 `OI.Share v2`。handshake の失敗で `OlympusCameraKit` に切替 | 修正: 切替を撤去し、`OI.Share v2` 固定 |
| Host | 明示しない（HttpURLConnection が付与） | 明示（`192.168.0.10`） | OK |
| Content-Type（テキスト送信） | 既定 `text/plain;charset=utf-8` | `text/plain;charset=utf-8` | OK |
| Content-Type（バイナリ送信） | `application/octet-stream` | `text/plain;charset=utf-8`（`mysetSendChunk`） | **修正（P0）** |
| 直列化 | 単一キュー（同時に 1 件） | 直列化なし（OkHttp の既定で同一ホストに最大 5 並列） | 修正: カメラ宛を 1 本に直列化（Mutex など） |
| 接続・読み取りタイムアウト | 指定がなければ 30 秒。ウォッチドッグは接続タイムアウト + 1 秒 | 接続 6 秒、読み取り 15 秒、書き込み 10 秒 | 同等。ただし主要コマンドの値を純正に合わせるとよい |
| リダイレクト | 追従する（FlashAir のリダイレクトは失敗扱い） | 既定 | OK |
| キャッシュ | 無効 | 無効（`client` にキャッシュ設定なし） | OK |
| 応答の成功判定 | HTTP 200 のみ | `isSuccessful`（2xx） | 要確認（202 などの扱い） |
| 非 200 応答の本文 | 読み、`<errorcode>` を取り出す | 読まない | 修正（P2） |
| 再試行 | `get_caminfo` の失敗（エラー応答を含む）で最大 3 回、2 秒待機。他の CGI は再試行しない | OkHttp の `retryOnConnectionFailure(true)`（接続失敗のみ）。CGI 単位の再試行はない | 修正: 手順 1 の再試行を純正に合わせる |

送信の種類（純正の `oishare.a` の API）:
- GET（本文なし）、POST（テキスト）、POST（バイナリ）、PUT（クラウド向け。カメラ宛てには使わない）。
- クラウド向けの `x-api-key` と `X-OISHARE-CLIENT` ヘッダは、カメラ宛ての通信には付かない [確認]。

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
- 2 組目が無い（または空）場合、`OIS2`/`OIS3` の n=3 は OIS1 相当として扱う [確認]。

#### 5.2.2 文字置換表（検証済み）

[確認] 純正の static 初期化子に 70 組の対応がある。実際に解析して次を確認した（付録 B）。
- 70 組、すべて自己逆写像（同じ表で復号できる）。
- A〜V は和 151 の鏡像（A↔V、B↔U …）。W〜Z は数字 9〜6 と対応（W↔9、X↔8、Y↔7、Z↔6）。
- a〜z は和 219 の鏡像（a↔z、b↔y …）。
- 数字と記号は次の対応: `0↔/`、`1↔-`、`2↔+`、`3↔*`、`4↔%`、`5↔$`。`,↔,`、空白↔空白。
- 表に無い文字は **黙って除去される**（`a(String)` の挙動）。よって、この 70 文字の集合の外にある文字（例: `.`、`_`、`!`、`#`、`@`、`&`）は QR から失われる。カメラ側もこの集合の範囲でパスフレーズを作る、と推定 [推定]。

#### 5.2.3 SSID の構造（純正 `f#b` の分解）

[確認] SSID を `-` で分割し、最後の要素を個体 ID、その直前を種別、それ以外を機種の接頭辞として扱う。
- 種別 `P` を含む SSID（`-P-`）は private、`O`（`-O-`）は one-time と判定（`J2.a#J0`、`WifiSelectActivity`）。
- 接頭辞の例（実値は未確認）: `OM-…`、`OLYMPUS-…`。

#### 5.2.4 WifiNetworkSpecifier とバインド

- 純正: 5.2 節（2.2）の手順。`removeCapability(INTERNET)`、30 秒の打ち切り、3 秒の初期遅延、`bindProcessToNetwork`（プロセス全体）。
- OMLight（HEAD）: `CameraNetwork.requestCameraAp()`（`cam/CameraNetwork.kt:150-183`）
  - `setWpa2Passphrase` のみ（WPA3 なし）。
  - `NetworkRequest` に `removeCapability` がない（HEAD）。
  - `requestNetwork(req, cb)` に打ち切りがなく、`done.await()` が無期限に待つ。
  - BSSID の指定なし。
  - ソケット単位の束縛（`bindSocket`）で、プロセス全体は束縛しない（設計方針）。
- WIP（作業ツリー `net/CameraNetwork.kt`）: `removeCapability(INTERNET)` は入っている（116 行）。打ち切りと BSSID は未対応（130 行で `requestNetwork(req, cb)`）。

#### 5.2.5 Wi-Fi 接続後の検証

- 純正は接続直後に `get_caminfo.cgi` で応答を確認し、`<caminfo>` の有無で成否を決める（3 秒、最大 3 回の再試行）。
- OMLight は `findCamera()` で 80 番ポートの TCP 接続を試す（最大 3 回、ネットワークごと）。HTTP の応答確認は `connect()` の 1 番目（`get_connectmode`）で行う。

### 5.3 イベント（TCP 65000）

[確認] `RemoconReleaseActivity#E2`（HTTP 送信）、`#m2`（受信の生成）、`p071r2.d`（TCP 受信）、`#C2`（フレーム解析）、`#B2`（種別の処理）。

| 項目 | 純正 | 現行（HEAD） |
|---|---|---|
| 開始の CGI | なし（`start_pushevent` は dex に無い） | `start_pushevent.cgi?port=N` |
| 開始の条件 | `switch_cammode.cgi?mode=shutter` の成功（HTTP 200）後 | 接続時（`CamViewModel.startEventStream`）。`supportsEvents()` が真のとき |
| 接続先 | `192.168.0.10:65000`（TCP）。接続は 2 回まで試行 | 空きポート番号を取得して `start_pushevent.cgi?port=` に渡し、そのポートへ接続 |
| 読み取り | `available()` によるポーリング。読んだバイト列を解析 | `readFully()` で 6 バイトのヘッダを読む |
| ヘッダ | 4 バイト: [0] = アプリ識別子（1 バイト）、[1] = イベント種別（1 バイト）、[2..3] = 長さ（符号付き 16 ビット、ビッグエンディアン）。[4..] = 長さ分のペイロード | 6 バイト: u16 appId、u16 eventId、u16 len（BE）|
| 複数フレーム | 1 回の読み取りに複数フレームが入りうる。`length += 4 + payloadLen` で進める | 1 フレームずつ |
| 種別 | 1 = XML（`camerastate`、`takewaitstate`）、3 = 切断系のダイアログ（`Y2`） | `Event.BATTERY = 5`、`AF_RESULT = 101` などの定数（仕様書由来と記載。純正の値とは未照合） |
| 停止 | 内部の終了トークン文字列（`PUSHNOTICE_FNISH`）で読み取りを止める（カメラの値ではない） | `stop_pushevent.cgi` と socket の close |
| BLE 版 | BLE の通知 `05A02050…` がこの役割。ただし `RemoconReleaseBleActivity#B2`、`#C2` はログを出すだけ | — |

`takewaitstate` の既知の値（純正の `B2` の分岐）: `normal`、`exposuring`、`processed`、`exposured`、`focused`、`notfocusing`、`processing`、`normalstate`、`movieonly`。`camerastate` は `takewait` と `nottakewait`。

機種差: 65000 を開くかどうかは、機種ごとの応答を APK から判定できない [未確認]。

### 5.4 ライブビュー（UDP / RTP 風）

[確認] `RemoconV21Activity#af`（開始）、`RemoconV20Activity#…`（停止・受信）、`jp.olympusimaging.olypare.rtp.UdpAsyncTask`、`P2.a`（受信とフレーム組立）、`OlyLiveviewCtrl`

- 開始: UDP ソケットをエフェメラルポートで作る（`startLiveview(0)`）→ 実際のポート番号を取得 → `exec_takemisc.cgi?com=startliveview&port=<N>`（10 秒 / 5 秒）。
- 事前の撮影モード: `switch_cammode.cgi?mode=rec&lvqty=<WxH>`（V20 は 3203 行、V21 は 19226 行）。
- 停止: `exec_takemisc.cgi?com=stopliveview`（5 秒）。
- 解像度: `lvqty` は commandlist の `switch_cammode` の `rec` 配下にある `cmd2 lvqty` の候補から選ぶ。候補は fixture では `0320x0240` と `0640x0480`（E-M10 相当）、`0320x0240`、`0640x0480`、`0800x0600`（SVGA、純正はこの有無を判定）。`changelvqty` は純正に無い [確認]。サイズ変更の方法は再 rec 切替と推定 [推定]。

パケット形式（純正 `P2.a#b`、`#d`、`#g` の読み取り）:
- 先頭 12 バイト: byte0 の上位 2 ビットが V = 2。byte0 の bit4 が X（拡張あり。フレーム先頭に付く）。byte1 の bit7 が M（フレームの終端）。
- offset 2: 連番（u16 BE）。offset 4: タイムスタンプ（u32 BE）。
- 拡張（X が 1 のとき）: offset 12 がプロファイル、offset 14 が語数（u16 BE）。拡張の大きさは `語数 × 4` バイト。
- JPEG の開始位置は `16 + 4 × 語数`。JPEG は `FFD8` で始まり `FFD9` で終わる。
- 拡張の中身は TLV（型 u16、語数 u16、値）の列。純正は型 1、3、4、5、8、9、10、12、16、17、18、106、200 を読む（AF 枠や露出などの付随情報と推定）。

OMLight の現状（HEAD `cam/LiveviewReceiver.kt`）:
- V = 2 の確認、X ビットと語数による JPEG 開始位置（65〜71 行）、連番の欠落でフレームを捨てる処理、M ビットでの組み立てと FFD9 の確認が純正と整合する。
- TLV は読まない（AF 枠などの機能は未対応）。
- `startliveview` の port は受信側の bind ポートを使う（純正と同じ）。
- ライブビュー停止後の Wi-Fi 起こしは、純正では確認できていない（2.5 節の注記参照）。

### 5.5 映像ストリーム（動画の再生）

[確認] `trans.b`（準備・開始・停止）、`O2.d`（受信）

- 準備（映像 UDP、音声 TCP）: `ready_moviestream.cgi?audiomethod=tcp&videomethod=udp&audioport=65001&videoport=<UDP>`。音声なしのとき: `ready_moviestream.cgi?videomethod=udp&videoport=<UDP>`。音声 TCP は固定 65001。映像 UDP はエフェメラル（`O2.d#E(0)`）。
- 開始: `start_moviestream.cgi?DIR=<path>&startsec=<秒>&audiocodec=pcm&audiosample=24&audiochannel=1&videocodec=jpeg&videoquality=vga&videorate=10`（音声なしのとき `audio*` を省く）。
  - タイムスタンプ版: `start_moviestreamts.cgi?DIR=<path>&starttimestamp=<…>&…`。
- 停止: `stop_moviestream.cgi`（commandlist による）、`exit_moviestream.cgi`。
- 現行: `movieStreamReady`、`movieStreamStart` が `DIR` のみ（`startsec`、`starttimestamp`、コーデック指定がない）。UI からは未使用。

### 5.6 画像一覧・サムネイル・プレビュー・RAW・動画・大容量

[確認] `trans.ImageTransListActivity` の各メソッド（`S7`、`R7`、`U7`、`V7`、`C0640k`、`C0642l`、`J`、`#N`、`#a1` など）

#### 一覧

- `get_imglist.cgi?DIR=/DCIM`（再帰的に子ディレクトリを要求）。DIR は通常そのまま付ける。version 2.20 のときだけ URL エンコードする（`OIShareApplication#l0()`）。
- 応答: 改行（CR を除去）で分割。先頭行はヘッダとして読み飛ばす。行は `dir,file,size,attr,date,time`。
- ディレクトリ判定: attr の 0x10。
- DCF フィルタ: ディレクトリ名 `^\d{3}\w{5}$`、番号 100 以上、`100__TSB` を除外。
- ソート: 逆順 → 独自の比較子。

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

- OMLight は `X-Rotation-Info`、`X-Movie-Sec`、`X-Movie-Size` のみ読む（`cam/OpcModels.kt` の `Thumb`）。

#### プレビュー

- 非 RAW（JPEG、動画）: `get_resizeimg.cgi?DIR=<path>&size=1024`。`get_resizeimg_witherr.cgi` が commandlist にあればそちらを使う。
- RAW: `GetRawImageSupport` が真のときだけ `get_screennail.cgi?DIR=<path>`。偽のときは取得せず、プレースホルダを表示する。
- size の既定は 1024（純正の `U7(path, "1024")` は 2 箇所）。設定由来の別の値も経路によっては使う（未確認）。
- fixture（E-M5 II 相当）の許容値は 1024、1600、1920、2048。

#### 原本（元ファイル）

- `GET http://192.168.0.10/<path>`（先頭の `/` を除く）。
- `Range` ヘッダは使わない（dex の `Range` 文字列 0 件）。全体を取得する。
- OMLight は `Range: bytes=N-` で再開し、EXIF の先頭取得に `Range: bytes=0-65535` を使う。純正の例はなく、機種での挙動は未確認 [未確認]。

#### 動画

- 情報: `get_movfileinfo.cgi?DIR=<path>`（commandlist に存在するとき）。長さは `X-Movie-Sec` を使い、`get_movplaytime` は使わない。
- トリム: `exec_movietrimresize.cgi?DIR=&starttimestamp=&stoptimestamp=&resizeparam=`。進捗は `get_trimresizeprocstatus.cgi`、取り消しは `cancel_trimresize.cgi`。
- 映像ストリーム: 5.5 節。

#### 大容量

- `X-Exceed-4GB: 1` の動画は純正の転送キューから除外する（`ImageTransListActivity` の `onComplete` 内）。
- 原本の取得は一括（`Range` なし）。

#### 削除

- `exec_erase.cgi?DIR=<path>`（5 秒）。削除の直前の処理は端末側の一時ファイル削除（`#J6`）だけで、カメラのモード切替は見当たらない [確認: `ImageTransListActivity#K6`、`#ea`、`#J6`]。

### 5.7 BLE

[確認] `N2.a`（GATT と広告の解析）、`N2.c`（スキャン）、`N2.d`（スキャンの抽象）、`M2.a`（広告の解釈結果）、`M2.b`（コマンド）、`e.java`（状態機械）、`trans.BlePowOnActivity`（電源 ON の画面）、`RemoconReleaseBleActivity`（BLE シャッター）、`device.BluetoothSettingActivity`（BLE 名とパスコードの保存）

#### UUID（GATT）

| 用途 | UUID | 備考 |
|---|---|---|
| サービス | `ADC505F9-4E58-4B71-B8CA-983BB8C73E4F` | スキャンフィルタに必須 |
| 特性 A（コマンド） | `82F949B4-F5DC-4CF3-AB3C-FD9FD4017B68` | 書き込み。通知の先頭が `0x05` のときだけ正常と扱う（`g0`）|
| 特性 B（応答） | `B7A8015C-CB94-4EFA-BDA2-B7921FA9951F` | 通知の先頭 `0x04` が応答。アプリは `0x02`（ACK）か `0x03`（NACK）を書き戻す（`q0`、`t0`）|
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
| 0x0C02 | 0x0C・0x02 | UTF-8 の文字列（パスコード） | パスコード認証（`j(String)`）| `e.java#d.run` |
| 0x0F01 | 0x0F・0x01 | `[2]` | 電源 ON（`y(timeout)`、ログは「電源ON開始」）| `e.java`（`RunnableC0150e`）|
| 0x1D01 | 0x1D・0x01 | `[mode]` | リモコンモード（`M(mode, timeout)`）。電源 ON 画面は `mode=2` | `trans.BlePowOnActivity#c.run` |
| 0x040F | 0x04・0x0F | `[n]`（シャッター） | BLE シャッター（`z`）| `RemoconReleaseBleActivity#K3` |
| 0x0410 | 0x04・0x10 | `[n]` | 用途未確定（`v`）| — |
| 0x6801〜0x6803 | 0x68・0x01〜0x03 | 任意 | 用途未確定（`D`、`C`、`B`）| — |
| 0x6901〜0x6903 | 0x69・0x01〜0x03 | 任意 | 用途未確定（`K`、`I`、`H`）| — |
| 0x6A01 | 0x6A・0x01 | `[0 または 1]` | 用途未確定（`E`）| — |
| 0x6B01 | 0x6B・0x01 | 任意 | 用途未確定（`G`）| — |

BLE シャッターの対応（`RemoconReleaseBleActivity#K3`）: HTTP の `exec_shutter` 値と BLE の payload の対応は次のとおり。`1stpush` = 1、`1strelease` = 2、`2ndpush` = 3、`2ndrelease` = 4、`1st2ndpush` = 5、`2nd1strelease` = 6（コマンド 0x040F の payload）。

#### BLE 電源 ON の流れ（`trans.BlePowOnActivity`、`e.java`）

1. QR の 2 組目（OIS2 / OIS3 で n = 3）、または BLE 設定画面の入力から、`str.bleName` と `str.blePass` を保存する。
2. 端末名（と任意のアドレス）と、サービス UUID でスキャンし、候補に接続する。
3. パスコードを送る（0x0C02）。結果 0 なら次へ。
4. 電源 ON またはリモコンモードを送る（0x1D01 の payload 2 を `M(2, 10 s)` で。電源 ON 画面の経路）。結果 0 なら成功として次へ（約 5.5 秒後に次の画面）。
5. 成功後は Wi-Fi 側の検出と接続へ進む（通常の経路）。
- 補足 [推定]: `e.java#H()` は、広告のフラグのビット 0x04 と 0x08 が要求値と一致するまで次へ進まない。

BLE 機能の有無: caminfo の `BleFunctionDetailList/Func` に `BleLocation`（`G0()`）と `BleShutter`（`H0()`）。どの機種がどちらを持つかは APK からは判定できない [未確認]。

現行: BLE の実装なし（HEAD にも WIP にも BLE の参照なし）。

### 5.8 応答 XML とエラー

[確認] `oishare.a` の非 200 応答処理、`J2.a` の各コールバック、`track.b#f`

- 成功: HTTP 200（純正）。
- 非 200: 本文を読み、`<errorcode>NNNN</errorcode>` を探す。
  - `4001` は `f8235c = 4001`。GPS 系の `track.b` で「再試行可」の判定に使う（`onComplete` の分岐）。
  - `1000` は `get_dcffilenum.cgi` の場合だけ `1000`。
  - 他の値の意味は未確定。
- 結果語: `<result>ok</result>` / `<result>ng</result>` が多数（リモコン画面の判定）。撮影結果は `<take>ok|ng</take>` と `<affocus>`（OMLight は対応済み）。
- 接続の判定語: `<caminfo>`（get_caminfo）、`<connectmode>`（get_connectmode）、`<version>`（get_commandlist）。
- 現行の `checkOk`（`cam/OpcClient.kt:1588-1607`）は `errorcode`、`take`、`result` を読む（2xx の本文のみ）。非 200 の本文は読まない（`OpcTransport.statusError`）。

---

## 6. 現行実装の具体的な修正提案

凡例: 行番号は HEAD（8754219）。WIP の対応先（`opc/`、`session/`、`net/`、`transfer/`、`media/`）は、読み取った時点の作業ツリーでの位置を示す。作業ツリーは変化中なので、着手前に再確認すること。

### 6.1 P0（確定バグ・データ破損）

1. **マイセット送信の本体を生バイトで送る**
   - 対象: `cam/OpcClient.kt:1326-1339`（`mysetSendChunk`）、`cam/OpcTransport.kt:129-141`（`post`）。
   - 現状: `chunk.toString(Charsets.ISO_8859_1)` の文字列を `text/plain;charset=utf-8` で送る。0x80 以上のバイトが 2 バイトに化ける。
   - 変更: `post` にバイト配列版を追加し、`toRequestBody("application/octet-stream".toMediaType())` を使う。
   - チャンク長: `min(機種の MaxPostBodySize、残り)`。`MaxPostBodySize` を `caminfo` から読む（6.3 参照）。既定の 64 KiB は上限が取れないときの上限にする。
   - 検証: 6.4 の JVM テスト（MockWebServer でバイト一致を確認）。

### 6.2 P1（機種・モードで失敗しうる）

2. **One-Time 接続の分岐を入れる**
   - 対象: `cam/OpcClient.kt:41-75`（`connect`）、`cam/CamSession.kt:64`（`syncClock`）。
   - 変更: 接続モード（`connectionType`）が `onetime` のとき、`setMode(PLAY)` と `syncClock()` を省く。`isOneTime()`（1028 行）は既にあるため、判定に使う。
   - 検証: One-Time 接続の実機ログ（6.5 参照）。

3. **イベント受信を純正の方式に置き換える**
   - 対象: `cam/EventReceiver.kt`（全体）、`cam/OpcClient.kt:177-201`（`startEvents`、`stopEvents`）、`ui/CamViewModel.kt:590-597`（`startEventStream`）、`cam/OpcClient.kt:192-201`（`idle` からの呼び出し）。
   - 変更:
     - 接続先は `192.168.0.10:65000` 固定。
     - 開始の条件は `switch_cammode?mode=shutter` の成功後（HTTP 200）。
     - ヘッダは 4 バイト（appId 1、event 1、len 2 BE）。
     - `start_pushevent` と `stop_pushevent` は呼ばない。
     - 読み取りは `readFully` で 4 バイトを読んでから長さ分を読む。
   - 検証: 6.4 のフレーム分割テスト、実機での 65000 の応答確認（6.5）。
   - WIP 注記: `opc/Models.kt` に `EVENT_PORT = 65000` が既にある。`opc/PushEvents.kt` は `start_pushevent` を使っているため、置き換えが必要。

4. **非純正の CGI・方言・モードを削除する**
   - 対象と行:
     - `start_pushevent` / `stop_pushevent`（177-201、1009-1011 付近）。
     - `switch_cameramode`（100、114、961-970）。
     - `newstarttake`（503、538）、`newstartmovietake` / `newstopmovietake`（512-515）、`newctrlzoom`（754-761、795-801）。
     - `changelvqty`（689-695）。
     - `playmaintenance` の管理モード（960-973）と、それを使う `delete`（977-985）、`protect`（989-998）。`delete` は管理モードなしで `exec_erase.cgi?DIR=` を送る。
     - `get_imageinfo`（345-351）、`get_movplaytime`（1134-1142）、`get_state`（204-212 の `camState`）。
     - `ui/CamViewModel.kt:1062-1068` の保護ボタン（`protect`）。
   - 方言の判定（`detectDialect` 82-92、`probeDialect` 94-102）は、純正が `starttake` のみを使うので、`PRIVATE` 相当に統一する。`AIR` の分岐を消す。
   - WIP 注記: `opc/CameraProfile.kt` に `newstarttake`、`switch_cameramode`、`exec_protect`、`playmaintenance` が残っている。

5. **対応判定を純正の 5 語に合わせる**
   - 対象: `cam/OpcClient.kt:41-75`、`cam/OpcModels.kt:89-95`（`supports()` が未知を真とする）。
   - 変更:
     - `get_connectmode`、`switch_cammode`、`exec_takemotion`、`exec_takemisc`、`get_camprop` の全存在を「対応」の条件にする。欠けたら「非対応（診断）」として UI に出す（接続は成立させてよい）。
     - `<version>` が無い場合も「版数不明」と診断に残す。
     - `supports()` の「未知は真」は、「未知＝試行してよいが機能は非対応扱い」に変える（UI の表示と連動させる）。
   - 検証: fixture（E-M5 II 相当、E-M10 相当）の判定結果が純正と同じになること（6.4）。

6. **UA を固定する**
   - 対象: `cam/OpcTransport.kt:143-158`（`exec` の UA 切替）、`175-183`（`handshakeGet` の UA 切替）、`cam/OpcModels.kt:13-21`（UA 定数）。
   - 変更: `OI.Share v2` 固定。`OlympusCameraKit` への切替、およびタイムアウト時の切替を削除する。
   - 注意: `camprobe.py` も UA を両方試すので、同じ方針に直す（7.2）。
   - WIP 注記: `opc/Models.kt` に `UA_SPEC` が残っている。

7. **映像停止後の Wi-Fi 起こしと keep-alive の条件**
   - 対象: `cam/OpcClient.kt:697-702`（`stopLiveview`）、`cam/OpcClient.kt:1542-1547`（`extendTimeout`）、`cam/CamSession.kt:66-69`。
   - 変更:
     - `caminfo` の `WifiWakeupAtUdpStop` が `need` のとき、動画ストリームの停止（状態 3）の 1 秒後に（ライブビューの停止後にも必要かは実機で確認） `get_connectmode.cgi` を 300 ミリ秒のタイムアウトで送る。
     - `set_timeout.cgi?timeoutsec=1800` は connectmode が `playmodeonly_private` で、かつ commandlist に `set_timeout` があるときだけ。周期は約 300 秒。

8. **Wi-Fi 参加の不足を埋める（Android 10 以上）**
   - 対象: `cam/CameraNetwork.kt:150-183`（`requestCameraAp`）、`cam/WifiQr.kt:17-66`（HEAD）、WIP の `net/CameraNetwork.kt`、`net/WifiQr.kt`。
   - 変更:
     - `requestNetwork` に 30 秒の打ち切りを付ける（`withTimeoutOrNull` などで）。
     - セキュリティ種別 2 かつ `isWpa3SaeSupported()` のとき `setWpa3Passphrase`。
     - SDK 31 以上で、BSSID の検索（位置情報権限が必要）を任意機能として追加する。
     - `OIS1` / `OIS2` / `OIS3` の解析と、5.2.2 の置換表（表に無い文字は除去）を追加する。`WIFI:` の解析は残す。
     - 2 組目（BLE 名とパスコード）を保持できる型にする（BLE 実装時に使う）。
   - WIP 注記: `removeCapability(INTERNET)` は `net/CameraNetwork.kt:116` で既に対応済み。

### 6.3 P1 / P2（機能の差と取りこぼし）

9. **直列化（P1）**
   - 対象: `cam/OpcTransport.kt`、`cam/CamSession.kt`。
   - 純正は HTTP を単一キューで直列化する（`oishare.a#q`、`#B`）。OMLight は OkHttp の既定（同一ホストへ最大 5 並列）で、サムネイル取得とモード切替が重なりうる。
   - 変更: カメラ宛ての `Call` を `Mutex` で直列化する（ダウンロードの原本取得は長いので、別の専用接続にするかを検討）。

10. **非 200 応答の本文を読む（P2）**
    - 対象: `cam/OpcTransport.kt:221-223`（`statusError`）。
    - 変更: 本文から `<errorcode>` を取り出し、例外に含める。`4001` と `1000` の扱いは、意味が確定するまでログに残す。

11. **caminfo の機能フラグを全部保持する（P1）**
    - 対象: `cam/OpcParse.kt:195-201`（`camInfo`）、`cam/OpcModels.kt:81-96`（`CameraInfo`）。
    - 変更: 3.4 の表のタグを読み、`CameraInfo` に保持する。`<caminfo>` の有無を確認する（3.4 の 1 行目）。
    - 使い先: `MaxPostBodySize`（6.1）、`WifiWakeupAtUdpStop`（6.2 の 7）、`GetRawImageSupport`（12 の RAW 分岐）、`BleFunction`（5.7）。

12. **画像一覧のフィルタとヘッダの扱い（P2）**
    - 対象: `cam/OpcParse.kt:22-34`（`imgList`）、`cam/OpcClient.kt:207-245`（`imgList`、`allImages`）。
    - 変更:
      - ディレクトリ名 `^\d{3}\w{5}$`（番号 100 以上）のみ再帰する。`100__TSB` を除外する（縮小画像用と推定、要確認）。
      - 先頭行はヘッダとして読み飛ばす（`VER_` の判定は不要）。
      - version 2.20 の場合のみ `DIR` を URL エンコードする（OkHttp の `addQueryParameter` は `+` を素通しするため、`diff=+0900` は純正（2.20 以外）と同じく生で送られる。2.20 では `%2B` にする）。
    - 検証: 6.4 のリスト解析テスト。

13. **サムネイルの追加ヘッダと 4 GB 超（P2）**
    - 対象: `cam/OpcClient.kt:252-264`（`thumbnail`）、`cam/OpcModels.kt:50-78`（`Thumb`）。
    - 変更: `X-Movie-Stream`、`X-GPS-Tag`、`X-Exceed-4GB` を読む。`X-Exceed-4GB: 1` の動画は転送対象から外し、UI に理由を出す。
    - 動画の長さ: `movieSeconds()` の代わりに `X-Movie-Sec` を使う（12 に関連）。

14. **プレビューの既定サイズと RAW 分岐（P2）**
    - 対象: `cam/OpcClient.kt:272-299`（`preview`）。
    - 変更: `size` の既定を 1024 にする（許容値は commandlist の `get_resizeimg` の `size` 候補から選ぶ）。RAW は `GetRawImageSupport` が真のときだけ `get_screennail` を使う。偽のときは取得せず、プレースホルダを返す（UI 側で表示）。

15. **Range の使用を見直す（P2、要実機確認）**
    - 対象: `cam/OpcTransport.kt:99-108`（`getRange`）、`cam/OpcTransport.kt:115-125`（`getRangeTo`）、`cam/OpcClient.kt:362`（EXIF 先頭取得）、`dl/DownloadService.kt:448-461`（再開）。
    - 変更: 純正は `Range` を使わない。実機で 206 が返るかを確認し、返らない機種では常に先頭から取得する（既存の `200` 分岐で動く）。EXIF の先頭取得は、`Range` が効かないと全量を読むため、先頭だけ読む処理を `Range` に依存させない設計に変える。

16. **削除は管理モードなしで（P1）**
    - 対象: `cam/OpcClient.kt:960-985`（`inAdmin`、`delete`）。
    - 変更: `exec_erase.cgi?DIR=` を直接送る。確認ダイアログは維持する。

17. **マイセット復元のチャンク上限（P1、6.1 と同じ修正に含む）**
    - 対象: `cam/OpcClient.kt:1286-1298`（`mysetChunk`）、`1326-1339`（`mysetSendChunk`）。
    - 変更: `MaxPostBodySize` を読み、チャンク長の上限に使う。

18. **shutter の既定の順序を試す（P2、実機比較）**
    - 対象: `cam/OpcClient.kt:582-611`（`shutterTake`）。
    - 変更: 純正の既定（`1st2ndpush` → `2nd1strelease`）を実機で試し、失敗したら 2 段式（`1stpush` → `2ndpush` → `2ndrelease` → `1strelease`）に戻す設定を入れる。

19. **変更系の CGI の引数（P2）**
    - `digitalzoomshift`（818-835）: 純正の経路は引数なし。`dir` を付けるかは実機で確認する。
    - `req_storegpsinfo`（1378-1387）: 純正は `date` を付ける。UI に使われていないなら削除してよい。
    - `req_attachexifgps`（1363-1372）: 純正の本文は GPS ログ由来で、現行の XML 形式は推測。UI に使われていないなら削除してよい。

20. **BLE（P2、機種要件の確認後）**
    - 新規モジュール（例: `ble/`）として分離する。最初は読み取り（スキャンと広告の解析）だけを実機で確認する。
    - 電源 ON（0x0F01 / 0x1D01）、パスコード（0x0C02）、BLE シャッター（0x040F）の順で実装する。
    - 位置情報サービスが無効なら 131 相当のエラーを出す。

21. **`idle()` の整理（P2）**
    - 対象: `cam/OpcClient.kt:148-158`（`idle`）。
    - 変更: `stopEvents()`（`stop_pushevent`）の呼び出しを除く。

### 6.4 テストで確かめられること（実機不要）

- **バイト一致**: MockWebServer（または同等のローカルサーバ）に対し、`send_partialmysetdata` の本体が入力バイトと一致し、`Content-Type` が `application/octet-stream` であること。現行は不一致になる（再現済み、付録 B）。
- **置換表**: 純正の 70 組を使い、`decode(encode(x)) == x` と、表に無い文字の除去を確認する。
- **判定の fixture**: `em5_commandlist.xml`（版数 4.00）と `em10_commandlist.xml`（版数 2.20）に対し、必須 5 語の判定、版数の正規化（`4.00` と `2.20`）、2.20 の URL エンコード分岐が純正どおりになること。
- **イベントのフレーム**: 4 バイトヘッダ（appId 1、event 1、len 2 BE）の分割と連結。1 回の読み取りに 2 フレームが入る場合を含む。
- **RTP**: JPEG の開始位置（`16 + 4 × 語数`）、連番の欠落で捨てる処理、M ビットの終端。
- **リスト解析**: ヘッダ行の読み飛ばし、`100__TSB` の除外、`^\d{3}\w{5}$` のフィルタ。

### 6.5 WIP（作業ツリー）との対応メモ

| WIP のファイル | 今回の提案との関係 |
|---|---|
| `opc/Models.kt` | `EVENT_PORT = 65000` は既に純正と一致。`UA_SPEC`、`playmaintenance`、`onetime` の扱いは要修正 |
| `opc/CameraProfile.kt` | `newstarttake`、`switch_cameramode`、`exec_protect`、`playmaintenance` が残る。削除候補 |
| `opc/OpcCamera.kt` | `start_pushevent`、`get_movplaytime`、`set_timeout`、`exec_protect` などを参照。要確認 |
| `opc/PushEvents.kt` | `start_pushevent` を使う。純正方式（65000 直結）へ |
| `opc/OpcHttp.kt` | UA 切替、直列化、非 200 本文の扱いの要修正箇所（読み取りのみ） |
| `net/CameraNetwork.kt` | `removeCapability(INTERNET)` は対応済み（116 行）。タイムアウトと BSSID は未対応（130 行） |
| `net/WifiQr.kt` | `WIFI:` のみ。`OIS1/2/3` の追加が必要 |
| `transfer/MediaLibrary.kt` | 103 行の `application/octet-stream` は MIME 型の既定値の判定で、マイセット送信の修正とは別 |

---

## 7. 未確定事項と実機での確かめ方

### 7.1 未確定事項（優先度順）

1. **One-Time 接続で `switch_cammode?mode=play` が拒否されるか**（現行 `connect()` の挙動）。確かめ: One-Time 接続（SSID に `-O-`）で現行 OMLight を実行し、ログを取る。
2. **`<version>` が無い commandlist の実在**。fixture は 4.00 と 2.20 で、欠落の例はない。純正は版数未設定として扱う。確かめ: 実機の `get_commandlist.cgi` の生データを保存する。
3. **TCP 65000 の応答形式**（4 バイトヘッダの実在、開くタイミング、shutter 以外で開くか）。確かめ: `switch_cammode?mode=shutter` の後に 65000 へ接続し、受信バイトを 64 バイトまで保存する。
4. **`start_pushevent` を持つ機種の有無**。確かめ: `commandlist` に `start_pushevent` があるかを機種ごとに保存する（純正 APK には無い）。
5. **`WifiWakeupAtUdpStop=need` の対象機種と、ライブビュー停止後にも Wi-Fi 起こしが必要か**。確かめ: `caminfo` の生データを保存し、ライブビュー停止後と動画ストリーム停止後の応答（wake probe の有無）を比較する。
6. **`MaxPostBodySize` の値（機種別）**と、マイセット復元の挙動。確かめ: `caminfo` の値を保存する。復元は破壊的操作なので 7.4 の手順による。
7. **`Range` 応答（206）の有無**（純正は未使用）。確かめ: 原本の GET に `Range: bytes=1000-` を送り、206 と `Content-Range` を確認する。
8. **シャッターの 2 段式と 1 ショット式の機種差**。確かめ: 同一機種で `1st2ndpush` → `2nd1strelease` と 2 段式の両方を試し、撮影結果を比較する（撮影は破壊的ではないが、カメラ側の状態を変える）。
9. **BLE の必要性と広告フラグ**（5 バイト目、6 バイト目の意味。0x6801〜0x6B01 の用途）。確かめ: BLE 機能を持つ機種で広告を保存し、フラグの変化を観察する。コマンドの送信は 7.4 の手順による。
10. **`digitalzoomshift` の `dir` 引数**（純正は引数なしの経路がある）。確かめ: 引数あり・なしで応答を比較する。
11. **カメラ QR の実物と置換表の結果**。確かめ: カメラの液晶に表示される QR を読み取り、`OIS` の形式と復号後の SSID を比較する（パスフレーズは保存しない）。
12. **`get_resizeimg` の許容サイズ**（機種別）。確かめ: `commandlist` の `get_resizeimg` の候補を保存する。
13. **4 GB 超の動画の挙動**。確かめ: 4 GB を超える動画がある場合に `X-Exceed-4GB` を読んで応答を保存する。
14. **`100__TSB` ディレクトリの中身**。確かめ: 一覧の応答を保存し、中身が縮小画像かを確認する。
15. **`get_camprop` の `com=check` と `com=get` の用途**。確かめ: 主要プロパティで応答を保存する。

### 7.2 `camprobe.py` に足すべき項目

現状の `camprobe.py` は UA を両方試す（`probe_ua`）。純正の挙動に合わせて次を足す。読み取り専用のものと、状態を変えるもの（`--allow-write` が必要）を分ける。

| 追加項目 | 種類 | 内容 | 期待される出力 |
|---|---|---|---|
| `--order` | 読み取り | `get_caminfo` → `get_connectmode` → `get_commandlist` の順に送り、各応答を保存する。UA は `OI.Share v2` のみ | 各応答の本文と HTTP ステータス |
| `--caps` | 読み取り | `caminfo` のフラグ（`model`、`type`、`WifiWakeupAtUdpStop`、`MaxPostBodySize`、`GetRawImageSupport`、`BleFunctionDetailList`）を抽出して表示 | フラグの一覧 |
| `--require5` | 読み取り | commandlist に `get_connectmode`、`switch_cammode`、`exec_takemotion`、`exec_takemisc`、`get_camprop` が含まれるかを判定。`<version>` の値を正規化して表示 | 対応 / 非対応、版数 |
| `--absent` | 読み取り（呼ばない） | commandlist に `start_pushevent`、`exec_protect`、`get_imageinfo`、`get_movplaytime`、`newstarttake`、`switch_cameramode`、`changelvqty` が含まれるかだけを確認（呼び出しはしない） | 含まれる / 含まれない |
| `--event65000` | 状態変更あり | `switch_cammode?mode=shutter` → 65000 へ接続 → 受信バイトを 64 バイトまで保存 → `switch_cammode?mode=play` で戻す | 受信バイトの 16 進ダンプ |
| `--thumb-headers` | 読み取り | `get_thumbnail` を動画と写真の両方に送り、`X-Movie-Sec`、`X-Movie-Size`、`X-Movie-Stream`、`X-GPS-Tag`、`X-Exceed-4GB`、`X-Rotation-Info` を表示 | ヘッダの一覧 |
| `--resize-sizes` | 読み取り | commandlist の `get_resizeimg` の `size` 候補を表示。`size=1024` の応答長を記録 | 候補と応答長 |
| `--rtp-dump` | 状態変更あり（`--live` と同様） | `startliveview` の後、最初の 3 パケットの先頭 16 バイトと拡張の語数を保存。TLV の型を列挙 | 先頭バイトとの対応表 |
| `--wake-probe` | 読み取り（`stopliveview` の後） | 映像停止の 1 秒後に `get_connectmode`（300 ms）。その後 N 秒待って `get_caminfo` が応答するかを記録 | 応答の有無と時間 |
| `--range-check` | 読み取り | 原本に `Range: bytes=1000-` を送り、206 と `Content-Range` を記録 | ステータスとヘッダ |
| `--post-binary` | 状態変更あり（`--allow-write` が必要） | `send_partialmysetdata` の体裁の確認は、ローカルのモック（6.4）で行う。カメラに送るのは使い捨てのマイセット領域だけ | 確認はモックで行う |

注意: `start_pushevent`、`exec_protect`、`exec_erase`、`set_camprop`、`exec_pwoff`、`exec_reboot`、`starttake`、BLE の電源・モード系は、確認用の既定の動作に含めない。

### 7.3 モック・ユニットテストで確かめられること

6.4 を参照。`mockcam.py` には次を足すと確認しやすい。
- `Content-Type` とボディのバイト列をログに出す（マイセット送信の検証）。
- `start_pushevent` を 404 にする（OMLight 側の挙動の確認）。
- 65000 番の TCP 待ち受けを追加し、4 バイトヘッダのフレームを送る（イベント受信の検証）。

### 7.4 破壊的・状態変更を伴う確認（明示的な許可が必要）

次の操作は、テスト用の使い捨てのデータとカメラ設定を使い、明示的な許可（`--allow-write` など）があるときだけ行う。
- `exec_erase.cgi`（削除）、`exec_protect.cgi`（保護）、`set_camprop.cgi`（設定変更）
- `send_partialmysetdata.cgi`、`request_restoremysetdata.cgi`（マイセットの書き込み）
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

## 付録 B. 検証ログ（主要な件数）

| 検査 | 結果 |
|---|---|
| dex の文字列 0 件 | `OlympusCameraKit`、`start_pushevent`、`stop_pushevent`、`switch_cameramode`、`newstarttake`、`newstartmovietake`、`newstopmovietake`、`newctrlzoom`、`changelvqty`、`playmaintenance`、`exec_protect`、`get_imageinfo`、`get_movplaytime`、`switch_commpath`、`get_activate`、`exec_shuttermisc`、`eventport`、`OPC`（connectmode の値として） |
| dex の文字列 1 件以上 | `starttake`（6）、`get_connectmode`（2）、`connectmode`（6）、`private`（6）、`onetime`（1）、`playmodeonly_private`（1）、`assignaflock`（1）、`releaseaflock`（1）、`telemove` / `widemove` / `teleterm` / `wideterm`（各 1）、`exec_takemisc`（15）、`pushEventExecution` / `receivePushEvent`（各 1、ログ文字列のみ） |
| `.cgi` 名 | 68 種。OMLight が参照していない純正の名前は 10 種で、fwup 7 種、`send_agpsassistdata`、`update_agpsassistdata`、`clear_cameralogdata`（方針どおり不移植） |
| 純正の `Range` | 0 件（HTTP ヘッダとして） |
| 純正の `bindProcessToNetwork` | `OIShareApplication#E0`（Wi-Fi の束縛）と `#q0`（解除） |
| マイセット送信の再現（Python） | 320 バイト → 482 バイト。0x80 以上の 162 バイトが 2 バイトに化ける（現行 `mysetSendChunk` の経路） |
| 置換表（純正の static 初期化子） | 70 組。全て自己逆写像。A〜V は和 151 の鏡像（22 組）、W〜Z は数字 9〜6 に対応、a〜z は和 219 の鏡像（26 組）、記号と数字は `0↔/`、`1↔-`、`2↔+`、`3↔*`、`4↔%`、`5↔$`、`,↔,`、空白↔空白 |
| APK の sha256 | `bf5cbf075c76116c1ca3c05c586962fecd11096970f8ecd68ad3e695add329bf` |
| classes.dex の sha256 | `596035c7e7a7b6f09bd59348cf4055f6743fc6ec3e574e0d19a9199e58e3aea7` |
| 純正の版数（既知の一覧） | 5.50、5.30、5.20、5.00、4.50、4.40、4.20、4.10、4.00、3.20、3.10、3.00、2.60、2.50、2.40、2.30、2.20、2.10、2.00 |

## 付録 C. 限界

- 実機で未検証。すべて静的解析（jadx のデコンパイルと dex の文字列）に基づく。
- R8 による難読化のため、一部のメソッド名や値の意味は推定（[推定] と記載）。フラグの意味は呼び出し元からの推定を含む。
- 作業ツリーは並行リファクタ中。現行コードの引用は HEAD（8754219）を基準にした。
- 本レポートは APK の挙動の事実（CGI 名、パラメータ、順序、ポート、フォーマット、分岐条件）だけを記述し、純正のコードは転載していない。
- 純正が呼ぶ名前が OMLight にとって安全かどうかは、実機で確かめるまで判断しない（7.4）。

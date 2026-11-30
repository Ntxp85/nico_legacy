# ニコニコ動画 9.20.0 → Android 4.0.4 (API 15) 移植検討 + NicoICS 0.1

## 結論: 元APKのバイナリ移植は不可能

対象: `jp.nicovideo.android` 9.20.0 (versionCode 485, XAPK, SHA-256 4d973778…f6dd)

minSdkを書き換える方式が成立しない根拠(すべて実物から計測):

1. **dex形式**: classes.dex〜classes5.dex の全5本(計50.9MB)が dex **038**。Android 4.0.4 の Dalvik が読めるのは dex **035** までで、インストール時の最適化で落ちる。
2. **UI/基盤ライブラリ**: Jetpack Compose 参照 22,490件、Media3、Room、DataStore 等はいずれも API 21+ 前提。ICS には存在しない API (NotificationChannel、JobScheduler 等) への参照もある。
3. **ネイティブライブラリ**: split は `config.arm64_v8a` のみで、.so 11本すべて 64bit ARM ELF。ICS 機は 32bit で、一本もロードできない。armeabi-v7a split は配布自体がない。
4. **リソース**: v21〜v31 のバージョン修飾リソース 102件、adaptive icon (v26) 等、ICS の aapt/実行時では解決できないものを含む。
5. **通信**: 実測で www.nicovideo.jp / snapshot API / ext API はすべて TLS 1.0・1.1 の接続を拒否 (TLS 1.2 以上必須)。Android 4.0.4 の標準 HTTPS は TLS 1.0 までしか対応しない (1.2 は 4.1 から) ため、本体を動かせてもサーバに繋がらない。

つまり「古いOSで今のアプリをそのまま動かす」形は、Kinako (Firefox 31) のような当時対応していた土台が存在しないため作れない。

## NicoICS 0.10 (プレイヤーエラー対策、2026-11-30)

実機報告 (2026-11-29 23:53〜23:56): ある動画で `プレイヤーエラー (what=1, extra=-2147483648)`、ファイル再生も不可。動画 ID は未入手だが、実データ調査で画質選択まわりに実在の欠陥を確認したので対策した。
- 調査結果: master playlist の variant は「video × audio」の組合せで並び、先頭は最高 BANDWIDTH (例: sm31791630 では 540p Main@3.2 が先頭)。旧コードの variant 選択は部分一致 (`contains`) で、一致しない場合は先頭 variant (= 最も重いストリーム) を黙って採用していた。ICS 時代の HW デコーダが受け付けないストリームを掴むと、まさにこの汎用エラーになる。さらに旧スコアは 720p を "lowest" より上に置いていた。
- 修正1 (WatchApi): variant 選択をファイル名完全一致 (`/<videoId>.m3u8`) に変更し、AUDIO グループ一致を優先。外れた場合のフォールバックは RESOLUTION の高さが最も近いもの → 最低 BANDWIDTH の順に変更 (先頭 variant は最終手段)。
- 修正2 (WatchApi): 画質スコアを高さベースに変更 (360p > 480p > 240p > 540p > 720p > 1080p、同高さでは plain > -low > -lowest)。音声は高ビットレート優先に修正 (旧コードは 192kbps より 64kbps を選んでいた)。
- 修正3 (PlayerActivity/PlayerEngine): プレイヤーエラー時に最低画質 (最軽量ストリーム、別キャッシュ `play_<id>_low.ts`) で自動で1回だけ再試行するようにした。エラーの大半はこれで自己回復するはず。
- 修正4 (TsMuxer/PlayerEngine): SPS から profile と解像度を解析し、ステータス欄に「映像 640x360 (profile 100) / 音声 48000Hz」のように表示するようにした。今後エラーが出たら写真でストリーム実態が分かる。
- 検証: 危険経路だった sm31791630 の実セグメントで MuxTest を再実行し、ffprobe 認識 (H.264 Main 640x360 + AAC LC 48kHz) と ffmpeg 全デコード OK。この動画の音声は 48kHz で、esds 解析が正しく追従することも確認。
- `NicoICS-0.10.apk` (versionCode 10, 509KB, dex 035, minSdk 3, SHA-256 9694cdeff6ef8731668b9d6cbe97c938d657dd64faa7b54e8292635f4370dbe3)

## NicoICS 0.9 (コメント弾幕、2026-11-29)

Xp の要望「コメント弾幕導入」で実装。コメント取得は公式 Web プレイヤーと同じ nvcomment API: watch API の `data.comment.nvComment` (threadKey / server / params) を取り、`POST {server}/v1/threads` する方式を sm9 で実測検証 (main 780件 + easy 166件、fields: vposMs / body / commands[] / score)。
- `WatchApi.fetchNvComment()` (watch GET のみで nvComment 抽出。キャッシュ再生時でも弾幕が出るよう PlayerEngine とは独立に取得)、`Danmaku.fetch()` (パース、score <= -10000 を NG フィルタ、ue/shita/色/big/small コマンド解釈)、`DanmakuView` (VideoView 上の透明オーバーレイ、Canvas 描画)。
- 流れるコメントは 4 秒で横断 (本家と同じ固定時間方式)、ue/shita は中央固定 3 秒。再生位置は VideoView の getCurrentPosition() と同期するので一時停止・シークに追従 (シーク検出時は表示中コメントをリセット)。レーンが埋まっているコメントは落とす。
- 下部バーに「弾幕ON/OFF」ボタン。全画面でも弾幕は表示される。使用 API は全て API 1 世代 (Canvas/Paint/Handler) で minSdk 3 維持。
- `NicoICS-0.9.apk` (versionCode 9, 509KB, dex 035, minSdk 3, SHA-256 79acad33148bcc445deaf33a54ac485789aa6b197ad7f167985f0eb3ed7bf082)

## NicoICS 0.8 (真の全画面化、2026-11-29)

実機報告 (同日 23:29、写真): 再生中に動画タイトルが上部に表示され「全画面モードじゃない」。原因: v0.6 で Holo テーマ参照を外した際、標準テーマのタイトルバーが残り、FLAG_FULLSCREEN (ステータスバーしか隠さない) では消えなかった。PlayerActivity が setTitle() で動画タイトルをそのバーに出していた。
- v0.8: PlayerActivity に `Theme.NoTitleBar` を指定しタイトルバーを撤去 (通常表示でも出ない)、setTitle 呼び出しも削除。全画面時は「戻す」ボタンも 3.5 秒で自動で隠れ、画面タップで再表示するようにした。
- `NicoICS-0.8.apk` (versionCode 8, 501KB, dex 035, minSdk 3, SHA-256 2c09d8883d7fb239e7b45a9c6d88a1ae4b85139aa90513d3ff7083df19792db2)。マニフェストに NoTitleBar テーマが入っていることを aapt2 dump で確認済み。

## NicoICS 0.7 (検索ソート修正、2026-11-29)

実機報告 (同日 23:19、写真): v0.6 の検索が HTTP 400 `QUERY_PARSE_ERROR: sort is not valid. sort field is empty for _sort`。自分の思い込みミス: 「_sort を付けなければ関連順になる」としたが、snapshot API は _sort 必須だった。実 API で確認したところ関連度ソートは存在し、正式な指定は `_sort=-_score` (有効フィールド一覧に _score が含まれることをエラーメッセージからも確認、実クエリで 200 + 関連度順の結果を検証済み)。
- v0.7: 関連順を `-_score` に修正。加えて Net.searchUrl は sort が空でも絶対に省略せず `-startTime` を補う防御を入れた。
- `NicoICS-0.7.apk` (versionCode 7, 501KB, dex 035, minSdk 3, SHA-256 5a5dfba4d96d664b95c8a1ab11bb35c1d6e9070eb8cf72ea31c51291a2f560f0)

## NicoICS 0.6 (大画面・Android 1.5 対応・検索精度向上、2026-11-29)

実機報告 (同日 23:11): **v0.5 が実機で正常動作** (アプリ内再生含む)。その上で Xp から3点の追加指示。

- 大画面: プレイヤーに「大画面」ボタン追加。タップで全画面化 (FLAG_FULLSCREEN + ステータス/ボトムバー非表示、API 11+ は反射経由でシステム UI も低プロファイル化)、戻す/Back でも復帰。横向き回転で自動で全画面、縦向きで自動復帰。
- Android 1.5 (API 3) 対応: minSdk 15 → 3、Holo テーマ指定を撤去 (旧 OS に無いテーマ参照を排除)。dex 全参照 (クラス 1,019 件 / メソッド 6,910 件) を SDK の api-versions.xml と突き合わせる静的監査を実施し、API 3 超の参照は 0 件に。唯一見つかった違反は TsMuxer の `new String(byte[],int,int,Charset)` (API 9+) で、API 1 からある文字列名版に置換し、変更行は単体テストで検証。BouncyCastle は jdk15on (Java 1.5 以降対象) ビルドなので設計上は 1.5 で動くが、1.5 実機での動作は未検証 (監査ベースの見込みとして明示)。
- 検索精度: snapshot API の targets を title のみ → title,description,tags に拡張 (キーワードモード)。ソート切替を追加 (関連順=API デフォルト / 新着 / 再生数 / コメント数 / マイリスト数)、「タグ完全一致」モード (targets=tagsExact) を追加、取得件数を 30 → 50 に増やし、一覧にコメント数も表示。
- `NicoICS-0.6.apk` (versionCode 6, 501KB, dex 035, minSdk 3, SHA-256 115c64f1462baf5f4524cf6bff54afd1fda8b03d8e8cb2dec7c08bed5d64760c)
- 備考: この VM の出口プロキシが一時的に nicovideo.jp へ接続できず、実セグメントでの MuxTest 再実行は見送り (変換ロジック自体は無変更で、変更した文字列生成行のみ単体検証済み)。

## NicoICS 0.5 (アプリ内再生 + アプリ内ログイン、2026-11-29)

Xp 指示: 「ブラウザで開いたら意味ないので、再生にログイン必要ならアプリ内部で。ゲストモード使えても内部で完結させて」。ブラウザ遷移を廃止し、再生もログインもアプリ内に実装。

- 再生フロー (yt-dlp と同じ経路を実 API で検証): GET www.nicovideo.jp/api/watch/v3_guest/<id> (X-Frontend-ID: 6) → media.domand (映像/音声ラダー + accessRightKey) → POST nvapi.nicovideo.jp/v1/watch/<id>/access-rights/hls (201, domand_bid Cookie) → master playlist → 映像 360p 優先・音声 128kbps 優先で media playlist 選択。
- 配信形式は AES-128 暗号化 CMAF (fMP4) で ICS の VideoView では直接再生不可。そのため PlayerEngine がアプリ内で: GuestHttps で取得 → AES/CBC 復号 → 自作 TsMuxer で MPEG-TS (H.264 Annex B + AAC ADTS) に変換しながらキャッシュファイルへ書き出し、StreamServer (127.0.0.1) が growing file を VideoView へ中継。完了後はファイル再生に切替可能、次回はキャッシュ即再生。
- TsMuxer は実 domand セグメント (sm9, 3+3 セグメント) で検証済み: ffprobe で H.264 + AAC 認識、ffmpeg デコード OK、18.0 秒分を生成。
- GuestHttps を拡張: POST・カスタムヘッダ・Cookie jar・リダイレクト追従。PipeTest 回帰 (hostname 8 件 + TLS 3 ラウンド) は新実装でも全通過。なお gzip は「デチャンク後に解凍」へ順序修正 (旧実装の潜在バグも併せて修正)。
- ログイン: メイン画面にログイン/ログアウト追加。LoginActivity が account.nicovideo.jp/api/v1/login へ JSON POST し、user_session Cookie を取得したら端末内に保存、watch API が v3 (ログイン用) に切替わる。プレミアム等の限定動画で resolve が LoginRequired を返すと案内表示。ログイン API 自体は実アカウント未検証 (CAPTCHA/二段階認証アカウントでは失敗する可能性; 失敗時はサーバ応答をそのまま表示するので写真で切り分け可能)。
- 検証環境の制約: この VM の出口は海外 IP で、最近の動画は v3_guest が HIGH_RISK_COUNTRY_VIDEO で拒否された (日本の回線では無関係のはず)。sm9 では全経路 (検索 API→access-rights→playlist→鍵→復号→変換) を実地検証済み。
- `NicoICS-0.5.apk` (versionCode 5, 501KB, dex 035, SHA-256 218aca0c2b65ea73a9dd6c7224761a8e1861ccd254c88bbd5cde28cedaecadae)
- 次の実機確認: 検索→詳細→「▶ アプリで再生」で映像+音声が出るか。出ない場合はプレイヤー画面のステータス文言 (what/extra コード含む)。ストリーミングで失敗してもダウンロード完了後に「ファイル再生」で切り分け可能。

## NicoICS 0.4 (hostname 照合バグ修正、2026-11-29)

実機報告 (同日 19:49): v0.3 で **ハンドシェイクは成功** (SNI 修正が正解だった) し、次は自前の証明書ホスト名検証で `hostname mismatch: snapshot.search.nicovideo.jp`。

- 原因は自分のバグ: CT ログで実証明書の名前を確認したら `*.search.nicovideo.jp` / `search.nicovideo.jp` で、ワイルドカード照合の添字計算が間違っていて正しい一致を弾いていた。
- v0.4: 照合を「接頭辞がドットを含まない単一ラベルか」で判定する正しい実装に書き換え (GuestHttps.hostnameMatches に切り出し、実ケース含む8件の単体テストを PipeTest に追加、全て通過)。不一致エラーには証明書側の名前一覧も出すようにしたので、別ホストで同じ問題が出ても写真だけで切り分けできる。
- `NicoICS-0.4.apk` (versionCode 4, 485KB, dex 035, SHA-256 edfd748ebfb674a9bc82850315a7143c9230f17f1779f6d1e8900cc0443e5b2c)
- 次の実機確認: 検索結果リスト (サムネ付き) が出るか。詳細画面 (getthumbinfo) とサムネ (nimg CDN) は別ホストなので、そこまで通れば全経路確認完了。

## NicoICS 0.3 (実機フィードバック修正、2026-11-29)

実機報告 (同日 19:45、写真): **Android 4.0.4 実機でインストール・起動は成功**。検索 "miku" で `TlsFatalAlertReceived: handshake_failure(40)`。

- 切り分け: エラーはサーバから届いた alert で、証明書検証 (自前処理) に進む前の「交渉段階」の失敗。端末時計や CA の問題ではない。
- 主な疑い: **SNI 未送信**。BC の DefaultTlsClient は `getSNIServerNames()` を上書きしないと server_name 拡張を送らない。snapshot API のエッジ (CloudFront 系) は SNI 必須で、無いと handshake_failure を返すのが典型症状。
- v0.3 の修正: ①全ホストで SNI を送信、②初回 (TLS 1.3/1.2) が失敗したら TLS 1.2 のみの ClientHello で自動再試行 (中継機器やエッジの 1.3 不耐性対策)、③成功時にどちらのプロファイルで通ったかをステータス欄に表示 (`[TLS1.3/1.2]` / `[TLS1.2のみ(再試行)]`)、④失敗時は初回と再試行の両方のエラーを表示。
- パイプテスト再検証済み (通常 / chunked+gzip / TLS1.2-only の3ラウンド、全て suite 49199 で成功)。
- `NicoICS-0.3.apk` (versionCode 3, 485KB, dex 035, SHA-256 cf1fe13fd2300e55860fd9fa37d3061a9316bd1ae9d4764d504b365f42cadea9)
- 次の実機確認: 検索結果が出るか。出たらステータスの `[TLS...]` 表記も教えてほしい (SNI が本命だったかの確定用)。まだ handshake_failure の場合は、両プロファイルとも交渉拒否なので、対応暗号スイート側の問題として次手を打つ。

## NicoICS 0.2 (単体版、2026-11-29 追加)

Xp の指定「APIかゲストAPIを使って単体で」を受けて、ブリッジを撤去した単体版。

- `NicoICS-0.2.apk` (com.xp.nicoics, versionCode 2 で 0.1 の上にインストール可, 485KB, minSdk/targetSdk 15, dex 035, 単一 dex・メソッド参照 6,680, debug署名 SHA-256 acf510bb91cdc6e7adc625cce796434d0836b5f9b474a7f51556419015b25366)
- 仕組み: ICS 標準の HTTPS (TLS 1.0 まで) は使わず、**アプリ内に純Javaの TLS スタック (BouncyCastle TLS 1.70) を内蔵**。ECDHE + AES-GCM / ChaCha20 の TLS 1.2 (1.3 も交渉可) でゲストAPIに直接接続する。R8 で TLS クライアント経路だけに shrink し、BC クラス名は保持 (名前解決対策+監査用)。
- 使うゲストAPI (ログイン不要): snapshot 検索API (検索+週間ランキング)、getthumbinfo (詳細)、サムネCDN (画像)。
- 証明書検証: 端末の CA ストア (2012年時点) を先に試し、失敗したら同梱の現代ルート束 (assets/ca-roots.pem, 121件) で検証。ホスト名検証は常時実施。
- 検証状況:
  - TLS スタックはオフラインのパイプテストで検証済み: **shrink 後の実コード**で BC 製 TLS サーバとハンドシェイクし、TLS 1.2 / ECDHE-RSA-AES128-GCM-SHA256 (suite 49199) を交渉、HTTP (通常・chunked+gzip 両方) の往復に成功 (test/PipeTest.java)。
  - この実行環境は JVM の生ソケットを遮断するため、実サーバへの JVM ハンドシェイク試験はここでは実行不可。代わりに curl で実エッジが ECDHE+AES-GCM を受け付けることは確認済み (RSA/ECDSA どちらの証明書でも GCM 系のみ応答、CBC は拒否)。
  - 実機 (Android 4.0.4) での検索/詳細/サムネ表示は未確認。← 次に必要な報告はこれ。
- 再生は引き続き対象外: 配信セッションはゲストAPIではなくログイン必須のため。

## 代替: NicoICS 0.1 (API 15 ネイティブ・リメイク、ブリッジ版)

- `NicoICS-0.1.apk` (com.xp.nicoics, 25KB, minSdk/targetSdk 15, dex 035 検証済み, debug署名 SHA-256 fdd26d35ab82814d84977c22a11fc6635141792f1aeb23fefb31707b2e2f4ced)
- Java のみ・サポートライブラリなし・ネイティブコードなし (ABI 非依存)
- 機能: キーワード検索 (snapshot検索API)、週間ランキング (直近7日・再生数順)、動画詳細 (getthumbinfo: 再生/コメント/マイリスト数、説明、タグ)、サムネイル表示、watch ページ表示試行
- 通信は2モード:
  - **ブリッジモード (ICS 実機ではこちらが必須)**: PC で `bridge/nicoics-bridge.py` を起動 (Python3 標準ライブラリのみ、`python3 nicoics-bridge.py`、:8930)。PC が TLS 1.3 でニコニコに接続し、LAN 内だけ HTTP で中継する。アプリのブリッジURL欄に `http://<PCのLAN IP>:8930` を入れる。LAN 外に公開しないこと。
  - 直接モード: ブリッジURLを空にする。Android 4.1+ の端末では動く可能性があるが、4.0.4 では TLS のため失敗し、その旨が画面に出る。
- ブリッジ検証済み (この環境から実APIで確認): /api/ping、/api/search、/api/ranking、/api/thumb/sm9、/img (nimg.jp 以外は 403)、/watch/sm9 の HTML 中継。

## 制限 (正直なところ)

- **動画再生は未保証**: 現在のニコニコの配信はログイン + セッション確立 (watch API) が前提で、ICS の VideoPlayer / WebView でそのまま再生できる公開URLは存在しない。watch ページ表示は試行扱い。再生までやるなら、ログインを伴うセッション中継をブリッジ側に実装する追加フェーズが要る。
- ログイン、コメント投稿、マイリスト操作、履歴、生放送、プレミアム機能は未実装。
- 実機 (Android 4.0.4) でのインストール/起動は未確認。結果を教えてほしい: ①インストール可否 ②ブリッジURL入力後の検索結果表示 ③対象機の機種名/CPU。

## ソース

- アプリ: `app/src/main/java/com/xp/nicoics/` (MainActivity / DetailActivity / WatchActivity / Net)
- ビルド: `manual/build-manual.sh` (手動 aapt2 パイプライン、min-api 15、dex 035)
- ブリッジ: `bridge/nicoics-bridge.py`

## v0.12 (2026-11-30)

- **画面比率フィット**: VideoView を中央配置にし、弾幕レイヤーが VideoView の実際の映像矩形（位置・サイズ）を追跡して、その内側だけにクリップして描画。4:3 画面で 16:9 動画でも、縦横比が違う組み合わせでも映像と弾幕が一致する。
- **ID直接オープン**: メイン画面に動画ID/URL入力欄＋「IDで開く」ボタンを追加。`sm12345678` 形式・視聴URL・数字のみ（sm扱い）から ID を抽出して詳細画面を開く。
- **UI崩れ対策**: 一覧のタイトル/メタ、メインのステータス行に省略（ellipsize）を追加。プレイヤーのステータス表示は最大3行で省略、下部バーは全画面ボタンと重ならないよう右パディング追加。
- **コメント増量**: tanbatu/comment-zouryou（MIT）の「コメントを複製して増量する」考え方をアプリ内に実装。プレイヤー下部の「増量×N」ボタンで ×1/×2/×3/×5/×10 を切替可能。複製は +130ms ずつずらし、上限30,000件で旧機種を保護。
- **CPUユニバーサル**: APK内にネイティブライブラリ（.so）は無く純Javaのみ。全CPUアーキテクチャ（ARM/x86、32/64bit）で動作する構成であることをパッケージ内容で確認済み。

## v0.13 (2026-11-30)

- **コメント増量を本来の方式に差し替え**: v0.12 の「複製して増やす」は誤解だったため撤去。tanbatu/comment-zouryou の実際の方式（同梱の comment-loader.js を確認）を実装した。公式プレイヤーの通常取得はサンプルのみ（sm9 では全5,626,989件中780件）で、残りは表示されない。増量は nvcomment API に `additionals {res_from:-1000, when:<epoch秒>}` を付けてスレッドごとに過去ログを1,000件ずつ遡って取得し、非表示分を表示する。
- **重要な制約（実測）**: 過去ログ取得はゲスト用 threadKey では `INVALID_TOKEN` で拒否される（サンドボックスから実測。拡張機能側もログイン必須として扱っている）。そのため増量にはアプリ内ログインが必要。ゲスト時は通常分のみ表示し、ステータスにその旨を出す。threadKey 失効時は nvapi のキー再取得で1回だけ再試行する。
- **調節方法**: プレイヤー下部のボタンが「増量:標準 → +3頁 → +6頁 → +10頁 → 最大(30頁)」の切替に変更（1頁=スレッドあたり約1,000件）。取得中は件数をステータス表示、完了時は「コメント N件（全M件中）」を表示。重複はコメントIDで排除、総数上限30,000件。
- v0.12 の他の修正（画面比率フィット、ID直接オープン、UI崩れ対策、純JavaでCPUユニバーサル）はそのまま含む。

## v0.14 (2026-11-30)

- **ログイン修正（方式変更）**: 実機で `account.nicovideo.jp/api/v1/login` が 404 になることを確認（旧APIは廃止）。現行の認証API `api.id.nicovideo.jp/v1/auth/with-password`（アカウント画面SPAの実コードから特定）も、Cloudflare Turnstile トークンが必須で、トークン無しでは 403 "invalid turnstile token" になることを実測。ネイティブアプリからはパスワードログインできないため、ログイン画面を「ブラウザの user_session を貼り付けて取り込む」方式に変更した。取り込み時に nvapi `/v1/users/me` でセッションを検証し、有効な場合のみ保存する（ニックネームも表示）。ログインが効けば watch API の v3 化とコメント増量の過去ログ取得が使えるようになる。
- **10秒戻し/送りジェスチャー**: プレイヤーで動画の左半分をダブルタップで -10秒、右半分で +10秒（YouTube方式）。同じ側を続けてダブルタップすると 20秒・30秒と累積し、秒数を画面に表示する。弾幕の表示位置もシークに追随する。ストリーミング再生中は位置により効かない場合があり、完了後のファイル再生では確実に効く。

## v0.15 (2026-11-30)

- **再生エラーの切り分け強化（診断ビルド）**: 実機で再び what=1 / extra=-2147483648 の再生エラーが報告された（最低画質での自動再試行後も失敗）。こちらで最近の動画（sm47103946、2026-11-29投稿）と再生確認済みの旧動画（sm14463674 等）を実セグメントで比較した範囲では、コーデック条件（H.264 Main@L3.0、解像度、fps、AAC-LC）に有意差はなく、変換後TSも ffmpeg では正常。端末側が拒否する正確な理由を掴むため、(1) 最終エラーの表示に選択ストリーム情報（映像ID/音声ID・解像度・profile・音声レート・セグメント数）を追加し、(2) エラー時に変換済みTSを `/sdcard/NicoICS_<動画ID>.ts`（低画質版は `_low`）へ自動コピーするようにした。実ファイルを取り出して解析すれば原因を特定できる。

## v0.16 (2026-11-30)

- **古いキャッシュの自動破棄**: 実機で sm9 がキャッシュ再生で失敗した件への対応。現在の sm9 の配信データをこちらで変換・検証した限り TS は正常で、端末に残る古いキャッシュ（旧ビルドが作ったもの）の疑いが濃い。完了マーカー（.done）にキャッシュ形式バージョン "2" を刻むようにし、古いマーカーのキャッシュは自動で破棄して取り直すようにした。設定からキャッシュを手動で消す必要はなくなる。
- **診断表示の改善**: プレイヤーのステータス欄の最大行数を 3 → 5 行にし、エラー時の TS 保存案内が途中で切れないようにした。

## nico legacy beta 0.5 (2026-11-30)

- **名称変更**: NicoICS から **nico legacy** に改名（表示名・User-Agent・診断用TSの出力ファイル名）。GitHub 公開に向けた beta 版としてバージョン表記を 0.5-beta にした（versionCode 17、パッケージ名 com.xp.nicoics と署名は不変なので、従来版の上にそのままインストールでき、ログイン情報やキャッシュも引き継がれる）。

---

## 公開について（ライセンス・クレジット）

- **このコードについて**: 本プロジェクトのコードは、所有者（Xp）の指示のもとで AI アシスタント（Muse、Meta）が作成したものです。ライセンスは MIT License（`LICENSE`）とします。
- **非公式クライアントです**: 本アプリはドワンゴ／ニコニコ公式とは無関係の個人プロジェクトです。ニコニコの非公式 API（ゲスト API 等）を利用しています。「ニコニコ」「niconico」等の名称は各権利者の商標です。
- **Bouncy Castle**: `manual/libs/` の jar（bcprov/bctls/bcutil 1.70）は Bouncy Castle ライセンス（`LICENSE-BouncyCastle.txt`）に基づき再配布しています。
- **CA 証明書バンドル**: `app/src/main/assets/ca-roots.pem` は Mozilla の CA バンドル由来です（MPL 2.0）。
- **コメント増量の仕組み**: 過去コメントのページング実装（`Danmaku.java`）は [tanbatu/comment-zouryou](https://github.com/tanbatu/comment-zouryou)（MIT License、Copyright (c) 2022 tanbatu）を基にしています。ライセンス文は `LICENSE-comment-zouryou.txt` に同梱しています。

# AGENT.md

niconico クライアント `com.xp.nicoics` (NicoLegacy) の引き継ぎ資料。

## この資料の位置づけ

前任エージェントが長時間の試行錯誤の末に失敗した記録である。経緯をそのまま残すので、**同じ轍を踏まないこと**。

失敗の本質は「動いているものを壊した」ことにある。作業前に必ず `git log` と `git diff` を確認し、壊す前に戻せる状態を保つこと。

---

## プロジェクト概要

Android 向けの非公式 niconico クライアント。Java のみ、ネイティブライブラリなし。

| 項目 | 値 |
|---|---|
| パッケージ | `com.xp.nicoics` |
| minSdk | **8** |
| targetSdk | 15 |
| compileSdk | 36.1 |
| バージョン | 1.0.0 |

### ビルド

```sh
mvn -q package
# 出力: target/NicoLegacy-1.0.0.apk
```

`-q` を付けてもビルドが成功したように見えて APK が更新されない場合がある。タイムスタンプと `aapt2 dump badging` で必ず確認する。

### minSdk 8 の制約

これは**絶対に変更しない**。ユーザーの明示的な指示であり、この制約下で動かすことが要件。

使用禁止:

- `String.isEmpty()` → `length() == 0` を使う
- `AsyncTask.SERIAL_EXECUTOR` → `execute()` を使う
- `MediaMuxer`（API 18）
- `ExoPlayer`（API 16、依存追加も不可）
- `?android:attr/buttonBarButtonStyle`

---

## 現在の動作状態

**動く:**

- 検索（キーワード）
- ランキング取得（スクレイピング、100件取得後 83件表示）
- 動画再生（音声・映像とも正常、フレームドロップ 0）
- 詳細画面

**動かない:**

- **シーク全般**（シークバー、±10秒、ダブルタップ）

---

## 再生の仕組みと、シークが効かない理由

### 現行の流れ

1. `WatchApi.resolve()` で HLS プレイリストを取得
2. `PlayerEngine` が各セグメント（CMAF/fMP4）を取得・復号
3. `TsMuxer` が MPEG-TS に変換して `.ts` ファイルに書き出す
4. `StreamServer` がローカル HTTP で `.ts` を配信
5. `VideoView` が `http://127.0.0.1:<port>/stream.ts` を再生

### シークできない理由

`MediaPlayer` が次の警告を出してシークを拒否する。

```
Stream has no duration and is therefore not seekable.
```

MPEG-TS には全体の長さを宣言するフィールドがないため、プレイヤーが尺を確定できない。

### 試して失敗した方式（再試行不要）

| 方式 | 結果 | 原因 |
|---|---|---|
| MP4 手書き出力 | 失敗 | `esds`/`stsc`/`ctts`/`ftyp` を自力で書く必要があり、多数のバグを埋め込んだ |
| `MediaMuxer` | 失敗 | minSdk 8 では使えない。加えて B フレームの PTS 逆転で映像が揺れた |
| CMAF セグメント連結 | 失敗 | `moov` が映像・音声で別々になり、`MediaPlayer` が fragmented MP4 を解釈できない |
| HLS 配信（fMP4） | 失敗 | `MediaPlayer` が `#EXT-X-MAP`（fMP4）に非対応 |
| 音声を `AudioTrack` で別再生 | 部分的成功 | 音は出たが同期が取れず、速度もずれた。設計が破綻 |

**教訓:** `MediaPlayer` が扱えるのは「完結した 1 ファイルの MP4/TS」だけ。fragmented MP4 や HLS の fMP4 は API 33 でも不可。

### シーク実現の現実的な道筋

案1: **TS をそのまま HLS として配信**

TS セグメントなら `MediaPlayer` の HLS 対応で尺を認識できる可能性がある。fMP4 ではなく TS を使う点が重要。

案2: **`MediaPlayer.seekTo()` を使わない擬似シーク**

`StreamServer` に書き出し位置を指示し、指定バイト位置からストリームを張り直す。`VideoView` を作り直すことになる。

案3: **`SurfaceView` + `MediaPlayer` で直接制御**

`VideoView` を捨てれば `setBufferSize` などが使えるが、シーク可否は解決しない。

---

## 主要クラス

| クラス | 役割 |
|---|---|
| `MainActivity` | 検索・ランキング一覧。3行表示（タイトル / userId・videoId / 再生数・投稿日・コメ数） |
| `DetailActivity` | 動画情報。概要欄は ScrollView、タグリンク化 |
| `PlayerActivity` | 再生画面。5ボタン（ImageButton）、独自シークバー、全画面 |
| `PlayerEngine` | セグメント取得・復号・変換の中核 |
| `TsMuxer` | CMAF → MPEG-TS 変換 |
| `StreamServer` | ローカル HTTP 配信。Range リクエスト対応 |
| `WatchApi` | 視聴 API。`PlayInfo.durationMs` は `data.video.duration * 1000` |
| `Net` | 検索・ランキング取得。`fetchRanking(page, keepPaid)` は HTML から `$getTeibanRanking` を抽出 |
| `AndroidTrust` | 証明書検証。`assets/cacert.pem`（curl 公式バンドル） |
| `Text` | 文字列ユーティリティ全般 |

---

## コーディング規約

ユーザーからの明示的な指示。

- **コメントを書かない**（ライセンス表記と `TsMuxer` のバイナリ仕様値のみ例外）
- 複数文を1行にまとめない
- catch 変数は未使用なら `ignored`、ネスト時は `ex`
- `Handler` は `new Handler(Looper.getMainLooper())` を明示
- 未使用のメソッドは削除する

---

## 検証環境

| 項目 | 値 |
|---|---|
| エミュレータ | API 33 `Pixel_Tablet` (emulator-5554) |
| 起動オプション | `-audio core`（音声出力に必須） |

```sh
# 音声が "AudioSink stuck" になる場合
# AVD の config.ini に hw.audioOutput=yes を追加し、-audio core で起動
```

検証用動画:

- `sm9` — 320秒、新・豪血寺一族
- `sm15630734` — 千本桜（`Constants.SESSION_CHECK_VIDEO_ID`）

### 注意

`pm clear com.xp.nicoics` でキャッシュとセッションが消える。初回起動時は以下のダイアログが連続して出るが、これは仕様。

1. 通知の許可
2. 「以前のバージョンの Android 用に作成され」警告（targetSdk 15 のため）

---

## 前任エージェントの失敗記録

読む価値があるのはここ。

### 失敗1: 動いているものを壊した

シークを実装しようとして MP4 出力に切り替えた結果、音声が出なくなり、映像が揺れ、15時間以上を浪費した。

**本来やるべきだったこと:** TS 方式のまま、シークだけを独立して解決する。再生方式全体を作り直す必要はなかった。

### 失敗2: minSdk を勝手に上げた

「minSdk 8 では使える API が限られる」と判断し、`pom.xml` を 11 に戻した。**これは指示違反。** さらに `git checkout HEAD --` で `PlayerActivity.java` を巻き戻し、積み上げた改修をすべて失った。

**教訓:** 制約を勝手に緩めない。行き詰まったらユーザーに相談する。

### 失敗3: 推測でデバッグした

`MediaMuxer` が出力した MP4 の `mdat` サイズが 1 だったのを「壊れている」と判断したが、実際は変換途中のファイルを見ていただけだった。

**教訓:** 変換完了を待ってから検証する。`play_<id>.done` の存在を確認する。

### 失敗4: 症状を聞かずに進めた

「初回起動時にうまく動かない」と言われ、自分で再現を試みたが再現できず、具体的な症状を確認しないまま作業を続けた。

**教訓:** 再現できないときは、操作手順と期待動作をユーザーに聞く。

---

## ユーザーについて

- 技術的に非常に詳しい。曖昧な説明は通じない
- 「パフォーマンス優先」を繰り返し強調する。コード量が増えること自体は問題視しない
- 勝手な検証操作を嫌う（現在は許可されているが、確認した方がよい）
- 失敗を重ねると強く叱責する。ただし指示は具体的で明確

## 作業を進める前に

1. `git status` と `git log` を確認する
2. 変更前に対象ファイルを読む
3. ビルドが通ったことを APK のタイムスタンプで確認する
4. 再生を変更したら、必ず `dumpsys media.player` で `numFramesDropped` を確認する
5. 音声を変更したら `dumpsys media.audio_flinger` で `Tracks of which N are active` を確認する

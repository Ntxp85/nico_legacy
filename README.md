# nico legacy

古いAndroid端末でニコニコ動画を見るための非公式クライアントです。
手元の古い端末で検索と再生がしたくて作りました。純 Java で書いていて、ネイティブライブラリは使っていません。

## テスト環境

Android 4.0.4 (API 15) の実機で動作確認しています。
作りとしては Android 1.5 (API 3) から動くようにしていますが、1.5〜2.x 系は実機未確認です。

## できること

- キーワード検索（関連順・新着順・再生数順など）
- 動画情報の表示、ID や URL を直接開く
- アプリ内再生（配信が暗号化されているので、アプリ内で復号して MPEG-TS に変換し、標準プレイヤーで再生しています）
- コメントの弾幕表示（色・サイズ・ue / shita 対応）
- コメント増量（公式プレイヤーが読み込まない過去コメントを表示します。要ログイン）
- ログイン（パスワードではなく、ブラウザのセッションを取り込む方式です）
- 全画面再生、ダブルタップで 10 秒戻し / 10 秒送り
- TLS 1.2 / 1.3 対応（Bouncy Castle を内蔵しているので、古い端末でも今のサーバーに繋がります）

## ビルド方法

Gradle は使っていません。`manual/build-manual.sh` が aapt2 → javac → R8 → 署名まで一気にやります。

必要なもの:

- Linux（bash と zip）
- JDK 17 推奨（`-source 7` でコンパイルするので JDK 8〜21。22 以降は source 7 が無くなっていて使えません）
- Android SDK の build-tools 34.0.0 と platform android-34（`ANDROID_HOME` が無ければ `~/Android/Sdk` を見ます）
- 署名用の debug keystore（`~/.android/debug.keystore`、パスワードは Android 標準の `android`）

keystore が無い場合はこれで作れます。

```sh
keytool -genkey -v -keystore ~/.android/debug.keystore \
  -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
  -storepass android -keypass android -dname "CN=Android Debug,O=Android,C=US"
```

Bouncy Castle の jar は `manual/libs/` に入れてあります。

```sh
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64   # 必要なら
export ANDROID_HOME=$HOME/Android/Sdk                  # 必要なら
bash manual/build-manual.sh
```

終わるとプロジェクト直下に `NicoLegacy-0.5-beta.apk` ができます。

## 使用したライブラリ・コード

- **Bouncy Castle**（bcprov / bctls / bcutil 1.70）— TLS の実装に使っています。ライセンスは `LICENSE-BouncyCastle.txt` を見てください
- **comment-zouryou**（tanbatu、https://github.com/tanbatu/comment-zouryou）— コメント増量のページング実装（`Danmaku.java`）の基にしています。MIT License、Copyright (c) 2022 tanbatu。ライセンスは `LICENSE-comment-zouryou.txt` を見てください
- **Mozilla CA bundle** — `app/src/main/assets/ca-roots.pem`（MPL 2.0）

## お借りしたプロジェクト

https://github.com/tanbatu/comment-zouryou

## 作者

NtXp

このアプリは Muse のAIで作りました。
コードのライセンスは MIT です（`LICENSE`）。

## 注意

ドワンゴ / ニコニコ公式とは無関係の個人プロジェクトです。ニコニコの非公式 API を使っています。「ニコニコ」「niconico」などの名称は各権利者の商標です。

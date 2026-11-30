# NicoLegacy

古いAndroid端末でニコニコ動画を見るための非公式クライアントです。
手元の古い端末で検索と再生がしたくて作りました。純 Java で書いていて、ネイティブライブラリは使っていません。

> [!CAUTION]
> ドワンゴ / ニコニコ公式とは無関係の個人プロジェクトです。  
> ニコニコの非公式 API を使っています。  
> 「[ニコニコ](https://www.j-platpat.inpit.go.jp/c1801/TR/JP-2007-123345/40/ja)」「[niconico](https://www.j-platpat.inpit.go.jp/c1801/TR/JP-2015-076123/40/ja)」などの名称は各権利者の商標です。

## 動作環境

Android 4.0.4 (API 15) の実機で動作確認しています。  
動作環境としては Android 1.5 (API 3) から動作する設計ですが、1.5〜2.x は実機動作未確認です。

## 特徴

- キーワード検索（関連順・新着順・再生数順など）
- 動画情報の表示、ID や URL を直接開く
- アプリ内再生（配信が暗号化されているので、アプリ内で復号して MPEG-TS に変換し、標準プレイヤーで再生しています）
- コメントの弾幕表示（色・サイズ・ue / shita 対応）
- コメント増量（公式プレイヤーが読み込まない過去コメントを表示します。要ログイン）
- ログイン（パスワードではなく、ブラウザのセッションを取り込む方式です）
- 全画面再生、ダブルタップで 10 秒戻し / 10 秒送り
- TLS 1.2 / 1.3 対応（Bouncy Castle を内蔵しているので、古い端末でも今のサーバーに繋がります）

## ビルド方法

Maven でビルドします。

```sh
mvn package
```

APK 本体と、その SHA-256 ハッシュ値が、`target/` 直下に生成されます。  
`aapt2` -> `javac` -> `r8` -> `zipalign` -> 署名(`apksigner`) まで Maven が全て行います。

必要なもの：

- Maven 3.9.0 以降
- JDK 11 以降
- Android SDK の build-tools(`aapt2`, `zipalign`, `apksigner`) と platforms(`android.jar`)  
  - 既定値  
    build-tools: `36.1.0`  
    platforms: `36.1`
- 署名用の debug keystore（`~/.android/debug.keystore`）

Android SDK は、環境変数の `ANDROID_HOME`、無ければ OS ごとの既定値（Windows は `%LocalAppData%\\Android\\Sdk`、macOS は `~/Library/Android/sdk`、Linux は `~/Android/Sdk`）を参照します。

例：SDK情報をオーバーライドする場合
```sh
mvn package -Dandroid.sdk.dir=/path/to/sdk -Dandroid.sdk.buildTools=35.0.0 -Dandroid.sdk.api=35
```

規定のデバッグ用 keystore が無い場合は、下記のコマンドで作成できます。

```sh
keytool -genkey -v -keystore ~/.android/debug.keystore -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -storepass android -keypass android -dname "CN=Android Debug,O=Android,C=US"
```

パッケージ名、minSdk / targetSdk、versionCode / versionName は、[`pom.xml`](pom.xml) のプロパティで定義しています。

例：バージョン情報をオーバーライドする場合
```sh
mvn package -Dandroid.versionCode=18 -Dandroid.versionName=0.5.1-beta
```

## 使用したライブラリ・コード

- **Bouncy Castle**（bcprov / bctls / bcutil 1.70）  
  TLS の実装に使っています。
- **comment-zouryou**（tanbatu、https://github.com/tanbatu/comment-zouryou）  
  コメント増量のページング実装（`Danmaku.java`）の基にしています。  
  [MIT License: Copyright (c) 2022 tanbatu](https://github.com/tanbatu/comment-zouryou/blob/master/LICENSE)
- **Mozilla CA bundle**  
  [`app/src/main/assets/ca-roots.pem`](app/src/main/assets/ca-roots.pem)（MPL 2.0）

## 作者

[**Ntxp85**](https://github.com/Ntxp85)

このアプリは [**Muse** from Meta](https://muse.ai/) で作られました。  
プロジェクトのライセンスは [**MIT**](LICENSE) です。  
その他、[コントリビューションに依存](https://github.com/Ntxp85/nico_legacy/pulls?q=is%3Apr+state%3Aclosed+state%3Amerged)します。

# <img src="app/src/main/res/drawable/ic_launcher.png" height="32" href="#" alt="icon"> Nico Legacy

古いAndroid端末でニコニコ動画を見るための非公式クライアントです。

> [!CAUTION]
> ドワンゴ / ニコニコ公式とは無関係の個人プロジェクトです。  
> ニコニコの非公式 API を使っています。  
> 「[ニコニコ](https://www.j-platpat.inpit.go.jp/c1801/TR/JP-2007-123345/40/ja)」「[niconico](https://www.j-platpat.inpit.go.jp/c1801/TR/JP-2015-076123/40/ja)」などの名称は各権利者の商標です。

## 動作環境

対象レベルは Android 4.0.4 (API 15) で、実機で動作確認しています。  
最低レベルは Android 3.0 (API 11) ですが、動作未確認です。

## 特徴

- キーワード検索（関連順・新着順・再生数順など）
- 動画情報の表示
- ビデオ ID を直接開く
- アプリ内再生  
  配信が暗号化されているので、アプリ内で復号して MPEG-TS に変換し、標準プレイヤーで再生しています
- コメントの弾幕表示（色・サイズ・ue / shita 対応）
- コメント増量（要ログイン）
- ログイン（セッショントークン使用）
- 全画面再生、ダブルタップで 10 秒戻し / 10 秒送り

## トークンの取得方法

PC 版 Google Chrome の場合の例です。

1. <https://www.nicovideo.jp> へログイン
2. F12キー等で「DevTools（デベロッパー ツール）」を開く
3. 「アプリケーション」を選択
4. 「ストレージ」項の「Cookie」>「<https://www.nicovideo.jp>」を選択
5. 「名前」が「**user_session**」の列を選択し、「Cookie Value」をコピー

## トークンの設定方法

1. アプリを起動
2. 右上のメニューから「アカウント設定」
3. 貼り付けて「保存」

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

testkey で署名する場合は、次のコマンドでビルドしてください。

```sh
mvn package -Dandroid.signing.keystore="keystore/android.jks" -Dandroid.signing.alias=android -Dandroid.signing.storepass=android -Dandroid.signing.keypass=android
```

パッケージ名、minSdk / targetSdk、versionCode / versionName は、[`pom.xml`](pom.xml) のプロパティで定義しています。

例：バージョン情報をオーバーライドする場合
```sh
mvn package -Dandroid.versionCode=18 -Dandroid.versionName=0.5.1-beta
```

## 使用したライブラリ・コード

- [**Bouncy Castle**](https://github.com/bcgit/bc-java/tree/r1rv70)  
  TLS の実装に使用
- [**comment-zouryou**](https://github.com/tanbatu/comment-zouryou)  
  コメント増量のページング実装（[`Danmaku.java`](app/src/main/java/com/xp/nicoics/Danmaku.java)）の基盤  
  [MIT License: Copyright (c) 2022 tanbatu](https://github.com/tanbatu/comment-zouryou/blob/master/LICENSE)
- [**Extract CA Certs from Mozilla**](https://curl.se/docs/caextract.html)  
  [`app/src/main/assets/cacert.pem`](app/src/main/assets/cacert.pem)（MPL 2.0）

## 作者

[**Ntxp**](https://github.com/Ntxp85)

このアプリは [**Muse** from Meta](https://muse.ai/) 及び [**DeepSeek**](https://www.deepseek.com/) によって制作されました。  
プロジェクトのライセンスは [**MIT**](LICENSE) です。  
その他、[コントリビューションに依存](https://github.com/Ntxp85/nico_legacy/pulls?q=is%3Apr+state%3Aclosed+state%3Amerged)します。

# FFmpeg について（-ff バリアントのビルドに必要）

`manual/build-manual-ff.sh` で作る -ff バリアント（Android 2.x でソフトデコード再生する版）は、FFmpeg の共有ライブラリが別途必要です。**この zip には FFmpeg のバイナリは入っていません。**

## 必要なもの

- FFmpeg **3.4.8** のソース（https://ffmpeg.org/releases/ffmpeg-3.4.8.tar.xz、SHA-256 `09b9e4644e191a5e6c46b7293839297a7b6f5459fb8817d5255ff29c8ae307ae`）
- Android NDK **r10e**（gcc 4.9、sysroot は API 9）
- LGPL のみの最小構成: `--disable-gpl --disable-nonfree --disable-everything` から、demuxer `mov/mpegts/aac/mp3`、decoder `h264/aac/mp3/pcm_s16le`、protocol `file` のみ有効化。`--enable-shared --disable-symver`。
- ABI: `armeabi-v7a`（NEON 有効）/ `armeabi` / `x86` の 3 つをビルドし、`~/workspace/nico-legacy-ff/out/<abi>/`（x86 は `~/workspace/nico-legacy-ff/build/x86/`）に配置する。
- 詳細な configure オプションとビルド手順は `~/workspace/nico-legacy-ff/BUILD-LOG.md` を参照してください。

`build-manual-ff.sh` は上記のパスから `libavformat / libavcodec / libavutil / libswscale / libswresample` の 5 個だけを APK に取り込みます。

## FFmpeg が無い場合

`manual/build-manual.sh`（FFmpeg 不要の通常版）を使ってください。Android 4.0.4 の実機では標準プレイヤーでの再生が動きます。

# 送信するカメラ映像の出力サイズ指定と contain / cover に対応する

- Created: 2026-09-10
- Completed: 2026-12-09
- Branch: feature/add-camera-video-fit
- Polished: 2026-12-04

## 目的

送信するカメラ映像の出力サイズを指定し、カメラ映像をそのサイズへどのように収めるかを CSS の object-fit 相当の contain / cover で選べるようにする。利用者から、送信するカメラ映像のサイズと縦横比の扱いを指定したいという要望が挙がっている。カメラの取得サイズの縦横比と、アプリが送信したい映像の縦横比が一致しない場合に、切り取り (cover) と余白 (contain) の扱いを SDK 側で統一できるようにする。

## 現状

- `SoraMediaOption.SoraCameraConfig` で指定できるのは取得元 (`captureType`)、取得サイズ (`width` / `height`)、フレームレート、フロントカメラの優先、初期ハードミュートのみで、送信する映像の出力サイズや縦横比を指定する API は無い。
- `RTCComponentFactory.createVideoManager` は、利用者提供の `VideoCapturer` がある場合はその `VideoCapturer` と `SoraCameraConfig` を `RTCLocalVideoManager` に渡す。SDK 内部で生成する場合は `CameraCapturerFactory.create` で生成した `CameraVideoCapturer` と `SoraCameraConfig` を `RTCLocalVideoManager` に渡す。
- `RTCLocalVideoManager.initTrack` は `SurfaceTextureHelper` と `VideoSource` を生成し、`capturer.initialize(surfaceTextureHelper, appContext, source.capturerObserver)` でカメラのフレームを `VideoSource` へ直接渡す。`startCapture(width, height, fps)` は取得サイズを指定するだけで、送信フレームの変換は行わない。
- `VideoFrame.Buffer.cropAndScale(cropX, cropY, cropWidth, cropHeight, scaleWidth, scaleHeight)` が利用できる。`TextureBufferImpl.cropAndScale` は既存の transform matrix を合成した `TextureBufferImpl` を返すため、crop と scale 自体は I420 変換を伴わない。crop 矩形と scale サイズは回転前の buffer 座標系の値であり、`frame.rotation` は変更されない。
- `VideoFrame.Buffer.toI420()` は `TextureBuffer` の transform matrix を画素へ反映した I420 buffer を返すが、`frame.rotation` は反映しない。カメラフレームの transform matrix にはセンサーの向きやフロントカメラの mirror が含まれるため、表示向きの寸法は `frame.rotatedWidth` / `frame.rotatedHeight` で扱う。
- `VideoSource.adaptOutputFormat` は指定サイズへの縮小、縦横比に合わせた切り取り (cover 相当)、フレームレートに合わせた drop を行うが、拡大と contain の余白生成には対応していない。SDK からは呼ばれていない。
- `VideoSource.setVideoProcessor` は m156.8078.5.1 では `VideoProcessor` を設定でき、`VideoProcessor.setSink(VideoSink)` と `onFrameCaptured(VideoFrame)` を使ってフレームを置き換えた上で `VideoSource` へ戻せる。ただし設定できる processor は 1 つだけで、`VideoSource` の `adaptFrame` の後段で動くため、独自変換と既存の適応処理を自分で合成する必要がある。SDK からは使われていない。
- `VideoSource` の `capturerObserver` は、受け取ったフレームを `adaptFrame` で CPU / ネットワーク状況に応じて縮小・crop・drop してから native へ渡す。また `hardwareVideoEncoderResolutionAdjustment` の既定は `MULTIPLE_OF_16` であり、HW エンコーダーへ渡す前に 16 の倍数へクロップされる。
- pending の `0045-add-rotate-video-to-follow-device-orientation.md` で、回転に加えてサイズ指定や切り取りまで対応範囲に含めるかが未決のまま言及されている。
- 出力サイズの指定、contain / cover の変換、変換後のフレームを `VideoSource` へ渡す経路は現行実装に無い。

## 設計方針

### 設定 API

- `SoraMediaOption` に `SoraVideoFit` を追加する。`SoraVideoFit` は出力サイズ (`width` / `height`) とフィットモード (`FitMode.CONTAIN` / `FitMode.COVER`、既定は `COVER`) を持つ data class とする。
- `SoraCameraConfig` に `var videoFit: SoraVideoFit? = null` を追加する。既存の `data class` の primary constructor と `copy()` のシグネチャは変更しない。`copy()` に `videoFit` が含まれない点は KDoc に明記する。
- 出力サイズは `width` / `height` の両方が 2 以上の偶数の場合だけ有効とする。片方だけの指定、1 以下、奇数は未指定として扱い、変換しない。4:2:0 の色差が 2 画素単位であるため、奇数サイズは受け付けない。
- `videoFit` が未指定の場合、または出力サイズが無効な場合は、取得サイズをそのまま送信し、現状の挙動を変えない。
- 出力サイズは回転適用後の表示向きで指定する。`frame.rotation` が 90 / 270 の場合は、回転前の buffer 座標系の幅と高さが表示向きと入れ替わる。
- 出力サイズが取得サイズより大きい場合の拡大も許可する。画質は取得サイズに依存する。
- `videoFit` は接続開始時に解決して `RTCLocalVideoManager` に保持し、接続中に `SoraCameraConfig.videoFit` を変更しても反映しない。変更する場合は再接続を必要とする。
- 出力サイズはカメラの取得フォーマットの選択 (`SoraCameraConfig` の `width` / `height` と `startCapture`) には影響しない。`changeCaptureFormat` は取得サイズだけを変更し、`videoFit` の出力サイズは変更しない。変換は次のフレームから新しい取得サイズを使って再計算する。
- 変換はカメラ由来のフレームだけを対象とする。`VideoCapturer.isScreencast` が true の場合は変換しない。利用者提供の `VideoCapturer` に適用する場合は、`enableVideoUpstream(capturer, eglContext, cameraConfig)` に `cameraConfig` を渡し、その `videoFit` を指定する。`cameraConfig` が null の場合は変換しない。

### フレーム経路

- `RTCLocalVideoManager.initTrack` で `source.capturerObserver` を `CameraVideoFitCapturerObserver` でラップし、`capturer.initialize` へ渡す。`onCapturerStarted` / `onCapturerStopped` はそのまま転送し、`onFrameCaptured` で変換してから `VideoSource` の `CapturerObserver` へ渡す。`videoFit` が未指定または無効な場合はラップせず、従来どおり `source.capturerObserver` を渡す。
- `VideoSource.setVideoProcessor` は SDK 内部で使わない。理由は、`VideoProcessor` が 1 枠しかなく、将来の Media Processors や利用者提供の processor と競合すること、`VideoProcessor` を使う場合は `adaptFrame` の結果と独自変換を自分で合成する必要があることである。`CapturerObserver` のラップなら、変換後のフレームを従来どおり `VideoSource.adaptFrame` に通せる。
- 変換の計算と画素変換は internal な `CameraVideoFit` に切り出し、`CameraVideoFitCapturerObserver` は設定の解決、変換の呼び出し、失敗時のフォールバック、参照カウントの管理だけを担当する。
- 変換は capture thread 上で同期的に行う。contain の `toI420()` は GPU から CPU への読み戻しを伴うため、実装後に代表的な解像度で変換コストを測定する。`VideoSource` の `adaptFrame` で drop されるフレームも変換してしまう点は、測定結果が要件を満たさない場合に `VideoProcessor` の採用を再検討する。
- 入力フレームは wrapper が release しない。変換後の `VideoFrame` は下流へ渡した後に変換側で release する。`toI420()` や `I420Rotate` で生成した中間 buffer も使用後に release する。
- 変換に失敗した場合、または `toI420()` が null を返した場合は、生成済みの中間 buffer を release し、元のフレームをそのまま下流へ渡す。変換できないフレームを破棄しない。失敗は `SoraLogger.w` で英語のメッセージを出力する。同じ失敗が連続した場合のログ抑制は本 issue の対象外とする。
- `RTCLocalVideoManager.dispose` で変換用のリソースを解放する。

### cover

- 入力の表示サイズ (`frame.rotatedWidth` / `frame.rotatedHeight`) と出力サイズから、中央基準の切り取り矩形を計算する。
- `frame.buffer.cropAndScale` を使い、出力フレームの `rotatedWidth` / `rotatedHeight` が指定した出力サイズになるようにする。回転が 0 / 180 の場合は crop と scale の幅・高さをそのまま使い、90 / 270 の場合は buffer 座標系で幅と高さを入れ替える。中央基準なので crop の開始位置はどちらの座標系でも中央寄せになる。
- I420 buffer では crop の開始位置と幅・高さを 2 の倍数に丸め、色差の参照が 2 画素単位からずれないようにする。crop と scale の幅・高さは最低 2 画素とする。
- 変換後の `VideoFrame` には元の `rotation` とタイムスタンプを引き継ぐ。
- 中央基準の切り取りなので、フロントカメラの mirror は切り取り位置に影響しない。
- `cropAndScale` の呼び出しでは I420 変換を行わない。I420 buffer では `cropAndScaleI420` によるスケールを行う。
- `TextureBufferImpl.cropAndScale` は内部で `applyTransformMatrix` を使う。pending の `0042-investigate-avoid-i420-conversion-on-rotation.md` では、`applyTransformMatrix` で rotation を 0 にしようとした PoC が頓挫している。本 issue は rotation を変更せず中央 crop だけを行うため同じ設計ではないが、texture 経路は実機のカメラで送信できることを確認する。

### contain

- `frame.buffer.toI420()` で I420 を取得し、`frame.rotation` が 0 でない場合は `YuvHelper.I420Rotate` で `frame.rotation` の向きに合わせて表示向きへ回転する。`toI420()` が返す I420 は buffer の transform matrix を反映しているが、`frame.rotation` は反映していないため、この回転が必要である。
- 表示向きの入力サイズと出力サイズから、縦横比を保って収まるフィット矩形を計算する。フィット矩形の幅・高さと中央寄せの開始位置は 2 の倍数に丸める。フィット矩形が出力サイズを超えないようにし、幅・高さは最低 2 画素とする。
- 出力サイズの `JavaI420Buffer` を確保し、Y を 16、U / V を 128 で塗る。フィット矩形へスケールした映像を中央へコピーする。
- 変換後の `VideoFrame` は rotation 0 とし、元のタイムスタンプを引き継ぐ。表示向きへ回転済みの画素を出力するため、rotation を引き継がない。
- 出力バッファはフレームごとに allocate するか、release callback で再利用可能になったことを確認できる pool を使う。単一の出力バッファを複数フレームで使い回さない。`VideoFrame` は非同期に保持され得るため、前フレームが参照している画素を次のフレームで上書きしない。
- contain は I420 への変換を伴うため、性能要件によっては GPU 上での合成を別 issue で検討する。本 issue では正しさを優先し、CPU での合成を実装する。

### 適応と最終エンコードサイズ

- 本 issue の出力サイズは、変換直後に `VideoSource` へ渡すフレームのサイズを指す。`VideoSource` の `adaptFrame` と、既定の `hardwareVideoEncoderResolutionAdjustment = MULTIPLE_OF_16` により、最終的なエンコード解像度は指定サイズと異なり得る。例えば 1920x1080 は HW エンコーダーで 1920x1072 になる。
- 指定サイズの正確な検証は、変換直後のフレームまたは `VideoSink` で行う。受信側では、指定サイズ以下でアスペクト比・余白・切り取りが保たれることを確認する。
- 最終的なエンコード解像度を指定サイズに固定する必要がある場合は、`hardwareVideoEncoderResolutionAdjustment` を `NONE` にするか、出力サイズを 16 の倍数にする。これは本 issue の既定の挙動を変えない。

### 端末の向き

- Android のカメラフレームは `frame.rotation` が端末の向きに追随する。本 issue はその `rotation` を表示向きの計算に使うが、端末の向きの変化に合わせて出力サイズの縦横を自動で切り替える機能は対象外とする。
- 出力サイズは指定時点の表示向きを基準にする。端末を回転した場合は、入力の表示サイズと `rotation` が変わるため、同じ出力サイズに対して contain / cover の結果が変わり得る。

## テスト方針

- contain / cover の切り取り矩形、フィット矩形、出力サイズ、偶数丸めを計算するロジックを internal に切り出し、`sora-android-sdk/src/test` で既知の入力サイズと回転の値から検証する。`VideoFrame` や `JavaI420Buffer` を JVM の unit test で構築しない。モックやスタブは使用しない。
- 縦横比が一致する場合 (切り取り・余白が発生しない場合) と一致しない場合の両方で、切り取り矩形と出力サイズが期待どおりになることを検証する。入力が横長の場合と縦長の場合、contain の拡大ケースを含める。
- `rotation` が 0 / 90 / 180 / 270 のフレームで、cover の切り取り矩形と contain のフィット矩形、出力フレームの表示サイズが正しく計算されることを検証する。90 / 270 では buffer 座標系の幅・高さの入れ替えも検証する。
- 出力サイズの片方だけが指定された場合、1 以下、奇数の場合に変換しないことと、2 以上の偶数では変換することを検証する。
- `sora-android-sdk/src/androidTest` で、実 `JavaI420Buffer` と実 `VideoFrame` を使い、contain の出力サイズ、黒余白 (Y=16、U=V=128)、映像部分の画素、cover の切り取り結果、回転 0 / 90 / 180 / 270 の変換結果を検証する。モックやスタブは使用せず、新規テストでは `DummyVideoCapturer` を使わない。
- 複数フレームを連続して変換し、前のフレームが参照している画素が次のフレームで上書きされないこと、入力フレームと出力フレームの参照カウントが二重解放・リークにならないことを検証する。
- 実 `VideoSource` / `VideoTrack` / `VideoSink` を使い、`CapturerObserver` のラップを通ったフレームが `VideoSource` へ渡ることを検証する。`onCapturerStarted` / `onCapturerStopped` が転送されることも確認する。
- 出力サイズ未指定時と無効な出力サイズ指定時に、送信フレームのサイズと既存挙動が変わらないことを検証する。
- 実機のカメラで縦持ち・横持ち、フロント・リアの両方を確認し、送信側で指定サイズと余白・切り取りが意図どおりになることを確認する。受信側では見た目と統計情報を確認する。
- ハードミュートの stop / start、カメラ切り替え、`changeCaptureFormat` をまたいでも `videoFit` が維持されることを確認する。
- `capturer.isScreencast` が true の画面共有では変換されないことを確認する。
- 代表的な解像度 (640x480、1280x720、1920x1080) で contain / cover の変換コストを測定し、30fps で継続できることを確認する。測定結果が要件を満たさない場合は、GPU 合成または `VideoProcessor` の採用を別 issue とする。

## 完了条件

- `SoraCameraConfig.videoFit` でカメラ映像の出力サイズと contain / cover を指定できること。
- 出力サイズは両方が 2 以上の偶数のときだけ有効で、片方だけの指定、1 以下、奇数は未指定として変換されないこと。
- cover でカメラ映像が指定サイズいっぱいに拡大縮小され、はみ出した部分が切り取られたフレームが変換直後に生成されること。最終的なエンコード解像度は `VideoSource` の適応や `hardwareVideoEncoderResolutionAdjustment` でさらに小さくなり得る。
- contain でカメラ映像の全体が指定サイズ内に収まり、残りの領域が黒 (Y=16、U=V=128) で塗られたフレームが変換直後に生成されること。最終的なエンコード解像度は `VideoSource` の適応や `hardwareVideoEncoderResolutionAdjustment` でさらに小さくなり得る。
- 出力サイズを指定しない場合、送信フレームのサイズと既存 API の挙動が変わらないこと。
- ハードミュートの stop / start、カメラ切り替え、`changeCaptureFormat` をまたいでも指定した出力サイズとフィットモードが維持されること。
- 画面共有 (`VideoCapturer.isScreencast` が true) では変換されないこと。
- 公開 API の KDoc を追加すること。`SoraCameraConfig` の `copy()` に `videoFit` が含まれない点も明記すること。
- `README.md` の特徴と `skills/sora-android-sdk/SKILL.md` のカメラ設定の説明に出力サイズと contain / cover を追記すること。
- `CHANGES.md` に `[ADD]` として追加を記載すること。
- `./gradlew build`、`./gradlew :sora-android-sdk:assembleDebugAndroidTest`、androidTest が成功すること。
- 実機のカメラで縦持ち・横持ち、フロント・リアの送信を確認し、出力サイズと余白・切り取りが意図どおりになること。

## 変更対象ファイル

- `sora-android-sdk/src/main/kotlin/jp/shiguredo/sora/sdk/channel/option/SoraMediaOption.kt` (`SoraVideoFit` の追加、`SoraCameraConfig.videoFit` の追加)
- `sora-android-sdk/src/main/kotlin/jp/shiguredo/sora/sdk/channel/rtc/RTCLocalVideoManager.kt` (`CapturerObserver` のラップ、設定の解決、リソースの解放)
- `sora-android-sdk/src/main/kotlin/jp/shiguredo/sora/sdk/channel/rtc/CameraVideoFit.kt` (新規。切り取り矩形・フィット矩形の計算と画素変換)
- `sora-android-sdk/src/test/kotlin/jp/shiguredo/sora/sdk/` (切り取り矩形・フィット矩形・偶数丸めの unit test)
- `sora-android-sdk/src/androidTest/kotlin/jp/shiguredo/sora/sdk/` (実 `VideoFrame` を使った画素変換と `VideoSource` 経路の test)
- `README.md` (特徴の追記)
- `skills/sora-android-sdk/SKILL.md` (カメラ設定の追記)
- `CHANGES.md` (`[ADD]` の追記)

## 関連 issue

- `0045`: 端末の向きに追随して送信映像を Portrait / Landscape へ切り替えるかを扱う。0045 は回転に加えてサイズ指定・切り取りの要否も扱っている。本 issue はそのうち送信側カメラの出力サイズと contain / cover を具体化する。端末の向きの変化に合わせて出力サイズを自動で切り替える機能は対象外とする。`frame.rotation` は表示向きの計算に使う。0045 の解決を待たずに着手できる。
- `0043`: 映像加工の公開拡張ポイントをどうするかを扱う。本 issue は SDK 内部の `CapturerObserver` ラップだけを追加し、公開拡張ポイントは追加しない。`VideoSource.setVideoProcessor` も SDK 内部では使わないため、0043 の拡張ポイントの検討を妨げない。0043 の解決を待たずに着手できる。
- `0042`: `TextureBuffer` の Matrix 操作で端末の向きによる I420 変換を回避する調査。PoC が頓挫しており、Matrix の扱いと `applyTransformMatrix` の `scaledWidth` / `scaledHeight` に既知の課題がある。本 issue の cover は `cropAndScale` を使い、rotation を変更せず中央 crop だけを行うが、同じ `applyTransformMatrix` の経路を通るため、texture 経路の実機確認を行う。
- `0017`: video orientation RTP ヘッダ拡張が有効な場合の GPU 内回転を調査する。本 issue は `frame.rotation` を保持または表示向きへ変換するだけで、RTP ヘッダ拡張とピクセル回転の分岐は変更しない。実機確認で最終的な受信映像の向きを確認する。
- `0091`: 受信側のレターボックス表示を扱う。本 issue は送信側の映像加工を扱う。
- `0113`: 受信した `VideoFrame` のメタデータ表示を扱う。本 issue は送信側の映像加工を扱う。

## 解決方法

### 実装

- `SoraMediaOption.SoraVideoFit` と `SoraCameraConfig.videoFit` を追加し、出力サイズを回転適用後の表示向きで指定できるようにした。
- `CameraVideoFit` に contain / cover の変換計画と画素変換を実装し、`RTCLocalVideoManager` の `CapturerObserver` をラップして変換後のフレームを `VideoSource` へ渡すようにした。
- cover は `VideoFrame.Buffer.cropAndScale` を使い、contain は `toI420` / `I420Rotate` / `I420Scale` / 黒塗り / 中央コピーで実装した。
- `copyPlane` は `YuvConverter` が返す padded stride を正しく扱うよう、行ごとの `limit` と `position` の順序を修正した。
- 出力サイズ未指定、無効サイズ、画面共有の場合は従来の経路を維持した。
- `README.md`、`skills/sora-android-sdk/SKILL.md`、`CHANGES.md` を更新した。

### 検証

- `./gradlew build` が成功した。JVM unit test は 115 件中失敗 0、skip 2。
- `./gradlew :sora-android-sdk:assembleDebugAndroidTest` が成功した。
- Gradle Managed Device の `CameraVideoFitConversionTest` は 15 件すべて成功した。
- Pixel 7a の実機で以下を確認した。
  - `640x480` → `640x640` CONTAIN で上下の黒帯が表示されること
  - `720x1280` の contain / cover
  - 縦持ち / 横持ち、フロント / リアの 4 通り
  - ハードミュートの stop / start
  - `changeCaptureFormat` 後も `videoFit` が維持されること
  - 画面共有 (`VideoCapturer.isScreencast` が true) では変換されないこと
  - 640x480 / 1280x720 / 1920x1080 の contain / cover を 30fps で継続でき、dropped frame が出ないこと

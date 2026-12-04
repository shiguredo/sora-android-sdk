# sora-android-sdk-samples のボイスチャットにステレオ音声送信オプションを追加する

- Created: 2026-09-04
- Completed: 2026-12-04
- Branch: feature/add-stereo-audio-send-option-to-voice-chat
- Polished: 2026-11-30

## 目的

`sora-android-sdk-samples` のボイスチャットから、モノラル / ステレオを選択して音声を送信できるようにする。

SDK 本体の `SoraAudioOption.useStereoInput` は利用できるため、ボイスチャットの設定画面からステレオ音声送信を指定し、実際の接続で動作を確認できるようにする。本 issue はボイスチャットの設定追加に限定し、他のサンプル、SDK 本体の API 変更、受信音声の分析・再生は対象外とする。

## 現状

- SDK の `SoraAudioOption` には `audioSource` (既定: `MediaRecorder.AudioSource.VOICE_COMMUNICATION`) と `useStereoInput` (既定: `false`) があり、`RTCComponentFactory` が生成する標準 `JavaAudioDeviceModule` に反映される。`audioProcessingAutoGainControl` は上流音声の `MediaConstraints` に反映される。サンプル集が依存する SDK `2026.4.0` でも利用できる。
- `VideoChatRoomSetupActivity` と `SimulcastSetupActivity` には既に `モノラル` / `ステレオ` の選択項目があり、`AUDIO_STEREO` を経由して `SoraVideoChannel.audioStereo` に渡している。
- `VoiceChatRoomSetupActivity` と `VoiceChatRoomActivity` にはステレオ送信の選択項目と設定の受け渡しがない。
- `SoraAudioChannel` の `connect` はロールに応じた upstream / downstream と音声コーデック・音声ビットレートだけを設定しており、`SoraAudioOption` を構成していない。このため `useStereoInput`、ステレオ送信時の `audioSource`、自動ゲイン調整の切り替えを指定する経路がない。
- `activity_voice_chat_room_setup.xml` には、`signaling_selection` レイアウトを使った `audioStereoSelection` の項目がない。

## 設計方針

1. `VoiceChatRoomSetupActivity` に `モノラル` / `ステレオ` の選択項目を追加する。初期値はモノラルとする。
2. 選択値を `AUDIO_STEREO` として `VoiceChatRoomActivity` へ渡し、`VoiceChatRoomActivity` から `SoraAudioChannel` へ明示的に渡す。
3. `SoraAudioChannel` に `audioStereo: Boolean = false` を追加する。`connect` ではステレオの場合のみ `SoraAudioOption` を生成して `useStereoInput = true`、`audioProcessingAutoGainControl = false`、`audioSource = MediaRecorder.AudioSource.CAMCORDER` を設定し、`SoraMediaOption.audioOption` へ渡す。設定値は `SoraVideoChannel` の既存実装とそろえる。
4. Extra が未指定の場合や `モノラル` を選択した場合は `audioOption` を設定せず、SDK 既定値 (`useStereoInput = false`) のまま既存のボイスチャットの接続挙動を維持する。`audioOption` の設定はロールに依存させない。`RECVONLY` では `hasUpstream()` が false のため `enableAudioUpstream()` が呼ばれず、SDK は上り用の `AudioSource` / `AudioTrack` を生成しない。したがって `useStereoInput = true` を設定しても送信処理は発生しない。
5. スポットライト、RPC チャット、スクリーンキャストなど他のサンプルへの対応は本 issue に含めず、別の対応単位として扱う。
6. `VideoChatRoomActivity` はステレオ選択時に画面を landscape に固定するが、音声のみのボイスチャットでは実施しない。実機確認で左右マイクの不具合が生じた場合のみ、別途対応を検討する。

## 完了条件

- ボイスチャットの設定画面から、モノラル / ステレオを選択して接続を開始できること。
- ステレオを選択した場合、`SoraAudioChannel` が接続に利用する `SoraAudioOption` の `useStereoInput` が `true` になること。
- ステレオを選択した場合、`audioProcessingAutoGainControl = false` と `audioSource = MediaRecorder.AudioSource.CAMCORDER` が既存のステレオ送信実装と同じように設定されること。
- モノラルを選択した場合、および `AUDIO_STEREO` が未指定の場合は、`audioOption` を設定せず `useStereoInput = false` のまま既存挙動になること。
- `SENDRECV` / `SENDONLY` / `RECVONLY` の各ロールで接続設定が破綻しないこと。`RECVONLY` は `hasUpstream()` が false のため `enableAudioUpstream()` が呼ばれず、音声の送信処理が発生しないこと。
- ステレオ選択時の接続時設定サマリ (`SoraMediaChannel` タグ) で `audioSource = 5` (`MediaRecorder.AudioSource.CAMCORDER`) と `useStereoInput = true`、モノラル選択時は `audioSource = 7` (`MediaRecorder.AudioSource.VOICE_COMMUNICATION`) と `useStereoInput = false` を確認できること。`AUDIO_STEREO` 未指定時は `VoiceChatRoomActivity` が `audioOption` を設定しないため `useStereoInput = false` のままであることをコードで確認できること。ログは `adb logcat -s SoraMediaChannel` で取得でき、実機がなくてもエミュレータでログ確認に限り可能である。
- `./gradlew build` と `./gradlew ktlintCheck` が成功すること。テストを追加する場合もモックやスタブを使用しないこと。
- `sora-android-sdk-samples/CHANGES.md` の `## 2026.4` に `[ADD]` でボイスチャットのステレオ音声送信オプション追加を記載すること。

## テスト方針

- ステレオ入力に対応した実機で `SENDRECV` / `SENDONLY` / `RECVONLY` を接続し、ステレオ / モノラルの切り替えで接続が破綻しないことを確認する。
- ステレオ選択時に、受信側で左右 2 チャネルの音声が送信されていることを確認する。受信側はステレオ出力を有効にしたクライアントを使う。サンプル集内の `issues/0084` のステレオ音声受信分析画面が利用できる場合はそれを利用し、利用できない場合はステレオ出力を有効にした Sora DevTools で確認する。受信音声の分析・再生の実装は本 issue の対象外とする。
- 実機での確認結果は PR に記録する。

## 変更対象ファイル

- `sora-android-sdk-samples/samples/src/main/res/layout/activity_voice_chat_room_setup.xml`
- `sora-android-sdk-samples/samples/src/main/kotlin/jp/shiguredo/sora/sample/ui/VoiceChatRoomSetupActivity.kt`
- `sora-android-sdk-samples/samples/src/main/kotlin/jp/shiguredo/sora/sample/ui/VoiceChatRoomActivity.kt`
- `sora-android-sdk-samples/samples/src/main/kotlin/jp/shiguredo/sora/sample/facade/SoraAudioChannel.kt`
- `sora-android-sdk-samples/CHANGES.md`

## 解決方法

- `sora-android-sdk-samples` の PR #127 で対応し、`feature/2026.4` へマージした。
- `VoiceChatRoomSetupActivity` に「音声送信」の `モノラル` / `ステレオ` の選択項目を追加し、初期値をモノラルとした。選択値は `VoiceChatRoomActivity.EXTRA_AUDIO_STEREO` で `VoiceChatRoomActivity` へ渡す。
- `VoiceChatRoomActivity` は受け取った値を `SoraAudioChannel` の `audioStereo` へ渡す。`SoraAudioChannel.connect` はステレオの場合のみ `SoraAudioOption` を生成し、`useStereoInput = true`、`audioProcessingAutoGainControl = false`、`audioSource = MediaRecorder.AudioSource.CAMCORDER` を設定する。モノラルおよび extra 未指定の場合は `audioOption` を設定せず、SDK 既定値のまま既存挙動を維持する。
- `sora-android-sdk-samples/CHANGES.md` の `## 2026.4` に `[ADD]` を追記した。
- サンプル集の CI (`build`) は成功している。

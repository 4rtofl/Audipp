# キューを使う連続再生と Session の結合

[#83](https://github.com/4rtofl/Audipp/issues/83) は、`PlaybackService` を保存済みのキュー・[次曲探索](queue-orchestrator.md)・[チェックポイント](playback-checkpoint.md)につなぐ。FR-PLY-01〜04、NFR-REL-03、DD-PLY-03、DD-TEST-01 と TEST-PLY-01/02、TEST-RESTORE-01 のうち、Service とキューの結合を扱う。ギャップレス（次曲の先行 decode、encoder delay / padding の補償）は [#82](https://github.com/4rtofl/Audipp/issues/82) の範囲で、ここでは作らない。

## 再生の要求とキューの revision

`PlaybackConnection.playQueue(controller, queueId, entryId, queueRevision)` で、保存済みキューの項目を再生する。Service は DB からキューを読み、渡された revision がコミット済みの revision と一致し、項目がそのキューにある場合だけ開始する。一致しなければ `ERROR_INVALID_STATE` と `STALE_QUEUE_REVISION` を返す。照合に通るまでは、再生中の曲にも、進行中の準備や自然終了の前進にも手を触れない。照合を待つあいだに、後から届いた別の再生要求（照合に通ったもの）や Stop があれば、先の要求は取り消し（`INFO_CANCELLED`）にする。選択版の行がなければ `SOURCE_MISSING` を返す。読み取りに失敗した場合は `QUEUE_READ_FAILED` を返す。


[#223](https://github.com/4rtofl/Audipp/issues/223) では、ライブラリの選択をこの入口につなぐ。画面側が別 ID のキューを保存し、サービスはその revision と選択版を確かめてから既存の再生遷移を切り替える。エンジンを停止・リセットしてから新しい項目を準備するので、旧キューと新しいキューが同時に鳴ることはない。 [キューの保存と置き換え](queue-db-v2.md#ライブラリからの置き換え223)

既存の `playLocal(controller, entryId, variant)` はそのまま残す。キューを持たない 1 曲の再生で、チェックポイントを保存しない。次の項目がないため、自然終了はキューの末尾（`QueueEnded`）と同じく停止して IDLE にする（[#220](https://github.com/4rtofl/Audipp/issues/220)）。再生履歴の試行は、停止の前に自然終了として確定する。

`PlaybackSnapshot.queue` は、現在の再生が属するキューの ID と revision を示す。キューの再生では、曲の開始時、編集の反映時、停止後に値が入る。`playLocal` では `null` になる。

## 自然終了で次の項目へ進む

Player が `ENDED` になると、Service は同じ遷移のうちに一度だけ `QueueOrchestrator.advance(NATURAL_END)` を呼ぶ。探索ではキューの最新の順序・シャッフル・リピートを使う。

次の項目を再生するかどうかは、開始の直前の Player の再生要求で決める。前進を始める時点や探索中に一時停止していた場合（コントローラーや通知の一時停止、永続的な音声フォーカス喪失など）は、次の項目を一時停止で準備し、play を受けてから鳴らす。次の項目の解決中（`RESOLVING`）の一時停止は、通常の再生要求と同じく解決を取り消して IDLE にする。

結果の扱いは次のとおり。

| 結果 | Service の動作 |
| --- | --- |
| `Ready` | 開始の直前にキューの revision と項目をもう一度読み、一致すればその項目を開始する。一致しなければ停止して IDLE にする |
| `QueueEnded` | 停止して IDLE にする |
| `RequiresUserAction` / `TimedOut` | 該当の項目を現在項目にした ERROR を出し、先へ進まない |
| `QueueChanged` / `NoPlayableItem` | 停止して IDLE にする。古い候補は開始しない |
| `Cancelled` | Stop・別曲で遷移が変わっていれば何もしない。経路の revision だけが変わった場合は遷移が残るので、最新の文脈で一度だけ探し直し、それも取り消されたら停止して IDLE にする |

次の項目の開始は、旧項目を `stop` してから新しい項目を準備する。そのため、切り替えのあいだ一時的に IDLE が出る。#82 は、この切り替え（`PlaybackService.advanceQueue`）を先行準備に置き換える。

## 前の曲・次の曲（#229）

Now Playing、通知、ロック画面、メディアボタンの前後操作は、MediaSession の `COMMAND_SEEK_TO_PREVIOUS` / `COMMAND_SEEK_TO_NEXT` と、それぞれの `_MEDIA_ITEM` コマンドで受ける。Service が再生順と現在項目からコマンドの可否を更新する。未準備の復元済み IDLE、キューのない再生、曲の移動先を解決している間は前後とも無効。

- 前の曲を押したとき、現在位置が 3,000 ms を超えていれば曲の先頭へシークする。3,000 ms 以下なら、シャッフルを反映した再生順の一つ前へ移る。再生順の先頭では、リピート設定にかかわらず現在曲の先頭へ戻る。外部コントローラーからの `COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM` にも、同じ位置と先頭曲の規則を適用する。
- 次の曲は再生順の一つ先へ移る。全曲リピートでは最後から先頭へ移る。リピートなし・1 曲リピートでは最後の項目で無効。
- 移動先の解決中は現在曲を維持する。解決中の連打は追加の移動として受け付けず、Stop または受理済みの別曲選択は進行中の移動を取り消す。解決中にキューの revision が変わった場合は候補を破棄し、次の操作に新しい順序を使う。
- 移動先を開けなければ、その項目と理由を ERROR で示して止まる。一時停止中や解決中に一時停止された場合は、移動先を一時停止で準備する。出力の確認待ちは移動先にも引き継がれ、音を出さない。
- 先頭へのシークは同じ履歴試行の区間を閉じ、観測した位置をチェックポイントに保存する。出力確認待ちでも「前の曲」で現在曲の先頭に戻る場合は無音のまま位置を 0 ms に戻し、観測後にチェックポイントにも 0 ms を保存する。曲の切り替えは旧項目の履歴試行を確定し、新しい項目で再生を観測してから新しい試行を始める。チェックポイントは移動先の位置を観測して更新する。解決に失敗した場合は直前の確定済みチェックポイントが残る。

再生要求の照合中に前後操作を受理すると、照合中の選曲が取り消されることがある。キュー編集の反映中に同じキューの曲を再生すると、前後操作が次のキュー書き込みまで無効になることがある。このキュー編集時の制約は #86 のキュー編集画面で扱う。

## 編集・削除・停止

Service は現在のキューの revision を Room の Flow で監視する。revision が変わると、キューを読み直して次のことを行う。

- 現在の項目が残っていれば、`PlaybackSnapshot.queue` を新しい revision に更新し、位置を観測できていればその revision でチェックポイントを保存し直す（観測できていないときは、DAO が編集と同じトランザクションで移した再開位置がそのまま残る）
- 現在の項目が消えていれば、停止する。DAO が確認するのは保存済みチェックポイントの項目だけで、それが Player の現在項目より遅れることがあるためだ
- 明示停止の直前に取ったサンプルを保持している場合、その項目が残っていれば新しい revision で保存し直し、消えていれば破棄する

現在の項目を削除するときは、[キューの保存](queue-db-v2.md)の手順どおり、`StopRequired` を受けて Stop を送り、IDLE を確認してから `stoppedEntryId` を付けて再試行する。削除のあとに次の項目へは進まない。チェックポイントの書込みが `STALE_QUEUE` になった場合も、同じ読み直しを行う。

## チェックポイントの保存と復元

キューの再生では、次の時点で `PlaybackCheckpointJournal.saveConfirmed` に確定サンプルを渡す。位置を観測できていないサンプル（解決中、ERROR、シーク先を観測する前など）は渡さない。渡すと、保存済みの再開位置が null で上書きされるためだ。

- 新しい遷移（同じ項目の再開始を含む）の位置を初めて観測したとき
- 一時停止を観測したとき
- シークのあと、位置を観測したとき
- 明示停止の直前
- キューの編集を反映したとき

再生中の定期保存（5 秒ごと）は #62 の journal が行う。Service の終了時は保存しない。

Service の生成時に `restorePlaybackCheckpoint` を実行し、結果を IDLE の Snapshot として示す。このときの値は、現在項目、位置、キューの ID と revision である。復元だけでは再生を始めず、Player に項目も載せない。復元した状態で play を受けると、保存位置からその項目を開始する。アプリ内では復元した曲名と保存位置をミニプレイヤーに表示し、再生ボタンから play を送る。復元中に別の要求が届いた場合は、復元の結果を捨てる。

音源・権限の再検査に失敗した場合は、その理由を IDLE の Snapshot の `error` に入れる。項目と位置を返すか、キューだけを返すかは[チェックポイントの復元](playback-checkpoint.md)の区分に従う。

最後の書込みの結果は `adb shell dumpsys activity service com.audipp/com.audipp.playback.PlaybackService` の `checkpointWrite=` で確認できる。URI や曲名は出力しない。

## 実装提案

仕様にない次の詳細は、このPRでの実装案である。

- `PlaybackQueueRef(queueId, revision)` と `PlaybackSnapshot.queue`。`PLAY_QUEUE` の custom command と、引数 `queueId`・`entryId`（各 256 文字まで）・`queueRevision`（0 以上）
- 古い revision の拒否は `ErrorDomain.DATABASE` / `STALE_QUEUE_REVISION`（再試行可）とする。自然終了の探索中に revision が変わった場合（`QueueChanged`）は、探索をやり直さずに停止する。探索は短時間で、その間に編集が重なることはまれだと考えた
- 自動の次曲で再生できない項目は `UnplayableItemPolicy.ASK` で扱う。利用者の設定がまだないためで、[標準ローカル再生](local-playback-v1.md)の「自動スキップしない」に合わせた
- キューの最後まで再生したときは、チェックポイントを追加で保存しない。復元すると、最後に保存した位置（最後の曲の終わり近く）が戻る
- 再生主体が 1 つ（ローカル）だけなので、`PlaybackOwnerCoordinator` はまだ Service につないでいない。Provider やネットワークレンダラーを追加するときに接続する
- 自然終了の前進で一時停止を引き継ぐ方法は、前進を止めずに次の項目を一時停止で準備する形にした。止めた場合、終了済みの Player は play を受けても先へ進めないためだ
- 復元の失敗理由は新しい型を作らず、`PlaybackSnapshot.error` に入れる。phase は IDLE のままで、再生要求時に改めて検査する
- `PlaybackService.dump` に最後のチェックポイント書込みの結果を出す。端末試験が、書込みを試みて失敗したことを確かめるためにも使う

## 試験

| 試験 | 環境 | 確認範囲 |
| --- | --- | --- |
| `PlaybackQueueServiceTest` | Robolectric API 23 / 35、実 Room・MediaController・ContentProvider | 自然終了で次の項目、キューの末尾、古い revision・未知の項目の拒否（探索中・解決中を含む）、再生中の編集に沿った次曲、探索中の revision 変更による候補の破棄、探索中の一時停止と経路変更、一時停止中の末尾シーク、現在の項目の削除と停止（チェックポイントが遅れている場合を含む）、位置が不明な間の編集・停止で再開位置を保つこと、同じ項目の再開始、一時停止と停止の保存が `STALE_QUEUE` になった場合の再送、復元と失敗理由、保存失敗（SQLite trigger）で直前のコミットを保持、次の項目での権限の喪失、連続した再生要求、手動の前後移動と 3 秒の境界、手動移動の解決中の操作・編集、履歴と再開位置、出力確認待ち |
| `QueuePlaybackDeviceTest` | Android API 23 / 36 のエミュレーター。実 Service、MediaSession、アプリの Room、別プロセスの ContentProvider | 画面 OFF のまま次の項目が始まること、通知の一時停止・再生の action、現在の項目の削除、保存の失敗（書込みを試みて `STORAGE_ERROR` になること）、次の項目での権限の喪失、連続した再生要求、一時停止中の末尾シークで何も始まらないこと、通知の次曲 action、Android のメディア操作とメディアキーイベント |
| `QueueRestoreProcessDeathTest`（2 段階） | 同上。`-e restorePhase 1` と `2` の 2 回の instrumentation 実行 | 1 回目で一時停止点を保存したまま実行を終え、Android がアプリを終了コールバックなしで強制停止する。2 回目の新しいプロセスで、保存した項目・位置・revision を IDLE として示し、Player に項目を載せず、play で保存位置から再開すること |

結果と対象の commit は[試験結果](../traceability/results.json)に記録する。エミュレーターでの成功は、音声が出力に届いたことを示さない。

計装試験の fixture は試験 APK の通常の ContentProvider で、SAF の picker や DocumentsProvider の永続的な許可は通らない。API 36 ではシステムがメディアのブラウザサービスにバインドし続けるため、`stopService` では Service が破棄されなかった。このため、復元は instrumentation の終了に伴う強制停止をまたいで試した。通常の `connectedDebugAndroidTest` では、この 2 段階の試験はスキップされる。

`TEST-PLY-02`（ロック、通話、音声フォーカス、BT/USB 切断）は、この PR では実行していない。画面 OFF はエミュレーターで確かめたが、ロック画面の試験ではない。物理端末で画面 OFF のまま曲を切り替えるあいだ wake lock と foreground service が保たれるか、実音声の出力、DAC も未実施である。

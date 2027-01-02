# バッファ・プリバッファ・音量の要求と適用結果 v1（Issue #96）

対象は E04-12 の型と状態遷移。要求値は既存の `BufferSettings`、`VolumeSettings` を使う。新規要求の PCM 処理バッファは 40 / 80 / 160 ms（既定 80 ms）、プリバッファは 0 / 250 / 500 / 1000 ms（既定 250 ms）。既存プリセットでは未指定を引き続き `null` で保持する。

## 要求と適用結果

- デジタルゲインは −90〜0 dB の 0.5 dB 刻みで、ミュートは独立した値。Android の音量ステップ、機器音量、機器単位も独立したフィールドとし、相互換算しない。機器音量を指定する場合は値と単位の両方が必要。
- 適用結果はバッファと音量ごとに返す。`Applied` に入るのは適用後に取得した値。未取得は `Unknown` または項目ごとの `null` とし、要求値で補わない。機器音量の値と単位のいずれかが取得できなかった場合、その機器音量は不明になる。
- Android 標準 Media3 経路では、PCM 処理バッファとプリバッファの適用結果は `NotApplicable`（適用不可）。[PCM 処理 v1](native-pcm-v1.md) の native 処理は本番再生経路に接続されていない。

## 状態遷移

`AudioSettingsApplication` は安全確認済みの経路とバックエンドごとに所有スレッドで使う。`begin` は入力を検査し、成立した要求と応答照合用の `Applying` を返す。不正値は `Rejected(INVALID_VALUE)` となり、それまでの有効な設定を保持する。

呼出側は出力を閉じて一時停止し、drain または停止してから設定し、[経路変更と安全音量](output-route-v1.md#経路変更と安全音量issue-70) の確認後に `completeAfterSafetyCheck` へ観測値を渡す。応答は対象の `Applying` と照合する。要求の受付や OS への設定呼び出しだけでは、適用結果を確定しない。

| 事象 | 結果と復旧 |
|---|---|
| OS の拒否 | `Rejected(OS_REJECTED)`。旧設定があれば `RollbackRequired`、なければ `StopRequired`。 |
| 取消・タイムアウト | `Unknown(CANCELLED / TIMEOUT)`。同じ復旧判定を行う。 |
| 旧設定の復旧 | 呼出側が旧操作の停止、同じ経路での旧設定の復旧、安全音量を確認してから `completeRollback` に成功を渡す。復旧が確認できない場合は `StopRequired`。 |
| 切断・経路変更 | `invalidateRoute` で `Unknown(ROUTE_LOST)` と `StopRequired` に移り、旧設定と処理中の応答を失効させる。再接続時は経路の安全確認後に新しいインスタンスを使う。 |

処理中または復旧中に新規変更は受け付けない。`StopRequired` では呼出側が安全停止を行い、そのインスタンスでの変更受付を終了する。復旧要求や停止要求は、呼出側の処理完了の証拠として扱わない。

## 検証と後続作業

| 要求・設計・試験 | この変更で検査する範囲 |
|---|---|
| FR-DEV-03 → DD-AUD-04 / TEST-DEVICE-01 | バッファ要求の既定値と選択肢、不正値、標準経路の適用不可、OS 拒否、旧設定と遅延応答の扱い。 |
| FR-AUD-08 / FR-AUD-09 → DD-AUD-02 / TEST-AUD-03 | 音量の単位と未取得値、取消・タイムアウト・切断時の状態、復旧不能時の安全停止要求。 |

2026-12-02 の対象を絞ったホスト試験では、新規10件、既存の `OutputSafetyTest` 7件と `DeviceProfileContractTest` 3件が成功した。指定の一括検証では新規10件が再度成功したが、既存の Robolectric 23クラスが依存解決用ロックの書き込み制限で初期化に失敗した。Debug APK は生成された。Lint は未実行。結果と検証対象は[試験結果台帳](../traceability/results.json)を参照。

Service・PCM への接続、USB 転送バッファと endpoint からの適用値の算出、保存・画面への接続は対象外。API 23 / 36 計装、QLT-09 の転送・切断検証、QLT-13 の実出力音量・True Peak は実機未確認。

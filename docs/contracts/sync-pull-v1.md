# 同期pull v1

[Issue #80](https://github.com/4rtoflow/Audipp/issues/80) のサーバー実装提案。対応は FR-USE-03 / NFR-PRIV-02、DD-CLOUD-01/02、ADR-006、TEST-SYNC-01。

## HTTPとページ形式

`GET /v1/sync` は [業務API v1](backend-v1.md) のBearer認証で本人を解決する。`cloud_sync` が許可されている本人だけが取得できる。履歴payloadの取得には `history_sync` の許可も必要。削除世代と個別履歴のtombstoneは、履歴payloadの許可状態にかかわらず返す。いずれの応答にも `Cache-Control: no-store` を付ける。

cursorを省略すると完全同期を開始する。`cursor` を指定すると、途中ページの続き、または確定したsnapshotからの差分同期を返す。queryで受け付けるのは `cursor` 1個のみ。200の応答は `{"events":[…],"cursor":"…","has_more":true}`。`events` は `server_revision` 昇順で最大100件。`has_more: false` のページもcursorを返す。変更がない差分同期では `events` は空配列になる。

| `type` | 共通の `server_revision` に加えて返す項目 |
|---|---|
| `event` | [pushのイベント](sync-push-v1.md) と同じ `event_id` / `entity_type` / `entity_id` / `operation` / `base_revision` / `history_epoch` / `payload`。通常の削除では `operation: "delete"` と `payload: null` |
| `history_epoch` | `history_epoch`。全履歴削除後の世代。DBに世代の行がなければ、完全同期でもこのイベントは含めず、端末は初期世代0として扱う |
| `history_tombstone` | `entity_id`。個別に削除された固定履歴ID |

| HTTP | 意味と復旧 |
|---|---|
| 400 `invalid_request` | 未知query、重複、空文字、cursorの形式不正。入力を修正する |
| 401 `unauthorized` | 認証を回復する |
| 403 `forbidden` | 無効アカウント、別本人のcursor、クラウド同期の未許可。条件を確認し、認証更新だけで繰り返さない |
| 410 `cursor_expired` | 期限切れ、cursorの認証タグ不一致（改変・発行インスタンスの変更など）、またはsnapshotの失効。一時領域を破棄し、cursorを省略して完全同期を始める |
| 429 `try_later` | 同一APIインスタンスのpull受付枠が使用中。`Retry-After: 1` に従い、同じ入力cursorで再試行できる |
| 503 `temporarily_unavailable` | DB・認証鍵取得の一時障害。`Retry-After: 1` に従い、同じ入力cursorで再試行できる |

端末は `has_more: true` の応答を一時領域に保持し、そこで返されたcursorで次のページを要求する。最終ページも検査してから、受信内容と最終cursorを同じローカルトランザクションで確定する。再試行で同じ範囲を受け取った場合は、その試行のページを二重に取り込まない。途中中断では正本と確定cursorを維持し、同じページを再要求するか、確定cursorからやり直す。403で取得を継続できなければ途中のページを破棄する。

完全同期では、端末は受信した現在状態・削除・世代から同期済みデータを再構成する。未送信データは別に保持し、削除世代・tombstone・現在revisionに照らして再検査する。旧履歴の世代や固定IDを書き換えて再送すると削除記録の意味が失われるため、端末は生成時の値を使う。この端末処理は #115 の結合範囲。

## 保存とcursorのImplementation Proposal

- V002の `sync_events`、`history_epochs`、`history_tombstones` を使う。pushと履歴削除が排他ロックを取る本人行を、pullは共有ロックで取得する。snapshot初回に本人の3テーブルの最大revisionを確定し、後続ページはその上限と直前の位置で範囲を絞る。revisionの欠番は許容する。
- 1ページのpayload合計の提案上限は **512 KiB（524,288バイト）**。PostgreSQLの `jsonb` をテキスト化したpayloadのUTF-8バイト数を合算する。SQLのNULLと削除世代・tombstoneのメタデータは0バイトとして数える。次の行を加えると100件またはバイト上限を超える場合は、その行の手前で区切る。先頭1件が上限を超える場合はその1件だけを返す。cursorは最後に返した行まで進める。JDBCの取得単位は4行とし、候補のpayloadを一括取得する負荷を抑える。
- pullの受付はインスタンスごとに **4枠**を提案する。pushの受付枠と独立した `Semaphore` を使い、取得できなければDB処理を始める前に429を返す。pullだけで共用のDB実行8枠を使い切らないようにする。
- 完全同期の通常イベントは上限以下で本人・型・IDごとの最新行を返す。差分同期では、前回確定した上限より後のイベントを返す。両モードで消去済み履歴の受付行を除き、範囲内の個別tombstoneと現在の削除世代を返す。メタデータも100件の枠を使う。
- 通常の並行更新は次のsnapshotに回す。継続ページを読む前に履歴消去や同意の更新が入った場合は、そのsnapshotを失効させる。クラウド同期の許可が現在なければ403を返す。最終ページのDB読み取り後に確定した削除は、次の差分に含める。履歴同意が確定後に変わった場合は、取得可能な履歴集合を作り直すため410を返す。
- cursorはサーバーが生成するAES-256-GCMの暗号文をパディングなしのbase64urlで返す。本人、ページ位置、snapshot上限、完全同期フラグ、有効期限を認証付きで暗号化する。最終cursorの確定位置はsnapshot上限。nonceは毎回ランダムな96 bit、タグは128 bit。途中cursorは同じsnapshotで期限を共有し、最終cursorは発行時から新たに有効期限を持つ。提案値はどちらも24時間（UTC秒、期限到達で410）。クライアントはcursorを不透明な文字列として扱い、queryをログに残さない。
- 鍵はAPIインスタンス起動時に生成してメモリに保持する。追加の設定値や配備用の秘密は不要。現在の提案は単一APIインスタンス向けで、再起動後や別インスタンスへ渡ったcursorは410となる。インスタンスをまたいで継続する運用は鍵の管理方式を別途決める。
- cursorの期限や端末の状態を理由とするtombstone・削除世代の掃除は導入しない。V002が持つ個別削除記録と現在の世代を保持する。pullの所有権は本人単位。端末の個別失効、公開削除API、バックアップからの復旧と削除記録の再適用は、後続の認証・削除の結合で扱う。

完全同期では、置き換え済みの行が極端に続くと、ページを返すための走査が増え、DBタイムアウトに達し得る。pullは本人解決時の排他的アドバイザリロックと本人行の共有ロックをトランザクション中に保持するため、同じ本人のリクエストや履歴削除との間でロック待ちが発生し得る。

## 回帰試験と追跡

| 要求 / 試験 | `SyncPushTest.kt` に追加した観測項目 |
|---|---|
| FR-USE-03 / DD-CLOUD-01 / TEST-SYNC-01 | 認証と同意、本人間の分離、他本人cursor、改変、期限境界、query拒否、100件とUTF-8のバイト境界、単一巨大イベント、受付枠使用中の429と復旧、ページ間更新と次snapshot、DBロックtimeoutと同じcursorでの復旧 |
| NFR-PRIV-02 / DD-CLOUD-02 / TEST-SYNC-01 | ページ中の個別・全履歴消去で410、完全同期の個別tombstone・削除世代・通常削除・現世代履歴、旧世代と削除済みIDのpush拒否、同意撤回時の履歴非返却と再許可後の再取得 |

実行と対象commitの記録は一時PostgreSQLで `./gradlew -p server test installDist distTar` を実行した後に行う。現時点では未実行。端末の途中中断・ローカル確定と未送信データの保持、端末個別失効、運用環境での復旧は未検証。音声・DAC試験はこのサーバー契約では対象外。

# MPD の操作・idle 監視・queue 再同期（Issue #108）

FR-NET-02・FR-NET-03 → DD-NET-01・DD-NET-03 → TEST-NET-01・TEST-QUEUE-01 のうち、MPD の TCP 接続、機能判定、操作と idle の分離、外部 queue 変更の検出を対象にする。[Issue #108](https://github.com/4rtoflow/Audipp/issues/108)。型は [LAN Library / Renderer契約](network-v1.md)（#49）の `RendererAdapter` / `NetworkRendererClient`、停止確認と取消は [再生主体の切替](playback-owner.md)（#61）に従う。UI は #123。

## 接続と機能判定

- 利用者が指定した `mpd://host[:port]`（既定 6600）の1台だけを対象にする。`MpdRendererAdapter` は構築時の `RendererDevice`（ID と endpoint）と一致しない `connect` / `disconnect` を接続前に拒否し、別の endpoint へ接続しない。探索はなく、`discover` は指定済みの1台を返す。
- 接続応答は `OK MPD <x.y.z>` だけを MPD として受け入れる。それ以外は `INVALID_RESPONSE` で切断する。機能は `commands` の応答で判定し、プロトコル版では判定しない（`commands` は権限で絞られるため、権限のない操作は無効になる）。

| `RendererAction` | 必要な MPD コマンド |
|---|---|
| PLAY / PAUSE / STOP | `play` / `pause` / `stop` |
| SEEK / SET_VOLUME | `seekcur` / `setvol` |
| SET_RESOURCE | `clear` + `addid` + `status` |

`status` があれば `canObserveState`。`idle` / `playlistinfo` が無ければ、queue の監視・取込みは `UNSUPPORTED` を返す。`commands` 取得前は何も有効にしない。アダプターも送信前に同じ表で検査し、無い場合は送らない。
- `remoteVolume`（0〜1）は `setvol` の整数（0〜100、四捨五入）にする。MPD 側の mixer 有無と実音量は未確認。
- `SET_RESOURCE` は MPD の queue を `clear` → `addid <uri>` に置き換える（再生は `PLAY` で別に指示する）。1つの command list で送り、list 内の `status` で置換後の版を得る。MPD の command list は transaction ではないため、`addid` の拒否時は `clear` 済みの空 queue が残り、次の観測で外部変更と同じく再同期扱いになる。

## 操作と idle の分離

- 制御用接続（`status`・操作・queue 取得）と idle 用接続は別の TCP 接続。1接続に1リクエストだけ送る。取消・timeout・応答の形式違反では、その接続を閉じる（残った応答が次の応答に取り違えられるため）。閉じた後は `OFFLINE` を返し、アダプターは自動で再接続しない。再接続は所有者の `connect()` だけ。接続の途中で `disconnect` または新しい `connect` が行われた場合、先行した `connect` は `STALE_RESPONSE` になり、その接続は登録せず閉じる。`MpdRendererSession` は再試行しない（1回だけ試行する）。閉じた接続での再試行は本来の失敗（`TIMEOUT` など）を `OFFLINE` に置き換えるだけのため、再試行は所有者が `connect()` し直して行う。
- `MpdRendererSession.watch()` は「idle 用接続を開く → `status` で観測 → idle で変化待ち」を繰り返す。MPD は接続を作った時点から、idle 待ちでない間の変化も溜めて次の `idle` で通知する（[MPD protocol](https://mpd.readthedocs.io/en/stable/protocol.html) の `idle`）。接続を開いた後に観測する順にすることで、観測から idle 開始までの隙間の変化を取りこぼさない。idle の待ち時間は操作 timeout と同じで、待ち時間内に変化が無い（変化待ちの `TIMEOUT`）場合だけ、待機用の接続を閉じ、次の周回で新しく開く。idle 用接続を開く処理と観測の `TIMEOUT` は無応答であり、再試行せず接続の喪失とする。切断・権限・非対応・出力先変更などの失敗でも `watch()` が終了する。制御用・idle 用のどちらかの接続を失った（`OFFLINE` / `TIMEOUT` / `IO` / `INVALID_RESPONSE`）ときは、idle だけが切れた場合も含めて接続全体を切り離し、`state` を `OFFLINE` にする（idle なしでは変化を追えず、失敗した要求は制御用接続を閉じているため）。`watch()` を動かしていないときの `readQueue()` の同じ失敗も同様に扱い、古い再生状態を残さない。喪失は、その要求を始めた接続にだけ反映し、後から始めた `connect()` の接続には影響させない。再接続は所有者の `connect()` で、その後は再同期を要求する。`watch()` はどの経路で終了しても idle 用 socket を閉じる。呼出側が必要な間だけ起動し、取消すれば idle 用 socket を閉じる。
- 操作の受理（`ACKNOWLEDGED`）は MPD が `OK` を返した事実だけ。再生状態は操作後の `status` で別に観測する。応答を受け取れない操作は `TIMEOUT` / `OFFLINE` の失敗で、`UNCONFIRMED`。自動で再送せず、成功とみなさない。MPD の `ACK` は、権限（3・4）→ `AUTH_REQUIRED`、未知のコマンド（5）→ `UNSUPPORTED`、存在しない対象（50）→ `MISSING`、その他 → `INVALID_INPUT` とする。

## queue の再同期

- アダプターは「その接続で Audipp が最後に読んだ、または自分で書いた playlist version」を基準にする。`status` の `playlist` が基準と違えば、他のクライアントによる変更とみなし `requiresQueueResync` を立てる。基準が無い（まだ queue を読んでいない）間も立てる。基準は新しい接続では持ち越さない。playlist version は MPD の1回の起動の中でだけ比較でき、再起動で振り直されて同じ番号に戻りうるため、再接続の後は版が同じでも必ず再同期を要求する。版は応答の到着順に、次の要求を送る前に取り込む。古い `readQueue` の結果が、先に観測した外部変更を取り消すことはない。
- `RendererObservation.queueVersion` は MPD では使わない。Audipp 自身の書込みと外部変更を #49 の版の比較では区別できないため、アダプターが基準と照合し、`MpdRendererSession` が `requiresQueueResync` を設定・解除する。
- `readQueue()` は `status` と `playlistinfo 0:1000` を1つの command list で取得し、版・件数・位置・ID・現在の `songid`（queue 内に存在するか）を照合してから、その版を新しい基準にして `requiresQueueResync` を解除する。1,000件を超える queue は `DIRECTORY_LIMIT_EXCEEDED`。Audipp の順序を MPD へ自動で書き戻さない。
- 再生中の `songid` と Audipp の曲（`SourceId`）の対応付けは行わない。MPD の queue ID と Audipp の ID は別の所有権であり、対応付けと取込み後の queue 表示は #123 / #83 の範囲。

## 入力と応答の制限

- コマンドは固定名と、常に二重引用符で囲んだ引数だけで組み立てる。`"` と `\` はエスケープする。制御文字（改行・NUL を含む）、不正な UTF-8、8,192バイトを超える行は符号化せず `INVALID_INPUT` で拒否し、何も送らない。任意のコマンド文字列は受け取らない。
- 応答は1行8,192バイト、100,000行、約4 MiB まで。UTF-8 として不正な行、`key: value` でない行は `INVALID_RESPONSE` で、接続を閉じる。
- パスワードは接続時の `password` だけに使う。`ByteArray` のまま専用の buffer に符号化し、送信後に消去する（`String` を作らない）。idle 用接続を開くときも、`NetworkCredentials` の callback 内で受け取った値を使う。保持・ログ出力しない。

## 検証と未実施

`FakeMpdServer`（JVM の loopback ソケットで MPD の引用規則と `commands` を再現する）で、成功・`ACK` 拒否・timeout・切断・外部 queue 変更・取消を試験する（`MpdRendererTest`）。結果は[検証台帳](../traceability/results.json)に記録する。

未実施: 実際の MPD（mpd 本体、BubbleUPnP 等）との相互運用、Android の LAN 権限・ネットワーク選択、Galaxy / FiiO 実機、音声出力。idle が待機外の変化を溜める挙動は公式資料に基づく Fake の再現で、実サーバーでは未確認。Fake の結果を実機・実サーバーの成功として扱わない。MPD にはサーバーを識別する情報がなく、利用者が指定した endpoint の ID が別の機器に付け替わった場合（DHCP の再割当て等）は検出できない。LAN 画面・接続設定は #123、Service 連続再生への接続は #83。

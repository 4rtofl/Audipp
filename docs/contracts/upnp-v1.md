# UPnP の探索・制御基盤（Issue #75）

FR-NET-02・NFR-SEC-01 → DD-NET-01・DD-NET-03 → TEST-NET-01・TEST-SEC-01 のうち、SSDP、機器・サービス定義、SOAP、権限拒否からの再試行を対象にする。[Issue #75](https://github.com/4rtoflow/Audipp/issues/75)

## 操作と境界

- 「設定 → UPnP 出力」で Wi-Fi または有線 LAN を一つ選ぶ。「機器を探す」で、選択した Android `Network` にソケットを束縛して IPv4 の SSDP M-SEARCH を送る。探索は最大10秒・最大1,000件。同一 UDN の応答を重複排除し、応答送信元と一致する数値アドレスの LOCATION だけを候補にする。応答では ST・USN・LOCATION・CACHE-CONTROL を検査する。探索後は最大1秒、候補の説明から機器名を取得する。取得できた機器名または接続先に UDN の末尾を添えて表示する。一覧でこの表示が重複する候補には UDN 全体を表示する。
- 手動指定は機器説明の HTTP URL またはホスト（任意のポートとパスを含む）を受け付ける。ホストのみなら HTTP のルートを取得する。機器によっては説明 URL のパスが必要になる。ホスト名は選択した `Network` で解決する。HTTP は、選択した LAN のサブネットに直接属するプライベート IPv4、IPv4 リンクローカル、または IPv6 ULA の一つに固定する。選択をやり直したら候補も取得し直す。
- 機器説明の UDN と種類を照合する。同じ種類の上位版を受け入れ、手動指定では対象種類の埋め込み機器も選べる。URLBase・SCPDURL・controlURL は説明 URL と同じ HTTP オリジンに限定する。controlURL ではクエリ付き URL を受け付ける。他の URL ではクエリを拒否し、すべての URL でリダイレクト、別ポート、userinfo・フラグメントを拒否する。これは認証を伴わない LAN 内 HTTP 用の実装で、他のアプリ通信の cleartext 設定は変更しない。UDN の照合は機器の真正性を証明するものではない。
- 機器説明・SCPD・SOAP および SOAP に内包された一覧 XML では DTD と外部実体を無効にする。単一 XML は2 MiB、深さ32、同階層の子1,000件、文書全体65,536要素まで。SOAP は SCPD で宣言された action・引数と応答の名前空間を照合する。
- 出力の状態には #49 の `RendererAdapter`・`NetworkRendererClient` を使う。宣言された `GetTransportInfo` が使える接続だけを2秒間隔でポーリングし、SOAP 操作後も状態を取得する。取得時の機器の申告を表示し、未取得と失敗を区別する。切断、別ネットワークの選択、画面離脱、バックグラウンド移行で通信を取り消す。常時探索、GENA 購読、端末音源配信用の HTTP リスナーは起動しない。
- Wi-Fi のマルチキャストロックは探索中だけ取得する。Android 16 でソケットの EPERM または EACCES を観測した場合に限り、画面から近くのデバイス権限を再要求できる。タイムアウトと一般的な I/O エラーでは、通信の再試行を案内する。Android 17 向けの targetSdk 引き上げに伴う権限切り替えは今後の範囲。[Android の LAN アクセス権限](https://developer.android.com/privacy-and-security/local-network-permission)

## 実装上の選択と後続作業

HTTP は依存を追加せず、選択ネットワーク・固定アドレスに束縛した短命ソケットで扱う。接続と読込の無通信上限は各3秒、操作全体は既存の `NetworkCalls` で制限する。取消でソケットを閉じる。OS の同期 DNS 解決は worker で実行し、取消後の結果を採用しない。探索候補の有効期限は SSDP の max-age（上限30分）、手動候補は5分とした。接続開始時に候補の期限を検査し、機器説明を再取得して接続できた時点と、その後に SOAP が成功するたびに、接続の有効期限を同じ期間だけ延長する。期限が切れたら探索または手動指定からやり直す。SSDP のマルチキャストは IPv4 に限る。

既存設定の下に探索・接続確認画面を置き、共通画面コンテナ、テーマ、エラー色、タッチ領域を使う。ネットワーク選択と手動入力は画面内の状態で、機器や URL を保存・同期しない。対象を操作できるかは機器定義の取得結果から判断する。ContentDirectory のページングと音源解決は #105、AVTransport / RenderingControl の再生操作と音量は #106、OpenHome Playlist / Volume の操作は #107 が担当する。

検証対象・結果・未実施ケースは[検証台帳](../traceability/results.json)に記録する。画面とエミュレーターでの確認手順は[検証記録](../evidence/issue-75/README.md)を参照。

## ContentDirectory の参照と端末用音源（Issue #105）

FR-NET-01・FR-NET-02 → DD-NET-01・DD-NET-03 → TEST-NET-01 のうち、[ContentDirectory:1](https://upnp.org/specs/av/UPnP-av-ContentDirectory-v1-Service.pdf) による一覧参照、媒体の同一性確認、端末用の再生計画と読出しを対象とする。

- 選択した LAN を使う `UpnpControlPoint` で MediaServer を探索または手動指定し、機器と SCPD を取得する。`UpnpLibrary` は ContentDirectory:1 の `Browse` が必要な入出力を宣言していることを検査し、共通の `NetworkLibraryClient` を提供する。
- `BrowseDirectChildren` は最大100件ずつ要求し、サーバーの `NumberReturned` だけ `StartingIndex` を進める。共通契約の `offset` と `limit` はディレクトリまたは音源に絞った後の件数を表す。1回の一覧要求内で `TotalMatches` と `UpdateID` を照合し、完了するまで部分結果を返さない。途中失敗時の自動再試行は同じ機器の先頭からやり直す。応答が示す残件があるのに進まない場合、件数・親ID・重複IDが不整合な場合、壊れた DIDL は `INVALID_RESPONSE`、ページ間の版や総件数の変化は `STALE_RESPONSE` を返す。
- DIDL が申告する音声 MIME、サンプルレート、ビット深度、チャンネル数、再生時間を共通音源へ渡す。URL と形式の条件を満たす最初の候補を採用し、候補がある音源を `PLAYABLE`、候補がない音源を `UNSUPPORTED` とする。コーデックの復号可否は再生側で確認する。音源 ID は機器とオブジェクトに紐付け、Variant ID には選んだ媒体の情報を含めて、一覧更新後も旧選択を検出する。
- 端末用計画の解決時と読出し開始時に `BrowseMetadata` で対象を照合する。媒体の変更は `STALE_RESPONSE`、オブジェクトや媒体の消失は `MISSING`。解決時は選択 LAN の固定アドレスに HTTP GET を送り、先頭データを受信できた場合だけ端末用の `DeviceResource` を発行する。HTTP 401・403 や SOAP の認証要求は `AUTH_REQUIRED`。既存の LAN 許可の失効、接続喪失、応答期限はそれぞれ理由を返す。
- 音源は同じオリジンの匿名 HTTP に限り、userinfo、クエリ、フラグメント、別ホスト・別ポート、リダイレクト、保護付きリソース、プレイリストを拒否する。SMB/SAF などの URI を HTTP へ変換する処理は持たない。音源 URI と HTTP 応答の識別情報はアダプター内に保持する。共通音源にはハッシュ ID を使い、端末内ハンドルは計画とともに渡す。外部 Renderer 用の計画は `UNSUPPORTED`。
- 読出しは先頭からの順次 GET とし、受信時に得られた ETag・Last-Modified・長さを再取得した応答と照合する。ネットワーク切断や権限喪失を含む失敗後はハンドルを破棄し、呼出側は受領済みの部分データを破棄して再解決する。データを渡し始めた GET は自動再試行しない。サーバーの媒体記述や HTTP 識別情報が変わらない同サイズの差し替えは検出できない。シークは未対応。

実装上の提案は、1回あたりの一覧走査上限を20,000オブジェクト、機器ごとの一時キャッシュをディレクトリ・音源各4,096件と再生ハンドル128件とすること。走査上限に達した場合は `DIRECTORY_LIMIT_EXCEEDED`、一時情報を失った場合は `REFRESH_REQUIRED` を返す。個別の一覧要求をまたぐスナップショットは保持しない。画面・Serviceからの利用と音声出力は後続の統合範囲。実機未確認、実サーバー未確認。用途許可と試験ファミリー全体の結果は、個別のホスト試験と別に扱う。

### 2026年12月2日の検証

基点 `74706d9cfbaa78c0fe43042c82ea83950832c2b0` に Issue #105 の差分を重ねた作業ツリーで検証した。実装コミットの SHA は司令塔のコミット後に台帳へ追記する。

指定の排他ラッパーで `--offline :app:testDebugUnitTest` に UPnP 一式・`NetworkContractTest`・`SourceResolverTest` のフィルターを指定し、75件成功した。最初の実行では Robolectric が読み取り専用のホームディレクトリにロックを作成できず、既存の `AndroidUpnpNetworkTest` が初期化に失敗した。再実行では取得済みの SDK jar を作業ツリー内の一時ディレクトリから参照し、Robolectric もオフラインにした。

固定 DIDL と障害注入で、1,205件の混在一覧、途中切断と再取得、壊れた DIDL、媒体の変更・消失、取消後の応答、古い再生遷移、資格要求、SMB/SAF URI の拒否を確認した。共通 `SourceResolver` で端末用計画を作り、固定応答とループバック HTTP で順次読出しを検証した。試験結果は[検証台帳](../traceability/results.json)に記録する。

同じオフライン設定で、引き渡しコマンド `--offline :app:assembleDebug :app:testDebugUnitTest :app:lintDebug` が成功した。Debug APK を組み立て、JVM 試験は636件成功、失敗0件、Samba fixture 未指定で1件スキップ。Lint はエラー0件、警告6件。

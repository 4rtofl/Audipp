# 設定・ヘルプ・データの扱い・ライセンス v1

[Issue #87](https://github.com/4rtoflow/Audipp/issues/87) の FR-UI-04・FR-UI-05・NFR-UX-01 → DD-UI・DD-UI-03 → TEST-UI-01 のうち、設定の区分と情報の閲覧を扱う。

## 設定からの遷移

通常設定には「外観」「ヘルプ」「データの扱い」「ライセンス」、高度な設定には「UPnP 出力」を置く。Android の戻る操作とトップバーの「戻る」は、どの項目からも設定へ戻る。設定を閉じると呼出元のタブに戻る。ミニプレイヤーから Now Playing を開いた場合は、閉じると閲覧中のページに戻る。ページ ID とスクロール位置は既存の保存可能なナビゲーション状態に含める。 [ナビゲーション規則 §2・§3](../specifications/12_navigation_proposal.md)

ヘルプとデータの扱いは日本語・英語のリソースを表示する。テーマの保存や UPnP の探索・接続・エラーからの復帰は、各画面の契約に従う。ライセンス画面には Audipp 自体のライセンスと依存ライブラリ一覧を表示する。一覧が空なら「戻る」、読み込めなければ「再試行」を案内する。 [テーマ](theme-v1.md) · [UPnP](upnp-v1.md)

## 画面の記述と根拠

| 記述 | 実装・契約 |
| --- | --- |
| 端末での再生を無音で開始して経路を観測する。使用中の経路の変化や切断を検知した場合は一時停止する。Audipp は USB DAC 本体の音量を読み取らない。未承認の USB 経路では確認を求める。承認済みの同じ経路で再開すると確認が表示されない場合があるため、再生・再開前に機器本体の音量を確かめるよう案内する。確認待ちではプレイヤーの案内に従って接続と音量を確かめる。 | `ObservedAudioOutputProvider`、`OutputSafety`、`PlaybackService`。 [出力経路と安全音量](output-route-v1.md#経路変更と安全音量issue-70) |
| ソース形式は音源情報。出力先は再生中に観測した経路の種類で、未観測は不明。出力形式、DAC 実測、Bit-perfect の判定はこれらの表示から得られない。 | `NowPlayingScreen`、`PlaybackService.snapshotExtras`。 [Now Playing](now-playing-v1.md) |
| 利用者が選ぶのはフォルダ。選んだフォルダと、走査で見つかった音源の参照、曲の情報、キュー、プレイリスト、再開位置、再生履歴を端末内に保存する。音楽ファイルは SAF の参照先から読む。テーマは DataStore に保存する。 | `MainActivity.chooseFolder`、`SafLibrary`、`LibraryDatabase`、`AndroidPreferences`。 [SAF](saf-library-scan.md) · [ライブラリ DB](library-db-v1.md) · [プレイリスト](playlist-db-v3.md) · [再生位置](playback-checkpoint.md) · [再生履歴](history-v1.md) · [設定保存](preferences-v1.md) |
| UPnP 出力では選んだ LAN に探索要求を送る。機器を選ぶ前に、応答した候補へ順に HTTP で機器の説明を求め、取得できた機器名を一覧に表示する。手動指定では機器の説明を取得する。接続時は機器・サービスの説明を取得し、対応する接続では再生状態を問い合わせる。入力・選択は画面内の状態として扱う。 | `AndroidManifest.xml` の `INTERNET` と LAN 関連権限、`UpnpScreen`、`AndroidUpnpNetwork`、`UpnpRendererAdapter.discover`、`UpnpControlPoint.describe`。 [UPnP](upnp-v1.md) |
| 再生状態と現在項目の情報をメディアセッションで扱う。Audipp 以外では Android が信頼済みと判定したコントローラーが接続できる。 | `AndroidManifest.xml` の `PlaybackService`、`PlaybackService.SessionCallback.onConnect`。 [標準ローカル再生](local-playback-v1.md) |

## ライセンス一覧の更新

Audipp 自体のライセンス名はルートの [LICENSE](../../LICENSE) に従う。依存を変更したときは [バージョンカタログ](../../gradle/libs.versions.toml) と [アプリの lockfile](../../app/gradle.lockfile) から Debug・Release の実行時依存と core library desugaring のライブラリを確認し、[同梱リソース](../../app/src/main/res/raw/dependency_licenses.tsv) を更新する。列は依存座標、POM のライセンス名称、表示対象（`all` または `debug`）。複数の Maven モジュールが同じ依存を指す場合は、Gradle モジュールメタデータで Android が使用する AAR/JAR を特定する。直接 POM に宣言がない場合は、親 POM の宣言をたどる。

BOM、バイナリを持たない転送用モジュール、クラスを持たない互換用 JAR、desugaring 設定用 JAR、テスト・ビルド専用依存は表示対象外。画面の一覧は POM を基にした名称の一覧で、配布物のライセンス本文・NOTICE の照合は [配布準備 #151](https://github.com/4rtoflow/Audipp/issues/151) で扱う。

## 回帰試験

`NavigationDestinationTest` は設定配下の戻り先と Now Playing を閉じたときの復帰を確認する。`DependencyLicensesTest` はビルド種別での表示、空、読込失敗、不正行を区別する。`NavigationOnboardingTest` は三つの画面への到達、回転・Activity 再生成後のページ、トップバーと Android の戻る操作を検査する。

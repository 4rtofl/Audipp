# テーマと共通トークン v1（Issue #40）

対象: FR-UI-03 / NFR-UX-01 / NFR-A11Y-01 → DD-UI-02 → TEST-UI-01のうち、Welcome・設定・外観のテーマ選択と保存、実効配色、共通トークン。設定保存は #27 の `Context.preferenceStore` と既存 `ThemeMode` を利用する。カスタムテーマ、ArtworkPalette、再生UI、モーション削減の設定画面は各担当Issueで接続する。

## 動作と実装案

- `ThemeMode` は保存する選択、`isDark(systemDark)` は実効配色を表す。既定はSYSTEM。SYSTEMだけが `isSystemInDarkTheme()` の変化に追従し、DARK/LIGHTはOSより優先する。
- 設定 → 外観 → テーマに3つのラジオ項目を置く。読み上げは項目のラベル・RadioButton role・selected状態を利用する。日英ラベルをリソース化し、48dp以上の行、折り返し、縦スクロールを用いる。色だけで選択を区別しない。
- DataStoreをCompositionのscopeから購読・更新する。読み込み未完了では保存値を推測せず選択を無効にし、実効配色は一時的にOSに従う。保存中は旧選択と「保存中」を表示し、commit成功後に変更を反映する。人工的な遅延や再起動はない。
- 読取失敗は「読み込めない」、書込失敗は「保存できない」を表示し、選択を成功扱いしない。再試行は読取Flowの再購読または失敗した選択の再保存。破損・未知版を初期化しない。保存前の取消は旧値を維持し、commitと取消が競合した場合は再購読で保存結果を確認する。
- テーマはrootのMaterialThemeだけを変更する。Activity再起動や再生APIの呼出しを行わない。画面階層は `rememberSaveable`、各画面のスクロールは `SaveableStateHolder` で保持する。OSの構成変更による再生成でも復元する。Player/queue/再生位置を新設・模擬しない。
- system barの明度は保存選択から解決した配色を `WindowCompat.getInsetsController` に渡す。`enableEdgeToEdge()` は初期化時の一度だけにし、Activity 1.12/API35以上で反復呼出しによって補助Viewが増えるのを防ぐ。API23などナビゲーションバーの暗いアイコンに非対応のOSではDarkのbase色をバーに用いる。起動ウィンドウはOSのnight qualifierによる背景・status barを使い、DataStore読込後に固定選択を適用する。

**本PRの実装案（新しい製品条件の決定ではない）:**

`ui/theme/AudippTheme.kt` を共通tokenの配置とする。`docs/design.md` §3.2の暫定配色を起点に、base→background、surface→surface、elevated→surfaceContainer/surfaceVariant、主/補助文字→onSurface/onSurfaceVariant、subtle border→outlineVariant、fallback accent→primary、主操作/onPrimary→secondary/onSecondaryと対応付ける。重要なラジオの非選択枠にはsubtle borderを流用せず、3:1以上を満たすoutlineを使う。エラーは文字と再試行で示し、TBDのwarning色は独断で確定しない。

文字は共通 `AudippTypography`（Material 3のspベースの既定scale）、余白は4/8/12/16/24/32dpを使用する。600dpの本文最大幅は既存Welcomeの制約を引き継ぐ。モーションtokenは設計の暫定範囲内の150/270msを提案値として置く。今回の切替・画面遷移には追加アニメーションを付けず、削減設定でも待ちや明滅を発生させない。後続のアニメーション利用側はOSのduration scaleを尊重する。壁紙Dynamic Colorやジャケット色を暗黙に混ぜない。

## 検証と追跡

2026-10-31、対象commitとCI URLは対応PRの「証跡」で追跡する。

- `AudippThemeTest` 2件: OSのDark/Light変化と固定選択の全組合せ、および両paletteの主/補助文字・accentとbase/surface/elevated背景の4.5:1以上、操作枠の3:1以上、主操作上の文字の4.5:1以上。
- `ThemeSettingsControllerTest` 6件: 実DataStoreによる既定値・3選択・store再作成後の保持、保存IO失敗と再試行、読取IO失敗と再購読、不正enum/未知版の保存拒否と元データ保持、保留中の追加選択拒否・取消、commit後に取消された場合の新observerによる復旧。
- #27の `PreferenceStoreTest` 13件も既存契約の回帰確認に含む。timeoutは新しい製品値を追加せず、保留した更新の取消で中断を検査する。
- `source scripts/linux/android-env.sh` 後、`./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug` を実行。依存追加・版変更なし。端末試験の結果と画面は [Issue #40の証跡](../evidence/issue-40/README.md) を参照。

Player/Service未接続のため、実音声の無中断・再生位置・queue保持はNOT_RUN。画面の再構成で再生系を再生成しないことと、実際に音声が途切れないことは区別する。Galaxy S25/FiiO M21/S20はADB serial未指定のためNOT_RUN。TalkBackの実際の読み上げ、Accessibility ScannerはNOT_RUN。音声sample変更がないのでDAC/DSP精度測定は不適用。TEST-UI-01全体や将来画面の全状態の完了を意味しない。

## カスタムテーマとジャケット連動（Issue #88）

対象は FR-UI-04 → DD-UI-03 → TEST-THEME-01 と、FR-UI-03 → DD-UI-02 → TEST-UI-01 のテーマ切替・再生状態保持部分。F-12-02 と Q-13 のテーマ部分を実装し、R-07 のテーマ検証を追跡する。

- 設定 → 外観のカスタムテーマで、作成・選択・編集・削除・既定復帰を行う。既定選択は保存済みのテーマを残し、選択中のテーマを削除した場合も既定へ戻る。System／Dark／Light の選択は独立して保持する。
- 保存形式の実装案は、既存の端末内 DataStore の `custom_themes` に置く版付き JSON。テーマ番号・選択・版を管理情報とし、各テーマには Light/Dark 別のアクセント・背景・文字の RGB 値だけを保持する。未指定は空欄。入力は不透明な RGB の16進数6桁（任意の先頭 `#`、前後の空白は除去）に限り、テーマファイルやスクリプトの取込み・実行経路は設けない。不正な入力は理由を欄の直下に表示する。入力ラベルには Light／Dark を含める。
- カスタムテーマが未知版・破損の場合は、保存済みの System／Dark／Light を読み込み、既定配色を使う。読取やモード変更では元データを保持する。設定に置き換えの説明を表示し、利用者が「既定の配色に戻す」か新規テーマを保存したときにだけ、読めなかったデータを v1 で置き換える。書込失敗では以前の保存内容を維持する。
- 現在曲の Variant ID で `ArtworkProvider` を呼び、表示許可を通過した画像だけを利用する。抽出の実装案は長辺64 pxを要求し、Default dispatcher で最大 16 × 16 の格子から不透明画素の RGB 平均を求める。未指定のアクセントだけに適用する。Dark/Light ごとに既定または選択中の前景へ段階的に近づけ、文字として必要な 4.5:1 を満たす色を選ぶ。画像なし・拒否・読み取り不能時は既定のアクセントを使う。曲が変わると抽出を取り消し、新しい曲は画像色なしから描画する。画像や抽出色は設定へ保存しない。
- 保存色で文字・アクセントの 4.5:1 と操作枠の 3:1 を確認する。アクセント空欄の判定には既定アクセントを使う。判定に通ったテーマでは、読めるジャケット色だけを空欄のアクセントに適用する。不足したモードはジャケットの有無にかかわらず既定の背景・文字・アクセントで表示する。設定内に警告と既定へ戻る操作を表示し、入力した色を修正できる。既定の配色にもコントラストを満たした現在曲のアクセントが入る。テーマとジャケット色は遷移時間 0 ms で即時反映する。
- 配色は既存の再生状態を読む UI 内で解決する。テーマ変更にはプレイヤー・Service・キューの更新操作を伴わせない。

### 検証と追跡

- 2026-12-02、`74706d9cfbaa78c0fe43042c82ea83950832c2b0` を起点に Issue #88 の作業差分を適用したツリーで検証。最初の対象試験ではテーマ関連16件が成功し、`ArtworkProviderTest` はホームへのロック作成が許可されず実行不成立。Robolectric にキャッシュ済みの API 23/35 の jar をオフラインで参照させ、再実行した対象試験28件は失敗・スキップともに0件。
- `ThemePaletteTest` は両配色について暗い・明るい・高彩度・モノクロ・画像なしの固定入力、明示指定の優先、危険な組み合わせの警告と代替配色、画素サンプル上限と透過画素の除外を検査した。`ThemeSettingsControllerTest` は保存先の再作成後の復元、作成・編集・切替・削除・既定復帰、無効入力、未知版、書込拒否、保留書込の取消と再試行を検査した。
- `ArtworkProviderTest` は画像の取得・差替え・読取失敗・表示未許可時の拒否をホストで回帰確認した。`PlaybackQueueServiceTest` は Robolectric と Room・Media3 による再生中にテーマを適用して復帰し、同じセッションとプレイヤーで再生位置が進み、同じキューの次曲へ進むことを確認した。
- 指定の `gradle-run.sh --offline :app:assembleDebug :app:testDebugUnitTest :app:lintDebug` が成功。単体試験は636件、失敗0件、スキップ1件。テーマ適用時の Service 契約試験は Robolectric の API 23/35 両方で成功した。編集欄の状態管理に対する Lint 警告を修正して再実行した最終結果は、エラー0件、警告6件。
- 計装試験 APK の組み立ては成功。設定画面からの既定復帰中の再生・位置・キュー保持、および曲切替後に古いジャケット結果を反映しないことを検査する試験を追加した。API 23/36 の計装試験、実機の画面・音声の無中断、TalkBack、OS 低減モーション設定下の目視は実機未確認。DAC/DSP 測定は不適用。統合コミットと CI・PR レビューは司令塔の作業で追跡する。

### レビュー修正の検証

- 2026-12-02、同じ起点からの作業ツリーで `gradle-run.sh --offline :app:testDebugUnitTest --tests … :app:assembleDebugAndroidTest` を実行した。対象は `ThemePaletteTest`、`AudippThemeTest`、`ThemeSettingsControllerTest`、`PreferenceStoreTest` の32件で、失敗・スキップともに0件。計装試験 APK の組み立ては成功した。
- 保存色が範囲外または未知版でもモードの読取・書込が可能で、元データが保持されることを確認した。どちらの状態からも、利用者による既定復帰と新規保存の両方で v1 へ復旧できた。背景 `BCBCBC`、文字 `000000`、アクセント空欄では、ジャケットの有無や色によらず同じ警告と退避先になった。RGB 入力の前後空白と書式外の値も検査した。
- 指定の `gradle-run.sh --offline :app:assembleDebug :app:testDebugUnitTest :app:lintDebug` は成功。単体試験638件、失敗0件、スキップ1件。Lint はエラー0件、警告6件。
- API 23/36 の計装試験は未実施。入力エラーの表示と TalkBack の読み上げ、実機での音声無中断は実機未確認。

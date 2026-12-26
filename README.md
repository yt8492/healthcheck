# Healthcheck

Google Health APIから本人の心拍・睡眠・活動を取得し、Firestoreに90日保存する公開APIとダッシュボード。心拍は1分の平均・最小・最大から7日・30日・90日までの集計と表示、睡眠はセッション・段階・覚醒と最大90日の表示に対応しています。Cloud Runと15分ごとの定期同期を利用します。活動は歩数・距離・総消費カロリー・アクティブゾーン時間の1分値と最大90日の集計に対応します。日別生体指標は今後追加します。

## アーキテクチャ

バックエンドは東京リージョン（`asia-northeast1`）のCloud Runで動きます。公開API `healthcheck` と同期ジョブ `healthcheck-sync` はそれぞれ専用のコンテナイメージと[サービスアカウント](docs/cloud-operations.md#構成と権限)を使い、個別に更新できます。

![Cloud Run JobがSecret Managerの認証情報でGoogle Health APIから健康データを取得し、Firestoreに保存。WebとAndroidはFirebase Hosting経由でCloud Run Serviceの公開APIにアクセスする。](docs/architecture.svg)

Secret Managerから本人の[OAuth認証情報](docs/cloud-operations.md#oauth認証情報の保存と利用)を読み取るのは同期ジョブだけです。**公開APIはログイン不要**で、誰でもWebやAndroidから本人の記録を閲覧できます。公開APIはFirestoreに保存したデータを返すため、閲覧のたびにGoogle Health APIを呼び出すことはありません。

## Kotlinプロジェクトの構成

リポジトリ直下のGradleプロジェクトを開きます。WebとAndroidで画面とAPIクライアントを共有し、バックエンドを含む全モジュールで公開APIの型を共有します。

| モジュール | 実行環境 | 担当 |
| --- | --- | --- |
| [shared](shared/) | Kotlin Multiplatform（JVM、Wasm、Android） | 公開APIのデータ型、日時と粒度の検証、睡眠の集計 |
| [frontend](frontend/) | Compose Multiplatform（Wasm、Android） | 共通ダッシュボードとKtor Client、Webの起動と履歴管理、Androidの通信とフォント |
| [androidApp](androidApp/) | Android 8.0以上 | アプリの起動、表示状態の復元、心拍通知の設定と定期実行 |
| [backend:api](backend/api/) | Kotlin/JVM、Ktor Server | 公開API、読み取りキャッシュ、Swagger UI、OpenAPI仕様の生成 |
| [backend:sync](backend/sync/) | Kotlin/JVM、Ktor Client | GoogleアカウントのOAuth連携、Google Health APIからの同期、再集計・期限削除のCLI |
| [backend:storage](backend/storage/) | Kotlin/JVM、Firestore | データの読み書き、表示用集計、同期ロック、保存期限の管理 |

APIと同期CLIはそれぞれ `:backend:storage` に依存し、そこから `:shared` の型を使います。両方のアプリを組み合わせるのは、親プロジェクト `:backend` の[結合テスト](backend/src/integrationTest/kotlin/healthcheck/BackendIntegrationTest.kt)だけです。

Gradleから直接起動する場合は、APIには `./gradlew :backend:api:run` を使います。同期CLIで使えるコマンドは `./gradlew :backend:sync:run --args='--help'` で確認できます。`.env` の設定を使う場合は、以下のnpmコマンドで起動してください。

## ローカル起動

JDK 21以上（コンテナとCIでは25）、Node.js 24、npmを使います。ビルドと起動には同じJDKを指定してください。Gradle Wrapperはルートにあります。初回ビルドではKotlin・Compose・Node.jsなどの依存ファイルを取得します。Chrome・Firefox・SafariのWasmGC対応版を対象とし、古いブラウザ向けのJSフォールバックは提供しません。

```sh
npm ci
cp .env.example .env
```

**架空データで確認する場合**は、別々のターミナルで次を実行します。Emulatorには検証専用の`demo-healthcheck`を使用し、実際のプロジェクトには架空データを保存しません。

```sh
# ターミナル1。jenvを使っている場合は、必要に応じてJENV_VERSION=25.0.1を付ける
npm run emulator
```

```sh
# ターミナル2
GOOGLE_CLOUD_PROJECT=demo-healthcheck npm run seed:emulator
GOOGLE_CLOUD_PROJECT=demo-healthcheck FIRESTORE_EMULATOR_HOST=127.0.0.1:8080 npm run dev
```

画面は http://127.0.0.1:5173 、APIは http://127.0.0.1:3001 。画面に「Emulatorの架空データ」と表示されます。終了するときは各ターミナルでCtrl+Cを押します。Emulatorのデータは終了時に消えます。

## Androidアプリ

Android 8.0以上の端末で[最新版のAPKをダウンロード](https://github.com/yt8492/healthcheck/releases/latest/download/healthcheck-android.apk)して開きます。初回は、ダウンロードに使ったブラウザやファイル管理アプリからのインストールをAndroidの設定で許可してください。更新時は新しいAPKを上書きインストールすると、心拍通知の設定を引き継げます。

[GitHub Releases](https://github.com/yt8492/healthcheck/releases)には、各バージョンのAPK、SHA-256チェックサム、署名証明書のフィンガープリントを掲載します。

### 開発用ビルド

Android SDK Platform 37（`platforms;android-37.0`）をインストールし、`ANDROID_HOME`または`local.properties`の`sdk.dir`でSDKの場所を指定します。Webとバックエンドだけをビルドする場合はAndroid SDKは不要です。

```sh
./gradlew :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug
./gradlew :androidApp:installDebug
```

通常は公開API（`https://health.yt8492.com`）に接続します。上記の架空データを使う場合は、APIを起動し、次のコマンドでローカル接続用のデバッグ版をインストールします。通常版とは別のアプリIDで、設定も分かれます。

```sh
adb reverse tcp:3001 tcp:3001
./gradlew -Phealthcheck.localPort=3001 :androidApp:installDebug
```

### 心拍通知

「心拍」から「心拍通知の設定」を開き、通知をオンにして確認間隔（15分以上の整数）としきい値（正の整数、bpm）を保存します。初期状態はオフです。Android 13以降では通知の許可が必要です。閲覧者のセンサーやGoogleアカウントは使いません。

- WorkManagerがネットワーク接続時に公開APIの1分値を確認します。画面の表示期間や粒度は通知に影響しません。サーバーの同期と端末の定期実行は別々に動き、省電力設定などで遅れる場合があります。
- マヤミト本人の1分平均がしきい値を下回ると、測定日時（JST）を添えて通知します。しきい値以上の記録が来るまで再通知しません。取得の合間に回復しても低下は検出し、複数回の低下は1件にまとめます。欠損は判定に使いません。
- 同期の遅れを考慮し、設定間隔に1時間を足した範囲を毎回取得します。上限は直近48時間です。通知の有効化やしきい値変更より前の記録、同期状態が正常でないときの応答は通知対象から外します。範囲外の低下は検出できないため、緊急時の判断には使えません。
- 設定と重複防止用の日時は端末のDataStoreに保存します。オフにすると定期実行を解除し、判定用の日時と表示中の通知を消去します。

### GitHub Releasesへの配布

Android SDK Build-Tools 37.0.0をインストールし、`ANDROID_HOME`を設定します。公開には認証済みのGitHub CLI（`gh`）を使います。

配布用の`release.jks`をプロジェクト直下に置き、初回のみ`keystore.properties.example`を`keystore.properties`にコピーして、鍵の別名とパスワードを記入します。`keyPassword`が空なら`storePassword`を使います。`release.jks`と`keystore.properties`はGitの対象外です。上書き更新には同じ署名鍵が必要なので、鍵とパスワードは安全な場所にバックアップしてください。

1. [androidApp/build.gradle.kts](androidApp/build.gradle.kts)の`versionCode`を前回より大きくし、`versionName`を更新して、配布するコミットをGitHubにpushします。
2. `npm run release:android`でテスト、Lint、ビルド、署名、検証を実行します。`dist/android/`に`healthcheck-android.apk`と`healthcheck-android.apk.sha256`ができます。このコマンドだけでは公開しません。
3. `npm run release:android -- --publish`で同じ処理を実行し、現在のコミットに`android-v<versionName>`のタグを付けて一般公開します。先に内容を確認する場合は`--publish`の代わりに`--draft`を指定し、作成された下書きをGitHubで公開します。

公開時には前回のAndroid版APKと署名証明書、バージョンコードを照合します。ダウンロードした2ファイルを同じディレクトリに置くと、`shasum -a 256 -c healthcheck-android.apk.sha256`でAPKの一致を確認できます。

## 本人のデータを接続する

以下の`YOUR_PROJECT_ID`は接続先のGoogle CloudプロジェクトIDに置き換えてください。Cloud IAM認証と、心拍・睡眠の読み取りに使う本人のOAuth認証は別々に設定します。実際の設定はGitに含めない`.env`と`.local/`に保存します。

1. [Google Cloud Console](https://console.cloud.google.com/apis/credentials)で対象プロジェクトを選び、Google Auth Platformのブランド情報・対象ユーザーを設定します。External / Testingの場合は本人をテストユーザーに追加します。
2. データアクセスに次の読み取りスコープを追加します。睡眠・活動を取得する前に、更新した紹介ページとプライバシーポリシーを公開し、本人が各データの保存・インターネット公開に同意してください。既存トークンに追加する権限がない場合は再接続が必要です。

   - `https://www.googleapis.com/auth/googlehealth.health_metrics_and_measurements.readonly`（心拍）
   - `https://www.googleapis.com/auth/googlehealth.sleep.readonly`（睡眠）
   - `https://www.googleapis.com/auth/googlehealth.activity_and_fitness.readonly`（歩数・距離・総消費カロリー・アクティブゾーン時間）

3. OAuthクライアントを**ウェブアプリケーション**として作成し、「承認済みのリダイレクトURI」に以下を完全一致で登録します。JavaScript生成元は不要です。

   `http://127.0.0.1:8787/oauth/callback`

4. クライアントのJSONをダウンロードし、`.local/oauth-client.json`に保存します。チャットやGitには秘密の値を貼り付けないでください。別の場所に保存した場合は`.env`の`GOOGLE_OAUTH_CLIENT_FILE`を変更します。
5. Cloud CLIとローカルのFirestore SDKを認証します。

```sh
gcloud auth login
gcloud auth application-default login
gcloud auth application-default set-quota-project YOUR_PROJECT_ID
```

6. 既定のFirestoreデータベースが存在するか確認します。既存DBがあれば、そのモード・リージョンを確認して利用します。新規の場合はStandard / Native mode / `(default)`を作成し、初期セキュリティルールは「制限付き」にします。日本からの利用を想定したリージョンは東京`asia-northeast1`です。APIと同期処理もDBと同じリージョンに配置します。

```sh
gcloud firestore databases describe --project=YOUR_PROJECT_ID --database='(default)'
```

7. 本人のFitbitと連携したGoogleアカウントで接続します。コマンドに表示されるURLをブラウザで開いて同意してください。

```sh
npm run connect -- --sleep --activity
# 心拍だけを接続する場合は --sleep と --activity を省略
# JSONを別の場所に置いた場合
npm run connect -- --sleep --activity --client /absolute/path/oauth-client.json
```

コールバックは127.0.0.1でのみ待ち受け、stateとPKCEを検証します。getIdentityによる連携確認に成功してから、選択したOAuthクライアント情報とrefresh tokenを`.local/google-health-tokens.json`へ権限0600で保存します。同期時にはこのファイルを使うため、`--client`で指定したクライアントとの組み合わせが保たれます。アクセス・refresh tokenや本人のIDはログに出しません。

8. `.env`に`GOOGLE_CLOUD_PROJECT=YOUR_PROJECT_ID`を設定し、`FIRESTORE_EMULATOR_HOST`を指定せずに同期・起動します。シェルの環境変数は`.env`より優先されるため、別プロジェクトの設定がある場合も接続先が一致するよう、コマンドで明示します。

```sh
GOOGLE_CLOUD_PROJECT=YOUR_PROJECT_ID npm run sync:heart
GOOGLE_CLOUD_PROJECT=YOUR_PROJECT_ID npm run dev
```

通常同期は直近48時間を重ねて再取得します。明示指定では最大7日まで取り込めます。保存対象は現在から90日以内、開始を含み終了を含まない1分境界の範囲です。

```sh
GOOGLE_CLOUD_PROJECT=YOUR_PROJECT_ID npm run sync:heart -- --from 2026-10-09T00:00:00+09:00 --to 2026-10-10T00:00:00+09:00
GOOGLE_CLOUD_PROJECT=YOUR_PROJECT_ID npm run prune
```

External / Testingのrefresh tokenは対象スコープで原則7日で期限が切れます。継続運用時には同意画面の公開状態を確認してください。[OAuthトークンの期限](https://developers.google.com/identity/protocols/oauth2#expiration)

Google Health APIの公式資料には、新規プロジェクトのオンボーディングが制限されている旨が記載されています。APIを有効にできても実データの利用可否が確定したとは限りません。接続で403が返る場合はプロジェクトの利用対象・本人のFitbit連携・スコープを確認します。[APIの公式リファレンス](https://developers.google.com/health/reference/rest/v4/users/getIdentity)

## 保存とAPI

- `seriesHourly/heart-rate_<UTC時間>`：60個の`{avg,min,max} | null`。内容が変わった時間だけ更新します。`points`はインデックス対象から外します（`infra/firestore.indexes.json`）。
- `heartDisplayHourly/<UTC時間>`：1時間全体と12個の5分区間について、有効な1分平均の合計・有効分数・最小・最大・最新値を保持します。`heartDisplayDaily/<JST日開始のUTC時刻>`は日全体の同じ集計です。分値の訂正・削除と同じトランザクションで、内容が変わった時間・日だけ更新します。集計しても分値を間引かず90日保持し、期限削除は表示用集計にも適用します。
- `syncState/heart-rate`：最終試行・成功、取得範囲、最新測定日時、安全なエラーコード。
- `jobLease/heart-rate`：10分の期限付き同期ロック。保存時にも所有権と期限を確認します。

Google Health APIの`rollUp`に`windowSize: "60s"`を指定し、全ページの取得完了後に範囲を更新します。JSONを直接処理するためファイルのアップロードやCloud Storageは不要です。欠損は0にせずnullにします。訂正・削除を反映し、取得失敗では保存済みの値を保持します。[rollUpの仕様](https://developers.google.com/health/reference/rest/v4/users.dataTypes.dataPoints/rollUp)

データ源は`google-wearables`。FitbitとPixel Watchなどを含み、Airだけを分離する指定ではありません。平均は有効な「1分平均」の算術平均です。元の秒単位サンプル数が上流から返らないため、秒単位測定すべての厳密な平均にはなりません。[心拍集計の仕様](https://developers.google.com/health/reference/rest/v4/HeartRateRollupValue)

| GET | 内容 |
| --- | --- |
| `/api/v1/timeseries?metric=heart-rate&from=…&to=…&resolution=1m` | 欠損を含む1分値、単位、集計方法、期間統計、同期状態 |
| `/api/v1/timeseries?metric=steps&from=…&to=…&resolution=auto` | 活動の区間合計・日別合計・欠損内訳・単位・指標別同期状態。4指標に対応 |
| `/api/v1/summary?from=…&to=…` | 心拍の期間統計、`sleep`の睡眠内訳、`activity`の4指標の合計・JST日別集計・同期状態 |
| `/api/v1/sleep?from=…&to=…&cursor=…` | 期間と重なる睡眠を終了日時・ID順に最大50件ずつ取得。詳細の開始・終了は実際の値 |
| `/api/v1/status` | 最終同期成功と最新測定日時を分けて返す |
| `/api/v1/health` | プロセスの稼働確認。`/healthz`はローカル互換用 |

日時はタイムゾーン付きRFC 3339、分境界、開始を含む・終了を含まない指定。日時を省略すると直近24時間。心拍のtimeseriesは測定から90日以内で、端数を含め最大4,096区間です。`resolution=1m/5m/1h/1d/auto`に対応し、既定の`auto`は24時間以内=1m、7日以内=5m、30日以内=1h、それ以上=1dです。5分・時間境界はUTC、日境界はJSTで、指定期間の端数は範囲内の分値だけから計算します。活動は最大90日で粒度を切り替えます（後述）。不正入力は400、DB障害は503。90日を超えた値は削除ジョブが停止していてもAPIから返しません。読み取りAPIのログインは不要です。

心拍の各`points[]`は`time/to/value/sum/availableMinutes/totalMinutes`を返します。`sum`は有効な1分平均の合計、`value.avg=sum/availableMinutes`です。期間の平均も同じ合計・件数から算出し、欠損が多い時間・日を同じ重みで再平均しません。最小・最大を保持し、全欠損の`value`はnullです。`totalMinutes-availableMinutes`で欠損分数を確認できます。画面は24時間・7日・30日・90日・任意期間・前後移動に対応し、確定した期間と表示粒度を`from/to/resolution`としてURLに保存します。

既存環境の表示用集計は、更新したコードで次を一度実行して作成します。保存済みの分値だけを読み、最大7日ずつ確定します。途中停止後は再実行でき、同じ内容の集計は再書き込みしません。上流への取得と最終同期成功時刻は変更しません。未移行の期間はAPIが分値から計算するため、値を欠損として返すことはありません。

```sh
GOOGLE_CLOUD_PROJECT=YOUR_PROJECT_ID npm run aggregate:heart
GOOGLE_CLOUD_PROJECT=YOUR_PROJECT_ID npm run aggregate:activity
# 任意期間だけ再構築する場合
GOOGLE_CLOUD_PROJECT=YOUR_PROJECT_ID npm run aggregate:heart -- --from RFC3339 --to RFC3339
GOOGLE_CLOUD_PROJECT=YOUR_PROJECT_ID npm run aggregate:activity -- --from RFC3339 --to RFC3339
```

移行済みの90日表示は日集計と端数部分だけを読み、毎回約2,160時間分の分値を読みません。過去90日分の上流データの取り込みは別途必要で、表示範囲を広げるだけでは未取得の記録は増えません（Issue #1）。

### OpenAPIとSwagger UI

[ルート](backend/api/src/main/kotlin/healthcheck/api/Routes.kt)に付けたKtorの`describe`、[APIの説明とパラメーター](backend/api/src/main/kotlin/healthcheck/api/ApiSpec.kt)、[共通のレスポンス型](shared/src/commonMain/kotlin/healthcheck/Models.kt)を変更したら、次のコマンドで[OpenAPI 3.1のJSON](docs/openapi.json)を更新し、差分を一緒にコミットします。生成時にFirestoreとGoogleの認証情報は使いません。

```sh
./gradlew :backend:api:generateOpenApi
./gradlew :backend:api:checkOpenApi
```

`npm run check`と`:backend:check`でも生成結果とリポジトリ内のJSONを照合します。起動後は[Swagger UI](http://127.0.0.1:3001/api/docs)から各APIを試せます。[仕様のJSON](http://127.0.0.1:3001/api/openapi.json)はビルド時に同梱されるので、更新後はバックエンドを再ビルドして起動してください。

### Kotlin移行時のレスポンス変更

`/api/v1`のURLを維持しています。ダッシュボードが使う`timeseries`と`sleep`の構造はそのままです。外部で集計と状態を読む場合は次の表に従って参照先を変更してください。

| API | 旧フィールド | 新フィールド |
| --- | --- | --- |
| `status` | 直下の`state`、`lastSuccessAt`など | `metrics["heart-rate"].state`、`metrics["heart-rate"].lastSuccessAt`など。全指標を`metrics`から取得 |
| `summary` | 直下の`avg`、`min`、`max`、`latest`、分数 | `heart.summary`内の同名フィールド |
| `summary` | 直下の`status`、`unit`、`aggregation`、`metric` | `heart.status`、`heart.unit`、`heart.aggregation`。心拍の識別子は`heart.status.metric` |
| `summary` | `sleep`と`sleep.days[]`直下の`durationMinutes`、`asleepMinutes`、`stageMinutes` | `sleep.totals`と`sleep.days[].totals`内の同名フィールド |

API成功応答は保存期限まで最大30秒間キャッシュでき、エラー応答はキャッシュしません。同じCloud Runインスタンスでは、同期状態と同じ期間・粒度のFirestore読み取りも30秒間共有します。並行要求をまとめ、失敗は保持せず、心拍の期間キャッシュは粒度ごと最大16件、睡眠は最大16件、活動は長期間の分値を扱うため指標ごと最大2件です。

## 睡眠の取得と表示

睡眠の読み取りには`googlehealth.sleep.readonly`への追加同意が必要です。`connect --sleep`は取得・保存・公開について説明したうえで、心拍と睡眠の両権限が許可された場合だけ認証情報を置換します。文書の公開と本人の同意を終える前に、睡眠の取得を開始しないでください。

```sh
# 睡眠のみ。既定は終了日時が直近48時間、最大7日
GOOGLE_CLOUD_PROJECT=YOUR_PROJECT_ID npm run sync:sleep
# 心拍と睡眠を指標別に実行。一方の失敗でも他方を進め、部分失敗時は終了コード1
GOOGLE_CLOUD_PROJECT=YOUR_PROJECT_ID npm run sync
```

睡眠は`dataPoints:reconcile`、`google-wearables`、最大25件で全ページを取得します。上流のフィルターは**終了日時が[from,to)**のセッションです。全ページが成功した範囲だけを置換し、その範囲の消失したセッションを削除します。日跨ぎの開始日時は変更しません。日時が訂正された同じIDのセッションは上書きし、再取得範囲外の訂正・削除は当該範囲を手動で再同期して反映します。90日を取り込む場合は最大7日ずつに分けて指定します。[上流の睡眠フィルター](https://developers.google.com/health/reference/rest/v4/users.dataTypes.dataPoints/list)

- `sleepSessions/<不透明なID>`：開始・終了、JSTの起床日、昼寝の区分、正規化した段階と内訳。本人識別子を含む元のリソース名は保存しません。`stages`はインデックスから除外します。
- `syncState/sleep`、`jobLease/sleep`：心拍とは独立した取得状態とロック。成功した取得範囲は`completedRanges`へ結合し、空でも取得済みとして記録します。権限・通信・保存の失敗は既存値と成功時刻を保持します。APIの`coverage`と画面で未取得・一部取得・取得済みを区別します。表示期間後に終了する睡眠も必要なので、取得済みの判定には表示開始から最終成功時点までの終了日時範囲を使います。
- 短い覚醒・離床は和集合を取り、主段階を分割して覚醒として1回だけ計上します。`ASLEEP`と`LIGHT/DEEP/REM`を睡眠、`RESTLESS`を別区分とし、未提供の段階は`unknown`です。段階が一切不明なら睡眠時間は`null`です。上流の丸め済みsummaryを加算せず、正規化した区間長から計算します。
- 公開APIは`startTime < to && endTime > from`の重なりで検索します。睡眠とsummaryは直近90日までの期間に対応します。睡眠は50件固定のページングで、`nextCursor`が`null`になるまで**同じfrom/to**で取得します。cursorは期間に紐付きます。心拍のtimeseriesは粒度を問わず最大4,096区間です。
- summaryの睡眠内訳は表示期間との重なりだけを計算し、日別の対応付けは元セッションのJST起床日を使います。睡眠APIの詳細はセッション全体の実際の開始・終了・段階です。
- 睡眠の保存期限は**終了日時から90日**です。期限を過ぎたセッションはAPIで除外し、同期・削除処理で物理削除します。開始だけが期限より前のセッションは詳細を保ちます。

ページ上部の表示期間（24時間・7日・30日・90日・任意期間）は、心拍・睡眠・活動で共通です。短期間は段階のタイムライン、長期間は起床日別の時間・段階内訳を表示します。表示期間はURLの`from`/`to`に保存し、睡眠は全ページ取得後に集計します。詳細の「この睡眠前後の日時を入力」を選ぶと、前後を含む最大24時間が共通の日時指定欄に入力されます。未取得、取得失敗、同期遅延、段階未提供を区別し、データのない理由を未装着と断定しません。

取得仕様と本人データとの照合手順は[睡眠の検証](./docs/sleep-validation.md)にあります。

## 検証・ビルド

`npm run check`は運用スクリプトとE2Eの型、OpenAPIの差分、Compose Webのコンパイルを確認します。`npm test`は共通処理をJVMとWasmの両方で実行し、API、同期CLI、保存処理、Compose Webもテストします。KotlinのブラウザテストにはChrome/Chromiumが必要です。macOSの標準位置にあるGoogle Chromeは自動検出し、その他の環境では`CHROME_BIN`で実行ファイルを指定します。

バックエンドだけを検証する場合は `npm run test:backend`、モジュールごとに実行する場合は `npm run test:api`、`npm run test:sync`、`npm run test:storage` を使います。Firestoreを使う結合テストは `npm run test:emulator` で別途実行します。

```sh
npm run check
npm test
npm run test:emulator
# 起動済みEmulatorを使う場合
GOOGLE_CLOUD_PROJECT=demo-healthcheck FIRESTORE_EMULATOR_HOST=127.0.0.1:8080 npm run test:integration
# 先にEmulatorを起動。テスト用データを投入して画面を確認する
npx playwright install chromium webkit
npm run test:e2e
npm run build
GOOGLE_CLOUD_PROJECT=demo-healthcheck FIRESTORE_EMULATOR_HOST=127.0.0.1:8080 PORT=3001 npm start
```

| コマンド | ビルド対象 | 出力先 |
| --- | --- | --- |
| `npm run build:api` | 公開API | `backend/api/build/install/api` |
| `npm run build:sync` | 同期CLI | `backend/sync/build/install/sync` |
| `npm run build:web` | Compose Web | `dist/web` |

`npm run build:backend`（`./gradlew :backend:installDist`）でAPIと同期CLIを、`npm run build`でWebを含む3つをビルドします。`npm start`でビルド済みのAPIと画面を同じポートで起動できます。開発用の`npm run dev`はAPIとGradleの継続ビルドを同時に起動し、画面からの`/api`リクエストをAPIへ中継します。

[Dockerfile](Dockerfile)のビルドターゲットは `api` と `sync` です。Cloud Run Serviceは `/app/bin/api`、Jobは `/app/bin/sync sync` を実行します。同期プロセスは`GOOGLE_HEALTH_CREDENTIAL_SECRET=projects/…/secrets/…/versions/latest`で`{client_id,client_secret,refresh_token}`のJSONを読み取ります。閲覧用プロセスはFirestoreの読み取り専用で、この秘密への権限を持ちません。

## Compose Web

`:frontend`の共通画面は、心拍の折れ線と最小〜最大の帯、活動の棒グラフ、睡眠タイムラインをComposeで描画します。Web版は表示状態をURLの`from/to/resolution/activityMetric`に反映します。WebとAndroidは同じJSON APIとJSTの日付境界を使い、睡眠の全ページ取得が成功するまで合計を表示せず、欠損・未知の値と0を区別します。

日本語にはNoto Sans JPの可変フォントを同梱しています。通常・中太・太字のフォント登録を完了してから画面を表示し、フォント取得失敗時は再読み込みを案内します。フォント本体とOFLライセンスは`frontend/src/commonMain/composeResources`にあります。表示に使う日本語を外部フォントサービスから取得する必要はありません。読み上げ向けの追加対応は対象外です。

Kotlinのテストは期間境界・URL互換・欠損・睡眠集計・APIページングを検証します。Playwrightではビルド済みのWasmを使い、デスクトップとモバイル幅で期間変更・履歴・入力・グラフ・再試行・フォント読み込みを検証します。iPhoneを想定したWebKitでも、起動時と心拍への移動後にボタンが画面に描画されているかをスクリーンショットで確認します。

実データによる値・時刻の照合は本人のOAuth接続とFirestore準備後に行います。Emulatorでの合格は、Google Health APIで本人のデータが取得できることの証明とは区別します。

## クラウド公開と定期同期

Google Cloud CLIで対象プロジェクトのオーナーとしてログインし、Firestore Native DB、Cloud Billing、本人の接続済みOAuth JSONを用意します。接続先は`.env`やCLIの既定プロジェクトに任せず、毎回`--project`で指定します。

```sh
npm run cloud:deploy -- --project YOUR_PROJECT_ID --region asia-northeast1
```

既存環境で片方だけを更新するには、上のコマンドに `--target api` または `--target sync` を追加します。APIだけの更新では同期ジョブを実行しません。

初回や一括更新では、APIの有効化、専用サービスアカウントと権限、認証情報のSecret登録、コンテナビルド、Service/Jobのデプロイ、初回同期の完了確認、15分ごとのScheduler設定を行い、公開APIのURLを出力します。既存DBと異なるリージョンは拒否します。ダッシュボードの公開は別途Firebase Hostingで行います。既存Secretが心拍だけの場合は、再接続後に`cloud:credentials`で睡眠権限付きの認証情報を登録してから更新します。

ビルドに送るソースは`.gcloudignore`で限定し、OAuthの実際の値が含まれないか送信前に検査します。Cloud Storageにはビルド用のソースを一時配置して1日経過後に削除します。心拍データやOAuth JSONをビルド用Storageへ送ることはありません。詳しい確認・停止・再接続・ロールバック手順は[クラウド運用](./docs/cloud-operations.md)にあります。

## ブランディング掲載用の文書

- [プライバシーポリシー](PRIVACY_POLICY.md)
- [利用規約](TERMS_OF_SERVICE.md)

独自ドメインはFirebase Hostingから公開します。ルートはダッシュボード、`/about/`は紹介ページ、`/privacy/`と`/terms/`は両文書です。`/api/**`だけを同じプロジェクトのCloud Run Service `healthcheck`（`asia-northeast1`）へ中継します。

| Google Auth Platformの設定 | 値 |
| --- | --- |
| ホームページ | `https://health.yt8492.com/` |
| プライバシーポリシー | `https://health.yt8492.com/privacy/` |
| 利用規約 | `https://health.yt8492.com/terms/` |
| 承認済みドメイン | `yt8492.com` |

`site/`には紹介ページ、共通レイアウト、CSS、ビルドスクリプトを配置しています。上記のルートMarkdownを原本とし、`npm run build:site`でHTMLに変換します。初回は`npm ci --prefix site`でサイト専用の依存関係を導入してください。ローカル確認は`python3 -m http.server 8788 --bind 127.0.0.1 --directory site/dist`で起動し、`http://127.0.0.1:8788/about/`を開きます。

`npm run build:hosting`でダッシュボードと紹介・規約ページを`dist/hosting`にまとめます。公開物はブラウザ用のビルド成果物と指定した静的ページだけです。サーバーのコード、健康データ、OAuth設定ファイルは含めません。GitHub Pages用の公開ワークフローは廃止しています。

初回は対象のGoogle CloudプロジェクトにFirebaseを追加してHostingサイトを用意します。更新時は以下でHostingだけを公開します。デプロイ前に画面と静的ページを自動ビルドします。APIと同期処理の更新は別途`cloud:deploy`で行います。

```sh
npx firebase deploy --only hosting --project YOUR_PROJECT_ID
```

Firebase Hostingに`health.yt8492.com`をカスタムドメインとして追加します。Cloudflareの`health`をHostingが指定するCNAMEへ向け、プロキシは「DNSのみ」、TTLは自動にします。所有権と証明書の有効化後、画面とAPIの動作を確認します。旧`healthcheck.yt8492.com`のHosting登録は削除済みです。既存の`yt8492.com`のサイトや他のDNSレコードは変更しません。[Hostingのカスタムドメイン設定](https://firebase.google.com/docs/hosting/custom-domain)

ブランディングの所有権確認は、Google Cloudプロジェクトの所有者アカウントでGoogle Search Consoleに`yt8492.com`のドメインプロパティを追加し、指定されたDNSのTXTレコードで行います。Hosting側のドメイン確認とSearch Consoleの所有権確認は別の手続です。

現行の心拍・睡眠機能、運営者本人のデータの公開、一般の閲覧者のアカウント連携を受け付けない運用を前提にしています。取得指標や共有方法を追加する場合は、文書と連携時の説明を更新します。

Google Auth Platformに登録する際は、Markdownを閲覧可能なウェブページとして公開し、ホームページと同じドメインの公開URLを指定します。ホームページからも両文書へのリンクを設けます。[Googleのブランディング掲載要件](https://developers.google.com/identity/protocols/oauth2/production-readiness/brand-verification#application_privacy_policy_link_requirements)

公開準備では、連携前の健康データ取得・公開に関する説明と明示的な同意、ローカル環境を含む認証情報の保存時暗号化を確認します。現行のローカルOAuthファイル保存はJSONとファイル権限の制限であり、アプリによる暗号化は行っていません。文書の作成だけで公開要件への対応が完了するものではありません。[Google Health APIの同意・安全管理要件](https://developers.google.com/health/policies/health-api-developer-user-data-policy)

## 活動の取得と表示

取得開始前に活動を説明した紹介ページとプライバシーポリシーを公開し、本人が取得・90日保存・インターネット公開に同意してから、`npm run connect -- --sleep --activity`で既存の心拍・睡眠と活動を許可します。既存トークンの権限は自動拡張されません。Cloud Runでは`cloud:credentials`でSecretを更新します。位置情報の権限は要求しません。

```sh
GOOGLE_CLOUD_PROJECT=YOUR_PROJECT_ID npm run sync:activity
# 一つだけ再取得する場合。既定48時間、最大7日ずつ
GOOGLE_CLOUD_PROJECT=YOUR_PROJECT_ID npm run sync -- --metric steps --from RFC3339 --to RFC3339
# heart-rate / sleep / steps / distance / total-calories / active-zone-minutesをそれぞれ独立して同期
GOOGLE_CLOUD_PROJECT=YOUR_PROJECT_ID npm run sync
```

- 上流は`rollUp`、`google-wearables`、`windowSize=60s`。歩数は歩、距離はmmからmに換算、総消費カロリーはkcal（基礎代謝込み）、アクティブゾーン時間は上流のゾーン別ポイントの和を使い、再加重しません。
- `activityHourly/<metric>/hours/<UTC時間>`に60個の値と`presence`（`value` / `omitted` / `missing`）を保存し、`points`はインデックスから除外します。明示的な0は既知値、値の省略・レコード欠損はnullとして区別します。`syncState/<metric>`と`jobLease/<metric>`は指標別です。取得完了範囲は空でも記録し、未取得と欠損を別に扱います。
- `activityDaily/<metric>/days/<JST日開始のUTC時刻>`に、活動4指標それぞれの日計と既知・省略・欠損の分数を保存します。分値の置換と同じトランザクションで対象日を再計算します。`1d`の時系列と`/api/v1/summary`では、丸一日を含む区間に日計を使い、両端の端数と未集計の日は分値から計算します。保存期限が日中に達した日は日計を削除し、期限内の分値だけを使います。
- `/api/v1/timeseries?metric=steps&from=…&to=…&resolution=auto`は活動に最大90日対応し、`1m` / `1h` / `1d`を指定できます。`auto`は2日以内が1m、14日以内が1h、それ以上が1d。明示1mは最大4096分。日境界はJSTです。
- `points[]`は`from/to/total/availableMinutes/omittedMinutes/missingMinutes/totalMinutes`。`total`は既知値の和で、既知値が一つもなければnullです。`summary.days`はJSTの日別合計で、端数日・今日の途中は`partialDay=true`。欠けた分がある合計は完全な1日の合計と同一視しません。
- `/api/v1/summary`の`activity`に4指標の合計・日別値・単位・状態・取得範囲を追加し、`/api/v1/status`の`metrics`に指標別状態を返します。訂正・削除は全ページの取得に成功した範囲だけ反映し、部分失敗では他指標を継続し、Jobは終了コード1にします。失敗した指標でも期限削除を試行します。
- 活動はページ上部の共通の表示期間に従います。指標選択で軸を切り替え、選択した指標はURLの`activityMetric`に保存します。

仕様と実データを分けた検証記録は[活動の検証](./docs/activity-validation.md)を参照してください。

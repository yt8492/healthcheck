import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

process.chdir(fileURLToPath(new URL('../', import.meta.url)));
const [mode, ...extra] = process.argv.slice(2);
if (extra.length || (mode && mode !== '--draft' && mode !== '--publish')) {
  throw new Error('使い方: npm run release:android [-- --draft | -- --publish]');
}

const run = (cmd, args, options = {}) => execFileSync(cmd, args, { encoding: 'utf8', ...options })?.trim();
const git = (...args) => run('git', args);
const gh = (...args) => run('gh', args);
const sdk = process.env.ANDROID_HOME || process.env.ANDROID_SDK_ROOT;
if (!sdk) throw new Error('ANDROID_HOME に Android SDK のパスを指定してください。');
const tools = join(sdk, 'build-tools', '37.0.0');
const apksigner = join(tools, 'apksigner');
const name = 'healthcheck-android.apk';
const out = 'dist/android';
const apk = join(out, name);
const checksum = apk + '.sha256';
const head = mode && git('rev-parse', 'HEAD');

function checkSource() {
  if (git('status', '--porcelain') || git('rev-parse', 'HEAD') !== head) {
    throw new Error('配布する変更をコミットし、作業ツリーをクリーンにしてから実行してください。');
  }
}

function inspect(file) {
  const details = run(apksigner, ['verify', '--verbose', '--print-certs', file]);
  // The signer prefix varies with the signature scheme and SDK Build-Tools version.
  const fingerprint = details.match(/\bcertificate SHA-256 digest: ([a-f0-9]{64})$/mi)?.[1];
  if (!fingerprint || !/^Number of signers: 1$/m.test(details) || /CN=Android Debug/i.test(details)) {
    throw new Error('配布用の署名証明書を確認できませんでした。');
  }
  const manifest = run(join(tools, 'aapt2'), ['dump', 'badging', file]);
  const info = manifest.match(/^package: name='com\.yt8492\.healthcheck' versionCode='(\d+)' versionName='(\d+\.\d+(?:\.\d+)?)'/m);
  if (!info || /^application-debuggable/m.test(manifest)) {
    throw new Error('配布用APKのアプリID、バージョン、デバッグ設定を確認してください。');
  }
  return { code: Number(info[1]), version: info[2], fingerprint };
}

function sign() {
  // Passwords are read only by this process and apksigner, never passed to Gradle or gh.
  const lines = readFileSync('keystore.properties', 'utf8').split(/\r?\n/);
  const value = key => lines.find(line => line.startsWith(key + '='))?.slice(key.length + 1);
  const alias = value('keyAlias');
  const password = value('storePassword');
  if (!alias || !password) throw new Error('keystore.properties に keyAlias と storePassword を設定してください。');
  mkdirSync(out, { recursive: true });
  run(apksigner, [
    'sign', '--ks', 'release.jks', '--ks-key-alias', alias, '--ks-pass', 'stdin', '--key-pass', 'stdin',
    '--v4-signing-enabled', 'false', '--out', apk, 'androidApp/build/outputs/apk/release/androidApp-release-unsigned.apk',
  ], { input: password + '\n' + (value('keyPassword') || password) + '\n' });
  run(join(tools, 'zipalign'), ['-c', '-P', '16', '4', apk]);
  return inspect(apk);
}

function checkPreviousRelease(current) {
  const releases = JSON.parse(gh('release', 'list', '--exclude-drafts', '--json', 'tagName', '--limit', '100'));
  const previous = releases.find(release => release.tagName.startsWith('android-v'));
  if (!previous) return;
  const dir = mkdtempSync(join(tmpdir(), 'healthcheck-apk-'));
  try {
    gh('release', 'download', previous.tagName, '--pattern', name, '--dir', dir);
    const last = inspect(join(dir, name));
    if (last.fingerprint !== current.fingerprint) throw new Error('前回の配布版と署名証明書が異なります。');
    if (last.code >= current.code) throw new Error('versionCode を前回の配布版より大きくしてください。');
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

if (mode) checkSource();
run('./gradlew', [':androidApp:testDebugUnitTest', ':androidApp:lintDebug', ':androidApp:assembleRelease'], { stdio: 'inherit' });
const current = sign();
const sha256 = createHash('sha256').update(readFileSync(apk)).digest('hex');
writeFileSync(checksum, sha256 + '  ' + name + '\n');
const tag = 'android-v' + current.version;
console.log(tag, apk, sha256);
console.log('署名証明書のSHA-256', current.fingerprint);

if (mode) {
  checkSource();
  checkPreviousRelease(current);
  if (git('ls-remote', '--tags', 'origin', 'refs/tags/' + tag)) {
    throw new Error(tag + ' は既に存在します。versionName を更新してください。');
  }
  const notes = [
    'Android 8.0以上で `' + name + '` をダウンロードしてインストールしてください。',
    'マヤミト本人が公開した心拍・睡眠・活動の記録を確認できます。心拍通知は「心拍」→「心拍通知の設定」から有効にできます。',
    '確認間隔は15分以上です。同期や端末の状態により通知が遅れたり、届かなかったりする場合があります。緊急時の判断には使えません。',
    '[利用規約](https://health.yt8492.com/terms/) ・ [プライバシーポリシー](https://health.yt8492.com/privacy/)',
    'APKのSHA-256　`' + sha256 + '`',
    '署名証明書のSHA-256　`' + current.fingerprint + '`',
  ].join('\n\n');
  console.log(gh('release', 'create', tag, apk, checksum, '--target', head, '--title',
    'Healthcheck for Android ' + current.version, '--notes', notes, mode === '--draft' ? '--draft' : '--latest'));
}

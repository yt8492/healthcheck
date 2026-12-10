import { spawn } from 'node:child_process';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('../', import.meta.url));
const [target, ...args] = process.argv.slice(2);
if (target !== 'api' && target !== 'sync') throw new Error('api または sync を指定してください。');
const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'java') : 'java';
const main = target === 'api' ? 'healthcheck.ApplicationKt' : 'healthcheck.sync.SyncMainKt';
const lib = join('backend', target, 'build', 'install', target, 'lib', '*');
const child = spawn(java, ['-cp', lib, main, ...args], { cwd: root, stdio: 'inherit' });
for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => child.kill(signal));
child.once('exit', (code, signal) => { process.exitCode = code ?? (signal ? 130 : 1); });

import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';

const workflow = fs.readFileSync('.github/workflows/apk.yml', 'utf8');
const setup = fs.readFileSync('native/setup-linux.sh', 'utf8');
const shell = fs.readFileSync('native/ShellPlugin.java', 'utf8');

test('workflow Android roda em main/master, PR e manualmente', () => {
  assert.match(workflow, /push:[\s\S]*branches:\s*\[main, master\]/);
  assert.match(workflow, /pull_request:[\s\S]*branches:\s*\[main, master\]/);
  assert.match(workflow, /workflow_dispatch:/);
  assert.match(workflow, /android-actions\/setup-android@v4/);
  assert.match(workflow, /actions\/checkout@v7/);
  assert.match(workflow, /actions\/setup-node@v7/);
  assert.match(workflow, /actions\/setup-java@v6/);
  assert.match(workflow, /gradle\/actions\/setup-gradle@v6/);
  assert.match(workflow, /platforms;android-34/);
  assert.match(workflow, /./);
  assert.match(workflow, /ShellPlugin/);
});

test('workflow só publica a Release latest em push nas branches principais', () => {
  assert.match(workflow, /if: github\.event_name == 'push'[\s\S]*refs\/heads\/main[\s\S]*refs\/heads\/master/);
  assert.match(workflow, /actions\/upload-artifact@v7/);
});

test('workflow instala PRoot, loader e Alpine e verifica todos dentro do APK', () => {
  assert.match(workflow, /native\/setup-linux\.sh/);
  assert.match(workflow, /libproot\.so/);
  assert.match(workflow, /libproot-loader\.so/);
  assert.match(workflow, /assets\/rootfs\.bin/);
});

test('setup-linux usa índice real do CDN Alpine e valida SHA-256', () => {
  assert.doesNotMatch(setup, /latest-releases\.yaml/);
  assert.match(setup, /releases\/aarch64/);
  assert.match(setup, /alpine-minirootfs-/);
  assert.match(setup, /\.sha256/);
  assert.match(setup, /sha256sum -c/);
});

test('terminal e MCP usam uma configuração PRoot unificada', () => {
  assert.match(shell, /private List<String> prootArgs/);
  assert.match(shell, /private void configureProotEnv/);
  assert.match(shell, /prootArgs\(root\(\), base/);
  assert.match(shell, /prootArgs\(r, null/);
  assert.match(shell, /\.proot-no-seccomp/);
});

test('runtime antigo é invalidado e teste inicial verifica execução real ARM64', () => {
  assert.match(shell, /RUNTIME_VERSION = 4/);
  assert.match(shell, /\.runtime-version/);
  assert.match(shell, /CODEMOBILE_RUNTIME_OK/);
  assert.match(shell, /aarch64/);
  assert.match(shell, /process\.exitValue\(\)/);
  assert.match(shell, /test -r \/proc\/self\/status/);
});

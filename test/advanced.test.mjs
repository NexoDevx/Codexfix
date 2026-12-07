import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';

const source = fs.readFileSync(new URL('../modulos/advanced.js', import.meta.url), 'utf8');
function createRuntime(files) {
  const context = {
    T: [], RO: [], SUB: [], LOCT: [], ico: {}, PD: {},
    pj: () => ({ files }),
    LOC: () => false,
    S: { fast: false },
    window: {},
    exec: async () => 'prior tool',
    sys: () => 'base prompt'
  };
  vm.runInNewContext(source, context, { timeout: 1000 });
  return context;
}

test('search_code finds several literal patterns in one call and aggregates hits', async () => {
  const rt = createRuntime({
    'src/main.js': 'function createGame() {\n  // TODO: optimize\n  return "game";\n}',
    'src/helper.ts': 'export const createUser = () => null;\n// todo: tests',
    'README.md': 'Create a game with one click.'
  });
  const result = await rt.exec('search_code', { patterns: ['create', 'TODO'], scope: 'src', context: 1 });
  assert.match(result, /2 ocorrência\(s\)/);
  assert.match(result, /create/);
  assert.match(result, /TODO/);
  assert.match(result, /src\/main\.js:2/);
  assert.match(result, /src\/helper\.ts/);
  assert.doesNotMatch(result, /README\.md/);
});

test('search_code supports regex and glob filtering', async () => {
  const rt = createRuntime({
    'src/main.js': 'const userId = 1;\nconst orderId = 2;',
    'src/styles.css': '.user { color: red; }',
    'tests/main.js': 'const userName = "Rai";'
  });
  const result = await rt.exec('search_code', { patterns: ['user\\w*Id'], regex: true, glob: 'src/**/*.js' });
  assert.match(result, /src\/main\.js:1/);
  assert.doesNotMatch(result, /styles\.css|tests\/main\.js/);
});

test('search_code ignores binary-like files and handles no matches', async () => {
  const rt = createRuntime({ 'logo.png': 'not text', 'src/a.js': 'const x = 1;' });
  const result = await rt.exec('search_code', { patterns: ['not-found'] });
  assert.match(result, /sem resultados/i);
  assert.match(result, /ignorados \(binários\): 1/);
});

test('search_code is registered as a read-only tool in agent prompts', () => {
  const rt = createRuntime({});
  assert.ok(rt.T.some(x => x[0] === 'search_code'));
  assert.ok(rt.RO.includes('search_code'));
  assert.ok(rt.SUB.includes('search_code'));
  assert.match(rt.sys(), /search_code/);
});

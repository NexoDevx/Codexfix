/* CodeMobile advanced workspace: multi-pattern search and token-efficient guidance. */
(() => {
  const TOOL = [
    'search_code',
    'Busca vários trechos em todo o projeto numa única chamada. patterns aceita até 12 termos literais (padrão) ou regex (regex=true). Use scope para limitar uma pasta, glob para filtrar caminhos e context para linhas ao redor. Retorna somente linhas relevantes, contagens por padrão e limites compactos; prefira esta ferramenta a várias chamadas grep.',
    { patterns: 'strs', scope: 'string?', glob: 'string?', regex: 'bool?', case_sensitive: 'bool?', context: 'int?', max_results: 'int?' }
  ];
  TOOL.js = {
    type: 'object',
    properties: {
      patterns: { type: 'array', minItems: 1, maxItems: 12, items: { type: 'string' }, description: 'Até 12 textos ou padrões para procurar' },
      scope: { type: 'string', description: 'Prefixo de pasta/caminho, por exemplo src/' },
      glob: { type: 'string', description: 'Filtro de caminho, por exemplo **/*.js ou src/**/*.ts' },
      regex: { type: 'boolean', description: 'Interpreta patterns como expressões regulares; padrão false (texto literal)' },
      case_sensitive: { type: 'boolean', description: 'Diferencia maiúsculas/minúsculas; padrão false' },
      context: { type: 'integer', minimum: 0, maximum: 3, description: 'Linhas vizinhas exibidas por ocorrência; padrão 0' },
      max_results: { type: 'integer', minimum: 1, maximum: 100, description: 'Máximo de linhas correspondentes; padrão 60' }
    },
    required: ['patterns']
  };

  const globRegex = (glob) => {
    const escaped = String(glob || '').replace(/\\/g, '/').replace(/[.+^${}()|[\]\\]/g, '\\$&')
      .replace(/\*\*\//g, '\u0001').replace(/\*\*/g, '\u0002')
      .replace(/\*/g, '[^/]*').replace(/\?/g, '[^/]')
      .replace(/\u0001/g, '(?:.*/)?').replace(/\u0002/g, '.*');
    return new RegExp('^' + escaped + '$', 'i');
  };

  function searchCode(args) {
    const files = (typeof pj === 'function' && pj().files) || {};
    const patterns = (Array.isArray(args.patterns) ? args.patterns : [args.patterns])
      .map(x => String(x || '').trim()).filter(Boolean).slice(0, 12);
    if (!patterns.length) return 'Informe patterns com pelo menos um termo de busca.';
    if (patterns.some(x => x.length > 180)) return 'Cada padrão pode ter no máximo 180 caracteres.';

    const scope = String(args.scope || '').trim().replace(/^\.?\//, '').replace(/\\/g, '/').replace(/\/$/, '');
    let glob = null;
    try { if (args.glob) glob = globRegex(args.glob); }
    catch (e) { return 'Glob inválido: ' + e.message; }
    const sensitive = args.case_sensitive === true;
    const regexMode = args.regex === true;
    const context = Math.max(0, Math.min(3, Number.isFinite(+args.context) ? Math.trunc(+args.context) : 0));
    const maxResults = Math.max(1, Math.min(100, Number.isFinite(+args.max_results) ? Math.trunc(+args.max_results) : 60));
    const flags = sensitive ? '' : 'i';
    let matchers;
    try {
      matchers = patterns.map(p => regexMode ? new RegExp(p, flags) : null);
    } catch (e) { return 'Regex inválida: ' + e.message; }

    const binaryExt = /\.(?:png|jpe?g|gif|webp|ico|pdf|zip|gz|jar|apk|so|woff2?|ttf|otf|mp[34]|wav|ogg|wasm|bin|class|dex|keystore|mcpack|mcaddon|mcworld)$/i;
    const hits = [];
    const counts = patterns.map(() => 0);
    let scanned = 0, skipped = 0;
    const paths = Object.keys(files).sort();
    for (const path of paths) {
      if (scope && path !== scope && !path.startsWith(scope + '/')) continue;
      if (glob && !glob.test(path)) continue;
      if (binaryExt.test(path) || typeof files[path] !== 'string' || files[path].includes('\0') || /^data:/i.test(files[path].slice(0, 10))) { skipped++; continue; }
      scanned++;
      const lines = files[path].split('\n');
      for (let i = 0; i < lines.length; i++) {
        const line = lines[i];
        const matched = [];
        for (let k = 0; k < patterns.length; k++) {
          const ok = regexMode ? matchers[k].test(line) : (sensitive ? line.includes(patterns[k]) : line.toLowerCase().includes(patterns[k].toLowerCase()));
          if (ok) { matched.push(k); counts[k]++; }
        }
        if (matched.length) hits.push({ path, line: i + 1, lines, index: i, matched, text: line });
        if (hits.length >= maxResults * 4) break;
      }
      if (hits.length >= maxResults * 4) break;
    }

    const total = counts.reduce((a, b) => a + b, 0);
    const summary = patterns.map((p, i) => `  ${i + 1}. ${p.slice(0, 70)} — ${counts[i]} ocorrência(s)`).join('\n');
    if (!hits.length) return `Busca sem resultados.\nPadrões:\n${summary}\nArquivos analisados: ${scanned}; ignorados (binários): ${skipped}.`;

    const out = [`Busca: ${patterns.length} padrão(ões), ${total} correspondência(s), ${hits.length} linha(s) distinta(s)${hits.length >= maxResults * 4 ? ' (varredura limitada)' : ''}.`, summary, 'Resultados:'];
    const emitted = new Set();
    let shown = 0, chars = out.join('\n').length;
    const cap = (typeof LOC === 'function' && LOC()) ? 5200 : (typeof S !== 'undefined' && S.fast ? 7200 : 9800);
    for (const h of hits) {
      const id = h.path + '\0' + h.index;
      if (emitted.has(id)) continue;
      emitted.add(id);
      const snippet = h.text.length > 220 ? h.text.slice(0, 210) + '…' : h.text;
      const label = h.matched.map(x => '#' + (x + 1)).join(',');
      let block = `${h.path}:${h.line} [${label}] ${snippet}`;
      if (context) {
        const start = Math.max(0, h.index - context), end = Math.min(h.lines.length - 1, h.index + context);
        block = `${h.path}:${h.line} [${label}]\n` + h.lines.slice(start, end + 1).map((v, j) => `${start + j + 1 === h.line ? '>' : ' '} ${start + j + 1}: ${v.slice(0, 180)}`).join('\n');
      }
      if (chars + block.length + 1 > cap) { out.push(`… saída limitada (${shown} linha(s) mostrada(s)); refine com scope/glob ou menos padrões.`); break; }
      out.push(block); chars += block.length + 1; shown++;
      if (shown >= maxResults) { out.push(`… limite de ${maxResults} linhas atingido.`); break; }
    }
    out.push(`Arquivos analisados: ${scanned}; ignorados (binários): ${skipped}.`);
    return out.join('\n');
  }

  TOOL.js = TOOL.js;
  if (typeof T !== 'undefined' && !T.some(t => t[0] === 'search_code')) T.push(TOOL);
  if (typeof RO !== 'undefined' && !RO.includes('search_code')) RO.push('search_code');
  if (typeof SUB !== 'undefined' && !SUB.includes('search_code')) SUB.push('search_code');
  if (typeof LOCT !== 'undefined' && !LOCT.includes('search_code')) LOCT.push('search_code');
  if (typeof ico !== 'undefined') ico.search_code = '🔎';
  if (typeof PD !== 'undefined') PD.patterns = 'Lista de até 12 termos literais ou regex; literal por padrão';

  if (typeof exec === 'function') {
    const prior = exec;
    exec = async function (name, args) {
      if (name === 'search_code') return searchCode(args || {});
      return prior(name, args);
    };
  }
  if (typeof sys === 'function') {
    const prior = sys;
    sys = function () {
      const base = prior();
      if (typeof CHATONLY !== 'undefined' && CHATONLY) return base;
      return base + '\nBUSCA E EFICIÊNCIA: para localizar vários símbolos/trechos, use search_code uma vez com patterns=[...], scope/glob e context=0–2; use grep só para uma busca simples. Leia vários arquivos com read_files e faça sequências de ferramentas com batch. Skills instaladas podem ser chamadas como /nome ou /plugin:nome; use use_skill para carregar a instrução completa somente quando necessária. Reconheça .agents/skills (Codex), .claude/skills e plugins/skills (Claude/compatíveis), AGENTS.md e CLAUDE.md como instruções do projeto.';
    };
  }
  window.CodeMobileAdvanced = { searchCode };
})();

/* Adaptadores declarativos para MCP, Claude Hooks e OpenAPI/Swagger legado. */
(() => {
  const plain = x => x && typeof x === 'object' && !Array.isArray(x);
  const ref = (doc, value, depth = 0) => {
    if (!plain(value) || !value.$ref || depth > 8) return value || {};
    if (!String(value.$ref).startsWith('#/')) return {};
    let cur = doc;
    for (const key of value.$ref.slice(2).split('/').map(x => x.replace(/~1/g, '/').replace(/~0/g, '~'))) cur = cur && cur[key];
    return { ...ref(doc, cur || {}, depth + 1), ...Object.fromEntries(Object.entries(value).filter(([k]) => k !== '$ref')) };
  };
  const cleanSchema = (doc, schema, depth = 0) => {
    schema = ref(doc, schema || {});
    if (depth > 4) return { type: 'string', description: 'JSON (estrutura profunda)' };
    const type = schema.type || (schema.properties ? 'object' : 'string');
    const out = { type: ['string','number','integer','boolean','object','array'].includes(type) ? type : 'string' };
    if (schema.description) out.description = String(schema.description).slice(0, 220);
    if (schema.enum) out.enum = schema.enum.slice(0, 40);
    if (schema.format) out.format = schema.format;
    if (type === 'object') {
      out.properties = {};
      for (const [k,v] of Object.entries(schema.properties || {}).slice(0, 40)) {
        if (/^[A-Za-z][\w.-]{0,63}$/.test(k)) out.properties[k] = cleanSchema(doc, v, depth + 1);
      }
      out.required = Array.isArray(schema.required) ? schema.required.filter(k => k in out.properties).slice(0, 40) : [];
      out.additionalProperties = false;
    }
    if (type === 'array') out.items = cleanSchema(doc, schema.items || {}, depth + 1);
    if (Number.isFinite(schema.minLength)) out.minLength = schema.minLength;
    if (Number.isFinite(schema.maxLength)) out.maxLength = Math.min(10000, schema.maxLength);
    if (Number.isFinite(schema.minimum)) out.minimum = schema.minimum;
    if (Number.isFinite(schema.maximum)) out.maximum = schema.maximum;
    return out;
  };
  function openApiTools(doc, pluginName = 'openapi') {
    if (!plain(doc) || (!doc.openapi && !doc.swagger)) throw new Error('Documento não parece OpenAPI 2.x ou 3.x.');
    const v3 = String(doc.openapi || '').startsWith('3.');
    let base = '';
    if (v3) {
      const s = doc.servers && doc.servers[0];
      base = s && s.url || '';
      for (const [k,x] of Object.entries((s && s.variables) || {})) base = base.replace(new RegExp('\\{' + k.replace(/[.*+?^${}()|[\\]\\]/g, '\\$&') + '\\}', 'g'), String(x.default || ''));
    } else {
      const host = doc.host || '';
      const scheme = (doc.schemes && doc.schemes[0]) || 'https';
      base = host ? scheme + '://' + host + (doc.basePath || '') : (doc.basePath || '');
    }
    const schemes = v3 ? (doc.components && doc.components.securitySchemes || {}) : (doc.securityDefinitions || {});
    const globalSecurity = doc.security || [];
    const out = [];
    const verbs = ['get','post','put','patch','delete','options','head'];
    for (const [path, item] of Object.entries(doc.paths || {})) {
      for (const method of verbs) {
        const op = item && item[method]; if (!plain(op)) continue;
        const operationId = String(op.operationId || (method + '_' + path.replace(/[^A-Za-z0-9]+/g, '_'))).replace(/[^A-Za-z0-9_-]/g, '_').slice(0, 56);
        const params = [...(item.parameters || []), ...(op.parameters || [])].map(x => ref(doc, x));
        const props = {}, fields = {}, required = [];
        for (const p of params) {
          if (!p || !p.name || !['path','query','header','cookie'].includes(p.in)) continue;
          const schema = cleanSchema(doc, p.schema || { type: p.type || 'string', enum: p.enum, description: p.description });
          props[p.name] = { ...schema, description: String(p.description || schema.description || p.name).slice(0, 180) };
          fields[p.name] = { in: p.in, name: p.name };
          if (p.required || p.in === 'path') required.push(p.name);
        }
        let bodySchema = null;
        if (v3 && op.requestBody) {
          const rb = ref(doc, op.requestBody); const content = rb.content || {};
          const media = content['application/json'] || content['application/*+json'] || content[Object.keys(content).find(k => /json/i.test(k))];
          if (media && media.schema) bodySchema = cleanSchema(doc, media.schema);
        } else if (!v3) {
          const bp = params.find(p => p && p.in === 'body');
          if (bp) bodySchema = cleanSchema(doc, bp.schema || {});
          else {
            const form = params.filter(p => p && (p.in === 'formData'));
            if (form.length) { bodySchema = { type: 'object', properties: {}, required: [], additionalProperties: false }; for (const p of form) { bodySchema.properties[p.name] = cleanSchema(doc, { type: p.type || 'string', description: p.description }); fields[p.name] = { in: 'body', name: p.name }; if (p.required) bodySchema.required.push(p.name); } }
          }
        }
        if (bodySchema) {
          if (bodySchema.type === 'object') {
            for (const [k,v] of Object.entries(bodySchema.properties || {})) {
              if (props[k]) continue;
              props[k] = v; fields[k] = { in: 'body', name: k };
              if ((bodySchema.required || []).includes(k)) required.push(k);
            }
          } else { props.body = bodySchema; fields.body = { in: 'body', name: 'body' }; if (op.requestBody && op.requestBody.required) required.push('body'); }
        }
        const sec = op.security || globalSecurity;
        const auth = [];
        for (const entry of sec || []) for (const key of Object.keys(entry || {})) {
          const sc = schemes[key]; if (!sc) continue;
          if (sc.type === 'apiKey' || sc.type === 'http' || sc.type === 'basic' || sc.type === 'oauth2' || sc.type === 'openIdConnect') auth.push({ name: key, type: sc.type, scheme: sc.scheme, in: sc.in, paramName: sc.name });
        }
        const consequential = op['x-openai-isConsequential'];
        const url = base ? (base.replace(/\/$/, '') + '/' + path.replace(/^\//, '')) : path;
        out.push({
          name: operationId,
          description: String(op.summary || op.description || operationId).slice(0, 300),
          method: method.toUpperCase(), url,
          parameters: { type: 'object', properties: props, required: [...new Set(required)], additionalProperties: false },
          readOnly: method === 'get' && consequential !== true,
          confirm: consequential !== false,
          openapi: { path, fields, security: auth, operationId, tags: (op.tags || []).slice(0, 8), version: v3 ? '3' : '2' }
        });
        if (out.length >= 60) return out;
      }
    }
    if (!out.length) throw new Error('A especificação OpenAPI não contém operações HTTP reconhecíveis.');
    return out;
  }
  function mcpServers(config) {
    const root = config && (config.mcpServers || config.servers || config);
    const out = [];
    for (const [name, raw] of Object.entries(root || {})) {
      if (!plain(raw)) continue;
      const url = raw.url || raw.endpoint || '';
      if (/^https?:\/\//i.test(url)) out.push({ name, type: 'http', url, headers: raw.headers || {}, token: raw.token || '' });
      else if (raw.command) out.push({ name, type: 'stdio', command: String(raw.command), args: Array.isArray(raw.args) ? raw.args.map(String) : [], env: raw.env || {}, cwd: raw.cwd || '' });
    }
    return out;
  }
  function hookConfig(doc) {
    const root = doc && (doc.hooks || doc);
    if (!plain(root)) return {};
    const valid = {};
    const events = ['SessionStart','UserPromptSubmit','PreToolUse','PostToolUse','PermissionRequest','Notification','Stop','SubagentStart','SubagentStop','PreCompact','PostCompact'];
    for (const e of events) if (Array.isArray(root[e])) valid[e] = root[e].filter(x => plain(x)).slice(0, 20).map(x => ({
      matcher: String(x.matcher || ''),
      hooks: (Array.isArray(x.hooks) ? x.hooks : []).filter(h => plain(h) && h.type === 'command' && typeof h.command === 'string').slice(0, 8).map(h => ({ type: 'command', command: h.command.slice(0, 2000), timeout: Math.max(1, Math.min(120, Number(h.timeout) || 60)) }))
    })).filter(x => x.hooks.length);
    return valid;
  }
  function matcherMatches(matcher, subject) {
    if (!matcher) return true;
    const s = String(subject || '');
    try { return new RegExp(String(matcher), 'i').test(s); }
    catch (_) {
      return String(matcher).split('|').some(part => {
        part = part.trim(); if (!part) return false;
        try { return new RegExp('^' + part.replace(/[.*+?^${}()|[\]\\]/g, '\\$&').replace(/\*/g, '.*') + '$', 'i').test(s); }
        catch (__) { return part.toLowerCase() === s.toLowerCase(); }
      });
    }
  }
  function parseText(text) {
    try { return JSON.parse(text); } catch (_) {}
    if (typeof window !== 'undefined' && window.jsyaml && window.jsyaml.load) return window.jsyaml.load(text);
    throw new Error('Não é JSON válido. Para YAML, o pacote local js-yaml precisa estar carregado.');
  }
  window.CMPluginRuntime = { openApiTools, mcpServers, hookConfig, matcherMatches, parseText };
})();

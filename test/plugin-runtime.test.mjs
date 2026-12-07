import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import path from 'node:path';

const root=path.resolve(new URL('..',import.meta.url).pathname);
const runtimeCode=fs.readFileSync(path.join(root,'modulos/plugin-runtime.js'),'utf8');
function runtime(){const window={};vm.runInNewContext(runtimeCode,{window,URL,RegExp,JSON,Object,Array,String,Number,Math,Error});return window.CMPluginRuntime}

test('OpenAPI 3 converte path/query/body in ferramentas tipadas',()=>{
  const r=runtime();
  const tools=r.openApiTools({openapi:'3.0.3',info:{title:'Sample'},servers:[{url:'https://api.example.com/v1'}],components:{securitySchemes:{Bearer:{type:'http',scheme:'bearer'}}},paths:{
    '/things/{thingId}':{
      get:{operationId:'getThing',summary:'Get a thing',security:[{Bearer:[]}],parameters:[{name:'thingId',in:'path',required:true,schema:{type:'string'}},{name:'verbose',in:'query',schema:{type:'boolean'}}]},
      post:{operationId:'updateThing',summary:'Update a thing','x-openai-isConsequential':true,requestBody:{required:true,content:{'application/json':{schema:{type:'object',properties:{name:{type:'string'},meta:{type:'object',properties:{active:{type:'boolean'}}}},required:['name']}}}}}
    }
  }},'Sample');
  assert.equal(tools.length,2);
  const get=tools.find(x=>x.name==='getThing');
  assert.equal(get.url,'https://api.example.com/v1/things/{thingId}');
  assert.equal(get.parameters.required.join(','),'thingId');
  assert.equal(get.openapi.fields.thingId.in,'path');
  assert.equal(get.openapi.fields.verbose.in,'query');
  assert.equal(get.openapi.security[0].type,'http');
  assert.equal(get.readOnly,true);
  const post=tools.find(x=>x.name==='updateThing');
  assert.equal(post.method,'POST');
  assert.equal(post.confirm,true);
  assert.equal(post.parameters.properties.meta.type,'object');
  assert.equal(post.parameters.required.join(','),'name');
});

test('Swagger 2 legado gera endpoint HTTPS e reconhece apiKey',()=>{
  const r=runtime();const tools=r.openApiTools({swagger:'2.0',host:'api.example.com',schemes:['https'],basePath:'/v1',securityDefinitions:{Key:{type:'apiKey',name:'X-Key',in:'header'}},paths:{'/items':{get:{operationId:'listItems',security:[{Key:[]}],parameters:[{name:'limit',in:'query',type:'integer'}]}}}});
  assert.equal(tools[0].url,'https://api.example.com/v1/items');
  assert.equal(tools[0].openapi.security[0].type,'apiKey');
  assert.equal(tools[0].parameters.properties.limit.type,'integer');
});

test('configuração MCP importa STDIO e Streamable HTTP',()=>{
  const r=runtime();const servers=r.mcpServers({mcpServers:{local:{command:'npx',args:['-y','@demo/server'],env:{MODE:'safe'},cwd:'tools'},remote:{type:'http',url:'https://example.com/mcp',headers:{Authorization:'Bearer test'}}}});
  assert.equal(servers.length,2);
  assert.equal(servers[0].type,'stdio');assert.equal(servers[0].command,'npx');assert.equal(servers[0].args[1],'@demo/server');
  assert.equal(servers[1].type,'http');assert.equal(servers[1].url,'https://example.com/mcp');
});

test('hooks Claude command são normalizados e regex matcher funciona',()=>{
  const r=runtime();const hooks=r.hookConfig({hooks:{PreToolUse:[{matcher:'Bash|Write',hooks:[{type:'command',command:'node hook.js',timeout:300},{type:'prompt',prompt:'ignored'}]}],Stop:[{hooks:[{type:'command',command:'echo done'}]}]}});
  assert.equal(hooks.PreToolUse[0].hooks.length,1);assert.equal(hooks.PreToolUse[0].hooks[0].timeout,120);
  assert.equal(r.matcherMatches('Bash|Write','Bash'),true);assert.equal(r.matcherMatches('Bash|Write','Write'),true);assert.equal(r.matcherMatches('Bash|Write','Read'),false);
  assert.equal(hooks.Stop[0].hooks[0].command,'echo done');
});

test('runtime Android, hooks opt-in e workflow obrigatório estão conectados',()=>{
  const html=fs.readFileSync(path.join(root,'www/index.html'),'utf8');
  const java=fs.readFileSync(path.join(root,'native/ShellPlugin.java'),'utf8');
  const wf=fs.readFileSync(path.join(root,'.github/workflows/apk.yml'),'utf8');
  assert.match(java,/@PluginMethod\s+public void stdioStart/);
  assert.match(java,/@PluginMethod\s+public void stdioWrite/);
  assert.match(java,/@PluginMethod\s+public void stdioSync/);
  assert.match(java,/boolean delta = call\.getBoolean\(\"delta\", false\)/);
  assert.match(java,/call\.getArray\(\"deletedFiles\"/);
  assert.match(java,/@PluginMethod\s+public void httpRequest/);
  assert.match(java,/OkHttpClient\.Builder\(\)/);
  assert.match(java,/callTimeout\(60,TimeUnit\.SECONDS\)/);
  assert.match(java,/followRedirects\(false\)/);
  assert.match(java,/\"PATCH\"/);
  assert.match(fs.readFileSync(path.join(root,'android/app/build.gradle'),'utf8'),/com\.squareup\.okhttp3:okhttp:5\.5\.1/);
  assert.match(html,/stdioStart\(/);assert.match(html,/stdioSync\(/);assert.match(html,/async function stdioMergeDiff/);
  assert.match(html,/SHP\.httpRequest\(/);assert.match(html,/pluginFetchText\(/);assert.match(html,/Legacy HTTP Bearer/);
  assert.match(html,/runClaudeHooks\('PreToolUse'/);
  assert.match(html,/hooksEnabled:false/);assert.match(html,/Autorizar hooks executáveis/);
  assert.match(html,/try\{await mcpConnect\(sv\)\}catch\(e\)\{sv\.err=e\.message\}/);
  assert.match(html,/pluginOpenApiImport/);assert.match(html,/Parâmetros cookie ainda não são suportados/);assert.match(wf,/Linux embutido \(obrigatório/);
  assert.doesNotMatch(wf,/continue-on-error:\s*true\s*\n\s*run: bash native\/setup-linux/);
});

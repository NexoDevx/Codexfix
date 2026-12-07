import test from 'node:test';import assert from 'node:assert';import {spawn} from 'node:child_process';import fs from 'node:fs';import os from 'node:os';import path from 'node:path';
test('API de pastas do servidor: lista, lê, grava e bloqueia fora do HOME', async()=>{
 const h=fs.mkdtempSync(path.join(os.tmpdir(),'cmh-')),d=fs.mkdtempSync(path.join(os.tmpdir(),'cmd-'));fs.mkdirSync(h+'/p/src',{recursive:true});fs.writeFileSync(h+'/p/src/a.js','hi');fs.writeFileSync(h+'/p/x.bin',Buffer.from([0,1]));
 const port=8790+Math.floor(Math.random()*90),c=spawn('node',['server.mjs'],{env:{...process.env,HOME:h,CM_DATA:d,PORT:port},stdio:['ignore','pipe','ignore']});
 let out='';c.stdout.on('data',x=>out+=x);try{
  for(let i=0;i<40&&!/Token/.test(out);i++)await new Promise(r=>setTimeout(r,100));
  const tok=out.split('Token')[1].split(': ').pop().trim(),B='http://localhost:'+port,H={Authorization:'Bearer '+tok,'content-type':'application/json'};
  const g=async u=>(await fetch(B+u,{headers:H})).json();
  assert.deepEqual((await g('/api/ls?path='+fs.realpathSync(h))).dirs,['p']);
  const r=await g('/api/dirread?path='+fs.realpathSync(h+'/p'));assert.equal(r.files['src/a.js'],'hi');assert.equal(r.skipped,1);
  const w=await (await fetch(B+'/api/dirwrite',{method:'POST',headers:H,body:JSON.stringify({path:h+'/p',files:{'src/b.js':'x','../../evil':'y'}})})).json();
  assert.equal(w.count,1);assert.ok(fs.existsSync(h+'/p/src/b.js'));assert.ok(!fs.existsSync(h+'/../evil'));
  assert.ok((await g('/api/ls?path=/etc')).error);
 }finally{c.kill()}});


test('workspace Android usa o seletor nativo SAF e não abre seletor de pasta web', async()=>{
 const root=path.resolve(path.dirname(new URL(import.meta.url).pathname),'..');
 const html=fs.readFileSync(path.join(root,'www/index.html'),'utf8');
 const java=fs.readFileSync(path.join(root,'native/FolderPlugin.java'),'utf8');
 const mainActivity=fs.readFileSync(path.join(root,'android/app/src/main/java/com/codemobile/app/MainActivity.java'),'utf8');
 const workflow=fs.readFileSync(path.join(root,'.github/workflows/apk.yml'),'utf8');
 const add=html.match(/async function lnkAdd\(\)\{[\s\S]*?\n\}/)?.[0]||'';
 assert.ok(add.includes('FLP.pick()'),'a montagem deve chamar o plugin nativo Folder');
 assert.ok(html.includes('C.Plugins&&C.Plugins.Folder'),'deve reconhecer o plugin Android registrado em Capacitor.Plugins');
 assert.ok(add.includes('ANDROID_NATIVE'),'a montagem deve exigir Android nativo');
 assert.ok(!add.includes('showDirectoryPicker'),'não deve abrir o seletor web');
 assert.ok(!/showDirectoryPicker\s*\(/.test(html),'nenhum fluxo do app pode abrir seletor web de pastas');
 assert.ok(!add.includes("kind='fsa'"),'novos workspaces não podem usar File System Access API');
 assert.ok(java.includes('Intent.ACTION_OPEN_DOCUMENT_TREE'),'o plugin deve abrir o seletor Android de pastas');
 assert.ok(java.includes('takePersistableUriPermission'),'a permissão SAF deve sobreviver ao fechamento do app');
 assert.ok(java.includes('FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION'),'o acesso deve permitir leitura e gravação');
 assert.ok(mainActivity.includes('registerPlugin(FolderPlugin.class)'),'FolderPlugin precisa ser registrado na MainActivity');
 assert.ok(workflow.includes('bash native/setup-folder.sh'),'o workflow deve instalar o plugin nativo antes do build');
});

import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
const root=path.join(path.dirname(fileURLToPath(import.meta.url)),'..');
const src=path.join(root,'node_modules','js-yaml','dist','js-yaml.min.js');
const dst=path.join(root,'www','vendor','js-yaml.min.js');
if(!fs.existsSync(src)){console.warn('js-yaml ainda não instalado; YAML será ativado após npm install.');process.exit(0)}
fs.mkdirSync(path.dirname(dst),{recursive:true});fs.copyFileSync(src,dst);console.log('Vendorizado js-yaml em www/vendor.');

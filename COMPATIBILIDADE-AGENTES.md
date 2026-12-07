# Compatibilidade de agentes, plugins e skills

O CodeMobile usa um formato interno comum e importa estruturas declarativas dos ecossistemas de agentes. O objetivo é deixar as instruções reutilizáveis disponíveis no projeto, sem executar automaticamente código baixado de terceiros.

## Skills e atalhos

- **Codex:** reconhece `AGENTS.md`, `.agents/skills/<nome>/SKILL.md` e manifestos `.codex-plugin/plugin.json` com `skills` e `.mcp.json`.
- **Claude Code:** reconhece `CLAUDE.md`, `.claude/skills/<nome>/SKILL.md`, manifestos `.claude-plugin/plugin.json`, comandos `commands/*.md` e pastas de skills de plugins.
- **OpenAI/ChatGPT/Codex portátil:** importa o manifesto raiz `plugin.json`, `skills/` e `mcp.json`; também emite um pacote portátil em `plugins/<nome>/` e manifestos de compatibilidade Claude/Codex. O formato legado `.codex-plugin/plugin.json` também é reconhecido.
- **Compatibilidade comum:** também lê `skills/<nome>/SKILL.md` e skills dentro de diretórios de plugins.
- Após instalar uma skill pelo gerenciador do CodeMobile, ela pode ser invocada por `/nome`; também é criado o alias com namespace `/plugin:nome` quando disponível. `use_skill` carrega o conteúdo completo sob demanda.
- `create_skill` escreve em `.agents/skills`, `.claude/skills` e no diretório legado `skills/` para permitir descoberta por clientes diferentes.

## Plugins, MCP, Claude Hooks e OpenAPI

O app executa recursos de integração no APK Android, com o runtime Alpine/PRoot embutido. O build do GitHub Actions exige `ShellPlugin`, biblioteca proot e rootfs Alpine; a opção Linux não é silenciosamente removida do APK. O runtime instala Node.js/npm/npx, Python/pip, Git, Bash, curl, jq e ripgrep na primeira configuração.

- **MCP Streamable HTTP:** conexão remota já suportada.
- **MCP STDIO:** inicia o comando configurado como processo persistente no Alpine, passa JSON-RPC delimitado por linha por stdin/stdout e lê logs por stderr. Negocia versões MCP atuais e legadas (`2025-03-26`, `2024-11-05`, `2024-10-07`). Aceita comando, argumentos, env e cwd relativo ao projeto. Arquivos alterados/criados/excluídos pelo servidor são sincronizados de volta após cada chamada. Há limite de cinco processos simultâneos; o usuário autoriza o primeiro início e pode pará-los ou reconectá-los pelo menu MCP. `npx` baixa pacotes quando solicitado.
- **Claude Hooks:** importa `hooks/hooks.json`, `.claude-plugin/hooks/hooks.json` ou referência `hooks` no manifesto. Executa hooks `type: command` nos eventos `SessionStart`, `UserPromptSubmit`, `PreToolUse`, `PostToolUse` e `Stop`. O JSON de contexto vai pelo stdin; `CLAUDE_PROJECT_DIR` e `CLAUDE_PLUGIN_ROOT` são definidos. Um hook `PreToolUse` pode bloquear a ferramenta com código 2 ou `decision: block`. Hooks são desativados por padrão; ativar exige mostrar os comandos e confirmação expressa. Outros tipos de hook (prompt, agent e HTTP) e eventos sem integração no ciclo do app permanecem não executados.
- **OpenAPI/Swagger e GPT Actions legadas:** importar pelo menu Plugins → Importar OpenAPI/Swagger, colar JSON/YAML ou apontar para uma URL HTTPS, ou deixar o importador encontrar `openapi.json`, `.yaml`, `.yml`, `swagger.json` ou `ai-plugin.json`. Cada operação vira uma ferramenta com parâmetros path/query/header/body. Suporta API key, HTTP Basic, Bearer e token OAuth2 inserido manualmente; também lê `auth.type`/`authorization_type` dos manifestos legados (`user_http`, `service_http`, `oauth`). Credenciais ficam somente em memória durante a sessão; o app não implementa o fluxo interativo OAuth authorization-code/refresh nem upload multipart. No APK, o transporte nativo OkHttp evita CORS do WebView e suporta GET, HEAD, POST, PUT, PATCH, DELETE e OPTIONS; no navegador, o endpoint precisa liberar CORS. Redirecionamentos automáticos, HTTP sem TLS, localhost, endereços privados e parâmetros `cookie` são recusados. As respostas e corpos são limitados a 1 MB. Autenticação OAuth authorization-code/refresh, multipart e parâmetros cookie ainda não são implementados.
- **Instalação segura por padrão:** importar um plugin não executa seus scripts. MCP STDIO pede autorização ao iniciar; hooks command ficam desligados até habilitação explícita. Ferramentas OpenAPI mutáveis mostram dados enviados e pedem confirmação. O servidor MCP pode modificar arquivos do workspace; as mudanças voltam para os arquivos do projeto.

**Limite de segurança:** PRoot é uma camada de compatibilidade de processo, não um sandbox endurecido. Processos autorizados têm acesso de leitura/escrita ao workspace do projeto e à rede dentro do ambiente Linux. Só execute servidores e hooks de fontes em que confia. Dependências de plugin não são instaladas automaticamente; instale-as conscientemente no terminal e evite scripts `postinstall`. Binários/SDKs que dependem de APIs Android privilegiadas, USB/ADB, arquitetura diferente de ARM64 ou serviços nativos podem não funcionar.

## Busca e economia de tokens

- `search_code` procura até 12 trechos/padrões numa só chamada, com filtros `scope`/`glob`, regex opcional e contexto de linhas configurável.
- `read_files` lê múltiplos arquivos/pastas em uma chamada.
- `batch` encadeia várias ferramentas em uma chamada.
- `use_skill` segue descoberta progressiva: o agente recebe nomes/descrições e carrega a skill completa somente quando ela é relevante.

## Pastas originais

A seleção de pasta cria um workspace direto, com caminhos relativos à raiz escolhida. O conteúdo completo fica em cache de trabalho em memória; a persistência local grava apenas o vínculo e um diário pequeno de arquivos pendentes. Alterações e exclusões são sincronizadas automaticamente para a pasta original. Antes de sobrescrever, o app compara o conteúdo original com o snapshot inicial e bloqueia conflitos externos. Arquivos binários, maiores que o limite ou além da quantidade máxima não são importados nem alterados.

A seleção de pastas é exclusiva do APK Android e abre o seletor nativo do sistema (`ACTION_OPEN_DOCUMENT_TREE`, Storage Access Framework). O app não usa seletor HTML nem `showDirectoryPicker` para criar novos workspaces. A permissão de leitura/gravação é persistida pelo Android para continuar funcionando após fechar o app. Ao desconectar, o workspace é removido do app; a pasta original permanece intacta. Workspaces web antigos podem continuar listados, mas novas pastas só podem ser montadas pelo APK Android.

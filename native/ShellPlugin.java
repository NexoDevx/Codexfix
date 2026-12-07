package com.codemobile.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Build;
import android.system.Os;
import android.system.OsConstants;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import okhttp3.*;
import java.util.zip.GZIPInputStream;

/** Linux embutido: Alpine (rootfs) rodando via proot, tudo dentro do app. Sem servidor, sem Termux. */
@CapacitorPlugin(name = "Shell")
public class ShellPlugin extends Plugin {
  private static final int RUNTIME_VERSION = 4;
  private static final Set<String> IGN = new HashSet<>(Arrays.asList("node_modules", ".git", ".cache", ".npm", "__pycache__", ".venv"));
  private static final Map<String, StdioSession> STDIO = new ConcurrentHashMap<>();
  private static final class StdioSession {
    final String id, project; final Process process; final File base; final Map<String,String> baseline;
    StdioSession(String id,String project,Process process,File base,Map<String,String> baseline){this.id=id;this.project=project;this.process=process;this.base=base;this.baseline=baseline;}
  }

  private File root() { return new File(getContext().getFilesDir(), "alpine"); }
  private File lib(String n) { return new File(getContext().getApplicationInfo().nativeLibraryDir, n); }
  // .ok sozinho não basta: versões anteriores marcavam a instalação mesmo com
  // um rootfs/ambiente de PRoot incompatível. A versão força uma reinstalação limpa.
  private boolean ready() {
    try {
      File r = root();
      File ok = new File(r, ".ok");
      File version = new File(r, ".runtime-version");
      return ok.isFile() && version.isFile() &&
        Integer.parseInt(new String(readAll(version), StandardCharsets.UTF_8).trim()) == RUNTIME_VERSION;
    } catch (Exception e) { return false; }
  }

  /** Opções comuns para teste, comandos do terminal e servidores MCP STDIO. */
  private List<String> prootArgs(File rootfs, File workspace, String cwd, File tmp) {
    List<String> a = new ArrayList<>(Arrays.asList(
      lib("libproot.so").getPath(), "-0", "--link2symlink", "--kill-on-exit",
      "-r", rootfs.getPath(), "-b", "/dev", "-b", "/proc"));
    if (new File("/sys").isDirectory()) { a.add("-b"); a.add("/sys"); }
    File devShm = new File(tmp, "dev-shm");
    devShm.mkdirs();
    new File(rootfs, "dev/shm").mkdirs();
    a.add("-b"); a.add(devShm.getPath() + ":/dev/shm");
    if (workspace != null) { a.add("-b"); a.add(workspace.getPath() + ":/work"); }
    a.add("-w"); a.add(cwd == null || cwd.isEmpty() ? "/" : cwd);
    return a;
  }

  private void configureProotEnv(ProcessBuilder pb, File tmp, boolean noSeccomp) {
    tmp.mkdirs();
    Map<String, String> env = pb.environment(); env.clear();
    env.put("PROOT_LOADER", lib("libproot-loader.so").getPath());
    env.put("PROOT_TMP_DIR", tmp.getPath());
    // Por padrão, deixa o seccomp opcional do PRoot ativo. Só desliga como fallback
    // quando o teste inicial deste aparelho comprovar que é necessário.
    if (noSeccomp) env.put("PROOT_NO_SECCOMP", "1");
    env.put("HOME", "/root");
    env.put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
    env.put("TERM", "dumb"); env.put("LANG", "C.UTF-8"); env.put("LC_ALL", "C.UTF-8");
    env.put("TMPDIR", "/tmp"); env.put("CI", "1"); env.put("PAGER", "cat");
    env.put("GIT_PAGER", "cat"); env.put("GIT_TERMINAL_PROMPT", "0"); env.put("GIT_EDITOR", "true");
    env.put("PYTHONUNBUFFERED", "1");
  }

  private boolean runSelfTest(File r, boolean noSeccomp, StringBuilder captured) throws Exception {
    File tmp = new File(getContext().getCacheDir(), "proot-tmp");
    List<String> a = prootArgs(r, null, "/", tmp);
    a.addAll(Arrays.asList("/bin/sh", "-c",
      "printf 'CODEMOBILE_RUNTIME_OK\n'; uname -m; test -x /bin/sh; test -r /proc/self/status; test -d /dev; test -d /sys"));
    ProcessBuilder pb = new ProcessBuilder(a); pb.redirectErrorStream(true);
    configureProotEnv(pb, tmp, noSeccomp);
    final Process process = pb.start();
    final StringBuilder output = new StringBuilder();
    Thread reader = new Thread(() -> {
      try (InputStream in = process.getInputStream()) {
        byte[] b = new byte[4096]; int n;
        while ((n = in.read(b)) > 0) synchronized (output) {
          output.append(new String(b, 0, n, StandardCharsets.UTF_8));
          if (output.length() > 12000) output.delete(0, output.length() - 12000);
        }
      } catch (IOException ignored) { }
    }, "proot-self-test-output");
    reader.setDaemon(true); reader.start();
    long deadline = System.currentTimeMillis() + 25000L;
    int exit = Integer.MIN_VALUE;
    while (System.currentTimeMillis() < deadline) {
      try { exit = process.exitValue(); break; }
      catch (IllegalThreadStateException running) {
        try { Thread.sleep(50L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
      }
    }
    if (exit == Integer.MIN_VALUE) {
      process.destroy();
      long stop = System.currentTimeMillis() + 1500L;
      while (System.currentTimeMillis() < stop) {
        try { exit = process.exitValue(); break; }
        catch (IllegalThreadStateException running) { try { Thread.sleep(50L); } catch (InterruptedException ignored) { break; } }
      }
    }
    reader.join(2000L);
    String text; synchronized (output) { text = output.toString(); }
    captured.append("PRoot seccomp fallback=").append(noSeccomp)
      .append(". exit=").append(exit == Integer.MIN_VALUE ? "timeout" : String.valueOf(exit))
      .append("\n").append(text);
    return exit == 0 && text.contains("CODEMOBILE_RUNTIME_OK") && text.contains("aarch64");
  }

  /** Usa os DNS ativos do Android; IPs públicos são fallback para aparelhos antigos/offline. */
  private void refreshResolverConfig(File rootfs) throws IOException {
    StringBuilder config = new StringBuilder();
    if (Build.VERSION.SDK_INT >= 23) {
      try {
        ConnectivityManager cm = (ConnectivityManager) getContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        Network active = cm == null ? null : cm.getActiveNetwork();
        LinkProperties links = (cm == null || active == null) ? null : cm.getLinkProperties(active);
        if (links != null) for (InetAddress dns : links.getDnsServers()) {
          String address = dns.getHostAddress();
          if (address != null && !address.isEmpty()) {
            int scope = address.indexOf('%');
            if (scope >= 0) address = address.substring(0, scope);
            config.append("nameserver ").append(address).append('\n');
          }
        }
      } catch (Exception ignored) { }
    }
    if (config.length() == 0) config.append("nameserver 1.1.1.1\nnameserver 8.8.8.8\n");
    config.append("options timeout:3 attempts:2\n");
    File etc = new File(rootfs, "etc"); etc.mkdirs();
    try (FileOutputStream out = new FileOutputStream(new File(etc, "resolv.conf"))) {
      out.write(config.toString().getBytes(StandardCharsets.UTF_8));
    }
  }

  private boolean hasRootfs() { try { getContext().getAssets().open("rootfs.bin").close(); return true; } catch (IOException e) { return false; } }

  @PluginMethod
  public void status(PluginCall call) {
    JSObject o = new JSObject();
    o.put("available", lib("libproot.so").exists() && lib("libproot-loader.so").exists() && hasRootfs());
    o.put("ready", ready()); o.put("runtimeVersion", RUNTIME_VERSION);
    o.put("toolsReady", new File(root(), "root/.codemobile-tools-ready").exists());
    o.put("lib", lib("libproot.so").exists()); o.put("loader", lib("libproot-loader.so").exists()); o.put("rootfs", hasRootfs());
    call.resolve(o);
  }

  /** apaga o Linux embutido (o projeto não é afetado) para reinstalar do zero */
  @PluginMethod
  public void reset(final PluginCall call) {
    new Thread(() -> { deleteRec(root()); call.resolve(); }).start();
  }


  @PluginMethod
  public void install(final PluginCall call) {
    new Thread(() -> {
      try {
        File r = root();
        if (!ready()) {
          deleteRec(r); r.mkdirs();
          try (InputStream in = getContext().getAssets().open("rootfs.bin")) { untar(in, r); }
          new File(r, "tmp").mkdirs(); new File(r, "work").mkdirs(); new File(r, "root").mkdirs();
          new File(r, "etc").mkdirs(); new File(r, "dev/pts").mkdirs(); new File(r, "dev/shm").mkdirs();
          new File(r, "proc").mkdirs(); new File(r, "sys").mkdirs();
          refreshResolverConfig(r);
          StringBuilder diagnostic = new StringBuilder();
          boolean ok = runSelfTest(r, false, diagnostic);
          if (!ok) {
            diagnostic.append("\nTentando compatibilidade sem seccomp...\n");
            ok = runSelfTest(r, true, diagnostic);
            if (ok) new File(r, ".proot-no-seccomp").createNewFile();
          }
          if (!ok) {
            deleteRec(r);
            String t = diagnostic.toString();
            call.reject("O Linux foi extraído, mas o PRoot não passou no teste real (shell ARM64, /proc e mounts).\n" +
              (t.length() > 2200 ? t.substring(t.length() - 2200) : t));
            return;
          }
          try (FileOutputStream v = new FileOutputStream(new File(r, ".runtime-version"))) {
            v.write(String.valueOf(RUNTIME_VERSION).getBytes(StandardCharsets.UTF_8));
          }
          new File(r, ".ok").createNewFile();
        }
        JSObject o = new JSObject(); o.put("ready", true); call.resolve(o);
      } catch (Exception e) { call.reject("Falha ao instalar o Linux embutido: " + e); }
    }).start();
  }

  @PluginMethod
  public void exec(final PluginCall call) {
    new Thread(() -> {
      try {
        if (!ready()) { call.reject("Linux embutido não instalado"); return; }
        refreshResolverConfig(root());
        String cmd = call.getString("cmd", "");
        if (cmd == null || cmd.trim().isEmpty()) { call.reject("cmd vazio"); return; }
        String raw = call.getString("project", "projeto");
        String project = raw.replaceAll("[^\\w.-]+", "_").replaceAll("^\\.+", "_");
        if (project.length() > 48) project = project.substring(0, 48);
        if (project.isEmpty()) project = "projeto";
        if (!project.equals(raw)) project += "-" + sha8(raw);   // nomes diferentes nunca colidem
        int to = Math.max(1, Math.min(call.getInt("timeout", 60), 600));
        File base = new File(getContext().getFilesDir(), "ws/" + project); base.mkdirs();

        // 1) projeto (memória do app) -> pasta no disco; suporta snapshot completo e deltas.
        File mf = manifestFile(project); mf.getParentFile().mkdirs();
        Set<String> man = readManifest(project);
        boolean delta = call.getBoolean("delta", false);
        Set<String> keep = new HashSet<>(); if (delta) keep.addAll(man);
        String baseCanon = base.getCanonicalPath() + File.separator;
        Map<String, String> disk = new TreeMap<>(); walk(base, "", disk);
        JSObject files = call.getObject("files", new JSObject());
        Iterator<String> it = files.keys();
        while (it.hasNext()) {
          String k = it.next();
          if (!safeRelPath(k)) continue;
          String v = files.optString(k, "");
          keep.add(k);
          if (!v.equals(disk.get(k))) {
            File f = new File(base, k); File parent = f.getParentFile(); if (parent != null) parent.mkdirs();
            if (!f.getCanonicalPath().startsWith(baseCanon) || isLink(f)) continue;
            write(f, v);
          }
        }
        JSArray deletedFiles = call.getArray("deletedFiles", new JSArray());
        if (deletedFiles != null) for (int i = 0; i < deletedFiles.length(); i++) {
          Object item = deletedFiles.get(i); if (!(item instanceof String)) continue; String k = (String)item;
          if (!safeRelPath(k)) continue; keep.remove(k); File f = new File(base, k);
          if (f.getCanonicalPath().startsWith(baseCanon) && !isLink(f)) f.delete();
        }
        for (String k : man) if (!keep.contains(k)) {
          File f = new File(base, k); if (f.getCanonicalPath().startsWith(baseCanon) && !isLink(f)) f.delete();
        }
        writeManifest(project, keep);
        Map<String, String> before = new TreeMap<>(); walk(base, "", before);

        // 2) roda no Alpine via proot
        File tmp = new File(getContext().getCacheDir(), "proot-tmp"); tmp.mkdirs();
        String cwd = safeCwd(call.getString("cwd", ""));
        String workDir = "/work" + (cwd.isEmpty() ? "" : "/" + cwd);
        List<String> a = prootArgs(root(), base, workDir, tmp);
        a.addAll(Arrays.asList("/bin/sh", "-c", cmd));
        ProcessBuilder pb = new ProcessBuilder(a); pb.redirectErrorStream(true);
        boolean noSeccomp = new File(root(), ".proot-no-seccomp").isFile();
        configureProotEnv(pb, tmp, noSeccomp);
        Map<String, String> env = pb.environment();
        JSObject extraEnv = call.getObject("env", new JSObject());
        if (extraEnv != null) { Iterator<String> ei = extraEnv.keys(); while (ei.hasNext()) { String k=ei.next(); if (k.matches("[A-Z_][A-Z0-9_]{0,63}") && !k.startsWith("PROOT_") && !k.equals("LD_PRELOAD") && !k.equals("LD_LIBRARY_PATH")) env.put(k, extraEnv.optString(k, "")); } }
        final Process p = pb.start();
        String stdin = call.getString("stdin", "");
        if (stdin != null && !stdin.isEmpty()) { try (OutputStream pin=p.getOutputStream()) { pin.write(stdin.getBytes(StandardCharsets.UTF_8)); pin.flush(); } }
        else { try { p.getOutputStream().close(); } catch (Exception ignored) {} }
        final StringBuilder sb = new StringBuilder();
        Thread rd = new Thread(() -> {
          try (InputStream in = p.getInputStream()) {
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0) { synchronized (sb) { sb.append(new String(buf, 0, n, StandardCharsets.UTF_8)); if (sb.length() > 60000) sb.delete(0, sb.length() - 30000); } }
          } catch (IOException e) { }
        });
        rd.start();
        long end = System.currentTimeMillis() + to * 1000L; boolean timedOut = false; int code = -1;
        while (true) {
          try { code = p.exitValue(); break; }
          catch (IllegalThreadStateException e) {
            if (System.currentTimeMillis() > end) { timedOut = true; p.destroy(); break; }
            try { Thread.sleep(80); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); timedOut = true; p.destroy(); break; }
          }
        }
        if (timedOut) {
          long stop = System.currentTimeMillis() + 1800L;
          while (System.currentTimeMillis() < stop) {
            try { code = p.exitValue(); break; }
            catch (IllegalThreadStateException stillRunning) { try { Thread.sleep(50L); } catch (InterruptedException ignored) { break; } }
          }
          if (code == -1) code = 124;
        }
        rd.join(2000);

        // 3) o que mudou no disco volta para o projeto
        Map<String, String> after = new TreeMap<>(); walk(base, "", after);
        JSObject ch = new JSObject(); JSArray del = new JSArray();
        for (Map.Entry<String, String> e : after.entrySet()) if (!e.getValue().equals(before.get(e.getKey()))) ch.put(e.getKey(), e.getValue());
        for (String k : before.keySet()) if (!after.containsKey(k)) del.put(k);
        Set<String> known = new HashSet<>(keep);
        Iterator<String> ck = ch.keys(); while (ck.hasNext()) known.add(ck.next());
        for (String k : before.keySet()) if (!after.containsKey(k)) known.remove(k);
        StringBuilder mb = new StringBuilder(); for (String k : known) mb.append(k).append('\n');
        write(mf, mb.toString());
        String out; synchronized (sb) { out = sb.toString(); }
        if (out.length() > 12000) out = out.substring(out.length() - 12000);
        JSObject r = new JSObject();
        r.put("code", code); r.put("out", out); r.put("timedOut", timedOut); r.put("changed", ch); r.put("deleted", del);
        call.resolve(r);
      } catch (Exception e) { call.reject("Erro no terminal: " + e); }
    }).start();
  }

  // ---------- MCP stdio: processos persistentes com JSON-RPC por stdin/stdout ----------
  private String projectId(String raw) throws Exception {
    String project = (raw == null ? "projeto" : raw).replaceAll("[^\\w.-]+", "_").replaceAll("^\\.+", "_");
    if (project.length() > 48) project = project.substring(0,48);
    if (project.isEmpty()) project="projeto";
    if (!project.equals(raw)) project += "-" + sha8(raw == null ? "projeto" : raw);
    return project;
  }
  private static boolean processAlive(Process p) { try { p.exitValue(); return false; } catch (IllegalThreadStateException e) { return true; } }
  private static String safeCwd(String cwd) {
    cwd = cwd == null ? "" : cwd.trim().replace('\\','/');
    if (cwd.startsWith("/") || cwd.matches("^[A-Za-z]:.*")) throw new IllegalArgumentException("cwd precisa ser relativo ao projeto");
    for (String part : cwd.split("/")) if (part.equals("..")) throw new IllegalArgumentException("cwd fora do projeto");
    return cwd.replaceAll("^/+|/+$", "");
  }
  private File workspace(String raw) throws Exception {
    File base = new File(getContext().getFilesDir(), "ws/" + projectId(raw));
    base.mkdirs(); return base;
  }
  private static boolean safeRelPath(String rel) {
    if (rel == null || rel.isEmpty() || rel.startsWith("/") || rel.contains("\\") || rel.length() > 1024) return false;
    for (String part : rel.split("/")) if (part.isEmpty() || part.equals(".") || part.equals("..")) return false;
    return true;
  }
  private File manifestFile(String project) { return new File(getContext().getFilesDir(), "manifest/" + project + ".txt"); }
  private Set<String> readManifest(String project) throws Exception {
    Set<String> out=new HashSet<>();File f=manifestFile(project);
    if(f.exists())for(String line:new String(readAll(f),StandardCharsets.UTF_8).split("\n"))if(safeRelPath(line))out.add(line);
    return out;
  }
  private void writeManifest(String project, Set<String> paths) throws Exception {
    StringBuilder text=new StringBuilder();for(String k:new TreeSet<>(paths))if(safeRelPath(k))text.append(k).append('\n');
    File f=manifestFile(project);f.getParentFile().mkdirs();write(f,text.toString());
  }
  private void syncWorkspace(File base, JSObject files, String project) throws Exception {
    if (files == null) files = new JSObject();
    Set<String> old=readManifest(project), keep=new HashSet<>();
    String baseCanon=base.getCanonicalPath()+File.separator;
    Map<String,String> disk=new TreeMap<>();walk(base,"",disk);
    Iterator<String> it=files.keys();
    while(it.hasNext()){
      String rel=it.next();if(!safeRelPath(rel))continue;
      String value=files.optString(rel,"");keep.add(rel);
      if(!value.equals(disk.get(rel))){File f=new File(base,rel);File parent=f.getParentFile();if(parent!=null)parent.mkdirs();if(!f.getCanonicalPath().startsWith(baseCanon)||isLink(f))continue;write(f,value);}
    }
    for(String rel:old)if(!keep.contains(rel)){File f=new File(base,rel);if(f.getCanonicalPath().startsWith(baseCanon)&&!isLink(f))f.delete();}
    writeManifest(project,keep);
  }
  private JSObject workspaceDiff(StdioSession session) throws Exception {
    Map<String,String> after=new TreeMap<>();walk(session.base,"",after);
    JSObject changed=new JSObject();JSArray deleted=new JSArray();
    for(Map.Entry<String,String> e:after.entrySet())if(!e.getValue().equals(session.baseline.get(e.getKey())))changed.put(e.getKey(),e.getValue());
    for(String k:session.baseline.keySet())if(!after.containsKey(k))deleted.put(k);
    writeManifest(session.project,after.keySet());
    JSObject out=new JSObject();out.put("changed",changed);out.put("deleted",deleted);out.put("alive",processAlive(session.process));return out;
  }
  @PluginMethod
  public void stdioStart(final PluginCall call) {
    new Thread(() -> {
      try {
        if(!ready() || !lib("libproot.so").exists() || !lib("libproot-loader.so").exists()) { call.reject("Linux embutido indisponível. Gere/instale o APK com o runtime Linux."); return; }
        refreshResolverConfig(root());
        if(STDIO.size()>=5) { call.reject("Limite de 5 servidores MCP stdio simultâneos atingido."); return; }
        String command=call.getString("command", "");
        if(command==null || command.trim().isEmpty() || command.length()>240 || !command.matches("[A-Za-z0-9_./-]+") || command.contains("..")) { call.reject("Comando MCP inválido. Informe um executável, não uma linha de shell."); return; }
        JSArray args=call.getArray("args", new JSArray());
        if(args==null || args.length()>48) { call.reject("Argumentos MCP inválidos (máximo 48)."); return; }
        String cwd=safeCwd(call.getString("cwd", ""));
        String rawProject=call.getString("project", "projeto"); String project=projectId(rawProject);
        File base=workspace(rawProject); syncWorkspace(base,call.getObject("files",new JSObject()),project);
        if(!cwd.isEmpty()){File wd=new File(base,cwd);wd.mkdirs();String canon=wd.getCanonicalPath();if(!canon.startsWith(base.getCanonicalPath()+File.separator)||isLink(wd)){call.reject("cwd MCP inválido ou fora do workspace.");return;}}
        Map<String,String> baseline=new TreeMap<>(); walk(base,"",baseline);
        File tmp=new File(getContext().getCacheDir(),"proot-tmp");tmp.mkdirs();
        List<String> a=prootArgs(root(),base,"/work"+(cwd.isEmpty()?"":"/"+cwd),tmp);
        a.add(command);
        for(int i=0;i<args.length();i++){Object v=args.get(i);if(!(v instanceof String) || ((String)v).length()>2048){call.reject("Argumento MCP inválido.");return;}a.add((String)v);}
        ProcessBuilder pb=new ProcessBuilder(a); pb.redirectErrorStream(false);
        configureProotEnv(pb,tmp,new File(root(),".proot-no-seccomp").isFile());
        Map<String,String> env=pb.environment();
        JSObject extra=call.getObject("env",new JSObject());
        if(extra!=null){Iterator<String>ei=extra.keys();int ec=0;while(ei.hasNext()&&ec++<64){String k=ei.next();String v=extra.optString(k,"");if(k.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")&&!k.toUpperCase(Locale.ROOT).startsWith("PROOT_")&&!k.equals("LD_PRELOAD")&&!k.equals("LD_LIBRARY_PATH")&&v.length()<=4096)env.put(k,v);}}
        Process proc=pb.start(); String id=UUID.randomUUID().toString(); StdioSession session=new StdioSession(id,project,proc,base,baseline); STDIO.put(id,session);
        Thread stdout=new Thread(() -> {
          try(BufferedReader r=new BufferedReader(new InputStreamReader(proc.getInputStream(),StandardCharsets.UTF_8))){String line;while((line=r.readLine())!=null){if(line.length()>1_000_000)continue;JSObject ev=new JSObject();ev.put("sessionId",id);ev.put("line",line);notifyListeners("stdioMessage",ev);}}
          catch(Exception e){JSObject ev=new JSObject();ev.put("sessionId",id);ev.put("message",String.valueOf(e.getMessage()));notifyListeners("stdioLog",ev);}
        }); stdout.setName("mcp-stdio-out");stdout.setDaemon(true);stdout.start();
        Thread stderr=new Thread(() -> {
          try(BufferedReader r=new BufferedReader(new InputStreamReader(proc.getErrorStream(),StandardCharsets.UTF_8))){String line;while((line=r.readLine())!=null){JSObject ev=new JSObject();ev.put("sessionId",id);ev.put("line",line.length()>4000?line.substring(0,4000):line);notifyListeners("stdioLog",ev);}}
          catch(Exception ignored){}
        }); stderr.setName("mcp-stdio-err");stderr.setDaemon(true);stderr.start();
        Thread monitor=new Thread(() -> {try{int code=proc.waitFor();JSObject ev=new JSObject();ev.put("sessionId",id);ev.put("code",code);notifyListeners("stdioExit",ev);}catch(InterruptedException e){Thread.currentThread().interrupt();}});monitor.setName("mcp-stdio-wait");monitor.setDaemon(true);monitor.start();
        JSObject out=new JSObject();out.put("sessionId",id);call.resolve(out);
      } catch(Exception e){call.reject("Falha ao iniciar MCP stdio: "+e.getMessage());}
    }).start();
  }
  @PluginMethod
  public void stdioWrite(PluginCall call) {
    try {
      String id=call.getString("sessionId",""); String line=call.getString("message",""); StdioSession s=STDIO.get(id);
      if(s==null || !processAlive(s.process)) { call.reject("Servidor MCP stdio não está ativo."); return; }
      if(line==null || line.length()>1_000_000 || !line.startsWith("{") || line.indexOf('\n')>=0 || line.indexOf('\r')>=0) { call.reject("Mensagem MCP inválida ou grande demais."); return; }
      try { new org.json.JSONObject(line); } catch(Exception e){call.reject("Mensagem MCP precisa ser um objeto JSON-RPC válido.");return;}
      OutputStream out=s.process.getOutputStream();out.write((line+"\n").getBytes(StandardCharsets.UTF_8));out.flush();call.resolve();
    } catch(Exception e){call.reject("Falha ao enviar mensagem MCP: "+e.getMessage());}
  }
  @PluginMethod
  public void stdioSync(final PluginCall call) {
    new Thread(() -> {
      try {
        String id=call.getString("sessionId","");StdioSession s=STDIO.get(id);
        if(s==null){call.reject("Sessão MCP stdio não encontrada.");return;}
        JSObject diff=workspaceDiff(s);Map<String,String> now=new TreeMap<>();walk(s.base,"",now);s.baseline.clear();s.baseline.putAll(now);call.resolve(diff);
      }catch(Exception e){call.reject("Falha ao sincronizar workspace MCP: "+e.getMessage());}
    }).start();
  }

  @PluginMethod
  public void stdioStop(final PluginCall call) {
    new Thread(() -> {
      try {
        String id=call.getString("sessionId","");StdioSession s=STDIO.remove(id);if(s==null){call.resolve(new JSObject());return;}
        try{s.process.getOutputStream().close();}catch(Exception ignored){}
        if(processAlive(s.process)){s.process.destroy();long until=System.currentTimeMillis()+1200;while(processAlive(s.process)&&System.currentTimeMillis()<until){try{Thread.sleep(40);}catch(InterruptedException e){Thread.currentThread().interrupt();break;}}if(processAlive(s.process))s.process.destroy();}
        JSObject out=workspaceDiff(s);out.put("stopped",true);call.resolve(out);
      }catch(Exception e){call.reject("Falha ao encerrar MCP stdio: "+e.getMessage());}
    }).start();
  }
  @PluginMethod
  public void stdioList(PluginCall call) {
    JSArray a=new JSArray();for(StdioSession s:STDIO.values()){JSObject o=new JSObject();o.put("sessionId",s.id);o.put("project",s.project);o.put("alive",processAlive(s.process));a.put(o);}JSObject r=new JSObject();r.put("sessions",a);call.resolve(r);
  }
  @Override
  protected void handleOnDestroy() {
    for(StdioSession s:STDIO.values()){try{s.process.destroy();}catch(Exception ignored){}}
    STDIO.clear();super.handleOnDestroy();
  }

  // ---------- OpenAPI HTTP nativo: evita limitações CORS do WebView ----------
  private static boolean isPrivateAddress(InetAddress address) {
    if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress() || address.isMulticastAddress()) return true;
    byte[] b=address.getAddress();
    if(b.length==4){int a=b[0]&255,c=b[1]&255;
      return a==0 || a==127 || a>=224 || (a==100 && c>=64 && c<=127) || (a==192 && c==0) || (a==192 && c==88 && (b[2]&255)==99);
    }
    if(b.length==16){int a=b[0]&255,c=b[1]&255;return (a&0xfe)==0xfc || (a==0xfe && (c&0xc0)==0x80);}
    return false;
  }
  @PluginMethod
  public void httpRequest(final PluginCall call) {
    new Thread(() -> {
      try {
        String raw=call.getString("url","");URL url=new URL(raw);
        if(!"https".equalsIgnoreCase(url.getProtocol()) || url.getUserInfo()!=null || url.getHost()==null || url.getHost().isEmpty()) { call.reject("Ações OpenAPI exigem URL HTTPS pública."); return; }
        String host=url.getHost().toLowerCase(Locale.ROOT);
        if(host.equals("localhost") || host.endsWith(".local")) { call.reject("Host local não permitido."); return; }
        final List<InetAddress> pinnedAddresses=new ArrayList<>();
        for(InetAddress addr:InetAddress.getAllByName(host)){if(isPrivateAddress(addr)){call.reject("Endereço privado/local não permitido para ações OpenAPI.");return;}pinnedAddresses.add(addr);}
        if(pinnedAddresses.isEmpty()){call.reject("O host não possui endereços públicos.");return;}
        String method=call.getString("method","GET").toUpperCase(Locale.ROOT);
        if(!Arrays.asList("GET","HEAD","POST","PUT","PATCH","DELETE","OPTIONS").contains(method)){call.reject("Método HTTP não permitido.");return;}
        String body=call.getString("body","");if(body!=null && body.length()>1_000_000){call.reject("Corpo HTTP excede 1 MB.");return;}
        JSObject headers=call.getObject("headers",new JSObject());
        OkHttpClient client=new OkHttpClient.Builder()
          .connectTimeout(20,TimeUnit.SECONDS).readTimeout(45,TimeUnit.SECONDS).callTimeout(60,TimeUnit.SECONDS)
          .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
          .dns(hostname->{if(hostname.equalsIgnoreCase(host))return pinnedAddresses;throw new UnknownHostException("Host adicional não permitido.");})
          .build();
        Request.Builder request=new Request.Builder().url(raw);
        int count=0;
        if(headers!=null){Iterator<String>it=headers.keys();while(it.hasNext()&&count++<40){String key=it.next(),value=headers.optString(key,"");
          if(!key.matches("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,128}") || value.length()>8000 || value.contains("\r") || value.contains("\n"))continue;
          String lower=key.toLowerCase(Locale.ROOT);if(Arrays.asList("host","connection","content-length","transfer-encoding","origin","referer","proxy-authorization","cookie").contains(lower))continue;
          request.header(key,value);
        }}
        byte[] data=(body==null?"":body).getBytes(StandardCharsets.UTF_8);
        RequestBody reqBody=null;
        if(!method.equals("GET")&&!method.equals("HEAD")){
          if(data.length>0 || Arrays.asList("POST","PUT","PATCH").contains(method)){
            MediaType contentType=MediaType.parse(headers==null?"application/json; charset=utf-8":headers.optString("Content-Type","application/json; charset=utf-8"));
            reqBody=RequestBody.create(contentType,data);
          }
        }
        Request built=request.method(method,reqBody).build();
        try(Response response=client.newCall(built).execute()){
          int status=response.code();ResponseBody responseBody=response.body();ByteArrayOutputStream buf=new ByteArrayOutputStream();
          if(responseBody!=null){try(InputStream input=responseBody.byteStream()){byte[]chunk=new byte[8192];int n,total=0;while((n=input.read(chunk))>0){total+=n;if(total>1_000_000){call.reject("Resposta HTTP excede 1 MB.");return;}buf.write(chunk,0,n);}}}
          JSObject h=new JSObject();for(String key:Arrays.asList("Content-Type","Location","Retry-After","X-Request-Id")){String value=response.header(key);if(value!=null)h.put(key,value);}
          JSObject out=new JSObject();out.put("status",status);out.put("body",buf.toString("UTF-8"));out.put("headers",h);call.resolve(out);
        }
      } catch(Exception e){call.reject("Falha HTTP OpenAPI: "+e.getMessage());}
    }).start();
  }

  // ---------- utilidades ----------
  private static String sha8(String s) throws Exception {
    byte[] d = java.security.MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8));
    StringBuilder b = new StringBuilder(); for (int i = 0; i < 4; i++) b.append(String.format("%02x", d[i])); return b.toString();
  }

  private static boolean isLink(File f) { try { return OsConstants.S_ISLNK(Os.lstat(f.getPath()).st_mode); } catch (Exception e) { return false; } }

  private void deleteRec(File f) {
    try { if (OsConstants.S_ISDIR(Os.lstat(f.getPath()).st_mode)) { File[] c = f.listFiles(); if (c != null) for (File x : c) deleteRec(x); } } catch (Exception e) { }
    f.delete();
  }

  private void walk(File base, String rel, Map<String, String> out) {
    File[] fs = new File(base, rel).listFiles();
    if (fs == null) return;
    Arrays.sort(fs);
    for (File f : fs) {
      String n = f.getName();
      if (IGN.contains(n) || isLink(f)) continue;
      String r = rel.isEmpty() ? n : rel + "/" + n;
      if (f.isDirectory()) walk(base, r, out);
      else if (f.isFile() && out.size() < 600 && f.length() <= 200000) {
        try {
          byte[] b = readAll(f); boolean bin = false;
          for (byte x : b) if (x == 0) { bin = true; break; }
          if (!bin) out.put(r, new String(b, StandardCharsets.UTF_8));
        } catch (IOException e) { }
      }
    }
  }

  private static byte[] readAll(File f) throws IOException {
    try (FileInputStream in = new FileInputStream(f)) {
      ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] buf = new byte[8192]; int n;
      while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
      return o.toByteArray();
    }
  }

  private static void write(File f, String s) throws IOException { try (FileOutputStream o = new FileOutputStream(f)) { o.write(s.getBytes(StandardCharsets.UTF_8)); } }

  private static void copy(File a, File b) throws IOException {
    try (FileInputStream in = new FileInputStream(a); FileOutputStream o = new FileOutputStream(b)) { byte[] buf = new byte[8192]; int n; while ((n = in.read(buf)) > 0) o.write(buf, 0, n); }
  }

  private static String cstr(byte[] b, int off, int len) { int e = off; while (e < off + len && b[e] != 0) e++; return new String(b, off, e - off, StandardCharsets.UTF_8); }
  private static long oct(byte[] b, int off, int len) { String s = cstr(b, off, len).trim(); return s.isEmpty() ? 0 : Long.parseLong(s, 8); }

  private static void skipN(DataInputStream in, long n) throws IOException {
    while (n > 0) { int k = in.skipBytes((int) Math.min(n, Integer.MAX_VALUE)); if (k <= 0) { if (in.read() < 0) break; k = 1; } n -= k; }
  }

  /** tar.gz -> pasta (arquivos, pastas, symlinks e hardlinks; sem depender de nada externo) */
  private void untar(InputStream raw, File dest) throws Exception {
    DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(raw), 1 << 16));
    byte[] h = new byte[512]; String longName = null;
    while (true) {
      try { in.readFully(h); } catch (EOFException e) { break; }
      if (h[0] == 0) break;
      String name = cstr(h, 0, 100); long size = oct(h, 124, 12); int mode = (int) oct(h, 100, 8); char t = (char) h[156]; String link = cstr(h, 157, 100);
      if ("ustar".equals(cstr(h, 257, 5))) { String pre = cstr(h, 345, 155); if (!pre.isEmpty()) name = pre + "/" + name; }
      long pad = (512 - size % 512) % 512;
      if (t == 'L') { byte[] b = new byte[(int) size]; in.readFully(b); skipN(in, pad); longName = cstr(b, 0, b.length); continue; }
      if (t == 'x' || t == 'g' || t == 'K') { skipN(in, size + pad); continue; }
      if (longName != null) { name = longName; longName = null; }
      while (name.startsWith("./")) name = name.substring(2);
      while (name.startsWith("/")) name = name.substring(1);
      if (name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("../")) { skipN(in, size + pad); continue; }
      File f = new File(dest, name);
      f.getParentFile().mkdirs();
      if (t == '5') { f.mkdirs(); f.setReadable(true, false); f.setWritable(true, true); f.setExecutable(true, false); }
      else if (t == '2') { f.delete(); Os.symlink(link, f.getPath()); }
      else if (t == '1') { copy(new File(dest, link.replaceFirst("^\\./", "")), f); f.setExecutable((mode & 0111) != 0, false); }
      else if (t == '0' || t == '\0' || t == '7') {
        try (FileOutputStream o = new FileOutputStream(f)) {
          byte[] buf = new byte[1 << 16]; long left = size;
          while (left > 0) { int n = in.read(buf, 0, (int) Math.min(buf.length, left)); if (n < 0) throw new EOFException(); o.write(buf, 0, n); left -= n; }
        }
        f.setReadable(true, false); f.setWritable(true, true); f.setExecutable((mode & 0111) != 0, false);
        skipN(in, pad);
        continue;
      }
      skipN(in, size + pad);
    }
  }
}

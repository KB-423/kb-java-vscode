import * as cp from 'child_process';
import * as crypto from 'crypto';
import * as fs from 'fs';
import * as net from 'net';
import * as os from 'os';
import * as path from 'path';
import * as vscode from 'vscode';
import {
  LanguageClient,
  LanguageClientOptions,
  ServerOptions,
  StreamInfo,
} from 'vscode-languageclient/node';
import type { KbWorkspaceBusApi } from '@kb-lang/workspace-protocol';
import { ModuleInfo, WorkspaceContext } from './api';
import {
  formatBackendLaunch,
  resolveBackendLaunch,
} from './backendRuntime';
import {
  GradleLaunchSessionAdapter,
  GradleMainLaunchPlan,
  GradleMainLaunchRequest,
  KbGradleExtensionApi,
} from './gradleLaunch';
import { createWorkspaceBus } from './workspaceBus';

interface ResolveJarEntryResult {
  content: string;
  decompiled: boolean;
  sourceOrigin: string;
}

interface CompileWorkspaceResult {
  success: boolean;
  needsFullBuild: boolean;
  compiledFiles: number;
  copiedResources: number;
  durationMs: number;
  errors: string[];
}

const JAVA_DEBUG_TYPE = 'java';
const JAVA_DEBUG_TYPES = [JAVA_DEBUG_TYPE, 'kb-java'] as const;
const KB_JAVA_SERVER_JVM_ARGS = [
  '--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED',
  '--add-opens=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED',
  '--add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED',
  '--add-opens=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED',
  '--add-opens=jdk.compiler/com.sun.tools.javac.jvm=ALL-UNNAMED',
  '--add-opens=jdk.compiler/com.sun.tools.javac.main=ALL-UNNAMED',
  '--add-opens=jdk.compiler/com.sun.tools.javac.model=ALL-UNNAMED',
  '--add-opens=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED',
  '--add-opens=jdk.compiler/com.sun.tools.javac.processing=ALL-UNNAMED',
  '--add-opens=jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED',
  '--add-opens=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED',
];

let client: LanguageClient | undefined;
let clientReady = false;
const pendingWorkspaces = new Map<string, WorkspaceContext>();
let statusBarItem: vscode.StatusBarItem | undefined;

function isJavaBackendReady(): boolean {
  return Boolean(client && clientReady);
}

async function sendJavaServerRequest<R>(method: string, params?: unknown): Promise<R | undefined> {
  if (!client || !clientReady) {
    return undefined;
  }
  return client.sendRequest<R>(method, params);
}

function sendJavaServerNotification(method: string, params?: unknown): void {
  if (client && clientReady) {
    void client.sendNotification(method, params);
  }
}

function updateStatusBar(): void {
  if (!statusBarItem) {
    return;
  }
  if (!clientReady) {
    statusBarItem.text = '$(sync~spin) KB Java: Starting';
    statusBarItem.tooltip = 'KB Java Language Server is starting...';
    return;
  }
  const count = pendingWorkspaces.size;
  const moduleCount = Array.from(pendingWorkspaces.values()).reduce(
    (sum, ws) => sum + ws.modules.length,
    0
  );
  statusBarItem.text =
    count > 0 ? `$(coffee) KB Java (${moduleCount} modules)` : '$(coffee) KB Java: Ready';
  statusBarItem.tooltip =
    count > 0
      ? `Active workspaces: ${count}, modules: ${moduleCount}`
      : 'KB Java Language Server is ready (waiting for Gradle/Maven context)';
}

function shouldDelegateToGradle(ws: WorkspaceContext | undefined, explicitRunUsing: unknown): boolean {
  if (!ws || ws.buildTool !== 'gradle') {
    return false;
  }
  const explicit = typeof explicitRunUsing === 'string' ? explicitRunUsing.trim().toLowerCase() : '';
  if (explicit === 'ide') {
    return false;
  }
  if (explicit === 'gradle') {
    return true;
  }
  const globalMode = vscode.workspace
    .getConfiguration('kb.gradle', vscode.Uri.file(ws.projectRoot))
    .get<string>('runUsing', 'ide')
    .trim()
    .toLowerCase();
  return globalMode === 'gradle';
}

function isTestSourcePath(fsPath: string | undefined, mod: ModuleInfo | undefined): boolean {
  if (!fsPath) {
    return false;
  }
  const normalized = path.resolve(fsPath);
  if (mod?.testSourceRoots) {
    for (const root of mod.testSourceRoots) {
      const normRoot = path.resolve(root);
      if (normalized === normRoot || normalized.startsWith(normRoot + path.sep)) {
        return true;
      }
    }
  }
  return normalized.replace(/\\/g, '/').includes('/src/test/');
}

async function prepareGradleMainLaunch(
  req: GradleMainLaunchRequest
): Promise<GradleMainLaunchPlan | undefined> {
  const gradleExt =
    vscode.extensions.getExtension<KbGradleExtensionApi>('kb-lang.kb-gradle');
  if (!gradleExt) {
    void vscode.window.showErrorMessage(
      'KB Java: "runUsing: gradle" requires the KB Gradle extension (kb-lang.kb-gradle) to be installed.'
    );
    return undefined;
  }
  const api = await gradleExt.activate();
  if (!api || api.apiVersion < 1 || typeof api.prepareMainLaunch !== 'function') {
    void vscode.window.showErrorMessage(
      'KB Java: the installed KB Gradle extension does not support Gradle launch plans. Update all KB extensions together.'
    );
    return undefined;
  }
  return api.prepareMainLaunch(req);
}

async function delegateMainLaunchToGradle(
  req: GradleMainLaunchRequest
): Promise<boolean> {
  await vscode.workspace.saveAll(false);
  const plan = await prepareGradleMainLaunch(req);
  if (!plan) {
    return false;
  }
  const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.file(req.moduleRootDir || req.projectRoot));
  return vscode.debug.startDebugging(
    folder,
    {
      type: JAVA_DEBUG_TYPE,
      name: req.name || plan.title,
      request: 'launch',
      mainClass: req.mainClass,
      projectName: req.projectName,
      cwd: req.cwd || plan.cwd,
      console: req.console || plan.consoleMode,
      __gradleLaunchRequest: req,
      __gradleLaunchPlan: plan,
      __preparedAt: Date.now(),
    },
    { noDebug: Boolean(req.noDebug) }
  );
}

function createServerOptions(
  context: vscode.ExtensionContext,
  outputChannel: vscode.OutputChannel
): ServerOptions {
  const cfg = vscode.workspace.getConfiguration('kb.java');
  const socketPort = cfg.get<number>('socketPort', 0);

  if (socketPort > 0) {
    return (): Promise<StreamInfo> =>
      new Promise((resolve, reject) => {
        const socket = net.connect({ host: '127.0.0.1', port: socketPort }, () => {
          resolve({ reader: socket, writer: socket });
        });
        socket.on('error', reject);
      });
  }

  const configured = cfg.get<string>('serverPath', 'kb-jvm-server');
  const launch = resolveBackendLaunch(
    context,
    'kb-jvm-server',
    'kb-jvm-server',
    'dev.kblang.jvm.Main',
    KB_JAVA_SERVER_JVM_ARGS,
    configured
  );
  outputChannel.appendLine(
    `[KB JVM] Backend (${launch.origin}${launch.javaHome ? `, JDK=${launch.javaHome}` : ''}): ${formatBackendLaunch(launch)}`
  );

  return {
    command: launch.command,
    args: launch.args,
  };
}

function findWorkspaceAndModule(
  fsPath?: string,
  projectName?: string,
  mainClass?: string
): { ws?: WorkspaceContext; mod?: ModuleInfo } {
  const workspaces = Array.from(pendingWorkspaces.values());
  let ws: WorkspaceContext | undefined;

  if (fsPath) {
    const resolved = path.resolve(fsPath);
    ws = workspaces
      .filter((w) => resolved.startsWith(path.resolve(w.projectRoot)))
      .sort((a, b) => b.projectRoot.length - a.projectRoot.length)[0];
  }
  if (!ws && projectName) {
    ws = workspaces.find((w) => w.modules.some((m) => m.name === projectName));
  }
  if (!ws && workspaces.length > 0) {
    ws = workspaces[0];
  }
  if (!ws) {
    return {};
  }

  let mod: ModuleInfo | undefined;
  if (projectName) {
    mod = ws.modules.find((m) => m.name === projectName);
  }
  if (!mod && fsPath) {
    const resolved = path.resolve(fsPath);
    mod = ws.modules
      .filter((m) => m.rootDir && resolved.startsWith(path.resolve(m.rootDir)))
      .sort((a, b) => b.rootDir.length - a.rootDir.length)[0];
  }
  if (!mod && mainClass) {
    const relJava = mainClass.replace(/\./g, path.sep) + '.java';
    mod = ws.modules.find((m) =>
      (m.sourceRoots ?? []).some((sr) => fs.existsSync(path.join(sr, relJava)))
    );
  }
  return { ws, mod };
}

function collectLaunchClassPaths(
  ws: WorkspaceContext,
  mod?: ModuleInfo,
  isTestSource = false
): string[] {
  const cpSet = new Set<string>();
  const addIfExists = (p?: string): void => {
    if (p && fs.existsSync(p)) {
      cpSet.add(path.resolve(p));
    }
  };
  const addModuleOutput = (m: ModuleInfo): void => {
    const outputCandidates = new Set<string>();
    if (m.outputDir) {
      outputCandidates.add(m.outputDir);
    }
    for (const classesDir of m.classesDirs ?? []) {
      outputCandidates.add(classesDir);
    }
    if (ws.buildTool !== 'gradle' && m.rootDir) {
      outputCandidates.add(path.join(m.rootDir, 'build', 'classes', 'java', 'main'));
      outputCandidates.add(path.join(m.rootDir, 'build', 'classes', 'kotlin', 'main'));
      outputCandidates.add(path.join(m.rootDir, 'target', 'classes'));
    }
    let addedOutput = false;
    for (const candidate of outputCandidates) {
      if (fs.existsSync(candidate)) {
        addIfExists(candidate);
        addedOutput = true;
      }
    }
    if (addedOutput) {
      // Gradle exposes processed resources separately from authoritative classesDirs.
      // For Maven, resources are already copied & filtered into target/classes; do NOT add raw src/main/resources
      // alongside target/classes or MyBatis/Spring will scan duplicate XML/YAML resources.
      if (ws.buildTool === 'gradle') {
        addIfExists(m.resourcesDir);
      }
    } else {
      for (const r of m.resourceRoots ?? []) {
        addIfExists(r);
      }
    }
  };

  if (mod) {
    addModuleOutput(mod);
  }
  for (const m of ws.modules) {
    addModuleOutput(m);
  }
  // Launch uses runtime classpath; semantic analysis/compilation uses the compile-oriented classpath.
  const runtimeEntries = (m: ModuleInfo): string[] =>
    isTestSource && m.testRuntimeClasspath && m.testRuntimeClasspath.length > 0
      ? m.testRuntimeClasspath
      : m.runtimeClasspath && m.runtimeClasspath.length > 0
        ? m.runtimeClasspath
        : isTestSource && m.testClasspath && m.testClasspath.length > 0
          ? m.testClasspath
          : m.classpath;
  const jarModules = mod && runtimeEntries(mod).length > 0 ? [mod] : ws.modules;
  for (const m of jarModules) {
    for (const entry of runtimeEntries(m)) {
      addIfExists(entry);
    }
  }
  return Array.from(cpSet);
}

function collectSourcePaths(ws: WorkspaceContext): string[] {
  const srcSet = new Set<string>();
  for (const m of ws.modules) {
    for (const sr of m.sourceRoots ?? []) {
      if (fs.existsSync(sr)) srcSet.add(path.resolve(sr));
    }
    for (const tr of m.testSourceRoots ?? []) {
      if (fs.existsSync(tr)) srcSet.add(path.resolve(tr));
    }
  }
  return Array.from(srcSet);
}

function resolveKbJavaHome(scopeUri?: vscode.Uri): string {
  const raw = vscode.workspace.getConfiguration('kb.java', scopeUri).get<string>('javaHome', '').trim();
  return raw ? path.resolve(raw) : '';
}

function buildJavaChildEnv(javaHome: string): NodeJS.ProcessEnv {
  const env: NodeJS.ProcessEnv = { ...process.env };
  if (javaHome) {
    const javaBin = path.join(javaHome, 'bin');
    const javaExe = path.join(javaBin, process.platform === 'win32' ? 'java.exe' : 'java');
    env.JAVA_HOME = javaHome;
    env.JRE_HOME = javaHome;
    if (fs.existsSync(javaExe)) {
      env.JAVACMD = javaExe;
    }
    env.PATH = `${javaBin}${path.delimiter}${env.PATH ?? ''}`;
  }
  return env;
}

function normalizeLaunchArguments(value: unknown): string {
  if (Array.isArray(value)) {
    return value.map((entry) => String(entry)).join(' ');
  }
  return typeof value === 'string' ? value : '';
}

function inferMainClass(fsPath?: string): string | undefined {
  if (!fsPath || !fsPath.endsWith('.java')) {
    return undefined;
  }
  try {
    const source = fs.readFileSync(fsPath, 'utf8');
    if (!/\bpublic\s+static\s+void\s+main\s*\(/.test(source)) {
      return undefined;
    }
    const packageName = source.match(/^\s*package\s+([\w.]+)\s*;/m)?.[1];
    const className = source.match(
      /\bpublic\s+(?:(?:final|abstract|sealed|non-sealed|strictfp)\s+)*(?:class|enum|record)\s+([A-Za-z_$][\w$]*)/
    )?.[1];
    if (!className) {
      return undefined;
    }
    return packageName ? `${packageName}.${className}` : className;
  } catch {
    return undefined;
  }
}

async function compileModuleBeforeLaunch(
  ws: WorkspaceContext,
  mod: ModuleInfo | undefined,
  outputChannel: vscode.OutputChannel
): Promise<boolean> {
  // Save dirty buffers first so timestamp-based incremental compilation sees latest edits
  await vscode.workspace.saveAll(false);

  // 1. Fast path: resident in-process incremental javac inside kb-java-server / kb-jvm-server (IDEA JPS style, ~15ms-800ms)
  if (isJavaBackendReady()) {
    try {
      const incRes = await sendJavaServerRequest<CompileWorkspaceResult>('kb/compileWorkspace', {
        workspaceId: ws.workspaceId,
      });
      if (!incRes) {
        throw new Error('Java backend is not ready');
      }
      if (incRes.success) {
        outputChannel.appendLine(
          `[KB Java] Incremental build succeeded (${incRes.compiledFiles} class(es), ${incRes.copiedResources} resource(s) in ${incRes.durationMs}ms).`
        );
        return true;
      }
      if (!incRes.needsFullBuild) {
        outputChannel.appendLine(`[KB Java] Incremental build failed (${incRes.durationMs}ms):`);
        for (const err of incRes.errors ?? []) {
          outputChannel.appendLine(`  ${err}`);
        }
        outputChannel.show(true);
        void vscode.window.showErrorMessage(
          `KB Java: Compilation failed (${incRes.errors?.length ?? 1} error(s)). See "KB Java" output.`
        );
        return false;
      }
      outputChannel.appendLine('[KB Java] Initial cold build required; invoking build tool once...');
    } catch (err) {
      outputChannel.appendLine(`[KB Java] Incremental build unavailable (${String(err)}), falling back to build tool...`);
    }
  }

  // 2. Cold fallback: run Maven/Gradle once to populate target/classes and filtered resources
  const projectRoot = path.resolve(ws.projectRoot);
  let cmd: string;
  let args: string[];

  if (ws.buildTool === 'maven') {
    const mvnw = path.join(projectRoot, process.platform === 'win32' ? 'mvnw.cmd' : 'mvnw');
    cmd = fs.existsSync(mvnw) ? mvnw : (process.platform === 'win32' ? 'mvn.cmd' : 'mvn');
    const isSubModule = mod && mod.rootDir && path.resolve(mod.rootDir) !== projectRoot;
    if (isSubModule && mod) {
      const relMod = path.relative(projectRoot, path.resolve(mod.rootDir)).replace(/\\/g, '/');
      args = ['-pl', relMod, '-am', 'compile', '-DskipTests'];
    } else {
      args = ['compile', '-DskipTests'];
    }
  } else if (ws.buildTool === 'gradle') {
    const gradlew = path.join(projectRoot, process.platform === 'win32' ? 'gradlew.bat' : 'gradlew');
    cmd = fs.existsSync(gradlew) ? gradlew : 'gradle';
    const isSubModule = mod && mod.rootDir && path.resolve(mod.rootDir) !== projectRoot;
    args = isSubModule && mod ? [`:${mod.name}:classes`] : ['classes'];
  } else {
    return true;
  }

  const javaHome = resolveKbJavaHome(vscode.Uri.file(projectRoot));
  const buildEnv = buildJavaChildEnv(javaHome);
  outputChannel.appendLine(
    `\n[KB Java] Cold build: ${cmd} ${args.join(' ')} (cwd: ${projectRoot}${javaHome ? `, JAVA_HOME=${javaHome}` : ''})`
  );

  return vscode.window.withProgress(
    {
      location: vscode.ProgressLocation.Notification,
      title: `KB Java: Compiling ${mod?.name ?? path.basename(projectRoot)}...`,
      cancellable: true,
    },
    (_progress, token) =>
      new Promise<boolean>((resolve) => {
        const child = cp.spawn(cmd, args, {
          cwd: projectRoot,
          env: buildEnv,
          shell: process.platform === 'win32',
        });
        token.onCancellationRequested(() => {
          child.kill('SIGTERM');
          resolve(false);
        });
        child.stdout?.on('data', (chunk: Buffer) => outputChannel.append(chunk.toString('utf8')));
        child.stderr?.on('data', (chunk: Buffer) => outputChannel.append(chunk.toString('utf8')));
        child.on('error', (err) => {
          outputChannel.appendLine(`[KB Java] Build failed to start: ${err.message}`);
          outputChannel.show(true);
          void vscode.window.showErrorMessage(`KB Java: Build failed to start: ${err.message}`);
          resolve(false);
        });
        child.on('exit', (code) => {
          if (code === 0) {
            outputChannel.appendLine('[KB Java] Cold build succeeded.');
            resolve(true);
          } else {
            outputChannel.appendLine(`[KB Java] Cold build failed with exit code ${code}.`);
            outputChannel.show(true);
            void vscode.window.showErrorMessage(
              `KB Java: Compilation failed (exit code ${code}). See "KB Java" output for details.`
            );
            resolve(false);
          }
        });
      })
  );
}

function writeClasspathArgFile(classPaths: string[], mainClass: string): string {
  const hash = crypto.createHash('sha1').update(mainClass).digest('hex').slice(0, 10);
  const argFile = path.join(os.tmpdir(), `kb-java-run-${hash}.argfile`);
  const cpJoined = classPaths.join(path.delimiter).replace(/\\/g, '\\\\').replace(/"/g, '\\"');
  fs.writeFileSync(argFile, `-cp "${cpJoined}"\n`, 'utf8');
  return argFile;
}

export async function activate(context: vscode.ExtensionContext): Promise<KbWorkspaceBusApi> {
  const outputChannel = vscode.window.createOutputChannel('KB Java & Kotlin');
  const serverOptions = createServerOptions(context, outputChannel);

  const jvmWatcher = vscode.workspace.createFileSystemWatcher('**/*.{java,kt,kts}');
  const clientOptions: LanguageClientOptions = {
    documentSelector: [
      { scheme: 'file', language: 'java' },
      { scheme: 'file', language: 'kotlin' },
      { scheme: 'kb-jar', language: 'java' },
      { scheme: 'kb-class', language: 'java' },
      { scheme: 'kb-kt-jar', language: 'kotlin' },
      { scheme: 'kb-kt-jar', language: 'java' },
    ],
    synchronize: {
      fileEvents: jvmWatcher,
    },
    outputChannel,
  };

  client = new LanguageClient('kb-jvm-server', 'KB Java & Kotlin Language Server', serverOptions, clientOptions);

  const workspaceBus = createWorkspaceBus(context, {
    onWorkspacePublished: (workspace) => {
      pendingWorkspaces.set(workspace.workspaceId, workspace);
      updateStatusBar();
      sendJavaServerNotification('kb/updateWorkspace', workspace);
    },
    onWorkspaceCleared: (workspaceId) => {
      pendingWorkspaces.delete(workspaceId);
      updateStatusBar();
      sendJavaServerNotification('kb/removeWorkspace', { workspaceId });
    },
    sendJvmRequest: <R>(method: string, params?: unknown) => sendJavaServerRequest<R>(method, params),
    sendJvmNotification: (method: string, params?: unknown) => sendJavaServerNotification(method, params),
  });

  // Virtual document provider for JAR sources, JDK sources, Kotlin stdlib/deps, and decompiled bytecode.
  const jarContentProvider: vscode.TextDocumentContentProvider = {
    async provideTextDocumentContent(uri: vscode.Uri): Promise<string> {
      if (!isJavaBackendReady()) {
        return '// KB Java & Kotlin Language Server is not running.';
      }
      try {
        const res = await sendJavaServerRequest<ResolveJarEntryResult>('kb/resolveJarEntry', {
          uri: uri.toString(true),
        });
        if (!res) {
          return '// KB Java & Kotlin Language Server is not ready.';
        }
        return res.content;
      } catch (err) {
        return `// Failed to resolve ${uri.toString()}\n// ${String(err)}`;
      }
    },
  };

  statusBarItem = vscode.window.createStatusBarItem(vscode.StatusBarAlignment.Left, 100);
  updateStatusBar();
  statusBarItem.show();

  const ensureVirtualJvmLanguage = (doc: vscode.TextDocument): void => {
    if (doc.uri.scheme === 'kb-jar' || doc.uri.scheme === 'kb-class') {
      if (doc.languageId !== 'java') {
        void vscode.languages.setTextDocumentLanguage(doc, 'java');
      }
      return;
    }
    if (doc.uri.scheme === 'kb-kt-jar') {
      const targetLang = doc.uri.path.endsWith('.kt') ? 'kotlin' : 'java';
      if (doc.languageId !== targetLang) {
        void vscode.languages.setTextDocumentLanguage(doc, targetLang);
      }
    }
  };
  for (const doc of vscode.workspace.textDocuments) {
    ensureVirtualJvmLanguage(doc);
  }

  const debugConfigurationProvider: vscode.DebugConfigurationProvider = {
    async resolveDebugConfigurationWithSubstitutedVariables(
      _folder: vscode.WorkspaceFolder | undefined,
      config: vscode.DebugConfiguration
    ): Promise<vscode.DebugConfiguration | undefined> {
      if (config.request !== 'launch') {
        return config;
      }
      if (config.__gradleLaunchRequest) {
        const preparedAt = Number(config.__preparedAt ?? 0);
        const existingPlan = config.__gradleLaunchPlan as GradleMainLaunchPlan | undefined;
        const planStillFresh =
          Boolean(existingPlan) &&
          Boolean(existingPlan?.initScriptPath && fs.existsSync(existingPlan.initScriptPath)) &&
          Date.now() - preparedAt < 2500;
        if (!planStillFresh) {
          await vscode.workspace.saveAll(false);
          const freshPlan = await prepareGradleMainLaunch(
            config.__gradleLaunchRequest as GradleMainLaunchRequest
          );
          if (!freshPlan) {
            return undefined;
          }
          config.__gradleLaunchPlan = freshPlan;
          config.__preparedAt = Date.now();
          config.console = freshPlan.consoleMode;
          config.noDebug = freshPlan.noDebug;
        }
        return config;
      }
      if (config.__gradleLaunchPlan) {
        return config;
      }

      const activeFsPath =
        typeof config.__fileUri === 'string'
          ? vscode.Uri.parse(config.__fileUri).fsPath
          : vscode.window.activeTextEditor?.document.uri.fsPath;
      if (!config.mainClass) {
        config.mainClass = inferMainClass(activeFsPath);
      }
      const { ws, mod } = findWorkspaceAndModule(activeFsPath, config.projectName, config.mainClass);

      if (!config.mainClass) {
        void vscode.window.showErrorMessage(
          'KB Java Debug: unable to infer "mainClass"; open a Java file with a public static main method or set it explicitly.'
        );
        return undefined;
      }

      if (shouldDelegateToGradle(ws, config.runUsing)) {
        const consoleMode =
          typeof config.console === 'string' && config.console
            ? config.console
            : vscode.workspace.getConfiguration('kb.java').get<string>('run.console', 'internalConsole');
        await vscode.workspace.saveAll(false);
        const gradleReq: GradleMainLaunchRequest = {
          projectRoot: ws!.projectRoot,
          moduleRootDir: mod?.rootDir ?? ws!.projectRoot,
          projectName: config.projectName || mod?.name,
          mainClass: config.mainClass,
          isTestSource: isTestSourcePath(activeFsPath, mod),
          args: config.args,
          vmArgs: config.vmArgs,
          cwd: config.cwd ?? mod?.rootDir ?? ws!.projectRoot,
          env: config.env,
          console: consoleMode,
          noDebug: Boolean(config.noDebug),
          name: config.name,
        };
        const plan = await prepareGradleMainLaunch(gradleReq);
        if (!plan) {
          return undefined;
        }
        config.__gradleLaunchRequest = gradleReq;
        config.__gradleLaunchPlan = plan;
        config.__preparedAt = Date.now();
        config.console = plan.consoleMode;
        config.noDebug = plan.noDebug;
        return config;
      }

      // The Java DAP core expects strings, while launch.json also permits arrays.
      config.args = normalizeLaunchArguments(config.args);
      config.vmArgs = normalizeLaunchArguments(config.vmArgs);

      // Compile before EVERY launch AND EVERY Restart (Ctrl+Shift+F5)
      const globalBuild = vscode.workspace
        .getConfiguration('kb.java')
        .get<boolean>('run.buildBeforeLaunch', true);
      const shouldBuild = config.buildBeforeLaunch !== undefined ? Boolean(config.buildBeforeLaunch) : globalBuild;
      if (ws && shouldBuild) {
        const ok = await compileModuleBeforeLaunch(ws, mod, outputChannel);
        if (!ok) {
          return undefined;
        }
        config.__compiledAt = Date.now();
      }

      if (ws) {
        if (ws.buildTool === 'gradle'
          && mod
          && mod.sourceRoots.length > 0
          && (mod.classesDirs?.length ?? 0) === 0) {
          const detail = (mod.diagnostics ?? [])
            .filter((diagnostic) => diagnostic.code === 'UNRESOLVED_OUTPUT_DIR')
            .map((diagnostic) => diagnostic.message)
            .join('\n');
          void vscode.window.showErrorMessage(
            `KB Java: Gradle output classes directories are unresolved for module ${mod.name}.`
              + (detail ? `\n${detail}` : '')
              + '\nRun Gradle classes / refresh the Gradle project before launching.',
            'Open KB Gradle'
          ).then((action) => {
            if (action === 'Open KB Gradle') {
              void vscode.commands.executeCommand('kb.gradle.refreshWorkspace');
            }
          });
          return undefined;
        }
        if (!Array.isArray(config.classPaths) || config.classPaths.length === 0) {
          config.classPaths = collectLaunchClassPaths(
            ws,
            mod,
            isTestSourcePath(activeFsPath, mod)
          );
        }
        if (!Array.isArray(config.sourcePaths) || config.sourcePaths.length === 0) {
          config.sourcePaths = collectSourcePaths(ws);
        }
        if (!config.cwd) {
          config.cwd = mod?.rootDir ?? ws.projectRoot;
        }
        if (!config.projectName && mod) {
          config.projectName = mod.name;
        }
      }
      if (!config.console) {
        config.console = vscode.workspace
          .getConfiguration('kb.java')
          .get<string>('run.console', 'internalConsole');
      }
      if (!config.javaExec) {
        const scopeUri = ws ? vscode.Uri.file(ws.projectRoot) : undefined;
        const javaHome = resolveKbJavaHome(scopeUri);
        if (javaHome) {
          const javaExe = path.join(javaHome, 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
          if (fs.existsSync(javaExe)) {
            config.javaExec = javaExe;
          }
        }
      }
      return config;
    },
  };

  const debugAdapterDescriptorFactory: vscode.DebugAdapterDescriptorFactory = {
    async createDebugAdapterDescriptor(
      session: vscode.DebugSession
    ): Promise<vscode.DebugAdapterDescriptor | undefined> {
      if (!isJavaBackendReady()) {
        void vscode.window.showErrorMessage('KB Java Language Server is not ready yet.');
        return undefined;
      }
      const gradleReq = session.configuration.__gradleLaunchRequest as
        | GradleMainLaunchRequest
        | undefined;
      let gradlePlan = session.configuration.__gradleLaunchPlan as
        | GradleMainLaunchPlan
        | undefined;
      if (gradleReq) {
        const preparedAt = Number(session.configuration.__preparedAt ?? 0);
        const planStillFresh =
          Boolean(gradlePlan) &&
          Boolean(gradlePlan?.initScriptPath && fs.existsSync(gradlePlan.initScriptPath)) &&
          Date.now() - preparedAt < 2500;
        if (!planStillFresh) {
          // Restart (Ctrl+Shift+F5) can invoke createDebugAdapterDescriptor directly without
          // re-running resolveDebugConfigurationWithSubstitutedVariables: save & regenerate plan.
          await vscode.workspace.saveAll(false);
          gradlePlan = await prepareGradleMainLaunch(gradleReq);
          if (!gradlePlan) {
            return undefined;
          }
          session.configuration.__gradleLaunchPlan = gradlePlan;
          session.configuration.__preparedAt = Date.now();
        }
      }
      if (gradlePlan) {
        return new vscode.DebugAdapterInlineImplementation(
          new GradleLaunchSessionAdapter(session, gradlePlan, outputChannel)
        );
      }

      // On Restart (Ctrl+Shift+F5) of a programmatic launch (e.g. CodeLens Run/Debug), VS Code may
      // call createDebugAdapterDescriptor directly without re-running resolveDebugConfiguration.
      // Recompile modified files so Restart always loads the latest edits.
      if (session.configuration.request === 'launch') {
        const compiledAt = Number(session.configuration.__compiledAt ?? 0);
        if (Date.now() - compiledAt > 2500) {
          const activeFsPath =
            typeof session.configuration.__fileUri === 'string'
              ? vscode.Uri.parse(session.configuration.__fileUri).fsPath
              : vscode.window.activeTextEditor?.document.uri.fsPath;
          const { ws, mod } = findWorkspaceAndModule(
            activeFsPath,
            session.configuration.projectName,
            session.configuration.mainClass
          );
          const globalBuild = vscode.workspace
            .getConfiguration('kb.java')
            .get<boolean>('run.buildBeforeLaunch', true);
          const shouldBuild =
            session.configuration.buildBeforeLaunch !== undefined
              ? Boolean(session.configuration.buildBeforeLaunch)
              : globalBuild;
          if (ws && shouldBuild) {
            const ok = await compileModuleBeforeLaunch(ws, mod, outputChannel);
            if (!ok) {
              return undefined;
            }
            session.configuration.__compiledAt = Date.now();
          }
        }
      }

      const port = await sendJavaServerRequest<number>('kb/startDebugSession');
      if (typeof port !== 'number') {
        void vscode.window.showErrorMessage('KB Java: failed to start debug adapter.');
        return undefined;
      }
      return new vscode.DebugAdapterServer(port, '127.0.0.1');
    },
  };

  context.subscriptions.push(
    vscode.workspace.registerTextDocumentContentProvider('kb-jar', jarContentProvider),
    vscode.workspace.registerTextDocumentContentProvider('kb-class', jarContentProvider),
    vscode.workspace.registerTextDocumentContentProvider('kb-kt-jar', jarContentProvider),
    vscode.workspace.onDidOpenTextDocument(ensureVirtualJvmLanguage),
    outputChannel,
    statusBarItem,
    jvmWatcher,
    vscode.commands.registerCommand('kb.java.recheckWorkspace', () => {
      sendJavaServerNotification('kb/recheckWorkspace');
    }),
    vscode.commands.registerCommand('kb.java.openDecompiledClass', async (resource?: vscode.Uri) => {
      const target =
        resource instanceof vscode.Uri
          ? resource
          : vscode.window.activeTextEditor?.document.uri;
      if (!target || target.scheme !== 'file' || !target.fsPath.endsWith('.class')) {
        void vscode.window.showErrorMessage('KB Java: select a .class file first.');
        return;
      }
      const virtualUri = vscode.Uri.from({ scheme: 'kb-class', path: target.fsPath });
      const document = await vscode.workspace.openTextDocument(virtualUri);
      await vscode.window.showTextDocument(document, { preview: false });
    }),
    vscode.commands.registerCommand('kb.java.runMain', async (fileUri: string, mainClass: string) => {
      const fsPath = vscode.Uri.parse(fileUri).fsPath;
      const { ws, mod } = findWorkspaceAndModule(fsPath, undefined, mainClass);
      const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.file(fsPath));
      const simpleName = mainClass.split('.').pop() ?? mainClass;
      const consoleMode = vscode.workspace
        .getConfiguration('kb.java')
        .get<string>('run.console', 'internalConsole');

      if (!ws) {
        const term = vscode.window.createTerminal({
          name: `KB Run: ${simpleName}`,
          cwd: path.dirname(fsPath),
        });
        term.show(true);
        term.sendText(`java "${fsPath}"`);
        return;
      }

      if (shouldDelegateToGradle(ws, undefined)) {
        await delegateMainLaunchToGradle({
          projectRoot: ws.projectRoot,
          moduleRootDir: mod?.rootDir ?? ws.projectRoot,
          projectName: mod?.name,
          mainClass,
          isTestSource: isTestSourcePath(fsPath, mod),
          cwd: mod?.rootDir ?? ws.projectRoot,
          console: consoleMode,
          noDebug: true,
          name: `Run ${simpleName} (Gradle)`,
        });
        return;
      }

      await vscode.debug.startDebugging(
        folder,
        {
          type: JAVA_DEBUG_TYPE,
          name: `Run ${simpleName}`,
          request: 'launch',
          mainClass,
          projectName: mod?.name,
          cwd: mod?.rootDir ?? ws.projectRoot,
          console: consoleMode,
          __fileUri: fileUri,
        },
        { noDebug: true }
      );
    }),
    vscode.commands.registerCommand('kb.java.debugMain', async (fileUri: string, mainClass: string) => {
      const fsPath = vscode.Uri.parse(fileUri).fsPath;
      const { ws, mod } = findWorkspaceAndModule(fsPath, undefined, mainClass);
      const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.file(fsPath));
      const simpleName = mainClass.split('.').pop() ?? mainClass;
      const consoleMode = vscode.workspace
        .getConfiguration('kb.java')
        .get<string>('run.console', 'internalConsole');

      if (shouldDelegateToGradle(ws, undefined)) {
        await delegateMainLaunchToGradle({
          projectRoot: ws!.projectRoot,
          moduleRootDir: mod?.rootDir ?? ws!.projectRoot,
          projectName: mod?.name,
          mainClass,
          isTestSource: isTestSourcePath(fsPath, mod),
          cwd: mod?.rootDir ?? ws!.projectRoot,
          console: consoleMode,
          noDebug: false,
          name: `Debug ${simpleName} (Gradle)`,
        });
        return;
      }

      await vscode.debug.startDebugging(folder, {
        type: JAVA_DEBUG_TYPE,
        name: `Debug ${simpleName}`,
        request: 'launch',
        mainClass,
        projectName: mod?.name,
        cwd: mod?.rootDir ?? ws?.projectRoot ?? path.dirname(fsPath),
        console: consoleMode,
        __fileUri: fileUri,
      });
    }),
    vscode.commands.registerCommand('kb.kotlin.runMain', (fileUri: string) => {
      const fsPath = vscode.Uri.parse(fileUri).fsPath;
      outputChannel.show(true);
      outputChannel.appendLine(`\n[KB Kotlin] Running ${fsPath}...`);
      const child = cp.spawn(
        'bash',
        ['-lc', `kotlinc "${fsPath}" -include-runtime -d /tmp/kb_kt_run.jar && java -jar /tmp/kb_kt_run.jar`],
        { cwd: path.dirname(fsPath), env: process.env }
      );
      child.stdout?.on('data', (c: Buffer) => outputChannel.append(c.toString('utf8')));
      child.stderr?.on('data', (c: Buffer) => outputChannel.append(c.toString('utf8')));
      child.on('error', (err) => outputChannel.appendLine(`\n[KB Kotlin] Failed to start: ${err.message}`));
      child.on('close', (code, signal) => {
        outputChannel.appendLine(
          `\n[KB Kotlin] Finished${code !== null ? ` with code ${code}` : ''}${signal ? ` (signal ${signal})` : ''}`
        );
      });
    }),
    ...JAVA_DEBUG_TYPES.flatMap((debugType) => [
      vscode.debug.registerDebugConfigurationProvider(debugType, debugConfigurationProvider),
      vscode.debug.registerDebugAdapterDescriptorFactory(debugType, debugAdapterDescriptorFactory),
    ])
  );

  const pushServerConfiguration = (): void => {
    if (!isJavaBackendReady()) {
      return;
    }
    const javaCfg = vscode.workspace.getConfiguration('kb.java');
    const fmtCfg = vscode.workspace.getConfiguration('kb.java.format');
    sendJavaServerNotification('workspace/didChangeConfiguration', {
      settings: {
        kb: {
          java: {
            javaHome: javaCfg.get<string>('javaHome', '').trim(),
            format: {
              style: fmtCfg.get<string>('style', 'palantir'),
              formatJavadoc: fmtCfg.get<boolean>('formatJavadoc', true),
              fixImports: fmtCfg.get<boolean>('fixImports', false),
              indentSize: fmtCfg.get<number>('indentSize', 0),
              useTabs: fmtCfg.get<boolean>('useTabs', false),
              insertFinalNewline: fmtCfg.get<boolean>('insertFinalNewline', true),
              trimTrailingWhitespace: fmtCfg.get<boolean>('trimTrailingWhitespace', true),
            },
          },
        },
      },
    });
  };

  context.subscriptions.push(
    vscode.workspace.onDidChangeConfiguration((e) => {
      if (e.affectsConfiguration('kb.java.format') || e.affectsConfiguration('kb.java.javaHome')) {
        pushServerConfiguration();
      }
    })
  );

  await client.start();
  clientReady = true;
  updateStatusBar();
  pushServerConfiguration();

  for (const workspace of pendingWorkspaces.values()) {
    sendJavaServerNotification('kb/updateWorkspace', workspace);
  }

  return workspaceBus;
}

export async function deactivate(): Promise<void> {
  clientReady = false;
  if (client) {
    await client.stop();
    client = undefined;
  }
}

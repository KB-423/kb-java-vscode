import * as cp from 'child_process';
import * as fs from 'fs';
import * as net from 'net';
import * as path from 'path';
import * as vscode from 'vscode';
import * as rpc from 'vscode-jsonrpc/node';
import {
  spawnCrossPlatform,
  type AnalyzeGroovyScriptParams,
  type AnalyzeGroovyScriptResult,
  type KbWorkspaceBusApi,
  type ModuleLanguage,
} from '@kb-lang/workspace-protocol';
import { GradleNode, GradleTreeProvider, WorkspaceContext } from './gradleTreeProvider';
import { registerGradleScriptIntellisense } from './gradleScriptIntellisense';
import {
  BackendLaunchSpec,
  formatBackendLaunch,
  resolveBackendLaunch,
} from './backendRuntime';
import {
  compileForHotReload,
  debugGradleTask,
  GradleHotReloadCompileRequest,
  GradleHotReloadCompileResult,
  GradleMainLaunchPlan,
  GradleMainLaunchRequest,
  GradleRunnerHelpers,
  GradleTaskDebugRequest,
  GradleTestLaunchRequest,
  killProcessTree,
  launchMainWithGradle,
  prepareMainLaunch,
  prepareTaskDebugLaunch,
  prepareTestLaunch,
  registerGradleInlineRunAdapter,
} from './gradleRunner';

export interface KbGradleExtensionApi {
  readonly apiVersion: number;
  prepareMainLaunch(request: GradleMainLaunchRequest): Promise<GradleMainLaunchPlan>;
  prepareTestLaunch(request: GradleTestLaunchRequest): Promise<GradleMainLaunchPlan>;
  prepareTaskDebugLaunch(request: GradleTaskDebugRequest): Promise<GradleMainLaunchPlan>;
  compileForHotReload(request: GradleHotReloadCompileRequest): Promise<GradleHotReloadCompileResult>;
}

interface GradleImportParams {
  rootDir: string;
  forceRefresh?: boolean;
  javaHome?: string;
  gradleHome?: string;
  gradleUserHome?: string;
  vmOptions?: string;
  properties?: Record<string, string>;
  offline?: boolean;
  downloadSources?: boolean;
}

const GRADLE_FILES = ['build.gradle', 'build.gradle.kts', 'settings.gradle', 'settings.gradle.kts'];
const WATCHED_GRADLE_BUILD_FILE_NAMES = new Set([
  'build.gradle',
  'build.gradle.kts',
  'settings.gradle',
  'settings.gradle.kts',
  'gradle.properties',
  'libs.versions.toml',
]);
type SyncTriggerMode = 'manual' | 'all' | 'prompt' | 'never';

let serverProcess: cp.ChildProcess | undefined;
let rpcConnection: rpc.MessageConnection | undefined;
let activeBuildProcess: cp.ChildProcess | undefined;
let gradleSyncDepth = 0;
let workspaceBus: KbWorkspaceBusApi | undefined;
const lastGoodWorkspaces = new Map<string, WorkspaceContext>();
const publishedModelFingerprints = new Map<string, string>();
const pendingSaveReasons = new Map<string, vscode.TextDocumentSaveReason>();
const recentEditorSaves = new Map<string, number>();
let syncDebounceTimer: NodeJS.Timeout | undefined;
const pendingSyncRoots = new Set<string>();
const pendingSyncLabels = new Set<string>();
let pendingSyncAction: 'sync' | 'prompt' = 'prompt';
let gradleImportInFlight: Promise<void> | undefined;
let pendingGradleImportOptions: {
  forceRefresh?: boolean;
  syncOnline?: boolean;
  downloadSources?: boolean;
  targetDirs: Set<string> | null;
} | undefined;
let syncPromptVisible = false;
let staleToastVisible = false;
const GRADLE_CONFIG_KEYS = [
  'kb.gradle.projectPaths',
  'kb.gradle.ignoredProjects',
  'kb.gradle.javaHome',
  'kb.gradle.gradleHome',
  'kb.gradle.gradleUserHome',
  'kb.gradle.vmOptions',
  'kb.gradle.properties',
  'kb.gradle.offline',
  'kb.gradle.serverPath',
  'kb.gradle.socketPort',
] as const;

function getSyncTriggerMode(): SyncTriggerMode {
  const raw = getGradleConfig().get<string>('syncOnBuildFileChange', 'manual');
  if (raw === 'manual' || raw === 'all' || raw === 'prompt' || raw === 'never') {
    return raw;
  }
  return 'manual';
}

function getSyncDebounceMs(): number {
  const raw = getGradleConfig().get<number>('syncDebounceMs', 1500);
  if (typeof raw !== 'number' || !Number.isFinite(raw)) {
    return 1500;
  }
  return Math.max(200, Math.min(10000, Math.floor(raw)));
}

function clearOutputIfConfigured(output: vscode.OutputChannel): void {
  if (getGradleConfig().get<boolean>('clearOutputBeforeRun', true) && typeof output.clear === 'function') {
    output.clear();
  }
}

function isTrackedGradleBuildFile(fsPath: string): boolean {
  return WATCHED_GRADLE_BUILD_FILE_NAMES.has(path.basename(fsPath));
}

function normalizeForCompare(filePath: string): string {
  const resolved = path.resolve(filePath);
  return process.platform === 'win32' ? resolved.toLowerCase() : resolved;
}

function isPathInsideDir(targetPath: string, rootDir: string): boolean {
  const target = normalizeForCompare(targetPath);
  const root = normalizeForCompare(rootDir);
  return target === root || target.startsWith(root + path.sep);
}

function resolveOwningGradleProjectDirs(
  filePath: string,
  treeProvider: GradleTreeProvider
): string[] {
  const configuredDirs = resolveConfiguredProjectDirs().map((dir) => path.resolve(dir));
  if (configuredDirs.length === 0) {
    return [];
  }
  const configuredByCmp = new Map<string, string>();
  for (const dir of configuredDirs) {
    configuredByCmp.set(normalizeForCompare(dir), dir);
  }
  const matched = new Set<string>();

  // 1. Longest matching ancestor among configured Gradle project roots.
  let bestAncestor: string | undefined;
  for (const dir of configuredDirs) {
    if (isPathInsideDir(filePath, dir) && (!bestAncestor || dir.length > bestAncestor.length)) {
      bestAncestor = dir;
    }
  }
  if (bestAncestor) {
    matched.add(bestAncestor);
  }

  // 2. Also match modules loaded via external composite includeBuild("../shared").
  for (const ws of treeProvider.getWorkspaces()) {
    const owningRoot = configuredByCmp.get(normalizeForCompare(ws.projectRoot));
    if (!owningRoot) {
      continue;
    }
    if ((ws.modules ?? []).some((mod) => mod.rootDir && isPathInsideDir(filePath, mod.rootDir))) {
      matched.add(owningRoot);
    }
  }

  return Array.from(matched);
}

function isLikelyAndroidProject(projectRoot?: string): boolean {
  if (!projectRoot || !fs.existsSync(projectRoot)) {
    return false;
  }
  const ignored = new Set(['.git', '.gradle', 'build', 'node_modules', 'out', 'target']);
  const scriptNames = new Set([
    'build.gradle',
    'build.gradle.kts',
    'settings.gradle',
    'settings.gradle.kts',
    'libs.versions.toml',
  ]);
  const visit = (dir: string, depth: number): boolean => {
    if (depth > 2) {
      return false;
    }
    let entries: fs.Dirent[];
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true });
    } catch {
      return false;
    }
    for (const entry of entries) {
      if (entry.isDirectory()) {
        if (!ignored.has(entry.name) && visit(path.join(dir, entry.name), depth + 1)) {
          return true;
        }
        continue;
      }
      if (!entry.isFile()) {
        continue;
      }
      if (entry.name === 'AndroidManifest.xml') {
        return true;
      }
      if (scriptNames.has(entry.name)) {
        try {
          const content = fs.readFileSync(path.join(dir, entry.name), 'utf8');
          if (content.includes('com.android.') || content.includes('id("android")')) {
            return true;
          }
        } catch {
          // ignore unreadable files
        }
      }
    }
    return false;
  };
  return visit(projectRoot, 0);
}

function detectAndroidSdkHome(projectRoot?: string): string | undefined {
  if (!projectRoot || !isLikelyAndroidProject(projectRoot)) {
    return undefined;
  }
  const localProps = path.join(projectRoot, 'local.properties');
    if (fs.existsSync(localProps)) {
      try {
        const content = fs.readFileSync(localProps, 'utf8');
        const match = /^sdk\.dir\s*=\s*(.+)$/m.exec(content);
        if (match) {
          const unescaped = match[1].trim().replace(/\\:/g, ':').replace(/\\\\/g, '\\');
          if (unescaped && fs.existsSync(unescaped)) {
            return undefined;
          }
        }
      } catch {
        // ignore read error
      }
    }
  const envHome = process.env.ANDROID_HOME?.trim();
  if (envHome && fs.existsSync(envHome)) {
    return undefined;
  }
  const envSdkRoot = process.env.ANDROID_SDK_ROOT?.trim();
  if (envSdkRoot && fs.existsSync(envSdkRoot)) {
    return undefined;
  }
  const isSdkDir = (dir: string): boolean => {
    try {
      return (
        fs.existsSync(dir) &&
        fs.statSync(dir).isDirectory() &&
        (fs.existsSync(path.join(dir, 'platforms')) || fs.existsSync(path.join(dir, 'platform-tools')))
      );
    } catch {
      return false;
    }
  };
  const pathEnv = process.env.PATH ?? '';
  for (const entry of pathEnv.split(path.delimiter)) {
    if (!entry.trim()) {
      continue;
    }
    const dir = path.resolve(entry.trim());
    if (path.basename(dir).toLowerCase() === 'platform-tools') {
      const parent = path.dirname(dir);
      if (isSdkDir(parent)) {
        return parent;
      }
    }
  }
  const home = process.env.HOME || process.env.USERPROFILE || '';
  const candidates: string[] = [];
  if (home) {
    candidates.push(
      path.join(home, 'Android', 'Sdk'),
      path.join(home, 'Android'),
      path.join(home, 'Library', 'Android', 'sdk')
    );
  }
  if (process.env.LOCALAPPDATA) {
    candidates.push(path.join(process.env.LOCALAPPDATA, 'Android', 'Sdk'));
  }
  return candidates.find((candidate) => isSdkDir(candidate));
}

function computePublishedModelFingerprint(wsCtx: WorkspaceContext): string {
  const ktsScripts = Object.entries(wsCtx.kotlinDslScripts ?? {})
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([key, info]) => [key, info?.classPath?.length ?? 0, info?.implicitImports?.length ?? 0]);
  return JSON.stringify({
    workspaceId: wsCtx.workspaceId,
    projectRoot: wsCtx.projectRoot,
    targetJavaVersion: wsCtx.targetJavaVersion ?? '',
    scriptClasspath: wsCtx.scriptClasspath ?? [],
    kotlinDslScripts: ktsScripts,
    modules: (wsCtx.modules ?? []).map((m) => ({
      name: m.name,
      rootDir: m.rootDir,
      sourceRoots: m.sourceRoots,
      testSourceRoots: m.testSourceRoots,
      generatedSourceRoots: m.generatedSourceRoots ?? [],
      testGeneratedSourceRoots: m.testGeneratedSourceRoots ?? [],
      classpath: m.classpath,
      testClasspath: m.testClasspath ?? [],
      classesDirs: m.classesDirs ?? [],
      testClassesDirs: m.testClassesDirs ?? [],
      languages: m.languages ?? [],
    })),
  });
}

function formatConfigValue(value: unknown): string {
  if (value === undefined || value === null || value === '') {
    return '<empty>';
  }
  if (Array.isArray(value)) {
    return value.length === 0 ? '[]' : value.map((entry) => String(entry)).join(', ');
  }
  return String(value);
}

function describeGradleSetting(key: string): string {
  const inspected = vscode.workspace.getConfiguration().inspect<unknown>(key);
  if (!inspected) {
    return '<unavailable>';
  }
  if (inspected.workspaceFolderValue !== undefined) {
    return `${formatConfigValue(inspected.workspaceFolderValue)} (workspace folder settings)`;
  }
  if (inspected.workspaceValue !== undefined) {
    return `${formatConfigValue(inspected.workspaceValue)} (workspace .vscode/settings.json)`;
  }
  if (inspected.globalValue !== undefined) {
    return `${formatConfigValue(inspected.globalValue)} (user settings)`;
  }
  return `${formatConfigValue(inspected.defaultValue)} (default)`;
}

function logGradleConfiguration(output: vscode.OutputChannel, title: string): void {
  output.appendLine(`[KB Gradle] ${title}`);
  for (const key of GRADLE_CONFIG_KEYS) {
    output.appendLine(`  ${key} = ${describeGradleSetting(key)}`);
  }
}

function logChangedGradleConfiguration(
  output: vscode.OutputChannel,
  event: vscode.ConfigurationChangeEvent
): string[] {
  const changed = GRADLE_CONFIG_KEYS.filter((key) => event.affectsConfiguration(key));
  if (changed.length === 0) {
    return changed;
  }
  output.appendLine('\n[KB Gradle] Configuration changed');
  for (const key of changed) {
    output.appendLine(`  ${key} -> ${describeGradleSetting(key)}`);
  }
  return changed;
}

function formatProcessCommand(executable: string, args: string[]): string {
  return [executable, ...args]
    .map((part) => (/[\s"']/.test(part) ? JSON.stringify(part) : part))
    .join(' ');
}

function isGradleFolder(folderPath: string): boolean {
  return GRADLE_FILES.some((f) => fs.existsSync(path.join(folderPath, f)));
}

function getGradleConfig(): vscode.WorkspaceConfiguration {
  return vscode.workspace.getConfiguration('kb.gradle');
}

async function getWorkspaceBus(): Promise<KbWorkspaceBusApi | undefined> {
  const extension = vscode.extensions.getExtension<KbWorkspaceBusApi>('kb423.kb-java');
  return extension?.activate();
}

function moduleLanguages(module: WorkspaceContext['modules'][number]): ModuleLanguage[] {
  if (module.languages?.length) {
    return module.languages;
  }
  const roots = [
    ...(module.sourceRoots ?? []),
    ...(module.testSourceRoots ?? []),
    ...(module.generatedSourceRoots ?? []),
  ].map((root) => root.replace(/\\/g, '/').toLowerCase());
  const languages: ModuleLanguage[] = [];
  if (roots.some((root) => root.includes('/java/') || root.endsWith('/java'))) {
    languages.push('java');
  }
  if (roots.some((root) => root.includes('/kotlin/') || root.endsWith('/kotlin'))) {
    languages.push('kotlin');
  }
  return languages.length > 0 ? languages : ['java'];
}

function resolveIgnoredProjectDirs(): Set<string> {
  const folders = vscode.workspace.workspaceFolders ?? [];
  const cfg = getGradleConfig();
  const rawList = cfg.get<string[]>('ignoredProjects', []);
  const ignored = new Set<string>();
  for (const raw of rawList ?? []) {
    const trimmed = raw.trim();
    if (!trimmed) continue;
    if (path.isAbsolute(trimmed)) {
      ignored.add(normalizeForCompare(trimmed));
    } else {
      for (const folder of folders) {
        ignored.add(normalizeForCompare(path.resolve(folder.uri.fsPath, trimmed)));
      }
    }
  }
  return ignored;
}

function resolveConfiguredProjectDirs(): string[] {
  const folders = vscode.workspace.workspaceFolders ?? [];
  const cfg = getGradleConfig();
  const configuredPaths = cfg.get<string[]>('projectPaths', []);
  const ignoredDirs = resolveIgnoredProjectDirs();
  const resolved = new Set<string>();

  if (configuredPaths && configuredPaths.length > 0) {
    for (const raw of configuredPaths) {
      const trimmed = raw.trim();
      if (!trimmed) {
        continue;
      }
      if (path.isAbsolute(trimmed)) {
        const abs = path.resolve(trimmed);
        if (isGradleFolder(abs) && !ignoredDirs.has(normalizeForCompare(abs))) {
          resolved.add(abs);
        }
      } else {
        for (const folder of folders) {
          const candidate = path.resolve(folder.uri.fsPath, trimmed);
          if (isGradleFolder(candidate) && !ignoredDirs.has(normalizeForCompare(candidate))) {
            resolved.add(candidate);
          }
        }
      }
    }
    return Array.from(resolved);
  }

  for (const folder of folders) {
    const abs = path.resolve(folder.uri.fsPath);
    if (isGradleFolder(abs) && !ignoredDirs.has(normalizeForCompare(abs))) {
      resolved.add(abs);
    }
  }
  return Array.from(resolved);
}

function resolveServerPath(context: vscode.ExtensionContext): BackendLaunchSpec {
  const cfg = getGradleConfig();
  const configured = cfg.get<string>('serverPath', 'kb-gradle-server');
  return resolveBackendLaunch(
    context,
    'kb-gradle-server',
    'kb-plugin-gradle',
    'dev.kblang.gradle.Main',
    [],
    configured
  );
}

let connectionPromise: Promise<rpc.MessageConnection> | undefined;
let activeSocketPort: number | undefined;

async function getConnection(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel
): Promise<rpc.MessageConnection> {
  const configuredSocketPort = getGradleConfig().get<number>('socketPort', 0);
  if (rpcConnection && activeSocketPort === configuredSocketPort) {
    return rpcConnection;
  }
  if (rpcConnection && activeSocketPort !== configuredSocketPort) {
    rpcConnection.dispose();
    rpcConnection = undefined;
    serverProcess?.kill();
    serverProcess = undefined;
    activeSocketPort = undefined;
  }
  if (connectionPromise) {
    return connectionPromise;
  }

  connectionPromise = (async () => {
    const cfg = getGradleConfig();
    const socketPort = cfg.get<number>('socketPort', 0);

    if (socketPort > 0) {
      output.appendLine(`Connecting to existing kb-gradle-server at 127.0.0.1:${socketPort}`);
      const socket = await new Promise<net.Socket>((resolve, reject) => {
        const s = net.connect({ host: '127.0.0.1', port: socketPort }, () => resolve(s));
        s.once('error', reject);
      });
      socket.on('close', () => {
        rpcConnection = undefined;
        activeSocketPort = undefined;
      });
      socket.on('error', (err) => {
        output.appendLine(`kb-gradle-server socket error: ${err.message}`);
        rpcConnection = undefined;
        activeSocketPort = undefined;
      });
      rpcConnection = rpc.createMessageConnection(
        new rpc.StreamMessageReader(socket),
        new rpc.StreamMessageWriter(socket)
      );
      rpcConnection.listen();
      activeSocketPort = socketPort;
      return rpcConnection;
    }

    const launch = resolveServerPath(context);
    output.appendLine(
      `Starting kb-gradle-server (${launch.origin}${launch.javaHome ? `, JDK=${launch.javaHome}` : ''}): ${formatBackendLaunch(launch)}`
    );
    serverProcess = cp.spawn(launch.command, launch.args, {
      stdio: ['pipe', 'pipe', 'pipe'],
    });
    serverProcess.on('error', (err) => {
      output.appendLine(`kb-gradle-server failed to start: ${err.message}`);
      rpcConnection = undefined;
      serverProcess = undefined;
    });
    serverProcess.stderr?.on('data', (chunk: Buffer) => {
      output.append(chunk.toString('utf8'));
    });
    serverProcess.on('exit', (code, signal) => {
      output.appendLine(
        `kb-gradle-server exited${code !== null ? ` with code ${code}` : ''}${signal ? ` (signal ${signal})` : ''}`
      );
      rpcConnection = undefined;
      serverProcess = undefined;
    });

    if (!serverProcess.stdout || !serverProcess.stdin) {
      throw new Error('Failed to attach stdio to kb-gradle-server');
    }

    rpcConnection = rpc.createMessageConnection(
      new rpc.StreamMessageReader(serverProcess.stdout),
      new rpc.StreamMessageWriter(serverProcess.stdin)
    );
    rpcConnection.listen();
    activeSocketPort = 0;
    return rpcConnection;
  })();

  try {
    return await connectionPromise;
  } finally {
    connectionPromise = undefined;
  }
}

function resolveGradleExecutable(projectRoot: string): string {
  const cfg = getGradleConfig();
  const gradleHome = cfg.get<string>('gradleHome', '').trim();
  const binName = process.platform === 'win32' ? 'gradle.bat' : 'gradle';
  if (gradleHome) {
    const customBin = path.join(gradleHome, 'bin', binName);
    if (fs.existsSync(customBin)) {
      return customBin;
    }
  }
  const wrapperName = process.platform === 'win32' ? 'gradlew.bat' : 'gradlew';
  const wrapperPath = path.join(projectRoot, wrapperName);
  if (fs.existsSync(wrapperPath)) {
    return wrapperPath;
  }
  return binName;
}

function buildGradleEnv(
  extraEnv?: Record<string, string>,
  projectRoot?: string
): NodeJS.ProcessEnv {
  const cfg = getGradleConfig();
  const env: NodeJS.ProcessEnv = { ...process.env, ...(extraEnv ?? {}) };
  const javaHome = cfg.get<string>('javaHome', '').trim();
  const gradleHome = cfg.get<string>('gradleHome', '').trim();
  const gradleUserHome = cfg.get<string>('gradleUserHome', '').trim();

  if (javaHome) {
    env.JAVA_HOME = javaHome;
    env.PATH = `${path.join(javaHome, 'bin')}${path.delimiter}${env.PATH ?? ''}`;
  }
  if (gradleHome) {
    env.GRADLE_HOME = gradleHome;
    env.PATH = `${path.join(gradleHome, 'bin')}${path.delimiter}${env.PATH ?? ''}`;
  }
  if (gradleUserHome) {
    env.GRADLE_USER_HOME = gradleUserHome;
  }
  if (!env.ANDROID_HOME && !env.ANDROID_SDK_ROOT) {
    const detectedSdk = detectAndroidSdkHome(projectRoot);
    if (detectedSdk) {
      env.ANDROID_HOME = detectedSdk;
      env.ANDROID_SDK_ROOT = detectedSdk;
    }
  }
  return env;
}

function getGradleProperties(cfg: vscode.WorkspaceConfiguration): Record<string, string> {
  const raw = cfg.get<Record<string, unknown>>('properties', {});
  const out: Record<string, string> = {};
  if (!raw || typeof raw !== 'object') {
    return out;
  }
  for (const key of Object.keys(raw).sort()) {
    const trimmed = key.trim();
    if (!trimmed) continue;
    const val = raw[key];
    if (val === undefined || val === null) continue;
    out[trimmed] = String(val);
  }
  return out;
}

function toGradlePropertyArgs(props: Record<string, string>): string[] {
  return Object.entries(props).map(([k, v]) => `-P${k}=${v}`);
}

function buildGradleBaseArgs(isOffline: boolean): string[] {
  const cfg = getGradleConfig();
  const args = ['--console=plain'];
  const javaHome = cfg.get<string>('javaHome', '').trim();
  if (javaHome) {
    args.push(`-Dorg.gradle.java.home=${javaHome}`);
  }
  const gradleUserHome = cfg.get<string>('gradleUserHome', '').trim();
  if (gradleUserHome) {
    args.push('--gradle-user-home', gradleUserHome);
  }
  const vmOptions = cfg.get<string>('vmOptions', '').trim();
  if (vmOptions) {
    args.push(`-Dorg.gradle.jvmargs=${vmOptions}`);
  }
  args.push(...toGradlePropertyArgs(getGradleProperties(cfg)));
  if (isOffline || cfg.get<boolean>('offline', false)) {
    args.push('--offline');
  }
  return args;
}

function runGradleCommand(
  projectRoot: string,
  taskArgs: string[],
  output: vscode.OutputChannel,
  treeProvider: GradleTreeProvider
): void {
  if (activeBuildProcess) {
    void vscode.window.showWarningMessage(
      'KB Gradle: A build is already running. Stop it first before starting another.'
    );
    output.show(true);
    return;
  }

  logGradleConfiguration(output, 'Effective configuration for command');
  const cfg = getGradleConfig();
  const exe = resolveGradleExecutable(projectRoot);
  const args = [...taskArgs, '--console=plain'];

  const javaHome = cfg.get<string>('javaHome', '').trim();
  if (javaHome) {
    args.push(`-Dorg.gradle.java.home=${javaHome}`);
  }
  const gradleUserHome = cfg.get<string>('gradleUserHome', '').trim();
  if (gradleUserHome) {
    args.push('--gradle-user-home', gradleUserHome);
  }
  const vmOptions = cfg.get<string>('vmOptions', '').trim();
  if (vmOptions) {
    args.push(`-Dorg.gradle.jvmargs=${vmOptions}`);
  }
  args.push(...toGradlePropertyArgs(getGradleProperties(cfg)));
  if (treeProvider.isOfflineMode() || cfg.get<boolean>('offline', false)) {
    args.push('--offline');
  }
  const hasExplicitSkipOrTestTask =
    taskArgs.includes('-x') ||
    taskArgs.some((t) => /(?:^|:)(?:test|check|connectedAndroidTest)$/i.test(t));
  if (cfg.get<boolean>('skipTests', false) && !hasExplicitSkipOrTestTask) {
    args.push('-x', 'test');
  }

  clearOutputIfConfigured(output);
  output.show(true);
  output.appendLine(`\n[KB Gradle] > ${formatProcessCommand(exe, args)} (cwd: ${projectRoot})`);
  const startedAt = Date.now();
  const gradleEnv = buildGradleEnv(undefined, projectRoot);
  output.appendLine('[KB Gradle] Process environment');
  output.appendLine(`  JAVA_HOME=${formatConfigValue(gradleEnv.JAVA_HOME)}`);
  output.appendLine(`  GRADLE_HOME=${formatConfigValue(gradleEnv.GRADLE_HOME)}`);
  output.appendLine(`  GRADLE_USER_HOME=${formatConfigValue(gradleEnv.GRADLE_USER_HOME)}`);
  output.appendLine(`  vmOptions=${formatConfigValue(vmOptions)}`);
  output.appendLine(`  offline=${treeProvider.isOfflineMode() || cfg.get<boolean>('offline', false)}`);

  const child = spawnCrossPlatform(exe, args, {
    cwd: projectRoot,
    env: gradleEnv,
    detached: process.platform !== 'win32',
  });
  activeBuildProcess = child;
  void vscode.commands.executeCommand('setContext', 'kb.gradle.buildRunning', true);

  child.stdout?.on('data', (chunk: Buffer) => {
    output.append(chunk.toString('utf8'));
  });
  child.stderr?.on('data', (chunk: Buffer) => {
    output.append(chunk.toString('utf8'));
  });
  child.on('error', (err) => {
    output.appendLine(`[KB Gradle] Failed to start process: ${err.message}`);
    activeBuildProcess = undefined;
    void vscode.commands.executeCommand('setContext', 'kb.gradle.buildRunning', false);
  });
  child.on('close', (code, signal) => {
    const elapsedMs = Date.now() - startedAt;
    if (signal) {
      output.appendLine(`\n[KB Gradle] Build cancelled (signal ${signal}) after ${elapsedMs}ms.`);
    } else {
      output.appendLine(`\n[KB Gradle] Build finished with exit code ${code} (${elapsedMs}ms).`);
    }
    activeBuildProcess = undefined;
    void vscode.commands.executeCommand('setContext', 'kb.gradle.buildRunning', false);
  });
}

function runGradleTask(
  node: GradleNode | undefined,
  output: vscode.OutputChannel,
  treeProvider: GradleTreeProvider
): void {
  if (!node || node.kind !== 'task') {
    return;
  }
  const root = node.context.projectRoot;
  const targetTask = node.isRoot ? node.task.name : node.task.path;
  runGradleCommand(root, [targetTask], output, treeProvider);
}

async function executeCustomTask(
  output: vscode.OutputChannel,
  treeProvider: GradleTreeProvider
): Promise<void> {
  const workspaces = treeProvider.getWorkspaces();
  if (workspaces.length === 0) {
    void vscode.window.showWarningMessage('No Gradle project loaded.');
    return;
  }

  let targetRoot = workspaces[0].projectRoot;
  if (workspaces.length > 1) {
    const picked = await vscode.window.showQuickPick(
      workspaces.map((w) => {
        const rootKey = path.resolve(w.projectRoot);
        const rootModule = w.modules.find((m) => m.rootDir && path.resolve(m.rootDir) === rootKey);
        const label = rootModule?.name?.trim() || path.basename(w.projectRoot);
        return { label, description: w.projectRoot, root: w.projectRoot };
      }),
      { placeHolder: 'Select Gradle project' }
    );
    if (!picked) {
      return;
    }
    targetRoot = picked.root;
  }

  const input = await vscode.window.showInputBox({
    prompt: 'Enter Gradle tasks / arguments (e.g. clean build -x test)',
    placeHolder: 'build',
  });
  if (!input || !input.trim()) {
    return;
  }
  const tokens = input.trim().split(/\s+/);
  runGradleCommand(targetRoot, tokens, output, treeProvider);
}

function stopRunningBuild(output: vscode.OutputChannel): void {
  if (!activeBuildProcess) {
    return;
  }
  const proc = activeBuildProcess;
  output.appendLine('\n[KB Gradle] Stopping running build...');
  killProcessTree(proc);
}

async function openBuildFile(node: GradleNode | undefined): Promise<void> {
  if (!node || (node.kind !== 'module' && node.kind !== 'workspace')) {
    return;
  }
  const dir = node.kind === 'module' ? node.module.rootDir : node.context.projectRoot;
  for (const name of ['build.gradle.kts', 'build.gradle', 'settings.gradle.kts', 'settings.gradle']) {
    const candidate = path.join(dir, name);
    if (fs.existsSync(candidate)) {
      const doc = await vscode.workspace.openTextDocument(candidate);
      await vscode.window.showTextDocument(doc);
      return;
    }
  }
}

async function linkGradleProject(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: GradleTreeProvider
): Promise<void> {
  const picked = await vscode.window.showOpenDialog({
    canSelectFiles: false,
    canSelectFolders: true,
    canSelectMany: false,
    openLabel: 'Link Gradle Project',
  });
  if (!picked || picked.length === 0) {
    return;
  }
  const selectedDir = path.resolve(picked[0].fsPath);
  if (!isGradleFolder(selectedDir)) {
    void vscode.window.showWarningMessage(`No Gradle build script found in ${selectedDir}`);
    return;
  }

  const folders = vscode.workspace.workspaceFolders ?? [];
  let storedPath = selectedDir;
  if (folders.length > 0) {
    const rel = path.relative(folders[0].uri.fsPath, selectedDir);
    if (rel && !rel.startsWith('..') && !path.isAbsolute(rel)) {
      storedPath = rel;
    }
  }

  const cfg = getGradleConfig();
  const current = cfg.get<string[]>('projectPaths', []);
  if (!current.includes(storedPath)) {
    const updated = [...current, storedPath];
    await cfg.update('projectPaths', updated, vscode.ConfigurationTarget.Workspace);
  }
  await importAllGradleFolders(context, output, treeProvider, {
    forceRefresh: true,
    targetDirs: [selectedDir],
  });
}

function createFailedWorkspaceFallback(dir: string, errMsg: string): WorkspaceContext {
  const normalizedDir = path.resolve(dir);
  const prevGood = lastGoodWorkspaces.get(normalizedDir);
  if (prevGood) {
    return {
      ...prevGood,
      fromCache: true,
      stale: true,
      syncError: errMsg,
    };
  }
  return {
    workspaceId: normalizedDir,
    projectRoot: normalizedDir,
    buildTool: 'gradle',
    modules: [],
    fromCache: false,
    stale: true,
    syncError: errMsg,
  };
}

async function ignoreGradleProject(
  node: GradleNode | undefined,
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: GradleTreeProvider
): Promise<void> {
  if (!node || node.kind !== 'workspace') {
    return;
  }
  const targetDir = path.resolve(node.context.projectRoot);
  const cfg = getGradleConfig();
  const current = cfg.get<string[]>('ignoredProjects', []);
  const next = Array.from(new Set([...(current ?? []), targetDir]));
  await cfg.update('ignoredProjects', next, vscode.ConfigurationTarget.Workspace);
  output.appendLine(`[KB Gradle] Ignored project: ${targetDir}`);
  void vscode.window.showInformationMessage(`KB Gradle: Ignored ${path.basename(targetDir)}`);
  await importAllGradleFolders(context, output, treeProvider);
}

async function unignoreGradleProject(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: GradleTreeProvider
): Promise<void> {
  const cfg = getGradleConfig();
  const current = cfg.get<string[]>('ignoredProjects', []);
  if (!current || current.length === 0) {
    void vscode.window.showInformationMessage('KB Gradle: No ignored Gradle projects.');
    return;
  }
  const picked = await vscode.window.showQuickPick(
    current.map((entry) => ({
      label: path.basename(entry) || entry,
      description: entry,
      raw: entry,
    })),
    { placeHolder: 'Select Gradle project to unignore' }
  );
  if (!picked) {
    return;
  }
  const next = current.filter((entry) => entry !== picked.raw);
  await cfg.update('ignoredProjects', next, vscode.ConfigurationTarget.Workspace);
  output.appendLine(`[KB Gradle] Unignored project: ${picked.raw}`);
  await importAllGradleFolders(context, output, treeProvider, { forceRefresh: true });
}

async function importAllGradleFolders(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: GradleTreeProvider,
  options: { forceRefresh?: boolean; syncOnline?: boolean; downloadSources?: boolean; targetDirs?: string[] } = {}
): Promise<void> {
  const incomingTargets =
    options.targetDirs && options.targetDirs.length > 0
      ? new Set(options.targetDirs.map((dir) => path.resolve(dir)))
      : null;

  if (gradleImportInFlight) {
    const prevTargets = pendingGradleImportOptions?.targetDirs;
    const mergedTargets =
      pendingGradleImportOptions === undefined
        ? incomingTargets
        : prevTargets === null || prevTargets === undefined || incomingTargets === null
          ? null
          : new Set([...prevTargets, ...incomingTargets]);
    pendingGradleImportOptions = {
      forceRefresh: Boolean(pendingGradleImportOptions?.forceRefresh || options.forceRefresh),
      syncOnline: Boolean(pendingGradleImportOptions?.syncOnline || options.syncOnline),
      downloadSources: Boolean(pendingGradleImportOptions?.downloadSources || options.downloadSources),
      targetDirs: mergedTargets,
    };
    return gradleImportInFlight;
  }

  gradleImportInFlight = runGradleImportOnce(context, output, treeProvider, options).finally(async () => {
    gradleImportInFlight = undefined;
    if (pendingGradleImportOptions) {
      const next = pendingGradleImportOptions;
      pendingGradleImportOptions = undefined;
      await importAllGradleFolders(context, output, treeProvider, {
        forceRefresh: next.forceRefresh,
        syncOnline: next.syncOnline,
        downloadSources: next.downloadSources,
        targetDirs: next.targetDirs ? Array.from(next.targetDirs) : undefined,
      });
    }
  });
  return gradleImportInFlight;
}

async function runGradleImportOnce(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: GradleTreeProvider,
  options: { forceRefresh?: boolean; syncOnline?: boolean; downloadSources?: boolean; targetDirs?: string[] } = {}
): Promise<void> {
  if (options.forceRefresh === true) {
    output.show(true);
  }
  const allGradleDirs = resolveConfiguredProjectDirs().map((dir) => path.resolve(dir));
  const prevWorkspaces = treeProvider.getWorkspaces();
  if (allGradleDirs.length === 0) {
    output.appendLine('[KB Gradle] No Gradle projects discovered; clear the Gradle tree.');
    treeProvider.setWorkspaces([]);
    void vscode.commands.executeCommand('setContext', 'kb.gradle.hasProjects', false);
    lastGoodWorkspaces.clear();
    publishedModelFingerprints.clear();
    workspaceBus ??= await getWorkspaceBus();
    if (workspaceBus) {
      for (const prev of prevWorkspaces) {
        workspaceBus.clearWorkspace(prev.projectRoot, 'gradle');
      }
    }
    return;
  }

  const allDirsCmp = new Set(allGradleDirs.map((dir) => normalizeForCompare(dir)));
  const isScoped = Boolean(options.targetDirs && options.targetDirs.length > 0);
  const targetCmp = isScoped
    ? new Set(options.targetDirs!.map((dir) => normalizeForCompare(dir)))
    : undefined;
  const dirsToImport = isScoped
    ? allGradleDirs.filter((dir) => targetCmp!.has(normalizeForCompare(dir)))
    : allGradleDirs;

  if (dirsToImport.length === 0) {
    return;
  }

  clearOutputIfConfigured(output);
  output.appendLine('\n[KB Gradle] Starting project import');
  output.appendLine(`  forceRefresh=${options.forceRefresh === true}, scoped=${isScoped}`);
  logGradleConfiguration(output, 'Effective import configuration');
  // Sidebar visibility is governed strictly by Gradle project detection, never by sync success.
  void vscode.commands.executeCommand('setContext', 'kb.gradle.hasProjects', true);
  output.appendLine(`[KB Gradle] Projects: ${dirsToImport.join(', ')}`);

  const cfg = getGradleConfig();
  const configuredOffline = cfg.get<boolean>('offline', false);
  const offline = options.syncOnline ? false : configuredOffline;
  treeProvider.setOfflineMode(offline);

  workspaceBus ??= await getWorkspaceBus();
  const workspaceByCmp = new Map<string, WorkspaceContext>();
  for (const prev of prevWorkspaces) {
    const key = normalizeForCompare(prev.projectRoot);
    if (allDirsCmp.has(key)) {
      workspaceByCmp.set(key, prev);
    } else {
      lastGoodWorkspaces.delete(path.resolve(prev.projectRoot));
      publishedModelFingerprints.delete(path.resolve(prev.projectRoot));
      workspaceBus?.clearWorkspace(prev.projectRoot, 'gradle');
    }
  }
  const buildOrderedWorkspaces = (): WorkspaceContext[] =>
    allGradleDirs
      .map((dir) => workspaceByCmp.get(normalizeForCompare(dir)))
      .filter((ws): ws is WorkspaceContext => Boolean(ws));

  if (!workspaceBus) {
    const errMsg = 'kb423.kb-java extension not found; cannot publish WorkspaceContext.';
    output.appendLine(errMsg);
    for (const dir of dirsToImport) {
      workspaceByCmp.set(normalizeForCompare(dir), createFailedWorkspaceFallback(dir, errMsg));
    }
    treeProvider.setWorkspaces(buildOrderedWorkspaces());
    return;
  }

  let conn: rpc.MessageConnection;
  try {
    conn = await getConnection(context, output);
  } catch (err) {
    const errMsg = String(err);
    output.appendLine(`[KB Gradle] Failed to connect to kb-gradle-server: ${errMsg}`);
    for (const dir of dirsToImport) {
      workspaceByCmp.set(normalizeForCompare(dir), createFailedWorkspaceFallback(dir, errMsg));
    }
    treeProvider.setWorkspaces(buildOrderedWorkspaces());
    notifyStaleFallback(
      context,
      output,
      treeProvider,
      dirsToImport[0],
      errMsg,
      lastGoodWorkspaces.has(path.resolve(dirsToImport[0]))
    );
    return;
  }

  const javaHome = cfg.get<string>('javaHome', '').trim();
  const gradleHome = cfg.get<string>('gradleHome', '').trim();
  const gradleUserHome = cfg.get<string>('gradleUserHome', '').trim();
  const vmOptions = cfg.get<string>('vmOptions', '').trim();
  const properties = getGradleProperties(cfg);

  const bus = workspaceBus;
  const needsInitialSyncSuppression = dirsToImport.some(
    (dir) => !lastGoodWorkspaces.has(path.resolve(dir))
  );
  if (needsInitialSyncSuppression) {
    gradleSyncDepth++;
    if (gradleSyncDepth === 1) {
      bus.sendJvmNotification?.('kb/syncStatus', { syncing: true });
    }
  }
  const runImportLoop = async (): Promise<void> => {
    for (const dir of dirsToImport) {
      const normalizedDir = path.resolve(dir);
      try {
        const params: GradleImportParams = {
          rootDir: dir,
          forceRefresh: options.forceRefresh ?? false,
          javaHome: javaHome || undefined,
          gradleHome: gradleHome || undefined,
          gradleUserHome: gradleUserHome || undefined,
          vmOptions: vmOptions || undefined,
          properties: Object.keys(properties).length > 0 ? properties : undefined,
          offline,
          downloadSources: options.downloadSources ?? false,
        };
        output.appendLine(`Importing Gradle project: ${dir}`);
        const wsCtx = await conn.sendRequest<WorkspaceContext>('kb/importProject', params);
        const enriched: WorkspaceContext = {
          ...wsCtx,
          buildTool: 'gradle',
          modules: wsCtx.modules.map((module) => ({
            ...module,
            languages: moduleLanguages(module),
          })),
        };
        workspaceByCmp.set(normalizeForCompare(normalizedDir), enriched);
        treeProvider.setWorkspaces(buildOrderedWorkspaces());
        const fingerprint = computePublishedModelFingerprint(enriched);
        const prevFingerprint = publishedModelFingerprints.get(normalizedDir);

        if (enriched.stale) {
          if (!lastGoodWorkspaces.has(normalizedDir)) {
            lastGoodWorkspaces.set(normalizedDir, enriched);
          }
          if (prevFingerprint !== fingerprint) {
            bus.publishWorkspace(enriched);
            publishedModelFingerprints.set(normalizedDir, fingerprint);
          }
          output.appendLine(
            `[KB Gradle] Sync failed for ${dir}; keeping last-known-good configuration (${enriched.modules.length} module(s)).\n${enriched.syncError ?? 'unknown error'}`
          );
          notifyStaleFallback(context, output, treeProvider, dir, enriched.syncError);
        } else {
          lastGoodWorkspaces.set(normalizedDir, enriched);
          bus.publishWorkspace(enriched);
          publishedModelFingerprints.set(normalizedDir, fingerprint);
          const cacheTag = enriched.fromCache ? ' [snapshot cache]' : '';
          const durationTag = enriched.importDurationMs !== undefined ? ` in ${enriched.importDurationMs}ms` : '';
          output.appendLine(
            `Published Gradle project (${enriched.modules.length} module(s))${cacheTag}${durationTag} to the workspace bus.`
          );
        }
      } catch (err) {
        const errMsg = String(err);
        output.appendLine(`Failed to import ${dir}: ${errMsg}`);
        const fallback = createFailedWorkspaceFallback(dir, errMsg);
        workspaceByCmp.set(normalizeForCompare(normalizedDir), fallback);
        treeProvider.setWorkspaces(buildOrderedWorkspaces());
        const hasLastGood = fallback.modules.length > 0;
        if (hasLastGood) {
          output.appendLine(
            `[KB Gradle] Preserving in-memory last-known-good configuration for ${dir} (${fallback.modules.length} module(s)).`
          );
        }
        notifyStaleFallback(context, output, treeProvider, dir, errMsg, hasLastGood);
      }
    }
  };
  try {
    if (typeof vscode.window.withProgress === 'function') {
      await vscode.window.withProgress({ location: { viewId: 'kbGradleProjects' } }, runImportLoop);
    } else {
      await runImportLoop();
    }
    treeProvider.setWorkspaces(buildOrderedWorkspaces());
    void vscode.commands.executeCommand('setContext', 'kb.gradle.hasProjects', true);
  } finally {
    if (needsInitialSyncSuppression) {
      gradleSyncDepth = Math.max(0, gradleSyncDepth - 1);
      if (gradleSyncDepth === 0) {
        workspaceBus.sendJvmNotification?.('kb/syncStatus', { syncing: false });
      }
    }
  }
}

function relativizeErrorPath(rawPath: string, projectRoot?: string): string {
  const cleaned = rawPath.trim().replace(/^file:\/\//i, '');
  if (projectRoot) {
    const absRoot = path.resolve(projectRoot);
    const absPath = path.resolve(cleaned);
    const rel = path.relative(absRoot, absPath);
    if (rel && !rel.startsWith('..') && !path.isAbsolute(rel)) {
      return rel.replace(/\\/g, '/');
    }
    if (absPath === absRoot) {
      return path.basename(absRoot);
    }
  }
  const parts = cleaned.replace(/\\/g, '/').split('/').filter(Boolean);
  return parts.length >= 2 ? parts.slice(-2).join('/') : (parts[0] ?? cleaned);
}

function formatCompactErrorSummary(
  errorSummary?: string,
  projectRoot?: string,
  maxLen = 360
): string {
  if (!errorSummary) {
    return '';
  }
  const lines = errorSummary
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line.length > 0);
  if (lines.length === 0) {
    return '';
  }

  let compactLocation: string | undefined;
  let diagnosticLine: string | undefined;
  for (const line of lines) {
    if (!compactLocation) {
      const fileMatch = /^(?:Build|Settings) file '([^']+)'(?: line:\s*(\d+))?/i.exec(line)
        ?? /^Script '([^']+)'(?: line:\s*(\d+))?/i.exec(line);
      if (fileMatch) {
        const rel = relativizeErrorPath(fileMatch[1], projectRoot);
        compactLocation = fileMatch[2] ? `${rel}:${fileMatch[2]}` : rel;
        continue;
      }
      const ktsMatch = /^e:\s+(?:file:\/\/)?(.+?):(\d+):(\d+):\s*(.+)$/.exec(line);
      if (ktsMatch) {
        const rel = relativizeErrorPath(ktsMatch[1], projectRoot);
        compactLocation = `${rel}:${ktsMatch[2]}:${ktsMatch[3]}`;
        diagnosticLine = ktsMatch[4].trim();
        break;
      }
    }
    if (!diagnosticLine) {
      if (line.startsWith('^ ')) {
        diagnosticLine = line.slice(2).trim();
      } else if (
        line.includes('Unresolved reference') ||
        line.startsWith('Expecting ') ||
        line.startsWith('Unexpected ') ||
        line.startsWith('Caused by:')
      ) {
        diagnosticLine = line;
      }
    }
  }

  let chosen: string;
  if (compactLocation && diagnosticLine) {
    chosen = `${compactLocation}: ${diagnosticLine}`;
  } else if (diagnosticLine) {
    chosen = diagnosticLine;
  } else if (compactLocation) {
    const rest = lines.find(
      (line) =>
        line !== 'Script compilation error:' &&
        !line.startsWith("Build file '") &&
        !line.startsWith("Settings file '") &&
        !line.startsWith("build file '") &&
        !line.startsWith("Script '")
    );
    chosen = rest ? `${compactLocation}: ${rest}` : compactLocation;
  } else {
    chosen = lines.find((line) => line !== 'Script compilation error:') ?? lines[0];
  }

  if (projectRoot) {
    const escapedRoot = projectRoot.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    chosen = chosen.replace(new RegExp(escapedRoot + '[\\\\/]?', 'g'), '');
  }
  return chosen.length > maxLen ? `${chosen.slice(0, maxLen - 3)}...` : chosen;
}

function notifyStaleFallback(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: GradleTreeProvider,
  dir: string,
  errorSummary?: string,
  hasLastGood = true
): void {
  if (staleToastVisible) {
    return;
  }
  staleToastVisible = true;
  const projectName = path.basename(dir);
  const compact = formatCompactErrorSummary(errorSummary, dir, 360);
  const shortErr = compact ? `: ${compact}` : '';
  const suffix = hasLastGood ? ' (using last good config)' : '';
  void vscode.window
    .showWarningMessage(
      `KB Gradle sync failed for ${projectName}${suffix}${shortErr}`,
      'Reload',
      'Show Output'
    )
    .then((choice) => {
      staleToastVisible = false;
      if (choice === 'Reload') {
        void importAllGradleFolders(context, output, treeProvider, {
          forceRefresh: true,
          targetDirs: [path.resolve(dir)],
        });
      } else if (choice === 'Show Output') {
        output.show(true);
      }
    });
}

function scheduleGradleSyncOrPrompt(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: GradleTreeProvider,
  targetRoots: string[],
  reasonLabel: string,
  action: 'sync' | 'prompt'
): void {
  if (targetRoots.length === 0) {
    return;
  }
  for (const root of targetRoots) {
    pendingSyncRoots.add(path.resolve(root));
  }
  pendingSyncLabels.add(reasonLabel);
  if (action === 'sync') {
    pendingSyncAction = 'sync';
  }
  if (syncDebounceTimer) {
    clearTimeout(syncDebounceTimer);
  }
  const debounceMs = getSyncDebounceMs();
  syncDebounceTimer = setTimeout(() => {
    syncDebounceTimer = undefined;
    const targetDirs = Array.from(pendingSyncRoots);
    const labelSummary = Array.from(pendingSyncLabels).join(', ');
    const actionToRun = pendingSyncAction;
    pendingSyncRoots.clear();
    pendingSyncLabels.clear();
    pendingSyncAction = 'prompt';
    if (targetDirs.length === 0) {
      return;
    }
    if (actionToRun === 'sync') {
      output.appendLine(
        `[KB Gradle] Triggering debounced sync for ${targetDirs.map((d) => path.basename(d)).join(', ')} (${labelSummary})`
      );
      void importAllGradleFolders(context, output, treeProvider, { targetDirs });
      return;
    }
    if (syncPromptVisible) {
      return;
    }
    syncPromptVisible = true;
    const projectNames = targetDirs.map((d) => path.basename(d)).join(', ');
    void vscode.window
      .showInformationMessage(
        `Gradle build configuration changed in ${projectNames} (${labelSummary}). Reload Gradle project?`,
        'Reload Gradle',
        'Always on Manual Save',
        'Ignore'
      )
      .then(async (choice) => {
        syncPromptVisible = false;
        if (choice === 'Reload Gradle') {
          void importAllGradleFolders(context, output, treeProvider, { targetDirs });
        } else if (choice === 'Always on Manual Save') {
          await getGradleConfig().update(
            'syncOnBuildFileChange',
            'manual',
            vscode.ConfigurationTarget.Workspace
          );
          void importAllGradleFolders(context, output, treeProvider, { targetDirs });
        }
      });
  }, debounceMs);
}

export async function activate(context: vscode.ExtensionContext): Promise<KbGradleExtensionApi> {
  const output = vscode.window.createOutputChannel('KB Gradle');
  workspaceBus = await getWorkspaceBus();
  if (!workspaceBus) {
    output.appendLine(
      'kb423.kb-java extension not found; Gradle workspaces cannot reach the unified Java/Kotlin LSP.'
    );
  }
  const treeProvider = new GradleTreeProvider(context.extensionPath);
  const treeView = vscode.window.createTreeView('kbGradleProjects', {
    treeDataProvider: treeProvider,
    showCollapseAll: true,
  });

  registerGradleInlineRunAdapter(context);
  registerGradleScriptIntellisense(context, {
    getWorkspaces: () => workspaceBus?.getAllWorkspaces(['gradle']) ?? [],
    analyzeGroovyScript: async (params: AnalyzeGroovyScriptParams): Promise<AnalyzeGroovyScriptResult | undefined> => {
      try {
        const conn = await getConnection(context, output);
        return await conn.sendRequest<AnalyzeGroovyScriptResult>('kb/analyzeGroovyScript', params);
      } catch (err) {
        output.appendLine(`[KB Gradle] Groovy script analysis failed: ${String(err)}`);
        return undefined;
      }
    },
    resolveGradleApiClass: async (fqn: string, scriptClasspath: string[]): Promise<string | undefined> => {
      try {
        const conn = await getConnection(context, output);
        const res = await conn.sendRequest<string | null>('kb/resolveGradleApiClass', {
          fqn,
          scriptClasspath,
        });
        return res ?? undefined;
      } catch (err) {
        output.appendLine(`[KB Gradle] resolveGradleApiClass(${fqn}) failed: ${String(err)}`);
        return undefined;
      }
    },
  });

  const runnerHelpers: GradleRunnerHelpers = {
    resolveGradleExecutable,
    buildGradleEnv,
    buildGradleBaseArgs,
    output,
    isOffline: () => treeProvider.isOfflineMode(),
  };

  context.subscriptions.push(
    output,
    treeProvider,
    treeView,
    vscode.commands.registerCommand('kb.gradle.linkProject', () =>
      linkGradleProject(context, output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.gradle.refreshWorkspace', () =>
      importAllGradleFolders(context, output, treeProvider, {
        forceRefresh: true,
        syncOnline: true,
      })
    ),
    vscode.commands.registerCommand('kb.gradle.executeTask', () =>
      executeCustomTask(output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.gradle.stopBuild', () =>
      stopRunningBuild(output)
    ),
    vscode.commands.registerCommand('kb.gradle.runTask', (node: GradleNode) =>
      runGradleTask(node, output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.gradle.debugTask', async (node: GradleNode) => {
      if (!node || node.kind !== 'task') {
        return;
      }
      const taskPath = node.isRoot ? node.task.name : node.task.path;
      await debugGradleTask(
        {
          projectRoot: node.context.projectRoot,
          moduleRootDir: node.module.rootDir,
          projectName: node.module.name,
          taskName: node.task.name,
          taskPath,
        },
        runnerHelpers
      );
    }),
    vscode.commands.registerCommand('kb.gradle._launchMain', async (req: GradleMainLaunchRequest) => {
      if (!req || !req.projectRoot || !req.mainClass) {
        return false;
      }
      return launchMainWithGradle(req, runnerHelpers);
    }),
    vscode.commands.registerCommand('kb.gradle.toggleOffline', async () => {
      const cfg = getGradleConfig();
      const next = !cfg.get<boolean>('offline', false);
      output.appendLine(`\n[KB Gradle] Toggle offline mode -> ${next}`);
      await cfg.update('offline', next, vscode.ConfigurationTarget.Workspace);
      treeProvider.setOfflineMode(next);
      void vscode.window.showInformationMessage(
        `KB Gradle: Offline mode (--offline) ${next ? 'enabled' : 'disabled'}`
      );
    }),
    vscode.commands.registerCommand('kb.gradle.toggleSkipTests', async () => {
      const cfg = getGradleConfig();
      const next = !cfg.get<boolean>('skipTests', false);
      output.appendLine(`\n[KB Gradle] Toggle skipTests -> ${next}`);
      await cfg.update('skipTests', next, vscode.ConfigurationTarget.Workspace);
      void vscode.window.showInformationMessage(
        `KB Gradle: Skip tests (-x test) ${next ? 'enabled' : 'disabled'}`
      );
    }),
    vscode.commands.registerCommand('kb.gradle.downloadSources', () =>
      importAllGradleFolders(context, output, treeProvider, {
        forceRefresh: true,
        syncOnline: true,
        downloadSources: true,
      })
    ),
    vscode.commands.registerCommand('kb.gradle.ignoreProject', (node: GradleNode) =>
      ignoreGradleProject(node, context, output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.gradle.unignoreProject', () =>
      unignoreGradleProject(context, output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.gradle.collapseAll', async () => {
      try {
        await vscode.commands.executeCommand(
          'workbench.actions.treeView.kbGradleProjects.collapseAll'
        );
      } catch {
        // ignore if view not visible
      }
    }),
    vscode.commands.registerCommand('kb.gradle.openBuildFile', (node: GradleNode) =>
      openBuildFile(node)
    ),
    vscode.commands.registerCommand('kb.gradle.showOutput', () => {
      output.show(true);
    }),
    vscode.workspace.onDidChangeWorkspaceFolders(() => {
      void importAllGradleFolders(context, output, treeProvider);
    }),
    vscode.workspace.onDidChangeConfiguration((e) => {
      const changed = logChangedGradleConfiguration(output, e);
      if (changed.length > 0) {
        output.show(true);
        void importAllGradleFolders(context, output, treeProvider);
      }
    }),
    vscode.workspace.onWillSaveTextDocument((e) => {
      if (e.document.uri.scheme === 'file' && isTrackedGradleBuildFile(e.document.uri.fsPath)) {
        pendingSaveReasons.set(path.resolve(e.document.uri.fsPath), e.reason);
      }
    }),
    vscode.workspace.onDidSaveTextDocument((doc) => {
      if (doc.uri.scheme !== 'file' || !isTrackedGradleBuildFile(doc.uri.fsPath)) {
        return;
      }
      const normPath = path.resolve(doc.uri.fsPath);
      const reason = pendingSaveReasons.get(normPath) ?? vscode.TextDocumentSaveReason.Manual;
      pendingSaveReasons.delete(normPath);
      recentEditorSaves.set(normPath, Date.now());

      const mode = getSyncTriggerMode();
      const baseName = path.basename(normPath);
      if (mode === 'never') {
        return;
      }
      const owningRoots = resolveOwningGradleProjectDirs(normPath, treeProvider);
      if (owningRoots.length === 0) {
        output.appendLine(
          `[KB Gradle] Ignoring build file save outside configured Gradle projects: ${normPath}`
        );
        return;
      }
      if (mode === 'prompt') {
        scheduleGradleSyncOrPrompt(context, output, treeProvider, owningRoots, baseName, 'prompt');
        return;
      }
      if (mode === 'all') {
        scheduleGradleSyncOrPrompt(context, output, treeProvider, owningRoots, baseName, 'sync');
        return;
      }
      // mode === 'manual': sync only on explicit manual save (Ctrl+S), ignore auto-save (AfterDelay / FocusOut)
      if (reason === vscode.TextDocumentSaveReason.Manual) {
        scheduleGradleSyncOrPrompt(context, output, treeProvider, owningRoots, `${baseName} saved`, 'sync');
      } else {
        output.appendLine(
          `[KB Gradle] Skipped auto-sync for ${baseName} (auto-save; syncOnBuildFileChange=manual)`
        );
      }
    })
  );

  const watcher = vscode.workspace.createFileSystemWatcher(
    '**/{build.gradle,build.gradle.kts,settings.gradle,settings.gradle.kts,gradle.properties,libs.versions.toml}'
  );
  const handleExternalBuildFileEvent = (uri: vscode.Uri, kind: 'changed' | 'created' | 'deleted'): void => {
    const normPath = path.resolve(uri.fsPath);
    const lastEditorSave = recentEditorSaves.get(normPath);
    if (kind === 'changed' && lastEditorSave !== undefined && Date.now() - lastEditorSave < 1500) {
      return; // Already handled by onDidSaveTextDocument
    }
    output.appendLine(`\n[KB Gradle] Build configuration ${kind} externally: ${uri.fsPath}`);

    // When a Gradle build file is newly created (e.g. Maven -> Gradle refactor) or Gradle project
    // roots are removed, immediately update sidebar visibility & import only the affected root(s).
    if (kind === 'created') {
      const discovered = resolveConfiguredProjectDirs().map((dir) => path.resolve(dir));
      const existingCmp = new Set(
        treeProvider.getWorkspaces().map((ws) => normalizeForCompare(ws.projectRoot))
      );
      const untrackedDirs = discovered.filter(
        (dir) => !existingCmp.has(normalizeForCompare(dir)) && !lastGoodWorkspaces.has(dir)
      );
      if (untrackedDirs.length > 0) {
        void vscode.commands.executeCommand('setContext', 'kb.gradle.hasProjects', true);
        void importAllGradleFolders(context, output, treeProvider, { targetDirs: untrackedDirs });
        return;
      }
    } else if (kind === 'deleted') {
      const discovered = resolveConfiguredProjectDirs().map((dir) => path.resolve(dir));
      if (discovered.length === 0) {
        const prevWorkspaces = treeProvider.getWorkspaces();
        treeProvider.setWorkspaces([]);
        lastGoodWorkspaces.clear();
        publishedModelFingerprints.clear();
        for (const prev of prevWorkspaces) {
          workspaceBus?.clearWorkspace(prev.projectRoot, 'gradle');
        }
        void vscode.commands.executeCommand('setContext', 'kb.gradle.hasProjects', false);
        return;
      }
      const survivingCmp = new Set(discovered.map((dir) => normalizeForCompare(dir)));
      const prevWorkspaces = treeProvider.getWorkspaces();
      const removedWorkspaces = prevWorkspaces.filter(
        (ws) => !survivingCmp.has(normalizeForCompare(ws.projectRoot))
      );
      if (removedWorkspaces.length > 0) {
        const remaining = prevWorkspaces.filter((ws) =>
          survivingCmp.has(normalizeForCompare(ws.projectRoot))
        );
        treeProvider.setWorkspaces(remaining);
        for (const removed of removedWorkspaces) {
          lastGoodWorkspaces.delete(path.resolve(removed.projectRoot));
          publishedModelFingerprints.delete(path.resolve(removed.projectRoot));
          workspaceBus?.clearWorkspace(removed.projectRoot, 'gradle');
        }
      }
    }

    const mode = getSyncTriggerMode();
    if (mode === 'never') {
      return;
    }
    const owningRoots = resolveOwningGradleProjectDirs(normPath, treeProvider);
    if (owningRoots.length === 0) {
      output.appendLine(
        `[KB Gradle] Ignoring external build file event outside configured Gradle projects: ${normPath}`
      );
      return;
    }
    const label = `${path.basename(normPath)} ${kind}`;
    if (mode === 'all') {
      scheduleGradleSyncOrPrompt(context, output, treeProvider, owningRoots, label, 'sync');
    } else {
      // Both 'manual' and 'prompt' prompt the user on external changes (e.g. git pull / branch switch)
      scheduleGradleSyncOrPrompt(context, output, treeProvider, owningRoots, label, 'prompt');
    }
  };
  watcher.onDidChange((uri) => handleExternalBuildFileEvent(uri, 'changed'));
  watcher.onDidCreate((uri) => handleExternalBuildFileEvent(uri, 'created'));
  watcher.onDidDelete((uri) => handleExternalBuildFileEvent(uri, 'deleted'));
  context.subscriptions.push(watcher);

  const createGradleTask = (
    taskName: string,
    projectRoot: string,
    group?: vscode.TaskGroup
  ): vscode.Task => {
    const def: vscode.TaskDefinition = { type: 'kb-gradle', task: taskName, projectRoot };
    const gradlew = path.join(projectRoot, process.platform === 'win32' ? 'gradlew.bat' : 'gradlew');
    const cmd = fs.existsSync(gradlew) ? gradlew : (process.platform === 'win32' ? 'gradle.bat' : 'gradle');
    const execution = new vscode.ShellExecution(cmd, [taskName], { cwd: projectRoot });
    const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.file(projectRoot));
    const task = new vscode.Task(
      def,
      folder ?? vscode.TaskScope.Workspace,
      `${taskName} (${path.basename(projectRoot)})`,
      'kb-gradle',
      execution,
      '$kb-gradle'
    );
    if (group) {
      task.group = group;
    }
    return task;
  };
  context.subscriptions.push(
    vscode.tasks.registerTaskProvider('kb-gradle', {
      provideTasks() {
        const dirs = resolveConfiguredProjectDirs();
        const tasks: vscode.Task[] = [];
        for (const root of dirs) {
          tasks.push(
            createGradleTask('build', root, vscode.TaskGroup.Build),
            createGradleTask('assemble', root, vscode.TaskGroup.Build),
            createGradleTask('test', root, vscode.TaskGroup.Test),
            createGradleTask('clean', root, vscode.TaskGroup.Clean)
          );
        }
        return tasks;
      },
      resolveTask(task) {
        const taskName = typeof task.definition.task === 'string' ? task.definition.task.trim() : '';
        if (!taskName) {
          return undefined;
        }
        const root =
          typeof task.definition.projectRoot === 'string' && task.definition.projectRoot
            ? task.definition.projectRoot
            : resolveConfiguredProjectDirs()[0];
        if (!root) {
          return undefined;
        }
        return createGradleTask(taskName, root, task.group);
      },
    })
  );

  // Set sidebar visibility synchronously so activate() never blocks VS Code's Activity Bar / View
  // rendering while Gradle Tooling API imports run in the background.
  const initialGradleDirs = resolveConfiguredProjectDirs();
  void vscode.commands.executeCommand('setContext', 'kb.gradle.hasProjects', initialGradleDirs.length > 0);
  if (initialGradleDirs.length > 0) {
    void importAllGradleFolders(context, output, treeProvider);
  } else {
    treeProvider.setWorkspaces([]);
  }
  return {
    apiVersion: 1,
    prepareMainLaunch: (request) => prepareMainLaunch(request, runnerHelpers),
    prepareTestLaunch: (request) => prepareTestLaunch(request, runnerHelpers),
    prepareTaskDebugLaunch: (request) => prepareTaskDebugLaunch(request, runnerHelpers),
    compileForHotReload: async (request) => {
      if (activeBuildProcess) {
        return {
          success: false,
          busy: true,
          durationMs: 0,
          errors: ['A Gradle build is already running. Wait for it to finish or stop it before hot reloading.'],
        };
      }
      return compileForHotReload(request, runnerHelpers);
    },
  };
}

export async function deactivate(): Promise<void> {
  if (syncDebounceTimer) {
    clearTimeout(syncDebounceTimer);
    syncDebounceTimer = undefined;
  }
  pendingSyncRoots.clear();
  pendingSyncLabels.clear();
  pendingSyncAction = 'prompt';
  pendingGradleImportOptions = undefined;
  gradleImportInFlight = undefined;
  pendingSaveReasons.clear();
  recentEditorSaves.clear();
  lastGoodWorkspaces.clear();
  publishedModelFingerprints.clear();
  killProcessTree(activeBuildProcess);
  activeBuildProcess = undefined;
  workspaceBus = undefined;
  rpcConnection?.dispose();
  rpcConnection = undefined;
  activeSocketPort = undefined;
  serverProcess?.kill();
  serverProcess = undefined;
}

import * as cp from 'child_process';
import * as fs from 'fs';
import * as net from 'net';
import * as path from 'path';
import * as vscode from 'vscode';
import * as rpc from 'vscode-jsonrpc/node';
import type {
  AnalyzeGroovyScriptParams,
  AnalyzeGroovyScriptResult,
  KbWorkspaceBusApi,
  ModuleLanguage,
} from '@kb-lang/workspace-protocol';
import { GradleNode, GradleTreeProvider, WorkspaceContext } from './gradleTreeProvider';
import { registerGradleScriptIntellisense } from './gradleScriptIntellisense';
import {
  BackendLaunchSpec,
  formatBackendLaunch,
  resolveBackendLaunch,
} from './backendRuntime';
import {
  debugGradleTask,
  GradleMainLaunchPlan,
  GradleMainLaunchRequest,
  GradleRunnerHelpers,
  killProcessTree,
  launchMainWithGradle,
  prepareMainLaunch,
  registerGradleInlineRunAdapter,
} from './gradleRunner';

export interface KbGradleExtensionApi {
  readonly apiVersion: number;
  prepareMainLaunch(request: GradleMainLaunchRequest): Promise<GradleMainLaunchPlan>;
}

interface GradleImportParams {
  rootDir: string;
  forceRefresh?: boolean;
  javaHome?: string;
  gradleHome?: string;
  gradleUserHome?: string;
  vmOptions?: string;
  offline?: boolean;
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
let syncPromptVisible = false;
let staleToastVisible = false;
const GRADLE_CONFIG_KEYS = [
  'kb.gradle.projectPaths',
  'kb.gradle.javaHome',
  'kb.gradle.gradleHome',
  'kb.gradle.gradleUserHome',
  'kb.gradle.vmOptions',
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

function isTrackedGradleBuildFile(fsPath: string): boolean {
  return WATCHED_GRADLE_BUILD_FILE_NAMES.has(path.basename(fsPath));
}

function computePublishedModelFingerprint(wsCtx: WorkspaceContext): string {
  return JSON.stringify({
    workspaceId: wsCtx.workspaceId,
    projectRoot: wsCtx.projectRoot,
    targetJavaVersion: wsCtx.targetJavaVersion ?? '',
    scriptClasspath: wsCtx.scriptClasspath ?? [],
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

function resolveConfiguredProjectDirs(): string[] {
  const folders = vscode.workspace.workspaceFolders ?? [];
  const cfg = getGradleConfig();
  const configuredPaths = cfg.get<string[]>('projectPaths', []);
  const resolved = new Set<string>();

  if (configuredPaths && configuredPaths.length > 0) {
    for (const raw of configuredPaths) {
      const trimmed = raw.trim();
      if (!trimmed) {
        continue;
      }
      if (path.isAbsolute(trimmed)) {
        if (isGradleFolder(trimmed)) {
          resolved.add(path.resolve(trimmed));
        }
      } else {
        for (const folder of folders) {
          const candidate = path.resolve(folder.uri.fsPath, trimmed);
          if (isGradleFolder(candidate)) {
            resolved.add(candidate);
          }
        }
      }
    }
    return Array.from(resolved);
  }

  for (const folder of folders) {
    if (isGradleFolder(folder.uri.fsPath)) {
      resolved.add(path.resolve(folder.uri.fsPath));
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

async function getConnection(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel
): Promise<rpc.MessageConnection> {
  if (rpcConnection) {
    return rpcConnection;
  }

  const cfg = getGradleConfig();
  const socketPort = cfg.get<number>('socketPort', 0);

  if (socketPort > 0) {
    output.appendLine(`Connecting to existing kb-gradle-server at 127.0.0.1:${socketPort}`);
    const socket = await new Promise<net.Socket>((resolve, reject) => {
      const s = net.connect({ host: '127.0.0.1', port: socketPort }, () => resolve(s));
      s.on('error', reject);
    });
    rpcConnection = rpc.createMessageConnection(
      new rpc.StreamMessageReader(socket),
      new rpc.StreamMessageWriter(socket)
    );
    rpcConnection.listen();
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
  return rpcConnection;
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

function buildGradleEnv(extraEnv?: Record<string, string>): NodeJS.ProcessEnv {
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
  return env;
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
  if (treeProvider.isOfflineMode() || cfg.get<boolean>('offline', false)) {
    args.push('--offline');
  }

  output.show(true);
  output.appendLine(`\n[KB Gradle] > ${formatProcessCommand(exe, args)} (cwd: ${projectRoot})`);
  const startedAt = Date.now();
  const gradleEnv = buildGradleEnv();
  output.appendLine('[KB Gradle] Process environment');
  output.appendLine(`  JAVA_HOME=${formatConfigValue(gradleEnv.JAVA_HOME)}`);
  output.appendLine(`  GRADLE_HOME=${formatConfigValue(gradleEnv.GRADLE_HOME)}`);
  output.appendLine(`  GRADLE_USER_HOME=${formatConfigValue(gradleEnv.GRADLE_USER_HOME)}`);
  output.appendLine(`  vmOptions=${formatConfigValue(vmOptions)}`);
  output.appendLine(`  offline=${treeProvider.isOfflineMode() || cfg.get<boolean>('offline', false)}`);

  const child = cp.spawn(exe, args, {
    cwd: projectRoot,
    env: gradleEnv,
    shell: process.platform === 'win32',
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
      workspaces.map((w) => ({ label: path.basename(w.projectRoot), description: w.projectRoot, root: w.projectRoot })),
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
  await importAllGradleFolders(context, output, treeProvider, { forceRefresh: true });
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

async function importAllGradleFolders(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: GradleTreeProvider,
  options: { forceRefresh?: boolean; syncOnline?: boolean } = {}
): Promise<void> {
  if (options.forceRefresh === true) {
    output.show(true);
  }
  output.appendLine('\n[KB Gradle] Starting project import');
  output.appendLine(`  forceRefresh=${options.forceRefresh === true}`);
  logGradleConfiguration(output, 'Effective import configuration');
  const gradleDirs = resolveConfiguredProjectDirs();
  if (gradleDirs.length === 0) {
    output.appendLine('[KB Gradle] No Gradle projects discovered; clear the Gradle tree.');
    treeProvider.setWorkspaces([]);
    void vscode.commands.executeCommand('setContext', 'kb.gradle.hasProjects', false);
    return;
  }
  // Sidebar visibility is governed strictly by Gradle project detection, never by sync success.
  void vscode.commands.executeCommand('setContext', 'kb.gradle.hasProjects', true);
  output.appendLine(`[KB Gradle] Projects: ${gradleDirs.join(', ')}`);

  const cfg = getGradleConfig();
  const configuredOffline = cfg.get<boolean>('offline', false);
  const offline = options.syncOnline ? false : configuredOffline;
  treeProvider.setOfflineMode(offline);

  workspaceBus ??= await getWorkspaceBus();
  if (!workspaceBus) {
    const errMsg = 'kb423.kb-java extension not found; cannot publish WorkspaceContext.';
    output.appendLine(errMsg);
    treeProvider.setWorkspaces(gradleDirs.map((dir) => createFailedWorkspaceFallback(dir, errMsg)));
    return;
  }

  let conn: rpc.MessageConnection;
  try {
    conn = await getConnection(context, output);
  } catch (err) {
    const errMsg = String(err);
    output.appendLine(`[KB Gradle] Failed to connect to kb-gradle-server: ${errMsg}`);
    treeProvider.setWorkspaces(gradleDirs.map((dir) => createFailedWorkspaceFallback(dir, errMsg)));
    notifyStaleFallback(
      context,
      output,
      treeProvider,
      gradleDirs[0],
      errMsg,
      lastGoodWorkspaces.has(path.resolve(gradleDirs[0]))
    );
    return;
  }

  const javaHome = cfg.get<string>('javaHome', '').trim();
  const gradleHome = cfg.get<string>('gradleHome', '').trim();
  const gradleUserHome = cfg.get<string>('gradleUserHome', '').trim();
  const vmOptions = cfg.get<string>('vmOptions', '').trim();

  const bus = workspaceBus;
  const imported: WorkspaceContext[] = [];
  gradleSyncDepth++;
  if (gradleSyncDepth === 1) {
    bus.sendJvmNotification?.('kb/syncStatus', { syncing: true });
  }
  const runImportLoop = async (): Promise<void> => {
    for (const dir of gradleDirs) {
      const normalizedDir = path.resolve(dir);
      try {
        const params: GradleImportParams = {
          rootDir: dir,
          forceRefresh: options.forceRefresh ?? false,
          javaHome: javaHome || undefined,
          gradleHome: gradleHome || undefined,
          gradleUserHome: gradleUserHome || undefined,
          vmOptions: vmOptions || undefined,
          offline,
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
        imported.push(enriched);
        treeProvider.setWorkspaces([...imported]);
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
            `[KB Gradle] Sync failed for ${dir}; keeping last-known-good configuration (${enriched.modules.length} module(s)). Reason: ${enriched.syncError ?? 'unknown error'}`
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
        imported.push(fallback);
        treeProvider.setWorkspaces([...imported]);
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
    treeProvider.setWorkspaces(imported);
    void vscode.commands.executeCommand('setContext', 'kb.gradle.hasProjects', true);
  } finally {
    gradleSyncDepth = Math.max(0, gradleSyncDepth - 1);
    if (gradleSyncDepth === 0) {
      workspaceBus.sendJvmNotification?.('kb/syncStatus', { syncing: false });
    }
  }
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
  const shortErr = errorSummary ? `: ${errorSummary.split('\n')[0].slice(0, 120)}` : '';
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
        void importAllGradleFolders(context, output, treeProvider, { forceRefresh: true });
      } else if (choice === 'Show Output') {
        output.show(true);
      }
    });
}

function scheduleGradleSyncOrPrompt(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: GradleTreeProvider,
  reasonLabel: string,
  action: 'sync' | 'prompt'
): void {
  if (syncDebounceTimer) {
    clearTimeout(syncDebounceTimer);
  }
  const debounceMs = getSyncDebounceMs();
  syncDebounceTimer = setTimeout(() => {
    syncDebounceTimer = undefined;
    if (action === 'sync') {
      output.appendLine(`[KB Gradle] Triggering debounced sync (${reasonLabel})`);
      void importAllGradleFolders(context, output, treeProvider);
      return;
    }
    if (syncPromptVisible) {
      return;
    }
    syncPromptVisible = true;
    void vscode.window
      .showInformationMessage(
        `Gradle build configuration changed (${reasonLabel}). Reload Gradle project?`,
        'Reload Gradle',
        'Always on Manual Save',
        'Ignore'
      )
      .then(async (choice) => {
        syncPromptVisible = false;
        if (choice === 'Reload Gradle') {
          void importAllGradleFolders(context, output, treeProvider);
        } else if (choice === 'Always on Manual Save') {
          await getGradleConfig().update(
            'syncOnBuildFileChange',
            'manual',
            vscode.ConfigurationTarget.Workspace
          );
          void importAllGradleFolders(context, output, treeProvider);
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
      if (mode === 'prompt') {
        scheduleGradleSyncOrPrompt(context, output, treeProvider, baseName, 'prompt');
        return;
      }
      if (mode === 'all') {
        scheduleGradleSyncOrPrompt(context, output, treeProvider, baseName, 'sync');
        return;
      }
      // mode === 'manual': sync only on explicit manual save (Ctrl+S), ignore auto-save (AfterDelay / FocusOut)
      if (reason === vscode.TextDocumentSaveReason.Manual) {
        scheduleGradleSyncOrPrompt(context, output, treeProvider, `${baseName} saved`, 'sync');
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

    // When a Gradle build file is newly created (e.g. Maven -> Gradle refactor) or all Gradle build
    // files are removed, immediately update sidebar visibility & import without blocking on manual-save mode.
    if (kind === 'created') {
      const discovered = resolveConfiguredProjectDirs();
      const hasUntrackedProject = discovered.some((dir) => !lastGoodWorkspaces.has(path.resolve(dir)));
      if (hasUntrackedProject) {
        void vscode.commands.executeCommand('setContext', 'kb.gradle.hasProjects', true);
        void importAllGradleFolders(context, output, treeProvider);
        return;
      }
    } else if (kind === 'deleted') {
      const discovered = resolveConfiguredProjectDirs();
      if (discovered.length === 0) {
        treeProvider.setWorkspaces([]);
        void vscode.commands.executeCommand('setContext', 'kb.gradle.hasProjects', false);
        return;
      }
    }

    const mode = getSyncTriggerMode();
    if (mode === 'never') {
      return;
    }
    const label = `${path.basename(normPath)} ${kind}`;
    if (mode === 'all') {
      scheduleGradleSyncOrPrompt(context, output, treeProvider, label, 'sync');
    } else {
      // Both 'manual' and 'prompt' prompt the user on external changes (e.g. git pull / branch switch)
      scheduleGradleSyncOrPrompt(context, output, treeProvider, label, 'prompt');
    }
  };
  watcher.onDidChange((uri) => handleExternalBuildFileEvent(uri, 'changed'));
  watcher.onDidCreate((uri) => handleExternalBuildFileEvent(uri, 'created'));
  watcher.onDidDelete((uri) => handleExternalBuildFileEvent(uri, 'deleted'));
  context.subscriptions.push(watcher);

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
  };
}

export async function deactivate(): Promise<void> {
  if (syncDebounceTimer) {
    clearTimeout(syncDebounceTimer);
    syncDebounceTimer = undefined;
  }
  pendingSaveReasons.clear();
  recentEditorSaves.clear();
  killProcessTree(activeBuildProcess);
  activeBuildProcess = undefined;
  workspaceBus = undefined;
  rpcConnection?.dispose();
  rpcConnection = undefined;
  serverProcess?.kill();
  serverProcess = undefined;
}

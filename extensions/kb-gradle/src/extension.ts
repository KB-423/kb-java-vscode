import * as cp from 'child_process';
import * as fs from 'fs';
import * as net from 'net';
import * as path from 'path';
import * as vscode from 'vscode';
import * as rpc from 'vscode-jsonrpc/node';
import { LanguageClient, LanguageClientOptions, ServerOptions } from 'vscode-languageclient/node';
import type { KbWorkspaceBusApi, ModuleLanguage } from '@kb-lang/workspace-protocol';
import { GradleNode, GradleTreeProvider, WorkspaceContext } from './gradleTreeProvider';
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
let serverProcess: cp.ChildProcess | undefined;
let rpcConnection: rpc.MessageConnection | undefined;
let activeBuildProcess: cp.ChildProcess | undefined;
let kotlinClient: LanguageClient | undefined;
let kotlinClientReady = false;
let kotlinClientStart: Promise<LanguageClient | undefined> | undefined;
let gradleSyncDepth = 0;
let workspaceBus: KbWorkspaceBusApi | undefined;
const pendingKotlinWorkspaces = new Map<string, WorkspaceContext>();
const GRADLE_CONFIG_KEYS = [
  'kb.gradle.projectPaths',
  'kb.gradle.javaHome',
  'kb.gradle.gradleHome',
  'kb.gradle.gradleUserHome',
  'kb.gradle.vmOptions',
  'kb.gradle.offline',
  'kb.gradle.serverPath',
  'kb.gradle.socketPort',
  'kb.gradle.kotlinServerPath',
] as const;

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
  const extension = vscode.extensions.getExtension<KbWorkspaceBusApi>('kb-lang.kb-workspace');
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

function workspaceHasKotlin(context: WorkspaceContext): boolean {
  return context.modules.some((module) => moduleLanguages(module).includes('kotlin'));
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

async function ensureKotlinClient(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel
): Promise<LanguageClient | undefined> {
  if (kotlinClient && kotlinClientReady) {
    return kotlinClient;
  }
  if (kotlinClientStart) {
    return kotlinClientStart;
  }
  kotlinClientStart = (async () => {
    const kotlinCfg = getGradleConfig();
    const configuredKotlin = kotlinCfg.get<string>('kotlinServerPath', 'kb-kotlin-server');
    const kotlinLaunch = resolveBackendLaunch(
      context,
      'kb-kotlin-server',
      'kb-kotlin-core',
      'dev.kblang.kotlin.Main',
      [],
      configuredKotlin
    );
    output.appendLine(
      `Starting kb-kotlin-server (${kotlinLaunch.origin}${kotlinLaunch.javaHome ? `, JDK=${kotlinLaunch.javaHome}` : ''}): ${formatBackendLaunch(kotlinLaunch)}`
    );
    const serverOptions: ServerOptions = {
      command: kotlinLaunch.command,
      args: kotlinLaunch.args,
    };
    const clientOptions: LanguageClientOptions = {
      documentSelector: [{ scheme: 'file', language: 'kotlin' }],
      synchronize: { fileEvents: vscode.workspace.createFileSystemWatcher('**/*.{kt,kts}') },
      outputChannel: output,
    };
    const client = new LanguageClient(
      'kb-kotlin',
      'KB Kotlin / KTS Language Server',
      serverOptions,
      clientOptions
    );
    kotlinClient = client;
    await client.start();
    kotlinClientReady = true;
    if (gradleSyncDepth > 0) {
      client.sendNotification('kb/syncStatus', { syncing: true });
    }
    for (const workspace of pendingKotlinWorkspaces.values()) {
      if (workspaceHasKotlin(workspace)) {
        client.sendNotification('kb/updateWorkspace', workspace);
      }
    }
    return client;
  })();
  try {
    return await kotlinClientStart;
  } catch (error) {
    output.appendLine(`[KB Gradle] Failed to start kb-kotlin-server: ${String(error)}`);
    kotlinClient = undefined;
    kotlinClientReady = false;
    return undefined;
  } finally {
    kotlinClientStart = undefined;
  }
}

async function maybeStartKotlinForActiveEditor(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel
): Promise<void> {
  const fsPath = vscode.window.activeTextEditor?.document.uri.fsPath ?? '';
  const normalized = fsPath.replace(/\\/g, '/');
  if (normalized.endsWith('.kt') || normalized.endsWith('.kts')) {
    await ensureKotlinClient(context, output);
  }
}

function registerKotlinVirtualDocuments(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel
): void {
  const ensureKotlinSourceLanguage = (document: vscode.TextDocument): void => {
    if (document.uri.scheme === 'kb-kt-jar' && document.languageId !== 'java') {
      void vscode.languages.setTextDocumentLanguage(document, 'java');
    }
  };

  const provider: vscode.TextDocumentContentProvider = {
    async provideTextDocumentContent(uri: vscode.Uri): Promise<string> {
      if (!kotlinClient || !kotlinClientReady) {
        return `// KB Kotlin Language Server is not running.\n// ${uri.toString(true)}`;
      }
      try {
        const result = await kotlinClient.sendRequest<{ content: string }>(
          'kb/resolveJarEntry',
          { uri: uri.toString(true) }
        );
        return result.content;
      } catch (error) {
        output.appendLine(`[KB Kotlin] Failed to resolve ${uri.toString(true)}: ${String(error)}`);
        return `// Failed to resolve ${uri.toString(true)}\n// ${String(error)}`;
      }
    },
  };

  for (const document of vscode.workspace.textDocuments) {
    ensureKotlinSourceLanguage(document);
  }
  context.subscriptions.push(
    vscode.workspace.registerTextDocumentContentProvider('kb-kt-jar', provider),
    vscode.workspace.onDidOpenTextDocument(ensureKotlinSourceLanguage)
  );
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
  output.appendLine(`[KB Gradle] Projects: ${gradleDirs.join(', ')}`);

  workspaceBus ??= await getWorkspaceBus();
  if (!workspaceBus) {
    output.appendLine('kb-lang.kb-workspace extension not found; cannot publish WorkspaceContext.');
    return;
  }
  const conn = await getConnection(context, output);

  const cfg = getGradleConfig();
  const javaHome = cfg.get<string>('javaHome', '').trim();
  const gradleHome = cfg.get<string>('gradleHome', '').trim();
  const gradleUserHome = cfg.get<string>('gradleUserHome', '').trim();
  const vmOptions = cfg.get<string>('vmOptions', '').trim();
  const configuredOffline = cfg.get<boolean>('offline', false);
  const offline = options.syncOnline ? false : configuredOffline;

  treeProvider.setOfflineMode(offline);

  const imported: WorkspaceContext[] = [];
  gradleSyncDepth++;
  if (gradleSyncDepth === 1 && kotlinClient && kotlinClientReady) {
    kotlinClient.sendNotification('kb/syncStatus', { syncing: true });
  }
  try {
    for (const dir of gradleDirs) {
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
        imported.push(wsCtx);
        workspaceBus.publishWorkspace({
          ...wsCtx,
          buildTool: 'gradle',
          modules: wsCtx.modules.map((module) => ({
            ...module,
            languages: moduleLanguages(module),
          })),
        });
        const cacheTag = wsCtx.fromCache ? ' [snapshot cache]' : '';
        const durationTag = wsCtx.importDurationMs !== undefined ? ` in ${wsCtx.importDurationMs}ms` : '';
        output.appendLine(
          `Published Gradle project (${wsCtx.modules.length} module(s))${cacheTag}${durationTag} to the workspace bus.`
        );
      } catch (err) {
        output.appendLine(`Failed to import ${dir}: ${String(err)}`);
      }
    }
    treeProvider.setWorkspaces(imported);
    void vscode.commands.executeCommand('setContext', 'kb.gradle.hasProjects', imported.length > 0);
  } finally {
    gradleSyncDepth = Math.max(0, gradleSyncDepth - 1);
    if (gradleSyncDepth === 0 && kotlinClient && kotlinClientReady) {
      kotlinClient.sendNotification('kb/syncStatus', { syncing: false });
    }
  }
}

export async function activate(context: vscode.ExtensionContext): Promise<KbGradleExtensionApi> {
  const output = vscode.window.createOutputChannel('KB Gradle');
  workspaceBus = await getWorkspaceBus();
  if (!workspaceBus) {
    output.appendLine(
      'kb-lang.kb-workspace extension not found; Gradle workspaces cannot reach language servers.'
    );
  }
  const treeProvider = new GradleTreeProvider();
  registerKotlinVirtualDocuments(context, output);
  const treeView = vscode.window.createTreeView('kbGradleProjects', {
    treeDataProvider: treeProvider,
    showCollapseAll: true,
  });

  registerGradleInlineRunAdapter(context);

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
    vscode.commands.registerCommand('kb.kotlin.runMain', (fileUri: string) => {
      const fsPath = vscode.Uri.parse(fileUri).fsPath;
      output.show(true);
      output.appendLine(`\n[KB Kotlin] Running ${fsPath}...`);
      const child = cp.spawn(
        'bash',
        ['-lc', `kotlinc "${fsPath}" -include-runtime -d /tmp/kb_kt_run.jar && java -jar /tmp/kb_kt_run.jar`],
        { cwd: path.dirname(fsPath), env: buildGradleEnv() }
      );
      child.stdout?.on('data', (c: Buffer) => output.append(c.toString('utf8')));
      child.stderr?.on('data', (c: Buffer) => output.append(c.toString('utf8')));
      child.on('error', (err) => output.appendLine(`\n[KB Kotlin] Failed to start: ${err.message}`));
      child.on('close', (code, signal) => {
        output.appendLine(
          `\n[KB Kotlin] Finished${code !== null ? ` with code ${code}` : ''}${signal ? ` (signal ${signal})` : ''}`
        );
      });
    }),
    vscode.workspace.onDidChangeConfiguration((e) => {
      const changed = logChangedGradleConfiguration(output, e);
      if (changed.length > 0) {
        output.show(true);
        void importAllGradleFolders(context, output, treeProvider);
      }
    })
  );

  const watcher = vscode.workspace.createFileSystemWatcher(
    '**/{build.gradle,build.gradle.kts,settings.gradle,settings.gradle.kts,gradle.properties}'
  );
  watcher.onDidChange((uri) => {
    output.appendLine(`\n[KB Gradle] Build configuration changed: ${uri.fsPath}`);
    void importAllGradleFolders(context, output, treeProvider);
  });
  watcher.onDidCreate((uri) => {
    output.appendLine(`\n[KB Gradle] Build configuration created: ${uri.fsPath}`);
    void importAllGradleFolders(context, output, treeProvider);
  });
  watcher.onDidDelete((uri) => {
    output.appendLine(`\n[KB Gradle] Build configuration deleted: ${uri.fsPath}`);
    void importAllGradleFolders(context, output, treeProvider);
  });
  context.subscriptions.push(watcher);

  if (workspaceBus) {
    context.subscriptions.push(
      workspaceBus.subscribeWorkspace(
        (workspace) => {
          pendingKotlinWorkspaces.set(workspace.workspaceId, workspace);
          if (!workspaceHasKotlin(workspace)) {
            return;
          }
          void (async () => {
            const client = await ensureKotlinClient(context, output);
            if (client && kotlinClientReady) {
              client.sendNotification('kb/updateWorkspace', workspace);
            }
          })();
        },
        { sources: ['gradle'], replay: true }
      )
    );
  }
  await maybeStartKotlinForActiveEditor(context, output);

  await importAllGradleFolders(context, output, treeProvider);
  return {
    apiVersion: 1,
    prepareMainLaunch: (request) => prepareMainLaunch(request, runnerHelpers),
  };
}

export async function deactivate(): Promise<void> {
  killProcessTree(activeBuildProcess);
  activeBuildProcess = undefined;
  kotlinClientReady = false;
  kotlinClientStart = undefined;
  workspaceBus = undefined;
  if (kotlinClient) {
    await kotlinClient.stop();
    kotlinClient = undefined;
  }
  rpcConnection?.dispose();
  rpcConnection = undefined;
  serverProcess?.kill();
  serverProcess = undefined;
}

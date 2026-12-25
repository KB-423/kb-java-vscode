import * as cp from 'child_process';
import * as fs from 'fs';
import * as net from 'net';
import * as os from 'os';
import * as path from 'path';
import * as vscode from 'vscode';
import * as rpc from 'vscode-jsonrpc/node';
import type { KbWorkspaceBusApi } from '@kb-lang/workspace-protocol';
import { MavenNode, MavenTreeProvider, WorkspaceContext } from './mavenTreeProvider';
import { registerPomIntellisense } from './pomIntellisense';
import {
  BackendLaunchSpec,
  formatBackendLaunch,
  resolveBackendLaunch,
} from './backendRuntime';

interface MavenImportParams {
  rootDir: string;
  forceRefresh?: boolean;
  javaHome?: string;
  mavenHome?: string;
  userSettingsFile?: string;
  localRepository?: string;
  profiles?: string[];
  offline?: boolean;
  downloadSources?: boolean;
  mavenWorkerClasspath?: string;
}

let serverProcess: cp.ChildProcess | undefined;
let rpcConnection: rpc.MessageConnection | undefined;
let activeBuildProcess: cp.ChildProcess | undefined;
let mavenDiagnostics: vscode.DiagnosticCollection | undefined;
let lastMavenCommandOutput = '';
const lastGoodWorkspaces = new Map<string, WorkspaceContext>();
let staleToastVisible = false;

const ANSI_ESCAPE_RE = /\x1b\[[0-9;]*m/g;
// Matches maven-compiler-plugin lines such as:
// [ERROR] /path/to/Foo.java:[42,15] cannot find symbol
// [WARNING] C:\path\Foo.java:[10] deprecated API
const MAVEN_DIAG_RE = /^\[(ERROR|WARNING)\]\s+(.+\.java):\[(\d+)(?:,(\d+))?\]\s*(.*)$/;
const MAVEN_CONFIG_KEYS = [
  'kb.maven.projectPaths',
  'kb.maven.ignoredProjects',
  'kb.maven.javaHome',
  'kb.maven.mavenHome',
  'kb.maven.userSettingsFile',
  'kb.maven.localRepository',
  'kb.maven.offline',
  'kb.maven.showBasicPhases',
  'kb.maven.showArtifactId',
  'kb.maven.showVersion',
  'kb.maven.groupModulesByDirectory',
  'kb.maven.beforeBuildGoals',
  'kb.maven.afterBuildGoals',
  'kb.maven.skipTests',
  'kb.maven.activeProfiles',
  'kb.maven.serverPath',
  'kb.maven.socketPort',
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

function describeMavenSetting(key: string): string {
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

function logMavenConfiguration(output: vscode.OutputChannel, title: string): void {
  output.appendLine(`[KB Maven] ${title}`);
  for (const key of MAVEN_CONFIG_KEYS) {
    output.appendLine(`  ${key} = ${describeMavenSetting(key)}`);
  }
}

function logChangedMavenConfiguration(
  output: vscode.OutputChannel,
  event: vscode.ConfigurationChangeEvent
): string[] {
  const changed = MAVEN_CONFIG_KEYS.filter((key) => event.affectsConfiguration(key));
  if (changed.length === 0) {
    return changed;
  }
  output.appendLine('\n[KB Maven] Configuration changed');
  for (const key of changed) {
    output.appendLine(`  ${key} -> ${describeMavenSetting(key)}`);
  }
  return changed;
}

function formatProcessCommand(executable: string, args: string[]): string {
  return [executable, ...args]
    .map((part) => (/[\s"']/.test(part) ? JSON.stringify(part) : part))
    .join(' ');
}

function publishMavenBuildDiagnostics(rawOutput: string): number {
  if (!mavenDiagnostics) {
    mavenDiagnostics = vscode.languages.createDiagnosticCollection('kb-maven');
  }
  mavenDiagnostics.clear();

  const perFile = new Map<string, vscode.Diagnostic[]>();
  const lines = rawOutput.replace(ANSI_ESCAPE_RE, '').split(/\r?\n/);
  let lastDiag: vscode.Diagnostic | undefined;

  for (const rawLine of lines) {
    const match = MAVEN_DIAG_RE.exec(rawLine.trim());
    if (match) {
      const level = match[1];
      const filePath = match[2].trim();
      const lineNum = Math.max(0, parseInt(match[3], 10) - 1);
      const colNum = match[4] ? Math.max(0, parseInt(match[4], 10) - 1) : 0;
      const message = match[5].trim();
      const severity =
        level === 'ERROR' ? vscode.DiagnosticSeverity.Error : vscode.DiagnosticSeverity.Warning;
      const range = new vscode.Range(lineNum, colNum, lineNum, colNum + 1);
      const diag = new vscode.Diagnostic(range, message, severity);
      diag.source = 'mvn';
      const list = perFile.get(filePath) ?? [];
      list.push(diag);
      perFile.set(filePath, list);
      lastDiag = diag;
      continue;
    }

    // Attach indented javac detail lines (`符号:`, `位置:`, `symbol:`, `location:`) to the preceding diagnostic
    if (lastDiag && /^\[(?:ERROR|WARNING)\]\s{2,}\S/.test(rawLine.trim())) {
      const detail = rawLine.trim().replace(/^\[(?:ERROR|WARNING)\]\s+/, '');
      if (detail && !detail.startsWith('COMPILATION ERROR') && !detail.startsWith('---')) {
        lastDiag.message += `\n${detail}`;
        continue;
      }
    }
    if (rawLine.trim().startsWith('[INFO]') || rawLine.trim().startsWith('[ERROR] Failed to execute goal')) {
      lastDiag = undefined;
    }
  }

  let total = 0;
  for (const [filePath, diags] of perFile.entries()) {
    if (fs.existsSync(filePath)) {
      mavenDiagnostics.set(vscode.Uri.file(filePath), diags);
      total += diags.length;
    }
  }
  return total;
}

function isMavenFolder(folderPath: string): boolean {
  return fs.existsSync(path.join(folderPath, 'pom.xml'));
}

function getMavenConfig(scopeUri?: vscode.Uri): vscode.WorkspaceConfiguration {
  return vscode.workspace.getConfiguration('kb.maven', scopeUri);
}

async function getWorkspaceBus(): Promise<KbWorkspaceBusApi | undefined> {
  const extension = vscode.extensions.getExtension<KbWorkspaceBusApi>('kb423.kb-java');
  return extension?.activate();
}

function resolveMavenWorkerClasspath(context: vscode.ExtensionContext): string | undefined {
  const candidates = [
    path.join(context.extensionPath, 'server', 'maven-worker', 'lib'),
    path.resolve(
      context.extensionPath,
      '..',
      '..',
      'server',
      'kb-maven-worker',
      'build',
      'install',
      'maven-worker',
      'lib'
    ),
  ];
  for (const directory of candidates) {
    if (!fs.existsSync(directory)) {
      continue;
    }
    const hasJar = fs.readdirSync(directory, { withFileTypes: true })
      .some((entry) => entry.isFile() && entry.name.endsWith('.jar'));
    if (hasJar) {
      return path.join(directory, '*');
    }
  }
  return undefined;
}

function resolveConfiguredProjectDirs(): string[] {
  const folders = vscode.workspace.workspaceFolders ?? [];
  const cfg = getMavenConfig();
  const configuredPaths = cfg.get<string[]>('projectPaths', []);
  const ignoredPaths = cfg.get<string[]>('ignoredProjects', []);
  const resolved = new Set<string>();
  const isIgnored = (directory: string): boolean => {
    const normalizedDirectory = path.resolve(directory);
    return ignoredPaths.some((raw) => {
      const trimmed = raw.trim();
      if (!trimmed) {
        return false;
      }
      const ignored = path.isAbsolute(trimmed)
        ? path.resolve(trimmed)
        : path.resolve(folders[0]?.uri.fsPath ?? '', trimmed);
      return normalizedDirectory === ignored;
    });
  };

  if (configuredPaths && configuredPaths.length > 0) {
    for (const raw of configuredPaths) {
      const trimmed = raw.trim();
      if (!trimmed) {
        continue;
      }
      if (path.isAbsolute(trimmed)) {
        if (isMavenFolder(trimmed)) {
          resolved.add(path.resolve(trimmed));
        }
      } else {
        for (const folder of folders) {
          const candidate = path.resolve(folder.uri.fsPath, trimmed);
          if (isMavenFolder(candidate)) {
            resolved.add(candidate);
          }
        }
      }
    }
    return Array.from(resolved).filter((directory) => !isIgnored(directory));
  }

  for (const folder of folders) {
    if (isMavenFolder(folder.uri.fsPath)) {
      resolved.add(path.resolve(folder.uri.fsPath));
    }
  }
  return Array.from(resolved).filter((directory) => !isIgnored(directory));
}

function resolveServerPath(context: vscode.ExtensionContext): BackendLaunchSpec {
  const cfg = getMavenConfig();
  const configured = cfg.get<string>('serverPath', 'kb-maven-server');
  return resolveBackendLaunch(
    context,
    'kb-maven-server',
    'kb-plugin-maven',
    'dev.kblang.maven.Main',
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

  const cfg = getMavenConfig();
  const socketPort = cfg.get<number>('socketPort', 0);

  if (socketPort > 0) {
    output.appendLine(`Connecting to existing kb-maven-server at 127.0.0.1:${socketPort}`);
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
    `Starting kb-maven-server (${launch.origin}${launch.javaHome ? `, JDK=${launch.javaHome}` : ''}): ${formatBackendLaunch(launch)}`
  );
  serverProcess = cp.spawn(launch.command, launch.args, {
    stdio: ['pipe', 'pipe', 'pipe'],
  });
  serverProcess.on('error', (err) => {
    output.appendLine(`kb-maven-server failed to start: ${err.message}`);
    rpcConnection = undefined;
    serverProcess = undefined;
  });
  serverProcess.stderr?.on('data', (chunk: Buffer) => {
    output.append(chunk.toString('utf8'));
  });
  serverProcess.on('exit', (code, signal) => {
    output.appendLine(
      `kb-maven-server exited${code !== null ? ` with code ${code}` : ''}${signal ? ` (signal ${signal})` : ''}`
    );
    rpcConnection = undefined;
    serverProcess = undefined;
  });

  if (!serverProcess.stdout || !serverProcess.stdin) {
    throw new Error('Failed to attach stdio to kb-maven-server');
  }

  rpcConnection = rpc.createMessageConnection(
    new rpc.StreamMessageReader(serverProcess.stdout),
    new rpc.StreamMessageWriter(serverProcess.stdin)
  );
  rpcConnection.listen();
  return rpcConnection;
}

function resolveMavenExecutable(projectRoot: string): string {
  const cfg = getMavenConfig();
  const mavenHome = cfg.get<string>('mavenHome', '').trim();
  const binName = process.platform === 'win32' ? 'mvn.cmd' : 'mvn';
  if (mavenHome) {
    const customBin = path.join(mavenHome, 'bin', binName);
    if (fs.existsSync(customBin)) {
      return customBin;
    }
  }
  const wrapperName = process.platform === 'win32' ? 'mvnw.cmd' : 'mvnw';
  const wrapperPath = path.join(projectRoot, wrapperName);
  if (fs.existsSync(wrapperPath)) {
    return wrapperPath;
  }
  return binName;
}

function buildMavenEnv(projectRoot?: string): NodeJS.ProcessEnv {
  const cfg = getMavenConfig(projectRoot ? vscode.Uri.file(projectRoot) : undefined);
  const env: NodeJS.ProcessEnv = { ...process.env };
  const rawJavaHome = cfg.get<string>('javaHome', '').trim();
  const rawMavenHome = cfg.get<string>('mavenHome', '').trim();

  if (rawJavaHome) {
    const javaHome = path.resolve(rawJavaHome);
    const javaBin = path.join(javaHome, 'bin');
    const javaExe = path.join(javaBin, process.platform === 'win32' ? 'java.exe' : 'java');
    env.JAVA_HOME = javaHome;
    env.JRE_HOME = javaHome;
    if (fs.existsSync(javaExe)) {
      env.JAVACMD = javaExe;
    }
    env.PATH = `${javaBin}${path.delimiter}${env.PATH ?? ''}`;
  }
  if (rawMavenHome) {
    const mavenHome = path.resolve(rawMavenHome);
    env.MAVEN_HOME = mavenHome;
    env.M2_HOME = mavenHome;
    env.PATH = `${path.join(mavenHome, 'bin')}${path.delimiter}${env.PATH ?? ''}`;
  }
  return env;
}

function runMavenCommand(
  projectRoot: string,
  cwd: string,
  goalArgs: string[],
  output: vscode.OutputChannel,
  treeProvider: MavenTreeProvider
): Promise<number | null> {
  if (activeBuildProcess) {
    void vscode.window.showWarningMessage(
      'KB Maven: A build is already running. Stop it first before starting another.'
    );
    output.show(true);
    return Promise.resolve(null);
  }

  logMavenConfiguration(output, 'Effective configuration for command');
  const cfg = getMavenConfig();
  const exe = resolveMavenExecutable(projectRoot);
  const args = [...goalArgs];

  const settingsFile = cfg.get<string>('userSettingsFile', '').trim();
  if (settingsFile) {
    args.push('-s', settingsFile);
  }
  const localRepo = cfg.get<string>('localRepository', '').trim();
  if (localRepo) {
    args.push(`-Dmaven.repo.local=${localRepo}`);
  }
  if (treeProvider.isOfflineMode() || cfg.get<boolean>('offline', false)) {
    args.push('-o');
  }
  if (treeProvider.isSkipTests() || cfg.get<boolean>('skipTests', false)) {
    args.push('-DskipTests');
  }
  const activeProfiles = cfg.get<string[]>('activeProfiles', []);
  if (activeProfiles.length > 0) {
    args.push('-P', activeProfiles.join(','));
  }

  output.show(true);
  output.appendLine(`\n[KB Maven] > ${formatProcessCommand(exe, args)} (cwd: ${cwd})`);
  mavenDiagnostics?.clear();
  const startedAt = Date.now();
  let buildOutput = '';

  const mavenEnv = buildMavenEnv(projectRoot);
  output.appendLine('[KB Maven] Process environment');
  output.appendLine(`  JAVA_HOME=${formatConfigValue(mavenEnv.JAVA_HOME)}`);
  output.appendLine(`  MAVEN_HOME=${formatConfigValue(mavenEnv.MAVEN_HOME)}`);
  output.appendLine(`  M2_HOME=${formatConfigValue(mavenEnv.M2_HOME)}`);
  output.appendLine(`  JAVACMD=${formatConfigValue(mavenEnv.JAVACMD)}`);
  output.appendLine(`  userSettingsFile=${formatConfigValue(settingsFile)}`);
  output.appendLine(`  localRepository=${formatConfigValue(localRepo)}`);
  output.appendLine(`  activeProfiles=${formatConfigValue(activeProfiles)}`);
  output.appendLine(`  offline=${treeProvider.isOfflineMode() || cfg.get<boolean>('offline', false)}`);
  output.appendLine(`  skipTests=${treeProvider.isSkipTests() || cfg.get<boolean>('skipTests', false)}`);
  lastMavenCommandOutput = '';
  return new Promise<number | null>((resolve) => {
    const child = cp.spawn(exe, args, {
      cwd,
      env: mavenEnv,
      shell: process.platform === 'win32',
    });
    activeBuildProcess = child;
    void vscode.commands.executeCommand('setContext', 'kb.maven.buildRunning', true);

    child.stdout?.on('data', (chunk: Buffer) => {
      const text = chunk.toString('utf8');
      buildOutput += text;
      lastMavenCommandOutput += text;
      output.append(text);
    });
    child.stderr?.on('data', (chunk: Buffer) => {
      const text = chunk.toString('utf8');
      buildOutput += text;
      lastMavenCommandOutput += text;
      output.append(text);
    });
    child.on('error', (err) => {
      output.appendLine(`\n[KB Maven] Failed to start process: ${err.message}`);
      activeBuildProcess = undefined;
      void vscode.commands.executeCommand('setContext', 'kb.maven.buildRunning', false);
      resolve(null);
    });
    child.on('close', (code, signal) => {
      const elapsedMs = Date.now() - startedAt;
      if (signal) {
        output.appendLine(`\n[KB Maven] Build cancelled (signal ${signal}) after ${elapsedMs}ms.`);
      } else if (code === 0) {
        output.appendLine(`\n[KB Maven] Build succeeded (${elapsedMs}ms).`);
        mavenDiagnostics?.clear();
        // Refresh kb-java diagnostics & generated sources (e.g. target/generated-sources/annotations)
        void vscode.commands.executeCommand('kb.java.recheckWorkspace');
      } else {
        const diagCount = publishMavenBuildDiagnostics(buildOutput);
        output.appendLine(
          `\n[KB Maven] Build finished with exit code ${code} (${elapsedMs}ms, ${diagCount} diagnostic(s) published).`
        );
      }
      activeBuildProcess = undefined;
      void vscode.commands.executeCommand('setContext', 'kb.maven.buildRunning', false);
      resolve(code);
    });
  });
}

function runMavenGoal(
  node: MavenNode | undefined,
  output: vscode.OutputChannel,
  treeProvider: MavenTreeProvider
): void {
  if (!node || node.kind !== 'goal') {
    return;
  }
  const root = node.context.projectRoot;
  const cwd = node.isRoot ? root : (node.module.rootDir || root);
  const cfg = getMavenConfig(vscode.Uri.file(root));
  const before = cfg.get<string[]>('beforeBuildGoals', []);
  const after = cfg.get<string[]>('afterBuildGoals', []);
  const selected = node.task.path.split(/\s+/).filter(Boolean);
  runMavenCommand(
    root,
    cwd,
    [...before, ...selected, ...after],
    output,
    treeProvider
  );
}

async function executeCustomGoal(
  output: vscode.OutputChannel,
  treeProvider: MavenTreeProvider
): Promise<void> {
  const workspaces = treeProvider.getWorkspaces();
  if (workspaces.length === 0) {
    void vscode.window.showWarningMessage('No Maven project loaded.');
    return;
  }

  let targetRoot = workspaces[0].projectRoot;
  if (workspaces.length > 1) {
    const picked = await vscode.window.showQuickPick(
      workspaces.map((w) => ({ label: path.basename(w.projectRoot), description: w.projectRoot, root: w.projectRoot })),
      { placeHolder: 'Select Maven project' }
    );
    if (!picked) {
      return;
    }
    targetRoot = picked.root;
  }

  const input = await vscode.window.showInputBox({
    prompt: 'Enter Maven goals / arguments (e.g. clean package -DskipTests)',
    placeHolder: 'clean package',
  });
  if (!input || !input.trim()) {
    return;
  }
  const tokens = input.trim().split(/\s+/);
  runMavenCommand(targetRoot, targetRoot, tokens, output, treeProvider);
}

async function setBuildHook(
  node: MavenNode | undefined,
  hook: 'beforeBuildGoals' | 'afterBuildGoals'
): Promise<void> {
  if (!node || node.kind !== 'goal') {
    return;
  }
  const cfg = getMavenConfig(vscode.Uri.file(node.context.projectRoot));
  const values = new Set(cfg.get<string[]>(hook, []));
  values.add(node.task.path);
  await cfg.update(
    hook,
    Array.from(values).sort(),
    vscode.ConfigurationTarget.Workspace
  );
}

async function clearBuildHooks(): Promise<void> {
  const cfg = getMavenConfig();
  await cfg.update('beforeBuildGoals', [], vscode.ConfigurationTarget.Workspace);
  await cfg.update('afterBuildGoals', [], vscode.ConfigurationTarget.Workspace);
}

function parseJsonc(text: string): Record<string, unknown> {
  let result = '';
  let inString = false;
  let escaped = false;
  let lineComment = false;
  let blockComment = false;
  for (let index = 0; index < text.length; index++) {
    const current = text[index];
    const next = text[index + 1];
    if (lineComment) {
      if (current === '\n') {
        lineComment = false;
        result += current;
      }
      continue;
    }
    if (blockComment) {
      if (current === '*' && next === '/') {
        blockComment = false;
        index++;
      }
      continue;
    }
    if (!inString && current === '/' && next === '/') {
      lineComment = true;
      index++;
      continue;
    }
    if (!inString && current === '/' && next === '*') {
      blockComment = true;
      index++;
      continue;
    }
    result += current;
    if (escaped) {
      escaped = false;
    } else if (current === '\\' && inString) {
      escaped = true;
    } else if (current === '"') {
      inString = !inString;
    }
  }
  return JSON.parse(result.replace(/,\s*([}\]])/g, '$1'));
}

async function createMavenGoalTask(node: MavenNode | undefined): Promise<void> {
  if (!node || node.kind !== 'goal') {
    return;
  }
  const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.file(node.context.projectRoot));
  if (!folder) {
    return;
  }
  const cfg = getMavenConfig(vscode.Uri.file(node.context.projectRoot));
  const args = node.task.path.split(/\s+/).filter(Boolean);
  const settingsFile = cfg.get<string>('userSettingsFile', '').trim();
  if (settingsFile) {
    args.push('-s', settingsFile);
  }
  const localRepository = cfg.get<string>('localRepository', '').trim();
  if (localRepository) {
    args.push(`-Dmaven.repo.local=${localRepository}`);
  }
  if (cfg.get<boolean>('offline', false)) {
    args.push('-o');
  }
  if (cfg.get<boolean>('skipTests', false)) {
    args.push('-DskipTests');
  }
  const profiles = cfg.get<string[]>('activeProfiles', []);
  if (profiles.length > 0) {
    args.push('-P', profiles.join(','));
  }
  const env: Record<string, string> = {};
  const mavenEnv = buildMavenEnv(node.context.projectRoot);
  for (const key of ['JAVA_HOME', 'JRE_HOME', 'JAVACMD', 'MAVEN_HOME', 'M2_HOME'] as const) {
    const value = mavenEnv[key];
    if (value) {
      env[key] = value;
    }
  }
  const label = `Maven: ${node.task.path}`;
  const task = {
    label,
    type: 'process',
    command: resolveMavenExecutable(node.context.projectRoot),
    args,
    options: {
      cwd: node.module.rootDir || node.context.projectRoot,
      env,
    },
    problemMatcher: [],
  };
  const vsCodeDir = path.join(folder.uri.fsPath, '.vscode');
  const tasksFile = path.join(vsCodeDir, 'tasks.json');
  fs.mkdirSync(vsCodeDir, { recursive: true });
  let document: Record<string, unknown> = { version: '2.0.0', tasks: [] };
  if (fs.existsSync(tasksFile)) {
    try {
      document = parseJsonc(fs.readFileSync(tasksFile, 'utf8'));
    } catch {
      void vscode.window.showErrorMessage(
        `KB Maven: cannot update ${tasksFile}; the file does not contain valid JSONC.`
      );
      return;
    }
  }
  const tasks = Array.isArray(document.tasks) ? document.tasks as Array<Record<string, unknown>> : [];
  const index = tasks.findIndex((entry) => entry.label === label);
  if (index >= 0) {
    tasks[index] = task;
  } else {
    tasks.push(task);
  }
  document.version = document.version ?? '2.0.0';
  document.tasks = tasks;
  fs.writeFileSync(tasksFile, `${JSON.stringify(document, null, 2)}\n`, 'utf8');
  const open = await vscode.window.showInformationMessage(
    `Maven task "${label}" created in .vscode/tasks.json.`,
    'Open tasks.json'
  );
  if (open === 'Open tasks.json') {
    const textDocument = await vscode.workspace.openTextDocument(tasksFile);
    await vscode.window.showTextDocument(textDocument);
  }
}

async function pickMavenWorkspace(
  treeProvider: MavenTreeProvider
): Promise<WorkspaceContext | undefined> {
  const workspaces = treeProvider.getWorkspaces();
  if (workspaces.length === 0) {
    void vscode.window.showWarningMessage('No Maven project loaded.');
    return undefined;
  }
  if (workspaces.length === 1) {
    return workspaces[0];
  }
  const picked = await vscode.window.showQuickPick(
    workspaces.map((workspace) => ({
      label: path.basename(workspace.projectRoot),
      description: workspace.projectRoot,
      workspace,
    })),
    { placeHolder: 'Select Maven project' }
  );
  return picked?.workspace;
}

async function generateSourcesAndRefresh(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: MavenTreeProvider
): Promise<void> {
  const workspace = await pickMavenWorkspace(treeProvider);
  if (!workspace) {
    return;
  }
  const code = await runMavenCommand(
    workspace.projectRoot,
    workspace.projectRoot,
    ['generate-sources'],
    output,
    treeProvider
  );
  if (code === 0) {
    await importAllMavenFolders(context, output, treeProvider, { forceRefresh: true });
  }
}

async function showEffectivePom(
  output: vscode.OutputChannel,
  treeProvider: MavenTreeProvider
): Promise<void> {
  const workspace = await pickMavenWorkspace(treeProvider);
  if (!workspace) {
    return;
  }
  const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'kb-maven-effective-pom-'));
  const effectivePom = path.join(tempDir, 'effective-pom.xml');
  const code = await runMavenCommand(
    workspace.projectRoot,
    workspace.projectRoot,
    ['help:effective-pom', `-Doutput=${effectivePom}`],
    output,
    treeProvider
  );
  if (code === 0 && fs.existsSync(effectivePom)) {
    const document = await vscode.workspace.openTextDocument(effectivePom);
    await vscode.window.showTextDocument(document, { preview: false });
  } else {
    void vscode.window.showWarningMessage(
      'KB Maven: effective POM was not generated. See the KB Maven output for details.'
    );
  }
}

async function openMavenSettings(): Promise<void> {
  const configured = getMavenConfig().get<string>('userSettingsFile', '').trim();
  const settingsFile = configured
    ? path.resolve(configured)
    : path.join(os.homedir(), '.m2', 'settings.xml');
  if (!fs.existsSync(settingsFile)) {
    const choice = await vscode.window.showInformationMessage(
      `Maven settings.xml not found at ${settingsFile}. Create it?`,
      'Create'
    );
    if (choice !== 'Create') {
      return;
    }
    fs.mkdirSync(path.dirname(settingsFile), { recursive: true });
    fs.writeFileSync(
      settingsFile,
      [
        '<?xml version="1.0" encoding="UTF-8"?>',
        '<settings xmlns="http://maven.apache.org/SETTINGS/1.2.0"',
        '          xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"',
        '          xsi:schemaLocation="http://maven.apache.org/SETTINGS/1.2.0 https://maven.apache.org/xsd/settings-1.2.0.xsd">',
        '</settings>',
        '',
      ].join('\n'),
      'utf8'
    );
  }
  const document = await vscode.workspace.openTextDocument(settingsFile);
  await vscode.window.showTextDocument(document);
}

async function openRepository(node: MavenNode | undefined): Promise<void> {
  if (!node || node.kind !== 'repository') {
    return;
  }
  if (node.repository.type === 'local') {
    await vscode.commands.executeCommand(
      'revealFileInOS',
      vscode.Uri.file(node.repository.url)
    );
    return;
  }
  try {
    await vscode.env.openExternal(vscode.Uri.parse(node.repository.url));
  } catch {
    void vscode.window.showWarningMessage(
      `KB Maven: cannot open repository URL ${node.repository.url}`
    );
  }
}

async function copyRepositoryUrl(node: MavenNode | undefined): Promise<void> {
  if (!node || node.kind !== 'repository') {
    return;
  }
  await vscode.env.clipboard.writeText(node.repository.url);
  void vscode.window.setStatusBarMessage('Maven repository URL copied', 2000);
}

async function runPluginGoal(
  node: MavenNode | undefined,
  output: vscode.OutputChannel,
  treeProvider: MavenTreeProvider
): Promise<void> {
  if (!node || node.kind !== 'pluginGoal') {
    return;
  }
  const groupId = node.plugin.groupId || 'org.apache.maven.plugins';
  const version = node.plugin.version ? `:${node.plugin.version}` : '';
  await runMavenCommand(
    node.context.projectRoot,
    node.module.rootDir || node.context.projectRoot,
    [`${groupId}:${node.plugin.artifactId}${version}:${node.goal.goal}`],
    output,
    treeProvider
  );
}

async function analyzeDependencies(
  output: vscode.OutputChannel,
  treeProvider: MavenTreeProvider
): Promise<void> {
  const workspace = await pickMavenWorkspace(treeProvider);
  if (!workspace) {
    return;
  }
  const versionsByArtifact = new Map<string, Set<string>>();
  const directModulesByArtifact = new Map<string, Set<string>>();
  const optionalArtifacts = new Set<string>();
  const artifactsWithoutSources = new Set<string>();
  let dependencyCount = 0;
  const visit = (
    moduleName: string,
    dependencies: WorkspaceContext['modules'][number]['dependencies']
  ): void => {
    for (const dependency of dependencies ?? []) {
      dependencyCount++;
      const key = `${dependency.groupId}:${dependency.artifactId}`;
      const versions = versionsByArtifact.get(key) ?? new Set<string>();
      if (dependency.version) {
        versions.add(dependency.version);
      }
      versionsByArtifact.set(key, versions);
      if (dependency.direct) {
        const modules = directModulesByArtifact.get(key) ?? new Set<string>();
        modules.add(moduleName);
        directModulesByArtifact.set(key, modules);
      }
      if (dependency.optional) {
        optionalArtifacts.add(key);
      }
      if (!dependency.sourceJarPath) {
        artifactsWithoutSources.add(key);
      }
      visit(moduleName, dependency.children);
    }
  };
  for (const module of workspace.modules) {
    visit(module.name, module.dependencies);
  }

  const issues: Array<{ label: string; description?: string; detail: string }> = [];
  const conflicts = Array.from(versionsByArtifact.entries())
    .filter(([, versions]) => versions.size > 1)
    .map(([artifact, versions]) => ({
      label: `Conflict: ${artifact}`,
      description: Array.from(versions).join(', '),
      detail: 'Multiple resolved versions were found in the dependency trees.',
    }));
  issues.push(...conflicts);
  for (const [artifact, modules] of directModulesByArtifact) {
    if (modules.size > 1) {
      issues.push({
        label: `Duplicate: ${artifact}`,
        description: Array.from(modules).join(', '),
        detail: 'The dependency is declared directly by multiple modules.',
      });
    }
  }
  for (const artifact of optionalArtifacts) {
    issues.push({
      label: `Optional: ${artifact}`,
      description: 'optional=true',
      detail: 'Optional dependencies are not propagated to consumers.',
    });
  }
  for (const artifact of artifactsWithoutSources) {
    issues.push({
      label: `No sources: ${artifact}`,
      description: 'sources.jar unavailable',
      detail: 'Open the dependency will use Vineflower decompilation.',
    });
  }

  const analyzeCode = await runMavenCommand(
    workspace.projectRoot,
    workspace.projectRoot,
    ['dependency:analyze'],
    output,
    treeProvider
  );
  if (analyzeCode === 0) {
    const lines = lastMavenCommandOutput.replace(ANSI_ESCAPE_RE, '').split(/\r?\n/);
    let section: 'undeclared' | 'unused' | undefined;
    for (const rawLine of lines) {
      const line = rawLine.trim();
      if (line.includes('Used undeclared dependencies found')) {
        section = 'undeclared';
        continue;
      }
      if (line.includes('Unused declared dependencies found')) {
        section = 'unused';
        continue;
      }
      if (!section || !line.startsWith('[WARNING]')) {
        continue;
      }
      const coordinate = line.replace(/^\[WARNING\]\s+/, '').trim();
      if (!coordinate || /^---+$/.test(coordinate) || coordinate.includes('For more information')) {
        section = undefined;
        continue;
      }
      if (/^[A-Za-z0-9_.-]+:[A-Za-z0-9_.-]+:/.test(coordinate)) {
        issues.push({
          label: `${section === 'unused' ? 'Unused' : 'Undeclared'}: ${coordinate}`,
          description: 'dependency:analyze',
          detail: section === 'unused'
            ? 'The dependency is declared but was not detected in compiled code references.'
            : 'Project bytecode references this dependency, but it is not declared directly.',
        });
      }
    }
  } else {
    issues.push({
      label: 'Source usage analysis unavailable',
      description: 'dependency:analyze did not complete',
      detail: 'Tree-level conflict, optional and source checks are still available. See the KB Maven output.',
    });
  }

  output.appendLine(
    `\n[KB Maven] Dependency analysis: entries=${dependencyCount}, artifacts=${versionsByArtifact.size}, conflicts=${conflicts.length}, optional=${optionalArtifacts.size}, noSources=${artifactsWithoutSources.size}`
  );
  if (issues.length === 0) {
    void vscode.window.showInformationMessage(
      `KB Maven: ${versionsByArtifact.size} dependencies analyzed; no issues found.`
    );
    return;
  }
  await vscode.window.showQuickPick(issues, {
    title: `Maven Dependency Analysis (${issues.length} issues)`,
    placeHolder: 'Conflicts, duplicate declarations, optional dependencies, and missing sources',
    matchOnDescription: true,
    matchOnDetail: true,
  });
}

async function showDependencyGraph(treeProvider: MavenTreeProvider): Promise<void> {
  const workspace = await pickMavenWorkspace(treeProvider);
  if (!workspace) {
    return;
  }
  type GraphNode = {
    id: number;
    label: string;
    scope: string;
    depth: number;
    optional: boolean;
    direct: boolean;
  };
  type GraphEdge = { from: number; to: number };
  const nodes: GraphNode[] = [];
  const edges: GraphEdge[] = [];
  let nextId = 1;
  const addDependency = (
    parentId: number,
    dependency: NonNullable<WorkspaceContext['modules'][number]['dependencies']>[number],
    depth: number
  ): void => {
    if (nodes.length >= 250 || depth > 4) {
      return;
    }
    const id = nextId++;
    nodes.push({
      id,
      label: `${dependency.artifactId}${dependency.version ? `:${dependency.version}` : ''}`,
      scope: dependency.scope || 'compile',
      depth,
      optional: Boolean(dependency.optional),
      direct: Boolean(dependency.direct),
    });
    edges.push({ from: parentId, to: id });
    for (const child of dependency.children ?? []) {
      addDependency(id, child, depth + 1);
    }
  };
  for (const module of workspace.modules) {
    const moduleId = nextId++;
    nodes.push({
      id: moduleId,
      label: module.name,
      scope: 'module',
      depth: 0,
      optional: false,
      direct: true,
    });
    for (const dependency of module.dependencies ?? []) {
      addDependency(moduleId, dependency, 1);
    }
  }

  const panel = vscode.window.createWebviewPanel(
    'kbMavenDependencyGraph',
    `Maven Dependencies: ${path.basename(workspace.projectRoot)}`,
    vscode.ViewColumn.Active,
    { enableScripts: true }
  );
  const nonce = Math.random().toString(36).slice(2) + Date.now().toString(36);
  const payload = JSON.stringify({ nodes, edges }).replace(/</g, '\\u003c');
  panel.webview.html = `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; script-src 'nonce-${nonce}';">
<style>
html,body{height:100%;margin:0;background:var(--vscode-editor-background);color:var(--vscode-editor-foreground);font-family:var(--vscode-font-family)}
#toolbar{padding:8px 12px;border-bottom:1px solid var(--vscode-panel-border);font-size:12px}
#graph{width:100%;height:calc(100% - 36px);overflow:auto}
svg{min-width:100%;min-height:100%}
.edge{stroke:var(--vscode-editorWidget-border,#666);stroke-width:1;fill:none;opacity:.55}
.node{stroke:var(--vscode-editor-background);stroke-width:2}
.label{fill:var(--vscode-editor-foreground);font-size:11px}
.hint{opacity:.7;margin-left:12px}
</style>
</head>
<body>
<div id="toolbar"><strong>Dependency graph</strong><span class="hint">${nodes.length} nodes, ${edges.length} edges. Hover a node for its scope.</span></div>
<div id="graph"></div>
<script nonce="${nonce}">
const graph=${payload};
const svg=document.createElementNS('http://www.w3.org/2000/svg','svg');
const levels=new Map();
for(const node of graph.nodes){const list=levels.get(node.depth)||[];list.push(node);levels.set(node.depth,list);}
const levelKeys=[...levels.keys()].sort((a,b)=>a-b);
const xGap=260,yGap=56;
const positions=new Map();
let maxRows=1;
for(const depth of levelKeys){const list=levels.get(depth);maxRows=Math.max(maxRows,list.length);list.forEach((node,index)=>positions.set(node.id,{x:80+depth*xGap,y:50+index*yGap}));}
const width=Math.max(900,80+(Math.max(...levelKeys)+1)*xGap);
const height=Math.max(400,50+maxRows*yGap);
svg.setAttribute('viewBox','0 0 '+width+' '+height);
svg.setAttribute('width',String(width));
svg.setAttribute('height',String(height));
for(const edge of graph.edges){const a=positions.get(edge.from),b=positions.get(edge.to);if(!a||!b)continue;const path=document.createElementNS(svg.namespaceURI,'path');path.setAttribute('class','edge');path.setAttribute('d','M'+(a.x+8)+' '+a.y+' C'+(a.x+80)+' '+a.y+','+(b.x-80)+' '+b.y+','+(b.x-8)+' '+b.y);svg.appendChild(path);}
const colors={module:'#4f8cc9',compile:'#65a86f',runtime:'#c58a3a',provided:'#9b6ac7',test:'#d26464'};
for(const node of graph.nodes){const pos=positions.get(node.id);if(!pos)continue;const group=document.createElementNS(svg.namespaceURI,'g');
const circle=document.createElementNS(svg.namespaceURI,'circle');circle.setAttribute('class','node');circle.setAttribute('cx',String(pos.x));circle.setAttribute('cy',String(pos.y));circle.setAttribute('r',node.optional?'8':'7');circle.setAttribute('fill',colors[node.scope]||'#888');if(node.optional)circle.setAttribute('stroke-dasharray','2 2');group.appendChild(circle);
const text=document.createElementNS(svg.namespaceURI,'text');text.setAttribute('class','label');text.setAttribute('x',String(pos.x+13));text.setAttribute('y',String(pos.y+4));text.textContent=node.label.length>32?node.label.slice(0,29)+'...':node.label;group.appendChild(text);
const title=document.createElementNS(svg.namespaceURI,'title');title.textContent=node.label+'\\nscope: '+node.scope+(node.direct?'\\ndirect':'')+(node.optional?'\\noptional':'');group.appendChild(title);svg.appendChild(group);}
document.getElementById('graph').appendChild(svg);
</script>
</body>
</html>`;
}

function stopRunningBuild(output: vscode.OutputChannel): void {
  if (!activeBuildProcess) {
    return;
  }
  const proc = activeBuildProcess;
  output.appendLine('\n[KB Maven] Stopping running build...');
  proc.kill('SIGTERM');
  setTimeout(() => {
    if (activeBuildProcess === proc && proc.exitCode === null && proc.signalCode === null) {
      output.appendLine('[KB Maven] Process did not exit after SIGTERM; sending SIGKILL.');
      proc.kill('SIGKILL');
    }
  }, 2000);
}

async function openPomFile(node: MavenNode | undefined): Promise<void> {
  if (!node || (node.kind !== 'module' && node.kind !== 'workspace')) {
    return;
  }
  const dir = node.kind === 'module' ? node.module.rootDir : node.context.projectRoot;
  const pom = path.join(dir, 'pom.xml');
  if (fs.existsSync(pom)) {
    const doc = await vscode.workspace.openTextDocument(pom);
    await vscode.window.showTextDocument(doc);
  }
}

async function linkMavenProject(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: MavenTreeProvider
): Promise<void> {
  const picked = await vscode.window.showOpenDialog({
    canSelectFiles: false,
    canSelectFolders: true,
    canSelectMany: false,
    openLabel: 'Link Maven Project',
  });
  if (!picked || picked.length === 0) {
    return;
  }
  const selectedDir = path.resolve(picked[0].fsPath);
  if (!isMavenFolder(selectedDir)) {
    void vscode.window.showWarningMessage(`No pom.xml found in ${selectedDir}`);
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

  const cfg = getMavenConfig();
  const current = cfg.get<string[]>('projectPaths', []);
  if (!current.includes(storedPath)) {
    const updated = [...current, storedPath];
    await cfg.update('projectPaths', updated, vscode.ConfigurationTarget.Workspace);
  }
  await importAllMavenFolders(context, output, treeProvider, { forceRefresh: true });
}

async function ignoreMavenProject(
  node: MavenNode | undefined,
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: MavenTreeProvider
): Promise<void> {
  const directory =
    node && (node.kind === 'workspace' || node.kind === 'module')
      ? node.kind === 'workspace'
        ? node.context.projectRoot
        : node.module.rootDir
      : (await pickMavenWorkspace(treeProvider))?.projectRoot;
  if (!directory) {
    return;
  }
  const folders = vscode.workspace.workspaceFolders ?? [];
  let stored = directory;
  if (folders.length > 0) {
    const relative = path.relative(folders[0].uri.fsPath, directory);
    if (relative && !relative.startsWith('..') && !path.isAbsolute(relative)) {
      stored = relative;
    }
  }
  const cfg = getMavenConfig();
  const ignored = new Set(cfg.get<string[]>('ignoredProjects', []));
  ignored.add(stored);
  await cfg.update(
    'ignoredProjects',
    Array.from(ignored).sort(),
    vscode.ConfigurationTarget.Workspace
  );
  await importAllMavenFolders(context, output, treeProvider, { forceRefresh: true });
}

async function unignoreMavenProject(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: MavenTreeProvider
): Promise<void> {
  const cfg = getMavenConfig();
  const ignored = cfg.get<string[]>('ignoredProjects', []);
  if (ignored.length === 0) {
    void vscode.window.showInformationMessage('KB Maven: no ignored projects.');
    return;
  }
  const picked = await vscode.window.showQuickPick(
    ignored.map((value) => ({ label: value })),
    { placeHolder: 'Select a Maven project to unignore' }
  );
  if (!picked) {
    return;
  }
  await cfg.update(
    'ignoredProjects',
    ignored.filter((value) => value !== picked.label),
    vscode.ConfigurationTarget.Workspace
  );
  await importAllMavenFolders(context, output, treeProvider, { forceRefresh: true });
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
    buildTool: 'maven',
    modules: [],
    fromCache: false,
    stale: true,
    syncError: errMsg,
  };
}

function notifyImportFailure(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: MavenTreeProvider,
  dir: string,
  hasLastGood: boolean,
  errorSummary?: string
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
      `KB Maven import failed for ${projectName}${suffix}${shortErr}`,
      'Reload',
      'Show Output'
    )
    .then((choice) => {
      staleToastVisible = false;
      if (choice === 'Reload') {
        void importAllMavenFolders(context, output, treeProvider, { forceRefresh: true });
      } else if (choice === 'Show Output') {
        output.show(true);
      }
    });
}

let suppressNextActiveProfilesSync = false;

async function pruneStaleActiveProfiles(
  imported: WorkspaceContext[],
  output: vscode.OutputChannel
): Promise<void> {
  const healthy = imported.filter((ws) => !ws.stale && ws.modules.length > 0);
  if (healthy.length === 0) {
    return;
  }
  const allAvailable = new Set<string>();
  for (const ws of healthy) {
    for (const id of ws.availableProfiles ?? []) {
      allAvailable.add(id);
    }
  }
  const cfg = getMavenConfig();
  const configured = cfg.get<string[]>('activeProfiles', []);
  if (configured.length === 0) {
    return;
  }
  const valid = configured.filter((id) => allAvailable.has(id));
  if (valid.length === configured.length) {
    return;
  }
  const removed = configured.filter((id) => !allAvailable.has(id));
  output.appendLine(
    `[KB Maven] Pruned removed profile(s) from kb.maven.activeProfiles: ${removed.join(', ')}`
  );
  suppressNextActiveProfilesSync = true;
  try {
    await cfg.update('activeProfiles', valid, vscode.ConfigurationTarget.Workspace);
  } catch (err) {
    suppressNextActiveProfilesSync = false;
    output.appendLine(`[KB Maven] Failed to prune stale activeProfiles: ${String(err)}`);
  }
}

async function importAllMavenFolders(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: MavenTreeProvider,
  options: { forceRefresh?: boolean; downloadSources?: boolean } = {}
): Promise<void> {
  if (options.forceRefresh === true || options.downloadSources === true) {
    output.show(true);
  }
  output.appendLine('\n[KB Maven] Starting project import');
  output.appendLine(
    `  forceRefresh=${options.forceRefresh === true}, downloadSources=${options.downloadSources === true}`
  );
  logMavenConfiguration(output, 'Effective import configuration');
  const mavenDirs = resolveConfiguredProjectDirs();
  if (mavenDirs.length === 0) {
    output.appendLine('[KB Maven] No Maven projects discovered; clear the Maven tree.');
    treeProvider.setWorkspaces([]);
    void vscode.commands.executeCommand('setContext', 'kb.maven.hasProjects', false);
    return;
  }
  // Sidebar visibility is governed strictly by Maven project detection, never by import success.
  void vscode.commands.executeCommand('setContext', 'kb.maven.hasProjects', true);
  output.appendLine(`[KB Maven] Projects: ${mavenDirs.join(', ')}`);

  const cfg = getMavenConfig();
  const offline = cfg.get<boolean>('offline', false);
  treeProvider.setOfflineMode(offline);
  treeProvider.setSkipTests(cfg.get<boolean>('skipTests', false));

  const workspaceBus = await getWorkspaceBus();
  if (!workspaceBus) {
    const errMsg = 'kb423.kb-java extension not found; cannot publish WorkspaceContext.';
    output.appendLine(errMsg);
    treeProvider.setWorkspaces(mavenDirs.map((dir) => createFailedWorkspaceFallback(dir, errMsg)));
    return;
  }

  let conn: rpc.MessageConnection;
  try {
    conn = await getConnection(context, output);
  } catch (err) {
    const errMsg = String(err);
    output.appendLine(`[KB Maven] Failed to connect to kb-maven-server: ${errMsg}`);
    treeProvider.setWorkspaces(mavenDirs.map((dir) => createFailedWorkspaceFallback(dir, errMsg)));
    notifyImportFailure(
      context,
      output,
      treeProvider,
      mavenDirs[0],
      lastGoodWorkspaces.has(path.resolve(mavenDirs[0])),
      errMsg
    );
    return;
  }

  const javaHome = cfg.get<string>('javaHome', '').trim();
  const mavenHome = cfg.get<string>('mavenHome', '').trim();
  const userSettingsFile = cfg.get<string>('userSettingsFile', '').trim();
  const localRepository = cfg.get<string>('localRepository', '').trim();
  const profiles = cfg.get<string[]>('activeProfiles', []);
  const mavenWorkerClasspath = resolveMavenWorkerClasspath(context);
  if (!mavenWorkerClasspath) {
    output.appendLine(
      '[KB Maven] maven-worker runtime not found; lifecycle and default plugin bindings will be unavailable.'
    );
  }

  const imported: WorkspaceContext[] = [];
  const runImportLoop = async (): Promise<void> => {
      for (const dir of mavenDirs) {
        const normalizedDir = path.resolve(dir);
        try {
          const params: MavenImportParams = {
            rootDir: dir,
            forceRefresh: options.forceRefresh ?? false,
            downloadSources: options.downloadSources ?? false,
            javaHome: javaHome || undefined,
            mavenHome: mavenHome ? path.resolve(mavenHome) : undefined,
            userSettingsFile: userSettingsFile || undefined,
            localRepository: localRepository || undefined,
            profiles,
            offline,
            mavenWorkerClasspath,
          };
          output.appendLine(`Importing Maven project: ${dir}`);
          const wsCtx = await conn.sendRequest<WorkspaceContext>('kb/importProject', params);
          const enriched: WorkspaceContext = {
            ...wsCtx,
            buildTool: 'maven',
            modules: wsCtx.modules.map((module) => ({
              ...module,
              languages: module.languages?.length ? module.languages : ['java'],
            })),
          };
          imported.push(enriched);
          if (enriched.stale) {
            if (!lastGoodWorkspaces.has(normalizedDir)) {
              lastGoodWorkspaces.set(normalizedDir, enriched);
            }
            if (enriched.modules.length > 0) {
              workspaceBus.publishWorkspace(enriched);
            }
            output.appendLine(
              `[KB Maven] Sync failed for ${dir}; keeping last-known-good configuration (${enriched.modules.length} module(s)). Reason: ${enriched.syncError ?? 'unknown error'}`
            );
            notifyImportFailure(context, output, treeProvider, dir, true, enriched.syncError);
          } else {
            lastGoodWorkspaces.set(normalizedDir, enriched);
            workspaceBus.publishWorkspace(enriched);
            const cacheTag = enriched.fromCache ? ' [snapshot cache]' : '';
            const durationTag = enriched.importDurationMs !== undefined ? ` in ${enriched.importDurationMs}ms` : '';
            output.appendLine(
              `Published Maven project (${enriched.modules.length} module(s))${cacheTag}${durationTag} to the workspace bus.`
            );
          }
        } catch (err) {
          const errMsg = String(err);
          output.appendLine(`Failed to import ${dir}: ${errMsg}`);
          const fallback = createFailedWorkspaceFallback(dir, errMsg);
          imported.push(fallback);
          const hasLastGood = fallback.modules.length > 0;
          if (hasLastGood) {
            output.appendLine(
              `[KB Maven] Preserving in-memory last-known-good configuration for ${dir} (${fallback.modules.length} module(s)).`
            );
          }
          notifyImportFailure(context, output, treeProvider, dir, hasLastGood, errMsg);
        }
      }
  };
  if (typeof vscode.window.withProgress === 'function') {
    await vscode.window.withProgress({ location: { viewId: 'kbMavenProjects' } }, runImportLoop);
  } else {
    await runImportLoop();
  }
  treeProvider.setWorkspaces(imported);
  void vscode.commands.executeCommand('setContext', 'kb.maven.hasProjects', true);
  await pruneStaleActiveProfiles(imported, output);
}

export async function activate(context: vscode.ExtensionContext): Promise<void> {
  const output = vscode.window.createOutputChannel('KB Maven');
  const treeProvider = new MavenTreeProvider(context.extensionPath);
  const treeView = vscode.window.createTreeView('kbMavenProjects', {
    treeDataProvider: treeProvider,
    showCollapseAll: true,
  });

  context.subscriptions.push(
    output,
    treeView,
    vscode.commands.registerCommand('kb.maven.linkProject', () =>
      linkMavenProject(context, output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.maven.refreshWorkspace', () =>
      importAllMavenFolders(context, output, treeProvider, { forceRefresh: true })
    ),
    vscode.commands.registerCommand('kb.maven.downloadSources', () =>
      importAllMavenFolders(context, output, treeProvider, { forceRefresh: true, downloadSources: true })
    ),
    vscode.commands.registerCommand('kb.maven.generateSources', () =>
      generateSourcesAndRefresh(context, output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.maven.showEffectivePom', () =>
      showEffectivePom(output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.maven.openSettings', () =>
      openMavenSettings()
    ),
    vscode.commands.registerCommand('kb.maven.executeGoal', () =>
      executeCustomGoal(output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.maven.stopBuild', () =>
      stopRunningBuild(output)
    ),
    vscode.commands.registerCommand('kb.maven.runGoal', (node: MavenNode) =>
      runMavenGoal(node, output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.maven.runPluginGoal', (node: MavenNode) =>
      runPluginGoal(node, output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.maven.analyzeDependencies', () =>
      analyzeDependencies(output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.maven.showDependencyGraph', () =>
      showDependencyGraph(treeProvider)
    ),
    vscode.commands.registerCommand('kb.maven.ignoreProject', (node: MavenNode) =>
      ignoreMavenProject(node, context, output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.maven.unignoreProject', () =>
      unignoreMavenProject(context, output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.maven.toggleGroupModules', async () => {
      const cfg = getMavenConfig();
      const next = !cfg.get<boolean>('groupModulesByDirectory', false);
      await cfg.update(
        'groupModulesByDirectory',
        next,
        vscode.ConfigurationTarget.Workspace
      );
      treeProvider.refresh();
    }),
    vscode.commands.registerCommand('kb.maven.setBeforeBuildGoal', (node: MavenNode) =>
      setBuildHook(node, 'beforeBuildGoals')
    ),
    vscode.commands.registerCommand('kb.maven.setAfterBuildGoal', (node: MavenNode) =>
      setBuildHook(node, 'afterBuildGoals')
    ),
    vscode.commands.registerCommand('kb.maven.clearBuildHooks', () =>
      clearBuildHooks()
    ),
    vscode.commands.registerCommand('kb.maven.createGoalTask', (node: MavenNode) =>
      createMavenGoalTask(node)
    ),
    vscode.commands.registerCommand('kb.maven.openRepository', (node: MavenNode) =>
      openRepository(node)
    ),
    vscode.commands.registerCommand('kb.maven.copyRepositoryUrl', (node: MavenNode) =>
      copyRepositoryUrl(node)
    ),
    vscode.commands.registerCommand('kb.maven.toggleBasicPhases', async () => {
      const cfg = getMavenConfig();
      const next = !cfg.get<boolean>('showBasicPhases', true);
      await cfg.update(
        'showBasicPhases',
        next,
        vscode.ConfigurationTarget.Workspace
      );
      treeProvider.refresh();
      void vscode.window.showInformationMessage(
        `KB Maven: Basic phases ${next ? 'enabled' : 'disabled'}`
      );
    }),
    vscode.commands.registerCommand('kb.maven.collapseAll', async () => {
      try {
        await vscode.commands.executeCommand(
          'workbench.actions.treeView.kbMavenProjects.collapseAll'
        );
      } catch {
        // The built-in Collapse All tree action remains available.
      }
    }),
    vscode.commands.registerCommand('kb.maven.toggleOffline', async () => {
      const cfg = getMavenConfig();
      const next = !cfg.get<boolean>('offline', false);
      output.appendLine(`\n[KB Maven] Toggle offline mode -> ${next}`);
      await cfg.update('offline', next, vscode.ConfigurationTarget.Workspace);
      treeProvider.setOfflineMode(next);
      void vscode.window.showInformationMessage(
        `KB Maven: Offline mode (-o) ${next ? 'enabled' : 'disabled'}`
      );
    }),
    vscode.commands.registerCommand('kb.maven.toggleSkipTests', async () => {
      const cfg = getMavenConfig();
      const next = !cfg.get<boolean>('skipTests', false);
      output.appendLine(`\n[KB Maven] Toggle skipTests -> ${next}`);
      await cfg.update('skipTests', next, vscode.ConfigurationTarget.Workspace);
      treeProvider.setSkipTests(next);
      void vscode.window.showInformationMessage(
        `KB Maven: Skip Tests (-DskipTests) ${next ? 'enabled' : 'disabled'}`
      );
    }),
    vscode.commands.registerCommand('kb.maven.toggleProfile', async (node: MavenNode) => {
      if (!node || node.kind !== 'profile') {
        return;
      }
      const cfg = getMavenConfig();
      const available = new Set(node.context.availableProfiles ?? []);
      const current = new Set(
        cfg
          .get<string[]>('activeProfiles', [])
          .filter((id) => available.size === 0 || available.has(id))
      );
      if (current.has(node.profileId)) {
        current.delete(node.profileId);
      } else {
        current.add(node.profileId);
      }
      const nextProfiles = Array.from(current);
      const enabled = current.has(node.profileId);
      output.appendLine(
        `\n[KB Maven] Toggle profile ${node.profileId} -> ${enabled ? 'enabled' : 'disabled'}`
      );
      // Update sidebar checkmark immediately before background Maven re-import completes.
      treeProvider.setActiveProfiles(node.context.projectRoot, nextProfiles);
      if (typeof vscode.window.setStatusBarMessage === 'function') {
        vscode.window.setStatusBarMessage(
          `KB Maven: Profile '${node.profileId}' ${enabled ? 'enabled' : 'disabled'} — syncing...`,
          4000
        );
      }
      await cfg.update('activeProfiles', nextProfiles, vscode.ConfigurationTarget.Workspace);
    }),
    vscode.commands.registerCommand('kb.maven.openPom', (node: MavenNode) =>
      openPomFile(node)
    ),
    vscode.commands.registerCommand('kb.maven.showOutput', () => {
      output.show(true);
    }),
    vscode.workspace.onDidChangeWorkspaceFolders(() => {
      void importAllMavenFolders(context, output, treeProvider);
    }),
    vscode.workspace.onDidChangeConfiguration((e) => {
      const changed = logChangedMavenConfiguration(output, e);
      if (
        suppressNextActiveProfilesSync
        && changed.length === 1
        && changed[0] === 'kb.maven.activeProfiles'
      ) {
        suppressNextActiveProfilesSync = false;
        return;
      }
      if (changed.length > 0) {
        output.show(true);
      }
      const requiresImport = changed.some(
        (key) =>
          key !== 'kb.maven.skipTests'
          && key !== 'kb.maven.showBasicPhases'
          && key !== 'kb.maven.showArtifactId'
          && key !== 'kb.maven.showVersion'
          && key !== 'kb.maven.groupModulesByDirectory'
          && key !== 'kb.maven.beforeBuildGoals'
          && key !== 'kb.maven.afterBuildGoals'
      );
      if (requiresImport) {
        void importAllMavenFolders(context, output, treeProvider);
      } else if (changed.includes('kb.maven.skipTests')) {
        treeProvider.setSkipTests(getMavenConfig().get<boolean>('skipTests', false));
      } else if (
        changed.includes('kb.maven.showBasicPhases')
        || changed.includes('kb.maven.showArtifactId')
        || changed.includes('kb.maven.showVersion')
        || changed.includes('kb.maven.groupModulesByDirectory')
        || changed.includes('kb.maven.beforeBuildGoals')
        || changed.includes('kb.maven.afterBuildGoals')
      ) {
        treeProvider.refresh();
      }
    })
  );

  const watcher = vscode.workspace.createFileSystemWatcher('**/pom.xml');
  watcher.onDidChange((uri) => {
    output.appendLine(`\n[KB Maven] pom.xml changed: ${uri.fsPath}`);
    void importAllMavenFolders(context, output, treeProvider);
  });
  watcher.onDidCreate((uri) => {
    output.appendLine(`\n[KB Maven] pom.xml created: ${uri.fsPath}`);
    void importAllMavenFolders(context, output, treeProvider);
  });
  watcher.onDidDelete((uri) => {
    output.appendLine(`\n[KB Maven] pom.xml deleted: ${uri.fsPath}`);
    void importAllMavenFolders(context, output, treeProvider);
  });
  context.subscriptions.push(watcher);
  registerPomIntellisense(context);

  const initialMavenDirs = resolveConfiguredProjectDirs();
  void vscode.commands.executeCommand('setContext', 'kb.maven.hasProjects', initialMavenDirs.length > 0);
  if (initialMavenDirs.length > 0) {
    void importAllMavenFolders(context, output, treeProvider);
  } else {
    treeProvider.setWorkspaces([]);
  }
}

export function deactivate(): void {
  activeBuildProcess?.kill('SIGTERM');
  activeBuildProcess = undefined;
  rpcConnection?.dispose();
  rpcConnection = undefined;
  serverProcess?.kill();
  serverProcess = undefined;
}

import * as cp from 'child_process';
import * as fs from 'fs';
import * as net from 'net';
import * as os from 'os';
import * as path from 'path';
import * as vscode from 'vscode';
import * as rpc from 'vscode-jsonrpc/node';
import { MavenNode, MavenTreeProvider, WorkspaceContext } from './mavenTreeProvider';
import {
  BackendLaunchSpec,
  formatBackendLaunch,
  resolveBackendLaunch,
} from './backendRuntime';

interface KbJavaExtensionApi {
  readonly apiVersion: number;
  updateWorkspace(context: WorkspaceContext): void;
  removeWorkspace(workspaceId: string): void;
}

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
}

let serverProcess: cp.ChildProcess | undefined;
let rpcConnection: rpc.MessageConnection | undefined;
let activeBuildProcess: cp.ChildProcess | undefined;
let mavenDiagnostics: vscode.DiagnosticCollection | undefined;

const ANSI_ESCAPE_RE = /\x1b\[[0-9;]*m/g;
// Matches maven-compiler-plugin lines such as:
// [ERROR] /path/to/Foo.java:[42,15] cannot find symbol
// [WARNING] C:\path\Foo.java:[10] deprecated API
const MAVEN_DIAG_RE = /^\[(ERROR|WARNING)\]\s+(.+\.java):\[(\d+)(?:,(\d+))?\]\s*(.*)$/;
const MAVEN_CONFIG_KEYS = [
  'kb.maven.projectPaths',
  'kb.maven.javaHome',
  'kb.maven.mavenHome',
  'kb.maven.userSettingsFile',
  'kb.maven.localRepository',
  'kb.maven.offline',
  'kb.maven.showBasicPhases',
  'kb.maven.showArtifactId',
  'kb.maven.showVersion',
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

function resolveConfiguredProjectDirs(): string[] {
  const folders = vscode.workspace.workspaceFolders ?? [];
  const cfg = getMavenConfig();
  const configuredPaths = cfg.get<string[]>('projectPaths', []);
  const resolved = new Set<string>();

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
    return Array.from(resolved);
  }

  for (const folder of folders) {
    if (isMavenFolder(folder.uri.fsPath)) {
      resolved.add(path.resolve(folder.uri.fsPath));
    }
  }
  return Array.from(resolved);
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
      output.append(text);
    });
    child.stderr?.on('data', (chunk: Buffer) => {
      const text = chunk.toString('utf8');
      buildOutput += text;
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
  runMavenCommand(root, cwd, node.task.path.split(/\s+/).filter(Boolean), output, treeProvider);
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

async function runPluginExecution(
  node: MavenNode | undefined,
  output: vscode.OutputChannel,
  treeProvider: MavenTreeProvider
): Promise<void> {
  if (!node || node.kind !== 'pluginExecution') {
    return;
  }
  const goals = node.execution.goals ?? [];
  if (goals.length === 0) {
    void vscode.window.showWarningMessage(
      `${node.plugin.artifactId}:${node.execution.id || node.execution.phase} has no goal.`
    );
    return;
  }
  const groupId = node.plugin.groupId || 'org.apache.maven.plugins';
  const version = node.plugin.version ? `:${node.plugin.version}` : '';
  const coordinates = goals.map(
    (goal) => `${groupId}:${node.plugin.artifactId}${version}:${goal}`
  );
  await runMavenCommand(
    node.context.projectRoot,
    node.module.rootDir || node.context.projectRoot,
    coordinates,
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
  let dependencyCount = 0;
  const visit = (dependencies: WorkspaceContext['modules'][number]['dependencies']): void => {
    for (const dependency of dependencies ?? []) {
      dependencyCount++;
      const key = `${dependency.groupId}:${dependency.artifactId}`;
      const versions = versionsByArtifact.get(key) ?? new Set<string>();
      if (dependency.version) {
        versions.add(dependency.version);
      }
      versionsByArtifact.set(key, versions);
      visit(dependency.children);
    }
  };
  for (const module of workspace.modules) {
    visit(module.dependencies);
  }

  const conflicts = Array.from(versionsByArtifact.entries())
    .filter(([, versions]) => versions.size > 1)
    .map(([artifact, versions]) => ({
      label: artifact,
      description: Array.from(versions).join(', '),
      detail: 'Multiple resolved versions were found in the dependency trees.',
    }));
  output.appendLine(
    `\n[KB Maven] Dependency analysis: entries=${dependencyCount}, artifacts=${versionsByArtifact.size}, conflicts=${conflicts.length}`
  );
  if (conflicts.length === 0) {
    void vscode.window.showInformationMessage(
      `KB Maven: ${versionsByArtifact.size} dependencies analyzed; no version conflicts found.`
    );
    return;
  }
  await vscode.window.showQuickPick(conflicts, {
    title: `Maven Dependency Conflicts (${conflicts.length})`,
    placeHolder: 'Artifacts with multiple resolved versions',
    matchOnDescription: true,
    matchOnDetail: true,
  });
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
    return;
  }
  output.appendLine(`[KB Maven] Projects: ${mavenDirs.join(', ')}`);

  const javaExt = vscode.extensions.getExtension<KbJavaExtensionApi>('kb-lang.kb-java');
  if (!javaExt) {
    output.appendLine('kb-lang.kb-java extension not found; cannot push WorkspaceContext.');
    return;
  }
  const javaApi = await javaExt.activate();
  const conn = await getConnection(context, output);

  const cfg = getMavenConfig();
  const javaHome = cfg.get<string>('javaHome', '').trim();
  const mavenHome = cfg.get<string>('mavenHome', '').trim();
  const userSettingsFile = cfg.get<string>('userSettingsFile', '').trim();
  const localRepository = cfg.get<string>('localRepository', '').trim();
  const offline = cfg.get<boolean>('offline', false);
  const profiles = cfg.get<string[]>('activeProfiles', []);

  treeProvider.setOfflineMode(offline);
  treeProvider.setSkipTests(cfg.get<boolean>('skipTests', false));

  const imported: WorkspaceContext[] = [];
  for (const dir of mavenDirs) {
    try {
      const params: MavenImportParams = {
        rootDir: dir,
        forceRefresh: options.forceRefresh ?? false,
        downloadSources: options.downloadSources ?? false,
        javaHome: javaHome || undefined,
        mavenHome: mavenHome || undefined,
        userSettingsFile: userSettingsFile || undefined,
        localRepository: localRepository || undefined,
        profiles,
        offline,
      };
      output.appendLine(`Importing Maven project: ${dir}`);
      const wsCtx = await conn.sendRequest<WorkspaceContext>('kb/importProject', params);
      imported.push(wsCtx);
      javaApi.updateWorkspace(wsCtx);
      const cacheTag = wsCtx.fromCache ? ' [snapshot cache]' : '';
      const durationTag = wsCtx.importDurationMs !== undefined ? ` in ${wsCtx.importDurationMs}ms` : '';
      output.appendLine(
        `Synced Maven project (${wsCtx.modules.length} module(s))${cacheTag}${durationTag} to kb-java.`
      );
    } catch (err) {
      output.appendLine(`Failed to import ${dir}: ${String(err)}`);
    }
  }
  treeProvider.setWorkspaces(imported);
}

export async function activate(context: vscode.ExtensionContext): Promise<void> {
  const output = vscode.window.createOutputChannel('KB Maven');
  const treeProvider = new MavenTreeProvider();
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
    vscode.commands.registerCommand('kb.maven.runPluginExecution', (node: MavenNode) =>
      runPluginExecution(node, output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.maven.analyzeDependencies', () =>
      analyzeDependencies(output, treeProvider)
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
      const current = new Set(cfg.get<string[]>('activeProfiles', []));
      if (current.has(node.profileId)) {
        current.delete(node.profileId);
      } else {
        current.add(node.profileId);
      }
      output.appendLine(
        `\n[KB Maven] Toggle profile ${node.profileId} -> ${current.has(node.profileId) ? 'enabled' : 'disabled'}`
      );
      await cfg.update('activeProfiles', Array.from(current), vscode.ConfigurationTarget.Workspace);
    }),
    vscode.commands.registerCommand('kb.maven.openPom', (node: MavenNode) =>
      openPomFile(node)
    ),
    vscode.workspace.onDidChangeConfiguration((e) => {
      const changed = logChangedMavenConfiguration(output, e);
      if (changed.length > 0) {
        output.show(true);
      }
      const requiresImport = changed.some(
        (key) =>
          key !== 'kb.maven.skipTests'
          && key !== 'kb.maven.showBasicPhases'
          && key !== 'kb.maven.showArtifactId'
          && key !== 'kb.maven.showVersion'
      );
      if (requiresImport) {
        void importAllMavenFolders(context, output, treeProvider);
      } else if (changed.includes('kb.maven.skipTests')) {
        treeProvider.setSkipTests(getMavenConfig().get<boolean>('skipTests', false));
      } else if (
        changed.includes('kb.maven.showBasicPhases')
        || changed.includes('kb.maven.showArtifactId')
        || changed.includes('kb.maven.showVersion')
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
  context.subscriptions.push(watcher);

  await importAllMavenFolders(context, output, treeProvider);
}

export function deactivate(): void {
  activeBuildProcess?.kill('SIGTERM');
  activeBuildProcess = undefined;
  rpcConnection?.dispose();
  rpcConnection = undefined;
  serverProcess?.kill();
  serverProcess = undefined;
}

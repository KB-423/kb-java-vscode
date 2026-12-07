import * as cp from 'child_process';
import * as fs from 'fs';
import * as net from 'net';
import * as path from 'path';
import * as vscode from 'vscode';
import * as rpc from 'vscode-jsonrpc/node';
import { MavenNode, MavenTreeProvider, WorkspaceContext } from './mavenTreeProvider';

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

function isMavenFolder(folderPath: string): boolean {
  return fs.existsSync(path.join(folderPath, 'pom.xml'));
}

function getMavenConfig(): vscode.WorkspaceConfiguration {
  return vscode.workspace.getConfiguration('kb.maven');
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

function resolveServerPath(context: vscode.ExtensionContext): string {
  const cfg = getMavenConfig();
  const configured = cfg.get<string>('serverPath', 'kb-maven-server');
  if (configured && path.isAbsolute(configured) && fs.existsSync(configured)) {
    return configured;
  }
  const devCandidate = path.resolve(
    context.extensionPath,
    '..',
    '..',
    'server',
    'kb-plugin-maven',
    'build',
    'install',
    'kb-maven-server',
    'bin',
    'kb-maven-server'
  );
  if (fs.existsSync(devCandidate)) {
    return devCandidate;
  }
  return configured;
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

  const cmd = resolveServerPath(context);
  output.appendLine(`Starting kb-maven-server: ${cmd} --stdio`);
  serverProcess = cp.spawn(cmd, ['--stdio'], { stdio: ['pipe', 'pipe', 'pipe'] });
  serverProcess.stderr?.on('data', (chunk: Buffer) => {
    output.append(chunk.toString('utf8'));
  });
  serverProcess.on('exit', (code) => {
    output.appendLine(`kb-maven-server exited with code ${code}`);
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

function buildMavenEnv(): NodeJS.ProcessEnv {
  const cfg = getMavenConfig();
  const env: NodeJS.ProcessEnv = { ...process.env };
  const javaHome = cfg.get<string>('javaHome', '').trim();
  const mavenHome = cfg.get<string>('mavenHome', '').trim();

  if (javaHome) {
    env.JAVA_HOME = javaHome;
    env.PATH = `${path.join(javaHome, 'bin')}${path.delimiter}${env.PATH ?? ''}`;
  }
  if (mavenHome) {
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
): void {
  if (activeBuildProcess) {
    void vscode.window.showWarningMessage(
      'KB Maven: A build is already running. Stop it first before starting another.'
    );
    output.show(true);
    return;
  }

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
  output.appendLine(`\n[KB Maven] > ${exe} ${args.join(' ')} (cwd: ${cwd})`);
  const startedAt = Date.now();

  const child = cp.spawn(exe, args, {
    cwd,
    env: buildMavenEnv(),
    shell: process.platform === 'win32',
  });
  activeBuildProcess = child;
  void vscode.commands.executeCommand('setContext', 'kb.maven.buildRunning', true);

  child.stdout?.on('data', (chunk: Buffer) => {
    output.append(chunk.toString('utf8'));
  });
  child.stderr?.on('data', (chunk: Buffer) => {
    output.append(chunk.toString('utf8'));
  });
  child.on('error', (err) => {
    output.appendLine(`[KB Maven] Failed to start process: ${err.message}`);
    activeBuildProcess = undefined;
    void vscode.commands.executeCommand('setContext', 'kb.maven.buildRunning', false);
  });
  child.on('exit', (code, signal) => {
    const elapsedMs = Date.now() - startedAt;
    if (signal) {
      output.appendLine(`\n[KB Maven] Build cancelled (signal ${signal}) after ${elapsedMs}ms.`);
    } else {
      output.appendLine(`\n[KB Maven] Build finished with exit code ${code} (${elapsedMs}ms).`);
    }
    activeBuildProcess = undefined;
    void vscode.commands.executeCommand('setContext', 'kb.maven.buildRunning', false);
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

function stopRunningBuild(output: vscode.OutputChannel): void {
  if (!activeBuildProcess) {
    return;
  }
  const proc = activeBuildProcess;
  output.appendLine('\n[KB Maven] Stopping running build...');
  proc.kill('SIGTERM');
  setTimeout(() => {
    if (activeBuildProcess === proc && !proc.killed) {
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
  const mavenDirs = resolveConfiguredProjectDirs();
  if (mavenDirs.length === 0) {
    treeProvider.setWorkspaces([]);
    return;
  }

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
    vscode.commands.registerCommand('kb.maven.executeGoal', () =>
      executeCustomGoal(output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.maven.stopBuild', () =>
      stopRunningBuild(output)
    ),
    vscode.commands.registerCommand('kb.maven.runGoal', (node: MavenNode) =>
      runMavenGoal(node, output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.maven.toggleOffline', async () => {
      const cfg = getMavenConfig();
      const next = !cfg.get<boolean>('offline', false);
      await cfg.update('offline', next, vscode.ConfigurationTarget.Workspace);
      treeProvider.setOfflineMode(next);
      void vscode.window.showInformationMessage(
        `KB Maven: Offline mode (-o) ${next ? 'enabled' : 'disabled'}`
      );
    }),
    vscode.commands.registerCommand('kb.maven.toggleSkipTests', async () => {
      const cfg = getMavenConfig();
      const next = !cfg.get<boolean>('skipTests', false);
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
      await cfg.update('activeProfiles', Array.from(current), vscode.ConfigurationTarget.Workspace);
    }),
    vscode.commands.registerCommand('kb.maven.openPom', (node: MavenNode) =>
      openPomFile(node)
    ),
    vscode.workspace.onDidChangeConfiguration((e) => {
      if (
        e.affectsConfiguration('kb.maven.projectPaths') ||
        e.affectsConfiguration('kb.maven.javaHome') ||
        e.affectsConfiguration('kb.maven.mavenHome') ||
        e.affectsConfiguration('kb.maven.userSettingsFile') ||
        e.affectsConfiguration('kb.maven.localRepository') ||
        e.affectsConfiguration('kb.maven.offline') ||
        e.affectsConfiguration('kb.maven.activeProfiles')
      ) {
        void importAllMavenFolders(context, output, treeProvider);
      } else if (e.affectsConfiguration('kb.maven.skipTests')) {
        treeProvider.setSkipTests(getMavenConfig().get<boolean>('skipTests', false));
      }
    })
  );

  const watcher = vscode.workspace.createFileSystemWatcher('**/pom.xml');
  watcher.onDidChange(() => void importAllMavenFolders(context, output, treeProvider));
  watcher.onDidCreate(() => void importAllMavenFolders(context, output, treeProvider));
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

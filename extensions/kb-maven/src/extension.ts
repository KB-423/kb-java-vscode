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

let serverProcess: cp.ChildProcess | undefined;
let rpcConnection: rpc.MessageConnection | undefined;
let mavenTerminal: vscode.Terminal | undefined;

function isMavenFolder(folderPath: string): boolean {
  return fs.existsSync(path.join(folderPath, 'pom.xml'));
}

function resolveConfiguredProjectDirs(): string[] {
  const folders = vscode.workspace.workspaceFolders ?? [];
  const cfg = vscode.workspace.getConfiguration('kb.maven');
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
  const cfg = vscode.workspace.getConfiguration('kb.maven');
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

  const cfg = vscode.workspace.getConfiguration('kb.maven');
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

function getMavenTerminal(cwd: string): vscode.Terminal {
  if (mavenTerminal && mavenTerminal.exitStatus === undefined) {
    return mavenTerminal;
  }
  mavenTerminal = vscode.window.createTerminal({ name: 'KB Maven', cwd });
  return mavenTerminal;
}

function runMavenGoal(node: MavenNode | undefined, treeProvider: MavenTreeProvider): void {
  if (!node || node.kind !== 'goal') {
    return;
  }
  const root = node.context.projectRoot;
  const hasWrapper = fs.existsSync(path.join(root, 'mvnw'));
  const exe = hasWrapper ? './mvnw' : 'mvn';
  const skipFlag = treeProvider.isSkipTests() ? ' -DskipTests' : '';
  const cwd = node.isRoot ? root : (node.module.rootDir || root);
  const term = getMavenTerminal(cwd);
  term.show(true);
  term.sendText(`${exe} ${node.task.path}${skipFlag}`);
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

  const cfg = vscode.workspace.getConfiguration('kb.maven');
  const current = cfg.get<string[]>('projectPaths', []);
  if (!current.includes(storedPath)) {
    const updated = [...current, storedPath];
    await cfg.update('projectPaths', updated, vscode.ConfigurationTarget.Workspace);
  }
  await importAllMavenFolders(context, output, treeProvider);
}

async function importAllMavenFolders(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: MavenTreeProvider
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

  const imported: WorkspaceContext[] = [];
  for (const dir of mavenDirs) {
    try {
      output.appendLine(`Importing Maven project: ${dir}`);
      const wsCtx = await conn.sendRequest<WorkspaceContext>('kb/importProject', {
        rootDir: dir,
      });
      imported.push(wsCtx);
      javaApi.updateWorkspace(wsCtx);
      output.appendLine(
        `Synced Maven project (${wsCtx.modules.length} module(s)) to kb-java.`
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
      importAllMavenFolders(context, output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.maven.runGoal', (node: MavenNode) =>
      runMavenGoal(node, treeProvider)
    ),
    vscode.commands.registerCommand('kb.maven.toggleSkipTests', () => {
      const next = !treeProvider.isSkipTests();
      treeProvider.setSkipTests(next);
      void vscode.window.showInformationMessage(
        `KB Maven: Skip Tests (-DskipTests) ${next ? 'enabled' : 'disabled'}`
      );
    }),
    vscode.commands.registerCommand('kb.maven.openPom', (node: MavenNode) =>
      openPomFile(node)
    ),
    vscode.workspace.onDidChangeConfiguration((e) => {
      if (e.affectsConfiguration('kb.maven.projectPaths')) {
        void importAllMavenFolders(context, output, treeProvider);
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
  rpcConnection?.dispose();
  rpcConnection = undefined;
  serverProcess?.kill();
  serverProcess = undefined;
}

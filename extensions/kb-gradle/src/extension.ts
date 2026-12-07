import * as cp from 'child_process';
import * as fs from 'fs';
import * as net from 'net';
import * as path from 'path';
import * as vscode from 'vscode';
import * as rpc from 'vscode-jsonrpc/node';
import { LanguageClient, LanguageClientOptions, ServerOptions } from 'vscode-languageclient/node';
import { GradleNode, GradleTreeProvider, WorkspaceContext } from './gradleTreeProvider';

interface KbJavaExtensionApi {
  readonly apiVersion: number;
  updateWorkspace(context: WorkspaceContext): void;
  removeWorkspace(workspaceId: string): void;
}

const GRADLE_FILES = ['build.gradle', 'build.gradle.kts', 'settings.gradle', 'settings.gradle.kts'];
let serverProcess: cp.ChildProcess | undefined;
let rpcConnection: rpc.MessageConnection | undefined;
let gradleTerminal: vscode.Terminal | undefined;
let kotlinClient: LanguageClient | undefined;
let kotlinClientReady = false;
const pendingKotlinWorkspaces = new Map<string, WorkspaceContext>();

function isGradleFolder(folderPath: string): boolean {
  return GRADLE_FILES.some((f) => fs.existsSync(path.join(folderPath, f)));
}

function resolveConfiguredProjectDirs(): string[] {
  const folders = vscode.workspace.workspaceFolders ?? [];
  const cfg = vscode.workspace.getConfiguration('kb.gradle');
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

function resolveServerPath(context: vscode.ExtensionContext): string {
  const cfg = vscode.workspace.getConfiguration('kb.gradle');
  const configured = cfg.get<string>('serverPath', 'kb-gradle-server');
  if (configured && path.isAbsolute(configured) && fs.existsSync(configured)) {
    return configured;
  }
  const devCandidate = path.resolve(
    context.extensionPath,
    '..',
    '..',
    'server',
    'kb-plugin-gradle',
    'build',
    'install',
    'kb-gradle-server',
    'bin',
    'kb-gradle-server'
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

  const cfg = vscode.workspace.getConfiguration('kb.gradle');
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
  output.appendLine(`Starting kb-gradle-server: ${cmd} --stdio`);
  serverProcess = cp.spawn(cmd, ['--stdio'], { stdio: ['pipe', 'pipe', 'pipe'] });
  serverProcess.stderr?.on('data', (chunk: Buffer) => {
    output.append(chunk.toString('utf8'));
  });
  serverProcess.on('exit', (code) => {
    output.appendLine(`kb-gradle-server exited with code ${code}`);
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

function getGradleTerminal(cwd: string): vscode.Terminal {
  if (gradleTerminal && gradleTerminal.exitStatus === undefined) {
    return gradleTerminal;
  }
  gradleTerminal = vscode.window.createTerminal({ name: 'KB Gradle', cwd });
  return gradleTerminal;
}

function runGradleTask(node: GradleNode | undefined, treeProvider: GradleTreeProvider): void {
  if (!node || node.kind !== 'task') {
    return;
  }
  const root = node.context.projectRoot;
  const hasWrapper = fs.existsSync(path.join(root, 'gradlew'));
  const exe = hasWrapper ? './gradlew' : 'gradle';
  const offlineFlag = treeProvider.isOfflineMode() ? ' --offline' : '';
  const targetTask = node.isRoot ? node.task.name : node.task.path;
  const term = getGradleTerminal(root);
  term.show(true);
  term.sendText(`${exe} ${targetTask}${offlineFlag}`);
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

  const cfg = vscode.workspace.getConfiguration('kb.gradle');
  const current = cfg.get<string[]>('projectPaths', []);
  if (!current.includes(storedPath)) {
    const updated = [...current, storedPath];
    await cfg.update('projectPaths', updated, vscode.ConfigurationTarget.Workspace);
  }
  await importAllGradleFolders(context, output, treeProvider);
}

async function importAllGradleFolders(
  context: vscode.ExtensionContext,
  output: vscode.OutputChannel,
  treeProvider: GradleTreeProvider
): Promise<void> {
  const gradleDirs = resolveConfiguredProjectDirs();
  if (gradleDirs.length === 0) {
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
  for (const dir of gradleDirs) {
    try {
      output.appendLine(`Importing Gradle project: ${dir}`);
      const wsCtx = await conn.sendRequest<WorkspaceContext>('kb/importProject', {
        rootDir: dir,
      });
      imported.push(wsCtx);
      javaApi.updateWorkspace(wsCtx);
      pendingKotlinWorkspaces.set(wsCtx.workspaceId, wsCtx);
      if (kotlinClient && kotlinClientReady) {
        kotlinClient.sendNotification('kb/updateWorkspace', wsCtx);
      }
      output.appendLine(
        `Synced Gradle project (${wsCtx.modules.length} module(s)) to kb-java.`
      );
    } catch (err) {
      output.appendLine(`Failed to import ${dir}: ${String(err)}`);
    }
  }
  treeProvider.setWorkspaces(imported);
}

export async function activate(context: vscode.ExtensionContext): Promise<void> {
  const output = vscode.window.createOutputChannel('KB Gradle');
  const treeProvider = new GradleTreeProvider();
  const treeView = vscode.window.createTreeView('kbGradleProjects', {
    treeDataProvider: treeProvider,
    showCollapseAll: true,
  });

  context.subscriptions.push(
    output,
    treeView,
    vscode.commands.registerCommand('kb.gradle.linkProject', () =>
      linkGradleProject(context, output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.gradle.refreshWorkspace', () =>
      importAllGradleFolders(context, output, treeProvider)
    ),
    vscode.commands.registerCommand('kb.gradle.runTask', (node: GradleNode) =>
      runGradleTask(node, treeProvider)
    ),
    vscode.commands.registerCommand('kb.gradle.toggleOffline', () => {
      const next = !treeProvider.isOfflineMode();
      treeProvider.setOfflineMode(next);
      void vscode.window.showInformationMessage(
        `KB Gradle: Offline mode ${next ? 'enabled' : 'disabled'}`
      );
    }),
    vscode.commands.registerCommand('kb.gradle.openBuildFile', (node: GradleNode) =>
      openBuildFile(node)
    ),
    vscode.commands.registerCommand('kb.kotlin.runMain', (fileUri: string) => {
      const fsPath = vscode.Uri.parse(fileUri).fsPath;
      const term = vscode.window.createTerminal({
        name: `KB Kotlin Run`,
        cwd: path.dirname(fsPath),
      });
      term.show(true);
      term.sendText(`kotlinc "${fsPath}" -include-runtime -d /tmp/kb_kt_run.jar && java -jar /tmp/kb_kt_run.jar`);
    }),
    vscode.workspace.onDidChangeConfiguration((e) => {
      if (e.affectsConfiguration('kb.gradle.projectPaths')) {
        void importAllGradleFolders(context, output, treeProvider);
      }
    })
  );

  const watcher = vscode.workspace.createFileSystemWatcher(
    '**/{build.gradle,build.gradle.kts,settings.gradle,settings.gradle.kts}'
  );
  watcher.onDidChange(() => void importAllGradleFolders(context, output, treeProvider));
  watcher.onDidCreate(() => void importAllGradleFolders(context, output, treeProvider));
  context.subscriptions.push(watcher);

  // Start kb-kotlin-server for full .kt / .gradle.kts LSP semantics
  const kotlinCfg = vscode.workspace.getConfiguration('kb.gradle');
  const configuredKotlin = kotlinCfg.get<string>('kotlinServerPath', 'kb-kotlin-server');
  const devKotlin = path.resolve(
    context.extensionPath, '..', '..', 'server', 'kb-kotlin-core',
    'build', 'install', 'kb-kotlin-server', 'bin', 'kb-kotlin-server'
  );
  const kotlinCmd = (configuredKotlin && path.isAbsolute(configuredKotlin) && fs.existsSync(configuredKotlin))
    ? configuredKotlin
    : (fs.existsSync(devKotlin) ? devKotlin : configuredKotlin);

  const kotlinServerOptions: ServerOptions = { command: kotlinCmd, args: ['--stdio'] };
  const kotlinClientOptions: LanguageClientOptions = {
    documentSelector: [{ scheme: 'file', language: 'kotlin' }],
    synchronize: { fileEvents: vscode.workspace.createFileSystemWatcher('**/*.{kt,kts}') },
    outputChannel: output,
  };
  kotlinClient = new LanguageClient('kb-kotlin', 'KB Kotlin / KTS Language Server', kotlinServerOptions, kotlinClientOptions);
  await kotlinClient.start();
  kotlinClientReady = true;
  for (const ws of pendingKotlinWorkspaces.values()) {
    kotlinClient.sendNotification('kb/updateWorkspace', ws);
  }

  await importAllGradleFolders(context, output, treeProvider);
}

export async function deactivate(): Promise<void> {
  kotlinClientReady = false;
  if (kotlinClient) {
    await kotlinClient.stop();
    kotlinClient = undefined;
  }
  rpcConnection?.dispose();
  rpcConnection = undefined;
  serverProcess?.kill();
  serverProcess = undefined;
}

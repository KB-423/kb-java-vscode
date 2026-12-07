import * as fs from 'fs';
import * as net from 'net';
import * as path from 'path';
import * as vscode from 'vscode';
import {
  LanguageClient,
  LanguageClientOptions,
  ServerOptions,
  StreamInfo,
} from 'vscode-languageclient/node';
import { KbJavaExtensionApi, WorkspaceContext } from './api';

interface ResolveJarEntryResult {
  content: string;
  decompiled: boolean;
  sourceOrigin: string;
}

let client: LanguageClient | undefined;
let clientReady = false;
const pendingWorkspaces = new Map<string, WorkspaceContext>();
const workspaceChangedEmitter = new vscode.EventEmitter<string>();
let statusBarItem: vscode.StatusBarItem | undefined;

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

function resolveServerCommand(
  configuredPath: string,
  devRelativeSegments: string[],
  context: vscode.ExtensionContext
): string {
  if (configuredPath && path.isAbsolute(configuredPath) && fs.existsSync(configuredPath)) {
    return configuredPath;
  }
  // Dev monorepo fallback for Extension Development Host
  const devCandidate = path.resolve(context.extensionPath, '..', '..', ...devRelativeSegments);
  if (fs.existsSync(devCandidate)) {
    return devCandidate;
  }
  return configuredPath;
}

function createServerOptions(context: vscode.ExtensionContext): ServerOptions {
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

  const configured = cfg.get<string>('serverPath', 'kb-java-server');
  const command = resolveServerCommand(
    configured,
    ['server', 'kb-semantic-core', 'build', 'install', 'kb-java-server', 'bin', 'kb-java-server'],
    context
  );

  return {
    command,
    args: ['--stdio'],
  };
}

export async function activate(context: vscode.ExtensionContext): Promise<KbJavaExtensionApi> {
  const outputChannel = vscode.window.createOutputChannel('KB Java');
  const serverOptions = createServerOptions(context);

  const javaWatcher = vscode.workspace.createFileSystemWatcher('**/*.java');
  const clientOptions: LanguageClientOptions = {
    documentSelector: [
      { scheme: 'file', language: 'java' },
      { scheme: 'kb-jar', language: 'java' },
    ],
    synchronize: {
      fileEvents: javaWatcher,
    },
    outputChannel,
  };

  client = new LanguageClient('kb-java', 'KB Java Language Server', serverOptions, clientOptions);

  // Virtual document provider for kb-jar:// URIs (sources.jar, src.zip, or Vineflower decompilation)
  const jarContentProvider: vscode.TextDocumentContentProvider = {
    async provideTextDocumentContent(uri: vscode.Uri): Promise<string> {
      if (!client) {
        return '// KB Java Language Server is not running.';
      }
      try {
        const res = await client.sendRequest<ResolveJarEntryResult>('kb/resolveJarEntry', {
          uri: uri.toString(true),
        });
        return res.content;
      } catch (err) {
        return `// Failed to resolve ${uri.toString()}\n// ${String(err)}`;
      }
    },
  };

  statusBarItem = vscode.window.createStatusBarItem(vscode.StatusBarAlignment.Left, 100);
  updateStatusBar();
  statusBarItem.show();

  context.subscriptions.push(
    vscode.workspace.registerTextDocumentContentProvider('kb-jar', jarContentProvider),
    outputChannel,
    workspaceChangedEmitter,
    statusBarItem,
    javaWatcher,
    vscode.commands.registerCommand('kb.java.runMain', (fileUri: string, mainClass: string) => {
      const fsPath = vscode.Uri.parse(fileUri).fsPath;
      const ws = Array.from(pendingWorkspaces.values()).find((w) =>
        fsPath.startsWith(path.resolve(w.projectRoot))
      );
      const term = vscode.window.createTerminal({
        name: `KB Run: ${mainClass}`,
        cwd: ws ? ws.projectRoot : path.dirname(fsPath),
      });
      term.show(true);
      if (ws && ws.buildTool === 'gradle') {
        const exe = fs.existsSync(path.join(ws.projectRoot, 'gradlew')) ? './gradlew' : 'gradle';
        term.sendText(`${exe} run -PmainClass=${mainClass}`);
      } else if (ws && ws.buildTool === 'maven') {
        const exe = fs.existsSync(path.join(ws.projectRoot, 'mvnw')) ? './mvnw' : 'mvn';
        term.sendText(`${exe} compile exec:java -Dexec.mainClass=${mainClass}`);
      } else {
        term.sendText(`java "${fsPath}"`);
      }
    })
  );

  await client.start();
  clientReady = true;
  updateStatusBar();

  for (const ws of pendingWorkspaces.values()) {
    client.sendNotification('kb/updateWorkspace', ws);
    workspaceChangedEmitter.fire(ws.workspaceId);
  }

  const api: KbJavaExtensionApi = {
    apiVersion: 1,
    updateWorkspace(wsContext: WorkspaceContext): void {
      pendingWorkspaces.set(wsContext.workspaceId, wsContext);
      updateStatusBar();
      if (client && clientReady) {
        client.sendNotification('kb/updateWorkspace', wsContext);
        workspaceChangedEmitter.fire(wsContext.workspaceId);
      }
    },
    removeWorkspace(workspaceId: string): void {
      pendingWorkspaces.delete(workspaceId);
      updateStatusBar();
      if (client && clientReady) {
        client.sendNotification('kb/removeWorkspace', { workspaceId });
        workspaceChangedEmitter.fire(workspaceId);
      }
    },
    onDidChangeWorkspace: (listener) => {
      context.subscriptions.push(workspaceChangedEmitter.event(listener));
    },
  };

  return api;
}

export async function deactivate(): Promise<void> {
  clientReady = false;
  if (client) {
    await client.stop();
    client = undefined;
  }
}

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
import {
  spawnCrossPlatform,
  type KbWorkspaceBusApi,
} from '@kb-lang/workspace-protocol';
import { ModuleInfo, WorkspaceContext } from './api';
import {
  formatBackendLaunch,
  resolveBackendLaunch,
} from './backendRuntime';
import {
  ExternalLibrariesTreeProvider,
  ListJdkEntriesResponse,
  parseVirtualJarUri,
} from './externalLibrariesProvider';
import { readArchiveEntryText } from './jarArchive';
import { JavaProjectsTreeProvider } from './javaProjectsProvider';
import {
  GradleHotReloadCompileRequest,
  GradleHotReloadCompileResult,
  GradleLaunchSessionAdapter,
  GradleMainLaunchPlan,
  GradleMainLaunchRequest,
  GradleTaskDebugRequest,
  GradleTestLaunchRequest,
  KbGradleExtensionApi,
  KbMavenExtensionApi,
  MavenHotReloadCompileRequest,
  MavenHotReloadCompileResult,
  MavenTestLaunchRequest,
} from './gradleLaunch';
import { HotCodeReplaceManager } from './hotCodeReplace';
import { collectLaunchClassPaths } from './launchClasspaths';
import {
  compileStandaloneJavaFile,
  mergeLaunchClassPaths,
  resolveReferencedLibraries,
  resolveStandaloneOutputDir,
  resolveStandaloneSourceRoot,
} from './standaloneLaunch';
import { registerKbTestExplorer, type KbTestExplorerHandle } from './testExplorer';
import { registerKbTerminalLinkProvider, resolveWorkspaceSourcePath } from './consoleLinks';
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
  updatedClassFiles?: string[];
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

function shouldDelegateToGradle(ws: WorkspaceContext | undefined): boolean {
  return ws?.buildTool === 'gradle';
}

const autoRenamingPaths = new Set<string>();
const JAVA_IDENT_RE = /^[A-Za-z_$][A-Za-z0-9_$]*$/;
const JAVA_RESERVED_KEYWORDS = new Set([
  'abstract', 'assert', 'boolean', 'break', 'byte', 'case', 'catch', 'char', 'class', 'const',
  'continue', 'default', 'do', 'double', 'else', 'enum', 'extends', 'final', 'finally', 'float',
  'for', 'goto', 'if', 'implements', 'import', 'instanceof', 'int', 'interface', 'long', 'native',
  'new', 'package', 'private', 'protected', 'public', 'return', 'short', 'static', 'strictfp',
  'super', 'switch', 'synchronized', 'this', 'throw', 'throws', 'transient', 'try', 'void',
  'volatile', 'while', 'true', 'false', 'null',
]);

function isValidJavaIdentifier(name: string): boolean {
  return JAVA_IDENT_RE.test(name) && !JAVA_RESERVED_KEYWORDS.has(name);
}

function inferJavaPackageForFile(fsPath: string): string {
  const parentDir = path.dirname(path.resolve(fsPath));
  const { ws, mod } = findWorkspaceAndModule(fsPath);
  const candidateRoots: string[] = [];
  if (mod) {
    candidateRoots.push(
      ...(mod.sourceRoots ?? []),
      ...(mod.testSourceRoots ?? []),
      ...(mod.generatedSourceRoots ?? []),
      ...(mod.testGeneratedSourceRoots ?? [])
    );
  } else if (ws) {
    for (const m of ws.modules) {
      candidateRoots.push(...(m.sourceRoots ?? []), ...(m.testSourceRoots ?? []));
    }
  }

  let bestRoot: string | undefined;
  for (const rawRoot of candidateRoots) {
    if (!rawRoot) {
      continue;
    }
    const normRoot = path.resolve(rawRoot);
    if (
      (parentDir === normRoot || parentDir.startsWith(normRoot + path.sep)) &&
      (!bestRoot || normRoot.length > bestRoot.length)
    ) {
      bestRoot = normRoot;
    }
  }

  let relPath: string | undefined;
  if (bestRoot) {
    relPath = path.relative(bestRoot, parentDir);
  } else {
    const slashParent = parentDir.replace(/\\/g, '/');
    for (const marker of ['/src/main/java/', '/src/test/java/', '/src/main/kotlin/', '/src/test/kotlin/', '/src/']) {
      const idx = slashParent.lastIndexOf(marker);
      if (idx >= 0) {
        relPath = slashParent.slice(idx + marker.length);
        break;
      }
    }
  }

  if (!relPath) {
    return '';
  }
  const parts = relPath.replace(/\\/g, '/').split('/').filter(Boolean);
  if (parts.length === 0 || !parts.every((p) => isValidJavaIdentifier(p))) {
    return '';
  }
  return parts.join('.');
}

function stripCommentsAndStringsForTopLevelScan(source: string): string {
  let out = '';
  let i = 0;
  const n = source.length;
  while (i < n) {
    const c = source[i];
    const next = i + 1 < n ? source[i + 1] : '';
    if (c === '/' && next === '/') {
      while (i < n && source[i] !== '\n') {
        out += ' ';
        i++;
      }
      continue;
    }
    if (c === '/' && next === '*') {
      out += '  ';
      i += 2;
      while (i < n) {
        if (source[i] === '*' && i + 1 < n && source[i + 1] === '/') {
          out += '  ';
          i += 2;
          break;
        }
        out += source[i] === '\n' ? '\n' : ' ';
        i++;
      }
      continue;
    }
    if (c === '"' && source[i + 1] === '"' && source[i + 2] === '"') {
      out += '   ';
      i += 3;
      while (i < n) {
        if (source[i] === '\\' && i + 1 < n) {
          out += '  ';
          i += 2;
          continue;
        }
        if (source[i] === '"' && source[i + 1] === '"' && source[i + 2] === '"') {
          out += '   ';
          i += 3;
          break;
        }
        out += source[i] === '\n' ? '\n' : ' ';
        i++;
      }
      continue;
    }
    if (c === '"' || c === "'") {
      const quote = c;
      out += ' ';
      i++;
      while (i < n) {
        if (source[i] === '\\' && i + 1 < n) {
          out += '  ';
          i += 2;
          continue;
        }
        if (source[i] === quote) {
          out += ' ';
          i++;
          break;
        }
        out += source[i] === '\n' ? '\n' : ' ';
        i++;
      }
      continue;
    }
    out += c;
    i++;
  }
  return out;
}

function extractTopLevelPublicTypeName(source: string): string | undefined {
  const cleaned = stripCommentsAndStringsForTopLevelScan(source);
  let depth = 0;
  let topLevelBuf = '';
  for (let i = 0; i < cleaned.length; i++) {
    const ch = cleaned[i];
    if (ch === '{') {
      if (depth === 0) {
        topLevelBuf += ' { ';
      }
      depth++;
      continue;
    }
    if (ch === '}') {
      depth = Math.max(0, depth - 1);
      continue;
    }
    if (depth === 0) {
      topLevelBuf += ch;
    }
  }
  const match = /\bpublic\s+(?:(?:abstract|final|sealed|non-sealed|static|strictfp)\s+)*(?:class|interface|enum|record)\s+([A-Za-z_$][A-Za-z0-9_$]*)\b/.exec(
    topLevelBuf
  );
  return match ? match[1] : undefined;
}

async function scaffoldNewJavaFiles(files: readonly vscode.Uri[]): Promise<void> {
  const enabled = vscode.workspace
    .getConfiguration('kb.java')
    .get<boolean>('autoScaffoldNewFile', true);
  if (!enabled) {
    return;
  }
  for (const uri of files) {
    if (uri.scheme !== 'file' || !uri.fsPath.endsWith('.java')) {
      continue;
    }
    const baseName = path.basename(uri.fsPath);
    if (baseName === 'package-info.java' || baseName === 'module-info.java') {
      continue;
    }
    const className = baseName.slice(0, -'.java'.length);
    if (!isValidJavaIdentifier(className)) {
      continue;
    }
    try {
      const stat = await fs.promises.stat(uri.fsPath);
      if (!stat.isFile() || stat.size > 0) {
        continue;
      }
      const pkg = inferJavaPackageForFile(uri.fsPath);
      const skeleton = pkg
        ? `package ${pkg};\n\npublic class ${className} {\n    \n}\n`
        : `public class ${className} {\n    \n}\n`;

      const openDoc = vscode.workspace.textDocuments.find(
        (d) => d.uri.scheme === 'file' && path.resolve(d.uri.fsPath) === path.resolve(uri.fsPath)
      );
      if (openDoc) {
        if (openDoc.getText().trim().length > 0) {
          continue;
        }
        const edit = new vscode.WorkspaceEdit();
        edit.insert(openDoc.uri, new vscode.Position(0, 0), skeleton);
        await vscode.workspace.applyEdit(edit);
        await openDoc.save();
      } else {
        await fs.promises.writeFile(uri.fsPath, skeleton, 'utf8');
      }

      const activeEditor = vscode.window.activeTextEditor;
      if (
        activeEditor &&
        activeEditor.document.uri.scheme === 'file' &&
        path.resolve(activeEditor.document.uri.fsPath) === path.resolve(uri.fsPath)
      ) {
        const bodyLine = pkg ? 3 : 1;
        const pos = new vscode.Position(bodyLine, 4);
        activeEditor.selection = new vscode.Selection(pos, pos);
      }
    } catch {
      // Ignore transient FS errors
    }
  }
}

async function maybeAutoRenameFileForPublicClass(doc: vscode.TextDocument): Promise<void> {
  if (doc.uri.scheme !== 'file' || !doc.uri.fsPath.endsWith('.java')) {
    return;
  }
  const enabled = vscode.workspace
    .getConfiguration('kb.java', doc.uri)
    .get<boolean>('autoRenameFileOnPublicClassChange', true);
  if (!enabled) {
    return;
  }
  const baseName = path.basename(doc.uri.fsPath);
  if (baseName === 'package-info.java' || baseName === 'module-info.java') {
    return;
  }
  const currentTypeName = baseName.slice(0, -'.java'.length);
  const declaredPublicName = extractTopLevelPublicTypeName(doc.getText());
  if (!declaredPublicName || !isValidJavaIdentifier(declaredPublicName) || declaredPublicName === currentTypeName) {
    return;
  }

  const currentFsPath = path.resolve(doc.uri.fsPath);
  const targetFsPath = path.join(path.dirname(currentFsPath), `${declaredPublicName}.java`);
  if (fs.existsSync(targetFsPath) || autoRenamingPaths.has(currentFsPath)) {
    return;
  }
  autoRenamingPaths.add(currentFsPath);
  try {
    const edit = new vscode.WorkspaceEdit();
    edit.renameFile(doc.uri, vscode.Uri.file(targetFsPath));
    await vscode.workspace.applyEdit(edit);
  } finally {
    autoRenamingPaths.delete(currentFsPath);
  }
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
    vscode.extensions.getExtension<KbGradleExtensionApi>('kb423.kb-gradle');
  if (!gradleExt) {
    void vscode.window.showErrorMessage(
      'KB Java: Running or debugging Gradle projects requires the KB Gradle extension (kb423.kb-gradle) to be installed.'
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

let launchPlanSeq = 0;
const consumedLaunchPlanTokens = new Set<string>();

function nextLaunchPlanToken(): string {
  return `kb-plan-${Date.now()}-${++launchPlanSeq}`;
}

function isLaunchPlanUsable(
  plan: GradleMainLaunchPlan | undefined,
  planToken: unknown
): boolean {
  if (!plan || typeof planToken !== 'string' || !planToken) {
    return false;
  }
  if (consumedLaunchPlanTokens.has(planToken)) {
    return false;
  }
  return !plan.initScriptPath || fs.existsSync(plan.initScriptPath);
}

function markLaunchPlanConsumed(planToken: unknown): void {
  if (typeof planToken !== 'string' || !planToken) {
    return;
  }
  consumedLaunchPlanTokens.add(planToken);
  if (consumedLaunchPlanTokens.size > 256) {
    const first = consumedLaunchPlanTokens.values().next().value;
    if (first) {
      consumedLaunchPlanTokens.delete(first);
    }
  }
}

let compileTokenSeq = 0;
const consumedCompileTokens = new Set<string>();

function nextCompileToken(): string {
  return `kb-compile-${Date.now()}-${++compileTokenSeq}`;
}

function isCompileTokenFresh(compileToken: unknown): boolean {
  return typeof compileToken === 'string' && compileToken.length > 0 && !consumedCompileTokens.has(compileToken);
}

function markCompileTokenConsumed(compileToken: unknown): void {
  if (typeof compileToken !== 'string' || !compileToken) {
    return;
  }
  consumedCompileTokens.add(compileToken);
  if (consumedCompileTokens.size > 256) {
    const first = consumedCompileTokens.values().next().value;
    if (first) {
      consumedCompileTokens.delete(first);
    }
  }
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
      __planToken: nextLaunchPlanToken(),
      __preparedAt: Date.now(),
    },
    { noDebug: Boolean(req.noDebug) }
  );
}

function resolveGradleTestTaskPath(mod: ModuleInfo | undefined): string | undefined {
  if (!mod?.tasks || mod.tasks.length === 0) {
    return undefined;
  }
  const exact = mod.tasks.find((t) => t.name === 'test');
  return exact?.path;
}

async function compileGradleForHotReload(
  req: GradleHotReloadCompileRequest
): Promise<GradleHotReloadCompileResult | undefined> {
  const gradleExt =
    vscode.extensions.getExtension<KbGradleExtensionApi>('kb423.kb-gradle');
  if (!gradleExt) {
    return {
      success: false,
      durationMs: 0,
      errors: [
        'Hot Code Replace for Gradle projects requires the KB Gradle extension (kb423.kb-gradle) to be installed.',
      ],
    };
  }
  const api = await gradleExt.activate();
  if (!api || api.apiVersion < 1 || typeof api.compileForHotReload !== 'function') {
    return {
      success: false,
      durationMs: 0,
      errors: [
        'Installed KB Gradle extension does not support Hot Code Replace compilation. Update all KB extensions together.',
      ],
    };
  }
  return api.compileForHotReload(req);
}

async function compileMavenForHotReload(
  req: MavenHotReloadCompileRequest
): Promise<MavenHotReloadCompileResult | undefined> {
  const mavenExt =
    vscode.extensions.getExtension<KbMavenExtensionApi>('kb423.kb-maven');
  if (!mavenExt) {
    return {
      success: false,
      durationMs: 0,
      errors: [
        'Hot Code Replace for Maven-launched sessions requires the KB Maven extension (kb423.kb-maven) to be installed.',
      ],
    };
  }
  const api = await mavenExt.activate();
  if (!api || api.apiVersion < 1 || typeof api.compileForHotReload !== 'function') {
    return {
      success: false,
      durationMs: 0,
      errors: [
        'Installed KB Maven extension does not support Hot Code Replace compilation. Update all KB extensions together.',
      ],
    };
  }
  return api.compileForHotReload(req);
}

async function prepareGradleTestLaunch(
  req: GradleTestLaunchRequest
): Promise<GradleMainLaunchPlan | undefined> {
  const gradleExt =
    vscode.extensions.getExtension<KbGradleExtensionApi>('kb423.kb-gradle');
  if (!gradleExt) {
    void vscode.window.showErrorMessage(
      'KB Java: Running or debugging Gradle tests requires the KB Gradle extension (kb423.kb-gradle) to be installed.'
    );
    return undefined;
  }
  const api = await gradleExt.activate();
  if (!api || api.apiVersion < 1 || typeof api.prepareTestLaunch !== 'function') {
    void vscode.window.showErrorMessage(
      'KB Java: the installed KB Gradle extension does not support Gradle test launches. Update all KB extensions together.'
    );
    return undefined;
  }
  return api.prepareTestLaunch(req);
}

async function prepareGradleTaskDebugLaunch(
  req: GradleTaskDebugRequest
): Promise<GradleMainLaunchPlan | undefined> {
  const gradleExt =
    vscode.extensions.getExtension<KbGradleExtensionApi>('kb423.kb-gradle');
  if (!gradleExt) {
    void vscode.window.showErrorMessage(
      'KB Java: Debugging Gradle tasks requires the KB Gradle extension (kb423.kb-gradle) to be installed.'
    );
    return undefined;
  }
  const api = await gradleExt.activate();
  if (!api || api.apiVersion < 1 || typeof api.prepareTaskDebugLaunch !== 'function') {
    void vscode.window.showErrorMessage(
      'KB Java: the installed KB Gradle extension does not support Gradle task debug launch plans. Update all KB extensions together.'
    );
    return undefined;
  }
  return api.prepareTaskDebugLaunch(req);
}

async function prepareMavenTestLaunch(
  req: MavenTestLaunchRequest
): Promise<GradleMainLaunchPlan | undefined> {
  const mavenExt =
    vscode.extensions.getExtension<KbMavenExtensionApi>('kb423.kb-maven');
  if (!mavenExt) {
    void vscode.window.showErrorMessage(
      'KB Java: Running or debugging Maven tests requires the KB Maven extension (kb423.kb-maven) to be installed.'
    );
    return undefined;
  }
  const api = await mavenExt.activate();
  if (!api || api.apiVersion < 1 || typeof api.prepareTestLaunch !== 'function') {
    void vscode.window.showErrorMessage(
      'KB Java: the installed KB Maven extension does not support Maven test launches. Update all KB extensions together.'
    );
    return undefined;
  }
  return api.prepareTestLaunch(req);
}

async function delegateTestLaunch(
  ws: WorkspaceContext,
  mod: ModuleInfo | undefined,
  testClass: string,
  testMethod: string | undefined,
  noDebug: boolean
): Promise<boolean> {
  await vscode.workspace.saveAll(false);
  const consoleMode = vscode.workspace
    .getConfiguration('kb.java')
    .get<string>('run.console', 'internalConsole');
  const simpleName = testClass.split('.').pop() ?? testClass;
  const targetLabel = testMethod ? `${simpleName}.${testMethod}` : simpleName;
  const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.file(mod?.rootDir || ws.projectRoot));

  if (ws.buildTool === 'gradle') {
    const req: GradleTestLaunchRequest = {
      projectRoot: ws.projectRoot,
      moduleRootDir: mod?.rootDir ?? ws.projectRoot,
      projectName: mod?.name,
      testClass,
      testMethod,
      testTaskPath: resolveGradleTestTaskPath(mod),
      cwd: mod?.rootDir ?? ws.projectRoot,
      console: consoleMode,
      noDebug,
      name: `${noDebug ? 'Run' : 'Debug'} ${targetLabel} (Gradle Test)`,
    };
    const plan = await prepareGradleTestLaunch(req);
    if (!plan) {
      return false;
    }
    return vscode.debug.startDebugging(
      folder,
      {
        type: JAVA_DEBUG_TYPE,
        name: req.name || plan.title,
        request: 'launch',
        mainClass: testClass,
        projectName: mod?.name,
        cwd: req.cwd || plan.cwd,
        console: consoleMode,
        __gradleTestRequest: req,
        __gradleLaunchPlan: plan,
        __planToken: nextLaunchPlanToken(),
        __preparedAt: Date.now(),
      },
      { noDebug }
    );
  }

  if (ws.buildTool === 'maven') {
    const req: MavenTestLaunchRequest = {
      projectRoot: ws.projectRoot,
      moduleRootDir: mod?.rootDir ?? ws.projectRoot,
      projectName: mod?.name,
      testClass,
      testMethod,
      cwd: ws.projectRoot,
      console: consoleMode,
      noDebug,
      name: `${noDebug ? 'Run' : 'Debug'} ${targetLabel} (Maven Test)`,
    };
    const plan = await prepareMavenTestLaunch(req);
    if (!plan) {
      return false;
    }
    return vscode.debug.startDebugging(
      folder,
      {
        type: JAVA_DEBUG_TYPE,
        name: req.name || plan.title,
        request: 'launch',
        mainClass: testClass,
        projectName: mod?.name,
        cwd: req.cwd || plan.cwd,
        console: consoleMode,
        __mavenTestRequest: req,
        __gradleLaunchPlan: plan,
        __planToken: nextLaunchPlanToken(),
        __preparedAt: Date.now(),
      },
      { noDebug }
    );
  }

  void vscode.window.showWarningMessage(
    `KB Java: Unsupported build tool '${ws.buildTool}' for JUnit test execution.`
  );
  return false;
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

  const isPathInside = (target: string, rootDir: string): boolean => {
    const root = path.resolve(rootDir);
    return target === root || target.startsWith(root + path.sep);
  };

  if (fsPath) {
    const resolved = path.resolve(fsPath);
    ws = workspaces
      .filter((w) => isPathInside(resolved, w.projectRoot))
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
      .filter((m) => m.rootDir && isPathInside(resolved, m.rootDir))
      .sort((a, b) => b.rootDir.length - a.rootDir.length)[0];
  }
  if (!mod && mainClass) {
    const relJava = mainClass.replace(/\./g, path.sep) + '.java';
    mod = ws.modules.find(
      (m) =>
        (m.sourceRoots ?? []).some((sr) => fs.existsSync(path.join(sr, relJava))) ||
        (m.testSourceRoots ?? []).some((sr) => fs.existsSync(path.join(sr, relJava)))
    );
  }
  return { ws, mod };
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

function collectResolvedReferencedLibraries(
  scopeUri?: vscode.Uri,
  extraBaseDir?: string
): string[] {
  const patterns = vscode.workspace
    .getConfiguration('kb.java', scopeUri)
    .get<string[]>('referencedLibraries', []);
  if (!Array.isArray(patterns) || patterns.length === 0) {
    return [];
  }
  const baseDirs: string[] = [];
  if (scopeUri) {
    const folder = vscode.workspace.getWorkspaceFolder(scopeUri);
    if (folder) {
      baseDirs.push(folder.uri.fsPath);
    }
  }
  for (const folder of vscode.workspace.workspaceFolders ?? []) {
    if (!baseDirs.includes(folder.uri.fsPath)) {
      baseDirs.push(folder.uri.fsPath);
    }
  }
  if (extraBaseDir && !baseDirs.includes(extraBaseDir)) {
    baseDirs.push(extraBaseDir);
  }
  return resolveReferencedLibraries(patterns, baseDirs);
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

function clearOutputIfConfigured(output: vscode.OutputChannel): void {
  if (
    vscode.workspace.getConfiguration('kb.java').get<boolean>('clearOutputBeforeRun', true) &&
    typeof output.clear === 'function'
  ) {
    output.clear();
  }
}

async function compileStandaloneJavaBeforeLaunch(
  javaFilePath: string,
  outputDir: string | undefined,
  extraClassPaths: string[] | undefined,
  outputChannel: vscode.OutputChannel
): Promise<{ success: boolean; outputDir: string }> {
  clearOutputIfConfigured(outputChannel);
  await vscode.workspace.saveAll(false);
  const scopeUri = vscode.Uri.file(javaFilePath);
  const javaHome = resolveKbJavaHome(scopeUri);
  const res = await compileStandaloneJavaFile({
    javaFilePath,
    outputDir,
    javaHome,
    extraClassPaths,
    env: buildJavaChildEnv(javaHome),
  });
  if (res.success) {
    outputChannel.appendLine(
      `[KB Java] Standalone javac succeeded (${path.basename(javaFilePath)} in ${res.durationMs}ms).`
    );
    return { success: true, outputDir: res.outputDir };
  }
  outputChannel.appendLine(`[KB Java] Standalone javac failed (${res.durationMs}ms):`);
  for (const err of res.errors) {
    outputChannel.appendLine(`  ${err}`);
  }
  outputChannel.show(true);
  void vscode.window.showErrorMessage(
    `KB Java: Compilation failed (${res.errors[0] ?? 'see KB Java output'}).`
  );
  return { success: false, outputDir: res.outputDir };
}

async function compileModuleBeforeLaunch(
  ws: WorkspaceContext,
  mod: ModuleInfo | undefined,
  outputChannel: vscode.OutputChannel,
  includeTests = false
): Promise<boolean> {
  clearOutputIfConfigured(outputChannel);
  // Save dirty buffers first so timestamp-based incremental compilation sees latest edits
  await vscode.workspace.saveAll(false);

  // 1. Fast path: resident in-process incremental javac inside kb-java-server / kb-jvm-server (IDEA JPS style, ~15ms-800ms)
  if (isJavaBackendReady()) {
    try {
      const incRes = await sendJavaServerRequest<CompileWorkspaceResult>('kb/compileWorkspace', {
        workspaceId: ws.workspaceId,
        includeTests,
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

  // 2. Cold fallback: run Maven once to populate target/classes (and target/test-classes) + filtered resources
  const projectRoot = path.resolve(ws.projectRoot);
  if (ws.buildTool !== 'maven') {
    return true;
  }

  // Prefer KB Maven extension API so userSettingsFile, localRepository, activeProfiles, offline,
  // mavenHome, and kb.maven.javaHome are all respected consistently.
  const mavenExt = vscode.extensions.getExtension<KbMavenExtensionApi>('kb423.kb-maven');
  if (mavenExt) {
    try {
      const api = await mavenExt.activate();
      if (api && api.apiVersion >= 1 && typeof api.compileForHotReload === 'function') {
        const res = await vscode.window.withProgress(
          {
            location: vscode.ProgressLocation.Notification,
            title: `KB Java: Compiling ${mod?.name ?? path.basename(projectRoot)} (Maven)...`,
            cancellable: false,
          },
          () =>
            api.compileForHotReload!({
              projectRoot,
              moduleDirs: mod?.rootDir ? [mod.rootDir] : [],
              includeTests,
            })
        );
        if (res.success) {
          outputChannel.appendLine(
            `[KB Java] Cold Maven build succeeded (${includeTests ? 'test-compile' : 'compile'} in ${res.durationMs}ms).`
          );
          return true;
        }
        outputChannel.appendLine(`[KB Java] Cold Maven build failed (${res.durationMs}ms):`);
        for (const err of res.errors ?? []) {
          outputChannel.appendLine(`  ${err}`);
        }
        outputChannel.show(true);
        void vscode.window.showErrorMessage(
          `KB Java: Compilation failed (${res.errors?.[0] ?? 'see KB Maven output'}).`
        );
        return false;
      }
    } catch (err) {
      outputChannel.appendLine(
        `[KB Java] KB Maven compile API unavailable (${String(err)}), falling back to direct mvn...`
      );
    }
  }

  const mvnw = path.join(projectRoot, process.platform === 'win32' ? 'mvnw.cmd' : 'mvnw');
  const cmd = fs.existsSync(mvnw) ? mvnw : (process.platform === 'win32' ? 'mvn.cmd' : 'mvn');
  const goal = includeTests ? 'test-compile' : 'compile';
  const isSubModule = mod && mod.rootDir && path.resolve(mod.rootDir) !== projectRoot;
  const args =
    isSubModule && mod
      ? ['-pl', path.relative(projectRoot, path.resolve(mod.rootDir)).replace(/\\/g, '/'), '-am', goal, '-DskipTests']
      : [goal, '-DskipTests'];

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
        const child = spawnCrossPlatform(cmd, args, {
          cwd: projectRoot,
          env: buildEnv,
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

export async function activate(context: vscode.ExtensionContext): Promise<KbWorkspaceBusApi> {
  const outputChannel = vscode.window.createOutputChannel('KB Java & Kotlin');
  const serverOptions = createServerOptions(context, outputChannel);

  const jvmWatcher = vscode.workspace.createFileSystemWatcher('**/*.{java,kt,kts}');
  const clientOptions: LanguageClientOptions = {
    documentSelector: [
      { scheme: 'file', language: 'java' },
      { scheme: 'file', language: 'kotlin' },
      { scheme: 'untitled', language: 'java' },
      { scheme: 'untitled', language: 'kotlin' },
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

  const externalLibrariesProvider: ExternalLibrariesTreeProvider = new ExternalLibrariesTreeProvider(
    context.extensionPath,
    (params) => sendJavaServerRequest<ListJdkEntriesResponse>('kb/listJdkEntries', params),
    (): string | undefined => {
      const primary = externalLibrariesProvider.getActivePrimaryWorkspace();
      const scope = primary ? vscode.Uri.file(primary.projectRoot) : undefined;
      const candidates = [
        vscode.workspace.getConfiguration('kb.java', scope).get<string>('javaHome', '').trim(),
        primary?.buildTool === 'gradle'
          ? vscode.workspace.getConfiguration('kb.gradle', scope).get<string>('javaHome', '').trim()
          : primary?.buildTool === 'maven'
            ? vscode.workspace.getConfiguration('kb.maven', scope).get<string>('javaHome', '').trim()
            : '',
        vscode.workspace.getConfiguration('kb.gradle', scope).get<string>('javaHome', '').trim(),
        vscode.workspace.getConfiguration('kb.maven', scope).get<string>('javaHome', '').trim(),
        vscode.workspace.getConfiguration('kb.backend', scope).get<string>('javaHome', '').trim(),
        process.env.JAVA_HOME?.trim() ?? '',
      ];
      return candidates.find((c) => c.length > 0 && fs.existsSync(c));
    }
  );

  const javaProjectsProvider = new JavaProjectsTreeProvider(context.extensionPath);
  const javaProjectsTreeView = vscode.window.createTreeView('kbJavaProjects', {
    treeDataProvider: javaProjectsProvider,
    showCollapseAll: false,
  });

  const externalLibsTreeView = vscode.window.createTreeView('kbJavaExternalLibraries', {
    treeDataProvider: externalLibrariesProvider,
    showCollapseAll: false,
  });

  const syncExternalLibrariesState = (): void => {
    const all = Array.from(pendingWorkspaces.values());
    void vscode.commands.executeCommand('setContext', 'kb.java.hasProjects', all.length > 0);
    void vscode.commands.executeCommand('setContext', 'kb.java.hasMultipleProjects', all.length > 1);
    javaProjectsProvider.setWorkspaces(all);
    externalLibrariesProvider.setWorkspaces(all);
    if ('description' in javaProjectsTreeView) {
      javaProjectsTreeView.description = javaProjectsProvider.getViewDescription();
    }
    if ('description' in externalLibsTreeView) {
      externalLibsTreeView.description = externalLibrariesProvider.getViewDescription();
    }
  };

  context.subscriptions.push(
    javaProjectsProvider,
    externalLibrariesProvider,
    javaProjectsProvider.onDidChangeDescription((desc) => {
      if ('description' in javaProjectsTreeView) {
        javaProjectsTreeView.description = desc;
      }
    }),
    externalLibrariesProvider.onDidChangeDescription((desc) => {
      if ('description' in externalLibsTreeView) {
        externalLibsTreeView.description = desc;
      }
    })
  );

  let testExplorer: KbTestExplorerHandle | undefined;
  const pendingKey = (workspaceId: string, buildTool: string): string => `${buildTool}::${workspaceId}`;
  const workspaceBus = createWorkspaceBus(context, {
    onWorkspacePublished: (workspace) => {
      pendingWorkspaces.set(pendingKey(workspace.workspaceId, workspace.buildTool), workspace);
      updateStatusBar();
      syncExternalLibrariesState();
      testExplorer?.refresh();
      sendJavaServerNotification('kb/updateWorkspace', workspace);
    },
    onWorkspaceCleared: (workspaceId, source) => {
      if (source) {
        pendingWorkspaces.delete(pendingKey(workspaceId, source));
      } else {
        for (const [k, ws] of Array.from(pendingWorkspaces.entries())) {
          if (ws.workspaceId === workspaceId) {
            pendingWorkspaces.delete(k);
          }
        }
      }
      updateStatusBar();
      syncExternalLibrariesState();
      testExplorer?.refresh();
      const stillPresent = Array.from(pendingWorkspaces.values()).some(
        (ws) => ws.workspaceId === workspaceId
      );
      if (!stillPresent) {
        sendJavaServerNotification('kb/removeWorkspace', { workspaceId });
      }
    },
    sendJvmRequest: <R>(method: string, params?: unknown) => sendJavaServerRequest<R>(method, params),
    sendJvmNotification: (method: string, params?: unknown) => sendJavaServerNotification(method, params),
  });
  syncExternalLibrariesState();

  // Virtual document provider for JAR sources, JDK sources, Kotlin stdlib/deps, resources, and decompiled bytecode.
  const jarContentProvider: vscode.TextDocumentContentProvider = {
    async provideTextDocumentContent(uri: vscode.Uri): Promise<string> {
      if (uri.scheme === 'kb-jar') {
        const parsed = parseVirtualJarUri(uri);
        if (
          parsed?.kind === 'jar' &&
          parsed.jarPath &&
          !parsed.entryPath.endsWith('.class') &&
          !parsed.entryPath.endsWith('.java')
        ) {
          try {
            return readArchiveEntryText(parsed.jarPath, parsed.entryPath);
          } catch (err) {
            return `// Failed to read ${uri.toString()}\n// ${String(err)}`;
          }
        }
      }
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
  statusBarItem.command = 'kb.java.showStatusMenu';
  updateStatusBar();
  statusBarItem.show();

  const ensureVirtualJvmLanguage = (doc: vscode.TextDocument): void => {
    if (doc.uri.scheme === 'kb-class') {
      if (doc.languageId !== 'java') {
        void vscode.languages.setTextDocumentLanguage(doc, 'java');
      }
      return;
    }
    if (doc.uri.scheme === 'kb-jar') {
      if (
        (doc.uri.path.endsWith('.class') || doc.uri.path.endsWith('.java')) &&
        doc.languageId !== 'java'
      ) {
        void vscode.languages.setTextDocumentLanguage(doc, 'java');
      }
      return;
    }
    if (doc.uri.scheme === 'kb-kt-jar') {
      const sample = typeof doc.getText === 'function' ? doc.getText().slice(0, 800) : '';
      const looksKotlin =
        doc.uri.path.endsWith('.kt') ||
        /(?:^|\n)\s*(?:(?:public|internal|private|protected|open|final|abstract|sealed|data|inline|value|enum|annotation|expect|actual|suspend|tailrec|operator|infix|external)\s+)*(?:fun|val|var|object|typealias)\b/.test(
          sample
        ) ||
        sample.includes('// Kotlin metadata') ||
        sample.includes('/* compiled code */');
      const targetLang = looksKotlin ? 'kotlin' : 'java';
      if (doc.languageId !== targetLang) {
        void vscode.languages.setTextDocumentLanguage(doc, targetLang);
      }
    }
  };
  for (const doc of vscode.workspace.textDocuments) {
    ensureVirtualJvmLanguage(doc);
  }

  const hotCodeReplace = new HotCodeReplaceManager({
    outputChannel,
    isJavaBackendReady,
    sendJavaServerRequest,
    getWorkspaces: () => Array.from(pendingWorkspaces.values()),
    findWorkspaceAndModule,
    compileGradleForHotReload,
    compileMavenForHotReload,
  });
  hotCodeReplace.register(context);

  const debugConfigurationProvider: vscode.DebugConfigurationProvider = {
    async resolveDebugConfigurationWithSubstitutedVariables(
      _folder: vscode.WorkspaceFolder | undefined,
      config: vscode.DebugConfiguration
    ): Promise<vscode.DebugConfiguration | undefined> {
      if (config.request !== 'launch') {
        return config;
      }
      if (
        config.__gradleLaunchRequest ||
        config.__gradleTestRequest ||
        config.__gradleTaskDebugRequest ||
        config.__mavenTestRequest
      ) {
        const existingPlan = config.__gradleLaunchPlan as GradleMainLaunchPlan | undefined;
        if (!isLaunchPlanUsable(existingPlan, config.__planToken)) {
          await vscode.workspace.saveAll(false);
          let freshPlan: GradleMainLaunchPlan | undefined;
          if (config.__gradleLaunchRequest) {
            freshPlan = await prepareGradleMainLaunch(
              config.__gradleLaunchRequest as GradleMainLaunchRequest
            );
          } else if (config.__gradleTestRequest) {
            freshPlan = await prepareGradleTestLaunch(
              config.__gradleTestRequest as GradleTestLaunchRequest
            );
          } else if (config.__gradleTaskDebugRequest) {
            freshPlan = await prepareGradleTaskDebugLaunch(
              config.__gradleTaskDebugRequest as GradleTaskDebugRequest
            );
          } else if (config.__mavenTestRequest) {
            freshPlan = await prepareMavenTestLaunch(
              config.__mavenTestRequest as MavenTestLaunchRequest
            );
          }
          if (!freshPlan) {
            return undefined;
          }
          config.__gradleLaunchPlan = freshPlan;
          config.__planToken = nextLaunchPlanToken();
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

      if (shouldDelegateToGradle(ws)) {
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
        config.__planToken = nextLaunchPlanToken();
        config.__preparedAt = Date.now();
        config.console = plan.consoleMode;
        config.noDebug = plan.noDebug;
        return config;
      }

      // The Java DAP core expects strings, while launch.json also permits arrays.
      config.args = normalizeLaunchArguments(config.args);
      config.vmArgs = normalizeLaunchArguments(config.vmArgs);

      // Compile before EVERY launch AND EVERY Restart (Ctrl+Shift+F5)
      const isTestMain = isTestSourcePath(activeFsPath, mod);
      const globalBuild = vscode.workspace
        .getConfiguration('kb.java')
        .get<boolean>('run.buildBeforeLaunch', true);
      const shouldBuild = config.buildBeforeLaunch !== undefined ? Boolean(config.buildBeforeLaunch) : globalBuild;
      if (ws && shouldBuild) {
        const ok = await compileModuleBeforeLaunch(ws, mod, outputChannel, isTestMain);
        if (!ok) {
          return undefined;
        }
        config.__compiledAt = Date.now();
        config.__compileToken = nextCompileToken();
      } else if (!ws && activeFsPath && activeFsPath.endsWith('.java')) {
        const userCp = Array.isArray(config.__userClassPaths)
          ? (config.__userClassPaths as string[])
          : Array.isArray(config.classPaths)
            ? config.classPaths.filter((p): p is string => typeof p === 'string' && p.length > 0)
            : [];
        config.__userClassPaths = userCp;
        const referencedLibs = collectResolvedReferencedLibraries(
          vscode.Uri.file(activeFsPath),
          path.dirname(path.resolve(activeFsPath))
        );
        const preferredOutDir =
          typeof config.__standaloneOutputDir === 'string' && config.__standaloneOutputDir
            ? config.__standaloneOutputDir
            : resolveStandaloneOutputDir(activeFsPath);
        const compileExtraCp = mergeLaunchClassPaths(referencedLibs, userCp).filter(
          (p) => path.resolve(p) !== path.resolve(preferredOutDir)
        );
        if (shouldBuild) {
          const compiled = await compileStandaloneJavaBeforeLaunch(
            activeFsPath,
            preferredOutDir,
            compileExtraCp,
            outputChannel
          );
          if (!compiled.success) {
            return undefined;
          }
          config.__standaloneOutputDir = compiled.outputDir;
          config.__compiledAt = Date.now();
          config.__compileToken = nextCompileToken();
        } else {
          config.__standaloneOutputDir = preferredOutDir;
        }
        const outDir = config.__standaloneOutputDir as string;
        config.classPaths = mergeLaunchClassPaths(referencedLibs, userCp, [outDir]);
        if (!Array.isArray(config.sourcePaths) || config.sourcePaths.length === 0) {
          const sourceRoot = resolveStandaloneSourceRoot(activeFsPath, config.mainClass);
          const fileDir = path.dirname(path.resolve(activeFsPath));
          config.sourcePaths =
            path.resolve(sourceRoot) === fileDir ? [fileDir] : [sourceRoot, fileDir];
        }
        if (!config.cwd) {
          config.cwd = path.dirname(path.resolve(activeFsPath));
        }
      }

      if (ws) {
        const userCp = Array.isArray(config.__userClassPaths)
          ? (config.__userClassPaths as string[])
          : Array.isArray(config.classPaths)
            ? config.classPaths.filter((p): p is string => typeof p === 'string' && p.length > 0)
            : [];
        config.__userClassPaths = userCp;
        const autoCp = collectLaunchClassPaths(ws, mod, isTestMain);
        config.classPaths = mergeLaunchClassPaths(autoCp, userCp);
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
        const scopeUri = ws
          ? vscode.Uri.file(ws.projectRoot)
          : activeFsPath
            ? vscode.Uri.file(activeFsPath)
            : undefined;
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
      const gradleTestReq = session.configuration.__gradleTestRequest as
        | GradleTestLaunchRequest
        | undefined;
      const gradleTaskDebugReq = session.configuration.__gradleTaskDebugRequest as
        | GradleTaskDebugRequest
        | undefined;
      const mavenTestReq = session.configuration.__mavenTestRequest as
        | MavenTestLaunchRequest
        | undefined;
      let gradlePlan = session.configuration.__gradleLaunchPlan as
        | GradleMainLaunchPlan
        | undefined;
      const regeneratePlan = async (): Promise<GradleMainLaunchPlan | undefined> => {
        await vscode.workspace.saveAll(false);
        let freshPlan: GradleMainLaunchPlan | undefined;
        if (gradleReq) {
          freshPlan = await prepareGradleMainLaunch(gradleReq);
        } else if (gradleTestReq) {
          freshPlan = await prepareGradleTestLaunch(gradleTestReq);
        } else if (gradleTaskDebugReq) {
          freshPlan = await prepareGradleTaskDebugLaunch(gradleTaskDebugReq);
        } else if (mavenTestReq) {
          freshPlan = await prepareMavenTestLaunch(mavenTestReq);
        }
        if (!freshPlan) {
          return undefined;
        }
        session.configuration.__gradleLaunchPlan = freshPlan;
        session.configuration.__planToken = nextLaunchPlanToken();
        session.configuration.__preparedAt = Date.now();
        markLaunchPlanConsumed(session.configuration.__planToken);
        return freshPlan;
      };
      if (gradleReq || gradleTestReq || gradleTaskDebugReq || mavenTestReq) {
        const usable = isLaunchPlanUsable(gradlePlan, session.configuration.__planToken);
        if (!usable) {
          // Restart (Ctrl+Shift+F5) can invoke createDebugAdapterDescriptor directly without
          // re-running resolveDebugConfigurationWithSubstitutedVariables: save & regenerate plan
          // so every restart gets a fresh JDWP port and a fresh temporary init script.
          gradlePlan = await regeneratePlan();
          if (!gradlePlan) {
            return undefined;
          }
        } else {
          markLaunchPlanConsumed(session.configuration.__planToken);
        }
      }
      if (gradlePlan) {
        return new vscode.DebugAdapterInlineImplementation(
          new GradleLaunchSessionAdapter(
            session,
            gradlePlan,
            outputChannel,
            (fqn, fileName) => resolveWorkspaceSourcePath(pendingWorkspaces.values(), fqn, fileName),
            gradleReq || gradleTestReq || gradleTaskDebugReq || mavenTestReq
              ? regeneratePlan
              : undefined
          )
        );
      }

      // On Restart (Ctrl+Shift+F5) of a programmatic launch (e.g. CodeLens Run/Debug), VS Code may
      // call createDebugAdapterDescriptor directly without re-running resolveDebugConfiguration.
      // Use a one-time __compileToken so every Restart recompiles immediately (no 2.5s blind window).
      if (session.configuration.request === 'launch') {
        const compileFresh = isCompileTokenFresh(session.configuration.__compileToken);
        if (!compileFresh) {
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
            const isTestMain = isTestSourcePath(activeFsPath, mod);
            const ok = await compileModuleBeforeLaunch(ws, mod, outputChannel, isTestMain);
            if (!ok) {
              return undefined;
            }
            session.configuration.__compiledAt = Date.now();
            session.configuration.__compileToken = nextCompileToken();
          } else if (!ws && shouldBuild && activeFsPath && activeFsPath.endsWith('.java')) {
            const userCp = Array.isArray(session.configuration.__userClassPaths)
              ? (session.configuration.__userClassPaths as string[])
              : Array.isArray(session.configuration.classPaths)
                ? session.configuration.classPaths.filter(
                    (p: unknown): p is string => typeof p === 'string' && p.length > 0
                  )
                : [];
            const referencedLibs = collectResolvedReferencedLibraries(
              vscode.Uri.file(activeFsPath),
              path.dirname(path.resolve(activeFsPath))
            );
            const preferredOutDir =
              typeof session.configuration.__standaloneOutputDir === 'string' &&
              session.configuration.__standaloneOutputDir
                ? session.configuration.__standaloneOutputDir
                : resolveStandaloneOutputDir(activeFsPath);
            const compileExtraCp = mergeLaunchClassPaths(referencedLibs, userCp).filter(
              (p) => path.resolve(p) !== path.resolve(preferredOutDir)
            );
            const compiled = await compileStandaloneJavaBeforeLaunch(
              activeFsPath,
              preferredOutDir,
              compileExtraCp,
              outputChannel
            );
            if (!compiled.success) {
              return undefined;
            }
            session.configuration.__standaloneOutputDir = compiled.outputDir;
            session.configuration.classPaths = mergeLaunchClassPaths(referencedLibs, userCp, [
              compiled.outputDir,
            ]);
            session.configuration.__compiledAt = Date.now();
            session.configuration.__compileToken = nextCompileToken();
          }
        }
        markCompileTokenConsumed(session.configuration.__compileToken);
      }

      const port = await sendJavaServerRequest<number>('kb/startDebugSession');
      if (typeof port !== 'number') {
        void vscode.window.showErrorMessage('KB Java: failed to start debug adapter.');
        return undefined;
      }
      return new vscode.DebugAdapterServer(port, '127.0.0.1');
    },
  };

  const resolveKotlinMainClass = (fsPath: string): { mainClass: string; simpleClass: string } => {
    const sourceText = fs.existsSync(fsPath) ? fs.readFileSync(fsPath, 'utf8') : '';
    const pkgMatch = /^\s*package\s+([A-Za-z0-9_.]+)/m.exec(sourceText);
    const jvmNameMatch = /@file\s*:\s*JvmName\s*\(\s*"([^"]+)"\s*\)/.exec(sourceText);
    const baseName = path.basename(fsPath, path.extname(fsPath));
    const simpleClass = jvmNameMatch
      ? jvmNameMatch[1]
      : `${baseName.replace(/[^A-Za-z0-9_]/g, '_').replace(/^./, (c) => c.toUpperCase())}Kt`;
    const mainClass = pkgMatch ? `${pkgMatch[1]}.${simpleClass}` : simpleClass;
    return { mainClass, simpleClass };
  };

  context.subscriptions.push(
    javaProjectsTreeView,
    externalLibsTreeView,
    jvmWatcher.onDidCreate((uri) => javaProjectsProvider.refresh(uri.fsPath)),
    jvmWatcher.onDidDelete((uri) => javaProjectsProvider.refresh(uri.fsPath)),
    ...(typeof vscode.window.onDidChangeActiveTextEditor === 'function'
      ? [
          vscode.window.onDidChangeActiveTextEditor((editor) => {
            javaProjectsProvider.handleActiveEditorChanged(editor?.document.uri);
            externalLibrariesProvider.handleActiveEditorChanged(editor?.document.uri);
          }),
        ]
      : []),
    vscode.workspace.registerTextDocumentContentProvider('kb-jar', jarContentProvider),
    vscode.workspace.registerTextDocumentContentProvider('kb-class', jarContentProvider),
    vscode.workspace.registerTextDocumentContentProvider('kb-kt-jar', jarContentProvider),
    vscode.workspace.onDidOpenTextDocument(ensureVirtualJvmLanguage),
    vscode.workspace.onDidCreateFiles((event) => {
      void scaffoldNewJavaFiles(event.files);
    }),
    vscode.workspace.onDidSaveTextDocument((doc) => {
      void maybeAutoRenameFileForPublicClass(doc);
      if (doc.uri.scheme === 'file' && (doc.uri.fsPath.endsWith('.java') || doc.uri.fsPath.endsWith('.kt'))) {
        javaProjectsProvider.refresh(doc.uri.fsPath);
      }
      hotCodeReplace.onDidSaveDocument(doc);
    }),
    outputChannel,
    statusBarItem,
    jvmWatcher,
    vscode.commands.registerCommand('kb.java.recheckWorkspace', () => {
      sendJavaServerNotification('kb/recheckWorkspace');
    }),
    vscode.commands.registerCommand('kb.java.toggleInlayHintsMode', async () => {
      const cfg = vscode.workspace.getConfiguration('kb.java');
      const current = cfg.get<string>('inlayHints.parameterNames', 'literals');
      const next = current === 'all' ? 'literals' : 'all';
      const target = vscode.workspace.workspaceFolders && vscode.workspace.workspaceFolders.length > 0
        ? vscode.ConfigurationTarget.Workspace
        : vscode.ConfigurationTarget.Global;
      await cfg.update('inlayHints.parameterNames', next, target);
      void vscode.window.setStatusBarMessage(
        `KB Java: Parameter inlay hints set to "${next}"`,
        2500
      );
    }),
    vscode.commands.registerCommand('kb.java.showStatusMenu', async () => {
      const cfg = vscode.workspace.getConfiguration('kb.java');
      const currentHints = cfg.get<string>('inlayHints.parameterNames', 'literals');
      const nextHints = currentHints === 'all' ? 'literals' : 'all';
      const javaHome = cfg.get<string>('javaHome', '').trim();
      const picks: Array<vscode.QuickPickItem & { action: string }> = [
        {
          label: '$(refresh) Recheck Workspace Diagnostics',
          description: 'kb.java.recheckWorkspace',
          action: 'recheck',
        },
        {
          label: `$(lightbulb) Inlay Hints: ${currentHints} → ${nextHints}`,
          description: 'Switch parameter name hints between literals and all',
          action: 'toggleHints',
        },
        {
          label: '$(output) Show KB Java & Kotlin Output',
          description: 'Open backend and build log output channel',
          action: 'output',
        },
        {
          label: '$(settings-gear) Open KB Java Settings',
          description: javaHome ? `Project JDK: ${javaHome}` : 'Configure kb.java.javaHome, referencedLibraries, etc.',
          action: 'settings',
        },
      ];
      const chosen = await vscode.window.showQuickPick(picks, {
        placeHolder: clientReady ? 'KB Java & Kotlin is ready' : 'KB Java & Kotlin is starting...',
      });
      if (!chosen) {
        return;
      }
      if (chosen.action === 'recheck') {
        await vscode.commands.executeCommand('kb.java.recheckWorkspace');
      } else if (chosen.action === 'toggleHints') {
        await vscode.commands.executeCommand('kb.java.toggleInlayHintsMode');
      } else if (chosen.action === 'output') {
        outputChannel.show(true);
      } else if (chosen.action === 'settings') {
        await vscode.commands.executeCommand('workbench.action.openSettings', 'kb.java');
      }
    }),
    vscode.commands.registerCommand('kb.java.hotCodeReplace', async () => {
      await hotCodeReplace.triggerManual();
    }),
    vscode.commands.registerCommand('kb.java.openLibraryEntry', async (uri?: vscode.Uri) => {
      if (!uri) {
        return;
      }
      const doc = await vscode.workspace.openTextDocument(uri);
      ensureVirtualJvmLanguage(doc);
      await vscode.window.showTextDocument(doc, { preview: true });
    }),
    vscode.commands.registerCommand('kb.java.revealInJavaProjects', async (resource?: vscode.Uri) => {
      const targetUri =
        resource instanceof vscode.Uri
          ? resource
          : vscode.window.activeTextEditor?.document.uri;
      if (!targetUri || targetUri.scheme !== 'file') {
        return;
      }
      const node = javaProjectsProvider.resolveRevealTarget(targetUri);
      if (!node) {
        void vscode.window.showInformationMessage(
          `KB Java: could not locate ${path.basename(targetUri.fsPath)} in Java Projects.`
        );
        return;
      }
      await javaProjectsTreeView.reveal(node, {
        select: true,
        focus: true,
        expand: true,
      });
    }),
    vscode.commands.registerCommand('kb.java.refreshJavaProjects', () => {
      javaProjectsProvider.refresh();
    }),
    vscode.commands.registerCommand('kb.java.collapseJavaProjects', () => {
      void vscode.commands.executeCommand(
        'workbench.actions.treeView.kbJavaProjects.collapseAll'
      );
    }),
    vscode.commands.registerCommand('kb.java.revealInExternalLibraries', async (resource?: vscode.Uri) => {
      const targetUri =
        resource instanceof vscode.Uri
          ? resource
          : vscode.window.activeTextEditor?.document.uri;
      if (!targetUri) {
        void vscode.window.showInformationMessage('KB Java: open a dependency or JDK class first.');
        return;
      }
      const found = await externalLibrariesProvider.resolveRevealTarget(targetUri);
      if (!found) {
        void vscode.window.showInformationMessage(
          `KB Java: could not locate ${targetUri.path} in External Libraries.`
        );
        return;
      }
      if (found.switchedWorkspace) {
        void vscode.window.showInformationMessage(
          `External Libraries switched to ${path.basename(found.switchedWorkspace.projectRoot)}.`
        );
      }
      await externalLibsTreeView.reveal(found.node, {
        select: true,
        focus: true,
        expand: true,
      });
    }),
    vscode.commands.registerCommand('kb.java.switchDependencyProject', async () => {
      const all = Array.from(pendingWorkspaces.values());
      if (all.length === 0) {
        return;
      }
      const currentMode = externalLibrariesProvider.getSelectionMode();
      interface ProjectPickItem extends vscode.QuickPickItem {
        mode: string;
      }
      const items: ProjectPickItem[] = [
        {
          label: `${currentMode === 'auto' ? '$(check) ' : ''}Auto (Follow Active Editor)`,
          description: 'Switch automatically based on the currently focused file',
          mode: 'auto',
        },
        {
          label: `${currentMode === 'all' ? '$(check) ' : ''}All Projects (Merged)`,
          description: `Merge dependencies across all ${all.length} projects`,
          mode: 'all',
        },
        ...all.map((ws) => ({
          label: `${currentMode === ws.workspaceId ? '$(check) ' : ''}${path.basename(ws.projectRoot)}`,
          description: `${ws.buildTool} · ${ws.modules.length} module${ws.modules.length === 1 ? '' : 's'}`,
          detail: ws.projectRoot,
          mode: ws.workspaceId,
        })),
      ];
      const picked = await vscode.window.showQuickPick(items, {
        placeHolder: 'Select project for Java Projects & External Libraries',
      });
      if (picked) {
        javaProjectsProvider.setSelectionMode(picked.mode);
        externalLibrariesProvider.setSelectionMode(picked.mode);
      }
    }),
    vscode.commands.registerCommand('kb.java.refreshExternalLibraries', () => {
      externalLibrariesProvider.refresh();
    }),
    vscode.commands.registerCommand('kb.java.collapseExternalLibraries', () => {
      void vscode.commands.executeCommand(
        'workbench.actions.treeView.kbJavaExternalLibraries.collapseAll'
      );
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
      const virtualUri = vscode.Uri.from({ scheme: 'kb-class', path: target.path });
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

      if (shouldDelegateToGradle(ws)) {
        await delegateMainLaunchToGradle({
          projectRoot: ws!.projectRoot,
          moduleRootDir: mod?.rootDir ?? ws!.projectRoot,
          projectName: mod?.name,
          mainClass,
          isTestSource: isTestSourcePath(fsPath, mod),
          cwd: mod?.rootDir ?? ws!.projectRoot,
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
          noDebug: true,
          mainClass,
          projectName: mod?.name,
          cwd: mod?.rootDir ?? ws?.projectRoot ?? path.dirname(fsPath),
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

      if (shouldDelegateToGradle(ws)) {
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
    vscode.commands.registerCommand(
      'kb.java.runTest',
      async (fileUri: string, testClass: string, testMethod?: string) => {
        const fsPath = vscode.Uri.parse(fileUri).fsPath;
        const { ws, mod } = findWorkspaceAndModule(fsPath, undefined, testClass);
        if (!ws) {
          void vscode.window.showWarningMessage(
            `KB Java: Running JUnit tests requires a synced Maven or Gradle project (${path.basename(fsPath)}).`
          );
          return;
        }
        await delegateTestLaunch(ws, mod, testClass, testMethod, true);
      }
    ),
    vscode.commands.registerCommand(
      'kb.java.debugTest',
      async (fileUri: string, testClass: string, testMethod?: string) => {
        const fsPath = vscode.Uri.parse(fileUri).fsPath;
        const { ws, mod } = findWorkspaceAndModule(fsPath, undefined, testClass);
        if (!ws) {
          void vscode.window.showWarningMessage(
            `KB Java: Debugging JUnit tests requires a synced Maven or Gradle project (${path.basename(fsPath)}).`
          );
          return;
        }
        await delegateTestLaunch(ws, mod, testClass, testMethod, false);
      }
    ),
    vscode.commands.registerCommand('kb.kotlin.runMain', async (fileUri: string) => {
      const targetUri = vscode.Uri.parse(fileUri);
      const fsPath = targetUri.fsPath;
      const { mainClass, simpleClass } = resolveKotlinMainClass(fsPath);
      const consoleMode = vscode.workspace
        .getConfiguration('kb.java')
        .get<string>('run.console', 'internalConsole');

      // If this .kt file belongs to a synced workspace module, launch via the project launch pipeline
      const owningWs = Array.from(pendingWorkspaces.values()).find((ws) => {
        const normRoot = path.resolve(ws.projectRoot);
        const normFile = path.resolve(fsPath);
        return normFile === normRoot || normFile.startsWith(normRoot + path.sep);
      });
      if (owningWs) {
        const { mod } = findWorkspaceAndModule(fsPath, undefined, mainClass);
        if (shouldDelegateToGradle(owningWs)) {
          await delegateMainLaunchToGradle({
            projectRoot: owningWs.projectRoot,
            moduleRootDir: mod?.rootDir ?? owningWs.projectRoot,
            projectName: mod?.name,
            mainClass,
            isTestSource: isTestSourcePath(fsPath, mod),
            cwd: mod?.rootDir ?? owningWs.projectRoot,
            console: consoleMode,
            noDebug: true,
            name: `Run ${simpleClass} (Gradle)`,
          });
          return;
        }
        const folder = vscode.workspace.getWorkspaceFolder(targetUri);
        const launched = await vscode.debug.startDebugging(
          folder,
          {
            type: JAVA_DEBUG_TYPE,
            request: 'launch',
            noDebug: true,
            name: `Run ${simpleClass}`,
            mainClass,
            projectName: mod?.name,
            cwd: mod?.rootDir ?? owningWs.projectRoot,
            console: consoleMode,
            __fileUri: fileUri,
          },
          { noDebug: true }
        );
        if (launched) {
          return;
        }
      }

      // Standalone .kt fallback: save dirty buffers, respect kb.java.javaHome, and invoke kotlinc & java safely
      await vscode.workspace.saveAll(false);
      clearOutputIfConfigured(outputChannel);
      outputChannel.show(true);
      outputChannel.appendLine(`\n[KB Kotlin] Compiling & running standalone ${fsPath}...`);
      const tmpJar = path.join(os.tmpdir(), `kb_kt_run_${process.pid}_${Date.now()}.jar`);
      const cleanupTmpJar = (): void => {
        try {
          if (fs.existsSync(tmpJar)) {
            fs.unlinkSync(tmpJar);
          }
        } catch {
          // ignore cleanup errors
        }
      };
      const kotlinJavaHome = resolveKbJavaHome(targetUri);
      const kotlinChildEnv = buildJavaChildEnv(kotlinJavaHome);
      const kotlincCmd = process.platform === 'win32' ? 'kotlinc.bat' : 'kotlinc';
      const defaultJavaCmd = process.platform === 'win32' ? 'java.exe' : 'java';
      const configuredJavaCmd = kotlinJavaHome
        ? path.join(kotlinJavaHome, 'bin', defaultJavaCmd)
        : '';
      const javaCmd = configuredJavaCmd && fs.existsSync(configuredJavaCmd)
        ? configuredJavaCmd
        : defaultJavaCmd;
      let compiler: cp.ChildProcess;
      try {
        compiler = spawnCrossPlatform(kotlincCmd, [fsPath, '-include-runtime', '-d', tmpJar], {
          cwd: path.dirname(fsPath),
          env: kotlinChildEnv,
        });
      } catch (err) {
        cleanupTmpJar();
        outputChannel.appendLine(`\n[KB Kotlin] Failed to start ${kotlincCmd}: ${String(err)}`);
        return;
      }
      compiler.stdout?.on('data', (c: Buffer) => outputChannel.append(c.toString('utf8')));
      compiler.stderr?.on('data', (c: Buffer) => outputChannel.append(c.toString('utf8')));
      compiler.on('error', (err) => {
        cleanupTmpJar();
        outputChannel.appendLine(`\n[KB Kotlin] Failed to start ${kotlincCmd}: ${err.message}`);
      });
      compiler.on('close', (compileCode) => {
        if (compileCode !== 0) {
          cleanupTmpJar();
          outputChannel.appendLine(`\n[KB Kotlin] Compilation failed with code ${compileCode}`);
          return;
        }
        let runner: cp.ChildProcess;
        try {
          runner = spawnCrossPlatform(javaCmd, ['-jar', tmpJar], {
            cwd: path.dirname(fsPath),
            env: kotlinChildEnv,
          });
        } catch (err) {
          cleanupTmpJar();
          outputChannel.appendLine(`\n[KB Kotlin] Failed to start ${javaCmd}: ${String(err)}`);
          return;
        }
        runner.stdout?.on('data', (c: Buffer) => outputChannel.append(c.toString('utf8')));
        runner.stderr?.on('data', (c: Buffer) => outputChannel.append(c.toString('utf8')));
        runner.on('error', (err) => {
          cleanupTmpJar();
          outputChannel.appendLine(`\n[KB Kotlin] Failed to start java: ${err.message}`);
        });
        runner.on('close', (code, signal) => {
          cleanupTmpJar();
          outputChannel.appendLine(
            `\n[KB Kotlin] Finished${code !== null ? ` with code ${code}` : ''}${signal ? ` (signal ${signal})` : ''}`
          );
        });
      });
    }),
    vscode.commands.registerCommand('kb.kotlin.debugMain', async (fileUri: string) => {
      const targetUri = vscode.Uri.parse(fileUri);
      const fsPath = targetUri.fsPath;
      const { mainClass, simpleClass } = resolveKotlinMainClass(fsPath);
      const { ws, mod } = findWorkspaceAndModule(fsPath, undefined, mainClass);
      const folder = vscode.workspace.getWorkspaceFolder(targetUri);
      const consoleMode = vscode.workspace
        .getConfiguration('kb.java')
        .get<string>('run.console', 'internalConsole');

      if (shouldDelegateToGradle(ws)) {
        await delegateMainLaunchToGradle({
          projectRoot: ws!.projectRoot,
          moduleRootDir: mod?.rootDir ?? ws!.projectRoot,
          projectName: mod?.name,
          mainClass,
          isTestSource: isTestSourcePath(fsPath, mod),
          cwd: mod?.rootDir ?? ws!.projectRoot,
          console: consoleMode,
          noDebug: false,
          name: `Debug ${simpleClass} (Gradle)`,
        });
        return;
      }

      if (!ws) {
        const action = await vscode.window.showWarningMessage(
          `KB Kotlin: Direct debugging is not supported for standalone .kt files (${path.basename(fsPath)}). Use a Gradle project for Kotlin debugging, or run this file without debugging.`,
          'Run Without Debugging'
        );
        if (action === 'Run Without Debugging') {
          await vscode.commands.executeCommand('kb.kotlin.runMain', fileUri);
        }
        return;
      }

      await vscode.debug.startDebugging(folder, {
        type: JAVA_DEBUG_TYPE,
        request: 'launch',
        name: `Debug ${simpleClass}`,
        mainClass,
        projectName: mod?.name,
        cwd: mod?.rootDir ?? ws?.projectRoot ?? path.dirname(fsPath),
        console: consoleMode,
        __fileUri: fileUri,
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
            referencedLibraries: collectResolvedReferencedLibraries(),
            inlayHints: {
              parameterNames: javaCfg.get<string>('inlayHints.parameterNames', 'literals'),
            },
            format: {
              style: fmtCfg.get<string>('style', 'idea'),
              formatJavadoc: fmtCfg.get<boolean>('formatJavadoc', true),
              fixImports: fmtCfg.get<boolean>('fixImports', true),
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
      if (
        e.affectsConfiguration('kb.java.format') ||
        e.affectsConfiguration('kb.java.javaHome') ||
        e.affectsConfiguration('kb.java.referencedLibraries') ||
        e.affectsConfiguration('kb.java.inlayHints.parameterNames')
      ) {
        pushServerConfiguration();
      }
    })
  );

  const syncServerState = (): void => {
    clientReady = true;
    updateStatusBar();
    pushServerConfiguration();
    for (const workspace of pendingWorkspaces.values()) {
      sendJavaServerNotification('kb/updateWorkspace', workspace);
    }
  };

  let hasStartedOnce = false;
  if (typeof client.onDidChangeState === 'function') {
    context.subscriptions.push(
      client.onDidChangeState((event) => {
        if (event.newState === 2 /* State.Running */) {
          if (hasStartedOnce) {
            syncServerState();
          }
        } else if (event.newState === 1 /* State.Stopped */) {
          clientReady = false;
          updateStatusBar();
        }
      })
    );
  }

  testExplorer = registerKbTestExplorer(context, {
    getWorkspaces: () => Array.from(pendingWorkspaces.values()),
    runTest: async (fileUri, testClass, testMethod, noDebug = true) => {
      const cmd = noDebug ? 'kb.java.runTest' : 'kb.java.debugTest';
      await vscode.commands.executeCommand(cmd, fileUri, testClass, testMethod);
    },
  });

  registerKbTerminalLinkProvider(context, {
    getWorkspaces: () => Array.from(pendingWorkspaces.values()),
    resolveTypeLocation: async (fqn, fileName, jarFileName) =>
      sendJavaServerRequest<{ uri?: string; name?: string }>('kb/resolveTypeLocation', {
        fqn,
        fileName,
        ...(jarFileName ? { jarFileName } : {}),
      }),
    revealJar: async (jarFileName) => {
      const found = await externalLibrariesProvider.resolveRevealJarByFileName(jarFileName);
      if (!found) {
        return false;
      }
      if (found.switchedWorkspace) {
        void vscode.window.showInformationMessage(
          `External Libraries switched to ${path.basename(found.switchedWorkspace.projectRoot)}.`
        );
      }
      await externalLibsTreeView.reveal(found.node, {
        select: true,
        focus: true,
        expand: true,
      });
      return true;
    },
  });

  await client.start();
  hasStartedOnce = true;
  syncServerState();

  return workspaceBus;
}

export async function deactivate(): Promise<void> {
  clientReady = false;
  if (client) {
    await client.stop();
    client = undefined;
  }
}

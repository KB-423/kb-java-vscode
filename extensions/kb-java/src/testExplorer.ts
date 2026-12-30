import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import type { ModuleInfo, WorkspaceContext } from './api';

export interface TestExplorerDeps {
  getWorkspaces: () => WorkspaceContext[];
  runTest: (fileUri: string, testClass: string, testMethod?: string, noDebug?: boolean) => Promise<void>;
}

interface ParsedTestItemMeta {
  kind: 'module' | 'class' | 'method';
  fileUri?: string;
  testClass?: string;
  testMethod?: string;
}

const TEST_EXTENSIONS = ['.java', '.kt'];
const JAVA_TEST_METHOD_RE = /@(?:Test|ParameterizedTest|RepeatedTest)\b[\s\S]{0,160}?\bvoid\s+([A-Za-z_][A-Za-z0-9_]*)\s*\(/g;
const KT_TEST_METHOD_RE = /@(?:Test|ParameterizedTest|RepeatedTest)\b[\s\S]{0,160}?\bfun\s+(?:`([^`]+)`|([A-Za-z_][A-Za-z0-9_]*))\s*\(/g;
const PACKAGE_RE = /^\s*package\s+([A-Za-z0-9_.]+)/m;
const CLASS_NAME_RE = /^\s*(?:public\s+|internal\s+|open\s+|abstract\s+)*(?:class|object)\s+([A-Za-z_][A-Za-z0-9_]*)/m;

function scanTestFiles(dir: string, out: string[]): void {
  if (!fs.existsSync(dir)) {
    return;
  }
  let entries: fs.Dirent[];
  try {
    entries = fs.readdirSync(dir, { withFileTypes: true });
  } catch {
    return;
  }
  for (const entry of entries) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      scanTestFiles(full, out);
    } else if (entry.isFile() && TEST_EXTENSIONS.some((ext) => entry.name.endsWith(ext))) {
      out.push(full);
    }
  }
}

function parseTestMethods(content: string, isKotlin: boolean): string[] {
  const methods: string[] = [];
  const seen = new Set<string>();
  const re = isKotlin ? new RegExp(KT_TEST_METHOD_RE.source, 'g') : new RegExp(JAVA_TEST_METHOD_RE.source, 'g');
  let match: RegExpExecArray | null;
  while ((match = re.exec(content)) !== null) {
    const name = isKotlin ? (match[1] ?? match[2]) : match[1];
    if (name && !seen.has(name)) {
      seen.add(name);
      methods.push(name);
    }
  }
  return methods;
}

function parseTestClassFqn(filePath: string, content: string): string {
  const pkg = PACKAGE_RE.exec(content)?.[1] ?? '';
  const cls = CLASS_NAME_RE.exec(content)?.[1] ?? path.basename(filePath, path.extname(filePath));
  return pkg ? `${pkg}.${cls}` : cls;
}

export interface KbTestExplorerHandle extends vscode.Disposable {
  refresh: () => void;
}

export function registerKbTestExplorer(
  context: vscode.ExtensionContext,
  deps: TestExplorerDeps
): KbTestExplorerHandle | undefined {
  if (typeof vscode.tests?.createTestController !== 'function') {
    return undefined;
  }

  const controller = vscode.tests.createTestController('kb-java-tests', 'KB Java & Kotlin Tests');
  const metadata = new WeakMap<vscode.TestItem, ParsedTestItemMeta>();

  const populateModuleTests = (mod: ModuleInfo, modItem: vscode.TestItem): void => {
    const testRoots = mod.testSourceRoots ?? [];
    const files: string[] = [];
    for (const root of testRoots) {
      scanTestFiles(root, files);
    }
    files.sort();
    for (const filePath of files) {
      let content: string;
      try {
        content = fs.readFileSync(filePath, 'utf8');
      } catch {
        continue;
      }
      const isKotlin = filePath.endsWith('.kt');
      const methods = parseTestMethods(content, isKotlin);
      if (methods.length === 0) {
        continue;
      }
      const fqn = parseTestClassFqn(filePath, content);
      const uri = vscode.Uri.file(filePath);
      const classId = `class:${fqn}:${filePath}`;
      const classItem = controller.createTestItem(classId, fqn.split('.').pop() ?? fqn, uri);
      classItem.description = fqn;
      metadata.set(classItem, { kind: 'class', fileUri: uri.toString(), testClass: fqn });
      for (const methodName of methods) {
        const methodId = `method:${fqn}#${methodName}:${filePath}`;
        const methodItem = controller.createTestItem(methodId, methodName, uri);
        metadata.set(methodItem, {
          kind: 'method',
          fileUri: uri.toString(),
          testClass: fqn,
          testMethod: methodName,
        });
        classItem.children.add(methodItem);
      }
      modItem.children.add(classItem);
    }
  };

  const refreshAll = (): void => {
    controller.items.replace([]);
    for (const ws of deps.getWorkspaces()) {
      for (const mod of ws.modules) {
        if (!mod.testSourceRoots || mod.testSourceRoots.length === 0) {
          continue;
        }
        const modId = `module:${ws.workspaceId}:${mod.name}`;
        const modItem = controller.createTestItem(
          modId,
          mod.name,
          mod.rootDir ? vscode.Uri.file(mod.rootDir) : undefined
        );
        metadata.set(modItem, { kind: 'module' });
        populateModuleTests(mod, modItem);
        if (modItem.children.size > 0) {
          controller.items.add(modItem);
        }
      }
    }
  };

  controller.refreshHandler = async () => {
    refreshAll();
  };

  const collectLeafItems = (items: readonly vscode.TestItem[]): vscode.TestItem[] => {
    const out: vscode.TestItem[] = [];
    for (const item of items) {
      const meta = metadata.get(item);
      if (!meta) {
        continue;
      }
      if (meta.kind === 'class' || meta.kind === 'method') {
        out.push(item);
      } else {
        item.children.forEach((child) => {
          out.push(child);
        });
      }
    }
    return out;
  };

  const createRunHandler = (noDebug: boolean) => {
    return async (request: vscode.TestRunRequest, token: vscode.CancellationToken): Promise<void> => {
      const run = controller.createTestRun(request);
      const targets: vscode.TestItem[] = [];
      if (request.include && request.include.length > 0) {
        targets.push(...collectLeafItems(request.include));
      } else {
        controller.items.forEach((modItem) => {
          modItem.children.forEach((classItem) => {
            targets.push(classItem);
          });
        });
      }

      for (const item of targets) {
        if (token.isCancellationRequested) {
          break;
        }
        const meta = metadata.get(item);
        if (!meta?.fileUri || !meta.testClass) {
          continue;
        }
        run.started(item);
        try {
          await deps.runTest(meta.fileUri, meta.testClass, meta.testMethod, noDebug);
          run.passed(item);
        } catch (err) {
          run.errored(item, new vscode.TestMessage(String(err)));
        }
      }
      run.end();
    };
  };

  controller.createRunProfile('Run', vscode.TestRunProfileKind.Run, createRunHandler(true), true);
  controller.createRunProfile('Debug', vscode.TestRunProfileKind.Debug, createRunHandler(false), true);

  const isInTestSourceRoots = (fsPath: string): boolean => {
    const norm = path.resolve(fsPath);
    for (const ws of deps.getWorkspaces()) {
      for (const mod of ws.modules) {
        for (const root of mod.testSourceRoots ?? []) {
          const normRoot = path.resolve(root);
          if (norm === normRoot || norm.startsWith(normRoot + path.sep)) {
            return true;
          }
        }
      }
    }
    return false;
  };

  const saveSub = vscode.workspace.onDidSaveTextDocument((doc) => {
    if (
      doc.uri.scheme === 'file' &&
      TEST_EXTENSIONS.some((ext) => doc.uri.fsPath.endsWith(ext)) &&
      isInTestSourceRoots(doc.uri.fsPath)
    ) {
      refreshAll();
    }
  });

  refreshAll();
  const handle: KbTestExplorerHandle = {
    refresh: refreshAll,
    dispose: () => {
      saveSub.dispose();
      controller.dispose();
    },
  };
  context.subscriptions.push(handle);
  return handle;
}

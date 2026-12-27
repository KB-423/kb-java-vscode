import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import type { ModuleInfo, WorkspaceContext } from '@kb-lang/workspace-protocol';
import type { ProjectSelectionMode } from './externalLibrariesProvider';

export type SourceIconKind =
  | 'class'
  | 'abstractClass'
  | 'interface'
  | 'enum'
  | 'annotation'
  | 'record'
  | 'java'
  | 'classKotlin'
  | 'abstractClassKotlin'
  | 'interfaceKotlin'
  | 'enumKotlin'
  | 'annotationKotlin'
  | 'objectKotlin'
  | 'kotlin'
  | 'kotlinScript'
  | 'kotlinGradleScript'
  | 'xml'
  | 'json'
  | 'yaml'
  | 'properties'
  | 'text';

export type SourceRootKind = 'main' | 'test' | 'resources';

export type JavaProjectNode =
  | {
      kind: 'module';
      id: string;
      label: string;
      workspace: WorkspaceContext;
      module: ModuleInfo;
      parent?: undefined;
    }
  | {
      kind: 'sourceRoot';
      id: string;
      label: string;
      rootDir: string;
      rootKind: SourceRootKind;
      parent: JavaProjectNode;
    }
  | {
      kind: 'dir';
      id: string;
      label: string;
      dirPath: string;
      isPackage: boolean;
      rootKind: SourceRootKind;
      parent: JavaProjectNode;
    }
  | {
      kind: 'file';
      id: string;
      label: string;
      filePath: string;
      iconKind: SourceIconKind;
      parent: JavaProjectNode;
    };

const JAVA_IDENT_RE = /^[A-Za-z_$][A-Za-z0-9_$]*$/;
const MAX_SCAN_BYTES = 32 * 1024;
const MAX_ICON_CACHE = 4096;

interface CachedIconEntry {
  mtimeMs: number;
  kind: SourceIconKind;
}

const sourceIconCache = new Map<string, CachedIconEntry>();

function normalizePathKey(p: string): string {
  const resolved = path.resolve(p);
  return process.platform === 'win32' ? resolved.toLowerCase() : resolved;
}

function stripCommentsAndStrings(source: string): string {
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
      let blockDepth = 1; // Kotlin supports nested /* /* */ */
      while (i < n && blockDepth > 0) {
        if (source[i] === '/' && i + 1 < n && source[i + 1] === '*') {
          blockDepth++;
          out += '  ';
          i += 2;
        } else if (source[i] === '*' && i + 1 < n && source[i + 1] === '/') {
          blockDepth--;
          out += '  ';
          i += 2;
        } else {
          out += source[i] === '\n' ? '\n' : ' ';
          i++;
        }
      }
      continue;
    }
    if (c === '"' && i + 2 < n && source[i + 1] === '"' && source[i + 2] === '"') {
      out += '   ';
      i += 3;
      while (i < n) {
        if (source[i] === '"' && i + 2 < n && source[i + 1] === '"' && source[i + 2] === '"') {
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

function extractTopLevelText(source: string): string {
  const cleaned = stripCommentsAndStrings(source);
  let braceDepth = 0;
  let parenDepth = 0;
  let out = '';
  for (let i = 0; i < cleaned.length; i++) {
    const ch = cleaned[i];
    if (ch === '{') {
      if (braceDepth === 0 && parenDepth === 0) out += ' { ';
      braceDepth++;
    } else if (ch === '}') {
      braceDepth = Math.max(0, braceDepth - 1);
    } else if (ch === '(') {
      if (braceDepth === 0 && parenDepth === 0) out += ' ';
      parenDepth++;
    } else if (ch === ')') {
      parenDepth = Math.max(0, parenDepth - 1);
    } else if (braceDepth === 0 && parenDepth === 0) {
      out += ch;
    }
  }
  return out;
}

export function classifyJavaSource(source: string, fileStem: string): SourceIconKind {
  if (fileStem === 'package-info' || fileStem === 'module-info') {
    return 'java';
  }
  const top = extractTopLevelText(source);
  const re =
    /\b((?:(?:public|protected|private|abstract|final|static|sealed|non-sealed|strictfp)\s+)*)(@interface|interface|enum|record|class)\s+([A-Za-z_$][A-Za-z0-9_$]*)\b/g;
  const decls: Array<{ kind: SourceIconKind; name: string }> = [];
  let m: RegExpExecArray | null;
  while ((m = re.exec(top)) !== null) {
    const mods = m[1] || '';
    const kw = m[2];
    const name = m[3];
    let kind: SourceIconKind = 'class';
    if (kw === '@interface') kind = 'annotation';
    else if (kw === 'interface') kind = 'interface';
    else if (kw === 'enum') kind = 'enum';
    else if (kw === 'record') kind = 'record';
    else if (/\babstract\b/.test(mods)) kind = 'abstractClass';
    decls.push({ kind, name });
  }
  if (decls.length === 0) {
    return 'java';
  }
  const matching = decls.find((d) => d.name === fileStem);
  if (matching) {
    return matching.kind;
  }
  return decls.length === 1 ? decls[0].kind : 'java';
}

export function classifyKotlinSource(source: string, fileStem: string): SourceIconKind {
  const top = extractTopLevelText(source);
  const typeRe =
    /\b((?:(?:public|private|internal|protected|open|final|abstract|sealed|data|value|inline|inner|expect|actual|external|fun|enum|annotation)\s+)*)(interface|object|class)\s+([A-Za-z_][A-Za-z0-9_]*)\b/g;
  const decls: Array<{ kind: SourceIconKind; name: string }> = [];
  let m: RegExpExecArray | null;
  while ((m = typeRe.exec(top)) !== null) {
    const mods = m[1] || '';
    const kw = m[2];
    const name = m[3];
    let kind: SourceIconKind = 'classKotlin';
    if (kw === 'interface') {
      kind = 'interfaceKotlin';
    } else if (kw === 'object') {
      kind = 'objectKotlin';
    } else if (/\bannotation\b/.test(mods)) {
      kind = 'annotationKotlin';
    } else if (/\benum\b/.test(mods)) {
      kind = 'enumKotlin';
    } else if (/\babstract\b|\bsealed\b/.test(mods)) {
      kind = 'abstractClassKotlin';
    }
    decls.push({ kind, name });
  }

  // If file has top-level functions/properties alongside types, or multiple top-level types, IDEA shows kotlin.svg.
  const hasTopLevelMembers = /\b(?:fun|val|var|typealias)\s+[A-Za-z_<]/.test(
    top.replace(/\bfun\s+interface\b/g, 'interface')
  );
  if (decls.length === 1 && !hasTopLevelMembers) {
    return decls[0].kind;
  }
  return 'kotlin';
}

export function classifySourceFile(filePath: string): SourceIconKind {
  const lower = filePath.toLowerCase();
  if (lower.endsWith('.gradle.kts')) return 'kotlinGradleScript';
  if (lower.endsWith('.kts')) return 'kotlinScript';
  if (lower.endsWith('.xml')) return 'xml';
  if (lower.endsWith('.json')) return 'json';
  if (lower.endsWith('.yml') || lower.endsWith('.yaml')) return 'yaml';
  if (lower.endsWith('.properties')) return 'properties';
  if (!lower.endsWith('.java') && !lower.endsWith('.kt')) return 'text';

  try {
    const resolved = path.resolve(filePath);
    const stat = fs.statSync(resolved);
    const key = normalizePathKey(resolved);
    const cached = sourceIconCache.get(key);
    if (cached && cached.mtimeMs === stat.mtimeMs) {
      return cached.kind;
    }
    const fd = fs.openSync(resolved, 'r');
    let text = '';
    try {
      const len = Math.min(stat.size, MAX_SCAN_BYTES);
      const buf = Buffer.allocUnsafe(len);
      const read = fs.readSync(fd, buf, 0, len, 0);
      text = buf.toString('utf8', 0, read);
    } finally {
      fs.closeSync(fd);
    }
    const stem = path.basename(resolved, path.extname(resolved));
    const kind = lower.endsWith('.java')
      ? classifyJavaSource(text, stem)
      : classifyKotlinSource(text, stem);

    if (sourceIconCache.size >= MAX_ICON_CACHE) {
      const oldest = sourceIconCache.keys().next().value;
      if (oldest !== undefined) sourceIconCache.delete(oldest);
    }
    sourceIconCache.set(key, { mtimeMs: stat.mtimeMs, kind });
    return kind;
  } catch {
    return lower.endsWith('.java') ? 'java' : 'kotlin';
  }
}

export async function classifySourceFileAsync(filePath: string): Promise<SourceIconKind> {
  const lower = filePath.toLowerCase();
  if (lower.endsWith('.gradle.kts')) return 'kotlinGradleScript';
  if (lower.endsWith('.kts')) return 'kotlinScript';
  if (lower.endsWith('.xml')) return 'xml';
  if (lower.endsWith('.json')) return 'json';
  if (lower.endsWith('.yml') || lower.endsWith('.yaml')) return 'yaml';
  if (lower.endsWith('.properties')) return 'properties';
  if (!lower.endsWith('.java') && !lower.endsWith('.kt')) return 'text';

  try {
    const resolved = path.resolve(filePath);
    const stat = await fs.promises.stat(resolved);
    const key = normalizePathKey(resolved);
    const cached = sourceIconCache.get(key);
    if (cached && cached.mtimeMs === stat.mtimeMs) {
      return cached.kind;
    }
    const handle = await fs.promises.open(resolved, 'r');
    let text = '';
    try {
      const len = Math.min(stat.size, MAX_SCAN_BYTES);
      const buf = Buffer.allocUnsafe(len);
      const { bytesRead } = await handle.read(buf, 0, len, 0);
      text = buf.toString('utf8', 0, bytesRead);
    } finally {
      await handle.close();
    }
    const stem = path.basename(resolved, path.extname(resolved));
    const kind = lower.endsWith('.java')
      ? classifyJavaSource(text, stem)
      : classifyKotlinSource(text, stem);

    if (sourceIconCache.size >= MAX_ICON_CACHE) {
      const oldest = sourceIconCache.keys().next().value;
      if (oldest !== undefined) sourceIconCache.delete(oldest);
    }
    sourceIconCache.set(key, { mtimeMs: stat.mtimeMs, kind });
    return kind;
  } catch {
    return lower.endsWith('.java') ? 'java' : 'kotlin';
  }
}

async function readDirEntriesSafeAsync(dirPath: string): Promise<fs.Dirent[]> {
  try {
    const list = await fs.promises.readdir(dirPath, { withFileTypes: true });
    return list.filter((d) => !d.name.startsWith('.'));
  } catch {
    return [];
  }
}

export function invalidateSourceIconCache(filePath?: string): void {
  if (!filePath) {
    sourceIconCache.clear();
    return;
  }
  sourceIconCache.delete(normalizePathKey(filePath));
}

function readDirEntriesSafe(dirPath: string): fs.Dirent[] {
  try {
    return fs
      .readdirSync(dirPath, { withFileTypes: true })
      .filter((d) => !d.name.startsWith('.'));
  } catch {
    return [];
  }
}

export class JavaProjectsTreeProvider implements vscode.TreeDataProvider<JavaProjectNode> {
  private readonly onDidChangeTreeDataEmitter = new vscode.EventEmitter<JavaProjectNode | undefined>();
  readonly onDidChangeTreeData = this.onDidChangeTreeDataEmitter.event;

  private readonly onDidChangeDescriptionEmitter = new vscode.EventEmitter<string>();
  readonly onDidChangeDescription = this.onDidChangeDescriptionEmitter.event;

  private workspaces: WorkspaceContext[] = [];
  private selectionMode: ProjectSelectionMode = 'auto';
  private autoWorkspaceId?: string;

  private rootNodesCache: JavaProjectNode[] | undefined;
  private readonly childrenCache = new Map<string, JavaProjectNode[]>();

  constructor(private readonly extensionPath?: string) {}

  private customIcon(name: string, fallback: vscode.ThemeIcon): vscode.TreeItem['iconPath'] {
    if (!this.extensionPath) {
      return fallback;
    }
    return {
      light: vscode.Uri.file(
        path.join(this.extensionPath, 'resources', 'icons', 'light', `${name}.svg`)
      ),
      dark: vscode.Uri.file(
        path.join(this.extensionPath, 'resources', 'icons', 'dark', `${name}.svg`)
      ),
    };
  }

  getActiveWorkspaces(): WorkspaceContext[] {
    if (this.workspaces.length === 0) return [];
    if (this.selectionMode === 'all') return this.workspaces;
    if (this.selectionMode === 'auto') {
      if (this.autoWorkspaceId) {
        const matched = this.workspaces.find((w) => w.workspaceId === this.autoWorkspaceId);
        if (matched) return [matched];
      }
      return [this.workspaces[0]];
    }
    const pinned = this.workspaces.find((w) => w.workspaceId === this.selectionMode);
    return pinned ? [pinned] : [this.workspaces[0]];
  }

  private clearCaches(): void {
    this.rootNodesCache = undefined;
    this.childrenCache.clear();
  }

  setWorkspaces(workspaces: WorkspaceContext[]): void {
    this.workspaces = workspaces;
    if (this.autoWorkspaceId && !workspaces.some((w) => w.workspaceId === this.autoWorkspaceId)) {
      this.autoWorkspaceId = workspaces[0]?.workspaceId;
    }
    if (
      this.selectionMode !== 'auto' &&
      this.selectionMode !== 'all' &&
      !workspaces.some((w) => w.workspaceId === this.selectionMode)
    ) {
      this.selectionMode = 'auto';
    }
    this.clearCaches();
    this.fireRefresh();
  }

  setSelectionMode(mode: ProjectSelectionMode): void {
    if (this.selectionMode === mode) return;
    this.selectionMode = mode;
    this.clearCaches();
    this.fireRefresh();
  }

  refresh(filePath?: string): void {
    invalidateSourceIconCache(filePath);
    this.clearCaches();
    this.fireRefresh();
  }

  handleActiveEditorChanged(uri?: vscode.Uri): void {
    if (!uri || uri.scheme !== 'file' || this.selectionMode !== 'auto') return;
    const resolved = path.resolve(uri.fsPath);
    const matched = this.workspaces
      .filter((w) => {
        const root = path.resolve(w.projectRoot);
        return resolved === root || resolved.startsWith(root + path.sep);
      })
      .sort((a, b) => b.projectRoot.length - a.projectRoot.length)[0];
    if (matched && matched.workspaceId !== this.autoWorkspaceId) {
      this.autoWorkspaceId = matched.workspaceId;
      this.clearCaches();
      this.fireRefresh();
    }
  }

  getViewDescription(): string {
    if (this.workspaces.length === 0) return '';
    const active = this.getActiveWorkspaces();
    const modCount = active.reduce((sum, w) => sum + w.modules.length, 0);
    if (this.workspaces.length === 1) {
      return `${path.basename(active[0].projectRoot)} · ${modCount} module${modCount === 1 ? '' : 's'}`;
    }
    if (this.selectionMode === 'all') {
      return `All Projects (${this.workspaces.length}) · ${modCount} modules`;
    }
    const modeLabel = this.selectionMode === 'auto' ? 'auto' : 'pinned';
    return `${path.basename(active[0].projectRoot)} (${modeLabel})`;
  }

  private fireRefresh(): void {
    this.onDidChangeTreeDataEmitter.fire(undefined);
    this.onDidChangeDescriptionEmitter.fire(this.getViewDescription());
  }

  private ensureRootNodes(): JavaProjectNode[] {
    if (this.rootNodesCache) return this.rootNodesCache;
    const active = this.getActiveWorkspaces();
    const nodes: JavaProjectNode[] = [];
    for (const ws of active) {
      for (const mod of ws.modules ?? []) {
        const hasAnyRoot =
          (mod.sourceRoots ?? []).some((r) => fs.existsSync(r)) ||
          (mod.testSourceRoots ?? []).some((r) => fs.existsSync(r)) ||
          (mod.resourceRoots ?? []).some((r) => fs.existsSync(r));
        if (!hasAnyRoot && ws.modules.length > 1) {
          continue;
        }
        nodes.push({
          kind: 'module',
          id: `mod::${ws.workspaceId}::${normalizePathKey(mod.rootDir)}::${mod.name}`,
          label: mod.name,
          workspace: ws,
          module: mod,
        });
      }
    }
    this.rootNodesCache = nodes;
    return nodes;
  }

  private ensureModuleChildren(modNode: Extract<JavaProjectNode, { kind: 'module' }>): JavaProjectNode[] {
    const cached = this.childrenCache.get(modNode.id);
    if (cached) return cached;

    const seen = new Set<string>();
    const out: JavaProjectNode[] = [];
    const addRoots = (dirs: string[] | undefined, rootKind: SourceRootKind): void => {
      for (const raw of dirs ?? []) {
        if (!raw) continue;
        const resolved = path.resolve(raw);
        const key = normalizePathKey(resolved);
        if (seen.has(key) || !fs.existsSync(resolved)) continue;
        seen.add(key);
        const rel = path.relative(modNode.module.rootDir, resolved).replace(/\\/g, '/');
        out.push({
          kind: 'sourceRoot',
          id: `${modNode.id}::sr::${key}`,
          label: rel && !rel.startsWith('..') ? rel : path.basename(resolved),
          rootDir: resolved,
          rootKind,
          parent: modNode,
        });
      }
    };

    addRoots(modNode.module.sourceRoots, 'main');
    addRoots(modNode.module.resourceRoots, 'resources');
    addRoots(modNode.module.testSourceRoots, 'test');

    this.childrenCache.set(modNode.id, out);
    return out;
  }

  dispose(): void {
    this.onDidChangeTreeDataEmitter.dispose();
    this.onDidChangeDescriptionEmitter.dispose();
  }

  private async ensureDirectoryChildrenAsync(
    parentNode: Extract<JavaProjectNode, { kind: 'sourceRoot' | 'dir' }>,
    dirPath: string,
    rootKind: SourceRootKind
  ): Promise<JavaProjectNode[]> {
    const cached = this.childrenCache.get(parentNode.id);
    if (cached) return cached;

    const entries = await readDirEntriesSafeAsync(dirPath);
    const subdirs: Extract<JavaProjectNode, { kind: 'dir' }>[] = [];
    const files: Extract<JavaProjectNode, { kind: 'file' }>[] = [];
    const compactPackages = rootKind !== 'resources';

    for (const entry of entries) {
      const fullPath = path.join(dirPath, entry.name);
      if (entry.isDirectory()) {
        let currPath = fullPath;
        const segments = [entry.name];
        if (compactPackages && JAVA_IDENT_RE.test(entry.name)) {
          while (true) {
            const inner = await readDirEntriesSafeAsync(currPath);
            if (inner.length === 1 && inner[0].isDirectory() && JAVA_IDENT_RE.test(inner[0].name)) {
              currPath = path.join(currPath, inner[0].name);
              segments.push(inner[0].name);
            } else {
              break;
            }
          }
        }
        const isPackage = compactPackages && segments.every((s) => JAVA_IDENT_RE.test(s));
        subdirs.push({
          kind: 'dir',
          id: `${parentNode.id}::dir::${normalizePathKey(currPath)}`,
          label: isPackage ? segments.join('.') : segments.join('/'),
          dirPath: currPath,
          isPackage,
          rootKind,
          parent: parentNode,
        });
      } else if (entry.isFile()) {
        files.push({
          kind: 'file',
          id: `${parentNode.id}::file::${normalizePathKey(fullPath)}`,
          label: entry.name,
          filePath: fullPath,
          iconKind: await classifySourceFileAsync(fullPath),
          parent: parentNode,
        });
      }
    }

    subdirs.sort((a, b) => a.label.localeCompare(b.label));
    files.sort((a, b) => a.label.localeCompare(b.label));
    const result = [...subdirs, ...files];
    this.childrenCache.set(parentNode.id, result);
    return result;
  }

  private ensureDirectoryChildren(
    parentNode: Extract<JavaProjectNode, { kind: 'sourceRoot' | 'dir' }>,
    dirPath: string,
    rootKind: SourceRootKind
  ): JavaProjectNode[] {
    const cached = this.childrenCache.get(parentNode.id);
    if (cached) return cached;

    const entries = readDirEntriesSafe(dirPath);
    const subdirs: Extract<JavaProjectNode, { kind: 'dir' }>[] = [];
    const files: Extract<JavaProjectNode, { kind: 'file' }>[] = [];
    const compactPackages = rootKind !== 'resources';

    for (const entry of entries) {
      const fullPath = path.join(dirPath, entry.name);
      if (entry.isDirectory()) {
        let currPath = fullPath;
        const segments = [entry.name];
        if (compactPackages && JAVA_IDENT_RE.test(entry.name)) {
          while (true) {
            const inner = readDirEntriesSafe(currPath);
            if (inner.length === 1 && inner[0].isDirectory() && JAVA_IDENT_RE.test(inner[0].name)) {
              currPath = path.join(currPath, inner[0].name);
              segments.push(inner[0].name);
            } else {
              break;
            }
          }
        }
        const isPackage = compactPackages && segments.every((s) => JAVA_IDENT_RE.test(s));
        subdirs.push({
          kind: 'dir',
          id: `${parentNode.id}::dir::${normalizePathKey(currPath)}`,
          label: isPackage ? segments.join('.') : segments.join('/'),
          dirPath: currPath,
          isPackage,
          rootKind,
          parent: parentNode,
        });
      } else if (entry.isFile()) {
        files.push({
          kind: 'file',
          id: `${parentNode.id}::file::${normalizePathKey(fullPath)}`,
          label: entry.name,
          filePath: fullPath,
          iconKind: classifySourceFile(fullPath),
          parent: parentNode,
        });
      }
    }

    subdirs.sort((a, b) => a.label.localeCompare(b.label));
    files.sort((a, b) => a.label.localeCompare(b.label));
    const result = [...subdirs, ...files];
    this.childrenCache.set(parentNode.id, result);
    return result;
  }

  getParent(element: JavaProjectNode): JavaProjectNode | undefined {
    return element.parent;
  }

  getTreeItem(element: JavaProjectNode): vscode.TreeItem {
    switch (element.kind) {
      case 'module': {
        const item = new vscode.TreeItem(element.label, vscode.TreeItemCollapsibleState.Expanded);
        item.id = element.id;
        item.tooltip = element.module.rootDir;
        item.iconPath = this.customIcon('module', new vscode.ThemeIcon('symbol-module'));
        item.contextValue = 'javaProjectModule';
        return item;
      }
      case 'sourceRoot': {
        const item = new vscode.TreeItem(element.label, vscode.TreeItemCollapsibleState.Collapsed);
        item.id = element.id;
        item.tooltip = element.rootDir;
        const iconName =
          element.rootKind === 'test'
            ? 'testRoot'
            : element.rootKind === 'resources'
              ? 'resourcesRoot'
              : 'sourceRoot';
        item.iconPath = this.customIcon(iconName, new vscode.ThemeIcon('folder'));
        item.contextValue = 'javaProjectSourceRoot';
        return item;
      }
      case 'dir': {
        const item = new vscode.TreeItem(element.label, vscode.TreeItemCollapsibleState.Collapsed);
        item.id = element.id;
        item.tooltip = element.dirPath;
        item.iconPath = element.isPackage
          ? this.customIcon('package', new vscode.ThemeIcon('symbol-namespace'))
          : this.customIcon('folder', new vscode.ThemeIcon('folder'));
        item.contextValue = element.isPackage ? 'javaProjectPackage' : 'javaProjectFolder';
        return item;
      }
      case 'file': {
        const item = new vscode.TreeItem(element.label, vscode.TreeItemCollapsibleState.None);
        item.id = element.id;
        item.tooltip = element.filePath;
        item.resourceUri = vscode.Uri.file(element.filePath);
        item.iconPath = this.customIcon(element.iconKind, new vscode.ThemeIcon('file-code'));
        item.contextValue = 'javaProjectFile';
        item.command = {
          command: 'vscode.open',
          title: 'Open File',
          arguments: [vscode.Uri.file(element.filePath)],
        };
        return item;
      }
    }
  }

  async getChildren(element?: JavaProjectNode): Promise<JavaProjectNode[]> {
    if (!element) {
      return this.ensureRootNodes();
    }
    switch (element.kind) {
      case 'module':
        return this.ensureModuleChildren(element);
      case 'sourceRoot':
        return this.ensureDirectoryChildrenAsync(element, element.rootDir, element.rootKind);
      case 'dir':
        return this.ensureDirectoryChildrenAsync(element, element.dirPath, element.rootKind);
      default:
        return [];
    }
  }

  resolveRevealTarget(uri: vscode.Uri): JavaProjectNode | undefined {
    if (!uri || uri.scheme !== 'file') return undefined;
    const targetPath = path.resolve(uri.fsPath);
    const targetKey = normalizePathKey(targetPath);

    const searchCurrent = (): JavaProjectNode | undefined => {
      const modules = this.ensureRootNodes();
      for (const modNode of modules) {
        if (modNode.kind !== 'module') continue;
        const roots = this.ensureModuleChildren(modNode);
        for (const srNode of roots) {
          if (srNode.kind !== 'sourceRoot') continue;
          const srResolved = path.resolve(srNode.rootDir);
          if (targetPath !== srResolved && !targetPath.startsWith(srResolved + path.sep)) {
            continue;
          }
          let curr: Extract<JavaProjectNode, { kind: 'sourceRoot' | 'dir' }> = srNode;
          while (true) {
            const children = this.ensureDirectoryChildren(
              curr,
              curr.kind === 'sourceRoot' ? curr.rootDir : curr.dirPath,
              curr.rootKind
            );
            const fileHit = children.find(
              (c) => c.kind === 'file' && normalizePathKey(c.filePath) === targetKey
            );
            if (fileHit) return fileHit;

            const dirHit = children.find(
              (c): c is Extract<JavaProjectNode, { kind: 'dir' }> =>
                c.kind === 'dir' &&
                (targetPath === path.resolve(c.dirPath) ||
                  targetPath.startsWith(path.resolve(c.dirPath) + path.sep))
            );
            if (!dirHit) break;
            curr = dirHit;
          }
        }
      }
      return undefined;
    };

    const direct = searchCurrent();
    if (direct) return direct;

    // Cross-project auto-switch if file belongs to another loaded workspace
    const owner = this.workspaces
      .filter((w) => {
        const root = path.resolve(w.projectRoot);
        return targetPath === root || targetPath.startsWith(root + path.sep);
      })
      .sort((a, b) => b.projectRoot.length - a.projectRoot.length)[0];
    if (owner) {
      if (this.selectionMode === 'auto') {
        this.autoWorkspaceId = owner.workspaceId;
      } else {
        this.selectionMode = owner.workspaceId;
      }
      this.clearCaches();
      this.fireRefresh();
      return searchCurrent();
    }
    return undefined;
  }
}

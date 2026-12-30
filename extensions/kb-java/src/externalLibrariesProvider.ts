import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import type { DependencyInfo, WorkspaceContext } from '@kb-lang/workspace-protocol';
import {
  classifyArchiveClassesBatch,
  clearArchiveCache,
  JvmClassKind,
  listArchiveEntries,
} from './jarArchive';

export type ProjectSelectionMode = 'auto' | 'all' | string;

export interface ListJdkEntriesResponse {
  jdkVersion?: string;
  javaHome?: string;
  modules?: string[];
  module?: string;
  entries?: string[];
  classKinds?: Record<string, JvmClassKind>;
}

export type ListJdkEntriesFn = (params: {
  module?: string;
  classify?: string[];
}) => Promise<ListJdkEntriesResponse | undefined>;

export interface ParsedVirtualJarTarget {
  kind: 'jar' | 'jrt';
  jarPath?: string;
  moduleName?: string;
  entryPath: string;
}

export type ExternalLibNode =
  | {
      kind: 'jdk';
      id: string;
      label: string;
      jdkHome?: string;
      jdkVersion?: string;
      isJdk8: boolean;
      parent?: undefined;
    }
  | {
      kind: 'jdkModule';
      id: string;
      moduleName: string;
      parent: ExternalLibNode;
    }
  | {
      kind: 'jar';
      id: string;
      label: string;
      description: string;
      jarPath: string;
      sourceJarPath?: string;
      groupId?: string;
      artifactId?: string;
      version?: string;
      scopes: string[];
      parent?: ExternalLibNode;
    }
  | {
      kind: 'dir';
      id: string;
      label: string;
      fullPath: string;
      isPackage: boolean;
      containerKind: 'jar' | 'jrt';
      jarPath?: string;
      moduleName?: string;
      children: ExternalLibNode[];
      parent: ExternalLibNode;
    }
  | {
      kind: 'entry';
      id: string;
      label: string;
      entryPath: string;
      containerKind: 'jar' | 'jrt';
      jarPath?: string;
      moduleName?: string;
      uri: vscode.Uri;
      isClass: boolean;
      classKind?: JvmClassKind;
      parent: ExternalLibNode;
    };

interface LibraryMetadata {
  jarPath: string;
  resolvedKey: string;
  groupId?: string;
  artifactId?: string;
  version?: string;
  sourceJarPath?: string;
  scopes: Set<string>;
}

interface TrieDir {
  name: string;
  fullPath: string;
  dirs: Map<string, TrieDir>;
  files: string[];
}

const JAVA_IDENT_SEGMENT_RE = /^[A-Za-z_$][A-Za-z0-9_$]*$/;
const JDK8_STANDARD_JARS = [
  'jre/lib/rt.jar',
  'jre/lib/jce.jar',
  'jre/lib/jsse.jar',
  'jre/lib/charsets.jar',
  'lib/tools.jar',
];

function normalizePathKey(filePath: string): string {
  const resolved = path.resolve(filePath);
  return process.platform === 'win32' ? resolved.toLowerCase() : resolved;
}

function normalizePosixPath(raw: string): string {
  let s = raw.replace(/\\/g, '/');
  if (/^\/[A-Za-z]:\//.test(s)) {
    s = s.slice(1);
  }
  return s;
}

function safeDecodeURIComponent(value: string): string {
  try {
    return decodeURIComponent(value);
  } catch {
    return value;
  }
}

export function parseVirtualJarUri(uri: vscode.Uri): ParsedVirtualJarTarget | undefined {
  if (!uri || (uri.scheme !== 'kb-jar' && uri.scheme !== 'kb-kt-jar')) {
    return undefined;
  }
  // VS Code's Uri.path is already percent-decoded; avoid double-decoding literal %XX sequences.
  const rawPath = uri.path || '';
  if (uri.authority === 'jrt') {
    const trimmed = rawPath.replace(/^\/+/, '');
    const slashIdx = trimmed.indexOf('/');
    if (slashIdx <= 0) {
      return undefined;
    }
    return {
      kind: 'jrt',
      moduleName: trimmed.slice(0, slashIdx),
      entryPath: trimmed.slice(slashIdx + 1).replace(/\\/g, '/'),
    };
  }
  if (rawPath.startsWith('/jrt/')) {
    const trimmed = rawPath.slice('/jrt/'.length);
    const slashIdx = trimmed.indexOf('/');
    if (slashIdx <= 0) {
      return undefined;
    }
    return {
      kind: 'jrt',
      moduleName: trimmed.slice(0, slashIdx),
      entryPath: trimmed.slice(slashIdx + 1).replace(/\\/g, '/'),
    };
  }
  const bangIdx = rawPath.indexOf('!/');
  if (bangIdx <= 0) {
    return undefined;
  }
  const jarPart = normalizePosixPath(rawPath.slice(0, bangIdx));
  const entryPart = rawPath.slice(bangIdx + 2).replace(/\\/g, '/').replace(/^\/+/, '');
  if (!jarPart || !entryPart) {
    return undefined;
  }
  return {
    kind: 'jar',
    jarPath: jarPart,
    entryPath: entryPart,
  };
}

function isArchiveFile(filePath: string): boolean {
  const lower = filePath.toLowerCase();
  if (!lower.endsWith('.jar') && !lower.endsWith('.zip')) {
    return false;
  }
  try {
    return fs.statSync(filePath).isFile();
  } catch {
    return false;
  }
}

function collectLibrariesFromWorkspaces(workspaces: WorkspaceContext[]): LibraryMetadata[] {
  const map = new Map<string, LibraryMetadata>();

  const registerJar = (
    rawPath: string | undefined,
    meta?: {
      groupId?: string;
      artifactId?: string;
      version?: string;
      sourceJarPath?: string;
      scope?: string;
    }
  ): void => {
    if (!rawPath || !rawPath.trim()) {
      return;
    }
    const resolved = path.resolve(rawPath.trim());
    if (!isArchiveFile(resolved)) {
      return;
    }
    const key = normalizePathKey(resolved);
    let existing = map.get(key);
    if (!existing) {
      existing = {
        jarPath: resolved,
        resolvedKey: key,
        scopes: new Set<string>(),
      };
      map.set(key, existing);
    }
    if (meta?.groupId && !existing.groupId) {
      existing.groupId = meta.groupId;
    }
    if (meta?.artifactId && !existing.artifactId) {
      existing.artifactId = meta.artifactId;
    }
    if (meta?.version && !existing.version) {
      existing.version = meta.version;
    }
    if (meta?.sourceJarPath && !existing.sourceJarPath) {
      existing.sourceJarPath = meta.sourceJarPath;
    }
    if (meta?.scope && meta.scope.trim()) {
      existing.scopes.add(meta.scope.trim());
    }
  };

  const visitDep = (dep: DependencyInfo): void => {
    if (dep.type === 'project' || dep.groupId === 'project') {
      return;
    }
    registerJar(dep.jarPath, {
      groupId: dep.groupId,
      artifactId: dep.artifactId,
      version: dep.version,
      sourceJarPath: dep.sourceJarPath,
      scope: dep.scope || dep.configurationName,
    });
    for (const child of dep.children ?? []) {
      visitDep(child);
    }
  };

  for (const ws of workspaces) {
    for (const mod of ws.modules ?? []) {
      for (const dep of mod.dependencies ?? []) {
        visitDep(dep);
      }
      for (const list of [
        mod.classpath,
        mod.runtimeClasspath,
        mod.testClasspath,
        mod.testRuntimeClasspath,
      ]) {
        for (const entry of list ?? []) {
          registerJar(entry);
        }
      }
    }
    for (const scriptEntry of ws.scriptClasspath ?? []) {
      registerJar(scriptEntry);
    }
  }

  return Array.from(map.values()).sort((a, b) =>
    formatJarLabel(a).localeCompare(formatJarLabel(b))
  );
}

function formatJarLabel(lib: LibraryMetadata): string {
  const coords = [lib.groupId, lib.artifactId, lib.version]
    .filter((p) => p !== undefined && p !== null && String(p).trim() !== '')
    .join(':');
  return coords || path.basename(lib.jarPath);
}

function isPackageSegment(segment: string): boolean {
  return segment !== 'META-INF' && JAVA_IDENT_SEGMENT_RE.test(segment);
}

function isInsideMetaInf(fullPath: string): boolean {
  return fullPath === 'META-INF' || fullPath.startsWith('META-INF/');
}

function buildEntryUri(
  containerKind: 'jar' | 'jrt',
  entryPath: string,
  jarPath?: string,
  moduleName?: string
): vscode.Uri {
  if (containerKind === 'jrt' && moduleName) {
    return vscode.Uri.from({
      scheme: 'kb-jar',
      authority: 'jrt',
      path: `/${moduleName}/${entryPath}`,
    });
  }
  const normalizedJar = (jarPath || '').replace(/\\/g, '/');
  const prefixed = normalizedJar.startsWith('/') ? normalizedJar : `/${normalizedJar}`;
  return vscode.Uri.from({
    scheme: 'kb-jar',
    path: `${prefixed}!/${entryPath}`,
  });
}

function buildCompactedTree(
  containerNode: ExternalLibNode,
  containerKind: 'jar' | 'jrt',
  entryPaths: string[],
  jarPath?: string,
  moduleName?: string
): { children: ExternalLibNode[]; entryMap: Map<string, ExternalLibNode> } {
  const root: TrieDir = { name: '', fullPath: '', dirs: new Map(), files: [] };
  const classFilesByDir = new Map<string, Set<string>>();

  for (const rawEntry of entryPaths) {
    const clean = rawEntry.replace(/\\/g, '/').replace(/^\/+/, '');
    if (!clean || clean.endsWith('/')) {
      continue;
    }
    const parts = clean.split('/').filter(Boolean);
    if (parts.length === 0) {
      continue;
    }
    const fileName = parts[parts.length - 1];
    const dirKey = parts.slice(0, -1).join('/');
    if (fileName.endsWith('.class')) {
      let set = classFilesByDir.get(dirKey);
      if (!set) {
        set = new Set();
        classFilesByDir.set(dirKey, set);
      }
      set.add(fileName);
    }
  }

  for (const rawEntry of entryPaths) {
    const clean = rawEntry.replace(/\\/g, '/').replace(/^\/+/, '');
    if (!clean || clean.endsWith('/')) {
      continue;
    }
    const parts = clean.split('/').filter(Boolean);
    if (parts.length === 0) {
      continue;
    }
    const fileName = parts[parts.length - 1];
    const dirParts = parts.slice(0, -1);
    const dirKey = dirParts.join('/');

    // Hide inner classes Outer$Inner.class when Outer.class exists in the same directory.
    if (fileName.endsWith('.class')) {
      const dollarIdx = fileName.indexOf('$');
      if (dollarIdx > 0) {
        const outerName = `${fileName.slice(0, dollarIdx)}.class`;
        if (classFilesByDir.get(dirKey)?.has(outerName)) {
          continue;
        }
      }
    }

    let cursor = root;
    let builtPath = '';
    for (const seg of dirParts) {
      builtPath = builtPath ? `${builtPath}/${seg}` : seg;
      let next = cursor.dirs.get(seg);
      if (!next) {
        next = { name: seg, fullPath: builtPath, dirs: new Map(), files: [] };
        cursor.dirs.set(seg, next);
      }
      cursor = next;
    }
    cursor.files.push(clean);
  }

  const entryMap = new Map<string, ExternalLibNode>();

  const convertDir = (
    dir: TrieDir,
    parent: ExternalLibNode
  ): Extract<ExternalLibNode, { kind: 'dir' }> => {
    let curr = dir;
    const segments = [curr.name];
    while (
      !isInsideMetaInf(curr.fullPath) &&
      isPackageSegment(curr.name) &&
      curr.files.length === 0 &&
      curr.dirs.size === 1
    ) {
      const onlyChild = curr.dirs.values().next().value as TrieDir;
      if (isInsideMetaInf(onlyChild.fullPath) || !isPackageSegment(onlyChild.name)) {
        break;
      }
      curr = onlyChild;
      segments.push(curr.name);
    }

    const allSegsArePkg =
      !isInsideMetaInf(curr.fullPath) &&
      curr.fullPath.split('/').every((s) => isPackageSegment(s));
    const label = allSegsArePkg ? segments.join('.') : segments.join('/');

    const dirNode: Extract<ExternalLibNode, { kind: 'dir' }> = {
      kind: 'dir',
      id: `${containerNode.id}::d::${curr.fullPath}`,
      label,
      fullPath: curr.fullPath,
      isPackage: allSegsArePkg,
      containerKind,
      jarPath,
      moduleName,
      children: [],
      parent,
    };

    const childDirs = Array.from(curr.dirs.values())
      .map((sub) => convertDir(sub, dirNode))
      .sort((a, b) => a.label.localeCompare(b.label));

    const childFiles = curr.files
      .map((entryPath): Extract<ExternalLibNode, { kind: 'entry' }> => {
        const baseName = path.posix.basename(entryPath);
        const isClass = baseName.endsWith('.class');
        const label = isClass ? baseName.slice(0, -'.class'.length) : baseName;
        const entryNode: Extract<ExternalLibNode, { kind: 'entry' }> = {
          kind: 'entry',
          id: `${containerNode.id}::e::${entryPath}`,
          label,
          entryPath,
          containerKind,
          jarPath,
          moduleName,
          uri: buildEntryUri(containerKind, entryPath, jarPath, moduleName),
          isClass,
          parent: dirNode,
        };
        entryMap.set(entryPath, entryNode);
        return entryNode;
      })
      .sort((a, b) => a.label.localeCompare(b.label));

    dirNode.children = [...childDirs, ...childFiles];
    return dirNode;
  };

  const topDirs = Array.from(root.dirs.values())
    .map((d) => convertDir(d, containerNode))
    .sort((a, b) => a.label.localeCompare(b.label));

  const topFiles = root.files
    .map((entryPath): Extract<ExternalLibNode, { kind: 'entry' }> => {
      const baseName = path.posix.basename(entryPath);
      const isClass = baseName.endsWith('.class');
      const label = isClass ? baseName.slice(0, -'.class'.length) : baseName;
      const entryNode: Extract<ExternalLibNode, { kind: 'entry' }> = {
        kind: 'entry',
        id: `${containerNode.id}::e::${entryPath}`,
        label,
        entryPath,
        containerKind,
        jarPath,
        moduleName,
        uri: buildEntryUri(containerKind, entryPath, jarPath, moduleName),
        isClass,
        parent: containerNode,
      };
      entryMap.set(entryPath, entryNode);
      return entryNode;
    })
    .sort((a, b) => a.label.localeCompare(b.label));

  return { children: [...topDirs, ...topFiles], entryMap };
}

function candidateEntryPaths(rawEntryPath: string): string[] {
  const clean = rawEntryPath.replace(/\\/g, '/').replace(/^\/+/, '');
  const out: string[] = [clean];
  const pushUnique = (p: string): void => {
    if (p && !out.includes(p)) {
      out.push(p);
    }
  };

  if (clean.endsWith('.java')) {
    pushUnique(`${clean.slice(0, -'.java'.length)}.class`);
  } else if (clean.endsWith('.kt')) {
    const stem = clean.slice(0, -'.kt'.length);
    pushUnique(`${stem}.class`);
    pushUnique(`${stem}Kt.class`);
  }

  for (const c of [...out]) {
    if (c.endsWith('.class')) {
      const lastSlash = c.lastIndexOf('/');
      const base = lastSlash >= 0 ? c.slice(lastSlash + 1) : c;
      const dollarIdx = base.indexOf('$');
      if (dollarIdx > 0) {
        const prefix = lastSlash >= 0 ? c.slice(0, lastSlash + 1) : '';
        pushUnique(`${prefix}${base.slice(0, dollarIdx)}.class`);
      }
    }
  }
  return out;
}

export class ExternalLibrariesTreeProvider implements vscode.TreeDataProvider<ExternalLibNode> {
  private readonly onDidChangeTreeDataEmitter = new vscode.EventEmitter<ExternalLibNode | undefined>();
  readonly onDidChangeTreeData = this.onDidChangeTreeDataEmitter.event;

  private readonly onDidChangeDescriptionEmitter = new vscode.EventEmitter<string>();
  readonly onDidChangeDescription = this.onDidChangeDescriptionEmitter.event;

  private workspaces: WorkspaceContext[] = [];
  private selectionMode: ProjectSelectionMode = 'auto';
  private autoWorkspaceId?: string;

  private rootNodesCache: ExternalLibNode[] | undefined;
  private libsCache: ReturnType<typeof collectLibrariesFromWorkspaces> | undefined;
  private jdkNodeCache: Extract<ExternalLibNode, { kind: 'jdk' }> | undefined;
  private jdkModulesCache: ExternalLibNode[] | undefined;
  private jdkModuleInfo: { jdkVersion?: string; javaHome?: string } = {};
  private readonly jarNodesByKey = new Map<string, Extract<ExternalLibNode, { kind: 'jar' }>>();
  private readonly jarChildrenCache = new Map<
    string,
    { children: ExternalLibNode[]; entryMap: Map<string, ExternalLibNode> }
  >();
  private readonly jdkModuleChildrenCache = new Map<
    string,
    { children: ExternalLibNode[]; entryMap: Map<string, ExternalLibNode> }
  >();

  constructor(
    private readonly extensionPath?: string,
    private readonly listJdkEntries?: ListJdkEntriesFn,
    private readonly resolveJavaHome?: () => string | undefined
  ) {}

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

  private fileIcon(fileName: string, classKind?: JvmClassKind): vscode.TreeItem['iconPath'] {
    const lower = fileName.toLowerCase();
    if (lower.endsWith('.class') || lower.endsWith('.java')) {
      switch (classKind) {
        case 'class':
          return this.customIcon('class', new vscode.ThemeIcon('symbol-class'));
        case 'abstractClass':
          return this.customIcon('classAbstract', new vscode.ThemeIcon('symbol-class'));
        case 'interface':
          return this.customIcon('interface', new vscode.ThemeIcon('symbol-interface'));
        case 'enum':
          return this.customIcon('enum', new vscode.ThemeIcon('symbol-enum'));
        case 'annotation':
          return this.customIcon('annotation', new vscode.ThemeIcon('symbol-interface'));
        case 'record':
          return this.customIcon('record', new vscode.ThemeIcon('symbol-struct'));
        default:
          return this.customIcon('javaClass', new vscode.ThemeIcon('symbol-class'));
      }
    }
    if (lower.endsWith('.xml')) {
      return this.customIcon('xml', new vscode.ThemeIcon('file-code'));
    }
    if (lower.endsWith('.json')) {
      return this.customIcon('json', new vscode.ThemeIcon('json'));
    }
    if (lower.endsWith('.yml') || lower.endsWith('.yaml')) {
      return this.customIcon('yaml', new vscode.ThemeIcon('file-code'));
    }
    if (lower.endsWith('.properties')) {
      return this.customIcon('properties', new vscode.ThemeIcon('settings-gear'));
    }
    return this.customIcon('text', new vscode.ThemeIcon('file'));
  }

  dispose(): void {
    this.onDidChangeTreeDataEmitter.dispose();
    this.onDidChangeDescriptionEmitter.dispose();
  }

  private async populateClassKinds(nodes: ExternalLibNode[]): Promise<void> {
    const jarByPath = new Map<string, Array<Extract<ExternalLibNode, { kind: 'entry' }>>>();
    const jrtByModule = new Map<string, Array<Extract<ExternalLibNode, { kind: 'entry' }>>>();

    for (const node of nodes) {
      if (node.kind !== 'entry' || !node.isClass || node.classKind !== undefined) {
        continue;
      }
      if (node.containerKind === 'jar' && node.jarPath) {
        let bucket = jarByPath.get(node.jarPath);
        if (!bucket) {
          bucket = [];
          jarByPath.set(node.jarPath, bucket);
        }
        bucket.push(node);
      } else if (node.containerKind === 'jrt' && node.moduleName) {
        let bucket = jrtByModule.get(node.moduleName);
        if (!bucket) {
          bucket = [];
          jrtByModule.set(node.moduleName, bucket);
        }
        bucket.push(node);
      }
    }

    for (const [jarPath, entries] of jarByPath.entries()) {
      const kinds = await classifyArchiveClassesBatch(
        jarPath,
        entries.map((e) => e.entryPath)
      );
      for (const entry of entries) {
        entry.classKind = kinds.get(entry.entryPath.replace(/\\/g, '/').replace(/^\/+/, '')) ?? 'unknown';
      }
    }

    if (jrtByModule.size > 0 && this.listJdkEntries) {
      for (const [moduleName, entries] of jrtByModule.entries()) {
        try {
          const res = await this.listJdkEntries({
            module: moduleName,
            classify: entries.map((e) => e.entryPath),
          });
          const kinds = res?.classKinds ?? {};
          for (const entry of entries) {
            entry.classKind = kinds[entry.entryPath] ?? 'unknown';
          }
        } catch {
          for (const entry of entries) {
            entry.classKind = 'unknown';
          }
        }
      }
    }
  }

  getWorkspaces(): WorkspaceContext[] {
    return this.workspaces;
  }

  getSelectionMode(): ProjectSelectionMode {
    return this.selectionMode;
  }

  getActiveWorkspaces(): WorkspaceContext[] {
    if (this.workspaces.length === 0) {
      return [];
    }
    if (this.selectionMode === 'all') {
      return this.workspaces;
    }
    if (this.selectionMode === 'auto') {
      if (this.autoWorkspaceId) {
        const matched = this.workspaces.find((w) => w.workspaceId === this.autoWorkspaceId);
        if (matched) {
          return [matched];
        }
      }
      return [this.workspaces[0]];
    }
    const pinned = this.workspaces.find((w) => w.workspaceId === this.selectionMode);
    return pinned ? [pinned] : [this.workspaces[0]];
  }

  getActivePrimaryWorkspace(): WorkspaceContext | undefined {
    return this.getActiveWorkspaces()[0];
  }

  private clearViewCaches(): void {
    this.rootNodesCache = undefined;
    this.libsCache = undefined;
    this.jdkNodeCache = undefined;
    this.jdkModulesCache = undefined;
    this.jarNodesByKey.clear();
    this.jarChildrenCache.clear();
    this.jdkModuleChildrenCache.clear();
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
    this.clearViewCaches();
    this.fireRefresh();
  }

  setSelectionMode(mode: ProjectSelectionMode): void {
    if (this.selectionMode === mode) {
      return;
    }
    this.selectionMode = mode;
    this.clearViewCaches();
    this.fireRefresh();
  }

  refresh(): void {
    clearArchiveCache();
    this.jdkModuleInfo = {};
    this.clearViewCaches();
    this.fireRefresh();
  }

  handleActiveEditorChanged(uri?: vscode.Uri): void {
    if (!uri || uri.scheme !== 'file' || this.selectionMode !== 'auto') {
      return;
    }
    const resolved = path.resolve(uri.fsPath);
    const matched = this.workspaces
      .filter((w) => {
        const root = path.resolve(w.projectRoot);
        return resolved === root || resolved.startsWith(root + path.sep);
      })
      .sort((a, b) => b.projectRoot.length - a.projectRoot.length)[0];
    if (matched && matched.workspaceId !== this.autoWorkspaceId) {
      this.autoWorkspaceId = matched.workspaceId;
      this.clearViewCaches();
      this.fireRefresh();
    }
  }

  getViewDescription(): string {
    if (this.workspaces.length === 0) {
      return '';
    }
    const active = this.getActiveWorkspaces();
    const libs = (this.libsCache ??= collectLibrariesFromWorkspaces(active));
    const libCount = libs.length;
    if (this.workspaces.length === 1) {
      return `${path.basename(active[0].projectRoot)} · ${libCount} libs`;
    }
    if (this.selectionMode === 'all') {
      return `All Projects (${this.workspaces.length}) · ${libCount} libs`;
    }
    const modeLabel = this.selectionMode === 'auto' ? 'auto' : 'pinned';
    return `${path.basename(active[0].projectRoot)} (${modeLabel}) · ${libCount} libs`;
  }

  private fireRefresh(): void {
    this.onDidChangeTreeDataEmitter.fire(undefined);
    this.onDidChangeDescriptionEmitter.fire(this.getViewDescription());
  }

  private detectEffectiveJavaHome(): string | undefined {
    const fromResolver = this.resolveJavaHome?.()?.trim();
    if (fromResolver && fs.existsSync(fromResolver)) {
      return path.resolve(fromResolver);
    }
    if (this.jdkModuleInfo.javaHome && fs.existsSync(this.jdkModuleInfo.javaHome)) {
      return path.resolve(this.jdkModuleInfo.javaHome);
    }
    return undefined;
  }

  private ensureRootNodes(): ExternalLibNode[] {
    if (this.rootNodesCache) {
      return this.rootNodesCache;
    }
    const active = this.getActiveWorkspaces();
    if (active.length === 0) {
      this.rootNodesCache = [];
      return this.rootNodesCache;
    }

    const nodes: ExternalLibNode[] = [];
    this.jarNodesByKey.clear();

    const javaHome = this.detectEffectiveJavaHome();
    const isJdk8 = Boolean(
      javaHome &&
        fs.existsSync(path.join(javaHome, 'jre', 'lib', 'rt.jar')) &&
        !fs.existsSync(path.join(javaHome, 'lib', 'modules'))
    );
    const jdkLabel = isJdk8
      ? '< Java 8 >'
      : this.jdkModuleInfo.jdkVersion
        ? `< Java ${this.jdkModuleInfo.jdkVersion} >`
        : '< Java >';

    if (isJdk8 || this.listJdkEntries) {
      const jdkNode: Extract<ExternalLibNode, { kind: 'jdk' }> = {
        kind: 'jdk',
        id: `jdk::${isJdk8 ? '8' : this.jdkModuleInfo.jdkVersion || 'jrt'}::${javaHome || 'server'}`,
        label: jdkLabel,
        jdkHome: javaHome,
        jdkVersion: isJdk8 ? '8' : this.jdkModuleInfo.jdkVersion,
        isJdk8,
      };
      this.jdkNodeCache = jdkNode;
      nodes.push(jdkNode);
    }

    const libs = collectLibrariesFromWorkspaces(active);
    for (const lib of libs) {
      const jarNode: Extract<ExternalLibNode, { kind: 'jar' }> = {
        kind: 'jar',
        id: `jar::${lib.resolvedKey}`,
        label: formatJarLabel(lib),
        description: lib.scopes.size > 0 ? Array.from(lib.scopes).join(', ') : '',
        jarPath: lib.jarPath,
        sourceJarPath: lib.sourceJarPath,
        groupId: lib.groupId,
        artifactId: lib.artifactId,
        version: lib.version,
        scopes: Array.from(lib.scopes),
      };
      this.jarNodesByKey.set(lib.resolvedKey, jarNode);
      nodes.push(jarNode);
    }

    this.rootNodesCache = nodes;
    return nodes;
  }

  private async ensureJdkChildren(jdkNode: Extract<ExternalLibNode, { kind: 'jdk' }>): Promise<ExternalLibNode[]> {
    if (this.jdkModulesCache) {
      return this.jdkModulesCache;
    }
    if (jdkNode.isJdk8 && jdkNode.jdkHome) {
      const children: ExternalLibNode[] = [];
      for (const rel of JDK8_STANDARD_JARS) {
        const jarPath = path.join(jdkNode.jdkHome, rel);
        if (!isArchiveFile(jarPath)) {
          continue;
        }
        const key = normalizePathKey(jarPath);
        const jarNode: Extract<ExternalLibNode, { kind: 'jar' }> = {
          kind: 'jar',
          id: `jdk8jar::${key}`,
          label: path.basename(jarPath),
          description: 'JDK',
          jarPath,
          scopes: [],
          parent: jdkNode,
        };
        this.jarNodesByKey.set(key, jarNode);
        children.push(jarNode);
      }
      this.jdkModulesCache = children;
      return children;
    }

    if (!this.listJdkEntries) {
      this.jdkModulesCache = [];
      return [];
    }

    const res = await this.listJdkEntries({});
    if (!res) {
      return [];
    }
    const prevVersion = this.jdkModuleInfo.jdkVersion;
    this.jdkModuleInfo = {
      jdkVersion: res.jdkVersion || prevVersion,
      javaHome: res.javaHome || this.jdkModuleInfo.javaHome,
    };
    if (this.jdkNodeCache && res.jdkVersion) {
      this.jdkNodeCache.jdkVersion = res.jdkVersion;
      this.jdkNodeCache.label = `< Java ${res.jdkVersion} >`;
    }
    const modules = (res.modules ?? []).slice().sort((a, b) => a.localeCompare(b));
    this.jdkModulesCache = modules.map((moduleName) => ({
      kind: 'jdkModule',
      id: `jdkmod::${moduleName}`,
      moduleName,
      parent: jdkNode,
    }));
    return this.jdkModulesCache;
  }

  private async ensureJdkModuleChildren(
    modNode: Extract<ExternalLibNode, { kind: 'jdkModule' }>
  ): Promise<{ children: ExternalLibNode[]; entryMap: Map<string, ExternalLibNode> }> {
    const cached = this.jdkModuleChildrenCache.get(modNode.moduleName);
    if (cached) {
      return cached;
    }
    if (!this.listJdkEntries) {
      return { children: [], entryMap: new Map() };
    }
    const res = await this.listJdkEntries({ module: modNode.moduleName });
    if (!res) {
      return { children: [], entryMap: new Map() };
    }
    const built = buildCompactedTree(
      modNode,
      'jrt',
      res.entries ?? [],
      undefined,
      modNode.moduleName
    );
    this.jdkModuleChildrenCache.set(modNode.moduleName, built);
    return built;
  }

  private ensureJarChildren(
    jarNode: Extract<ExternalLibNode, { kind: 'jar' }>
  ): { children: ExternalLibNode[]; entryMap: Map<string, ExternalLibNode> } {
    const key = normalizePathKey(jarNode.jarPath);
    const cached = this.jarChildrenCache.get(key);
    if (cached) {
      return cached;
    }
    let entryPaths: string[] = [];
    try {
      entryPaths = listArchiveEntries(jarNode.jarPath).map((e) => e.path);
    } catch {
      entryPaths = [];
    }
    const built = buildCompactedTree(jarNode, 'jar', entryPaths, jarNode.jarPath);
    this.jarChildrenCache.set(key, built);
    return built;
  }

  getParent(element: ExternalLibNode): ExternalLibNode | undefined {
    return element.parent;
  }

  getTreeItem(element: ExternalLibNode): vscode.TreeItem {
    switch (element.kind) {
      case 'jdk': {
        const item = new vscode.TreeItem(element.label, vscode.TreeItemCollapsibleState.Collapsed);
        item.id = element.id;
        item.description = element.jdkHome || 'JDK';
        item.tooltip = element.jdkHome ? `${element.label}\n${element.jdkHome}` : element.label;
        item.iconPath = this.customIcon('jdk', new vscode.ThemeIcon('library'));
        item.contextValue = 'externalLibJdk';
        return item;
      }
      case 'jdkModule': {
        const item = new vscode.TreeItem(element.moduleName, vscode.TreeItemCollapsibleState.Collapsed);
        item.id = element.id;
        item.iconPath = this.customIcon('libraryFolder', new vscode.ThemeIcon('folder-library'));
        item.contextValue = 'externalLibJdkModule';
        return item;
      }
      case 'jar': {
        const item = new vscode.TreeItem(element.label, vscode.TreeItemCollapsibleState.Collapsed);
        item.id = element.id;
        item.description = element.description;
        item.tooltip = [
          element.jarPath,
          element.sourceJarPath ? `Sources: ${element.sourceJarPath}` : undefined,
        ]
          .filter(Boolean)
          .join('\n');
        item.iconPath = this.customIcon('library', new vscode.ThemeIcon('file-zip'));
        item.contextValue = 'externalLibJar';
        return item;
      }
      case 'dir': {
        const item = new vscode.TreeItem(element.label, vscode.TreeItemCollapsibleState.Collapsed);
        item.id = element.id;
        item.tooltip = element.fullPath;
        item.iconPath = element.isPackage
          ? this.customIcon('package', new vscode.ThemeIcon('symbol-namespace'))
          : this.customIcon('folder', new vscode.ThemeIcon('folder'));
        item.contextValue = element.isPackage ? 'externalLibPackage' : 'externalLibFolder';
        return item;
      }
      case 'entry': {
        const item = new vscode.TreeItem(element.label, vscode.TreeItemCollapsibleState.None);
        item.id = element.id;
        item.tooltip = element.isClass
          ? `${element.entryPath.slice(0, -'.class'.length).replace(/\//g, '.')}\n${element.jarPath ?? `jrt:/${element.moduleName}`}`
          : `${element.entryPath}\n${element.jarPath ?? `jrt:/${element.moduleName}`}`;
        item.iconPath = this.fileIcon(path.posix.basename(element.entryPath), element.classKind);
        item.contextValue = 'externalLibEntry';
        item.command = {
          command: 'kb.java.openLibraryEntry',
          title: 'Open Library Entry',
          arguments: [element.uri],
        };
        return item;
      }
    }
  }

  async getChildren(element?: ExternalLibNode): Promise<ExternalLibNode[]> {
    if (!element) {
      return this.ensureRootNodes();
    }
    switch (element.kind) {
      case 'jdk':
        return this.ensureJdkChildren(element);
      case 'jdkModule': {
        const children = (await this.ensureJdkModuleChildren(element)).children;
        await this.populateClassKinds(children);
        return children;
      }
      case 'jar': {
        const children = this.ensureJarChildren(element).children;
        await this.populateClassKinds(children);
        return children;
      }
      case 'dir':
        await this.populateClassKinds(element.children);
        return element.children;
      default:
        return [];
    }
  }

  async resolveRevealTarget(
    uri: vscode.Uri
  ): Promise<{ node: ExternalLibNode; switchedWorkspace?: WorkspaceContext } | undefined> {
    const parsed = parseVirtualJarUri(uri);
    if (!parsed) {
      return undefined;
    }
    const candidates = candidateEntryPaths(parsed.entryPath);

    if (parsed.kind === 'jrt' && parsed.moduleName) {
      this.ensureRootNodes();
      if (!this.jdkNodeCache || this.jdkNodeCache.isJdk8) {
        return undefined;
      }
      const modules = await this.ensureJdkChildren(this.jdkNodeCache);
      const modNode = modules.find(
        (m): m is Extract<ExternalLibNode, { kind: 'jdkModule' }> =>
          m.kind === 'jdkModule' && m.moduleName === parsed.moduleName
      );
      if (!modNode) {
        return undefined;
      }
      const { entryMap } = await this.ensureJdkModuleChildren(modNode);
      for (const c of candidates) {
        const hit = entryMap.get(c);
        if (hit) {
          await this.populateClassKinds([hit]);
          return { node: hit };
        }
      }
      return undefined;
    }

    if (parsed.kind === 'jar' && parsed.jarPath) {
      const targetKey = normalizePathKey(parsed.jarPath);
      this.ensureRootNodes();
      let jarNode = this.jarNodesByKey.get(targetKey);
      let switchedWorkspace: WorkspaceContext | undefined;

      if (!jarNode) {
        for (const ws of this.workspaces) {
          const libs = collectLibrariesFromWorkspaces([ws]);
          if (libs.some((l) => l.resolvedKey === targetKey)) {
            switchedWorkspace = ws;
            if (this.selectionMode === 'auto') {
              this.autoWorkspaceId = ws.workspaceId;
            } else {
              this.selectionMode = ws.workspaceId;
            }
            this.clearViewCaches();
            this.fireRefresh();
            this.ensureRootNodes();
            jarNode = this.jarNodesByKey.get(targetKey);
            break;
          }
        }
      }

      if (!jarNode) {
        return undefined;
      }
      const { entryMap } = this.ensureJarChildren(jarNode);
      for (const c of candidates) {
        const hit = entryMap.get(c);
        if (hit) {
          await this.populateClassKinds([hit]);
          return { node: hit, switchedWorkspace };
        }
      }
      return { node: jarNode, switchedWorkspace };
    }

    return undefined;
  }

  async resolveRevealJarByFileName(
    jarFileName: string
  ): Promise<{ node: ExternalLibNode; switchedWorkspace?: WorkspaceContext } | undefined> {
    const clean = jarFileName.trim();
    if (!clean) {
      return undefined;
    }
    const targetName = path.basename(clean).toLowerCase();
    const matchesFileName = (jarPath: string): boolean =>
      path.basename(jarPath).toLowerCase() === targetName;

    this.ensureRootNodes();
    for (const jarNode of this.jarNodesByKey.values()) {
      if (matchesFileName(jarNode.jarPath)) {
        return { node: jarNode };
      }
    }

    for (const ws of this.workspaces) {
      const libs = collectLibrariesFromWorkspaces([ws]);
      const match = libs.find((l) => matchesFileName(l.jarPath));
      if (!match) {
        continue;
      }
      if (this.selectionMode === 'auto') {
        this.autoWorkspaceId = ws.workspaceId;
      } else {
        this.selectionMode = ws.workspaceId;
      }
      this.clearViewCaches();
      this.fireRefresh();
      this.ensureRootNodes();
      const jarNode = this.jarNodesByKey.get(match.resolvedKey);
      if (jarNode) {
        return { node: jarNode, switchedWorkspace: ws };
      }
    }

    return undefined;
  }
}

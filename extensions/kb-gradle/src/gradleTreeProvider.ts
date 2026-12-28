import * as path from 'path';
import * as vscode from 'vscode';
import type {
  BuildDiagnosticInfo,
  BuildTaskInfo,
  DependencyInfo,
  ModuleInfo,
  WorkspaceContext,
} from '@kb-lang/workspace-protocol';

export type {
  BuildDiagnosticInfo,
  BuildTaskInfo,
  DependencyInfo,
  ModuleInfo,
  WorkspaceContext,
} from '@kb-lang/workspace-protocol';

export type GradleNode =
  | { kind: 'workspace'; context: WorkspaceContext }
  | { kind: 'syncWarning'; context: WorkspaceContext }
  | { kind: 'module'; context: WorkspaceContext; module: ModuleInfo }
  | { kind: 'tasksFolder'; context: WorkspaceContext; module: ModuleInfo; isRoot?: boolean }
  | { kind: 'taskGroup'; context: WorkspaceContext; module: ModuleInfo; group: string; tasks: BuildTaskInfo[]; isRoot?: boolean }
  | { kind: 'task'; context: WorkspaceContext; module: ModuleInfo; task: BuildTaskInfo; isRoot?: boolean }
  | { kind: 'depsFolder'; module: ModuleInfo }
  | { kind: 'depGroup'; module: ModuleInfo; name: string; dependencies: DependencyInfo[] }
  | { kind: 'unresolvedGroup'; module: ModuleInfo }
  | { kind: 'diagnostic'; diagnostic: BuildDiagnosticInfo }
  | { kind: 'depNode'; dep: DependencyInfo }
  | { kind: 'dep'; jarPath: string }
  | { kind: 'sourcesFolder'; module: ModuleInfo }
  | { kind: 'sourceRoot'; dirPath: string; isTest: boolean };

function normalizePathKey(p: string): string {
  const resolved = path.resolve(p);
  return process.platform === 'win32' ? resolved.toLowerCase() : resolved;
}

function findRootModule(context: WorkspaceContext): ModuleInfo | undefined {
  const rootKey = normalizePathKey(context.projectRoot);
  return context.modules.find(
    (m) => Boolean(m.rootDir) && normalizePathKey(m.rootDir) === rootKey
  );
}

function dependencyKey(dep: DependencyInfo): string {
  return [dep.groupId, dep.artifactId, dep.version, dep.jarPath ?? ''].join(':');
}

function dependencyCount(module: ModuleInfo): number {
  return module.dependencies?.length
    ? new Set(module.dependencies.map(dependencyKey)).size
    : module.classpath.length;
}

function dependencyGroups(module: ModuleInfo): Array<{
  name: string;
  dependencies: DependencyInfo[];
}> {
  const groups = new Map<string, Map<string, DependencyInfo>>();
  for (const dep of module.dependencies ?? []) {
    const name = dep.configurationName?.trim() || dep.scope?.trim();
    if (!name) {
      continue;
    }
    const grouped = groups.get(name) ?? new Map<string, DependencyInfo>();
    grouped.set(dependencyKey(dep), dep);
    groups.set(name, grouped);
  }
  return Array.from(groups.entries())
    .sort(([left], [right]) => left.localeCompare(right))
    .map(([name, dependencies]) => ({
      name,
      dependencies: Array.from(dependencies.values()).sort((a, b) =>
        `${a.groupId}:${a.artifactId}`.localeCompare(`${b.groupId}:${b.artifactId}`)
      ),
    }));
}

function unresolvedDependencies(module: ModuleInfo): DependencyInfo[] {
  return (module.dependencies ?? []).filter(
    (dependency) => !dependency.configurationName?.trim() && !dependency.scope?.trim()
  );
}

function hasUnresolvedOutput(module: ModuleInfo): boolean {
  return (module.diagnostics ?? []).some(
    (diagnostic) => diagnostic.code === 'UNRESOLVED_OUTPUT_DIR'
  );
}

function relativizeErrorPath(rawPath: string, projectRoot?: string): string {
  const cleaned = rawPath.trim().replace(/^file:\/\//i, '');
  if (projectRoot) {
    const absRoot = path.resolve(projectRoot);
    const absPath = path.resolve(cleaned);
    const rel = path.relative(absRoot, absPath);
    if (rel && !rel.startsWith('..') && !path.isAbsolute(rel)) {
      return rel.replace(/\\/g, '/');
    }
    if (absPath === absRoot) {
      return path.basename(absRoot);
    }
  }
  const parts = cleaned.replace(/\\/g, '/').split('/').filter(Boolean);
  return parts.length >= 2 ? parts.slice(-2).join('/') : (parts[0] ?? cleaned);
}

function formatCompactErrorSummary(
  errorSummary?: string,
  projectRoot?: string,
  maxLen = 140
): string {
  if (!errorSummary) {
    return '';
  }
  const lines = errorSummary
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line.length > 0);
  if (lines.length === 0) {
    return '';
  }

  let compactLocation: string | undefined;
  let diagnosticLine: string | undefined;
  for (const line of lines) {
    if (!compactLocation) {
      const fileMatch = /^(?:Build|Settings) file '([^']+)'(?: line:\s*(\d+))?/i.exec(line)
        ?? /^Script '([^']+)'(?: line:\s*(\d+))?/i.exec(line);
      if (fileMatch) {
        const rel = relativizeErrorPath(fileMatch[1], projectRoot);
        compactLocation = fileMatch[2] ? `${rel}:${fileMatch[2]}` : rel;
        continue;
      }
      const ktsMatch = /^e:\s+(?:file:\/\/)?(.+?):(\d+):(\d+):\s*(.+)$/.exec(line);
      if (ktsMatch) {
        const rel = relativizeErrorPath(ktsMatch[1], projectRoot);
        compactLocation = `${rel}:${ktsMatch[2]}:${ktsMatch[3]}`;
        diagnosticLine = ktsMatch[4].trim();
        break;
      }
    }
    if (!diagnosticLine) {
      if (line.startsWith('^ ')) {
        diagnosticLine = line.slice(2).trim();
      } else if (
        line.includes('Unresolved reference') ||
        line.startsWith('Expecting ') ||
        line.startsWith('Unexpected ') ||
        line.startsWith('Caused by:')
      ) {
        diagnosticLine = line;
      }
    }
  }

  let chosen: string;
  if (compactLocation && diagnosticLine) {
    chosen = `${compactLocation}: ${diagnosticLine}`;
  } else if (diagnosticLine) {
    chosen = diagnosticLine;
  } else if (compactLocation) {
    const rest = lines.find(
      (line) =>
        line !== 'Script compilation error:' &&
        !line.startsWith("Build file '") &&
        !line.startsWith("Settings file '") &&
        !line.startsWith("build file '") &&
        !line.startsWith("Script '")
    );
    chosen = rest ? `${compactLocation}: ${rest}` : compactLocation;
  } else {
    chosen = lines.find((line) => line !== 'Script compilation error:') ?? lines[0];
  }

  if (projectRoot) {
    const escapedRoot = projectRoot.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    chosen = chosen.replace(new RegExp(escapedRoot + '[\\\\/]?', 'g'), '');
  }
  return chosen.length > maxLen ? `${chosen.slice(0, maxLen - 3)}...` : chosen;
}

export class GradleTreeProvider implements vscode.TreeDataProvider<GradleNode> {
  private readonly onDidChangeTreeDataEmitter = new vscode.EventEmitter<GradleNode | undefined>();
  readonly onDidChangeTreeData = this.onDidChangeTreeDataEmitter.event;

  private workspaces: WorkspaceContext[] = [];
  private offlineMode = false;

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

  private countTasksForFolder(element: {
    context: WorkspaceContext;
    module: ModuleInfo;
    isRoot?: boolean;
  }): number {
    if (!element.isRoot) {
      return element.module.tasks?.length ?? 0;
    }
    const names = new Set<string>();
    for (const t of element.module.tasks ?? []) {
      names.add(t.name);
    }
    for (const m of element.context.modules ?? []) {
      for (const t of m.tasks ?? []) {
        names.add(t.name);
      }
    }
    return names.size;
  }

  setWorkspaces(contexts: WorkspaceContext[]): void {
    this.workspaces = contexts;
    this.onDidChangeTreeDataEmitter.fire(undefined);
  }

  dispose(): void {
    this.onDidChangeTreeDataEmitter.dispose();
  }

  getWorkspaces(): WorkspaceContext[] {
    return this.workspaces;
  }

  setOfflineMode(offline: boolean): void {
    this.offlineMode = offline;
    this.onDidChangeTreeDataEmitter.fire(undefined);
  }

  isOfflineMode(): boolean {
    return this.offlineMode;
  }

  getTreeItem(element: GradleNode): vscode.TreeItem {
    switch (element.kind) {
      case 'workspace': {
        const rootModule = findRootModule(element.context);
        const dirName = path.basename(element.context.projectRoot);
        const label = rootModule?.name?.trim() || dirName;
        const item = new vscode.TreeItem(
          label,
          vscode.TreeItemCollapsibleState.Expanded
        );
        if (element.context.stale) {
          const hasModules = element.context.modules.length > 0;
          const shortErr = formatCompactErrorSummary(
            element.context.syncError,
            element.context.projectRoot,
            140
          );
          item.description = hasModules
            ? (shortErr ? `sync failed (last good) · ${shortErr}` : 'sync failed (using last good)')
            : (shortErr ? `sync failed · ${shortErr}` : 'sync failed');
          const lastTime = element.context.lastSyncedAtEpochMs
            ? `\nLast good sync: ${new Date(element.context.lastSyncedAtEpochMs).toLocaleString()}`
            : '';
          const errLine = element.context.syncError || 'Gradle sync failed';
          item.tooltip = `${element.context.projectRoot}${lastTime}\nError: ${errLine}`;
          item.iconPath = this.customIcon(
            'warning',
            new vscode.ThemeIcon('warning', new vscode.ThemeColor('problemsWarningIcon.foreground'))
          );
        } else {
          item.description = this.offlineMode ? `${dirName} · --offline` : dirName;
          item.tooltip = element.context.projectRoot;
          item.iconPath = this.customIcon('gradle', new vscode.ThemeIcon('project'));
        }
        item.contextValue = 'gradleWorkspace';
        return item;
      }
      case 'syncWarning': {
        const err = element.context.syncError || 'Gradle sync failed';
        const firstLine =
          formatCompactErrorSummary(err, element.context.projectRoot, 140) || err;
        const hasModules = element.context.modules.length > 0;
        const item = new vscode.TreeItem(
          hasModules ? 'Sync failed (using last good config)' : 'Gradle sync failed',
          vscode.TreeItemCollapsibleState.None
        );
        item.description = firstLine;
        const lastTime = element.context.lastSyncedAtEpochMs
          ? `\nLast good sync: ${new Date(element.context.lastSyncedAtEpochMs).toLocaleString()}`
          : '';
        item.tooltip = `${err}${lastTime}\n\nClick to view KB Gradle output.`;
        item.iconPath = this.customIcon(
          'warning',
          new vscode.ThemeIcon('warning', new vscode.ThemeColor('problemsWarningIcon.foreground'))
        );
        item.command = {
          command: 'kb.gradle.showOutput',
          title: 'Show Gradle Output',
        };
        return item;
      }
      case 'module': {
        const item = new vscode.TreeItem(
          element.module.name,
          vscode.TreeItemCollapsibleState.Collapsed
        );
        const depCount = dependencyCount(element.module);
        const unresolved = hasUnresolvedOutput(element.module) ? ' · output unresolved' : '';
        item.description = `${depCount} deps${unresolved}`;
        item.tooltip = element.module.rootDir;
        item.iconPath = this.customIcon('gradle', new vscode.ThemeIcon('symbol-module'));
        item.contextValue = 'gradleModule';
        return item;
      }
      case 'tasksFolder': {
        const item = new vscode.TreeItem('Tasks', vscode.TreeItemCollapsibleState.Collapsed);
        item.description = `${this.countTasksForFolder(element)}`;
        item.iconPath = this.customIcon('taskGroup', new vscode.ThemeIcon('checklist'));
        return item;
      }
      case 'taskGroup': {
        const item = new vscode.TreeItem(element.group, vscode.TreeItemCollapsibleState.Collapsed);
        item.description = `${element.tasks.length}`;
        item.iconPath = this.customIcon('taskGroup', new vscode.ThemeIcon('folder'));
        return item;
      }
      case 'task': {
        const item = new vscode.TreeItem(element.task.name, vscode.TreeItemCollapsibleState.None);
        item.description = element.isRoot ? '' : element.task.path;
        item.tooltip = element.task.description || element.task.path;
        item.iconPath = this.customIcon('task', new vscode.ThemeIcon('gear'));
        item.contextValue = 'gradleTask';
        item.command = {
          command: 'kb.gradle.runTask',
          title: 'Run Gradle Task',
          arguments: [element],
        };
        return item;
      }
      case 'depsFolder': {
        const count = dependencyCount(element.module);
        const item = new vscode.TreeItem('Dependencies', vscode.TreeItemCollapsibleState.Collapsed);
        item.description = `${count}`;
        item.iconPath = this.customIcon('libraryFolder', new vscode.ThemeIcon('library'));
        return item;
      }
      case 'depGroup': {
        const item = new vscode.TreeItem(element.name, vscode.TreeItemCollapsibleState.Collapsed);
        item.description = `${element.dependencies.length}`;
        item.iconPath = this.customIcon('libraryFolder', new vscode.ThemeIcon('folder-library'));
        return item;
      }
      case 'unresolvedGroup': {
        const count = (element.module.diagnostics?.length ?? 0)
          + unresolvedDependencies(element.module).length;
        const item = new vscode.TreeItem('Unresolved', vscode.TreeItemCollapsibleState.Collapsed);
        item.description = `${count}`;
        item.iconPath = this.customIcon(
          'warning',
          new vscode.ThemeIcon('warning', new vscode.ThemeColor('problemsWarningIcon.foreground'))
        );
        return item;
      }
      case 'diagnostic': {
        const item = new vscode.TreeItem(
          element.diagnostic.code,
          vscode.TreeItemCollapsibleState.None
        );
        item.description = element.diagnostic.message;
        item.tooltip = element.diagnostic.message;
        item.iconPath = this.customIcon(
          'warning',
          new vscode.ThemeIcon('warning', new vscode.ThemeColor('problemsWarningIcon.foreground'))
        );
        return item;
      }
      case 'depNode': {
        const isProjectDependency =
          element.dep.groupId === 'project' || element.dep.type === 'project';
        const label = isProjectDependency
          ? element.dep.artifactId
          : [element.dep.groupId, element.dep.artifactId, element.dep.version]
              .filter((part) => part !== undefined && part !== null && String(part).trim() !== '')
              .join(':');
        const item = new vscode.TreeItem(label, vscode.TreeItemCollapsibleState.None);
        const scope = element.dep.scope ? `[${element.dep.scope}]` : '';
        item.description = isProjectDependency ? `project ${scope}`.trim() : scope;
        item.tooltip = element.dep.jarPath || label;
        item.iconPath = isProjectDependency
          ? this.customIcon('gradle', new vscode.ThemeIcon('symbol-module'))
          : this.customIcon('library', new vscode.ThemeIcon('file-zip'));
        return item;
      }
      case 'dep': {
        const item = new vscode.TreeItem(
          path.basename(element.jarPath),
          vscode.TreeItemCollapsibleState.None
        );
        item.tooltip = element.jarPath;
        item.iconPath = this.customIcon('library', new vscode.ThemeIcon('file-zip'));
        return item;
      }
      case 'sourcesFolder': {
        const count = element.module.sourceRoots.length + element.module.testSourceRoots.length;
        const item = new vscode.TreeItem('Source Roots', vscode.TreeItemCollapsibleState.Collapsed);
        item.description = `${count}`;
        item.iconPath = this.customIcon('folder', new vscode.ThemeIcon('folder-opened'));
        return item;
      }
      case 'sourceRoot': {
        const item = new vscode.TreeItem(
          path.basename(element.dirPath),
          vscode.TreeItemCollapsibleState.None
        );
        item.description = element.isTest ? 'test' : 'main';
        item.tooltip = element.dirPath;
        item.iconPath = this.customIcon(
          element.isTest ? 'testRoot' : 'sourceRoot',
          new vscode.ThemeIcon(element.isTest ? 'beaker' : 'code')
        );
        return item;
      }
    }
  }

  getChildren(element?: GradleNode): GradleNode[] {
    if (!element) {
      return this.workspaces.map((context) => ({ kind: 'workspace', context }));
    }
    switch (element.kind) {
      case 'workspace': {
        const rootModule = findRootModule(element.context);
        const subModules = rootModule
          ? element.context.modules.filter((m) => m !== rootModule)
          : element.context.modules;
        const taskSourceModule = rootModule ?? element.context.modules[0];
        const hasAnyTasks = Boolean(
          (taskSourceModule?.tasks?.length ?? 0) > 0 ||
          element.context.modules.some((m) => (m.tasks?.length ?? 0) > 0)
        );
        const children: GradleNode[] = [];
        if (element.context.stale && element.context.modules.length === 0) {
          children.push({
            kind: 'syncWarning',
            context: element.context,
          });
        }
        if (taskSourceModule && hasAnyTasks) {
          children.push({
            kind: 'tasksFolder',
            context: element.context,
            module: taskSourceModule,
            isRoot: true,
          });
        }
        if (rootModule) {
          const isSingleModule = subModules.length === 0;
          if (
            isSingleModule ||
            dependencyCount(rootModule) > 0 ||
            (rootModule.diagnostics?.length ?? 0) > 0
          ) {
            children.push({ kind: 'depsFolder', module: rootModule });
          }
          if (
            isSingleModule ||
            rootModule.sourceRoots.length + rootModule.testSourceRoots.length > 0
          ) {
            children.push({ kind: 'sourcesFolder', module: rootModule });
          }
        }
        for (const module of subModules) {
          children.push({ kind: 'module', context: element.context, module });
        }
        return children;
      }
      case 'module':
        return [
          { kind: 'tasksFolder', context: element.context, module: element.module },
          { kind: 'depsFolder', module: element.module },
          { kind: 'sourcesFolder', module: element.module },
        ];
      case 'tasksFolder': {
        let tasks = element.module.tasks ?? [];
        if (element.isRoot) {
          // Match IDEA's root Tasks node: include root tasks plus unique task names from subprojects
          // (running an unqualified task like `build`, `clean`, or `test` at root runs it across all subprojects).
          const byName = new Map<string, BuildTaskInfo>();
          for (const t of tasks) {
            if (!byName.has(t.name)) {
              byName.set(t.name, t);
            }
          }
          for (const m of element.context.modules ?? []) {
            for (const t of m.tasks ?? []) {
              if (!byName.has(t.name)) {
                byName.set(t.name, {
                  name: t.name,
                  path: t.name,
                  group: t.group,
                  description: t.description,
                });
              }
            }
          }
          tasks = Array.from(byName.values());
        }
        const groups = new Map<string, BuildTaskInfo[]>();
        for (const t of tasks) {
          const g = t.group || 'other';
          const list = groups.get(g) ?? [];
          list.push(t);
          groups.set(g, list);
        }
        return Array.from(groups.entries())
          .sort(([a], [b]) => a.localeCompare(b))
          .map(([group, groupTasks]) => ({
            kind: 'taskGroup',
            context: element.context,
            module: element.module,
            group,
            tasks: groupTasks.sort((a, b) => a.name.localeCompare(b.name)),
            isRoot: element.isRoot,
          }));
      }
      case 'taskGroup':
        return element.tasks.map((task) => ({
          kind: 'task',
          context: element.context,
          module: element.module,
          task,
          isRoot: element.isRoot,
        }));
      case 'depsFolder': {
        if ((element.module.dependencies && element.module.dependencies.length > 0)
          || (element.module.diagnostics && element.module.diagnostics.length > 0)) {
          const result: GradleNode[] = [];
          const unresolvedCount = (element.module.diagnostics?.length ?? 0)
            + unresolvedDependencies(element.module).length;
          if (unresolvedCount > 0) {
            result.push({ kind: 'unresolvedGroup', module: element.module });
          }
          result.push(...dependencyGroups(element.module).map((group) => ({
            kind: 'depGroup' as const,
            module: element.module,
            name: group.name,
            dependencies: group.dependencies,
          })));
          return result;
        }
        return element.module.classpath.map((jarPath) => ({ kind: 'dep', jarPath }));
      }
      case 'depGroup':
        return element.dependencies.map((dep) => ({ kind: 'depNode', dep }));
      case 'unresolvedGroup':
        return [
          ...(element.module.diagnostics ?? []).map((diagnostic) => ({
            kind: 'diagnostic' as const,
            diagnostic,
          })),
          ...unresolvedDependencies(element.module).map((dep) => ({
            kind: 'depNode' as const,
            dep,
          })),
        ];
      case 'sourcesFolder':
        return [
          ...element.module.sourceRoots.map(
            (dirPath): GradleNode => ({ kind: 'sourceRoot', dirPath, isTest: false })
          ),
          ...element.module.testSourceRoots.map(
            (dirPath): GradleNode => ({ kind: 'sourceRoot', dirPath, isTest: true })
          ),
        ];
      default:
        return [];
    }
  }
}

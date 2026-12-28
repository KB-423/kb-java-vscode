import * as path from 'path';
import * as vscode from 'vscode';
import type {
  BuildTaskInfo,
  DependencyInfo,
  ModuleInfo,
  PluginGoalInfo,
  PluginInfo,
  RepositoryInfo,
  WorkspaceContext,
} from '@kb-lang/workspace-protocol';

export type {
  BuildTaskInfo,
  DependencyInfo,
  ModuleInfo,
  PluginExecutionInfo,
  PluginGoalInfo,
  PluginInfo,
  RepositoryInfo,
  WorkspaceContext,
} from '@kb-lang/workspace-protocol';

export type MavenNode =
  | { kind: 'workspace'; context: WorkspaceContext }
  | { kind: 'syncWarning'; context: WorkspaceContext }
  | { kind: 'profilesFolder'; context: WorkspaceContext }
  | { kind: 'profile'; context: WorkspaceContext; profileId: string; active: boolean }
  | { kind: 'module'; context: WorkspaceContext; module: ModuleInfo }
  | {
      kind: 'moduleDirectoryGroup';
      context: WorkspaceContext;
      directory: string;
      modules: ModuleInfo[];
    }
  | { kind: 'lifecycleFolder'; context: WorkspaceContext; module: ModuleInfo; isRoot?: boolean }
  | { kind: 'goal'; context: WorkspaceContext; module: ModuleInfo; task: BuildTaskInfo; isRoot?: boolean }
  | { kind: 'pluginsFolder'; context: WorkspaceContext; module: ModuleInfo; isRoot?: boolean }
  | { kind: 'plugin'; context: WorkspaceContext; module: ModuleInfo; plugin: PluginInfo }
  | {
      kind: 'pluginGoal';
      context: WorkspaceContext;
      module: ModuleInfo;
      plugin: PluginInfo;
      goal: PluginGoalInfo;
    }
  | { kind: 'repositoriesFolder'; context: WorkspaceContext }
  | { kind: 'repository'; repository: RepositoryInfo }
  | { kind: 'depsFolder'; module: ModuleInfo }
  | { kind: 'depScopeGroup'; module: ModuleInfo; scope: string; dependencies: DependencyInfo[] }
  | {
      kind: 'depConflictGroup';
      module: ModuleInfo;
      conflicts: Array<{
        groupId: string;
        artifactId: string;
        versions: string[];
      }>;
    }
  | {
      kind: 'depConflict';
      conflict: {
        groupId: string;
        artifactId: string;
        versions: string[];
      };
    }
  | { kind: 'depNode'; dep: DependencyInfo }
  | { kind: 'dep'; jarPath: string }
  | { kind: 'sourcesFolder'; module: ModuleInfo }
  | { kind: 'sourceRoot'; dirPath: string; isTest: boolean };

const BASIC_PHASES = new Set([
  'clean',
  'validate',
  'compile',
  'test',
  'package',
  'verify',
  'install',
  'deploy',
  'site',
]);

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

function pluginGoals(plugin: PluginInfo): PluginGoalInfo[] {
  const goals = new Map<string, PluginGoalInfo>();
  for (const goal of plugin.goals ?? []) {
    goals.set(goal.goal, goal);
  }
  for (const execution of plugin.executions ?? []) {
    for (const goal of execution.goals ?? []) {
      if (!goals.has(goal)) {
        goals.set(goal, { goal, phase: execution.phase });
      }
    }
  }
  return Array.from(goals.values());
}

function dependencyScope(dependency: DependencyInfo): string {
  const scope = (dependency.scope ?? 'compile').toLowerCase();
  if (scope === 'provided' || scope === 'runtime' || scope === 'test') {
    return scope;
  }
  return scope === 'system' ? 'compile' : scope;
}

function dependencyConflicts(dependencies: DependencyInfo[]): Array<{
  groupId: string;
  artifactId: string;
  versions: string[];
}> {
  const versions = new Map<string, Set<string>>();
  const visit = (dependency: DependencyInfo): void => {
    const key = `${dependency.groupId}:${dependency.artifactId}`;
    const found = versions.get(key) ?? new Set<string>();
    if (dependency.version) {
      found.add(dependency.version);
    }
    versions.set(key, found);
    for (const child of dependency.children ?? []) {
      visit(child);
    }
  };
  for (const dependency of dependencies) {
    visit(dependency);
  }
  return Array.from(versions.entries())
    .filter(([, found]) => found.size > 1)
    .map(([key, found]) => {
      const separator = key.indexOf(':');
      return {
        groupId: key.substring(0, separator),
        artifactId: key.substring(separator + 1),
        versions: Array.from(found).sort(),
      };
    })
    .sort((left, right) =>
      `${left.groupId}:${left.artifactId}`.localeCompare(`${right.groupId}:${right.artifactId}`)
    );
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
  const diagnosticLine = lines.find(
    (line) =>
      line.startsWith('[FATAL]') ||
      line.startsWith('[ERROR]') ||
      line.startsWith('Caused by:')
  );
  let chosen = diagnosticLine ?? lines[0];
  if (projectRoot) {
    const escapedRoot = projectRoot.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    chosen = chosen.replace(new RegExp(escapedRoot + '[\\\\/]?', 'g'), '');
  }
  return chosen.length > maxLen ? `${chosen.slice(0, maxLen - 3)}...` : chosen;
}

export class MavenTreeProvider implements vscode.TreeDataProvider<MavenNode> {
  private readonly onDidChangeTreeDataEmitter = new vscode.EventEmitter<MavenNode | undefined>();
  readonly onDidChangeTreeData = this.onDidChangeTreeDataEmitter.event;

  private workspaces: WorkspaceContext[] = [];
  private skipTests = false;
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

  setWorkspaces(contexts: WorkspaceContext[]): void {
    this.workspaces = contexts;
    this.onDidChangeTreeDataEmitter.fire(undefined);
  }

  setActiveProfiles(projectRoot: string, activeProfiles: string[]): void {
    const normalizedRoot = path.resolve(projectRoot);
    let updated = false;
    this.workspaces = this.workspaces.map((ws) => {
      if (path.resolve(ws.projectRoot) !== normalizedRoot) {
        return ws;
      }
      updated = true;
      return {
        ...ws,
        activeProfiles: [...activeProfiles],
      };
    });
    if (updated) {
      this.onDidChangeTreeDataEmitter.fire(undefined);
    }
  }

  refresh(): void {
    this.onDidChangeTreeDataEmitter.fire(undefined);
  }

  dispose(): void {
    this.onDidChangeTreeDataEmitter.dispose();
  }

  getWorkspaces(): WorkspaceContext[] {
    return this.workspaces;
  }

  setSkipTests(skip: boolean): void {
    this.skipTests = skip;
    this.onDidChangeTreeDataEmitter.fire(undefined);
  }

  isSkipTests(): boolean {
    return this.skipTests;
  }

  setOfflineMode(offline: boolean): void {
    this.offlineMode = offline;
    this.onDidChangeTreeDataEmitter.fire(undefined);
  }

  isOfflineMode(): boolean {
    return this.offlineMode;
  }

  private showBasicPhases(): boolean {
    return vscode.workspace
      .getConfiguration('kb.maven')
      .get<boolean>('showBasicPhases', true);
  }

  private moduleDescription(module: ModuleInfo): string {
    const cfg = vscode.workspace.getConfiguration('kb.maven');
    const details: string[] = [];
    if (cfg.get<boolean>('showArtifactId', false)) {
      details.push(module.groupId ? `${module.groupId}:${module.name}` : module.name);
    }
    if (cfg.get<boolean>('showVersion', false) && module.version) {
      details.push(module.version);
    }
    const depCount = module.dependencies?.length || module.classpath.length;
    const pluginCount = module.plugins?.length ?? 0;
    details.push(`${depCount} deps`, `${pluginCount} plugins`);
    return details.join(' · ');
  }

  private groupModulesByDirectory(): boolean {
    return vscode.workspace
      .getConfiguration('kb.maven')
      .get<boolean>('groupModulesByDirectory', false);
  }

  getTreeItem(element: MavenNode): vscode.TreeItem {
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
          const errLine = element.context.syncError || 'Maven import failed';
          item.tooltip = `${element.context.projectRoot}${lastTime}\nError: ${errLine}`;
          item.iconPath = this.customIcon(
            'warning',
            new vscode.ThemeIcon('warning', new vscode.ThemeColor('problemsWarningIcon.foreground'))
          );
        } else {
          const flags: string[] = [];
          if (this.offlineMode) flags.push('-o');
          if (this.skipTests) flags.push('-DskipTests');
          item.description = flags.length > 0 ? `${dirName} · ${flags.join(' ')}` : dirName;
          item.tooltip = element.context.effectiveLocalRepository
            ? `${element.context.projectRoot}\nRepo: ${element.context.effectiveLocalRepository}`
            : element.context.projectRoot;
          item.iconPath = this.customIcon('mavenProject', new vscode.ThemeIcon('project'));
        }
        item.contextValue = 'mavenWorkspace';
        return item;
      }
      case 'syncWarning': {
        const err = element.context.syncError || 'Maven import failed';
        const firstLine =
          formatCompactErrorSummary(err, element.context.projectRoot, 140) || err;
        const hasModules = element.context.modules.length > 0;
        const item = new vscode.TreeItem(
          hasModules ? 'Sync failed (using last good config)' : 'Maven import failed',
          vscode.TreeItemCollapsibleState.None
        );
        item.description = firstLine;
        const lastTime = element.context.lastSyncedAtEpochMs
          ? `\nLast good sync: ${new Date(element.context.lastSyncedAtEpochMs).toLocaleString()}`
          : '';
        item.tooltip = `${err}${lastTime}\n\nClick to view KB Maven output.`;
        item.iconPath = this.customIcon(
          'warning',
          new vscode.ThemeIcon('warning', new vscode.ThemeColor('problemsWarningIcon.foreground'))
        );
        item.command = {
          command: 'kb.maven.showOutput',
          title: 'Show Maven Output',
        };
        return item;
      }
      case 'profilesFolder': {
        const available = element.context.availableProfiles ?? [];
        const activeSet = new Set(element.context.activeProfiles ?? []);
        const activeCount = available.filter((id) => activeSet.has(id)).length;
        const total = available.length;
        const item = new vscode.TreeItem('Profiles', vscode.TreeItemCollapsibleState.Collapsed);
        item.description = `${activeCount}/${total}`;
        item.iconPath = this.customIcon('mavenProfiles', new vscode.ThemeIcon('list-filter'));
        return item;
      }
      case 'profile': {
        const item = new vscode.TreeItem(element.profileId, vscode.TreeItemCollapsibleState.None);
        item.description = element.active ? 'active' : '';
        item.iconPath = this.customIcon(
          element.active ? 'checkBoxSelected' : 'checkBox',
          element.active
            ? new vscode.ThemeIcon('pass-filled', new vscode.ThemeColor('testing.iconPassed'))
            : new vscode.ThemeIcon(
                'circle-large-outline',
                new vscode.ThemeColor('descriptionForeground')
              )
        );
        item.contextValue = 'mavenProfile';
        item.command = {
          command: 'kb.maven.toggleProfile',
          title: 'Toggle Maven Profile',
          arguments: [element],
        };
        return item;
      }
      case 'module': {
        const item = new vscode.TreeItem(
          element.module.name,
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.description = this.moduleDescription(element.module);
        item.tooltip = element.module.rootDir;
        item.iconPath = this.customIcon('mavenProject', new vscode.ThemeIcon('symbol-module'));
        item.contextValue = 'mavenModule';
        return item;
      }
      case 'moduleDirectoryGroup': {
        const item = new vscode.TreeItem(
          element.directory,
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.description = `${element.modules.length}`;
        item.iconPath = this.customIcon(
          'mavenModule',
          new vscode.ThemeIcon('folder', new vscode.ThemeColor('symbolIcon.folderForeground'))
        );
        return item;
      }
      case 'lifecycleFolder': {
        const item = new vscode.TreeItem('Lifecycle', vscode.TreeItemCollapsibleState.Collapsed);
        const tasks = element.module.tasks ?? [];
        const visibleCount = this.showBasicPhases()
          ? tasks.filter((task) => BASIC_PHASES.has(task.name)).length
          : tasks.length;
        item.description = `${visibleCount}`;
        item.iconPath = this.customIcon('taskGroup', new vscode.ThemeIcon('debug-restart'));
        return item;
      }
      case 'goal': {
        const item = new vscode.TreeItem(element.task.name, vscode.TreeItemCollapsibleState.None);
        item.tooltip = element.task.description || element.task.path;
        const cfg = vscode.workspace.getConfiguration(
          'kb.maven',
          vscode.Uri.file(element.module.rootDir)
        );
        const hookLabels: string[] = [];
        if (cfg.get<string[]>('beforeBuildGoals', []).includes(element.task.path)) {
          hookLabels.push('Before');
        }
        if (cfg.get<string[]>('afterBuildGoals', []).includes(element.task.path)) {
          hookLabels.push('After');
        }
        item.description = hookLabels.length > 0
          ? `${hookLabels.join(' / ')} Build`
          : '';
        item.iconPath = this.customIcon('task', new vscode.ThemeIcon('gear'));
        item.contextValue = 'mavenGoal';
        item.command = {
          command: 'kb.maven.runGoal',
          title: 'Run Maven Goal',
          arguments: [element],
        };
        return item;
      }
      case 'pluginsFolder': {
        const count = element.module.plugins?.length ?? 0;
        const item = new vscode.TreeItem(
          'Plugins',
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.description = `${count}`;
        item.iconPath = this.customIcon('taskGroup', new vscode.ThemeIcon('extensions'));
        return item;
      }
      case 'plugin': {
        const goalCount = pluginGoals(element.plugin).length;
        const item = new vscode.TreeItem(
          element.plugin.artifactId,
          goalCount > 0
            ? vscode.TreeItemCollapsibleState.Collapsed
            : vscode.TreeItemCollapsibleState.None
        );
        const details = [
          element.plugin.version,
          goalCount > 0 ? `${goalCount} goal${goalCount === 1 ? '' : 's'}` : undefined,
        ].filter(Boolean);
        item.description = details.length > 0
          ? details.join(' · ')
          : element.plugin.lifecycleBinding
            ? 'default binding'
            : 'version managed';
        item.tooltip = [
          `${element.plugin.groupId}:${element.plugin.artifactId}${element.plugin.version ? `:${element.plugin.version}` : ''}`,
          element.plugin.lifecycleBinding ? 'Bound by the default Maven lifecycle' : undefined,
        ].filter(Boolean).join('\n');
        item.iconPath = this.customIcon('mavenPlugin', new vscode.ThemeIcon('package'));
        return item;
      }
      case 'pluginGoal': {
        const item = new vscode.TreeItem(
          element.goal.goal,
          vscode.TreeItemCollapsibleState.None
        );
        item.description = element.goal.phase ? `phase: ${element.goal.phase}` : '';
        item.tooltip = element.goal.description || `${element.plugin.artifactId}:${element.goal.goal}`;
        item.iconPath = this.customIcon('mavenPluginGoal', new vscode.ThemeIcon('play-circle'));
        item.contextValue = 'mavenPluginGoal';
        item.command = {
          command: 'kb.maven.runPluginGoal',
          title: 'Run Maven Plugin Goal',
          arguments: [element],
        };
        return item;
      }
      case 'repositoriesFolder': {
        const item = new vscode.TreeItem(
          'Repositories',
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.description = `${element.context.repositories?.length ?? 0}`;
        item.iconPath = this.customIcon('mavenProfiles', new vscode.ThemeIcon('database'));
        return item;
      }
      case 'repository': {
        const item = new vscode.TreeItem(
          element.repository.id,
          vscode.TreeItemCollapsibleState.None
        );
        item.description = element.repository.type;
        item.tooltip = [
          element.repository.url,
          `releases: ${element.repository.releasesEnabled !== false}`,
          `snapshots: ${element.repository.snapshotsEnabled !== false}`,
        ].join('\n');
        item.iconPath = this.customIcon(
          element.repository.type === 'local' ? 'mavenProject' : 'mavenPluginGoal',
          new vscode.ThemeIcon(element.repository.type === 'local' ? 'folder-library' : 'cloud')
        );
        item.contextValue = 'mavenRepository';
        return item;
      }
      case 'depsFolder': {
        const count = element.module.dependencies?.length || element.module.classpath.length;
        const item = new vscode.TreeItem('Dependencies', vscode.TreeItemCollapsibleState.Collapsed);
        item.description = `${count}`;
        item.iconPath = this.customIcon('libraryFolder', new vscode.ThemeIcon('library'));
        return item;
      }
      case 'depScopeGroup': {
        const item = new vscode.TreeItem(
          `${element.scope.charAt(0).toUpperCase()}${element.scope.slice(1)} Scope`,
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.description = `${element.dependencies.length}`;
        item.iconPath = this.customIcon('libraryFolder', new vscode.ThemeIcon('layers'));
        return item;
      }
      case 'depConflictGroup': {
        const item = new vscode.TreeItem(
          'Version Conflicts',
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.description = `${element.conflicts.length}`;
        item.iconPath = this.customIcon(
          'warning',
          new vscode.ThemeIcon('warning', new vscode.ThemeColor('problemsWarningIcon.foreground'))
        );
        return item;
      }
      case 'depConflict': {
        const item = new vscode.TreeItem(
          `${element.conflict.groupId}:${element.conflict.artifactId}`,
          vscode.TreeItemCollapsibleState.None
        );
        item.description = element.conflict.versions.join(', ');
        item.tooltip = `Resolved versions: ${element.conflict.versions.join(', ')}`;
        item.iconPath = this.customIcon(
          'warning',
          new vscode.ThemeIcon('warning', new vscode.ThemeColor('problemsWarningIcon.foreground'))
        );
        return item;
      }
      case 'depNode': {
        const hasChildren = (element.dep.children?.length ?? 0) > 0;
        const label = `${element.dep.groupId}:${element.dep.artifactId}:${element.dep.version}`;
        const item = new vscode.TreeItem(
          label,
          hasChildren ? vscode.TreeItemCollapsibleState.Collapsed : vscode.TreeItemCollapsibleState.None
        );
        const flags = [
          element.dep.direct ? 'direct' : 'transitive',
          element.dep.optional ? 'optional' : undefined,
          element.dep.classifier ? `classifier: ${element.dep.classifier}` : undefined,
          element.dep.type && element.dep.type !== 'jar' ? element.dep.type : undefined,
          element.dep.sourceJarPath ? undefined : 'no sources',
        ].filter(Boolean);
        item.description = flags.join(' · ');
        item.tooltip = [
          label,
          `scope: ${element.dep.scope || 'compile'}`,
          `type: ${element.dep.type || 'jar'}`,
          element.dep.direct ? 'direct dependency' : `transitive dependency (depth ${element.dep.depth ?? '?'})`,
          element.dep.exclusions?.length
            ? `exclusions: ${element.dep.exclusions.join(', ')}`
            : undefined,
          element.dep.jarPath,
        ].filter(Boolean).join('\n');
        item.iconPath = this.customIcon('library', new vscode.ThemeIcon('file-zip'));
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

  getChildren(element?: MavenNode): MavenNode[] {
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
        const children: MavenNode[] = [];
        if (element.context.stale && element.context.modules.length === 0) {
          children.push({ kind: 'syncWarning', context: element.context });
        }
        if ((element.context.availableProfiles?.length ?? 0) > 0) {
          children.push({ kind: 'profilesFolder', context: element.context });
        }
        if (taskSourceModule) {
          children.push({
            kind: 'lifecycleFolder',
            context: element.context,
            module: taskSourceModule,
            isRoot: true,
          });
          if ((taskSourceModule.plugins?.length ?? 0) > 0) {
            children.push({
              kind: 'pluginsFolder',
              context: element.context,
              module: taskSourceModule,
              isRoot: true,
            });
          }
        }
        if ((element.context.repositories?.length ?? 0) > 0) {
          children.push({ kind: 'repositoriesFolder', context: element.context });
        }
        if (rootModule) {
          const isSingleModule = subModules.length === 0;
          if (
            isSingleModule ||
            (rootModule.dependencies?.length ?? 0) > 0 ||
            rootModule.classpath.length > 0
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
        if (this.groupModulesByDirectory()) {
          const root = path.resolve(element.context.projectRoot);
          const groups = new Map<string, ModuleInfo[]>();
          for (const module of subModules) {
            const relative = path.relative(root, path.resolve(module.rootDir));
            const parent = relative && !relative.startsWith('..')
              ? path.dirname(relative)
              : '';
            const directory = parent && parent !== '.' ? parent : '';
            if (!directory) {
              children.push({ kind: 'module', context: element.context, module });
            } else {
              const modules = groups.get(directory) ?? [];
              modules.push(module);
              groups.set(directory, modules);
            }
          }
          for (const [directory, modules] of Array.from(groups.entries())
            .sort(([left], [right]) => left.localeCompare(right))) {
            children.push({
              kind: 'moduleDirectoryGroup',
              context: element.context,
              directory,
              modules,
            });
          }
        } else {
          for (const module of subModules) {
            children.push({ kind: 'module', context: element.context, module });
          }
        }
        return children;
      }
      case 'profilesFolder': {
        const activeSet = new Set(element.context.activeProfiles ?? []);
        return (element.context.availableProfiles ?? []).map((profileId) => ({
          kind: 'profile',
          context: element.context,
          profileId,
          active: activeSet.has(profileId),
        }));
      }
      case 'module':
        return [
          { kind: 'lifecycleFolder', context: element.context, module: element.module },
          ...((element.module.plugins?.length ?? 0) > 0
            ? [{
                kind: 'pluginsFolder' as const,
                context: element.context,
                module: element.module,
              }]
            : []),
          { kind: 'depsFolder', module: element.module },
          { kind: 'sourcesFolder', module: element.module },
        ];
      case 'moduleDirectoryGroup':
        return element.modules.map((module) => ({
          kind: 'module',
          context: element.context,
          module,
        }));
      case 'lifecycleFolder': {
        const tasks = element.module.tasks ?? [];
        const visibleTasks = this.showBasicPhases()
          ? tasks.filter((task) => BASIC_PHASES.has(task.name))
          : tasks;
        return visibleTasks.map((task) => ({
          kind: 'goal',
          context: element.context,
          module: element.module,
          task,
          isRoot: element.isRoot,
        }));
      }
      case 'pluginsFolder':
        return (element.module.plugins ?? []).map((plugin) => ({
          kind: 'plugin',
          context: element.context,
          module: element.module,
          plugin,
        }));
      case 'plugin':
        return pluginGoals(element.plugin).map((goal) => ({
          kind: 'pluginGoal' as const,
          context: element.context,
          module: element.module,
          plugin: element.plugin,
          goal,
        }));
      case 'repositoriesFolder': {
        const order: Record<string, number> = {
          local: 0,
          central: 1,
          remote: 2,
          plugin: 3,
        };
        return [...(element.context.repositories ?? [])]
          .sort((left, right) =>
            (order[left.type] ?? 4) - (order[right.type] ?? 4)
            || left.id.localeCompare(right.id)
          )
          .map((repository) => ({ kind: 'repository' as const, repository }));
      }
      case 'depsFolder': {
        if (element.module.dependencies && element.module.dependencies.length > 0) {
          const grouped = new Map<string, DependencyInfo[]>();
          for (const dependency of element.module.dependencies) {
            const scope = dependencyScope(dependency);
            const dependencies = grouped.get(scope) ?? [];
            dependencies.push(dependency);
            grouped.set(scope, dependencies);
          }
          const order = ['compile', 'runtime', 'provided', 'test'];
          const result: MavenNode[] = [];
          const conflicts = dependencyConflicts(element.module.dependencies);
          if (conflicts.length > 0) {
            result.push({
              kind: 'depConflictGroup',
              module: element.module,
              conflicts,
            });
          }
          for (const [scope, dependencies] of Array.from(grouped.entries())
            .sort(([left], [right]) => {
              const leftIndex = order.indexOf(left);
              const rightIndex = order.indexOf(right);
              return (leftIndex < 0 ? order.length : leftIndex)
                - (rightIndex < 0 ? order.length : rightIndex);
            })) {
            result.push({
              kind: 'depScopeGroup',
              module: element.module,
              scope,
              dependencies,
            });
          }
          return result;
        }
        return element.module.classpath.map((jarPath) => ({ kind: 'dep', jarPath }));
      }
      case 'depScopeGroup':
        return element.dependencies.map((dep) => ({ kind: 'depNode', dep }));
      case 'depConflictGroup':
        return element.conflicts.map((conflict) => ({ kind: 'depConflict', conflict }));
      case 'depNode':
        return (element.dep.children ?? []).map((dep) => ({ kind: 'depNode', dep }));
      case 'sourcesFolder':
        return [
          ...element.module.sourceRoots.map(
            (dirPath): MavenNode => ({ kind: 'sourceRoot', dirPath, isTest: false })
          ),
          ...element.module.testSourceRoots.map(
            (dirPath): MavenNode => ({ kind: 'sourceRoot', dirPath, isTest: true })
          ),
        ];
      default:
        return [];
    }
  }
}

import * as path from 'path';
import * as vscode from 'vscode';

export interface BuildTaskInfo {
  name: string;
  path: string;
  group: string;
  description?: string;
}

export interface DependencyInfo {
  groupId: string;
  artifactId: string;
  version: string;
  scope?: string;
  type?: string;
  classifier?: string;
  optional?: boolean;
  direct?: boolean;
  depth?: number;
  jarPath?: string;
  sourceJarPath?: string;
  exclusions?: string[];
  children?: DependencyInfo[];
}

export interface PluginExecutionInfo {
  id: string;
  phase?: string;
  goals: string[];
  inherited?: boolean;
}

export interface PluginInfo {
  groupId: string;
  artifactId: string;
  version?: string;
  lifecycleBinding?: boolean;
  executions: PluginExecutionInfo[];
}

export interface RepositoryInfo {
  id: string;
  url: string;
  layout?: string;
  type: string;
  releasesEnabled?: boolean;
  snapshotsEnabled?: boolean;
}

export interface ModuleInfo {
  name: string;
  rootDir: string;
  groupId?: string;
  version?: string;
  packaging?: string;
  sourceRoots: string[];
  testSourceRoots: string[];
  resourceRoots: string[];
  classpath: string[];
  runtimeClasspath?: string[];
  sourceJars: string[];
  tasks?: BuildTaskInfo[];
  dependencies?: DependencyInfo[];
  plugins?: PluginInfo[];
  outputDir?: string;
}

export interface WorkspaceContext {
  workspaceId: string;
  projectRoot: string;
  buildTool: string;
  targetJavaVersion?: string;
  modules: ModuleInfo[];
  availableProfiles?: string[];
  activeProfiles?: string[];
  effectiveLocalRepository?: string;
  repositories?: RepositoryInfo[];
  fromCache?: boolean;
  importDurationMs?: number;
}

export type MavenNode =
  | { kind: 'workspace'; context: WorkspaceContext }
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
  | {
      kind: 'lifecycleGroup';
      context: WorkspaceContext;
      module: ModuleInfo;
      group: string;
      tasks: BuildTaskInfo[];
      isRoot?: boolean;
    }
  | { kind: 'goal'; context: WorkspaceContext; module: ModuleInfo; task: BuildTaskInfo; isRoot?: boolean }
  | { kind: 'pluginsFolder'; context: WorkspaceContext; module: ModuleInfo; isRoot?: boolean }
  | { kind: 'plugin'; context: WorkspaceContext; module: ModuleInfo; plugin: PluginInfo }
  | {
      kind: 'pluginExecution';
      context: WorkspaceContext;
      module: ModuleInfo;
      plugin: PluginInfo;
      execution: PluginExecutionInfo;
    }
  | { kind: 'repositoriesFolder'; context: WorkspaceContext }
  | { kind: 'repositoryGroup'; context: WorkspaceContext; type: string; repositories: RepositoryInfo[] }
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

const DEFAULT_LIFECYCLE: BuildTaskInfo[] = [
  { name: 'pre-clean', path: 'pre-clean', group: 'clean', description: 'Execute before clean' },
  { name: 'clean', path: 'clean', group: 'clean', description: 'Clean build output' },
  { name: 'post-clean', path: 'post-clean', group: 'clean', description: 'Execute after clean' },
  { name: 'validate', path: 'validate', group: 'default', description: 'Validate project' },
  { name: 'initialize', path: 'initialize', group: 'default', description: 'Initialize build state' },
  { name: 'generate-sources', path: 'generate-sources', group: 'default', description: 'Generate source code' },
  { name: 'process-sources', path: 'process-sources', group: 'default', description: 'Process source code' },
  { name: 'generate-resources', path: 'generate-resources', group: 'default', description: 'Generate resources' },
  { name: 'process-resources', path: 'process-resources', group: 'default', description: 'Process resources' },
  { name: 'compile', path: 'compile', group: 'default', description: 'Compile main sources' },
  { name: 'process-classes', path: 'process-classes', group: 'default', description: 'Post-process classes' },
  { name: 'generate-test-sources', path: 'generate-test-sources', group: 'default', description: 'Generate test sources' },
  { name: 'process-test-sources', path: 'process-test-sources', group: 'default', description: 'Process test sources' },
  { name: 'generate-test-resources', path: 'generate-test-resources', group: 'default', description: 'Generate test resources' },
  { name: 'process-test-resources', path: 'process-test-resources', group: 'default', description: 'Process test resources' },
  { name: 'test-compile', path: 'test-compile', group: 'default', description: 'Compile tests' },
  { name: 'process-test-classes', path: 'process-test-classes', group: 'default', description: 'Post-process test classes' },
  { name: 'test', path: 'test', group: 'default', description: 'Run unit tests' },
  { name: 'prepare-package', path: 'prepare-package', group: 'default', description: 'Prepare package' },
  { name: 'package', path: 'package', group: 'default', description: 'Package artifact' },
  { name: 'pre-integration-test', path: 'pre-integration-test', group: 'default', description: 'Prepare integration tests' },
  { name: 'integration-test', path: 'integration-test', group: 'default', description: 'Run integration tests' },
  { name: 'post-integration-test', path: 'post-integration-test', group: 'default', description: 'Finalize integration tests' },
  { name: 'verify', path: 'verify', group: 'default', description: 'Verify artifact' },
  { name: 'install', path: 'install', group: 'default', description: 'Install to local repository' },
  { name: 'deploy', path: 'deploy', group: 'default', description: 'Deploy to remote repository' },
  { name: 'pre-site', path: 'pre-site', group: 'site', description: 'Prepare site generation' },
  { name: 'site', path: 'site', group: 'site', description: 'Generate project site' },
  { name: 'post-site', path: 'post-site', group: 'site', description: 'Finalize site generation' },
  { name: 'site-deploy', path: 'site-deploy', group: 'site', description: 'Deploy project site' },
];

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

const LIFECYCLE_LABELS: Record<string, string> = {
  clean: 'Clean Lifecycle',
  default: 'Default Lifecycle',
  site: 'Site Lifecycle',
};

function pluginGoalTask(plugin: PluginInfo, goal: string): BuildTaskInfo {
  const groupId = plugin.groupId || 'org.apache.maven.plugins';
  const version = plugin.version ? `:${plugin.version}` : '';
  return {
    name: goal,
    path: `${groupId}:${plugin.artifactId}${version}:${goal}`,
    group: 'plugin',
    description: `${plugin.artifactId}:${goal}`,
  };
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

export class MavenTreeProvider implements vscode.TreeDataProvider<MavenNode> {
  private readonly onDidChangeTreeDataEmitter = new vscode.EventEmitter<MavenNode | undefined>();
  readonly onDidChangeTreeData = this.onDidChangeTreeDataEmitter.event;

  private workspaces: WorkspaceContext[] = [];
  private skipTests = false;
  private offlineMode = false;

  setWorkspaces(contexts: WorkspaceContext[]): void {
    this.workspaces = contexts;
    this.onDidChangeTreeDataEmitter.fire(undefined);
  }

  refresh(): void {
    this.onDidChangeTreeDataEmitter.fire(undefined);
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
        const item = new vscode.TreeItem(
          path.basename(element.context.projectRoot),
          vscode.TreeItemCollapsibleState.Expanded
        );
        const flags: string[] = [];
        if (this.offlineMode) flags.push('-o');
        if (this.skipTests) flags.push('-DskipTests');
        item.description = flags.length > 0 ? `Maven (${flags.join(' ')})` : 'Maven';
        item.tooltip = element.context.effectiveLocalRepository
          ? `${element.context.projectRoot}\nRepo: ${element.context.effectiveLocalRepository}`
          : element.context.projectRoot;
        item.iconPath = new vscode.ThemeIcon('project');
        item.contextValue = 'mavenWorkspace';
        return item;
      }
      case 'profilesFolder': {
        const activeCount = element.context.activeProfiles?.length ?? 0;
        const total = element.context.availableProfiles?.length ?? 0;
        const item = new vscode.TreeItem('Profiles', vscode.TreeItemCollapsibleState.Collapsed);
        item.description = `${activeCount}/${total}`;
        item.iconPath = new vscode.ThemeIcon('list-filter');
        return item;
      }
      case 'profile': {
        const item = new vscode.TreeItem(element.profileId, vscode.TreeItemCollapsibleState.None);
        item.description = element.active ? 'active' : '';
        item.iconPath = new vscode.ThemeIcon(element.active ? 'pass-filled' : 'circle-large-outline');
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
        item.iconPath = new vscode.ThemeIcon('symbol-module');
        item.contextValue = 'mavenModule';
        return item;
      }
      case 'moduleDirectoryGroup': {
        const item = new vscode.TreeItem(
          element.directory,
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.description = `${element.modules.length}`;
        item.iconPath = new vscode.ThemeIcon('folder');
        return item;
      }
      case 'lifecycleFolder': {
        const label = element.isRoot ? 'Lifecycle (Global)' : 'Lifecycle';
        const item = new vscode.TreeItem(label, vscode.TreeItemCollapsibleState.Collapsed);
        item.iconPath = new vscode.ThemeIcon('debug-restart');
        return item;
      }
      case 'lifecycleGroup': {
        const item = new vscode.TreeItem(
          LIFECYCLE_LABELS[element.group] ?? element.group,
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.description = `${element.tasks.length}`;
        item.iconPath = new vscode.ThemeIcon('run');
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
        item.iconPath = new vscode.ThemeIcon('gear');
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
          element.isRoot ? 'Plugins (Global)' : 'Plugins',
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.description = `${count}`;
        item.iconPath = new vscode.ThemeIcon('extensions');
        return item;
      }
      case 'plugin': {
        const hasExecutions = (element.plugin.executions?.length ?? 0) > 0;
        const item = new vscode.TreeItem(
          element.plugin.artifactId,
          hasExecutions
            ? vscode.TreeItemCollapsibleState.Collapsed
            : vscode.TreeItemCollapsibleState.None
        );
        item.description = element.plugin.version
          ? element.plugin.version
          : element.plugin.lifecycleBinding
            ? 'default binding'
            : 'version managed';
        item.tooltip = [
          `${element.plugin.groupId}:${element.plugin.artifactId}${element.plugin.version ? `:${element.plugin.version}` : ''}`,
          element.plugin.lifecycleBinding ? 'Bound by the default Maven lifecycle' : undefined,
        ].filter(Boolean).join('\n');
        item.iconPath = new vscode.ThemeIcon('package');
        return item;
      }
      case 'pluginExecution': {
        const item = new vscode.TreeItem(
          element.execution.id || element.execution.phase || 'execution',
          (element.execution.goals?.length ?? 0) > 0
            ? vscode.TreeItemCollapsibleState.Collapsed
            : vscode.TreeItemCollapsibleState.None
        );
        item.description = element.execution.phase
          ? `phase: ${element.execution.phase}`
          : '';
        item.tooltip = `${element.plugin.artifactId}:${element.execution.goals.join(', ')}`;
        item.iconPath = new vscode.ThemeIcon('symbol-event');
        item.contextValue = 'mavenPluginExecution';
        return item;
      }
      case 'repositoriesFolder': {
        const item = new vscode.TreeItem(
          'Repositories',
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.description = `${element.context.repositories?.length ?? 0}`;
        item.iconPath = new vscode.ThemeIcon('database');
        return item;
      }
      case 'repositoryGroup': {
        const item = new vscode.TreeItem(
          element.type,
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.description = `${element.repositories.length}`;
        item.iconPath = new vscode.ThemeIcon('server');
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
        item.iconPath = new vscode.ThemeIcon(
          element.repository.type === 'local' ? 'folder-library' : 'cloud'
        );
        item.contextValue = 'mavenRepository';
        return item;
      }
      case 'depsFolder': {
        const count = element.module.dependencies?.length || element.module.classpath.length;
        const item = new vscode.TreeItem('Dependencies', vscode.TreeItemCollapsibleState.Collapsed);
        item.description = `${count}`;
        item.iconPath = new vscode.ThemeIcon('library');
        return item;
      }
      case 'depScopeGroup': {
        const item = new vscode.TreeItem(
          `${element.scope.charAt(0).toUpperCase()}${element.scope.slice(1)} Scope`,
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.description = `${element.dependencies.length}`;
        item.iconPath = new vscode.ThemeIcon('layers');
        return item;
      }
      case 'depConflictGroup': {
        const item = new vscode.TreeItem(
          'Version Conflicts',
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.description = `${element.conflicts.length}`;
        item.iconPath = new vscode.ThemeIcon('warning');
        return item;
      }
      case 'depConflict': {
        const item = new vscode.TreeItem(
          `${element.conflict.groupId}:${element.conflict.artifactId}`,
          vscode.TreeItemCollapsibleState.None
        );
        item.description = element.conflict.versions.join(', ');
        item.tooltip = `Resolved versions: ${element.conflict.versions.join(', ')}`;
        item.iconPath = new vscode.ThemeIcon('warning');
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
        item.iconPath = new vscode.ThemeIcon(element.dep.sourceJarPath ? 'file-code' : 'file-zip');
        return item;
      }
      case 'dep': {
        const item = new vscode.TreeItem(
          path.basename(element.jarPath),
          vscode.TreeItemCollapsibleState.None
        );
        item.tooltip = element.jarPath;
        item.iconPath = new vscode.ThemeIcon('file-zip');
        return item;
      }
      case 'sourcesFolder': {
        const count = element.module.sourceRoots.length + element.module.testSourceRoots.length;
        const item = new vscode.TreeItem('Source Roots', vscode.TreeItemCollapsibleState.Collapsed);
        item.description = `${count}`;
        item.iconPath = new vscode.ThemeIcon('folder-opened');
        return item;
      }
      case 'sourceRoot': {
        const item = new vscode.TreeItem(
          path.basename(element.dirPath),
          vscode.TreeItemCollapsibleState.None
        );
        item.description = element.isTest ? 'test' : 'main';
        item.tooltip = element.dirPath;
        item.iconPath = new vscode.ThemeIcon(element.isTest ? 'beaker' : 'code');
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
        const rootNorm = path.resolve(element.context.projectRoot);
        const rootModule =
          element.context.modules.find((m) => path.resolve(m.rootDir) === rootNorm) ??
          element.context.modules[0];
        const children: MavenNode[] = [];
        if ((element.context.availableProfiles?.length ?? 0) > 0) {
          children.push({ kind: 'profilesFolder', context: element.context });
        }
        if (rootModule) {
          children.push({
            kind: 'lifecycleFolder',
            context: element.context,
            module: rootModule,
            isRoot: true,
          });
          if ((rootModule.plugins?.length ?? 0) > 0) {
            children.push({
              kind: 'pluginsFolder',
              context: element.context,
              module: rootModule,
              isRoot: true,
            });
          }
        }
        if ((element.context.repositories?.length ?? 0) > 0) {
          children.push({ kind: 'repositoriesFolder', context: element.context });
        }
        if (this.groupModulesByDirectory()) {
          const root = path.resolve(element.context.projectRoot);
          const groups = new Map<string, ModuleInfo[]>();
          for (const module of element.context.modules) {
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
          for (const module of element.context.modules) {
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
        const tasks = element.module.tasks && element.module.tasks.length > 0
          ? element.module.tasks
          : DEFAULT_LIFECYCLE;
        const visibleTasks = this.showBasicPhases()
          ? tasks.filter((task) => BASIC_PHASES.has(task.name))
          : tasks;
        const groups = new Map<string, BuildTaskInfo[]>();
        for (const task of visibleTasks) {
          const group = task.group || 'default';
          const entries = groups.get(group) ?? [];
          entries.push(task);
          groups.set(group, entries);
        }
        const order = ['clean', 'default', 'site'];
        return Array.from(groups.entries())
          .sort(([left], [right]) => {
            const leftIndex = order.indexOf(left);
            const rightIndex = order.indexOf(right);
            return (leftIndex < 0 ? order.length : leftIndex)
              - (rightIndex < 0 ? order.length : rightIndex);
          })
          .map(([group, groupTasks]) => ({
            kind: 'lifecycleGroup',
            context: element.context,
            module: element.module,
            group,
            tasks: groupTasks,
            isRoot: element.isRoot,
          }));
      }
      case 'lifecycleGroup':
        return element.tasks.map((task) => ({
          kind: 'goal',
          context: element.context,
          module: element.module,
          task,
          isRoot: element.isRoot,
        }));
      case 'pluginsFolder':
        return (element.module.plugins ?? []).map((plugin) => ({
          kind: 'plugin',
          context: element.context,
          module: element.module,
          plugin,
        }));
      case 'plugin':
        return (element.plugin.executions ?? []).map((execution) => ({
          kind: 'pluginExecution',
          context: element.context,
          module: element.module,
          plugin: element.plugin,
          execution,
        }));
      case 'pluginExecution':
        return (element.execution.goals ?? []).map((goal) => ({
          kind: 'goal',
          context: element.context,
          module: element.module,
          task: pluginGoalTask(element.plugin, goal),
        }));
      case 'repositoriesFolder': {
        const repositories = element.context.repositories ?? [];
        const result: MavenNode[] = repositories
          .filter((repository) => repository.type === 'local')
          .map((repository) => ({ kind: 'repository', repository }));
        const groups: Array<[string, string]> = [
          ['central', 'Central'],
          ['remote', 'Remote Repositories'],
          ['plugin', 'Plugin Repositories'],
        ];
        for (const [type, label] of groups) {
          const matching = repositories.filter((repository) => repository.type === type);
          if (matching.length > 0) {
            result.push({
              kind: 'repositoryGroup',
              context: element.context,
              type: label,
              repositories: matching,
            });
          }
        }
        return result;
      }
      case 'repositoryGroup':
        return element.repositories.map((repository) => ({ kind: 'repository', repository }));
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

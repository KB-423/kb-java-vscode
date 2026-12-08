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
  jarPath?: string;
  sourceJarPath?: string;
  children?: DependencyInfo[];
}

export interface ModuleInfo {
  name: string;
  rootDir: string;
  sourceRoots: string[];
  testSourceRoots: string[];
  resourceRoots: string[];
  classpath: string[];
  runtimeClasspath?: string[];
  sourceJars: string[];
  tasks?: BuildTaskInfo[];
  dependencies?: DependencyInfo[];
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
  fromCache?: boolean;
  importDurationMs?: number;
}

export type MavenNode =
  | { kind: 'workspace'; context: WorkspaceContext }
  | { kind: 'profilesFolder'; context: WorkspaceContext }
  | { kind: 'profile'; context: WorkspaceContext; profileId: string; active: boolean }
  | { kind: 'module'; context: WorkspaceContext; module: ModuleInfo }
  | { kind: 'lifecycleFolder'; context: WorkspaceContext; module: ModuleInfo; isRoot?: boolean }
  | { kind: 'goal'; context: WorkspaceContext; module: ModuleInfo; task: BuildTaskInfo; isRoot?: boolean }
  | { kind: 'depsFolder'; module: ModuleInfo }
  | { kind: 'depNode'; dep: DependencyInfo }
  | { kind: 'dep'; jarPath: string }
  | { kind: 'sourcesFolder'; module: ModuleInfo }
  | { kind: 'sourceRoot'; dirPath: string; isTest: boolean };

const DEFAULT_LIFECYCLE: BuildTaskInfo[] = [
  { name: 'clean', path: 'clean', group: 'lifecycle', description: 'Clean build output' },
  { name: 'validate', path: 'validate', group: 'lifecycle', description: 'Validate project' },
  { name: 'compile', path: 'compile', group: 'lifecycle', description: 'Compile main sources' },
  { name: 'test', path: 'test', group: 'lifecycle', description: 'Run unit tests' },
  { name: 'package', path: 'package', group: 'lifecycle', description: 'Package artifact' },
  { name: 'verify', path: 'verify', group: 'lifecycle', description: 'Run integration checks' },
  { name: 'install', path: 'install', group: 'lifecycle', description: 'Install to local ~/.m2' },
  { name: 'site', path: 'site', group: 'lifecycle', description: 'Generate project site' },
];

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
        const depCount = element.module.dependencies?.length || element.module.classpath.length;
        item.description = `${depCount} deps`;
        item.tooltip = element.module.rootDir;
        item.iconPath = new vscode.ThemeIcon('symbol-module');
        item.contextValue = 'mavenModule';
        return item;
      }
      case 'lifecycleFolder': {
        const label = element.isRoot ? 'Lifecycle (Global)' : 'Lifecycle';
        const item = new vscode.TreeItem(label, vscode.TreeItemCollapsibleState.Collapsed);
        item.iconPath = new vscode.ThemeIcon('debug-restart');
        return item;
      }
      case 'goal': {
        const item = new vscode.TreeItem(element.task.name, vscode.TreeItemCollapsibleState.None);
        item.tooltip = element.task.description || element.task.path;
        item.iconPath = new vscode.ThemeIcon('gear');
        item.contextValue = 'mavenGoal';
        item.command = {
          command: 'kb.maven.runGoal',
          title: 'Run Maven Goal',
          arguments: [element],
        };
        return item;
      }
      case 'depsFolder': {
        const count = element.module.dependencies?.length || element.module.classpath.length;
        const item = new vscode.TreeItem('Dependencies', vscode.TreeItemCollapsibleState.Collapsed);
        item.description = `${count}`;
        item.iconPath = new vscode.ThemeIcon('library');
        return item;
      }
      case 'depNode': {
        const hasChildren = (element.dep.children?.length ?? 0) > 0;
        const label = `${element.dep.groupId}:${element.dep.artifactId}:${element.dep.version}`;
        const item = new vscode.TreeItem(
          label,
          hasChildren ? vscode.TreeItemCollapsibleState.Collapsed : vscode.TreeItemCollapsibleState.None
        );
        item.description = element.dep.scope ? `[${element.dep.scope}]` : '';
        item.tooltip = element.dep.jarPath || label;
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
        }
        for (const module of element.context.modules) {
          children.push({ kind: 'module', context: element.context, module });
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
          { kind: 'depsFolder', module: element.module },
          { kind: 'sourcesFolder', module: element.module },
        ];
      case 'lifecycleFolder': {
        const tasks = element.module.tasks && element.module.tasks.length > 0
          ? element.module.tasks
          : DEFAULT_LIFECYCLE;
        return tasks.map((task) => ({
          kind: 'goal',
          context: element.context,
          module: element.module,
          task,
          isRoot: element.isRoot,
        }));
      }
      case 'depsFolder': {
        if (element.module.dependencies && element.module.dependencies.length > 0) {
          return element.module.dependencies.map((dep) => ({ kind: 'depNode', dep }));
        }
        return element.module.classpath.map((jarPath) => ({ kind: 'dep', jarPath }));
      }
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

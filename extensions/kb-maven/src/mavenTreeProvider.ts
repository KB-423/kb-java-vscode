import * as path from 'path';
import * as vscode from 'vscode';

export interface BuildTaskInfo {
  name: string;
  path: string;
  group: string;
  description?: string;
}

export interface ModuleInfo {
  name: string;
  rootDir: string;
  sourceRoots: string[];
  testSourceRoots: string[];
  resourceRoots: string[];
  classpath: string[];
  sourceJars: string[];
  tasks?: BuildTaskInfo[];
  outputDir?: string;
}

export interface WorkspaceContext {
  workspaceId: string;
  projectRoot: string;
  buildTool: string;
  targetJavaVersion?: string;
  modules: ModuleInfo[];
}

export type MavenNode =
  | { kind: 'workspace'; context: WorkspaceContext }
  | { kind: 'module'; context: WorkspaceContext; module: ModuleInfo }
  | { kind: 'lifecycleFolder'; context: WorkspaceContext; module: ModuleInfo; isRoot?: boolean }
  | { kind: 'goal'; context: WorkspaceContext; module: ModuleInfo; task: BuildTaskInfo; isRoot?: boolean }
  | { kind: 'depsFolder'; module: ModuleInfo }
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

  setWorkspaces(contexts: WorkspaceContext[]): void {
    this.workspaces = contexts;
    this.onDidChangeTreeDataEmitter.fire(undefined);
  }

  setSkipTests(skip: boolean): void {
    this.skipTests = skip;
    this.onDidChangeTreeDataEmitter.fire(undefined);
  }

  isSkipTests(): boolean {
    return this.skipTests;
  }

  getTreeItem(element: MavenNode): vscode.TreeItem {
    switch (element.kind) {
      case 'workspace': {
        const item = new vscode.TreeItem(
          path.basename(element.context.projectRoot),
          vscode.TreeItemCollapsibleState.Expanded
        );
        item.description = this.skipTests ? 'Maven (-DskipTests)' : 'Maven';
        item.tooltip = element.context.projectRoot;
        item.iconPath = new vscode.ThemeIcon('project');
        item.contextValue = 'mavenWorkspace';
        return item;
      }
      case 'module': {
        const item = new vscode.TreeItem(
          element.module.name,
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.description = `${element.module.classpath.length} deps`;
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
        const item = new vscode.TreeItem('Dependencies', vscode.TreeItemCollapsibleState.Collapsed);
        item.description = `${element.module.classpath.length}`;
        item.iconPath = new vscode.ThemeIcon('library');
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
        if (rootModule) {
          children.push({
            kind: 'lifecycleFolder',
            context: element.context,
            module: rootModule,
            isRoot: true,
          });
          if (rootModule.classpath.length > 0) {
            children.push({ kind: 'depsFolder', module: rootModule });
          }
          if (rootModule.sourceRoots.length + rootModule.testSourceRoots.length > 0) {
            children.push({ kind: 'sourcesFolder', module: rootModule });
          }
        }
        for (const mod of element.context.modules) {
          if (path.resolve(mod.rootDir) !== rootNorm) {
            children.push({ kind: 'module', context: element.context, module: mod });
          }
        }
        return children;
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
      case 'depsFolder':
        return element.module.classpath.map((jarPath) => ({ kind: 'dep', jarPath }));
      case 'sourcesFolder':
        return [
          ...element.module.sourceRoots.map((dirPath) => ({
            kind: 'sourceRoot' as const,
            dirPath,
            isTest: false,
          })),
          ...element.module.testSourceRoots.map((dirPath) => ({
            kind: 'sourceRoot' as const,
            dirPath,
            isTest: true,
          })),
        ];
      default:
        return [];
    }
  }
}

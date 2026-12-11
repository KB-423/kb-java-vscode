import type * as vscode from 'vscode';

export type BuildSource = 'gradle' | 'maven';
export type ModuleLanguage = 'java' | 'kotlin';

export interface BuildTaskInfo {
  name: string;
  path: string;
  group: string;
  description?: string;
}

export interface BuildDiagnosticInfo {
  code: string;
  severity?: 'error' | 'warning' | 'info' | 'ERROR' | 'WARNING' | 'INFO';
  message: string;
}

export interface DependencyInfo {
  groupId: string;
  artifactId: string;
  version: string;
  scope?: string;
  configurationName?: string;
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

export interface PluginGoalInfo {
  goal: string;
  description?: string;
  phase?: string;
}

export interface PluginInfo {
  groupId: string;
  artifactId: string;
  version?: string;
  lifecycleBinding?: boolean;
  executions: PluginExecutionInfo[];
  goals?: PluginGoalInfo[];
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
  generatedSourceRoots?: string[];
  testGeneratedSourceRoots?: string[];
  resourceRoots: string[];
  classpath: string[];
  runtimeClasspath?: string[];
  testClasspath?: string[];
  testRuntimeClasspath?: string[];
  sourceJars: string[];
  annotationProcessorPath?: string[];
  classesDirs?: string[];
  testClassesDirs?: string[];
  resourcesDir?: string;
  tasks?: BuildTaskInfo[];
  dependencies?: DependencyInfo[];
  plugins?: PluginInfo[];
  diagnostics?: BuildDiagnosticInfo[];
  activeVariant?: string;
  availableVariants?: string[];
  languages?: ModuleLanguage[];
  outputDir?: string;
}

export interface WorkspaceContext {
  workspaceId: string;
  projectRoot: string;
  buildTool: BuildSource;
  targetJavaVersion?: string;
  modules: ModuleInfo[];
  scriptClasspath?: string[];
  availableProfiles?: string[];
  activeProfiles?: string[];
  effectiveLocalRepository?: string;
  repositories?: RepositoryInfo[];
  fromCache?: boolean;
  importDurationMs?: number;
  /** Assigned by the sticky bus when omitted by a producer. */
  revision?: number;
}

export interface WorkspaceSubscribeOptions {
  sources?: BuildSource[];
  replay?: boolean;
}

export interface LanguagePluginRegistration {
  pluginId: string;
  pluginDir: string;
  mainClass?: string;
  languages: string[];
  extensions: string[];
  uriSchemes?: string[];
  lazy?: boolean;
}

export interface KbWorkspaceBusApi {
  readonly apiVersion: number;
  publishWorkspace(context: WorkspaceContext): void;
  clearWorkspace(rootPath: string, source: BuildSource): void;
  getWorkspace(rootPath: string, source?: BuildSource): WorkspaceContext | undefined;
  getAllWorkspaces(sources?: BuildSource[]): WorkspaceContext[];
  subscribeWorkspace(
    listener: (context: WorkspaceContext) => void,
    options?: WorkspaceSubscribeOptions
  ): vscode.Disposable;
  registerLanguagePlugin?(registration: LanguagePluginRegistration): vscode.Disposable;
  getRegisteredLanguagePlugins?(): LanguagePluginRegistration[];
  isUnifiedJvmServerEnabled?(): boolean;
  sendJvmRequest?<R>(method: string, params?: unknown): Promise<R | undefined>;
  sendJvmNotification?(method: string, params?: unknown): void;
}

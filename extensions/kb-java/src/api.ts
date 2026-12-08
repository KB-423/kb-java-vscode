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
  runtimeClasspath?: string[];
  sourceJars: string[];
  tasks?: BuildTaskInfo[];
  outputDir?: string;
}

export interface WorkspaceContext {
  workspaceId: string;
  projectRoot: string;
  buildTool: 'gradle' | 'maven' | 'unmanaged' | string;
  targetJavaVersion?: string;
  modules: ModuleInfo[];
}

export interface KbJavaExtensionApi {
  readonly apiVersion: number;
  updateWorkspace(context: WorkspaceContext): void;
  removeWorkspace(workspaceId: string): void;
  onDidChangeWorkspace?: (listener: (workspaceId: string) => void) => void;
}

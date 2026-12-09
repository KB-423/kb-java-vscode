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
  testClasspath?: string[];
  testRuntimeClasspath?: string[];
  sourceJars: string[];
  classesDirs?: string[];
  resourcesDir?: string;
  tasks?: BuildTaskInfo[];
  diagnostics?: Array<{
    code: string;
    severity?: string;
    message: string;
  }>;
  activeVariant?: string;
  availableVariants?: string[];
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

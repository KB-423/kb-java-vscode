import * as fs from 'fs';
import * as path from 'path';
import type { DependencyInfo, ModuleInfo, WorkspaceContext } from './api';

const GRADLE_PROJECT_GROUP = 'project';

function resolveWorkspaceModuleTarget(
  byName: Map<string, ModuleInfo>,
  byCoordinates: Map<string, ModuleInfo>,
  dep: DependencyInfo | undefined
): ModuleInfo | undefined {
  if (!dep) {
    return undefined;
  }
  if (dep.groupId === GRADLE_PROJECT_GROUP) {
    return dep.artifactId ? byName.get(dep.artifactId) : undefined;
  }
  if (!dep.groupId || !dep.artifactId) {
    return undefined;
  }
  return byCoordinates.get(`${dep.groupId}:${dep.artifactId}`);
}

/**
 * Returns the target module followed by all workspace modules it transitively depends on.
 * Mirrors {@code WorkspaceIndex#collectVisibleModules} on the JVM backend so unrelated sibling
 * applications in a multi-module reactor do not leak their classes/resources onto the launch CP.
 *
 * When {@code mod.dependencies} is undefined (legacy/synthetic workspace without dependency metadata),
 * falls back to all workspace modules to preserve compatibility.
 */
export function collectVisibleLaunchModules(
  ws: WorkspaceContext,
  mod: ModuleInfo | undefined,
  includeTestDeps = false
): ModuleInfo[] {
  if (!mod) {
    return ws.modules;
  }
  if (mod.dependencies === undefined) {
    return [mod, ...ws.modules.filter((m) => m !== mod)];
  }

  const byName = new Map<string, ModuleInfo>();
  const byCoordinates = new Map<string, ModuleInfo>();
  for (const candidate of ws.modules) {
    byName.set(candidate.name, candidate);
    if (candidate.groupId && candidate.name) {
      const coord = `${candidate.groupId}:${candidate.name}`;
      if (!byCoordinates.has(coord)) {
        byCoordinates.set(coord, candidate);
      }
    }
  }

  const visible: ModuleInfo[] = [mod];
  const visited = new Set<string>([mod.name]);
  const queue: Array<{ module: ModuleInfo; isRoot: boolean }> = [{ module: mod, isRoot: true }];

  const walkDeps = (deps: DependencyInfo[] | undefined, allowTestScope: boolean): void => {
    if (!deps) {
      return;
    }
    for (const dep of deps) {
      if (!dep) {
        continue;
      }
      const scope = (dep.scope ?? '').toLowerCase();
      if (!allowTestScope && scope === 'test') {
        continue;
      }
      const target = resolveWorkspaceModuleTarget(byName, byCoordinates, dep);
      if (target && !visited.has(target.name)) {
        visited.add(target.name);
        visible.push(target);
        queue.push({ module: target, isRoot: false });
      }
      if (dep.children && dep.children.length > 0) {
        walkDeps(dep.children, allowTestScope);
      }
    }
  };

  while (queue.length > 0) {
    const current = queue.shift()!;
    walkDeps(current.module.dependencies, current.isRoot && includeTestDeps);
  }

  return visible;
}

export function collectLaunchClassPaths(
  ws: WorkspaceContext,
  mod?: ModuleInfo,
  isTestSource = false
): string[] {
  const cpSet = new Set<string>();
  const addIfExists = (p?: string): void => {
    if (p && fs.existsSync(p)) {
      cpSet.add(path.resolve(p));
    }
  };

  const addModuleTestOutput = (m: ModuleInfo): void => {
    const testCandidates = new Set<string>();
    for (const testDir of m.testClassesDirs ?? []) {
      testCandidates.add(testDir);
    }
    if (m.rootDir) {
      testCandidates.add(path.join(m.rootDir, 'target', 'test-classes'));
      testCandidates.add(path.join(m.rootDir, 'build', 'classes', 'java', 'test'));
      testCandidates.add(path.join(m.rootDir, 'build', 'classes', 'kotlin', 'test'));
    }
    for (const candidate of testCandidates) {
      addIfExists(candidate);
    }
  };

  const addModuleOutput = (m: ModuleInfo): void => {
    const outputCandidates = new Set<string>();
    if (m.outputDir) {
      outputCandidates.add(m.outputDir);
    }
    for (const classesDir of m.classesDirs ?? []) {
      outputCandidates.add(classesDir);
    }
    if (m.rootDir) {
      outputCandidates.add(path.join(m.rootDir, 'build', 'classes', 'java', 'main'));
      outputCandidates.add(path.join(m.rootDir, 'build', 'classes', 'kotlin', 'main'));
      outputCandidates.add(path.join(m.rootDir, 'target', 'classes'));
    }
    let addedOutput = false;
    for (const candidate of outputCandidates) {
      if (fs.existsSync(candidate)) {
        addIfExists(candidate);
        addedOutput = true;
      }
    }
    if (!addedOutput) {
      // Maven resources are already copied & filtered into target/classes; do NOT add raw src/main/resources
      // alongside target/classes or MyBatis/Spring will scan duplicate XML/YAML resources.
      // Gradle projects always delegate execution to Gradle directly.
      for (const r of m.resourceRoots ?? []) {
        addIfExists(r);
      }
    }
  };

  if (mod && isTestSource) {
    addModuleTestOutput(mod);
  }
  const visibleModules = collectVisibleLaunchModules(ws, mod, isTestSource);
  for (const m of visibleModules) {
    addModuleOutput(m);
  }

  // Launch uses runtime classpath; semantic analysis/compilation uses the compile-oriented classpath.
  const runtimeEntries = (m: ModuleInfo): string[] =>
    isTestSource && m.testRuntimeClasspath && m.testRuntimeClasspath.length > 0
      ? m.testRuntimeClasspath
      : m.runtimeClasspath && m.runtimeClasspath.length > 0
        ? m.runtimeClasspath
        : isTestSource && m.testClasspath && m.testClasspath.length > 0
          ? m.testClasspath
          : m.classpath;
  const jarModules = mod && runtimeEntries(mod).length > 0 ? [mod] : visibleModules;
  for (const m of jarModules) {
    for (const entry of runtimeEntries(m)) {
      addIfExists(entry);
    }
  }
  return Array.from(cpSet);
}

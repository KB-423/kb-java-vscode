import { build } from 'esbuild';
import { createRequire } from 'node:module';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const extensionsRoot = path.resolve(scriptDir, '..');
const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'kb-workspace-bus-test-'));
const bundleFile = path.join(tempDir, 'workspaceBus.cjs');
const nodeRequire = createRequire(import.meta.url);
const moduleLoader = nodeRequire('node:module');
const originalLoad = moduleLoader._load;

class MockEventEmitter {
  constructor() {
    this.listeners = new Set();
    this.event = (listener) => {
      this.listeners.add(listener);
      return { dispose: () => this.listeners.delete(listener) };
    };
  }

  fire(value) {
    for (const listener of [...this.listeners]) {
      listener(value);
    }
  }

  dispose() {
    this.listeners.clear();
  }
}

function workspace(projectRoot, buildTool, revision) {
  return {
    workspaceId: projectRoot,
    projectRoot,
    buildTool,
    revision,
    modules: [{
      name: path.basename(projectRoot),
      rootDir: projectRoot,
      sourceRoots: [],
      testSourceRoots: [],
      resourceRoots: [],
      classpath: [],
      sourceJars: [],
      languages: [buildTool === 'gradle' ? 'kotlin' : 'java'],
    }],
  };
}

try {
  await build({
    entryPoints: [path.join(extensionsRoot, 'kb-workspace', 'src', 'extension.ts')],
    outfile: bundleFile,
    bundle: true,
    format: 'cjs',
    platform: 'node',
    external: ['vscode'],
    logLevel: 'silent',
  });

  moduleLoader._load = function loadWithVscodeStub(request, parent, isMain) {
    if (request === 'vscode') {
      return { EventEmitter: MockEventEmitter };
    }
    return originalLoad.call(this, request, parent, isMain);
  };

  const { activate } = nodeRequire(bundleFile);
  for (const extension of ['kb-java', 'kb-gradle', 'kb-maven']) {
    const manifest = JSON.parse(
      fs.readFileSync(path.join(extensionsRoot, extension, 'package.json'), 'utf8')
    );
    if (!manifest.extensionDependencies?.includes('kb-lang.kb-workspace')) {
      throw new Error(`${extension} does not depend on kb-lang.kb-workspace`);
    }
  }
  const context = { subscriptions: [] };
  const bus = activate(context);
  const gradle = workspace('/project/gradle', 'gradle', 1);
  const maven = workspace('/project/maven', 'maven', 2);
  bus.publishWorkspace(gradle);
  bus.publishWorkspace(maven);

  const gradleReplay = [];
  const gradleSubscription = bus.subscribeWorkspace(
    (snapshot) => gradleReplay.push(snapshot),
    { sources: ['gradle'], replay: true }
  );
  if (gradleReplay.length !== 1 || gradleReplay[0].buildTool !== 'gradle') {
    throw new Error('Sticky bus replay did not filter sources correctly');
  }

  const all = [];
  bus.subscribeWorkspace((snapshot) => all.push(snapshot), { replay: true });
  if (all.length !== 2) {
    throw new Error(`Expected 2 replayed workspaces, got ${all.length}`);
  }

  const updatedGradle = workspace('/project/gradle', 'gradle', 3);
  bus.publishWorkspace(updatedGradle);
  if (gradleReplay.at(-1)?.revision !== 3) {
    throw new Error('Active subscriber did not receive the updated Gradle snapshot');
  }

  const lateReplay = [];
  bus.subscribeWorkspace((snapshot) => lateReplay.push(snapshot), {
    sources: ['gradle'],
    replay: true,
  });
  if (lateReplay.length !== 1 || lateReplay[0].revision !== 3) {
    throw new Error('Late subscriber did not receive the latest sticky snapshot');
  }

  gradleSubscription.dispose();
  bus.publishWorkspace(workspace('/project/gradle', 'gradle', 4));
  if (gradleReplay.at(-1)?.revision !== 3) {
    throw new Error('Disposed subscription still received updates');
  }

  bus.clearWorkspace('/project/maven', 'maven');
  if (bus.getWorkspace('/project/maven', 'maven')) {
    throw new Error('clearWorkspace did not remove the snapshot');
  }
  if (bus.getAllWorkspaces(['gradle']).length !== 1) {
    throw new Error('getAllWorkspaces source filter is incorrect');
  }

  console.log('[test] sticky workspace bus replay, filtering, update, and clear passed');
} finally {
  moduleLoader._load = originalLoad;
  fs.rmSync(tempDir, { recursive: true, force: true, maxRetries: 10, retryDelay: 100 });
}

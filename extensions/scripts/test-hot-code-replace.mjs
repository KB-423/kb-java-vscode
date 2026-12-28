import assert from 'node:assert/strict';
import { build } from 'esbuild';
import { createRequire } from 'node:module';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const extensionsRoot = path.resolve(scriptDir, '..');
const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'kb-hcr-test-'));
const bundleFile = path.join(tempDir, 'hotCodeReplace.cjs');
const nodeRequire = createRequire(import.meta.url);
const moduleLoader = nodeRequire('node:module');
const originalLoad = moduleLoader._load;

function waitMs(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

try {
  await build({
    entryPoints: [path.join(extensionsRoot, 'kb-java', 'src', 'hotCodeReplace.ts')],
    outfile: bundleFile,
    bundle: true,
    format: 'cjs',
    platform: 'node',
    external: ['vscode'],
    logLevel: 'silent',
    target: 'node18',
  });

  const configOverrides = {};
  const infoPopups = [];
  const warningPopups = [];
  const errorPopups = [];
  let nextErrorPopupChoice = undefined;
  const contextValues = new Map();
  const startListeners = [];
  const terminateListeners = [];
  const trackerFactories = new Map();
  const stoppedSessions = [];
  const startedConfigs = [];
  let activeDebugSession = undefined;

  moduleLoader._load = function loadWithVscodeStub(request, parent, isMain) {
    if (request === 'vscode') {
      return {
        workspace: {
          getConfiguration: (section) => ({
            get: (key, fallback) => {
              const full = section ? `${section}.${key}` : key;
              return Object.prototype.hasOwnProperty.call(configOverrides, full)
                ? configOverrides[full]
                : fallback;
            },
          }),
          saveAll: async () => true,
        },
        window: {
          showInformationMessage: async (msg) => {
            infoPopups.push(String(msg));
            return undefined;
          },
          showWarningMessage: async (msg) => {
            warningPopups.push(String(msg));
            return undefined;
          },
          showErrorMessage: async (msg, ...actions) => {
            errorPopups.push({ msg: String(msg), actions });
            return nextErrorPopupChoice;
          },
        },
        commands: {
          executeCommand: async (cmd, key, val) => {
            if (cmd === 'setContext') {
              contextValues.set(key, val);
            }
          },
        },
        debug: {
          get activeDebugSession() {
            return activeDebugSession;
          },
          onDidStartDebugSession: (l) => {
            startListeners.push(l);
            return { dispose() {} };
          },
          onDidTerminateDebugSession: (l) => {
            terminateListeners.push(l);
            return { dispose() {} };
          },
          registerDebugAdapterTrackerFactory: (type, factory) => {
            trackerFactories.set(type, factory);
            return { dispose() {} };
          },
          stopDebugging: async (session) => {
            stoppedSessions.push(session.id);
          },
          startDebugging: async (_folder, config) => {
            startedConfigs.push(config);
            return true;
          },
        },
      };
    }
    return originalLoad.call(this, request, parent, isMain);
  };

  const { HotCodeReplaceManager } = nodeRequire(bundleFile);
  const projectRoot = path.join(tempDir, 'demo-proj');
  const javaFile = path.join(projectRoot, 'src', 'main', 'java', 'demo', 'App.java');
  const ktFile = path.join(projectRoot, 'src', 'main', 'kotlin', 'demo', 'App.kt');
  const ws = {
    workspaceId: projectRoot,
    projectRoot,
    buildTool: 'gradle',
    modules: [
      {
        name: 'app',
        rootDir: projectRoot,
        sourceRoots: [path.join(projectRoot, 'src', 'main', 'java')],
        testSourceRoots: [],
        resourceRoots: [],
        classpath: [],
        sourceJars: [],
        tasks: [{ name: 'classes', path: ':app:classes' }],
      },
    ],
  };

  const serverRequests = [];
  const gradleCompileRequests = [];
  let nextCompileResult = {
    success: true,
    needsFullBuild: false,
    compiledFiles: 1,
    copiedResources: 0,
    durationMs: 25,
    errors: [],
    updatedClassFiles: [path.join(projectRoot, 'build', 'classes', 'java', 'main', 'demo', 'App.class')],
  };
  let nextGradleCompileResult = { success: true, durationMs: 80, errors: [] };

  const mgr = new HotCodeReplaceManager({
    outputChannel: { appendLine() {}, append() {}, show() {}, dispose() {} },
    isJavaBackendReady: () => true,
    sendJavaServerRequest: async (method, params) => {
      serverRequests.push({ method, params });
      return nextCompileResult;
    },
    getWorkspaces: () => [ws],
    findWorkspaceAndModule: () => ({ ws, mod: ws.modules[0] }),
    compileGradleForHotReload: async (req) => {
      gradleCompileRequests.push(req);
      return nextGradleCompileResult;
    },
  });
  mgr.register({ subscriptions: [] });
  assert.equal(contextValues.get('kb.java.hasDebugSession'), false);

  // 1. No active debug session -> saving file & manual trigger stay completely silent (0 popups)
  mgr.onDidSaveDocument({ uri: { scheme: 'file', fsPath: javaFile } });
  await waitMs(480);
  await mgr.triggerManual();
  assert.equal(infoPopups.length, 0, 'No info popup when no debug session is running');
  assert.equal(warningPopups.length, 0, 'No warning popup when no debug session is running');
  assert.equal(errorPopups.length, 0, 'No error popup when no debug session is running');
  assert.equal(serverRequests.length, 0);

  // 2. Non-debug Run session (noDebug=true) -> must NOT count as active debug session, stays silent
  const runOnlySession = { id: 'run-1', type: 'java', name: 'Run App', configuration: { request: 'launch', noDebug: true } };
  for (const l of startListeners) l(runOnlySession);
  assert.equal(contextValues.get('kb.java.hasDebugSession'), false);
  mgr.onDidSaveDocument({ uri: { scheme: 'file', fsPath: javaFile } });
  await waitMs(480);
  await mgr.triggerManual();
  assert.equal(infoPopups.length + warningPopups.length + errorPopups.length, 0);

  // 3. Parent Gradle wrapper session + child JDWP attach session
  const parentSession = {
    id: 'gradle-parent',
    type: 'java',
    name: 'Debug App (Gradle)',
    configuration: {
      type: 'java',
      request: 'launch',
      mainClass: 'demo.App',
      __gradleLaunchPlan: { command: 'gradlew' },
      __preparedAt: Date.now(),
    },
  };
  const customRequests = [];
  let nextRedefineResponse = { changedClasses: ['demo.App'] };
  const childAttachSession = {
    id: 'jdwp-child',
    type: 'java',
    name: 'Debug App (Gradle) [Java]',
    parentSession,
    configuration: {
      type: 'java',
      request: 'attach',
      projectName: 'app',
      __parentWorkspaceRoot: projectRoot,
    },
    customRequest: async (cmd, args) => {
      customRequests.push({ sessionId: 'jdwp-child', cmd, args });
      if (cmd === 'redefineClasses') return nextRedefineResponse;
      return {};
    },
  };
  for (const l of startListeners) {
    l(parentSession);
    l(childAttachSession);
  }
  activeDebugSession = parentSession;
  assert.equal(contextValues.get('kb.java.hasDebugSession'), true);

  // 4. Auto mode: save .java -> debounced compile + redefineClasses + refreshFrames + info popup
  configOverrides['kb.java.debug.hotCodeReplace'] = 'auto';
  mgr.onDidSaveDocument({ uri: { scheme: 'file', fsPath: javaFile } });
  await waitMs(500);
  assert.equal(serverRequests.length, 1);
  assert.equal(serverRequests[0].method, 'kb/compileWorkspace');
  assert.deepEqual(
    customRequests.map((r) => r.cmd),
    ['redefineClasses', 'refreshFrames']
  );
  assert.equal(infoPopups.length, 1, 'Successful HCR must show info popup');
  assert.ok(infoPopups[0].includes('Reloaded 1 class(es)'));

  // 4b. Kotlin .kt change in Gradle project -> delegates to compileGradleForHotReload & pops info
  // (Executed before manual restart tests so it runs outside restart's 3s auto-trigger suppression window)
  nextRedefineResponse = { changedClasses: ['demo.AppKt'] };
  infoPopups.length = 0;
  mgr.onDidSaveDocument({ uri: { scheme: 'file', fsPath: ktFile } });
  await waitMs(500);
  assert.equal(gradleCompileRequests.length, 1);
  assert.deepEqual(gradleCompileRequests[0].tasks, [':app:classes']);
  assert.equal(infoPopups.length, 1);
  assert.ok(infoPopups[0].includes('AppKt'));

  // 5. Never mode: saving does nothing; manual shows disabled warning
  configOverrides['kb.java.debug.hotCodeReplace'] = 'never';
  serverRequests.length = 0;
  customRequests.length = 0;
  mgr.onDidSaveDocument({ uri: { scheme: 'file', fsPath: javaFile } });
  await waitMs(500);
  assert.equal(serverRequests.length, 0);
  await mgr.triggerManual();
  assert.equal(warningPopups.length, 1);
  assert.ok(warningPopups[0].includes('disabled'));

  // 6. Compile failure -> error popup shown, redefineClasses NOT called
  configOverrides['kb.java.debug.hotCodeReplace'] = 'manual';
  nextCompileResult = {
    success: false,
    needsFullBuild: false,
    compiledFiles: 1,
    copiedResources: 0,
    durationMs: 12,
    errors: ['App.java:10: cannot find symbol'],
    updatedClassFiles: [],
  };
  nextErrorPopupChoice = undefined;
  await mgr.triggerManual();
  assert.equal(customRequests.length, 0, 'Must NOT call redefineClasses when compilation fails');
  assert.equal(errorPopups.length, 1, 'Compile failure must show error popup');
  assert.ok(errorPopups[0].msg.includes('cannot find symbol'));

  // 7. Schema change failure in prompt mode -> error popup with Restart -> restarts PARENT session
  nextCompileResult = {
    success: true,
    needsFullBuild: false,
    compiledFiles: 1,
    copiedResources: 0,
    durationMs: 15,
    errors: [],
    updatedClassFiles: [path.join(projectRoot, 'build', 'classes', 'java', 'main', 'demo', 'App.class')],
  };
  nextRedefineResponse = {
    changedClasses: [],
    errorMessage: 'Hot Code Replace failed: field changes (schema change) are not supported.',
  };
  configOverrides['kb.java.debug.hotCodeReplace.onFailure'] = 'prompt';
  nextErrorPopupChoice = 'Restart';
  await mgr.triggerManual();
  assert.equal(errorPopups.length, 2, 'JDWP failure must show error popup');
  assert.ok(errorPopups[1].actions.includes('Restart'));
  assert.deepEqual(stoppedSessions, ['gradle-parent'], 'Restart must stop root parent session');
  assert.equal(startedConfigs.length, 1);
  assert.equal(startedConfigs[0].__preparedAt, undefined, 'Restarted parent config must clear stale __preparedAt');

  // 8. Failure in restart mode -> STILL shows error popup AND auto-restarts parent session
  configOverrides['kb.java.debug.hotCodeReplace.onFailure'] = 'restart';
  nextErrorPopupChoice = undefined;
  await mgr.triggerManual();
  assert.equal(errorPopups.length, 3, 'Restart-on-failure mode must still show error popup');
  assert.deepEqual(stoppedSessions, ['gradle-parent', 'gradle-parent']);

  // 9. Session termination resets kb.java.hasDebugSession
  for (const l of terminateListeners) l(parentSession);
  assert.equal(contextValues.get('kb.java.hasDebugSession'), false);

  mgr.dispose();
  console.log('[PASS] Hot Code Replace: silent when idle/noDebug, auto/manual/never, compile/JDWP failure popups, parent restart & Gradle Kotlin routing verified');
} finally {
  moduleLoader._load = originalLoad;
  fs.rmSync(tempDir, { recursive: true, force: true, maxRetries: 10, retryDelay: 100 });
}

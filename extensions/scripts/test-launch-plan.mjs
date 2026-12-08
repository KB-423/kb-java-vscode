import { build } from 'esbuild';
import { createRequire } from 'node:module';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const extensionsRoot = path.resolve(scriptDir, '..');
const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'kb-launch-plan-test-'));
const bundledFile = path.join(tempDir, 'gradleRunner.cjs');
const adapterBundleFile = path.join(tempDir, 'gradleLaunch.cjs');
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
    for (const listener of this.listeners) {
      listener(value);
    }
  }

  dispose() {
    this.listeners.clear();
  }
}

try {
  await Promise.all([
    build({
      entryPoints: [path.join(extensionsRoot, 'kb-gradle', 'src', 'gradleRunner.ts')],
      outfile: bundledFile,
      bundle: true,
      format: 'cjs',
      platform: 'node',
      external: ['vscode'],
      logLevel: 'silent',
    }),
    build({
      entryPoints: [path.join(extensionsRoot, 'kb-java', 'src', 'gradleLaunch.ts')],
      outfile: adapterBundleFile,
      bundle: true,
      format: 'cjs',
      platform: 'node',
      external: ['vscode'],
      logLevel: 'silent',
    }),
  ]);

  moduleLoader._load = function loadWithVscodeStub(request, parent, isMain) {
    if (request === 'vscode') {
      return {
        EventEmitter: MockEventEmitter,
        DebugConsoleMode: { Separate: 0, MergeWithParent: 1 },
        workspace: {
          getConfiguration: () => ({
            get: (_key, fallback) => fallback,
          }),
        },
        debug: {
          onDidStartDebugSession: () => ({ dispose() {} }),
          onDidTerminateDebugSession: () => ({ dispose() {} }),
          startDebugging: async () => true,
          stopDebugging: async () => true,
        },
        window: {
          createTerminal: () => ({ show() {}, dispose() {} }),
        },
      };
    }
    return originalLoad.call(this, request, parent, isMain);
  };

  const { prepareMainLaunch } = nodeRequire(bundledFile);
  const plan = await prepareMainLaunch(
    {
      projectRoot: path.join(tempDir, 'project'),
      moduleRootDir: path.join(tempDir, 'project'),
      projectName: 'demo',
      mainClass: 'demo.App',
      noDebug: false,
      name: 'Debug App (Gradle)',
    },
    {
      resolveGradleExecutable: () => 'gradlew',
      buildGradleEnv: () => ({ JAVA_HOME: '/opt/jdk-21', PATH: '/usr/bin' }),
      buildGradleBaseArgs: () => ['--console=plain'],
      output: {
        append() {},
        appendLine() {},
        show() {},
      },
      isOffline: () => false,
    }
  );

  if (!plan.debugPort || plan.debugPort <= 0) {
    throw new Error('Gradle launch plan did not allocate a JDWP port');
  }
  if (plan.command !== 'gradlew' || !plan.args.includes('kbJavaMainExec')) {
    throw new Error(`Unexpected Gradle launch command: ${plan.command} ${plan.args.join(' ')}`);
  }
  if (!plan.initScriptPath || !fs.existsSync(plan.initScriptPath)) {
    throw new Error('Gradle launch plan did not create its init script');
  }
  if (plan.env.JAVA_HOME !== '/opt/jdk-21') {
    throw new Error('Gradle launch plan lost its environment');
  }
  fs.unlinkSync(plan.initScriptPath);
  console.log('[test] Gradle launch plan generated successfully');

  const { GradleLaunchSessionAdapter } = nodeRequire(adapterBundleFile);
  const events = [];
  const adapter = new GradleLaunchSessionAdapter(
    { id: 'parent-session', workspaceFolder: undefined },
    {
      title: 'Adapter lifecycle test',
      command: process.execPath,
      args: ['-e', 'setInterval(() => {}, 1000)'],
      cwd: tempDir,
      env: {},
      initScriptPath: '',
      mainClass: 'demo.App',
      consoleMode: 'internalConsole',
      noDebug: true,
    },
    {
      append() {},
      appendLine() {},
      show() {},
    }
  );
  adapter.onDidSendMessage((event) => events.push(event));
  adapter.handleMessage({ seq: 1, type: 'request', command: 'initialize' });
  const initializeResponse = events.find(
    (event) => event.type === 'response' && event.command === 'initialize'
  );
  if (!initializeResponse?.body?.supportsTerminateRequest) {
    throw new Error('Gradle launch adapter does not advertise terminate support');
  }
  adapter.handleMessage({ seq: 2, type: 'request', command: 'launch' });
  await new Promise((resolve) => setTimeout(resolve, 100));
  adapter.handleMessage({ seq: 3, type: 'request', command: 'terminate' });
  await new Promise((resolve) => setTimeout(resolve, 500));
  if (!events.some((event) => event.type === 'event' && event.event === 'terminated')) {
    throw new Error('Gradle launch adapter did not terminate its owned process');
  }
  adapter.dispose();
  console.log('[test] Gradle launch adapter lifecycle passed');
} finally {
  moduleLoader._load = originalLoad;
  fs.rmSync(tempDir, { recursive: true, force: true, maxRetries: 10, retryDelay: 100 });
}

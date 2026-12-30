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
const cpBundleFile = path.join(tempDir, 'launchClasspaths.cjs');
const standaloneBundleFile = path.join(tempDir, 'standaloneLaunch.cjs');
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
    build({
      entryPoints: [path.join(extensionsRoot, 'kb-java', 'src', 'launchClasspaths.ts')],
      outfile: cpBundleFile,
      bundle: true,
      format: 'cjs',
      platform: 'node',
      external: ['vscode'],
      logLevel: 'silent',
    }),
    build({
      entryPoints: [path.join(extensionsRoot, 'kb-java', 'src', 'standaloneLaunch.ts')],
      outfile: standaloneBundleFile,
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
          createTerminal: (opts) => {
            if (typeof globalThis.__onMockCreateTerminal === 'function') {
              return globalThis.__onMockCreateTerminal(opts);
            }
            return { show() {}, dispose() {} };
          },
        },
      };
    }
    return originalLoad.call(this, request, parent, isMain);
  };

  const { prepareMainLaunch, prepareTestLaunch } = nodeRequire(bundledFile);
  const runnerHelpers = {
    resolveGradleExecutable: () => 'gradlew',
    buildGradleEnv: () => ({ JAVA_HOME: '/opt/jdk-21', PATH: '/usr/bin' }),
    buildGradleBaseArgs: () => ['--console=plain', '-x', 'test'],
    output: {
      append() {},
      appendLine() {},
      show() {},
    },
    isOffline: () => false,
  };
  const plan = await prepareMainLaunch(
    {
      projectRoot: path.join(tempDir, 'project'),
      moduleRootDir: path.join(tempDir, 'project'),
      projectName: 'demo',
      mainClass: 'demo.App',
      noDebug: false,
      name: 'Debug App (Gradle)',
    },
    runnerHelpers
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

  const testPlan = await prepareTestLaunch(
    {
      projectRoot: path.join(tempDir, 'project'),
      moduleRootDir: path.join(tempDir, 'project', 'mod-a'),
      projectName: 'mod-a',
      testClass: 'demo.SampleTest',
      testMethod: 'shouldPass',
      testTaskPath: ':mod-a:test',
      noDebug: false,
    },
    runnerHelpers
  );
  if (!testPlan.debugPort || testPlan.debugPort <= 0) {
    throw new Error('Gradle test launch plan did not allocate a JDWP port');
  }
  if (testPlan.args[0] !== ':mod-a:test' || !testPlan.args.includes('--tests') || !testPlan.args.includes('demo.SampleTest.shouldPass')) {
    throw new Error(`Unexpected Gradle test args: ${testPlan.args.join(' ')}`);
  }
  if (testPlan.args.includes('-x')) {
    throw new Error('Gradle test launch plan must strip -x test from base args');
  }
  const testInitContent = fs.readFileSync(testPlan.initScriptPath, 'utf8');
  if (!testInitContent.includes(`address=127.0.0.1:${testPlan.debugPort}`)) {
    throw new Error('Gradle test init script missing JDWP debug port');
  }
  fs.unlinkSync(testPlan.initScriptPath);
  console.log('[test] Gradle test launch plan generated successfully');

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
  adapter.handleMessage({ seq: 3, type: 'request', command: 'terminate', arguments: { restart: true } });
  adapter.handleMessage({ seq: 4, type: 'request', command: 'disconnect', arguments: { restart: true } });
  await new Promise((resolve) => setTimeout(resolve, 600));
  const terminatedEvents = events.filter((event) => event.type === 'event' && event.event === 'terminated');
  if (terminatedEvents.length !== 1) {
    throw new Error(`Expected exactly 1 terminated event on terminate+disconnect, got ${terminatedEvents.length}`);
  }
  const terminateResp = events.find((event) => event.type === 'response' && event.command === 'terminate');
  const disconnectResp = events.find((event) => event.type === 'response' && event.command === 'disconnect');
  if (!terminateResp || !disconnectResp) {
    throw new Error('Expected both terminate and disconnect responses');
  }
  adapter.dispose();
  console.log('[test] Gradle launch adapter lifecycle & single-terminated restart handshake passed');

  // Verify integratedTerminal stays open on error exit AND spawn error so users can read error output
  const verifyTerminalKeptOpen = async (label, command, args, expectSubstring, expectExitCode) => {
    let createdPty;
    let disposeCalls = 0;
    let closeEventCount = 0;
    let written = '';
    globalThis.__onMockCreateTerminal = (opts) => {
      createdPty = opts.pty;
      createdPty.onDidWrite((chunk) => {
        written += chunk;
      });
      createdPty.onDidClose(() => {
        closeEventCount++;
      });
      return {
        show() {},
        dispose() {
          disposeCalls++;
        },
      };
    };
    const termEvents = [];
    const termAdapter = new GradleLaunchSessionAdapter(
      { id: `term-session-${label}`, workspaceFolder: undefined },
      {
        title: `Terminal keep-open (${label})`,
        command,
        args,
        cwd: tempDir,
        env: {},
        initScriptPath: '',
        mainClass: 'demo.App',
        consoleMode: 'integratedTerminal',
        noDebug: true,
      },
      {
        append() {},
        appendLine() {},
        show() {},
      }
    );
    try {
      termAdapter.onDidSendMessage((event) => termEvents.push(event));
      termAdapter.handleMessage({ seq: 1, type: 'request', command: 'launch' });
      if (!createdPty) {
        throw new Error(`[${label}] Expected Pseudoterminal to be created`);
      }
      createdPty.open();
      const deadline = Date.now() + 2000;
      while (
        Date.now() < deadline &&
        !termEvents.some((e) => e.type === 'event' && e.event === 'terminated')
      ) {
        await new Promise((resolve) => setTimeout(resolve, 25));
      }
      termAdapter.dispose();
      await new Promise((resolve) => setTimeout(resolve, 100));

      if (disposeCalls !== 0) {
        throw new Error(`[${label}] Terminal must stay open on error (disposeCalls=${disposeCalls})`);
      }
      if (closeEventCount !== 0) {
        throw new Error(`[${label}] Terminal PTY closeEmitter must not fire on error (count=${closeEventCount})`);
      }
      if (!written.includes(expectSubstring)) {
        throw new Error(`[${label}] Expected terminal output to contain '${expectSubstring}', got:\n${written}`);
      }
      const exitedEvent = termEvents.find((e) => e.type === 'event' && e.event === 'exited');
      const terminatedEvent = termEvents.find((e) => e.type === 'event' && e.event === 'terminated');
      if (exitedEvent?.body?.exitCode !== expectExitCode || !terminatedEvent) {
        throw new Error(`[${label}] Expected exited(${expectExitCode}) and terminated, got: ${JSON.stringify(termEvents)}`);
      }
      // User explicitly closing the tab should clean up cleanly without throwing
      createdPty.close();
    } finally {
      delete globalThis.__onMockCreateTerminal;
    }
  };

  await verifyTerminalKeptOpen(
    'stderr-crash',
    process.execPath,
    ['-e', 'console.error("BOOM_ERROR_TRACE"); process.exit(1);'],
    'BOOM_ERROR_TRACE',
    1
  );
  await verifyTerminalKeptOpen(
    'spawn-error',
    path.join(tempDir, 'nonexistent-gradle-bin'),
    [],
    'Failed to start:',
    1
  );
  console.log('[test] integratedTerminal stays open on runtime crash and spawn error with full error output');

  // Verify multi-module Maven classpath isolation & test-classes inclusion
  const { collectLaunchClassPaths } = nodeRequire(cpBundleFile);
  const reactorRoot = path.join(tempDir, 'maven-reactor');
  const appAClasses = path.join(reactorRoot, 'app-a', 'target', 'classes');
  const appATestClasses = path.join(reactorRoot, 'app-a', 'target', 'test-classes');
  const coreClasses = path.join(reactorRoot, 'core', 'target', 'classes');
  const testKitClasses = path.join(reactorRoot, 'test-kit', 'target', 'classes');
  const appBClasses = path.join(reactorRoot, 'app-b', 'target', 'classes');
  for (const dir of [appAClasses, appATestClasses, coreClasses, testKitClasses, appBClasses]) {
    fs.mkdirSync(dir, { recursive: true });
  }
  const appAMod = {
    name: 'app-a',
    groupId: 'com.acme',
    rootDir: path.join(reactorRoot, 'app-a'),
    outputDir: appAClasses,
    testClassesDirs: [appATestClasses],
    sourceRoots: [],
    testSourceRoots: [],
    resourceRoots: [],
    classpath: [],
    runtimeClasspath: [],
    sourceJars: [],
    dependencies: [
      { groupId: 'com.acme', artifactId: 'core', version: '1.0', scope: 'compile' },
      { groupId: 'com.acme', artifactId: 'test-kit', version: '1.0', scope: 'test' },
    ],
  };
  const coreMod = {
    name: 'core',
    groupId: 'com.acme',
    rootDir: path.join(reactorRoot, 'core'),
    outputDir: coreClasses,
    sourceRoots: [],
    testSourceRoots: [],
    resourceRoots: [],
    classpath: [],
    runtimeClasspath: [],
    sourceJars: [],
    dependencies: [],
  };
  const testKitMod = {
    name: 'test-kit',
    groupId: 'com.acme',
    rootDir: path.join(reactorRoot, 'test-kit'),
    outputDir: testKitClasses,
    sourceRoots: [],
    testSourceRoots: [],
    resourceRoots: [],
    classpath: [],
    runtimeClasspath: [],
    sourceJars: [],
    dependencies: [],
  };
  const appBMod = {
    name: 'app-b',
    groupId: 'com.acme',
    rootDir: path.join(reactorRoot, 'app-b'),
    outputDir: appBClasses,
    sourceRoots: [],
    testSourceRoots: [],
    resourceRoots: [],
    classpath: [],
    runtimeClasspath: [],
    sourceJars: [],
    dependencies: [],
  };
  const mavenWs = {
    workspaceId: reactorRoot,
    projectRoot: reactorRoot,
    buildTool: 'maven',
    modules: [appAMod, coreMod, testKitMod, appBMod],
  };

  const mainCp = collectLaunchClassPaths(mavenWs, appAMod, false);
  if (!mainCp.includes(path.resolve(appAClasses)) || !mainCp.includes(path.resolve(coreClasses))) {
    throw new Error(`Main launch CP missing own or dependency outputDir: ${JSON.stringify(mainCp)}`);
  }
  if (mainCp.includes(path.resolve(appBClasses))) {
    throw new Error(`Main launch CP leaked unrelated sibling module app-b: ${JSON.stringify(mainCp)}`);
  }
  if (mainCp.includes(path.resolve(appATestClasses)) || mainCp.includes(path.resolve(testKitClasses))) {
    throw new Error(`Main launch CP leaked test classes/deps: ${JSON.stringify(mainCp)}`);
  }

  const testCp = collectLaunchClassPaths(mavenWs, appAMod, true);
  if (testCp[0] !== path.resolve(appATestClasses)) {
    throw new Error(`Test launch CP must place target/test-classes first, got: ${JSON.stringify(testCp)}`);
  }
  if (!testCp.includes(path.resolve(testKitClasses)) || !testCp.includes(path.resolve(coreClasses))) {
    throw new Error(`Test launch CP missing test-scope or compile-scope dependency module: ${JSON.stringify(testCp)}`);
  }
  if (testCp.includes(path.resolve(appBClasses))) {
    throw new Error(`Test launch CP leaked unrelated sibling module app-b: ${JSON.stringify(testCp)}`);
  }
  console.log('[test] Maven multi-module launch classpath isolation & test-classes ordering passed');

  // Verify standalone .java source-root resolution, referencedLibraries globs, $Auto merge & temp javac compilation
  const {
    resolveStandaloneSourceRoot,
    resolveStandaloneOutputDir,
    resolveReferencedLibraries,
    mergeLaunchClassPaths,
    compileStandaloneJavaFile,
  } = nodeRequire(standaloneBundleFile);
  const standaloneRoot = path.join(tempDir, 'standalone-src');
  const pkgDir = path.join(standaloneRoot, 'com', 'demo');
  const libDir = path.join(standaloneRoot, 'lib', 'nested');
  fs.mkdirSync(pkgDir, { recursive: true });
  fs.mkdirSync(libDir, { recursive: true });
  const jarA = path.join(standaloneRoot, 'lib', 'a.jar');
  const jarB = path.join(libDir, 'b.jar');
  const extraDir = path.join(standaloneRoot, 'extra-classes');
  fs.writeFileSync(jarA, '');
  fs.writeFileSync(jarB, '');
  fs.mkdirSync(extraDir, { recursive: true });

  const resolvedLibs = resolveReferencedLibraries(['lib/**/*.jar', 'extra-classes'], [standaloneRoot]);
  if (
    !resolvedLibs.includes(path.resolve(jarA)) ||
    !resolvedLibs.includes(path.resolve(jarB)) ||
    !resolvedLibs.includes(path.resolve(extraDir))
  ) {
    throw new Error(`resolveReferencedLibraries missed expected entries: ${JSON.stringify(resolvedLibs)}`);
  }

  // mergeLaunchClassPaths: default, $Auto merge, and full override
  const mergedDefault = mergeLaunchClassPaths([jarA, jarB], undefined, [extraDir]);
  if (mergedDefault[0] !== path.resolve(extraDir) || mergedDefault.length !== 3) {
    throw new Error(`Unexpected default merged CP: ${JSON.stringify(mergedDefault)}`);
  }
  const mergedAuto = mergeLaunchClassPaths([jarA], [jarB, '$Auto'], [extraDir]);
  if (
    mergedAuto[0] !== path.resolve(extraDir) ||
    mergedAuto[1] !== path.resolve(jarB) ||
    mergedAuto[2] !== path.resolve(jarA)
  ) {
    throw new Error(`Unexpected $Auto merged CP order: ${JSON.stringify(mergedAuto)}`);
  }
  const mergedOverride = mergeLaunchClassPaths([jarA], [jarB], [extraDir]);
  if (
    mergedOverride.includes(path.resolve(jarA)) ||
    !mergedOverride.includes(path.resolve(jarB)) ||
    mergedOverride[0] !== path.resolve(extraDir)
  ) {
    throw new Error(`Unexpected override CP: ${JSON.stringify(mergedOverride)}`);
  }
  const standaloneJava = path.join(pkgDir, 'HelloStandalone.java');
  fs.writeFileSync(
    standaloneJava,
    'package com.demo;\npublic class HelloStandalone {\n  public static void main(String[] args) { System.out.println("ok"); }\n}\n',
    'utf8'
  );
  const resolvedRoot = resolveStandaloneSourceRoot(standaloneJava, 'com.demo.HelloStandalone');
  if (path.resolve(resolvedRoot) !== path.resolve(standaloneRoot)) {
    throw new Error(`Expected standalone source root ${standaloneRoot}, got ${resolvedRoot}`);
  }
  const outDirA = resolveStandaloneOutputDir(standaloneJava);
  const outDirB = resolveStandaloneOutputDir(standaloneJava);
  if (outDirA !== outDirB) {
    throw new Error('Standalone output dir must be deterministic for the same file');
  }
  const standaloneOut = path.join(tempDir, 'standalone-out');
  const compileOk = await compileStandaloneJavaFile({
    javaFilePath: standaloneJava,
    outputDir: standaloneOut,
  });
  if (!compileOk.success) {
    throw new Error(`Standalone javac failed unexpectedly: ${compileOk.errors.join('; ')}`);
  }
  if (!fs.existsSync(path.join(standaloneOut, 'com', 'demo', 'HelloStandalone.class'))) {
    throw new Error('Standalone javac did not emit com/demo/HelloStandalone.class');
  }

  const brokenJava = path.join(tempDir, 'BrokenStandalone.java');
  fs.writeFileSync(brokenJava, 'public class BrokenStandalone { void f() { missingSymbol(); } }\n', 'utf8');
  const compileFail = await compileStandaloneJavaFile({
    javaFilePath: brokenJava,
    outputDir: path.join(tempDir, 'broken-out'),
  });
  if (compileFail.success || compileFail.errors.length === 0) {
    throw new Error('Standalone javac must fail with diagnostics for broken Java source');
  }
  console.log('[test] Standalone .java source-root resolution & javac compile passed');
} finally {
  moduleLoader._load = originalLoad;
  fs.rmSync(tempDir, { recursive: true, force: true, maxRetries: 10, retryDelay: 100 });
}

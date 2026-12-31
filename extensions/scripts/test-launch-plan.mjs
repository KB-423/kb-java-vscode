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

  const startDebugSessionEmitter = new MockEventEmitter();
  const terminateDebugSessionEmitter = new MockEventEmitter();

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
          onDidStartDebugSession: startDebugSessionEmitter.event,
          onDidTerminateDebugSession: terminateDebugSessionEmitter.event,
          startDebugging: async (folder, config, opts) => {
            if (typeof globalThis.__onMockStartDebugging === 'function') {
              return globalThis.__onMockStartDebugging(folder, config, opts);
            }
            return true;
          },
          stopDebugging: async (session) => {
            if (typeof globalThis.__onMockStopDebugging === 'function') {
              return globalThis.__onMockStopDebugging(session);
            }
            return true;
          },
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

  const { prepareMainLaunch, prepareTestLaunch, prepareTaskDebugLaunch } = nodeRequire(bundledFile);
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

  const taskPlan = await prepareTaskDebugLaunch(
    {
      projectRoot: path.join(tempDir, 'project'),
      moduleRootDir: path.join(tempDir, 'project', 'mod-a'),
      projectName: 'mod-a',
      taskName: 'run',
      taskPath: ':mod-a:run',
    },
    runnerHelpers
  );
  if (!taskPlan.debugPort || taskPlan.debugPort <= 0) {
    throw new Error('Gradle task debug launch plan did not allocate a JDWP port');
  }
  if (taskPlan.args[0] !== ':mod-a:run' || !taskPlan.initScriptPath || !fs.existsSync(taskPlan.initScriptPath)) {
    throw new Error(`Unexpected Gradle task debug plan: ${JSON.stringify(taskPlan)}`);
  }
  const taskInitContent = fs.readFileSync(taskPlan.initScriptPath, 'utf8');
  if (!taskInitContent.includes(`address=127.0.0.1:${taskPlan.debugPort}`)) {
    throw new Error('Gradle task debug init script missing JDWP debug port');
  }
  fs.unlinkSync(taskPlan.initScriptPath);
  console.log('[test] Gradle task debug launch plan generated successfully');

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

  // Verify two-step DAP supportsRestartRequest WITHOUT ever calling stopDebugging(child)
  // on a lifecycleManagedByParent: true child session (which would boomerang to parent.disconnect()).
  {
    const waitFor = async (pred, label, outputRef = () => '', timeoutMs = 4000) => {
      const deadline = Date.now() + timeoutMs;
      while (Date.now() < deadline) {
        if (pred()) return;
        await new Promise((resolve) => setTimeout(resolve, 20));
      }
      throw new Error(`Timed out waiting for ${label}. terminalOutput:\n${outputRef()}`);
    };

    const runTwoStepRestartScenario = async ({ scenarioName, childBehavior }) => {
      const initScript1 = path.join(tempDir, `restart-${scenarioName}-init-1.gradle`);
      const initScript2 = path.join(tempDir, `restart-${scenarioName}-init-2.gradle`);
      fs.writeFileSync(initScript1, '// init 1');
      fs.writeFileSync(initScript2, '// init 2');

      let createTerminalCount = 0;
      let sharedPty;
      let terminalOutput = '';
      const eventsOrder = [];
      const childConsoleModes = [];
      const directDisconnects = [];
      let childSeq = 0;
      let startedChildCount = 0;
      let stopDebuggingCalledOnChild = false;
      const childSessions = new Map();

      const restartSession = { id: `restart-parent-${scenarioName}`, workspaceFolder: undefined, configuration: {} };
      const restartEvents = [];
      let prepareCalls = 0;
      const restartAdapter = new GradleLaunchSessionAdapter(
        restartSession,
        {
          title: 'Debug RestartDemo (Gradle)',
          command: process.execPath,
          args: [
            '-e',
            'console.log("Listening for transport dt_socket at address: 127.0.0.1:50001"); console.log("RUN_1_ALIVE"); setInterval(() => {}, 1000);',
          ],
          cwd: tempDir,
          env: {},
          debugPort: 50001,
          initScriptPath: initScript1,
          mainClass: 'demo.RestartDemo',
          projectName: 'restart-mod',
          consoleMode: 'integratedTerminal',
          noDebug: false,
        },
        { append() {}, appendLine() {}, show() {} },
        undefined,
        async () => {
          prepareCalls++;
          eventsOrder.push('prepare-restart-plan');
          if (fs.existsSync(initScript1)) {
            throw new Error(`[${scenarioName}] Old initScript1 must be cleaned up before prepareRestartPlan runs`);
          }
          return {
            title: 'Debug RestartDemo (Gradle)',
            command: process.execPath,
            args: [
              '-e',
              'console.log("Listening for transport dt_socket at address: 127.0.0.1:50002"); console.log("RUN_2_ALIVE"); setInterval(() => {}, 1000);',
            ],
            cwd: tempDir,
            env: {},
            debugPort: 50002,
            initScriptPath: initScript2,
            mainClass: 'demo.RestartDemo',
            projectName: 'restart-mod',
            consoleMode: 'integratedTerminal',
            noDebug: false,
          };
        }
      );

      globalThis.__onMockCreateTerminal = (opts) => {
        createTerminalCount++;
        sharedPty = opts.pty;
        sharedPty.onDidWrite((chunk) => {
          terminalOutput += chunk;
        });
        return { show() {}, dispose() {} };
      };
      globalThis.__onMockStartDebugging = async (_folder, config, opts) => {
        childConsoleModes.push(opts?.consoleMode);
        const id = `child-${scenarioName}-${++childSeq}`;
        const childSession = {
          id,
          name: config.name,
          parentSession: opts?.parentSession,
          lifecycleManagedByParent: Boolean(opts?.lifecycleManagedByParent),
          configuration: { ...config },
          customRequest: async (command, args) => {
            if (command === 'disconnect') {
              directDisconnects.push({ id, args });
              eventsOrder.push(`${id}-direct-disconnect`);
              setTimeout(() => {
                eventsOrder.push(`${id}-terminated`);
                terminateDebugSessionEmitter.fire(childSession);
              }, 20);
              return {};
            }
            if (command === 'evaluate') {
              return { result: `eval(${id}):${args?.expression}`, variablesReference: 0 };
            }
            if (command === 'completions') {
              return { targets: [{ label: `comp_${id}`, type: 'field' }] };
            }
            return {};
          },
        };
        childSessions.set(id, childSession);
        setTimeout(() => {
          startDebugSessionEmitter.fire(childSession);
          startedChildCount++;
        }, 10);
        return true;
      };
      // Faithfully simulate VS Code's lifecycleManagedByParent boomerang!
      globalThis.__onMockStopDebugging = async (target) => {
        if (target?.lifecycleManagedByParent && target?.parentSession?.id === restartSession.id) {
          stopDebuggingCalledOnChild = true;
          restartAdapter.handleMessage({ seq: 999, type: 'request', command: 'disconnect' });
          throw new Error(
            `[${scenarioName}] Regression: stopDebugging() must NEVER be called on a lifecycleManagedByParent child session`
          );
        }
        return true;
      };

      try {
        restartAdapter.onDidSendMessage((msg) => restartEvents.push(msg));
        restartAdapter.handleMessage({ seq: 1, type: 'request', command: 'initialize' });
        const initResp = restartEvents.find((e) => e.type === 'response' && e.command === 'initialize');
        if (
          !initResp?.body?.supportsRestartRequest ||
          !initResp?.body?.supportsCompletionsRequest ||
          !initResp?.body?.supportsEvaluateForHovers
        ) {
          throw new Error(`[${scenarioName}] Unexpected initialize capabilities: ${JSON.stringify(initResp?.body)}`);
        }

        restartAdapter.handleMessage({ seq: 2, type: 'request', command: 'launch' });
        sharedPty.open();
        await waitFor(
          () => terminalOutput.includes('RUN_1_ALIVE') && startedChildCount === 1,
          `${scenarioName} Run 1 alive + child-1`,
          () => terminalOutput
        );

        const firstChild = childSessions.get(`child-${scenarioName}-1`);
        if (childBehavior === 'natural-exit') {
          // Simulate JVM VMDisconnectEvent terminating child-1 naturally shortly after restart starts.
          setTimeout(() => {
            eventsOrder.push(`${firstChild.id}-terminated`);
            terminateDebugSessionEmitter.fire(firstChild);
          }, 80);
        }

        restartAdapter.handleMessage({ seq: 3, type: 'request', command: 'restart' });
        await waitFor(
          () => restartEvents.some((e) => e.type === 'response' && e.command === 'restart'),
          `${scenarioName} restart response`,
          () => terminalOutput
        );
        const restartResp = restartEvents.find((e) => e.type === 'response' && e.command === 'restart');
        if (!restartResp?.success) {
          throw new Error(`[${scenarioName}] Restart failed: ${JSON.stringify(restartResp)}`);
        }
        await waitFor(
          () => terminalOutput.includes('RUN_2_ALIVE') && startedChildCount === 2,
          `${scenarioName} Run 2 alive + child-2`,
          () => terminalOutput
        );

        if (stopDebuggingCalledOnChild) {
          throw new Error(`[${scenarioName}] stopDebugging was called on child session`);
        }
        if (prepareCalls !== 1) {
          throw new Error(`[${scenarioName}] Expected prepareRestartPlan to run once, got ${prepareCalls}`);
        }
        if (childBehavior === 'lingering-child' && directDisconnects.length !== 1) {
          throw new Error(
            `[${scenarioName}] Expected direct customRequest('disconnect') on lingering child, got ${JSON.stringify(directDisconnects)}`
          );
        }
        if (childBehavior === 'lingering-child' && directDisconnects[0]?.args?.terminateDebuggee !== false) {
          throw new Error(`[${scenarioName}] Expected terminateDebuggee: false on direct disconnect`);
        }
        const termIdx = eventsOrder.indexOf(`${firstChild.id}-terminated`);
        const prepIdx = eventsOrder.indexOf('prepare-restart-plan');
        if (termIdx < 0 || prepIdx < 0 || termIdx >= prepIdx) {
          throw new Error(`[${scenarioName}] Expected teardown before prepareRestartPlan, got order: ${JSON.stringify(eventsOrder)}`);
        }
        if (createTerminalCount !== 1) {
          throw new Error(`[${scenarioName}] Expected single reused terminal across restart, got ${createTerminalCount}`);
        }
        if (restartEvents.some((e) => e.type === 'event' && e.event === 'terminated')) {
          throw new Error(`[${scenarioName}] Two-step in-place restart must not emit terminated event`);
        }
        if (!childConsoleModes.every((m) => m === 0)) {
          throw new Error(`[${scenarioName}] Expected Separate (0) consoleMode for Java attach sessions, got ${JSON.stringify(childConsoleModes)}`);
        }

        // Forward evaluate & completions to child-2
        const secondChildId = `child-${scenarioName}-2`;
        restartAdapter.handleMessage({
          seq: 4,
          type: 'request',
          command: 'evaluate',
          arguments: { expression: '1+1' },
        });
        restartAdapter.handleMessage({
          seq: 5,
          type: 'request',
          command: 'completions',
          arguments: { text: 'c', column: 2 },
        });
        await waitFor(
          () =>
            restartEvents.some((e) => e.type === 'response' && e.command === 'evaluate') &&
            restartEvents.some((e) => e.type === 'response' && e.command === 'completions'),
          `${scenarioName} evaluate & completions forwarding`,
          () => terminalOutput
        );
        const evalResp = restartEvents.find((e) => e.type === 'response' && e.command === 'evaluate');
        const compResp = restartEvents.find((e) => e.type === 'response' && e.command === 'completions');
        if (evalResp?.body?.result !== `eval(${secondChildId}):1+1`) {
          throw new Error(`[${scenarioName}] Unexpected forwarded evaluate result: ${JSON.stringify(evalResp)}`);
        }
        if (compResp?.body?.targets?.[0]?.label !== `comp_${secondChildId}`) {
          throw new Error(`[${scenarioName}] Unexpected forwarded completions result: ${JSON.stringify(compResp)}`);
        }

        restartAdapter.handleMessage({ seq: 6, type: 'request', command: 'terminate' });
        await waitFor(
          () => restartEvents.some((e) => e.type === 'event' && e.event === 'terminated'),
          `${scenarioName} final terminate`,
          () => terminalOutput
        );
        restartAdapter.dispose();
        sharedPty.close();
      } finally {
        delete globalThis.__onMockCreateTerminal;
        delete globalThis.__onMockStartDebugging;
        delete globalThis.__onMockStopDebugging;
      }
    };

    await runTwoStepRestartScenario({ scenarioName: 'natural-exit', childBehavior: 'natural-exit' });
    await runTwoStepRestartScenario({ scenarioName: 'lingering-child', childBehavior: 'lingering-child' });

    // Scenario C: attach-window race + late old-child termination must NOT kill generation 2.
    {
      let sharedPty;
      let terminalOutput = '';
      let resolveGen1Attach;
      let attachCalls = 0;
      let gen2Child;
      const raceEvents = [];
      const raceParent = { id: 'race-parent', workspaceFolder: undefined, configuration: {} };
      const raceAdapter = new GradleLaunchSessionAdapter(
        raceParent,
        {
          title: 'Debug RaceDemo (Gradle)',
          command: process.execPath,
          args: [
            '-e',
            'console.log("Listening for transport dt_socket at address: 127.0.0.1:50011"); console.log("RACE_1"); setInterval(() => {}, 1000);',
          ],
          cwd: tempDir,
          env: {},
          debugPort: 50011,
          initScriptPath: '',
          mainClass: 'demo.RaceDemo',
          projectName: 'race-mod',
          consoleMode: 'integratedTerminal',
          noDebug: false,
        },
        { append() {}, appendLine() {}, show() {} },
        undefined,
        async () => ({
          title: 'Debug RaceDemo (Gradle)',
          command: process.execPath,
          args: [
            '-e',
            'console.log("Listening for transport dt_socket at address: 127.0.0.1:50012"); console.log("RACE_2"); setInterval(() => {}, 1000);',
          ],
          cwd: tempDir,
          env: {},
          debugPort: 50012,
          initScriptPath: '',
          mainClass: 'demo.RaceDemo',
          projectName: 'race-mod',
          consoleMode: 'integratedTerminal',
          noDebug: false,
        })
      );

      globalThis.__onMockCreateTerminal = (opts) => {
        sharedPty = opts.pty;
        sharedPty.onDidWrite((chunk) => {
          terminalOutput += chunk;
        });
        return { show() {}, dispose() {} };
      };
      globalThis.__onMockStartDebugging = async (_folder, config, opts) => {
        attachCalls++;
        if (attachCalls === 1) {
          // Hang gen-1 attach until gen-2 is already running, then return false!
          return new Promise((resolve) => {
            resolveGen1Attach = resolve;
          });
        }
        gen2Child = {
          id: 'race-child-2',
          name: config.name,
          parentSession: opts?.parentSession,
          lifecycleManagedByParent: Boolean(opts?.lifecycleManagedByParent),
          configuration: { ...config },
          customRequest: async () => ({}),
        };
        setTimeout(() => startDebugSessionEmitter.fire(gen2Child), 10);
        return true;
      };
      globalThis.__onMockStopDebugging = async () => {
        throw new Error('stopDebugging must not be called on child during generation race test');
      };

      try {
        raceAdapter.onDidSendMessage((msg) => raceEvents.push(msg));
        raceAdapter.handleMessage({ seq: 1, type: 'request', command: 'initialize' });
        raceAdapter.handleMessage({ seq: 2, type: 'request', command: 'launch' });
        sharedPty.open();
        await waitFor(() => typeof resolveGen1Attach === 'function', 'gen-1 attach pending', () => terminalOutput);

        raceAdapter.handleMessage({ seq: 3, type: 'request', command: 'restart' });
        await waitFor(
          () => Boolean(gen2Child) && terminalOutput.includes('RACE_2'),
          'gen-2 running',
          () => terminalOutput
        );

        // Now gen-1 attach fails late AND a late terminated event for gen-1 arrives.
        resolveGen1Attach(false);
        terminateDebugSessionEmitter.fire({
          id: 'race-child-1',
          parentSession: raceParent,
        });
        await new Promise((resolve) => setTimeout(resolve, 60));

        if (raceEvents.some((e) => e.type === 'event' && e.event === 'terminated')) {
          throw new Error('Stale gen-1 attach failure or late termination must NOT terminate gen-2 session');
        }

        raceAdapter.handleMessage({ seq: 4, type: 'request', command: 'terminate' });
        await waitFor(
          () => raceEvents.some((e) => e.type === 'event' && e.event === 'terminated'),
          'race final terminate',
          () => terminalOutput
        );
        raceAdapter.dispose();
        sharedPty.close();
      } finally {
        delete globalThis.__onMockCreateTerminal;
        delete globalThis.__onMockStartDebugging;
        delete globalThis.__onMockStopDebugging;
      }
    }
  }
  console.log('[test] two-step supportsRestartRequest (natural exit, lingering direct disconnect, generation race) & evaluate/completions forwarding passed');

  // Verify reusable integratedTerminal dynamic activeOwner routing (stdin + Ctrl+C) and multi-session isolation
  {
    const terminals = [];
    globalThis.__onMockCreateTerminal = (opts) => {
      const record = { pty: opts.pty, output: '' };
      opts.pty.onDidWrite((chunk) => {
        record.output += chunk;
      });
      terminals.push(record);
      return { show() {}, dispose() {} };
    };

    const makeReusePlan = (args) => ({
      title: 'Run ReuseDemo (Gradle)',
      command: process.execPath,
      args,
      cwd: tempDir,
      env: {},
      initScriptPath: '',
      mainClass: 'demo.ReuseDemo',
      projectName: 'reuse-mod',
      consoleMode: 'integratedTerminal',
      noDebug: true,
    });
    const noopOut = { append() {}, appendLine() {}, show() {} };

    try {
      // Session A runs and exits naturally, keeping its terminal open & idle for reuse
      const eventsA = [];
      const adapterA = new GradleLaunchSessionAdapter(
        { id: 'reuse-A', workspaceFolder: undefined },
        makeReusePlan(['-e', 'console.log("SESSION_A_DONE");']),
        noopOut
      );
      adapterA.onDidSendMessage((e) => eventsA.push(e));
      adapterA.handleMessage({ seq: 1, type: 'request', command: 'launch' });
      terminals[0].pty.open();
      for (let i = 0; i < 80 && !eventsA.some((e) => e.type === 'event' && e.event === 'terminated'); i++) {
        await new Promise((r) => setTimeout(r, 25));
      }
      adapterA.dispose();
      if (terminals.length !== 1 || !terminals[0].output.includes('SESSION_A_DONE')) {
        throw new Error(`Session A did not complete on terminal 0: ${terminals[0]?.output}`);
      }

      // Session B reuses terminal 0 and must receive stdin via dynamic activeOwner routing
      const eventsB = [];
      const adapterB = new GradleLaunchSessionAdapter(
        { id: 'reuse-B', workspaceFolder: undefined },
        makeReusePlan([
          '-e',
          'process.stdin.setEncoding("utf8"); console.log("SESSION_B_READY"); process.stdin.on("data", (d) => console.log("ECHO_B:" + d.trim())); setInterval(() => {}, 1000);',
        ]),
        noopOut
      );
      adapterB.onDidSendMessage((e) => eventsB.push(e));
      adapterB.handleMessage({ seq: 1, type: 'request', command: 'launch' });
      if (terminals.length !== 1) {
        throw new Error(`Expected Session B to reuse terminal 0, got ${terminals.length} terminals`);
      }
      for (let i = 0; i < 80 && !terminals[0].output.includes('SESSION_B_READY'); i++) {
        await new Promise((r) => setTimeout(r, 25));
      }
      terminals[0].pty.handleInput('ping\r');
      for (let i = 0; i < 80 && !terminals[0].output.includes('ECHO_B:ping'); i++) {
        await new Promise((r) => setTimeout(r, 25));
      }
      if (!terminals[0].output.includes('ECHO_B:ping')) {
        throw new Error(`Expected reused terminal stdin to route to Session B, got:\n${terminals[0].output}`);
      }

      // Concurrent Session C while Session B is still active must open a separate terminal (multi-session isolation)
      const eventsC = [];
      const adapterC = new GradleLaunchSessionAdapter(
        { id: 'reuse-C', workspaceFolder: undefined },
        makeReusePlan(['-e', 'console.log("SESSION_C_READY"); setInterval(() => {}, 1000);']),
        noopOut
      );
      adapterC.onDidSendMessage((e) => eventsC.push(e));
      adapterC.handleMessage({ seq: 1, type: 'request', command: 'launch' });
      if (terminals.length !== 2) {
        throw new Error(`Expected concurrent Session C to create a second terminal, got ${terminals.length}`);
      }
      terminals[1].pty.open();
      for (let i = 0; i < 80 && !terminals[1].output.includes('SESSION_C_READY'); i++) {
        await new Promise((r) => setTimeout(r, 25));
      }

      // Ctrl+C on terminal 0 must terminate Session B without touching Session C
      terminals[0].pty.handleInput('\u0003');
      for (let i = 0; i < 80 && !eventsB.some((e) => e.type === 'event' && e.event === 'terminated'); i++) {
        await new Promise((r) => setTimeout(r, 25));
      }
      if (!eventsB.some((e) => e.type === 'event' && e.event === 'terminated')) {
        throw new Error('Expected Ctrl+C on reused terminal to terminate Session B');
      }
      if (eventsC.some((e) => e.type === 'event' && e.event === 'terminated')) {
        throw new Error('Ctrl+C on terminal 0 must not affect concurrent Session C');
      }

      adapterC.handleMessage({ seq: 2, type: 'request', command: 'terminate' });
      for (let i = 0; i < 80 && !eventsC.some((e) => e.type === 'event' && e.event === 'terminated'); i++) {
        await new Promise((r) => setTimeout(r, 25));
      }
      adapterB.dispose();
      adapterC.dispose();
      terminals[0].pty.close();
      terminals[1].pty.close();
    } finally {
      delete globalThis.__onMockCreateTerminal;
    }
  }
  console.log('[test] reusable integratedTerminal activeOwner stdin/Ctrl+C routing & multi-session isolation passed');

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

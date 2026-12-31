import * as cp from 'child_process';
import * as fs from 'fs';
import * as net from 'net';
import * as os from 'os';
import * as path from 'path';
import * as vscode from 'vscode';

export interface GradleMainLaunchRequest {
  projectRoot: string;
  moduleRootDir?: string;
  projectName?: string;
  mainClass: string;
  isTestSource?: boolean;
  args?: string | string[];
  vmArgs?: string | string[];
  cwd?: string;
  env?: Record<string, string>;
  console?: string;
  noDebug?: boolean;
  name?: string;
}

export interface GradleMainLaunchPlan {
  title: string;
  command: string;
  args: string[];
  cwd: string;
  env: Record<string, string>;
  debugPort?: number;
  initScriptPath: string;
  mainClass: string;
  projectName?: string;
  consoleMode: string;
  noDebug: boolean;
}

export interface GradleTestLaunchRequest {
  projectRoot: string;
  moduleRootDir?: string;
  projectName?: string;
  testClass: string;
  testMethod?: string;
  testTaskPath?: string;
  cwd?: string;
  console?: string;
  noDebug?: boolean;
  name?: string;
}

export interface GradleTaskDebugRequest {
  projectRoot: string;
  moduleRootDir: string;
  projectName?: string;
  taskName: string;
  taskPath: string;
  console?: string;
}

export interface GradleHotReloadCompileRequest {
  projectRoot: string;
  moduleRootDir?: string;
  projectName?: string;
  tasks?: string[];
  includeTests?: boolean;
}

export interface GradleHotReloadCompileResult {
  success: boolean;
  busy?: boolean;
  durationMs: number;
  errors: string[];
}

export interface GradleRunnerHelpers {
  resolveGradleExecutable: (projectRoot: string) => string;
  buildGradleEnv: (extraEnv?: Record<string, string>) => NodeJS.ProcessEnv;
  buildGradleBaseArgs: (isOffline: boolean) => string[];
  output: vscode.OutputChannel;
  isOffline: () => boolean;
}

interface PendingInlineRun {
  title: string;
  exe: string;
  args: string[];
  cwd: string;
  env: NodeJS.ProcessEnv;
  initScriptPath: string;
  initScriptContent?: string;
}

const pendingInlineRuns = new Map<string, PendingInlineRun>();

function killProcessTreeAndWait(proc: cp.ChildProcess | undefined, timeoutMs = 3000): Promise<void> {
  const pid = proc?.pid;
  if (!proc || !pid || proc.exitCode !== null || proc.signalCode !== null) {
    return Promise.resolve();
  }
  return new Promise<void>((resolve) => {
    let settled = false;
    let forceKillTimer: NodeJS.Timeout | undefined;
    let hardTimeout: NodeJS.Timeout | undefined;
    const done = () => {
      if (settled) {
        return;
      }
      settled = true;
      if (forceKillTimer) {
        clearTimeout(forceKillTimer);
      }
      if (hardTimeout) {
        clearTimeout(hardTimeout);
      }
      proc.removeListener('exit', done);
      proc.removeListener('close', done);
      resolve();
    };
    proc.once('exit', done);
    proc.once('close', done);
    hardTimeout = setTimeout(done, timeoutMs);

    if (process.platform === 'win32') {
      const killer = cp.spawn('taskkill.exe', ['/PID', String(pid), '/T', '/F'], {
        stdio: 'ignore',
        windowsHide: true,
      });
      killer.on('error', () => {
        try {
          proc.kill();
        } catch {
          // ignore
        }
      });
      return;
    }

    const signalGroup = (signal: NodeJS.Signals): void => {
      try {
        process.kill(-pid, signal);
      } catch {
        try {
          proc.kill(signal);
        } catch {
          // ignore
        }
      }
    };
    signalGroup('SIGTERM');
    forceKillTimer = setTimeout(() => {
      if (proc.exitCode === null && proc.signalCode === null) {
        signalGroup('SIGKILL');
      }
    }, Math.min(1500, Math.max(300, timeoutMs - 500)));
  });
}

function escapeGroovyString(value: string): string {
  return value
    .replace(/\\/g, '\\\\')
    .replace(/'/g, "\\'")
    .replace(/\r/g, '\\r')
    .replace(/\n/g, '\\n');
}

export function splitCommandArgs(input?: string | string[]): string[] {
  if (!input) {
    return [];
  }
  if (Array.isArray(input)) {
    return input.map((v) => String(v)).filter((v) => v.length > 0);
  }
  const result: string[] = [];
  let current = '';
  let inSingle = false;
  let inDouble = false;
  let hasToken = false;
  for (let i = 0; i < input.length; i++) {
    const ch = input[i];
    if (inSingle) {
      if (ch === "'") {
        inSingle = false;
      } else {
        current += ch;
      }
    } else if (inDouble) {
      if (ch === '"') {
        inDouble = false;
      } else if (ch === '\\' && i + 1 < input.length && (input[i + 1] === '"' || input[i + 1] === '\\')) {
        current += input[++i];
      } else {
        current += ch;
      }
    } else if (/\s/.test(ch)) {
      if (hasToken) {
        result.push(current);
        current = '';
        hasToken = false;
      }
    } else if (ch === "'") {
      inSingle = true;
      hasToken = true;
    } else if (ch === '"') {
      inDouble = true;
      hasToken = true;
    } else {
      current += ch;
      hasToken = true;
    }
  }
  if (hasToken) {
    result.push(current);
  }
  return result;
}

function allocateFreePort(): Promise<number> {
  return new Promise((resolve, reject) => {
    const srv = net.createServer();
    srv.unref();
    srv.on('error', reject);
    srv.listen(0, '127.0.0.1', () => {
      const addr = srv.address();
      if (!addr || typeof addr === 'string') {
        srv.close();
        reject(new Error('Failed to allocate free loopback port for JDWP'));
        return;
      }
      const port = addr.port;
      srv.close((err) => {
        if (err) {
          reject(err);
        } else {
          resolve(port);
        }
      });
    });
  });
}

function safeUnlink(filePath: string): void {
  try {
    if (filePath && fs.existsSync(filePath)) {
      fs.unlinkSync(filePath);
    }
  } catch {
    // ignore cleanup errors
  }
}

export function killProcessTree(proc: cp.ChildProcess | undefined): void {
  if (!proc || proc.killed || proc.exitCode !== null) {
    return;
  }
  const pid = proc.pid;
  if (!pid) {
    return;
  }

  if (process.platform === 'win32') {
    const killer = cp.spawn('taskkill.exe', ['/PID', String(pid), '/T', '/F'], {
      stdio: 'ignore',
      windowsHide: true,
    });
    killer.on('error', () => {
      try {
        proc.kill();
      } catch {
        // ignore
      }
    });
    return;
  }

  const signalGroup = (signal: NodeJS.Signals): void => {
    try {
      process.kill(-pid, signal);
    } catch {
      try {
        proc.kill(signal);
      } catch {
        // ignore
      }
    }
  };

  signalGroup('SIGTERM');
  setTimeout(() => {
    if (proc.exitCode === null) {
      signalGroup('SIGKILL');
    }
  }, 2000);
}

function spawnGradleProcess(
  exe: string,
  args: string[],
  options: cp.SpawnOptions
): cp.ChildProcess {
  const spawnOptions: cp.SpawnOptions = {
    ...options,
    detached: process.platform !== 'win32',
  };
  if (process.platform === 'win32' && /\.(?:bat|cmd)$/i.test(exe)) {
    return cp.spawn(
      process.env.ComSpec || 'cmd.exe',
      ['/d', '/s', '/c', exe, ...args],
      spawnOptions
    );
  }
  return cp.spawn(exe, args, spawnOptions);
}

export function buildMainExecInitScript(opts: {
  moduleDir: string;
  mainClass: string;
  isTestSource?: boolean;
  args: string[];
  vmArgs: string[];
  cwd?: string;
  env?: Record<string, string>;
  debugPort?: number;
}): string {
  const sourceSetName = opts.isTestSource ? 'test' : 'main';
  const lines: string[] = [
    'allprojects {',
    '  afterEvaluate { proj ->',
    `    if (proj.projectDir.canonicalFile == new File('${escapeGroovyString(opts.moduleDir)}').canonicalFile) {`,
    "      if (proj.tasks.findByName('kbJavaMainExec') == null) {",
    "        proj.tasks.register('kbJavaMainExec', JavaExec) { t ->",
    "          t.group = 'kb-java'",
    "          t.description = 'Run Java main class via KB Gradle'",
    '          t.outputs.upToDateWhen { false }',
    "          def ssExt = proj.extensions.findByName('sourceSets')",
    '          if (ssExt != null) {',
    `            def targetSs = ssExt.findByName('${sourceSetName}') ?: ssExt.findByName('main')`,
    '            if (targetSs != null) {',
    '              t.classpath = targetSs.runtimeClasspath',
    '            }',
    '          }',
    "          if (t.hasProperty('mainClass')) {",
    `            t.mainClass.set('${escapeGroovyString(opts.mainClass)}')`,
    '          } else {',
    `            t.main = '${escapeGroovyString(opts.mainClass)}'`,
    '          }',
    '          t.standardInput = System.in',
  ];

  if (opts.cwd) {
    lines.push(`          t.workingDir = new File('${escapeGroovyString(opts.cwd)}')`);
  }

  const allJvmArgs = [...opts.vmArgs];
  if (opts.debugPort && opts.debugPort > 0) {
    allJvmArgs.push(`-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:${opts.debugPort}`);
  }
  if (allJvmArgs.length > 0) {
    const encoded = allJvmArgs.map((a) => `'${escapeGroovyString(a)}'`).join(', ');
    lines.push(`          t.jvmArgs(${encoded})`);
  }
  if (opts.args.length > 0) {
    const encoded = opts.args.map((a) => `'${escapeGroovyString(a)}'`).join(', ');
    lines.push(`          t.args(${encoded})`);
  }
  if (opts.env) {
    for (const [k, v] of Object.entries(opts.env)) {
      lines.push(`          t.environment('${escapeGroovyString(k)}', '${escapeGroovyString(String(v))}')`);
    }
  }

  lines.push('        }');
  lines.push('      }');
  lines.push('    }');
  lines.push('  }');
  lines.push('}');
  return lines.join('\n') + '\n';
}

export function buildTestExecInitScript(opts: {
  moduleDir: string;
  debugPort?: number;
}): string {
  const lines: string[] = [
    'allprojects {',
    '  afterEvaluate { proj ->',
    `    if (proj.projectDir.canonicalFile == new File('${escapeGroovyString(opts.moduleDir)}').canonicalFile) {`,
    '      proj.tasks.withType(org.gradle.api.tasks.testing.Test).configureEach { t ->',
    '        t.outputs.upToDateWhen { false }',
    '        t.testLogging {',
    "          events 'passed', 'skipped', 'failed', 'standardOut', 'standardError'",
    '          exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL',
    '          showStandardStreams = true',
    '        }',
  ];
  if (opts.debugPort && opts.debugPort > 0) {
    lines.push(
      `        t.jvmArgs('-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:${opts.debugPort}')`
    );
  }
  lines.push('      }');
  lines.push('    }');
  lines.push('  }');
  lines.push('}');
  return lines.join('\n') + '\n';
}

export function buildTaskDebugInitScript(opts: {
  moduleDir: string;
  taskName: string;
  taskPath: string;
  debugPort: number;
}): string {
  const lines: string[] = [
    'gradle.taskGraph.whenReady { graph ->',
    '  graph.allTasks.each { t ->',
    '    if (t instanceof org.gradle.process.JavaForkOptions) {',
    `      def matchesPath = (t.path == '${escapeGroovyString(opts.taskPath)}') || (t.name == '${escapeGroovyString(opts.taskName)}' && t.project.projectDir.canonicalFile == new File('${escapeGroovyString(opts.moduleDir)}').canonicalFile)`,
    '      if (matchesPath) {',
    '        t.outputs.upToDateWhen { false }',
    `        t.jvmArgs('-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:${opts.debugPort}')`,
    '      }',
    '    }',
    '  }',
    '}',
  ];
  return lines.join('\n') + '\n';
}

function writeTempInitScript(prefix: string, content: string): string {
  const fileName = `${prefix}-${Date.now()}-${Math.random().toString(36).slice(2, 8)}.gradle`;
  const filePath = path.join(os.tmpdir(), fileName);
  fs.writeFileSync(filePath, content, 'utf8');
  return filePath;
}

/**
 * Registers a lightweight inline DAP adapter for `kb-gradle-run` so Gradle Run sessions
 * in `internalConsole` mode stream directly into VS Code's Debug Console with Stop support.
 */
export function registerGradleInlineRunAdapter(context: vscode.ExtensionContext): void {
  const factory: vscode.DebugAdapterDescriptorFactory = {
    createDebugAdapterDescriptor(session: vscode.DebugSession): vscode.DebugAdapterDescriptor | undefined {
      const runId = session.configuration.__gradleRunId as string | undefined;
      const spec = runId ? pendingInlineRuns.get(runId) : undefined;
      if (!spec) {
        return undefined;
      }
      // Keep the spec in pendingInlineRuns so VS Code Restart (Ctrl+Shift+F5) can re-launch it,
      // and recreate the temporary init script if the previous run already cleaned it up.
      if (spec.initScriptPath && !fs.existsSync(spec.initScriptPath) && spec.initScriptContent) {
        try {
          fs.writeFileSync(spec.initScriptPath, spec.initScriptContent, 'utf8');
        } catch {
          // ignore; Gradle will surface a clear error if the script cannot be recreated
        }
      }
      return new vscode.DebugAdapterInlineImplementation(new GradleInlineRunDebugAdapter(spec));
    },
  };
  context.subscriptions.push(vscode.debug.registerDebugAdapterDescriptorFactory('kb-gradle-run', factory));
}

class GradleInlineRunDebugAdapter implements vscode.DebugAdapter {
  private readonly sendEmitter = new vscode.EventEmitter<vscode.DebugProtocolMessage>();
  readonly onDidSendMessage: vscode.Event<vscode.DebugProtocolMessage> = this.sendEmitter.event;
  private seq = 1;
  private proc: cp.ChildProcess | undefined;
  private disposed = false;
  private restarting = false;
  private terminatedSent = false;
  private stopPromise: Promise<void> | undefined;

  constructor(private readonly spec: PendingInlineRun) {}

  handleMessage(message: vscode.DebugProtocolMessage): void {
    const req = message as { seq?: number; type?: string; command?: string };
    if (req.type !== 'request' || !req.command) {
      return;
    }
    switch (req.command) {
      case 'initialize':
        this.sendResponse(req, {
          supportsTerminateRequest: true,
          supportsRestartRequest: true,
        });
        this.sendEvent('initialized');
        break;
      case 'launch':
        this.sendResponse(req, {});
        this.startGradleProcess();
        break;
      case 'restart':
        void this.handleRestart(req);
        break;
      case 'configurationDone':
      case 'threads':
        this.sendResponse(req, req.command === 'threads' ? { threads: [] } : {});
        break;
      case 'terminate':
        void this.handleStopRequest(req, true);
        break;
      case 'disconnect':
        void this.handleStopRequest(req, false);
        break;
      default:
        this.sendResponse(req, {});
        break;
    }
  }

  private async handleRestart(req: { seq?: number; command?: string }): Promise<void> {
    if (this.disposed) {
      this.sendResponse(req, {});
      return;
    }
    if (this.restarting) {
      this.sendEmitter.fire({
        seq: this.seq++,
        type: 'response',
        request_seq: req.seq ?? 0,
        success: false,
        command: req.command ?? '',
        message: 'Restart is already in progress.',
      });
      return;
    }
    this.restarting = true;
    const oldProc = this.proc;
    this.proc = undefined;
    await killProcessTreeAndWait(oldProc);
    if (this.disposed) {
      this.restarting = false;
      this.sendResponse(req, {});
      return;
    }
    if (this.spec.initScriptPath && !fs.existsSync(this.spec.initScriptPath) && this.spec.initScriptContent) {
      try {
        fs.writeFileSync(this.spec.initScriptPath, this.spec.initScriptContent, 'utf8');
      } catch {
        // ignore; Gradle will surface a clear error if the script cannot be recreated
      }
    }
    this.stopPromise = undefined;
    this.terminatedSent = false;
    this.restarting = false;
    this.emitOutput('console', '\n[KB Gradle] Restarting...\n');
    this.startGradleProcess();
    this.sendResponse(req, {});
  }

  private async handleStopRequest(
    req: { seq?: number; command?: string },
    emitTerminated: boolean
  ): Promise<void> {
    await this.stopOwnedProcess();
    this.sendResponse(req, {});
    if (emitTerminated) {
      this.emitTerminatedOnce();
    }
  }

  private stopOwnedProcess(): Promise<void> {
    if (this.stopPromise) {
      return this.stopPromise;
    }
    const owned = this.proc;
    this.proc = undefined;
    this.stopPromise = (async () => {
      await killProcessTreeAndWait(owned);
      safeUnlink(this.spec.initScriptPath);
    })();
    return this.stopPromise;
  }

  private emitTerminatedOnce(): void {
    if (this.terminatedSent || this.disposed) {
      return;
    }
    this.terminatedSent = true;
    this.sendEvent('terminated');
  }

  private startGradleProcess(): void {
    this.emitOutput('console', `[KB Gradle] > ${this.spec.exe} ${this.spec.args.join(' ')}\n`);
    const child = spawnGradleProcess(this.spec.exe, this.spec.args, {
      cwd: this.spec.cwd,
      env: this.spec.env,
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    this.proc = child;
    child.stdout?.on('data', (chunk: Buffer) => {
      this.emitOutput('stdout', chunk.toString('utf8'));
    });
    child.stderr?.on('data', (chunk: Buffer) => {
      this.emitOutput('stderr', chunk.toString('utf8'));
    });
    child.on('error', (err) => {
      if (this.restarting || this.proc !== child) {
        return;
      }
      this.emitOutput('stderr', `[KB Gradle] Failed to start Gradle: ${err.message}\n`);
      safeUnlink(this.spec.initScriptPath);
      this.emitTerminatedOnce();
    });
    child.on('exit', (code, signal) => {
      if (this.restarting || this.proc !== child) {
        return;
      }
      safeUnlink(this.spec.initScriptPath);
      this.emitOutput(
        'console',
        `\n[KB Gradle] Process exited${code !== null ? ` with code ${code}` : ''}${signal ? ` (signal ${signal})` : ''}\n`
      );
      this.sendEvent('exited', { exitCode: code ?? 0 });
      this.emitTerminatedOnce();
    });
  }

  private sendResponse(req: { seq?: number; command?: string }, body: unknown): void {
    if (this.disposed) {
      return;
    }
    this.sendEmitter.fire({
      seq: this.seq++,
      type: 'response',
      request_seq: req.seq ?? 0,
      success: true,
      command: req.command ?? '',
      body,
    });
  }

  private sendEvent(event: string, body?: unknown): void {
    if (this.disposed) {
      return;
    }
    this.sendEmitter.fire({
      seq: this.seq++,
      type: 'event',
      event,
      body,
    });
  }

  private emitOutput(category: 'console' | 'stdout' | 'stderr', output: string): void {
    this.sendEvent('output', { category, output });
  }

  dispose(): void {
    this.disposed = true;
    void this.stopOwnedProcess();
    this.sendEmitter.dispose();
  }
}


export async function prepareMainLaunch(
  req: GradleMainLaunchRequest,
  helpers: GradleRunnerHelpers
): Promise<GradleMainLaunchPlan> {
  const moduleDir = req.moduleRootDir || req.projectRoot;
  const simpleName = req.mainClass.split('.').pop() ?? req.mainClass;
  const noDebug = Boolean(req.noDebug);
  const title = req.name || `${noDebug ? 'Run' : 'Debug'} ${simpleName} (Gradle)`;
  const consoleMode =
    req.console || vscode.workspace.getConfiguration('kb.java').get<string>('run.console', 'internalConsole');

  let debugPort: number | undefined;
  if (!noDebug) {
    debugPort = await allocateFreePort();
  }

  const initScriptContent = buildMainExecInitScript({
    moduleDir,
    mainClass: req.mainClass,
    isTestSource: req.isTestSource,
    args: splitCommandArgs(req.args),
    vmArgs: splitCommandArgs(req.vmArgs),
    cwd: req.cwd || moduleDir,
    env: req.env,
    debugPort,
  });
  const initScriptPath = writeTempInitScript('kb-gradle-main', initScriptContent);

  const exe = helpers.resolveGradleExecutable(req.projectRoot);
  const args = ['kbJavaMainExec', '--init-script', initScriptPath, ...helpers.buildGradleBaseArgs(helpers.isOffline())];
  const env = helpers.buildGradleEnv(req.env);
  return {
    title,
    command: exe,
    args,
    cwd: req.projectRoot,
    env: Object.fromEntries(
      Object.entries(env).filter((entry): entry is [string, string] => typeof entry[1] === 'string')
    ),
    debugPort,
    initScriptPath,
    mainClass: req.mainClass,
    projectName: req.projectName,
    consoleMode,
    noDebug,
  };
}

function stripSkipTestArgs(baseArgs: string[]): string[] {
  const out: string[] = [];
  for (let i = 0; i < baseArgs.length; i++) {
    if (baseArgs[i] === '-x' && baseArgs[i + 1] === 'test') {
      i++;
      continue;
    }
    out.push(baseArgs[i]);
  }
  return out;
}

export async function prepareTestLaunch(
  req: GradleTestLaunchRequest,
  helpers: GradleRunnerHelpers
): Promise<GradleMainLaunchPlan> {
  const moduleDir = req.moduleRootDir || req.projectRoot;
  const simpleName = req.testClass.split('.').pop() ?? req.testClass;
  const targetLabel = req.testMethod ? `${simpleName}.${req.testMethod}` : simpleName;
  const noDebug = Boolean(req.noDebug);
  const title = req.name || `${noDebug ? 'Run' : 'Debug'} ${targetLabel} (Gradle Test)`;
  const consoleMode =
    req.console || vscode.workspace.getConfiguration('kb.java').get<string>('run.console', 'internalConsole');

  let debugPort: number | undefined;
  if (!noDebug) {
    debugPort = await allocateFreePort();
  }

  const initScriptContent = buildTestExecInitScript({
    moduleDir,
    debugPort,
  });
  const initScriptPath = writeTempInitScript('kb-gradle-test', initScriptContent);

  const taskPath = (req.testTaskPath && req.testTaskPath.trim()) || 'test';
  const testFilter = req.testMethod ? `${req.testClass}.${req.testMethod}` : req.testClass;
  const exe = helpers.resolveGradleExecutable(req.projectRoot);
  const baseArgs = stripSkipTestArgs(helpers.buildGradleBaseArgs(helpers.isOffline()));
  const args = [taskPath, '--tests', testFilter, '--init-script', initScriptPath, ...baseArgs];
  const env = helpers.buildGradleEnv();

  return {
    title,
    command: exe,
    args,
    cwd: req.projectRoot,
    env: Object.fromEntries(
      Object.entries(env).filter((entry): entry is [string, string] => typeof entry[1] === 'string')
    ),
    debugPort,
    initScriptPath,
    mainClass: req.testClass,
    projectName: req.projectName,
    consoleMode,
    noDebug,
  };
}

export async function compileForHotReload(
  req: GradleHotReloadCompileRequest,
  helpers: GradleRunnerHelpers
): Promise<GradleHotReloadCompileResult> {
  const startedAt = Date.now();
  const tasks =
    req.tasks && req.tasks.length > 0
      ? req.tasks
      : req.includeTests
        ? ['classes', 'testClasses']
        : ['classes'];
  const exe = helpers.resolveGradleExecutable(req.projectRoot);
  const baseArgs = stripSkipTestArgs(helpers.buildGradleBaseArgs(helpers.isOffline()));
  const args = [...tasks, ...baseArgs];
  const env = helpers.buildGradleEnv();

  helpers.output.appendLine(`\n[KB Gradle] Hot Code Replace compile: ${exe} ${args.join(' ')}`);

  return new Promise<GradleHotReloadCompileResult>((resolve) => {
    let stdoutBuf = '';
    let stderrBuf = '';
    let child: cp.ChildProcess;
    try {
      child = spawnGradleProcess(exe, args, {
        cwd: req.projectRoot,
        env,
      });
    } catch (err) {
      const msg = `Failed to start Gradle compile: ${String(err)}`;
      helpers.output.appendLine(`[KB Gradle] ${msg}`);
      resolve({ success: false, durationMs: Date.now() - startedAt, errors: [msg] });
      return;
    }

    child.stdout?.on('data', (chunk: Buffer) => {
      const text = chunk.toString('utf8');
      stdoutBuf += text;
      helpers.output.append(text);
    });
    child.stderr?.on('data', (chunk: Buffer) => {
      const text = chunk.toString('utf8');
      stderrBuf += text;
      helpers.output.append(text);
    });
    child.on('error', (err) => {
      const msg = `Failed to start Gradle compile: ${err.message}`;
      helpers.output.appendLine(`[KB Gradle] ${msg}`);
      resolve({ success: false, durationMs: Date.now() - startedAt, errors: [msg] });
    });
    child.on('close', (code) => {
      const durationMs = Date.now() - startedAt;
      if (code === 0) {
        helpers.output.appendLine(`[KB Gradle] Hot Code Replace compile succeeded (${durationMs}ms).`);
        resolve({ success: true, durationMs, errors: [] });
        return;
      }
      const combined = `${stderrBuf}\n${stdoutBuf}`;
      const errorLines = combined
        .split(/\r?\n/)
        .map((l) => l.trim())
        .filter((l) => l.length > 0 && (/^e:\s/i.test(l) || /\berror:/i.test(l) || /^>\s/.test(l)))
        .slice(0, 12);
      if (errorLines.length === 0) {
        errorLines.push(`Gradle compile failed with exit code ${code ?? -1}`);
      }
      helpers.output.appendLine(`[KB Gradle] Hot Code Replace compile failed (${durationMs}ms, code=${code ?? -1}).`);
      resolve({ success: false, durationMs, errors: errorLines });
    });
  });
}

export async function prepareTaskDebugLaunch(
  req: GradleTaskDebugRequest,
  helpers: GradleRunnerHelpers
): Promise<GradleMainLaunchPlan> {
  const debugPort = await allocateFreePort();
  const title = `Debug Gradle ${req.taskPath}`;
  const consoleMode =
    req.console || vscode.workspace.getConfiguration('kb.java').get<string>('run.console', 'internalConsole');

  const initScriptContent = buildTaskDebugInitScript({
    moduleDir: req.moduleRootDir || req.projectRoot,
    taskName: req.taskName,
    taskPath: req.taskPath,
    debugPort,
  });
  const initScriptPath = writeTempInitScript('kb-gradle-task', initScriptContent);

  const exe = helpers.resolveGradleExecutable(req.projectRoot);
  const args = [req.taskPath, '--init-script', initScriptPath, ...helpers.buildGradleBaseArgs(helpers.isOffline())];
  const env = helpers.buildGradleEnv();

  return {
    title,
    command: exe,
    args,
    cwd: req.projectRoot,
    env: Object.fromEntries(
      Object.entries(env).filter((entry): entry is [string, string] => typeof entry[1] === 'string')
    ),
    debugPort,
    initScriptPath,
    mainClass: req.taskPath,
    projectName: req.projectName,
    consoleMode,
    noDebug: false,
  };
}

export async function launchMainWithGradle(
  req: GradleMainLaunchRequest,
  _helpers: GradleRunnerHelpers
): Promise<boolean> {
  const consoleMode =
    req.console || vscode.workspace.getConfiguration('kb.java').get<string>('run.console', 'internalConsole');
  const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.file(req.moduleRootDir || req.projectRoot));
  const simpleName = req.mainClass.split('.').pop() ?? req.mainClass;
  const noDebug = Boolean(req.noDebug);
  await vscode.workspace.saveAll(false);
  return vscode.debug.startDebugging(
    folder,
    {
      type: 'java',
      name: req.name || `${noDebug ? 'Run' : 'Debug'} ${simpleName} (Gradle)`,
      request: 'launch',
      mainClass: req.mainClass,
      projectName: req.projectName,
      cwd: req.cwd || req.moduleRootDir || req.projectRoot,
      console: consoleMode,
      noDebug,
      __gradleLaunchRequest: { ...req, console: consoleMode },
    },
    { noDebug }
  );
}

export async function debugGradleTask(
  req: GradleTaskDebugRequest,
  _helpers: GradleRunnerHelpers
): Promise<boolean> {
  const consoleMode =
    req.console || vscode.workspace.getConfiguration('kb.java').get<string>('run.console', 'internalConsole');
  const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.file(req.moduleRootDir || req.projectRoot));
  await vscode.workspace.saveAll(false);
  return vscode.debug.startDebugging(folder, {
    type: 'java',
    name: `Debug Gradle ${req.taskPath}`,
    request: 'launch',
    mainClass: req.taskPath,
    projectName: req.projectName,
    cwd: req.projectRoot,
    console: consoleMode,
    __gradleTaskDebugRequest: { ...req, console: consoleMode },
  });
}

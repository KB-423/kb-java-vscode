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
const MAX_PENDING_INLINE_RUNS = 32;
let inlineRunCounter = 0;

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
        this.sendResponse(req, { supportsTerminateRequest: true });
        this.sendEvent('initialized');
        break;
      case 'launch':
        this.sendResponse(req, {});
        this.startGradleProcess();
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
      this.emitOutput('stderr', `[KB Gradle] Failed to start Gradle: ${err.message}\n`);
      safeUnlink(this.spec.initScriptPath);
      this.emitTerminatedOnce();
    });
    child.on('exit', (code, signal) => {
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

function createGradlePtyTerminal(
  title: string,
  exe: string,
  args: string[],
  cwd: string,
  env: NodeJS.ProcessEnv,
  initScriptPath: string,
  onOutputChunk?: (text: string) => void,
  onExitBeforeAttach?: (code: number | null) => void
): { terminal: vscode.Terminal; getProcess: () => cp.ChildProcess | undefined } {
  const writeEmitter = new vscode.EventEmitter<string>();
  const closeEmitter = new vscode.EventEmitter<number | void>();
  let proc: cp.ChildProcess | undefined;

  const pty: vscode.Pseudoterminal = {
    onDidWrite: writeEmitter.event,
    onDidClose: closeEmitter.event,
    open: () => {
      writeEmitter.fire(`\x1b[36m[KB Gradle] > ${exe} ${args.join(' ')}\x1b[0m\r\n`);
      proc = spawnGradleProcess(exe, args, {
        cwd,
        env,
        stdio: ['pipe', 'pipe', 'pipe'],
      });
      proc.stdout?.on('data', (chunk: Buffer) => {
        const text = chunk.toString('utf8');
        onOutputChunk?.(text);
        writeEmitter.fire(text.replace(/\r?\n/g, '\r\n'));
      });
      proc.stderr?.on('data', (chunk: Buffer) => {
        const text = chunk.toString('utf8');
        onOutputChunk?.(text);
        writeEmitter.fire(text.replace(/\r?\n/g, '\r\n'));
      });
      proc.on('error', (err) => {
        writeEmitter.fire(`\x1b[31m[KB Gradle] Failed to start: ${err.message}\x1b[0m\r\n`);
        safeUnlink(initScriptPath);
        onExitBeforeAttach?.(1);
      });
      proc.on('exit', (code) => {
        safeUnlink(initScriptPath);
        writeEmitter.fire(`\r\n\x1b[36m[KB Gradle] Process exited with code ${code ?? 0}\x1b[0m\r\n`);
        onExitBeforeAttach?.(code);
      });
    },
    close: () => {
      killProcessTree(proc);
      safeUnlink(initScriptPath);
      writeEmitter.dispose();
      closeEmitter.dispose();
    },
    handleInput: (data: string) => {
      if (data === '\u0003') {
        // Ctrl+C
        writeEmitter.fire('^C\r\n');
        killProcessTree(proc);
        return;
      }
      if (proc && proc.stdin && !proc.killed) {
        proc.stdin.write(data);
        writeEmitter.fire(data === '\r' ? '\r\n' : data);
      }
    },
  };

  const terminal = vscode.window.createTerminal({ name: title, pty });
  terminal.show(true);
  return { terminal, getProcess: () => proc };
}

async function launchGradleDebugSession(opts: {
  title: string;
  exe: string;
  args: string[];
  cwd: string;
  env: NodeJS.ProcessEnv;
  initScriptPath: string;
  debugPort: number;
  consoleMode: string;
  folder?: vscode.WorkspaceFolder;
  projectName?: string;
  output: vscode.OutputChannel;
}): Promise<boolean> {
  const jdwpPattern = new RegExp(`Listening for transport dt_socket at address:\\s*(?:127\\.0\\.0\\.1:)?${opts.debugPort}`);
  const useTerminal = opts.consoleMode === 'integratedTerminal' || opts.consoleMode === 'externalTerminal';

  let attached = false;
  let attachSessionId: string | undefined;
  let earlyLines: string[] = [];
  let recentText = '';
  let childProc: cp.ChildProcess | undefined;

  const triggerAttach = async (): Promise<void> => {
    if (attached) {
      return;
    }
    attached = true;
    const attachConfig: vscode.DebugConfiguration = {
      type: 'java',
      name: opts.title,
      request: 'attach',
      hostName: '127.0.0.1',
      port: opts.debugPort,
      projectName: opts.projectName,
    };

    const startListener = vscode.debug.onDidStartDebugSession((s) => {
      if (s.name === opts.title && s.configuration.port === opts.debugPort) {
        attachSessionId = s.id;
        startListener.dispose();
        if (!useTerminal && earlyLines.length > 0) {
          for (const line of earlyLines) {
            vscode.debug.activeDebugConsole.append(line);
          }
          earlyLines = [];
        }
      }
    });

    const termListener = vscode.debug.onDidTerminateDebugSession((s) => {
      if ((attachSessionId && s.id === attachSessionId) || (s.name === opts.title && s.configuration.port === opts.debugPort)) {
        termListener.dispose();
        killProcessTree(childProc);
        safeUnlink(opts.initScriptPath);
      }
    });

    const started = await vscode.debug.startDebugging(opts.folder, attachConfig);
    if (!started) {
      startListener.dispose();
      termListener.dispose();
      killProcessTree(childProc);
      safeUnlink(opts.initScriptPath);
      void vscode.window.showErrorMessage(`KB Gradle Debug: failed to attach debugger on port ${opts.debugPort}.`);
    }
  };

  if (useTerminal) {
    let resolved = false;
    let resolveReady: ((ok: boolean) => void) | undefined;
    const readyPromise = new Promise<boolean>((r) => {
      resolveReady = r;
    });

    const handle = createGradlePtyTerminal(
      opts.title,
      opts.exe,
      opts.args,
      opts.cwd,
      opts.env,
      opts.initScriptPath,
      (text) => {
        if (!attached) {
          recentText = (recentText + text).slice(-512);
          if (jdwpPattern.test(recentText)) {
            childProc = handle.getProcess();
            void triggerAttach();
            if (!resolved) {
              resolved = true;
              resolveReady?.(true);
            }
          }
        }
      },
      (code) => {
        if (!attached && !resolved) {
          resolved = true;
          void vscode.window.showErrorMessage(
            `KB Gradle Debug: Gradle exited (code ${code ?? 'unknown'}) before JDWP started. Check terminal output.`
          );
          resolveReady?.(false);
        }
      }
    );
    return readyPromise;
  }

  // internalConsole mode: stream Gradle stdout/stderr into Debug Console once attached
  return vscode.window.withProgress(
    {
      location: vscode.ProgressLocation.Notification,
      title: `KB Gradle: Starting ${opts.title}...`,
      cancellable: true,
    },
    (_progress, token) =>
      new Promise<boolean>((resolve) => {
        let settled = false;
        const finish = (ok: boolean): void => {
          if (!settled) {
            settled = true;
            resolve(ok);
          }
        };

        opts.output.appendLine(`\n[KB Gradle Debug] > ${opts.exe} ${opts.args.join(' ')}`);
        const child = spawnGradleProcess(opts.exe, opts.args, {
          cwd: opts.cwd,
          env: opts.env,
          stdio: ['ignore', 'pipe', 'pipe'],
        });
        childProc = child;

        token.onCancellationRequested(() => {
          killProcessTree(child);
          safeUnlink(opts.initScriptPath);
          finish(false);
        });

        const handleChunk = (chunk: Buffer): void => {
          const text = chunk.toString('utf8');
          if (attached && attachSessionId) {
            vscode.debug.activeDebugConsole.append(text);
          } else {
            earlyLines.push(text);
            opts.output.append(text);
          }
          if (!attached) {
            recentText = (recentText + text).slice(-512);
            if (jdwpPattern.test(recentText)) {
              void triggerAttach().then(() => finish(true));
            }
          }
        };

        child.stdout?.on('data', handleChunk);
        child.stderr?.on('data', handleChunk);
        child.on('error', (err) => {
          opts.output.appendLine(`[KB Gradle Debug] Failed to start Gradle: ${err.message}`);
          opts.output.show(true);
          safeUnlink(opts.initScriptPath);
          void vscode.window.showErrorMessage(`KB Gradle Debug: ${err.message}`);
          finish(false);
        });
        child.on('exit', (code) => {
          safeUnlink(opts.initScriptPath);
          if (!attached) {
            opts.output.show(true);
            void vscode.window.showErrorMessage(
              `KB Gradle Debug: Gradle exited (code ${code ?? 'unknown'}) before debugger could attach. See "KB Gradle" output.`
            );
            finish(false);
          }
        });
      })
  );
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

export async function launchMainWithGradle(
  req: GradleMainLaunchRequest,
  helpers: GradleRunnerHelpers
): Promise<boolean> {
  const plan = await prepareMainLaunch(req, helpers);
  const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.file(req.moduleRootDir || req.projectRoot));
  const noDebug = plan.noDebug;
  const title = plan.title;
  const consoleMode = plan.consoleMode;

  if (noDebug) {
    if (consoleMode === 'integratedTerminal' || consoleMode === 'externalTerminal') {
      createGradlePtyTerminal(
        title,
        plan.command,
        plan.args,
        plan.cwd,
        plan.env,
        plan.initScriptPath
      );
      return true;
    }
    const runId = `kb-gradle-run-${++inlineRunCounter}`;
    let initScriptContent: string | undefined;
    if (plan.initScriptPath && fs.existsSync(plan.initScriptPath)) {
      try {
        initScriptContent = fs.readFileSync(plan.initScriptPath, 'utf8');
      } catch {
        initScriptContent = undefined;
      }
    }
    pendingInlineRuns.set(runId, {
      title,
      exe: plan.command,
      args: plan.args,
      cwd: plan.cwd,
      env: plan.env,
      initScriptPath: plan.initScriptPath,
      initScriptContent,
    });
    if (pendingInlineRuns.size > MAX_PENDING_INLINE_RUNS) {
      const oldestKey = pendingInlineRuns.keys().next().value;
      if (oldestKey) {
        pendingInlineRuns.delete(oldestKey);
      }
    }
    return vscode.debug.startDebugging(
      folder,
      {
        type: 'kb-gradle-run',
        name: title,
        request: 'launch',
        __gradleRunId: runId,
      },
      { noDebug: true }
    );
  }

  return launchGradleDebugSession({
    title,
    exe: plan.command,
    args: plan.args,
    cwd: plan.cwd,
    env: plan.env,
    initScriptPath: plan.initScriptPath,
    debugPort: plan.debugPort!,
    consoleMode,
    folder,
    projectName: req.projectName,
    output: helpers.output,
  });
}

export async function debugGradleTask(
  req: GradleTaskDebugRequest,
  helpers: GradleRunnerHelpers
): Promise<boolean> {
  const debugPort = await allocateFreePort();
  const title = `Debug Gradle ${req.taskPath}`;
  const consoleMode =
    req.console || vscode.workspace.getConfiguration('kb.java').get<string>('run.console', 'internalConsole');
  const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.file(req.moduleRootDir || req.projectRoot));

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

  return launchGradleDebugSession({
    title,
    exe,
    args,
    cwd: req.projectRoot,
    env,
    initScriptPath,
    debugPort,
    consoleMode,
    folder,
    projectName: req.projectName,
    output: helpers.output,
  });
}

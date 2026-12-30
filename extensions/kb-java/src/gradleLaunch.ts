import * as cp from 'child_process';
import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import { parseJavaStackTraceLine } from './consoleLinks';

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
  initScriptPath?: string;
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

export interface MavenTestLaunchRequest {
  projectRoot: string;
  moduleRootDir?: string;
  projectName?: string;
  testClass: string;
  testMethod?: string;
  cwd?: string;
  console?: string;
  noDebug?: boolean;
  name?: string;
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

export interface KbGradleExtensionApi {
  readonly apiVersion: number;
  prepareMainLaunch(request: GradleMainLaunchRequest): Promise<GradleMainLaunchPlan>;
  prepareTestLaunch?(request: GradleTestLaunchRequest): Promise<GradleMainLaunchPlan>;
  compileForHotReload?(request: GradleHotReloadCompileRequest): Promise<GradleHotReloadCompileResult>;
}

export interface MavenHotReloadCompileRequest {
  projectRoot: string;
  moduleDirs?: string[];
  includeTests?: boolean;
}

export interface MavenHotReloadCompileResult {
  success: boolean;
  busy?: boolean;
  durationMs: number;
  errors: string[];
}

export interface KbMavenExtensionApi {
  readonly apiVersion: number;
  prepareTestLaunch(request: MavenTestLaunchRequest): Promise<GradleMainLaunchPlan>;
  compileForHotReload?(request: MavenHotReloadCompileRequest): Promise<MavenHotReloadCompileResult>;
}

function safeUnlink(filePath: string | undefined): void {
  if (!filePath) {
    return;
  }
  try {
    fs.unlinkSync(filePath);
  } catch {
    // The Gradle process may still be shutting down.
  }
}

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

function spawnOwnedProcess(
  command: string,
  args: string[],
  options: cp.SpawnOptions
): cp.ChildProcess {
  const spawnOptions: cp.SpawnOptions = {
    ...options,
    detached: process.platform !== 'win32',
  };
  if (process.platform === 'win32' && /\.(?:bat|cmd)$/i.test(command)) {
    return cp.spawn(
      process.env.ComSpec || 'cmd.exe',
      ['/d', '/s', '/c', command, ...args],
      spawnOptions
    );
  }
  return cp.spawn(command, args, spawnOptions);
}

export class GradleLaunchSessionAdapter implements vscode.DebugAdapter {
  private readonly sendEmitter = new vscode.EventEmitter<vscode.DebugProtocolMessage>();
  readonly onDidSendMessage = this.sendEmitter.event;
  private seq = 1;
  private process: cp.ChildProcess | undefined;
  private terminal: vscode.Terminal | undefined;
  private ptyClosed = false;
  private childSession: vscode.DebugSession | undefined;
  private readonly disposables: vscode.Disposable[] = [];
  private stopped = false;
  private disposed = false;
  private terminatedSent = false;
  private stopPromise: Promise<void> | undefined;
  private attachStarted = false;
  private recentOutput = '';
  private readonly lineBuffers: Record<'stdout' | 'stderr', string> = { stdout: '', stderr: '' };

  constructor(
    private readonly session: vscode.DebugSession,
    private readonly plan: GradleMainLaunchPlan,
    private readonly output: vscode.OutputChannel,
    private readonly resolveStackSource?: (
      fqn: string,
      fileName: string
    ) => { name: string; path: string } | undefined
  ) {
    this.disposables.push(
      vscode.debug.onDidStartDebugSession((child) => {
        if (child.parentSession?.id === this.session.id) {
          this.childSession = child;
        }
      }),
      vscode.debug.onDidTerminateDebugSession((child) => {
        if (child.parentSession?.id === this.session.id) {
          this.childSession = undefined;
          if (!this.stopped) {
            this.finish(0);
          }
        }
      })
    );
  }

  handleMessage(message: vscode.DebugProtocolMessage): void {
    const request = message as {
      seq?: number;
      type?: string;
      command?: string;
      arguments?: Record<string, unknown>;
    };
    if (request.type !== 'request' || !request.command) {
      return;
    }

    switch (request.command) {
      case 'initialize':
        this.sendResponse(request, {
          supportsTerminateRequest: true,
          supportTerminateDebuggee: true,
        });
        this.sendEvent('initialized');
        break;
      case 'launch':
        this.sendResponse(request, {});
        this.startProcess();
        break;
      case 'setBreakpoints': {
        const args = request.arguments as {
          breakpoints?: Array<{ line?: number; column?: number }>;
        };
        const breakpoints = (args?.breakpoints ?? []).map((breakpoint, index) => ({
          id: index + 1,
          verified: true,
          line: breakpoint.line,
          column: breakpoint.column,
        }));
        this.sendResponse(request, { breakpoints });
        break;
      }
      case 'terminate':
        void this.handleTerminateOrDisconnect(request, true);
        break;
      case 'disconnect':
        void this.handleTerminateOrDisconnect(request, false);
        break;
      case 'threads':
        this.sendResponse(request, { threads: [] });
        break;
      default:
        this.sendResponse(request, {});
        break;
    }
  }

  private startProcess(): void {
    if (this.process || this.stopped) {
      return;
    }
    this.output.appendLine(`\n[KB Gradle] > ${this.plan.command} ${this.plan.args.join(' ')}`);

    if (
      this.plan.consoleMode === 'integratedTerminal' ||
      this.plan.consoleMode === 'externalTerminal'
    ) {
      this.startInTerminal();
      return;
    }

    const child = spawnOwnedProcess(this.plan.command, this.plan.args, {
      cwd: this.plan.cwd,
      env: this.plan.env,
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    this.process = child;
    child.stdout?.on('data', (chunk: Buffer) =>
      this.handleProcessOutput('stdout', chunk.toString('utf8'))
    );
    child.stderr?.on('data', (chunk: Buffer) =>
      this.handleProcessOutput('stderr', chunk.toString('utf8'))
    );
    this.bindProcessLifecycle(child);
  }

  private startInTerminal(): void {
    const writeEmitter = new vscode.EventEmitter<string>();
    const closeEmitter = new vscode.EventEmitter<number | void>();
    this.ptyClosed = false;
    const pty: vscode.Pseudoterminal = {
      onDidWrite: writeEmitter.event,
      onDidClose: closeEmitter.event,
      open: () => {
        writeEmitter.fire(
          `\x1b[36m[KB Gradle] > ${this.plan.command} ${this.plan.args.join(' ')}\x1b[0m\r\n`
        );
        const child = spawnOwnedProcess(this.plan.command, this.plan.args, {
          cwd: this.plan.cwd,
          env: this.plan.env,
          stdio: ['pipe', 'pipe', 'pipe'],
        });
        this.process = child;
        child.stdout?.on('data', (chunk: Buffer) =>
          this.handleTerminalOutput('stdout', chunk.toString('utf8'), writeEmitter)
        );
        child.stderr?.on('data', (chunk: Buffer) =>
          this.handleTerminalOutput('stderr', chunk.toString('utf8'), writeEmitter)
        );
        this.bindProcessLifecycle(child, writeEmitter);
      },
      close: () => {
        this.ptyClosed = true;
        this.terminal = undefined;
        const wasStopped = this.stopped;
        void this.stopOwnedSession().finally(() => {
          if (!wasStopped) {
            this.emitTerminatedOnce();
          }
          writeEmitter.dispose();
          closeEmitter.dispose();
        });
      },
      handleInput: (data) => {
        if (this.stopped || this.ptyClosed) {
          return;
        }
        if (data === '\u0003') {
          writeEmitter.fire('^C\r\n');
          const wasStopped = this.stopped;
          void this.stopOwnedSession().finally(() => {
            if (!wasStopped) {
              this.emitTerminatedOnce();
            }
          });
        } else if (
          this.process?.stdin &&
          !this.process.killed &&
          !this.process.stdin.destroyed &&
          this.process.exitCode === null &&
          this.process.signalCode === null
        ) {
          this.process.stdin.write(data);
          writeEmitter.fire(data === '\r' ? '\r\n' : data);
        }
      },
    };
    this.terminal = vscode.window.createTerminal({ name: this.plan.title, pty });
    this.terminal.show(true);
  }

  private handleProcessOutput(category: 'stdout' | 'stderr', text: string): void {
    this.output.append(text);
    this.emitEnrichedOutput(category, text);
    this.detectJdwp(text);
  }

  private emitEnrichedOutput(category: 'stdout' | 'stderr', text: string): void {
    if (!this.resolveStackSource) {
      this.sendEvent('output', { category, output: text });
      return;
    }
    const combined = this.lineBuffers[category] + text;
    let start = 0;
    for (let i = 0; i < combined.length; i++) {
      if (combined[i] === '\n') {
        const line = combined.slice(start, i + 1);
        this.emitSingleOutputLine(category, line);
        start = i + 1;
      }
    }
    this.lineBuffers[category] = combined.slice(start);
  }

  private flushOutputBuffers(): void {
    for (const category of ['stdout', 'stderr'] as const) {
      const rem = this.lineBuffers[category];
      if (rem) {
        this.lineBuffers[category] = '';
        this.emitSingleOutputLine(category, rem);
      }
    }
  }

  private emitSingleOutputLine(category: 'stdout' | 'stderr', line: string): void {
    const parsed = parseJavaStackTraceLine(line);
    if (parsed && this.resolveStackSource) {
      const resolved = this.resolveStackSource(parsed.fqn, parsed.fileName);
      if (resolved?.path) {
        this.sendEvent('output', {
          category,
          output: line,
          source: { name: resolved.name, path: resolved.path },
          line: parsed.line,
        });
        return;
      }
    }
    this.sendEvent('output', { category, output: line });
  }

  private handleTerminalOutput(
    category: 'stdout' | 'stderr',
    text: string,
    writeEmitter: vscode.EventEmitter<string>
  ): void {
    this.output.append(text);
    if (!this.ptyClosed) {
      writeEmitter.fire(text.replace(/\r?\n/g, '\r\n'));
    }
    this.detectJdwp(text);
  }

  private detectJdwp(text: string): void {
    if (this.attachStarted || !this.plan.debugPort) {
      return;
    }
    this.recentOutput = (this.recentOutput + text).slice(-1024);
    const pattern = new RegExp(
      `Listening for transport dt_socket at address:\\s*(?:127\\.0\\.0\\.1:)?${this.plan.debugPort}`
    );
    if (pattern.test(this.recentOutput)) {
      this.attachStarted = true;
      void this.startJavaAttach();
    }
  }

  private async startJavaAttach(): Promise<void> {
    if (this.stopped || !this.plan.debugPort) {
      return;
    }
    const started = await vscode.debug.startDebugging(
      this.session.workspaceFolder,
      {
        type: 'java',
        name: `${this.plan.title} [Java]`,
        request: 'attach',
        hostName: '127.0.0.1',
        port: this.plan.debugPort,
        projectName: this.plan.projectName,
        __parentWorkspaceRoot: this.plan.cwd,
        __isTestSession: Boolean(
          this.session.configuration.__gradleTestRequest ||
            this.session.configuration.__mavenTestRequest
        ),
        __isMavenLaunched: Boolean(this.session.configuration.__mavenTestRequest),
      },
      {
        parentSession: this.session,
        lifecycleManagedByParent: true,
        suppressDebugToolbar: true,
        compact: false,
        consoleMode: vscode.DebugConsoleMode.MergeWithParent,
      }
    );
    if (!started) {
      this.output.appendLine('[KB Gradle] Failed to attach the Java debugger.');
      await this.stopOwnedSession();
      this.emitTerminatedOnce();
    }
  }

  private bindProcessLifecycle(
    child: cp.ChildProcess,
    writeEmitter?: vscode.EventEmitter<string>
  ): void {
    let finished = false;
    let exitDrainTimer: NodeJS.Timeout | undefined;
    const finalizeProcess = (exitCode: number, reasonText: string, isError: boolean) => {
      if (finished) {
        return;
      }
      finished = true;
      if (exitDrainTimer) {
        clearTimeout(exitDrainTimer);
        exitDrainTimer = undefined;
      }
      this.output.appendLine(`\n${reasonText}`);
      if (writeEmitter && !this.ptyClosed) {
        const color = isError ? '31' : '36';
        writeEmitter.fire(`\r\n\x1b[${color}m${reasonText}\x1b[0m\r\n`);
        writeEmitter.fire(
          '\x1b[90m(Terminal kept open for inspection. Close this tab when done.)\x1b[0m\r\n'
        );
      }
      this.finish(exitCode);
    };

    child.on('error', (error) => {
      const msg = `[KB Gradle] Failed to start: ${error.message}`;
      this.output.show(true);
      this.sendEvent('output', {
        category: 'stderr',
        output: `${msg}\n`,
      });
      finalizeProcess(1, msg, true);
    });
    child.on('exit', (code, signal) => {
      const exitCode = code ?? (signal ? 1 : 0);
      const msg = `[KB Gradle] Process exited with code ${exitCode}${signal ? ` (${signal})` : ''}`;
      if (!exitDrainTimer && !finished) {
        exitDrainTimer = setTimeout(() => finalizeProcess(exitCode, msg, exitCode !== 0), 150);
        exitDrainTimer.unref?.();
      }
    });
    child.on('close', (code, signal) => {
      const exitCode = code ?? (signal ? 1 : 0);
      const msg = `[KB Gradle] Process exited with code ${exitCode}${signal ? ` (${signal})` : ''}`;
      finalizeProcess(exitCode, msg, exitCode !== 0);
    });
  }

  private async handleTerminateOrDisconnect(
    request: { seq?: number; command?: string },
    emitTerminated: boolean
  ): Promise<void> {
    await this.stopOwnedSession();
    this.sendResponse(request, {});
    if (emitTerminated) {
      this.emitTerminatedOnce();
    }
  }

  private emitTerminatedOnce(): void {
    if (this.terminatedSent || this.disposed) {
      return;
    }
    this.terminatedSent = true;
    this.sendEvent('terminated');
  }

  private stopOwnedSession(): Promise<void> {
    if (this.stopPromise) {
      return this.stopPromise;
    }
    this.stopped = true;
    const childSession = this.childSession;
    this.childSession = undefined;
    const ownedProcess = this.process;
    this.stopPromise = (async () => {
      const tasks: Promise<unknown>[] = [killProcessTreeAndWait(ownedProcess)];
      if (childSession) {
        tasks.push(
          Promise.resolve(vscode.debug.stopDebugging(childSession)).catch(() => undefined)
        );
      }
      await Promise.all(tasks);
      safeUnlink(this.plan.initScriptPath);
    })();
    return this.stopPromise;
  }

  private finish(exitCode: number): void {
    if (this.stopped) {
      return;
    }
    this.stopped = true;
    const childSession = this.childSession;
    this.childSession = undefined;
    if (childSession) {
      void vscode.debug.stopDebugging(childSession);
    }
    safeUnlink(this.plan.initScriptPath);
    this.flushOutputBuffers();
    this.sendEvent('exited', { exitCode });
    this.emitTerminatedOnce();
  }

  private sendResponse(
    request: { seq?: number; command?: string },
    body: unknown
  ): void {
    if (this.disposed) {
      return;
    }
    this.sendEmitter.fire({
      seq: this.seq++,
      type: 'response',
      request_seq: request.seq ?? 0,
      success: true,
      command: request.command ?? '',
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

  dispose(): void {
    this.disposed = true;
    void this.stopOwnedSession();
    for (const disposable of this.disposables) {
      disposable.dispose();
    }
    this.sendEmitter.dispose();
  }
}

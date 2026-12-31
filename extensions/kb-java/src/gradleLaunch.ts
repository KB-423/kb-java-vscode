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

export interface GradleTaskDebugRequest {
  projectRoot: string;
  moduleRootDir: string;
  projectName?: string;
  taskName: string;
  taskPath: string;
  console?: string;
}

export interface KbGradleExtensionApi {
  readonly apiVersion: number;
  prepareMainLaunch(request: GradleMainLaunchRequest): Promise<GradleMainLaunchPlan>;
  prepareTestLaunch?(request: GradleTestLaunchRequest): Promise<GradleMainLaunchPlan>;
  prepareTaskDebugLaunch?(request: GradleTaskDebugRequest): Promise<GradleMainLaunchPlan>;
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

interface ReusableTerminalEntry {
  key: string;
  terminal: vscode.Terminal;
  writeEmitter: vscode.EventEmitter<string>;
  closeEmitter: vscode.EventEmitter<number | void>;
  pty: vscode.Pseudoterminal;
  opened: boolean;
  closed: boolean;
  activeOwner: GradleLaunchSessionAdapter | undefined;
}

const reusableTerminalsByKey = new Map<string, ReusableTerminalEntry>();

function buildTerminalReuseKey(plan: GradleMainLaunchPlan): string {
  const scope = plan.projectName || path.basename(plan.cwd || 'workspace');
  return `${scope}::${plan.mainClass}`;
}

function acquireReusableTerminal(
  adapter: GradleLaunchSessionAdapter,
  plan: GradleMainLaunchPlan
): ReusableTerminalEntry {
  const key = buildTerminalReuseKey(plan);
  const existing = reusableTerminalsByKey.get(key);
  if (existing && !existing.closed && existing.activeOwner === undefined) {
    existing.activeOwner = adapter;
    existing.terminal.show(true);
    return existing;
  }

  const writeEmitter = new vscode.EventEmitter<string>();
  const closeEmitter = new vscode.EventEmitter<number | void>();
  const entry: ReusableTerminalEntry = {
    key,
    terminal: undefined as unknown as vscode.Terminal,
    writeEmitter,
    closeEmitter,
    pty: undefined as unknown as vscode.Pseudoterminal,
    opened: false,
    closed: false,
    activeOwner: adapter,
  };
  const pty: vscode.Pseudoterminal = {
    onDidWrite: writeEmitter.event,
    onDidClose: closeEmitter.event,
    open: () => {
      if (entry.closed) {
        return;
      }
      entry.opened = true;
      entry.activeOwner?.onTerminalOpened(entry);
    },
    close: () => {
      entry.closed = true;
      if (reusableTerminalsByKey.get(key) === entry) {
        reusableTerminalsByKey.delete(key);
      }
      const owner = entry.activeOwner;
      entry.activeOwner = undefined;
      owner?.onTerminalTabClosed(entry);
      writeEmitter.dispose();
      closeEmitter.dispose();
    },
    handleInput: (data) => {
      if (entry.closed) {
        return;
      }
      entry.activeOwner?.onTerminalInput(entry, data);
    },
  };
  entry.pty = pty;
  const terminal = vscode.window.createTerminal({ name: plan.title, pty });
  entry.terminal = terminal;
  // Keep any currently-active primary terminal mapped; otherwise register this terminal for future reuse.
  const currentMapped = reusableTerminalsByKey.get(key);
  if (!currentMapped || currentMapped.closed) {
    reusableTerminalsByKey.set(key, entry);
  }
  terminal.show(true);
  return entry;
}

export class GradleLaunchSessionAdapter implements vscode.DebugAdapter {
  private readonly sendEmitter = new vscode.EventEmitter<vscode.DebugProtocolMessage>();
  readonly onDidSendMessage = this.sendEmitter.event;
  private seq = 1;
  private process: cp.ChildProcess | undefined;
  private terminal: vscode.Terminal | undefined;
  private terminalEntry: ReusableTerminalEntry | undefined;
  private ptyClosed = false;
  private childSession: vscode.DebugSession | undefined;
  private childSessionGeneration: number | undefined;
  private launchGeneration = 0;
  private readonly childTerminatedWaiters: Array<{ childId: string; resolve: () => void }> = [];
  private readonly disposables: vscode.Disposable[] = [];
  private stopped = false;
  private disposed = false;
  private terminatedSent = false;
  private restarting = false;
  private stopPromise: Promise<void> | undefined;
  private attachStarted = false;
  private recentOutput = '';
  private readonly lineBuffers: Record<'stdout' | 'stderr', string> = { stdout: '', stderr: '' };

  constructor(
    private readonly session: vscode.DebugSession,
    private plan: GradleMainLaunchPlan,
    private readonly output: vscode.OutputChannel,
    private readonly resolveStackSource?: (
      fqn: string,
      fileName: string
    ) => { name: string; path: string } | undefined,
    private readonly prepareRestartPlan?: () => Promise<GradleMainLaunchPlan | undefined>
  ) {
    this.disposables.push(
      vscode.debug.onDidStartDebugSession((child) => {
        if (child.parentSession?.id === this.session.id) {
          const childGen =
            typeof child.configuration?.__launchGeneration === 'number'
              ? child.configuration.__launchGeneration
              : this.launchGeneration;
          if (
            this.stopped ||
            this.disposed ||
            this.restarting ||
            childGen !== this.launchGeneration
          ) {
            void this.disconnectChildSessionDirectly(child);
            return;
          }
          this.childSession = child;
          this.childSessionGeneration = childGen;
        }
      }),
      vscode.debug.onDidTerminateDebugSession((child) => {
        if (child.parentSession?.id === this.session.id) {
          for (let i = this.childTerminatedWaiters.length - 1; i >= 0; i--) {
            if (this.childTerminatedWaiters[i].childId === child.id) {
              const [waiter] = this.childTerminatedWaiters.splice(i, 1);
              waiter.resolve();
            }
          }
          const wasCurrentChild =
            this.childSession?.id === child.id &&
            this.childSessionGeneration === this.launchGeneration;
          if (this.childSession?.id === child.id) {
            this.childSession = undefined;
            this.childSessionGeneration = undefined;
          }
          if (wasCurrentChild && !this.stopped && !this.restarting) {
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
          supportsRestartRequest: Boolean(this.prepareRestartPlan),
          supportsCompletionsRequest: true,
          supportsEvaluateForHovers: true,
        });
        this.sendEvent('initialized');
        break;
      case 'launch':
        this.launchGeneration++;
        this.sendResponse(request, {});
        this.startProcess();
        break;
      case 'restart':
        void this.handleRestart(request);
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
      case 'evaluate':
        void this.forwardChildRequest(request, 'evaluate', {
          result: '',
          variablesReference: 0,
        });
        break;
      case 'completions':
        void this.forwardChildRequest(request, 'completions', {
          targets: [],
        });
        break;
      default:
        this.sendResponse(request, {});
        break;
    }
  }

  private async forwardChildRequest(
    request: { seq?: number; command?: string; arguments?: Record<string, unknown> },
    command: string,
    fallbackBody: Record<string, unknown>
  ): Promise<void> {
    if (!this.childSession || this.stopped || this.disposed) {
      this.sendErrorResponse(
        request,
        `Java debug session is not attached yet for '${command}'.`
      );
      return;
    }
    try {
      const response = await this.childSession.customRequest(command, request.arguments);
      this.sendResponse(request, response ?? fallbackBody);
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      this.sendErrorResponse(request, message);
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
    this.ptyClosed = false;
    if (this.terminalEntry && !this.terminalEntry.closed) {
      this.terminalEntry.activeOwner = this;
      this.terminalEntry.terminal.show(true);
      if (this.terminalEntry.opened) {
        this.spawnProcessInTerminal(this.terminalEntry);
      }
      return;
    }

    const entry = acquireReusableTerminal(this, this.plan);
    this.terminalEntry = entry;
    this.terminal = entry.terminal;
    if (entry.opened) {
      this.spawnProcessInTerminal(entry);
    }
  }

  private spawnProcessInTerminal(entry: ReusableTerminalEntry): void {
    if (this.process || this.stopped || this.disposed || entry.closed) {
      return;
    }
    const { writeEmitter } = entry;
    writeEmitter.fire(
      `\r\n\x1b[36m[KB Gradle] > ${this.plan.command} ${this.plan.args.join(' ')}\x1b[0m\r\n`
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
  }

  onTerminalOpened(entry: ReusableTerminalEntry): void {
    if (this.terminalEntry !== entry) {
      return;
    }
    this.spawnProcessInTerminal(entry);
  }

  onTerminalInput(entry: ReusableTerminalEntry, data: string): void {
    if (this.terminalEntry !== entry || this.stopped || this.ptyClosed || this.restarting) {
      return;
    }
    if (data === '\u0003') {
      entry.writeEmitter.fire('^C\r\n');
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
      entry.writeEmitter.fire(data === '\r' ? '\r\n' : data);
    }
  }

  onTerminalTabClosed(entry: ReusableTerminalEntry): void {
    if (this.terminalEntry !== entry) {
      return;
    }
    this.ptyClosed = true;
    this.terminal = undefined;
    this.terminalEntry = undefined;
    const wasStopped = this.stopped;
    void this.stopOwnedSession().finally(() => {
      if (!wasStopped) {
        this.emitTerminatedOnce();
      }
    });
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
    const generation = this.launchGeneration;
    if (this.stopped || this.disposed || this.restarting || !this.plan.debugPort) {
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
        __launchGeneration: generation,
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
        consoleMode: vscode.DebugConsoleMode.Separate,
      }
    );
    if (this.stopped || this.disposed || this.restarting || generation !== this.launchGeneration) {
      return;
    }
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
      // Ignore teardown events from the previous process while a two-step restart is swapping processes.
      if (this.restarting || this.process !== child) {
        return;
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
      if (this.restarting || this.process !== child) {
        return;
      }
      const msg = `[KB Gradle] Failed to start: ${error.message}`;
      this.output.show(true);
      this.sendEvent('output', {
        category: 'stderr',
        output: `${msg}\n`,
      });
      finalizeProcess(1, msg, true);
    });
    child.on('exit', (code, signal) => {
      if (this.restarting || this.process !== child) {
        return;
      }
      const exitCode = code ?? (signal ? 1 : 0);
      const msg = `[KB Gradle] Process exited with code ${exitCode}${signal ? ` (${signal})` : ''}`;
      if (!exitDrainTimer && !finished) {
        exitDrainTimer = setTimeout(() => finalizeProcess(exitCode, msg, exitCode !== 0), 150);
        exitDrainTimer.unref?.();
      }
    });
    child.on('close', (code, signal) => {
      if (this.restarting || this.process !== child) {
        return;
      }
      const exitCode = code ?? (signal ? 1 : 0);
      const msg = `[KB Gradle] Process exited with code ${exitCode}${signal ? ` (${signal})` : ''}`;
      finalizeProcess(exitCode, msg, exitCode !== 0);
    });
  }

  private releaseTerminalOwnership(): void {
    const entry = this.terminalEntry;
    this.terminalEntry = undefined;
    this.terminal = undefined;
    if (entry && entry.activeOwner === this) {
      entry.activeOwner = undefined;
      if (!entry.closed) {
        const mapped = reusableTerminalsByKey.get(entry.key);
        if (!mapped || mapped.closed || mapped.activeOwner !== undefined) {
          reusableTerminalsByKey.set(entry.key, entry);
        }
      }
    }
  }

  private disconnectChildSessionDirectly(
    childSession: vscode.DebugSession | undefined
  ): Promise<void> {
    if (!childSession) {
      return Promise.resolve();
    }
    // customRequest bypasses lifecycleManagedByParent redirection so disconnecting the child
    // never boomerangs back to parentSession.disconnect() and cancels an in-flight restart.
    return Promise.resolve(
      childSession.customRequest('disconnect', { terminateDebuggee: false })
    )
      .then(() => undefined)
      .catch(() => undefined);
  }

  private waitForChildSessionTermination(
    childSession: vscode.DebugSession | undefined,
    graceBeforeDisconnectMs = 500,
    totalTimeoutMs = 3000
  ): Promise<void> {
    if (!childSession || this.childSession?.id !== childSession.id) {
      return Promise.resolve();
    }
    return new Promise<void>((resolve) => {
      let settled = false;
      const done = () => {
        if (settled) {
          return;
        }
        settled = true;
        clearTimeout(graceTimer);
        clearTimeout(hardTimer);
        const idx = this.childTerminatedWaiters.findIndex((w) => w.resolve === done);
        if (idx >= 0) {
          this.childTerminatedWaiters.splice(idx, 1);
        }
        resolve();
      };
      this.childTerminatedWaiters.push({ childId: childSession.id, resolve: done });
      const graceTimer = setTimeout(() => {
        if (!settled && this.childSession?.id === childSession.id) {
          void this.disconnectChildSessionDirectly(childSession);
        }
      }, graceBeforeDisconnectMs);
      graceTimer.unref?.();
      const hardTimer = setTimeout(done, totalTimeoutMs);
      hardTimer.unref?.();
    });
  }

  private async handleRestart(request: { seq?: number; command?: string }): Promise<void> {
    if (this.stopped || this.disposed) {
      this.sendErrorResponse(request, 'Debug session has already stopped.');
      return;
    }
    if (this.restarting) {
      this.sendErrorResponse(request, 'Restart is already in progress.');
      return;
    }
    if (!this.prepareRestartPlan) {
      this.sendErrorResponse(request, 'Restart is not supported for this session.');
      return;
    }

    this.launchGeneration++;
    this.restarting = true;
    try {
      // Step 1: Deterministic teardown barrier.
      // Kill the process tree first while oldChild is still attached so JVM exit naturally emits
      // VMDisconnectEvent -> DAP terminated -> oldChild.raw.disconnect() without touching parent.
      // If oldChild still lingers past the grace window (e.g. paused at a breakpoint), send a direct
      // DAP disconnect via customRequest (bypassing lifecycleManagedByParent).
      const oldProcess = this.process;
      this.process = undefined;
      const oldChild = this.childSession;
      const oldInitScript = this.plan.initScriptPath;
      await killProcessTreeAndWait(oldProcess);
      await this.waitForChildSessionTermination(oldChild, 500, 3000);
      this.childSession = undefined;
      this.childSessionGeneration = undefined;
      safeUnlink(oldInitScript);
      this.flushOutputBuffers();
      this.attachStarted = false;
      this.recentOutput = '';
      this.lineBuffers.stdout = '';
      this.lineBuffers.stderr = '';

      if (this.stopped || this.disposed) {
        this.restarting = false;
        this.sendResponse(request, {});
        return;
      }

      // Step 2: Callback to regenerate a fresh launch plan (new JDWP port + fresh init script) and relaunch.
      if (this.terminalEntry && !this.terminalEntry.closed && this.terminalEntry.opened) {
        this.terminalEntry.writeEmitter.fire('\r\n\x1b[36m[KB Gradle] Restarting...\x1b[0m\r\n');
      } else {
        this.sendEvent('output', {
          category: 'console',
          output: '\n[KB Gradle] Restarting...\n',
        });
      }
      const nextPlan = await this.prepareRestartPlan();
      if (this.stopped || this.disposed) {
        safeUnlink(nextPlan?.initScriptPath);
        this.restarting = false;
        this.sendResponse(request, {});
        return;
      }
      if (!nextPlan) {
        this.restarting = false;
        this.sendErrorResponse(request, 'Failed to prepare restart launch plan.');
        this.finish(1);
        return;
      }

      this.plan = nextPlan;
      if (this.session.configuration) {
        try {
          this.session.configuration.__gradleLaunchPlan = nextPlan;
        } catch {
          // Configuration object may be frozen in some hosts.
        }
      }
      this.restarting = false;
      this.startProcess();
      this.sendResponse(request, {});
    } catch (err) {
      this.restarting = false;
      const message = err instanceof Error ? err.message : String(err);
      this.sendErrorResponse(request, `Restart failed: ${message}`);
      this.finish(1);
    }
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
    this.launchGeneration++;
    this.stopped = true;
    const childSession = this.childSession;
    const ownedProcess = this.process;
    this.process = undefined;
    this.stopPromise = (async () => {
      await killProcessTreeAndWait(ownedProcess);
      if (childSession && this.childSession?.id === childSession.id) {
        await this.waitForChildSessionTermination(childSession, 250, 1500);
      }
      this.childSession = undefined;
      this.childSessionGeneration = undefined;
      safeUnlink(this.plan.initScriptPath);
      this.releaseTerminalOwnership();
    })();
    return this.stopPromise;
  }

  private finish(exitCode: number): void {
    if (this.stopped) {
      return;
    }
    this.launchGeneration++;
    this.stopped = true;
    const childSession = this.childSession;
    this.childSession = undefined;
    this.childSessionGeneration = undefined;
    if (childSession) {
      void this.disconnectChildSessionDirectly(childSession);
    }
    safeUnlink(this.plan.initScriptPath);
    this.flushOutputBuffers();
    this.releaseTerminalOwnership();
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

  private sendErrorResponse(
    request: { seq?: number; command?: string },
    message: string
  ): void {
    if (this.disposed) {
      return;
    }
    this.sendEmitter.fire({
      seq: this.seq++,
      type: 'response',
      request_seq: request.seq ?? 0,
      success: false,
      command: request.command ?? '',
      message,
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

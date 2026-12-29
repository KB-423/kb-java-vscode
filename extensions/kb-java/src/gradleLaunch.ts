import * as cp from 'child_process';
import * as fs from 'fs';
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

function killProcessTree(proc: cp.ChildProcess | undefined): void {
  const pid = proc?.pid;
  if (!proc || !pid || proc.exitCode !== null) {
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
  private childSession: vscode.DebugSession | undefined;
  private readonly disposables: vscode.Disposable[] = [];
  private stopped = false;
  private attachStarted = false;
  private recentOutput = '';

  constructor(
    private readonly session: vscode.DebugSession,
    private readonly plan: GradleMainLaunchPlan,
    private readonly output: vscode.OutputChannel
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
      case 'disconnect':
        this.stopOwnedSession();
        this.sendResponse(request, {});
        this.sendEvent('terminated');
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
        this.bindProcessLifecycle(child, writeEmitter, closeEmitter);
      },
      close: () => {
        const wasStopped = this.stopped;
        this.stopOwnedSession();
        if (!wasStopped) {
          this.sendEvent('terminated');
        }
        writeEmitter.dispose();
        closeEmitter.dispose();
      },
      handleInput: (data) => {
        if (data === '\u0003') {
          writeEmitter.fire('^C\r\n');
          const wasStopped = this.stopped;
          this.stopOwnedSession();
          if (!wasStopped) {
            this.sendEvent('terminated');
          }
        } else if (this.process?.stdin && !this.process.killed) {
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
    this.sendEvent('output', { category, output: text });
    this.detectJdwp(text);
  }

  private handleTerminalOutput(
    category: 'stdout' | 'stderr',
    text: string,
    writeEmitter: vscode.EventEmitter<string>
  ): void {
    this.output.append(text);
    writeEmitter.fire(text.replace(/\r?\n/g, '\r\n'));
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
      this.stopOwnedSession();
      this.sendEvent('terminated');
    }
  }

  private bindProcessLifecycle(
    child: cp.ChildProcess,
    writeEmitter?: vscode.EventEmitter<string>,
    closeEmitter?: vscode.EventEmitter<number | void>
  ): void {
    child.on('error', (error) => {
      this.output.appendLine(`[KB Gradle] Failed to start: ${error.message}`);
      this.output.show(true);
      this.sendEvent('output', {
        category: 'stderr',
        output: `[KB Gradle] Failed to start: ${error.message}\n`,
      });
      this.finish(1);
    });
    child.on('exit', (code, signal) => {
      const exitCode = code ?? (signal ? 1 : 0);
      this.output.appendLine(
        `\n[KB Gradle] Process exited with code ${exitCode}${signal ? ` (${signal})` : ''}`
      );
      writeEmitter?.fire(
        `\r\n\x1b[36m[KB Gradle] Process exited with code ${exitCode}\x1b[0m\r\n`
      );
      closeEmitter?.fire(exitCode);
      this.finish(exitCode);
    });
  }

  private stopOwnedSession(): void {
    if (this.stopped) {
      return;
    }
    this.stopped = true;
    killProcessTree(this.process);
    this.terminal?.dispose();
    this.terminal = undefined;
    const childSession = this.childSession;
    this.childSession = undefined;
    if (childSession) {
      void vscode.debug.stopDebugging(childSession);
    }
    safeUnlink(this.plan.initScriptPath);
  }

  private finish(exitCode: number): void {
    if (this.stopped) {
      return;
    }
    this.stopped = true;
    this.terminal?.dispose();
    this.terminal = undefined;
    const childSession = this.childSession;
    this.childSession = undefined;
    if (childSession) {
      void vscode.debug.stopDebugging(childSession);
    }
    safeUnlink(this.plan.initScriptPath);
    this.sendEvent('exited', { exitCode });
    this.sendEvent('terminated');
  }

  private sendResponse(
    request: { seq?: number; command?: string },
    body: unknown
  ): void {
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
    this.sendEmitter.fire({
      seq: this.seq++,
      type: 'event',
      event,
      body,
    });
  }

  dispose(): void {
    this.stopOwnedSession();
    for (const disposable of this.disposables) {
      disposable.dispose();
    }
    this.sendEmitter.dispose();
  }
}

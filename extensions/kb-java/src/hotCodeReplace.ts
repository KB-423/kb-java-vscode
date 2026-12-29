import * as path from 'path';
import * as vscode from 'vscode';
import type { ModuleInfo, WorkspaceContext } from './api';
import type {
  GradleHotReloadCompileRequest,
  GradleHotReloadCompileResult,
  MavenHotReloadCompileRequest,
  MavenHotReloadCompileResult,
} from './gradleLaunch';

export type HotCodeReplaceMode = 'auto' | 'manual' | 'never';
export type HotCodeReplaceFailureAction = 'prompt' | 'restart';

export interface HotCodeReplaceCompileResult {
  success: boolean;
  needsFullBuild: boolean;
  compiledFiles: number;
  copiedResources: number;
  durationMs: number;
  errors: string[];
  updatedClassFiles?: string[];
}

export interface HotCodeReplaceDeps {
  outputChannel: vscode.OutputChannel;
  isJavaBackendReady: () => boolean;
  sendJavaServerRequest: <R>(method: string, params?: unknown) => Promise<R | undefined>;
  getWorkspaces: () => WorkspaceContext[];
  findWorkspaceAndModule: (
    fsPath?: string,
    projectName?: string,
    mainClass?: string
  ) => { ws?: WorkspaceContext; mod?: ModuleInfo };
  compileGradleForHotReload: (
    request: GradleHotReloadCompileRequest
  ) => Promise<GradleHotReloadCompileResult | undefined>;
  compileMavenForHotReload?: (
    request: MavenHotReloadCompileRequest
  ) => Promise<MavenHotReloadCompileResult | undefined>;
}

interface TrackedJdwpSession {
  session: vscode.DebugSession;
  parentSession?: vscode.DebugSession;
  projectName?: string;
  workspaceRoot?: string;
  mainClass?: string;
  isTestSession: boolean;
  isMavenLaunched: boolean;
  isRemoteAttach: boolean;
  lastEndMessage?: string;
}

interface RedefineClassesResponseBody {
  changedClasses?: string[];
  errorMessage?: string;
}

const JAVA_DEBUG_TYPES = new Set(['java', 'kb-java']);
const AUTO_HCR_DEBOUNCE_MS = 400;

function normalizePathKey(p: string): string {
  const resolved = path.resolve(p);
  return process.platform === 'win32' ? resolved.toLowerCase() : resolved;
}

function isPathInsideDir(targetPath: string, rootDir: string): boolean {
  const normTarget = normalizePathKey(targetPath);
  const normRoot = normalizePathKey(rootDir);
  return normTarget === normRoot || normTarget.startsWith(normRoot + path.sep);
}

function isJavaOrKotlinFile(fsPath: string): boolean {
  return fsPath.endsWith('.java') || fsPath.endsWith('.kt');
}

export function getHotCodeReplaceMode(): HotCodeReplaceMode {
  const raw = vscode.workspace
    .getConfiguration('kb.java')
    .get<string>('debug.hotCodeReplace', 'auto');
  if (raw === 'manual' || raw === 'never' || raw === 'auto') {
    return raw;
  }
  return 'auto';
}

export function getHotCodeReplaceFailureAction(): HotCodeReplaceFailureAction {
  const raw = vscode.workspace
    .getConfiguration('kb.java')
    .get<string>('debug.hotCodeReplace.onFailure', 'prompt');
  return raw === 'restart' ? 'restart' : 'prompt';
}

function findModuleForFile(ws: WorkspaceContext, fsPath: string): ModuleInfo | undefined {
  let bestMod: ModuleInfo | undefined;
  let bestScore = -1;
  for (const mod of ws.modules) {
    const roots = [
      ...(mod.sourceRoots ?? []),
      ...(mod.testSourceRoots ?? []),
      ...(mod.resourceRoots ?? []),
    ];
    for (const root of roots) {
      if (root && isPathInsideDir(fsPath, root) && root.length > bestScore) {
        bestMod = mod;
        bestScore = root.length;
      }
    }
    if (mod.rootDir && isPathInsideDir(fsPath, mod.rootDir)) {
      const score = mod.rootDir.length - 10000;
      if (score > bestScore) {
        bestMod = mod;
        bestScore = score;
      }
    }
  }
  return bestMod;
}

function resolveGradleCompileTasks(
  ws: WorkspaceContext,
  primaryMod: ModuleInfo | undefined,
  changedFiles: string[],
  includeTests: boolean
): string[] {
  const targetModules: ModuleInfo[] = [];
  const seenModKeys = new Set<string>();
  const addMod = (mod: ModuleInfo | undefined) => {
    if (!mod) {
      return;
    }
    const key = mod.rootDir ? normalizePathKey(mod.rootDir) : mod.name;
    if (seenModKeys.has(key)) {
      return;
    }
    seenModKeys.add(key);
    targetModules.push(mod);
  };

  for (const file of changedFiles) {
    addMod(findModuleForFile(ws, file));
  }
  addMod(primaryMod);

  const tasks: string[] = [];
  const seenTasks = new Set<string>();
  const addTask = (taskPath: string | undefined) => {
    if (taskPath && !seenTasks.has(taskPath)) {
      seenTasks.add(taskPath);
      tasks.push(taskPath);
    }
  };

  for (const mod of targetModules) {
    if (mod.tasks && mod.tasks.length > 0) {
      addTask(mod.tasks.find((t) => t.name === 'classes')?.path);
      if (includeTests) {
        addTask(mod.tasks.find((t) => t.name === 'testClasses')?.path);
      }
    }
  }

  if (tasks.length === 0) {
    tasks.push('classes');
    if (includeTests) {
      tasks.push('testClasses');
    }
  }
  return tasks;
}

function formatShortClassList(classNames: string[]): string {
  const simpleNames = classNames.map((n) => n.split('.').pop() ?? n);
  const preview = simpleNames.slice(0, 3).join(', ');
  return simpleNames.length > 3 ? `${preview} +${simpleNames.length - 3} more` : preview;
}

export class HotCodeReplaceManager implements vscode.Disposable {
  private readonly activeJdwpSessions = new Map<string, TrackedJdwpSession>();
  private readonly dirtyFiles = new Set<string>();
  private readonly pendingAutoFiles = new Set<string>();
  private debounceTimer: NodeJS.Timeout | undefined;
  private inFlight: Promise<void> | undefined;
  private suppressAutoUntil = 0;
  private savingAllDepth = 0;

  constructor(private readonly deps: HotCodeReplaceDeps) {}

  register(context: vscode.ExtensionContext): void {
    this.updateHasDebugSessionContext();

    if (typeof vscode.debug.onDidStartDebugSession === 'function') {
      context.subscriptions.push(
        vscode.debug.onDidStartDebugSession((session) => {
          this.trackSession(session);
        })
      );
    }

    if (typeof vscode.debug.onDidTerminateDebugSession === 'function') {
      context.subscriptions.push(
        vscode.debug.onDidTerminateDebugSession((session) => {
          this.untrackSession(session);
        })
      );
    }

    if (typeof vscode.debug.registerDebugAdapterTrackerFactory === 'function') {
      const factory: vscode.DebugAdapterTrackerFactory = {
        createDebugAdapterTracker: (session: vscode.DebugSession): vscode.DebugAdapterTracker | undefined => {
          if (!JAVA_DEBUG_TYPES.has(session.type)) {
            return undefined;
          }
          this.trackSession(session);
          return {
            onDidSendMessage: (message: unknown) => {
              if (!message || typeof message !== 'object') {
                return;
              }
              const msg = message as {
                type?: string;
                event?: string;
                body?: { changeType?: string; message?: string };
              };
              if (msg.type === 'event' && msg.event === 'hotcodereplace') {
                const tracked = this.activeJdwpSessions.get(session.id);
                if (tracked && msg.body?.changeType === 'END' && typeof msg.body.message === 'string') {
                  tracked.lastEndMessage = msg.body.message;
                }
              }
            },
            onWillStopSession: () => {
              this.untrackSession(session);
            },
          };
        },
      };
      for (const debugType of JAVA_DEBUG_TYPES) {
        context.subscriptions.push(vscode.debug.registerDebugAdapterTrackerFactory(debugType, factory));
      }
    }

    context.subscriptions.push(this);
  }

  suppressAutoTrigger(durationMs = 1500): void {
    this.suppressAutoUntil = Math.max(this.suppressAutoUntil, Date.now() + durationMs);
  }

  hasActiveDebugSession(): boolean {
    return this.activeJdwpSessions.size > 0;
  }

  onDidSaveDocument(doc: vscode.TextDocument): void {
    if (doc.uri.scheme !== 'file' || !isJavaOrKotlinFile(doc.uri.fsPath)) {
      return;
    }
    this.dirtyFiles.add(path.resolve(doc.uri.fsPath));

    if (getHotCodeReplaceMode() !== 'auto') {
      return;
    }
    if (this.activeJdwpSessions.size === 0) {
      return;
    }
    if (this.savingAllDepth > 0 || Date.now() < this.suppressAutoUntil) {
      return;
    }

    const matchingSessions = this.findSessionsForFile(doc.uri.fsPath);
    if (matchingSessions.length === 0) {
      return;
    }

    this.pendingAutoFiles.add(path.resolve(doc.uri.fsPath));
    if (this.debounceTimer) {
      clearTimeout(this.debounceTimer);
    }
    this.debounceTimer = setTimeout(() => {
      this.debounceTimer = undefined;
      const files = Array.from(this.pendingAutoFiles);
      this.pendingAutoFiles.clear();
      if (getHotCodeReplaceMode() !== 'auto' || this.activeJdwpSessions.size === 0) {
        return;
      }
      const sessions = this.findSessionsForFiles(files);
      if (sessions.length === 0) {
        return;
      }
      void this.enqueueExecution('auto', sessions, files);
    }, AUTO_HCR_DEBOUNCE_MS);
  }

  async triggerManual(): Promise<void> {
    const mode = getHotCodeReplaceMode();
    if (mode === 'never') {
      void vscode.window.showWarningMessage(
        'KB Java: Hot Code Replace is disabled (kb.java.debug.hotCodeReplace = "never").'
      );
      return;
    }
    if (this.activeJdwpSessions.size === 0) {
      // No active JDWP debug session: stay silent instead of popping up errors when debugging is not running.
      return;
    }

    const sessions = this.resolveManualTargetSessions();
    if (sessions.length === 0) {
      return;
    }
    const files = Array.from(this.dirtyFiles);
    await this.enqueueExecution('manual', sessions, files);
  }

  private trackSession(session: vscode.DebugSession): void {
    if (!JAVA_DEBUG_TYPES.has(session.type)) {
      return;
    }
    const cfg = session.configuration ?? {};
    // Ignore non-debug Run sessions and parent Gradle/Maven process wrapper adapters (wait for child attach session).
    if (cfg.noDebug === true || cfg.__gradleLaunchPlan) {
      return;
    }
    const parentSession = session.parentSession;
    const isRemoteAttach = cfg.request === 'attach' && !parentSession;
    const workspaceRoot =
      typeof cfg.__parentWorkspaceRoot === 'string' && cfg.__parentWorkspaceRoot
        ? cfg.__parentWorkspaceRoot
        : typeof cfg.cwd === 'string' && cfg.cwd
          ? cfg.cwd
          : session.workspaceFolder?.uri.fsPath;
    const isTestSession = Boolean(
      cfg.__isTestSession ||
        parentSession?.configuration?.__gradleTestRequest ||
        parentSession?.configuration?.__mavenTestRequest
    );
    const isMavenLaunched = Boolean(
      cfg.__isMavenLaunched || parentSession?.configuration?.__mavenTestRequest
    );
    this.activeJdwpSessions.set(session.id, {
      session,
      parentSession,
      projectName: typeof cfg.projectName === 'string' ? cfg.projectName : undefined,
      workspaceRoot,
      mainClass: typeof cfg.mainClass === 'string' ? cfg.mainClass : undefined,
      isTestSession,
      isMavenLaunched,
      isRemoteAttach,
    });
    this.updateHasDebugSessionContext();
  }

  private untrackSession(session: vscode.DebugSession): void {
    let removed = this.activeJdwpSessions.delete(session.id);
    for (const [id, tracked] of this.activeJdwpSessions.entries()) {
      if (tracked.parentSession?.id === session.id) {
        this.activeJdwpSessions.delete(id);
        removed = true;
      }
    }
    if (removed) {
      this.updateHasDebugSessionContext();
    }
  }

  private updateHasDebugSessionContext(): void {
    if (typeof vscode.commands?.executeCommand === 'function') {
      void vscode.commands.executeCommand(
        'setContext',
        'kb.java.hasDebugSession',
        this.activeJdwpSessions.size > 0
      );
    }
  }

  private resolveWorkspaceForSession(tracked: TrackedJdwpSession): {
    ws?: WorkspaceContext;
    mod?: ModuleInfo;
  } {
    const fromHint = this.deps.findWorkspaceAndModule(
      tracked.workspaceRoot,
      tracked.projectName,
      tracked.mainClass
    );
    if (fromHint.ws) {
      return fromHint;
    }
    const all = this.deps.getWorkspaces();
    return all.length === 1 ? { ws: all[0], mod: all[0].modules[0] } : {};
  }

  private findSessionsForFile(fsPath: string): TrackedJdwpSession[] {
    const matched: TrackedJdwpSession[] = [];
    for (const tracked of this.activeJdwpSessions.values()) {
      const { ws } = this.resolveWorkspaceForSession(tracked);
      if (ws && isPathInsideDir(fsPath, ws.projectRoot)) {
        matched.push(tracked);
      } else if (tracked.workspaceRoot && isPathInsideDir(fsPath, tracked.workspaceRoot)) {
        matched.push(tracked);
      }
    }
    return matched;
  }

  private findSessionsForFiles(files: string[]): TrackedJdwpSession[] {
    const seen = new Set<string>();
    const result: TrackedJdwpSession[] = [];
    for (const file of files) {
      for (const s of this.findSessionsForFile(file)) {
        if (!seen.has(s.session.id)) {
          seen.add(s.session.id);
          result.push(s);
        }
      }
    }
    return result;
  }

  private resolveManualTargetSessions(): TrackedJdwpSession[] {
    const active = vscode.debug.activeDebugSession;
    if (active) {
      const direct = this.activeJdwpSessions.get(active.id);
      if (direct) {
        return [direct];
      }
      const children = Array.from(this.activeJdwpSessions.values()).filter(
        (t) => t.parentSession?.id === active.id
      );
      if (children.length > 0) {
        return children;
      }
    }
    return Array.from(this.activeJdwpSessions.values());
  }

  private enqueueExecution(
    trigger: 'auto' | 'manual',
    targetSessions: TrackedJdwpSession[],
    changedFiles: string[]
  ): Promise<void> {
    const previous = this.inFlight ?? Promise.resolve();
    const run = previous
      .catch(() => undefined)
      .then(() => this.execute(trigger, targetSessions, changedFiles));
    this.inFlight = run.finally(() => {
      if (this.inFlight === run) {
        this.inFlight = undefined;
      }
    });
    return run;
  }

  private async execute(
    trigger: 'auto' | 'manual',
    targetSessions: TrackedJdwpSession[],
    changedFiles: string[]
  ): Promise<void> {
    const liveSessions = targetSessions.filter((t) => this.activeJdwpSessions.has(t.session.id));
    if (liveSessions.length === 0) {
      return;
    }

    if (typeof vscode.workspace.saveAll === 'function') {
      this.savingAllDepth++;
      try {
        await vscode.workspace.saveAll(false);
      } finally {
        this.savingAllDepth = Math.max(0, this.savingAllDepth - 1);
      }
    }

    this.deps.outputChannel.appendLine(
      `\n[KB Java HCR] Starting Hot Code Replace (${trigger}, ${liveSessions.length} session(s))...`
    );

    const failures: Array<{ message: string; session?: TrackedJdwpSession }> = [];
    const reloadedClasses = new Set<string>();
    let anyCompiledNewClasses = false;
    let unloadedHintMessage: string | undefined;

    // Group target sessions by owning workspace so we compile each workspace once.
    const workspaceGroups = new Map<
      string,
      { ws?: WorkspaceContext; mod?: ModuleInfo; sessions: TrackedJdwpSession[] }
    >();
    for (const tracked of liveSessions) {
      const { ws, mod } = this.resolveWorkspaceForSession(tracked);
      const key = ws ? ws.workspaceId : `detached::${tracked.session.id}`;
      let group = workspaceGroups.get(key);
      if (!group) {
        group = { ws, mod, sessions: [] };
        workspaceGroups.set(key, group);
      }
      group.sessions.push(tracked);
    }

    const readySessions: TrackedJdwpSession[] = [];

    for (const group of workspaceGroups.values()) {
      const ws = group.ws;
      if (!ws) {
        // Remote attach or standalone session without workspace model: skip compile and still try JDWP redefine.
        readySessions.push(...group.sessions);
        continue;
      }

      const includeTests = group.sessions.some((s) => s.isTestSession);
      const wsFiles = changedFiles.filter((f) => isPathInsideDir(f, ws.projectRoot));
      const hasKotlinChanges = wsFiles.some((f) => f.endsWith('.kt'));
      const modIsKotlinOnly =
        Boolean(group.mod?.languages?.includes('kotlin')) &&
        !group.mod?.languages?.includes('java') &&
        wsFiles.length === 0;

      if (ws.buildTool === 'gradle') {
        // Delegate all Gradle HCR compilation (Java & Kotlin) to Gradle itself so
        // toolchain JDK, Lombok/APT versions, and compilerArgs match the launch build.
        const tasks = resolveGradleCompileTasks(ws, group.mod, wsFiles, includeTests);
        const gradleRes = await this.deps.compileGradleForHotReload({
          projectRoot: ws.projectRoot,
          moduleRootDir: group.mod?.rootDir ?? ws.projectRoot,
          projectName: group.mod?.name,
          tasks,
          includeTests,
        });
        if (!gradleRes || !gradleRes.success) {
          const firstErr =
            gradleRes?.errors?.[0] ?? 'Gradle compilation failed during Hot Code Replace.';
          this.deps.outputChannel.appendLine(`[KB Java HCR] Gradle compile failed: ${firstErr}`);
          for (const err of gradleRes?.errors ?? []) {
            this.deps.outputChannel.appendLine(`  ${err}`);
          }
          failures.push({
            message: `Compilation failed: ${firstErr}`,
            session: group.sessions[0],
          });
          continue;
        }
        this.deps.outputChannel.appendLine(
          `[KB Java HCR] Gradle compile succeeded (${tasks.join(', ')} in ${gradleRes.durationMs}ms).`
        );
        anyCompiledNewClasses = true;
        readySessions.push(...group.sessions);
        continue;
      }

      if (ws.buildTool === 'maven' && group.sessions.some((s) => s.isMavenLaunched)) {
        const moduleDirs: string[] = [];
        const seenDirs = new Set<string>();
        const addDir = (dir: string | undefined) => {
          if (!dir) {
            return;
          }
          const key = normalizePathKey(dir);
          if (!seenDirs.has(key)) {
            seenDirs.add(key);
            moduleDirs.push(dir);
          }
        };
        for (const file of wsFiles) {
          addDir(findModuleForFile(ws, file)?.rootDir);
        }
        addDir(group.mod?.rootDir);

        const mavenRes = this.deps.compileMavenForHotReload
          ? await this.deps.compileMavenForHotReload({
              projectRoot: ws.projectRoot,
              moduleDirs,
              includeTests,
            })
          : undefined;
        if (!mavenRes || !mavenRes.success) {
          const firstErr =
            mavenRes?.errors?.[0] ?? 'Maven compilation failed during Hot Code Replace.';
          this.deps.outputChannel.appendLine(`[KB Java HCR] Maven compile failed: ${firstErr}`);
          for (const err of mavenRes?.errors ?? []) {
            this.deps.outputChannel.appendLine(`  ${err}`);
          }
          failures.push({
            message: `Compilation failed: ${firstErr}`,
            session: group.sessions[0],
          });
          continue;
        }
        this.deps.outputChannel.appendLine(
          `[KB Java HCR] Maven compile succeeded (${includeTests ? 'test-compile' : 'compile'} in ${mavenRes.durationMs}ms).`
        );
        anyCompiledNewClasses = true;
        readySessions.push(...group.sessions);
        continue;
      }

      if (hasKotlinChanges || modIsKotlinOnly) {
        const msg = `Hot Code Replace for Kotlin files (.kt) is only supported in Gradle projects (${path.basename(ws.projectRoot)}).`;
        this.deps.outputChannel.appendLine(`[KB Java HCR] ${msg}`);
        failures.push({ message: msg, session: group.sessions[0] });
        continue;
      }

      if (!this.deps.isJavaBackendReady()) {
        const msg = 'KB Java Language Server is not ready for Hot Code Replace.';
        this.deps.outputChannel.appendLine(`[KB Java HCR] ${msg}`);
        failures.push({ message: msg, session: group.sessions[0] });
        continue;
      }

      let compileRes: HotCodeReplaceCompileResult | undefined;
      try {
        compileRes = await this.deps.sendJavaServerRequest<HotCodeReplaceCompileResult>(
          'kb/compileWorkspace',
          {
            workspaceId: ws.workspaceId,
            includeTests,
          }
        );
      } catch (err) {
        const msg = `Incremental compile request failed: ${String(err)}`;
        this.deps.outputChannel.appendLine(`[KB Java HCR] ${msg}`);
        failures.push({ message: msg, session: group.sessions[0] });
        continue;
      }

      if (!compileRes || !compileRes.success) {
        const firstErr =
          compileRes?.errors?.[0] ??
          (compileRes?.needsFullBuild
            ? 'Compiled output classes are missing. Run a full build or restart the debug session.'
            : 'Incremental compilation failed.');
        this.deps.outputChannel.appendLine(`[KB Java HCR] Compilation failed: ${firstErr}`);
        for (const err of compileRes?.errors ?? []) {
          this.deps.outputChannel.appendLine(`  ${err}`);
        }
        failures.push({
          message: `Compilation failed: ${firstErr}`,
          session: group.sessions[0],
        });
        continue;
      }

      if ((compileRes.updatedClassFiles?.length ?? 0) > 0 || compileRes.compiledFiles > 0) {
        anyCompiledNewClasses = true;
      }
      this.deps.outputChannel.appendLine(
        `[KB Java HCR] Incremental compile succeeded (${compileRes.compiledFiles} file(s), ${compileRes.copiedResources} resource(s) in ${compileRes.durationMs}ms).`
      );
      readySessions.push(...group.sessions);
    }

    for (const tracked of readySessions) {
      if (!this.activeJdwpSessions.has(tracked.session.id)) {
        continue;
      }
      tracked.lastEndMessage = undefined;
      try {
        const res = (await tracked.session.customRequest(
          'redefineClasses'
        )) as RedefineClassesResponseBody | undefined;
        if (res?.errorMessage) {
          this.deps.outputChannel.appendLine(
            `[KB Java HCR] Redefine failed for '${tracked.session.name}': ${res.errorMessage}`
          );
          failures.push({ message: res.errorMessage, session: tracked });
          continue;
        }
        const changed = Array.isArray(res?.changedClasses) ? res.changedClasses : [];
        for (const cls of changed) {
          reloadedClasses.add(cls);
        }
        if (changed.length > 0) {
          this.deps.outputChannel.appendLine(
            `[KB Java HCR] Redefined ${changed.length} class(es) in '${tracked.session.name}': ${changed.join(', ')}`
          );
          try {
            await tracked.session.customRequest('refreshFrames', {});
          } catch {
            // refreshFrames is best-effort (no-op when no thread is paused)
          }
        } else {
          const endMessage = tracked.lastEndMessage as string | undefined;
          if (endMessage) {
            this.deps.outputChannel.appendLine(`[KB Java HCR] ${endMessage}`);
            if (endMessage.includes('not yet loaded')) {
              unloadedHintMessage = endMessage;
            }
          }
        }
      } catch (err) {
        const msg = `Hot Code Replace failed: ${err instanceof Error ? err.message : String(err)}`;
        this.deps.outputChannel.appendLine(`[KB Java HCR] ${msg}`);
        failures.push({ message: msg, session: tracked });
      }
    }

    if (failures.length === 0) {
      for (const f of changedFiles) {
        this.dirtyFiles.delete(f);
      }
      const reloadedList = Array.from(reloadedClasses);
      if (reloadedList.length > 0) {
        void vscode.window.showInformationMessage(
          `KB Java Hot Code Replace: Reloaded ${reloadedList.length} class(es) (${formatShortClassList(reloadedList)}).`
        );
      } else if (unloadedHintMessage || anyCompiledNewClasses) {
        void vscode.window.showInformationMessage(
          `KB Java Hot Code Replace: ${unloadedHintMessage ?? 'Compiled changes for unloaded class(es); new bytecode will take effect on first load.'}`
        );
      } else {
        void vscode.window.showInformationMessage(
          'KB Java Hot Code Replace: No bytecode changes to reload.'
        );
      }
      return;
    }

    const primaryFailure = failures[0];
    const failureAction = getHotCodeReplaceFailureAction();
    const restartTarget = primaryFailure.session && !primaryFailure.session.isRemoteAttach
      ? primaryFailure.session
      : undefined;

    if (failureAction === 'restart' && restartTarget) {
      void vscode.window.showErrorMessage(
        `KB Java Hot Code Replace failed: ${primaryFailure.message} Restarting debug session...`
      );
      await this.restartDebugSession(restartTarget);
      return;
    }

    const actions = restartTarget ? ['Restart', 'Show Output'] : ['Show Output'];
    const choice = await vscode.window.showErrorMessage(
      `KB Java Hot Code Replace failed: ${primaryFailure.message}`,
      ...actions
    );
    if (choice === 'Restart' && restartTarget) {
      await this.restartDebugSession(restartTarget);
    } else if (choice === 'Show Output') {
      this.deps.outputChannel.show(true);
    }
  }

  private async restartDebugSession(tracked: TrackedJdwpSession): Promise<void> {
    const rootSession = tracked.parentSession ?? tracked.session;
    const rawConfig = { ...(rootSession.configuration ?? {}) };
    delete rawConfig.__preparedAt;
    delete rawConfig.__planToken;
    delete rawConfig.__gradleLaunchPlan;
    delete rawConfig.__compiledAt;
    delete rawConfig.__compileToken;
    const folder = rootSession.workspaceFolder;

    this.suppressAutoTrigger(3000);
    try {
      if (typeof vscode.debug.stopDebugging === 'function') {
        await vscode.debug.stopDebugging(rootSession);
      }
    } catch {
      // ignore stop errors
    }
    if (typeof vscode.debug.startDebugging === 'function') {
      await vscode.debug.startDebugging(folder, rawConfig as vscode.DebugConfiguration);
    }
  }

  dispose(): void {
    if (this.debounceTimer) {
      clearTimeout(this.debounceTimer);
      this.debounceTimer = undefined;
    }
    this.activeJdwpSessions.clear();
    this.dirtyFiles.clear();
    this.pendingAutoFiles.clear();
    this.updateHasDebugSessionContext();
  }
}

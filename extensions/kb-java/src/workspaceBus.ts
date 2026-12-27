import * as vscode from 'vscode';
import type {
  BuildSource,
  KbWorkspaceBusApi,
  WorkspaceContext,
  WorkspaceSubscribeOptions,
} from '@kb-lang/workspace-protocol';

export interface WorkspaceBusHooks {
  onWorkspacePublished?: (workspace: WorkspaceContext) => void;
  onWorkspaceCleared?: (workspaceId: string, source?: BuildSource) => void;
  sendJvmRequest?: <R = unknown>(method: string, params?: unknown) => Promise<R | undefined>;
  sendJvmNotification?: (method: string, params?: unknown) => void;
}

function cacheKey(rootPath: string, source: BuildSource): string {
  return `${source}::${rootPath}`;
}

function matchesSources(source: BuildSource, allowed?: BuildSource[]): boolean {
  return !allowed || allowed.length === 0 || allowed.includes(source);
}

/**
 * Sticky in-process workspace bus hosted directly inside the unified {@code kb-java} extension.
 * {@code kb-gradle} and {@code kb-maven} publish {@link WorkspaceContext} snapshots here.
 */
export function createWorkspaceBus(
  context: vscode.ExtensionContext,
  hooks: WorkspaceBusHooks = {}
): KbWorkspaceBusApi {
  const store = new Map<string, WorkspaceContext>();
  const emitter = new vscode.EventEmitter<WorkspaceContext>();
  context.subscriptions.push(emitter);

  return {
    apiVersion: 2,
    publishWorkspace(wsContext) {
      const snapshot: WorkspaceContext = {
        ...wsContext,
        revision: wsContext.revision ?? Date.now(),
      };
      store.set(cacheKey(snapshot.projectRoot, snapshot.buildTool), snapshot);
      emitter.fire(snapshot);
      hooks.onWorkspacePublished?.(snapshot);
    },
    clearWorkspace(rootPath, source) {
      const existing = store.get(cacheKey(rootPath, source));
      store.delete(cacheKey(rootPath, source));
      if (existing) {
        hooks.onWorkspaceCleared?.(existing.workspaceId, source);
      }
    },
    getWorkspace(rootPath, source) {
      if (source) {
        return store.get(cacheKey(rootPath, source));
      }
      for (const workspace of store.values()) {
        if (workspace.projectRoot === rootPath) {
          return workspace;
        }
      }
      return undefined;
    },
    getAllWorkspaces(sources) {
      return Array.from(store.values())
        .filter((workspace) => matchesSources(workspace.buildTool, sources))
        .sort((left, right) => (left.revision ?? 0) - (right.revision ?? 0));
    },
    subscribeWorkspace(listener, options: WorkspaceSubscribeOptions = {}) {
      const { sources, replay = true } = options;
      if (replay) {
        for (const workspace of store.values()) {
          if (matchesSources(workspace.buildTool, sources)) {
            listener(workspace);
          }
        }
      }
      return emitter.event((workspace) => {
        if (matchesSources(workspace.buildTool, sources)) {
          listener(workspace);
        }
      });
    },
    isUnifiedJvmServerEnabled() {
      return true;
    },
    sendJvmRequest<R>(method: string, params?: unknown) {
      return hooks.sendJvmRequest ? hooks.sendJvmRequest<R>(method, params) : Promise.resolve(undefined);
    },
    sendJvmNotification(method: string, params?: unknown) {
      hooks.sendJvmNotification?.(method, params);
    },
  };
}

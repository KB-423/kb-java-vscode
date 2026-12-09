import * as vscode from 'vscode';
import type {
  BuildSource,
  KbWorkspaceBusApi,
  WorkspaceContext,
  WorkspaceSubscribeOptions,
} from '@kb-lang/workspace-protocol';

function cacheKey(rootPath: string, source: BuildSource): string {
  return `${source}::${rootPath}`;
}

function matchesSources(source: BuildSource, allowed?: BuildSource[]): boolean {
  return !allowed || allowed.length === 0 || allowed.includes(source);
}

export function activate(context: vscode.ExtensionContext): KbWorkspaceBusApi {
  const store = new Map<string, WorkspaceContext>();
  const emitter = new vscode.EventEmitter<WorkspaceContext>();
  context.subscriptions.push(emitter);

  const api: KbWorkspaceBusApi = {
    apiVersion: 1,
    publishWorkspace(context) {
      const snapshot: WorkspaceContext = {
        ...context,
        revision: context.revision ?? Date.now(),
      };
      store.set(cacheKey(snapshot.projectRoot, snapshot.buildTool), snapshot);
      emitter.fire(snapshot);
    },
    clearWorkspace(rootPath, source) {
      store.delete(cacheKey(rootPath, source));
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
  };
  return api;
}

export function deactivate(): void {
  // The Extension Host disposes context subscriptions.
}

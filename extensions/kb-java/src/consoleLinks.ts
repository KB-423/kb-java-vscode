import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import type { WorkspaceContext } from '@kb-lang/workspace-protocol';

export interface ParsedStackFrame {
  fqn: string;
  fileName: string;
  line: number;
  linkStartIndex: number;
  linkLength: number;
  callableStartIndex: number;
  callableLength: number;
  jarFileName?: string;
}

export interface ParsedTerminalLink {
  kind: 'stacktrace' | 'class' | 'jar' | 'url';
  startIndex: number;
  length: number;
  tooltip: string;
  fqn?: string;
  fileName?: string;
  line?: number;
  jarFileName?: string;
  url?: string;
}

const STACK_FRAME_REGEX =
  /\bat\s+((?:[A-Za-z0-9_.$-]+(?:@[A-Za-z0-9_.$-]+)?\/)?([A-Za-z_$][A-Za-z0-9_$.]*)\.(?:<init>|<clinit>|[A-Za-z_$][A-Za-z0-9_$]*))\(([^():\r\n]+\.(?:java|kt)):(\d+)\)(?=(?:\s+~?\[([A-Za-z0-9._-]+\.jar)(?:!\/)?:[^\]]*\])?)/g;

const BRACKETED_JAR_REGEX =
  /~?\[([A-Za-z0-9._-]+\.jar)(?:!\/)?:([^\]]*)\]/g;

const STANDALONE_JAR_REGEX =
  /(?<![A-Za-z0-9_./\\-])([A-Za-z0-9][A-Za-z0-9._-]*\.jar)(?![A-Za-z0-9_.-])/g;

const BARE_LOCAL_URL_REGEX =
  /(?<![A-Za-z0-9+.-]:\/\/)(?<![A-Za-z0-9_.-])((?:localhost|127\.0\.0\.1|0\.0\.0\.0):\d{2,5}(?:\/[^\s"'<>)\]]*)?)/g;

const CLASS_NAME_REGEX =
  /(?<![A-Za-z0-9_./:-])((?:[a-z_][a-z0-9_]*\.){2,}[A-Z][A-Za-z0-9_$]*|(?:[a-z]\.){1,}(?:[a-z0-9_]+\.)*[A-Z][A-Za-z0-9_$]*)(?![A-Za-z0-9_$.])/g;

const IGNORED_FILE_EXTENSIONS = new Set([
  '.java',
  '.kt',
  '.kts',
  '.xml',
  '.json',
  '.yml',
  '.yaml',
  '.properties',
  '.jar',
  '.class',
  '.gradle',
  '.txt',
  '.log',
]);

export function parseJavaStackTraceLine(line: string): ParsedStackFrame | undefined {
  if (!line || (!line.includes('.java:') && !line.includes('.kt:'))) {
    return undefined;
  }
  STACK_FRAME_REGEX.lastIndex = 0;
  const match = STACK_FRAME_REGEX.exec(line);
  if (!match) {
    return undefined;
  }
  const callable = match[1];
  const fqn = match[2];
  const fileName = match[3];
  const lineNumber = Number.parseInt(match[4], 10);
  if (!Number.isFinite(lineNumber) || lineNumber <= 0) {
    return undefined;
  }
  const jarFileName = match[5];
  const callableOffset = match[0].indexOf(callable);
  const callableStartIndex = callableOffset >= 0 ? match.index + callableOffset : match.index;
  const parenOffset = match[0].indexOf('(');
  const fileToken = `${fileName}:${match[4]}`;
  const linkStartIndex = line.indexOf(fileToken, parenOffset >= 0 ? match.index + parenOffset : match.index);
  return {
    fqn,
    fileName,
    line: lineNumber,
    linkStartIndex: linkStartIndex >= 0 ? linkStartIndex : match.index,
    linkLength: linkStartIndex >= 0 ? fileToken.length : match[0].length,
    callableStartIndex,
    callableLength: callable.length,
    ...(jarFileName ? { jarFileName } : {}),
  };
}

export function extractTerminalLinks(line: string): ParsedTerminalLink[] {
  if (!line) {
    return [];
  }
  const links: ParsedTerminalLink[] = [];
  const occupied: Array<{ start: number; end: number }> = [];

  const overlaps = (start: number, end: number): boolean =>
    occupied.some((r) => start < r.end && end > r.start);

  const reserve = (link: ParsedTerminalLink): void => {
    const end = link.startIndex + link.length;
    if (link.startIndex < 0 || link.length <= 0 || overlaps(link.startIndex, end)) {
      return;
    }
    occupied.push({ start: link.startIndex, end });
    links.push(link);
  };

  // 1. Java / Kotlin stack trace frames: `at com.foo.Bar.baz(Bar.java:42)`
  // Make BOTH the qualified class/method token AND `(File.java:line)` clickable so VS Code's
  // built-in terminal word detector never opens an empty Quick Open search box for the FQN.
  if (line.includes('.java:') || line.includes('.kt:')) {
    STACK_FRAME_REGEX.lastIndex = 0;
    let m: RegExpExecArray | null;
    while ((m = STACK_FRAME_REGEX.exec(line)) !== null) {
      const callable = m[1];
      const fqn = m[2];
      const fileName = m[3];
      const lineNum = Number.parseInt(m[4], 10);
      const jarFileName = m[5];
      if (!Number.isFinite(lineNum) || lineNum <= 0) {
        continue;
      }
      const callableOffset = m[0].indexOf(callable);
      const callableStart = callableOffset >= 0 ? m.index + callableOffset : -1;
      const parenOffset = m[0].indexOf('(');
      const fileToken = `${fileName}:${m[4]}`;
      const fileStart = line.indexOf(fileToken, parenOffset >= 0 ? m.index + parenOffset : m.index);
      const tooltip = `Open ${fqn} (${fileName}:${lineNum})`;

      if (fileStart >= 0) {
        // Reserve full `at ... (File:line)` span so class-name regex won't duplicate inside it
        occupied.push({ start: m.index, end: m.index + m[0].length });
        if (callableStart >= 0) {
          links.push({
            kind: 'stacktrace',
            startIndex: callableStart,
            length: callable.length,
            tooltip,
            fqn,
            fileName,
            line: lineNum,
            ...(jarFileName ? { jarFileName } : {}),
          });
        }
        links.push({
          kind: 'stacktrace',
          startIndex: fileStart,
          length: fileToken.length,
          tooltip,
          fqn,
          fileName,
          line: lineNum,
          ...(jarFileName ? { jarFileName } : {}),
        });
      }
    }
  }

  // 2. Trailing Logback/Log4j2 JAR coordinates `~[foo-1.2.3.jar:1.2.3]` & standalone JAR names
  if (line.includes('.jar')) {
    BRACKETED_JAR_REGEX.lastIndex = 0;
    let m: RegExpExecArray | null;
    while ((m = BRACKETED_JAR_REGEX.exec(line)) !== null) {
      const jarFileName = m[1];
      const jarOffset = m[0].indexOf(jarFileName);
      const startIndex = m.index + jarOffset;
      const endIndex = m.index + m[0].length - 1; // exclude closing `]`
      if (jarOffset >= 0 && endIndex > startIndex) {
        reserve({
          kind: 'jar',
          startIndex,
          length: endIndex - startIndex,
          tooltip: `Locate ${jarFileName} in External Libraries`,
          jarFileName,
        });
      }
    }

    STANDALONE_JAR_REGEX.lastIndex = 0;
    while ((m = STANDALONE_JAR_REGEX.exec(line)) !== null) {
      const jarFileName = m[1];
      reserve({
        kind: 'jar',
        startIndex: m.index,
        length: jarFileName.length,
        tooltip: `Locate ${jarFileName} in External Libraries`,
        jarFileName,
      });
    }
  }

  // 2. Bare local URLs: `localhost:8080/api`, `127.0.0.1:8080`
  if (line.includes('localhost:') || line.includes('127.0.0.1:') || line.includes('0.0.0.0:')) {
    BARE_LOCAL_URL_REGEX.lastIndex = 0;
    let m: RegExpExecArray | null;
    while ((m = BARE_LOCAL_URL_REGEX.exec(line)) !== null) {
      const raw = m[1].replace(/[.,;:]+$/, '');
      const url = `http://${raw.startsWith('0.0.0.0:') ? `localhost:${raw.slice('0.0.0.0:'.length)}` : raw}`;
      reserve({
        kind: 'url',
        startIndex: m.index,
        length: raw.length,
        tooltip: `Open ${url}`,
        url,
      });
    }
  }

  // 3. Qualified class names & Logback/SLF4J abbreviated class names (e.g. `c.e.OrderService`)
  if (line.includes('.')) {
    CLASS_NAME_REGEX.lastIndex = 0;
    let m: RegExpExecArray | null;
    while ((m = CLASS_NAME_REGEX.exec(line)) !== null) {
      const candidate = m[1];
      const lower = candidate.toLowerCase();
      let isIgnoredExt = false;
      for (const ext of IGNORED_FILE_EXTENSIONS) {
        if (lower.endsWith(ext)) {
          isIgnoredExt = true;
          break;
        }
      }
      if (isIgnoredExt) {
        continue;
      }
      reserve({
        kind: 'class',
        startIndex: m.index,
        length: candidate.length,
        tooltip: `Open class ${candidate}`,
        fqn: candidate,
      });
    }
  }

  return links.sort((a, b) => a.startIndex - b.startIndex);
}

export function resolveWorkspaceSourcePath(
  workspaces: Iterable<WorkspaceContext>,
  fqn: string,
  fileName?: string
): { name: string; path: string } | undefined {
  if (!fqn) {
    return undefined;
  }
  const topLevel = fqn.includes('$') ? fqn.slice(0, fqn.indexOf('$')) : fqn;
  const lastDot = topLevel.lastIndexOf('.');
  const pkgPath = lastDot > 0 ? topLevel.slice(0, lastDot).replace(/\./g, '/') : '';
  const simpleName = lastDot >= 0 ? topLevel.slice(lastDot + 1) : topLevel;
  const fqnSlash = topLevel.replace(/\./g, '/');

  const relCandidates: string[] = [];
  if (fileName) {
    const cleanFile = fileName.replace(/\\/g, '/').trim();
    if (cleanFile.includes('/')) {
      relCandidates.push(cleanFile);
    } else if (pkgPath) {
      relCandidates.push(`${pkgPath}/${cleanFile}`);
    } else {
      relCandidates.push(cleanFile);
    }
  }
  relCandidates.push(`${fqnSlash}.java`, `${fqnSlash}.kt`);
  if (simpleName.endsWith('Kt') && simpleName.length > 2) {
    const ktBase = simpleName.slice(0, -2);
    relCandidates.push(pkgPath ? `${pkgPath}/${ktBase}.kt` : `${ktBase}.kt`);
  }

  for (const ws of workspaces) {
    for (const mod of ws.modules) {
      const roots = [
        ...(mod.sourceRoots ?? []),
        ...(mod.testSourceRoots ?? []),
        ...(mod.generatedSourceRoots ?? []),
        ...(mod.testGeneratedSourceRoots ?? []),
      ];
      for (const root of roots) {
        for (const rel of relCandidates) {
          const full = path.join(root, rel);
          if (fs.existsSync(full) && fs.statSync(full).isFile()) {
            return {
              name: fileName || path.basename(full),
              path: full,
            };
          }
        }
      }
    }
  }
  return undefined;
}

export interface TerminalLinkProviderDeps {
  getWorkspaces: () => WorkspaceContext[];
  resolveTypeLocation: (
    fqn: string,
    fileName?: string,
    jarFileName?: string
  ) => Promise<{ uri?: string; name?: string } | undefined>;
  revealJar?: (jarFileName: string) => Promise<boolean>;
}

interface KbTerminalLink extends vscode.TerminalLink {
  parsed: ParsedTerminalLink;
}

export function registerKbTerminalLinkProvider(
  context: vscode.ExtensionContext,
  deps: TerminalLinkProviderDeps
): vscode.Disposable | undefined {
  if (typeof vscode.window?.registerTerminalLinkProvider !== 'function') {
    return undefined;
  }

  const provider: vscode.TerminalLinkProvider<KbTerminalLink> = {
    provideTerminalLinks(linkContext: vscode.TerminalLinkContext): KbTerminalLink[] {
      return extractTerminalLinks(linkContext.line).map((parsed) => ({
        startIndex: parsed.startIndex,
        length: parsed.length,
        tooltip: parsed.tooltip,
        parsed,
      }));
    },
    async handleTerminalLink(link: KbTerminalLink): Promise<void> {
      const { parsed } = link;
      if (parsed.kind === 'url' && parsed.url) {
        await vscode.env.openExternal(vscode.Uri.parse(parsed.url));
        return;
      }
      if (parsed.kind === 'jar' && parsed.jarFileName) {
        const revealed = (await deps.revealJar?.(parsed.jarFileName)) ?? false;
        if (!revealed) {
          void vscode.window.setStatusBarMessage(
            `KB Java: Could not locate ${parsed.jarFileName} in External Libraries`,
            3000
          );
        }
        return;
      }
      if (!parsed.fqn) {
        return;
      }

      let targetUri: vscode.Uri | undefined;
      const localMatch = resolveWorkspaceSourcePath(deps.getWorkspaces(), parsed.fqn, parsed.fileName);
      if (localMatch) {
        targetUri = vscode.Uri.file(localMatch.path);
      } else {
        try {
          const remote = await deps.resolveTypeLocation(
            parsed.fqn,
            parsed.fileName,
            parsed.jarFileName
          );
          if (remote?.uri) {
            targetUri = vscode.Uri.parse(remote.uri);
          }
        } catch {
          // ignore resolution errors
        }
      }

      if (!targetUri) {
        void vscode.window.setStatusBarMessage(
          `KB Java: Could not resolve source for ${parsed.fqn}`,
          3000
        );
        return;
      }

      const doc = await vscode.workspace.openTextDocument(targetUri);
      const lineIdx = parsed.line && parsed.line > 0 ? Math.min(parsed.line - 1, Math.max(0, doc.lineCount - 1)) : 0;
      const pos = new vscode.Position(lineIdx, 0);
      await vscode.window.showTextDocument(doc, {
        selection: new vscode.Range(pos, pos),
        preview: true,
      });
    },
  };

  const disposable = vscode.window.registerTerminalLinkProvider(provider);
  context.subscriptions.push(disposable);
  return disposable;
}

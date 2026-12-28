import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import type {
  AnalyzeGroovyScriptParams,
  AnalyzeGroovyScriptResult,
  GroovyDslMetadata,
  GroovyScriptSymbol,
  ModuleInfo,
} from '@kb-lang/workspace-protocol';
import { WorkspaceContext } from './gradleTreeProvider';

export interface GradleScriptIntellisenseDeps {
  getWorkspaces: () => WorkspaceContext[];
  analyzeGroovyScript: (params: AnalyzeGroovyScriptParams) => Promise<AnalyzeGroovyScriptResult | undefined>;
  resolveGradleApiClass?: (fqn: string, scriptClasspath: string[]) => Promise<string | undefined>;
}

function findNearestGradleRoot(fsPath: string): string | undefined {
  let dir = path.dirname(path.resolve(fsPath));
  for (let i = 0; i < 6; i++) {
    if (
      fs.existsSync(path.join(dir, 'settings.gradle')) ||
      fs.existsSync(path.join(dir, 'settings.gradle.kts'))
    ) {
      return dir;
    }
    const parent = path.dirname(dir);
    if (parent === dir) break;
    dir = parent;
  }
  return undefined;
}

interface DslEntry {
  label: string;
  insertText: string;
  detail: string;
  documentation: string;
  kind: vscode.CompletionItemKind;
}

const TOP_LEVEL_DSL: DslEntry[] = [
  {
    label: 'plugins',
    insertText: 'plugins {\n\t$0\n}',
    detail: 'Gradle plugins block',
    documentation: 'Declares plugins applied to this project (e.g. `java`, `application`).',
    kind: vscode.CompletionItemKind.Keyword,
  },
  {
    label: 'repositories',
    insertText: 'repositories {\n\tmavenCentral()\n}',
    detail: 'Gradle repositories block',
    documentation: 'Configures dependency resolution repositories such as `mavenCentral()`.',
    kind: vscode.CompletionItemKind.Keyword,
  },
  {
    label: 'dependencies',
    insertText: 'dependencies {\n\t$0\n}',
    detail: 'Gradle dependencies block',
    documentation: 'Declares compile, runtime, and test dependencies for this project.',
    kind: vscode.CompletionItemKind.Keyword,
  },
  {
    label: 'application',
    insertText: 'application {\n\tmainClass.set("$1")\n}',
    detail: 'Application plugin configuration',
    documentation: 'Configures `mainClass` and `applicationName` for the `application` plugin.',
    kind: vscode.CompletionItemKind.Module,
  },
  {
    label: 'java',
    insertText: 'java {\n\ttoolchain {\n\t\tlanguageVersion.set(JavaLanguageVersion.of(21))\n\t}\n}',
    detail: 'Java plugin extension',
    documentation: 'Configures Java toolchain, source/target compatibility, and Javadoc/sources jars.',
    kind: vscode.CompletionItemKind.Module,
  },
  {
    label: 'subprojects',
    insertText: 'subprojects {\n\t$0\n}',
    detail: 'Configure all subprojects',
    documentation: 'Applies configuration to every subproject in a multi-project build.',
    kind: vscode.CompletionItemKind.Keyword,
  },
  {
    label: 'allprojects',
    insertText: 'allprojects {\n\t$0\n}',
    detail: 'Configure root and all subprojects',
    documentation: 'Applies configuration to the root project and all subprojects.',
    kind: vscode.CompletionItemKind.Keyword,
  },
  {
    label: 'tasks.withType',
    insertText: 'tasks.withType<${1:JavaCompile}>().configureEach {\n\t$0\n}',
    detail: 'Configure tasks by type',
    documentation: 'Configures all tasks of a given type lazily.',
    kind: vscode.CompletionItemKind.Method,
  },
  {
    label: 'include',
    insertText: 'include("$1")',
    detail: 'settings.gradle(.kts) subproject include',
    documentation: 'Includes one or more subprojects in `settings.gradle(.kts)`.',
    kind: vscode.CompletionItemKind.Function,
  },
];

const REPO_DSL: DslEntry[] = [
  {
    label: 'mavenCentral()',
    insertText: 'mavenCentral()',
    detail: 'Maven Central repository',
    documentation: 'Adds the Maven Central repository (`https://repo.maven.apache.org/maven2/`).',
    kind: vscode.CompletionItemKind.Method,
  },
  {
    label: 'google()',
    insertText: 'google()',
    detail: 'Google Maven repository',
    documentation: 'Adds Google’s Maven repository (Android/Firebase/Jetpack).',
    kind: vscode.CompletionItemKind.Method,
  },
  {
    label: 'gradlePluginPortal()',
    insertText: 'gradlePluginPortal()',
    detail: 'Gradle Plugin Portal',
    documentation: 'Adds the official Gradle Plugin Portal repository.',
    kind: vscode.CompletionItemKind.Method,
  },
  {
    label: 'mavenLocal()',
    insertText: 'mavenLocal()',
    detail: 'Local ~/.m2 repository',
    documentation: 'Adds the local Maven cache (`~/.m2/repository`).',
    kind: vscode.CompletionItemKind.Method,
  },
  {
    label: 'maven',
    insertText: 'maven {\n\turl = uri("$1")\n}',
    detail: 'Custom Maven repository',
    documentation: 'Configures a custom Maven repository URL.',
    kind: vscode.CompletionItemKind.Method,
  },
];

const DEP_DSL: DslEntry[] = [
  {
    label: 'implementation',
    insertText: 'implementation("$1")',
    detail: 'Compile + runtime dependency (not exposed to consumers)',
    documentation: 'Declares an internal implementation dependency.',
    kind: vscode.CompletionItemKind.Function,
  },
  {
    label: 'api',
    insertText: 'api("$1")',
    detail: 'Compile + runtime dependency (exposed to consumers, requires java-library)',
    documentation: 'Declares a transitive API dependency for `java-library` modules.',
    kind: vscode.CompletionItemKind.Function,
  },
  {
    label: 'compileOnly',
    insertText: 'compileOnly("$1")',
    detail: 'Compile-time only dependency',
    documentation: 'Dependency available only during compilation (e.g. Lombok, annotations).',
    kind: vscode.CompletionItemKind.Function,
  },
  {
    label: 'runtimeOnly',
    insertText: 'runtimeOnly("$1")',
    detail: 'Runtime only dependency',
    documentation: 'Dependency required only at runtime (e.g. JDBC drivers, SLF4J bindings).',
    kind: vscode.CompletionItemKind.Function,
  },
  {
    label: 'testImplementation',
    insertText: 'testImplementation("$1")',
    detail: 'Test compile + runtime dependency',
    documentation: 'Declares a dependency for compiling and running tests.',
    kind: vscode.CompletionItemKind.Function,
  },
  {
    label: 'testRuntimeOnly',
    insertText: 'testRuntimeOnly("$1")',
    detail: 'Test runtime only dependency',
    documentation: 'Declares a runtime-only test dependency (e.g. `junit-platform-launcher`).',
    kind: vscode.CompletionItemKind.Function,
  },
  {
    label: 'annotationProcessor',
    insertText: 'annotationProcessor("$1")',
    detail: 'Annotation processor',
    documentation: 'Adds an annotation processor to the Java compiler processor path.',
    kind: vscode.CompletionItemKind.Function,
  },
  {
    label: 'project',
    insertText: 'project(":$1")',
    detail: 'Multi-module project dependency',
    documentation: 'References a sibling Gradle subproject in the same build.',
    kind: vscode.CompletionItemKind.Function,
  },
];

const PLUGIN_DSL: DslEntry[] = [
  {
    label: 'java',
    insertText: 'java',
    detail: 'Core Java plugin',
    documentation: 'Adds Java compilation, testing, and JAR packaging capabilities.',
    kind: vscode.CompletionItemKind.Module,
  },
  {
    label: 'java-library',
    insertText: '`java-library`',
    detail: 'Java Library plugin',
    documentation: 'Extends the Java plugin with the `api` configuration for library modules.',
    kind: vscode.CompletionItemKind.Module,
  },
  {
    label: 'application',
    insertText: 'application',
    detail: 'Application plugin',
    documentation: 'Adds `run`, `startScripts`, and `installDist` tasks for JVM applications.',
    kind: vscode.CompletionItemKind.Module,
  },
  {
    label: 'id',
    insertText: 'id("$1") version "$2"',
    detail: 'Apply community/external plugin by ID',
    documentation: 'Applies an external Gradle plugin with a specific version.',
    kind: vscode.CompletionItemKind.Function,
  },
];

const GROOVY_EXTRA_TOP_LEVEL: DslEntry[] = [
  {
    label: 'ext',
    insertText: 'ext {\n\t${1:myVersion} = \'${2:1.0.0}\'\n}',
    detail: 'Gradle extra properties block',
    documentation: 'Declares project-level extra properties accessible across build scripts.',
    kind: vscode.CompletionItemKind.Keyword,
  },
  {
    label: 'tasks.register',
    insertText: "tasks.register('${1:myTask}') {\n\tdoLast {\n\t\t$0\n\t}\n}",
    detail: 'Register a lazy Gradle task',
    documentation: 'Lazily registers a new Gradle task using the configuration avoidance API.',
    kind: vscode.CompletionItemKind.Method,
  },
  {
    label: 'tasks.named',
    insertText: "tasks.named('${1:test}') {\n\t$0\n}",
    detail: 'Configure an existing Gradle task lazily',
    documentation: 'Configures an existing Gradle task by name without eager realization.',
    kind: vscode.CompletionItemKind.Method,
  },
  {
    label: 'apply from:',
    insertText: "apply from: '${1:gradle/common.gradle}'",
    detail: 'Apply external Gradle script plugin',
    documentation: 'Applies another `.gradle` script file into the current project.',
    kind: vscode.CompletionItemKind.Keyword,
  },
];

const ALL_ENTRIES: DslEntry[] = [
  ...TOP_LEVEL_DSL,
  ...GROOVY_EXTRA_TOP_LEVEL,
  ...REPO_DSL,
  ...DEP_DSL,
  ...PLUGIN_DSL,
];

interface VersionCatalogEntry {
  section: 'versions' | 'libraries' | 'bundles' | 'plugins';
  rawKey: string;
  accessor: string;
  value: string;
  line: number;
  column: number;
}

interface VersionCatalogData {
  filePath: string;
  sectionLines: Partial<Record<VersionCatalogEntry['section'], number>>;
  entries: VersionCatalogEntry[];
}

interface PropertyEntry {
  key: string;
  value: string;
  filePath: string;
  line: number;
}

function isGroovyGradleFile(doc: vscode.TextDocument): boolean {
  const fileName = doc.fileName ?? '';
  return (
    doc.languageId === 'gradle-groovy' ||
    (fileName.endsWith('.gradle') && !fileName.endsWith('.gradle.kts'))
  );
}

interface ParsedGradleRef {
  kind: 'include' | 'project' | 'includeBuild' | 'applyFrom';
  target: string;
  tokenRange: vscode.Range;
  contentRange: vscode.Range;
}

interface ResolvedGradleSubproject {
  gradlePath: string;
  projectDir: string;
  buildFile: string;
}

function buildLineStarts(text: string): number[] {
  const starts: number[] = [0];
  for (let i = 0; i < text.length; i++) {
    if (text.charCodeAt(i) === 10 /* \n */) {
      starts.push(i + 1);
    }
  }
  return starts;
}

function offsetToPosition(lineStarts: number[], offset: number): vscode.Position {
  let lo = 0;
  let hi = lineStarts.length - 1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (lineStarts[mid] <= offset) {
      lo = mid + 1;
    } else {
      hi = mid - 1;
    }
  }
  const line = Math.max(0, hi);
  return new vscode.Position(line, Math.max(0, offset - lineStarts[line]));
}

function isPositionInRange(pos: vscode.Position, range: vscode.Range): boolean {
  if (pos.line < range.start.line || pos.line > range.end.line) {
    return false;
  }
  if (pos.line === range.start.line && pos.character < range.start.character) {
    return false;
  }
  if (pos.line === range.end.line && pos.character > range.end.character) {
    return false;
  }
  return true;
}

function stripGradleCommentsPreservingOffsets(text: string): string {
  const out = text.split('');
  let i = 0;
  let inSingle = false;
  let inDouble = false;
  while (i < text.length) {
    const ch = text[i];
    const next = i + 1 < text.length ? text[i + 1] : '';
    if (inSingle) {
      if (ch === '\\' && i + 1 < text.length) {
        i += 2;
        continue;
      }
      if (ch === "'") inSingle = false;
      i++;
      continue;
    }
    if (inDouble) {
      if (ch === '\\' && i + 1 < text.length) {
        i += 2;
        continue;
      }
      if (ch === '"') inDouble = false;
      i++;
      continue;
    }
    if (ch === "'") {
      inSingle = true;
      i++;
      continue;
    }
    if (ch === '"') {
      inDouble = true;
      i++;
      continue;
    }
    if (ch === '/' && next === '/') {
      while (i < text.length && text[i] !== '\n' && text[i] !== '\r') {
        out[i] = ' ';
        i++;
      }
      continue;
    }
    if (ch === '/' && next === '*') {
      out[i] = ' ';
      out[i + 1] = ' ';
      i += 2;
      while (i < text.length) {
        if (text[i] === '*' && i + 1 < text.length && text[i + 1] === '/') {
          out[i] = ' ';
          out[i + 1] = ' ';
          i += 2;
          break;
        }
        if (text[i] !== '\n' && text[i] !== '\r') {
          out[i] = ' ';
        }
        i++;
      }
      continue;
    }
    i++;
  }
  return out.join('');
}

function scanQuotedString(
  text: string,
  quoteStart: number
): { value: string; contentStart: number; contentEnd: number; tokenEnd: number } | undefined {
  const quote = text[quoteStart];
  if (quote !== '"' && quote !== "'") {
    return undefined;
  }
  let i = quoteStart + 1;
  while (i < text.length) {
    const ch = text[i];
    if (ch === '\\' && i + 1 < text.length) {
      i += 2;
      continue;
    }
    if (ch === '\n' || ch === '\r') {
      return undefined;
    }
    if (ch === quote) {
      const value = text.slice(quoteStart + 1, i);
      return {
        value,
        contentStart: quoteStart + 1,
        contentEnd: i,
        tokenEnd: i + 1,
      };
    }
    i++;
  }
  return undefined;
}

function extractGradleScriptReferences(rawText: string): ParsedGradleRef[] {
  const cleaned = stripGradleCommentsPreservingOffsets(rawText);
  const lineStarts = buildLineStarts(rawText);
  const refs: ParsedGradleRef[] = [];

  // Match parenthesized calls: include(...), project(...), findProject(...), includeBuild(...), apply(...)
  const callRegex = /\b(include|includeBuild|project|findProject|apply)\s*\(/g;
  let match: RegExpExecArray | null;
  while ((match = callRegex.exec(cleaned)) !== null) {
    const fnName = match[1];
    // Skip member calls like `foo.project(...)` except `settings.include(...)` / `dependencies.project(...)` / `this.project(...)`
    let prevIdx = match.index - 1;
    while (prevIdx >= 0 && /\s/.test(cleaned[prevIdx])) prevIdx--;
    if (prevIdx >= 0 && cleaned[prevIdx] === '.') {
      const beforeDot = cleaned.slice(Math.max(0, prevIdx - 24), prevIdx);
      if (!/\b(?:settings|dependencies|this|rootProject)$/.test(beforeDot)) {
        continue;
      }
    }

    const openParen = cleaned.indexOf('(', match.index + fnName.length);
    if (openParen < 0) continue;

    let depth = 1;
    let i = openParen + 1;
    let lastSegmentStart = openParen + 1;
    while (i < cleaned.length && depth > 0) {
      const ch = cleaned[i];
      if (ch === '"' || ch === "'") {
        const str = scanQuotedString(cleaned, i);
        if (!str) {
          i++;
          continue;
        }
        if (depth === 1 && str.value.trim().length > 0 && !str.value.includes('$')) {
          const prefixBeforeStr = cleaned.slice(lastSegmentStart, i).trim();
          let kind: ParsedGradleRef['kind'] | undefined;
          if (fnName === 'include') {
            if (prefixBeforeStr === '' || /^projectPaths\s*=/.test(prefixBeforeStr)) {
              kind = 'include';
            }
          } else if (fnName === 'includeBuild') {
            if (prefixBeforeStr === '' || /^rootProject\s*=/.test(prefixBeforeStr)) {
              kind = 'includeBuild';
            }
          } else if (fnName === 'project' || fnName === 'findProject') {
            if (prefixBeforeStr === '' || /^path\s*[=:]\s*$/.test(prefixBeforeStr)) {
              kind = 'project';
            }
          } else if (fnName === 'apply') {
            if (/^from\s*[=:]\s*$/.test(prefixBeforeStr)) {
              kind = 'applyFrom';
            }
          }
          if (kind) {
            refs.push({
              kind,
              target: str.value.trim(),
              tokenRange: new vscode.Range(
                offsetToPosition(lineStarts, i),
                offsetToPosition(lineStarts, str.tokenEnd)
              ),
              contentRange: new vscode.Range(
                offsetToPosition(lineStarts, str.contentStart),
                offsetToPosition(lineStarts, str.contentEnd)
              ),
            });
          }
        }
        i = str.tokenEnd;
        continue;
      }
      if (ch === '(' || ch === '[' || ch === '{') {
        depth++;
      } else if (ch === ')' || ch === ']' || ch === '}') {
        depth--;
      } else if (ch === ',' && depth === 1) {
        lastSegmentStart = i + 1;
      }
      i++;
    }
  }

  // Also support unparenthesized Groovy forms on a single line (e.g., `include ':a', ':b'` / `includeBuild 'lib'`)
  const groovyUnparenRegex = /^[ \t]*(include|includeBuild)\s+(['"][^\r\n]*)/gm;
  while ((match = groovyUnparenRegex.exec(cleaned)) !== null) {
    const kind: ParsedGradleRef['kind'] = match[1] === 'include' ? 'include' : 'includeBuild';
    const argsStart = match.index + match[0].length - match[2].length;
    const argsText = match[2];
    let idx = 0;
    while (idx < argsText.length) {
      if (argsText[idx] === '"' || argsText[idx] === "'") {
        const str = scanQuotedString(argsText, idx);
        if (str && str.value.trim().length > 0 && !str.value.includes('$')) {
          const absStart = argsStart + idx;
          refs.push({
            kind,
            target: str.value.trim(),
            tokenRange: new vscode.Range(
              offsetToPosition(lineStarts, absStart),
              offsetToPosition(lineStarts, argsStart + str.tokenEnd)
            ),
            contentRange: new vscode.Range(
              offsetToPosition(lineStarts, argsStart + str.contentStart),
              offsetToPosition(lineStarts, argsStart + str.contentEnd)
            ),
          });
          idx = str.tokenEnd;
          continue;
        }
      }
      idx++;
    }
  }

  return refs;
}

function findGradleScriptReferenceAtPosition(
  doc: vscode.TextDocument,
  position: vscode.Position
): ParsedGradleRef | undefined {
  const refs = extractGradleScriptReferences(doc.getText());
  for (const ref of refs) {
    if (isPositionInRange(position, ref.tokenRange)) {
      return ref;
    }
  }
  return undefined;
}

function parseSettingsProjectDirOverrides(projectRoot?: string): Map<string, string> {
  const overrides = new Map<string, string>();
  if (!projectRoot) return overrides;
  for (const name of ['settings.gradle.kts', 'settings.gradle']) {
    const settingsFile = path.join(projectRoot, name);
    if (!fs.existsSync(settingsFile)) continue;
    try {
      const cleaned = stripGradleCommentsPreservingOffsets(fs.readFileSync(settingsFile, 'utf8'));
      const re =
        /\bproject\s*\(\s*["']([^"'$]+)["']\s*\)\s*\.projectDir\s*=\s*(?:new\s+File|file)\s*\(\s*(?:rootDir\s*,\s*)?["']([^"'$]+)["']\s*\)/g;
      let m: RegExpExecArray | null;
      while ((m = re.exec(cleaned)) !== null) {
        const canonPath = ':' + m[1].trim().replace(/^:+/, '');
        const resolvedDir = path.resolve(projectRoot, m[2].trim());
        overrides.set(canonPath, resolvedDir);
      }
    } catch {
      // ignore unreadable settings file
    }
    break;
  }
  return overrides;
}

function parseSettingsIncludedPaths(projectRoot?: string): string[] {
  if (!projectRoot) return [];
  for (const name of ['settings.gradle.kts', 'settings.gradle']) {
    const settingsFile = path.join(projectRoot, name);
    if (!fs.existsSync(settingsFile)) continue;
    try {
      const refs = extractGradleScriptReferences(fs.readFileSync(settingsFile, 'utf8'));
      const seen = new Set<string>();
      const out: string[] = [];
      for (const ref of refs) {
        if (ref.kind !== 'include') continue;
        const canon = ':' + ref.target.replace(/^:+/, '');
        if (canon.length > 1 && !seen.has(canon)) {
          seen.add(canon);
          out.push(canon);
        }
      }
      return out;
    } catch {
      return [];
    }
  }
  return [];
}

function findBuildFileInProjectDir(
  dir: string,
  subName: string,
  preferKts: boolean
): string | undefined {
  const candidates = preferKts
    ? ['build.gradle.kts', 'build.gradle', `${subName}.gradle.kts`, `${subName}.gradle`]
    : ['build.gradle', 'build.gradle.kts', `${subName}.gradle`, `${subName}.gradle.kts`];
  for (const candidate of candidates) {
    const file = path.join(dir, candidate);
    if (fs.existsSync(file) && fs.statSync(file).isFile()) {
      return file;
    }
  }
  return undefined;
}

function resolveGradleSubprojectBuildFile(
  rawTarget: string,
  effectiveRoot: string | undefined,
  workspace: WorkspaceContext | undefined,
  preferKts: boolean
): ResolvedGradleSubproject | undefined {
  const subPath = rawTarget.trim().replace(/^:+/, '');
  if (!subPath) return undefined;
  const canonPath = `:${subPath}`;
  const subSegments = subPath.split(':').filter(Boolean);
  const subName = subSegments[subSegments.length - 1] ?? subPath;
  const candidateDirs: string[] = [];
  const seenDirs = new Set<string>();
  const addDir = (dir?: string): void => {
    if (!dir) return;
    const resolved = path.resolve(dir);
    const key = process.platform === 'win32' ? resolved.toLowerCase() : resolved;
    if (!seenDirs.has(key)) {
      seenDirs.add(key);
      candidateDirs.push(resolved);
    }
  };

  // 1. Exact Gradle path match in loaded WorkspaceContext modules (tasks path prefix or relative path)
  if (workspace?.modules && workspace.modules.length > 0) {
    const wsRootNorm = path.resolve(workspace.projectRoot);
    for (const mod of workspace.modules) {
      const taskPrefixMatch = mod.tasks?.some(
        (t) => typeof t.path === 'string' && t.path.startsWith(`${canonPath}:`)
      );
      if (taskPrefixMatch) {
        addDir(mod.rootDir);
      }
      const rel = path.relative(wsRootNorm, path.resolve(mod.rootDir));
      if (rel && !rel.startsWith('..')) {
        const modGradlePath = `:${rel.split(path.sep).join(':')}`;
        if (modGradlePath === canonPath) {
          addDir(mod.rootDir);
        }
      }
    }
  }

  // 2. Custom projectDir overrides from settings.gradle(.kts)
  const overrides = parseSettingsProjectDirOverrides(effectiveRoot);
  const customDir = overrides.get(canonPath);
  if (customDir) {
    addDir(customDir);
  }

  // 3. Standard Gradle subproject directory layout: <root>/<seg1>/<seg2>...
  if (effectiveRoot && subSegments.length > 0) {
    addDir(path.join(effectiveRoot, ...subSegments));
  }

  // 4. Unique leaf-name match in WorkspaceContext modules (handles flat-dir custom layouts)
  if (workspace?.modules && workspace.modules.length > 0) {
    const leafMatches = workspace.modules.filter(
      (m) => m.name === subName || path.basename(m.rootDir) === subName
    );
    if (leafMatches.length === 1) {
      addDir(leafMatches[0].rootDir);
    }
  }

  for (const dir of candidateDirs) {
    const buildFile = findBuildFileInProjectDir(dir, subName, preferKts);
    if (buildFile) {
      return {
        gradlePath: canonPath,
        projectDir: dir,
        buildFile,
      };
    }
  }
  return undefined;
}

function resolveIncludeBuildFile(
  rawTarget: string,
  fromScriptPath: string,
  preferKts: boolean
): string | undefined {
  const targetDir = path.resolve(path.dirname(fromScriptPath), rawTarget.trim());
  const candidates = preferKts
    ? ['settings.gradle.kts', 'settings.gradle', 'build.gradle.kts', 'build.gradle']
    : ['settings.gradle', 'settings.gradle.kts', 'build.gradle', 'build.gradle.kts'];
  for (const candidate of candidates) {
    const file = path.join(targetDir, candidate);
    if (fs.existsSync(file) && fs.statSync(file).isFile()) {
      return file;
    }
  }
  return undefined;
}

function makeLocationLink(
  originSelectionRange: vscode.Range,
  targetFile: string,
  targetLine = 0,
  targetCol = 0
): vscode.LocationLink {
  const pos = new vscode.Position(targetLine, targetCol);
  const targetRange = new vscode.Range(pos, pos);
  return {
    originSelectionRange,
    targetUri: vscode.Uri.file(targetFile),
    targetRange,
    targetSelectionRange: targetRange,
  };
}

function collectAvailableSubprojectPaths(
  workspace: WorkspaceContext | undefined,
  effectiveRoot: string | undefined,
  currentModuleDir?: string
): Array<{ gradlePath: string; detail: string }> {
  const map = new Map<string, string>();
  const currentKey = currentModuleDir
    ? (process.platform === 'win32' ? path.resolve(currentModuleDir).toLowerCase() : path.resolve(currentModuleDir))
    : undefined;

  if (workspace?.modules && workspace.modules.length > 0) {
    const wsRootNorm = path.resolve(workspace.projectRoot);
    for (const mod of workspace.modules) {
      const modRootNorm = path.resolve(mod.rootDir);
      if (modRootNorm === wsRootNorm) continue;
      const modKey = process.platform === 'win32' ? modRootNorm.toLowerCase() : modRootNorm;
      if (currentKey && modKey === currentKey) continue;
      const rel = path.relative(wsRootNorm, modRootNorm);
      const gradlePath =
        rel && !rel.startsWith('..')
          ? `:${rel.split(path.sep).join(':')}`
          : `:${mod.name}`;
      map.set(gradlePath, `Subproject at ${rel && !rel.startsWith('..') ? rel.replace(/\\/g, '/') : mod.rootDir}`);
    }
  }

  for (const incPath of parseSettingsIncludedPaths(effectiveRoot)) {
    if (!map.has(incPath)) {
      const resolved = resolveGradleSubprojectBuildFile(incPath, effectiveRoot, workspace, true);
      if (resolved) {
        const modKey =
          process.platform === 'win32' ? resolved.projectDir.toLowerCase() : resolved.projectDir;
        if (currentKey && modKey === currentKey) continue;
        const rel = effectiveRoot
          ? path.relative(effectiveRoot, resolved.projectDir).replace(/\\/g, '/')
          : resolved.projectDir;
        map.set(incPath, `Subproject at ${rel}`);
      } else {
        map.set(incPath, 'Included in settings.gradle');
      }
    }
  }

  return Array.from(map.entries())
    .sort((a, b) => a[0].localeCompare(b[0]))
    .map(([gradlePath, detail]) => ({ gradlePath, detail }));
}

function findOwningWorkspaceAndModule(
  fsPath: string,
  workspaces: WorkspaceContext[]
): { workspace?: WorkspaceContext; module?: ModuleInfo } {
  const normFile = path.resolve(fsPath);
  const fileDir = path.dirname(normFile);
  let bestWs: WorkspaceContext | undefined;
  let bestMod: ModuleInfo | undefined;
  let bestLen = -1;

  for (const ws of workspaces) {
    const wsRoot = path.resolve(ws.projectRoot);
    if (normFile.startsWith(wsRoot + path.sep) || fileDir === wsRoot) {
      if (!bestWs || wsRoot.length > path.resolve(bestWs.projectRoot).length) {
        bestWs = ws;
      }
    }
    for (const mod of ws.modules ?? []) {
      const modRoot = path.resolve(mod.rootDir);
      if (fileDir === modRoot || normFile.startsWith(modRoot + path.sep)) {
        if (modRoot.length > bestLen) {
          bestLen = modRoot.length;
          bestMod = mod;
          bestWs = ws;
        }
      }
    }
  }
  return { workspace: bestWs, module: bestMod };
}

function parseVersionCatalog(projectRoot?: string): VersionCatalogData | undefined {
  if (!projectRoot) return undefined;
  const tomlPath = path.join(projectRoot, 'gradle', 'libs.versions.toml');
  if (!fs.existsSync(tomlPath)) return undefined;
  try {
    const lines = fs.readFileSync(tomlPath, 'utf8').split(/\r?\n/);
    let section: VersionCatalogEntry['section'] | undefined;
    const sectionLines: Partial<Record<VersionCatalogEntry['section'], number>> = {};
    const entries: VersionCatalogEntry[] = [];
    for (let i = 0; i < lines.length; i++) {
      const rawLine = lines[i];
      const trimmed = rawLine.trim();
      if (!trimmed || trimmed.startsWith('#')) continue;
      const secMatch = /^\[(versions|libraries|bundles|plugins)\]\s*$/.exec(trimmed);
      if (secMatch) {
        section = secMatch[1] as VersionCatalogEntry['section'];
        if (sectionLines[section] === undefined) {
          sectionLines[section] = i;
        }
        continue;
      }
      if (!section) continue;
      const kvMatch = /^("?[A-Za-z0-9_.-]+"?)\s*=\s*(.+)$/.exec(trimmed);
      if (!kvMatch) continue;
      const rawToken = kvMatch[1];
      const rawKey = rawToken.replace(/^"|"$/g, '');
      const accessor = rawKey.replace(/[-_]/g, '.');
      const column = Math.max(0, rawLine.indexOf(rawKey));
      entries.push({ section, rawKey, accessor, value: kvMatch[2].trim(), line: i, column });
    }
    return { filePath: tomlPath, sectionLines, entries };
  } catch {
    return undefined;
  }
}

function parseGradleProperties(projectRoot?: string, moduleDir?: string): PropertyEntry[] {
  const dirs = new Set<string>();
  if (projectRoot) dirs.add(path.resolve(projectRoot));
  if (moduleDir) dirs.add(path.resolve(moduleDir));
  const out: PropertyEntry[] = [];
  const seen = new Set<string>();
  for (const dir of dirs) {
    const propsPath = path.join(dir, 'gradle.properties');
    if (!fs.existsSync(propsPath)) continue;
    try {
      const lines = fs.readFileSync(propsPath, 'utf8').split(/\r?\n/);
      for (let i = 0; i < lines.length; i++) {
        const trimmed = lines[i].trim();
        if (!trimmed || trimmed.startsWith('#') || trimmed.startsWith('!')) continue;
        const idx = trimmed.search(/[=:]/);
        if (idx <= 0) continue;
        const key = trimmed.slice(0, idx).trim();
        const value = trimmed.slice(idx + 1).trim();
        if (key && !seen.has(key)) {
          seen.add(key);
          out.push({ key, value, filePath: propsPath, line: i });
        }
      }
    } catch {
      // ignore
    }
  }
  return out;
}

function mapSymbolKind(kind: string): vscode.SymbolKind {
  switch (kind) {
    case 'class':
      return vscode.SymbolKind.Class;
    case 'interface':
      return vscode.SymbolKind.Interface;
    case 'function':
      return vscode.SymbolKind.Function;
    case 'variable':
      return vscode.SymbolKind.Variable;
    case 'method':
      return vscode.SymbolKind.Method;
    default:
      return vscode.SymbolKind.Namespace;
  }
}

function toDocumentSymbol(doc: vscode.TextDocument, sym: GroovyScriptSymbol): vscode.DocumentSymbol {
  const sl = Math.max(0, Math.min(sym.startLine, doc.lineCount - 1));
  const el = Math.max(sl, Math.min(sym.endLine, doc.lineCount - 1));
  const sc = Math.max(0, Math.min(sym.startCharacter, doc.lineAt(sl).text.length));
  const ec = Math.max(0, Math.min(sym.endCharacter, doc.lineAt(el).text.length));
  const range = new vscode.Range(sl, sc, el, Math.max(ec, sl === el ? sc : ec));
  const ds = new vscode.DocumentSymbol(
    sym.name,
    sym.detail ?? '',
    mapSymbolKind(sym.kind),
    range,
    range
  );
  if (sym.children && sym.children.length > 0) {
    ds.children = sym.children.map((c) => toDocumentSymbol(doc, c));
  }
  return ds;
}

function detectEnclosingBlock(doc: vscode.TextDocument, pos: vscode.Position): string | undefined {
  let depth = 0;
  for (let line = pos.line; line >= 0; line--) {
    const text = doc.lineAt(line).text;
    const end = line === pos.line ? pos.character : text.length;
    for (let i = end - 1; i >= 0; i--) {
      const ch = text[i];
      if (ch === '}') {
        depth++;
      } else if (ch === '{') {
        if (depth === 0) {
          const header = text.slice(0, i).trim();
          const m = /([A-Za-z0-9_.]+)\s*$/.exec(header);
          return m?.[1];
        }
        depth--;
      }
    }
  }
  return undefined;
}

function toCompletionItem(entry: DslEntry, isGroovy: boolean): vscode.CompletionItem {
  const item = new vscode.CompletionItem(entry.label, entry.kind);
  let snippet = entry.insertText;
  if (isGroovy) {
    snippet = snippet
      .replace(/^([a-zA-Z0-9_]+)\("(\$[0-9]+)"\)$/, "$1 '$2'")
      .replace(/^project\(":(\$[0-9]+)"\)$/, "project(':$1')")
      .replace(/^id\("(\$1)"\) version "(\$2)"$/, "id '$1' version '$2'")
      .replace(/^`java-library`$/, "id 'java-library'")
      .replace(/^java$/, "id 'java'")
      .replace(/^application$/, "id 'application'")
      .replace(/^tasks\.withType<\$\{1:JavaCompile\}>\(\)\.configureEach \{/, 'tasks.withType(${1:JavaCompile}).configureEach {')
      .replace(/url = uri\("\$1"\)/, "url = uri('$1')");
  }
  item.insertText = new vscode.SnippetString(snippet);
  item.detail = entry.detail;
  item.documentation = new vscode.MarkdownString(entry.documentation);
  return item;
}

export function registerGradleScriptIntellisense(
  context: vscode.ExtensionContext,
  deps: GradleScriptIntellisenseDeps
): void {
  const groovySelector: vscode.DocumentSelector = [
    { language: 'gradle-groovy' },
    { pattern: '**/*.gradle' },
  ];
  const allScriptsSelector: vscode.DocumentSelector = [
    { pattern: '**/*.gradle.kts' },
    { pattern: '**/*.gradle' },
    { language: 'gradle-groovy' },
  ];

  const diagnosticCollection = vscode.languages.createDiagnosticCollection('kb-gradle-groovy');
  const diagTimers = new Map<string, NodeJS.Timeout>();

  const scheduleGroovyDiagnostics = (doc: vscode.TextDocument): void => {
    if (!isGroovyGradleFile(doc)) return;
    const key = doc.uri.toString();
    const expectedVersion = doc.version;
    const prev = diagTimers.get(key);
    if (prev) clearTimeout(prev);
    diagTimers.set(
      key,
      setTimeout(async () => {
        diagTimers.delete(key);
        const res = await deps.analyzeGroovyScript({
          uri: doc.uri.toString(),
          content: doc.getText(),
        });
        if (!res) return;
        const stillOpen = vscode.workspace.textDocuments.some((d) => d.uri.toString() === key);
        if (!stillOpen || doc.version !== expectedVersion) {
          return;
        }
        const diags = res.diagnostics.map((d) => {
          const sl = Math.max(0, Math.min(d.startLine, doc.lineCount - 1));
          const el = Math.max(sl, Math.min(d.endLine, doc.lineCount - 1));
          const sc = Math.max(0, Math.min(d.startCharacter, doc.lineAt(sl).text.length));
          const ec = Math.max(sc + (sl === el ? 1 : 0), Math.min(d.endCharacter, doc.lineAt(el).text.length));
          const diag = new vscode.Diagnostic(
            new vscode.Range(sl, sc, el, ec),
            d.message,
            d.severity === 'warning' ? vscode.DiagnosticSeverity.Warning : vscode.DiagnosticSeverity.Error
          );
          diag.source = 'kb-gradle-groovy';
          return diag;
        });
        diagnosticCollection.set(doc.uri, diags);
      }, 250)
    );
  };

  for (const doc of vscode.workspace.textDocuments) {
    if (isGroovyGradleFile(doc)) {
      scheduleGroovyDiagnostics(doc);
    }
  }

  const completionProvider: vscode.CompletionItemProvider = {
    async provideCompletionItems(document, position) {
      const isGroovy = isGroovyGradleFile(document);
      const workspaces = deps.getWorkspaces();
      const { workspace, module } = findOwningWorkspaceAndModule(document.uri.fsPath, workspaces);
      const effectiveRoot = workspace?.projectRoot ?? findNearestGradleRoot(document.uri.fsPath);
      const dslMeta: GroovyDslMetadata | undefined = module?.groovyDsl;
      const catalog = parseVersionCatalog(effectiveRoot);
      const props = parseGradleProperties(effectiveRoot, module?.rootDir);

      // Handle `project(":...")` / `findProject(":...")` subproject path completions in both .gradle.kts and .gradle
      const linePrefix = document.lineAt(position.line).text.slice(0, position.character);
      const projectArgMatch = /\b(?:project|findProject)\s*\(\s*(?:path\s*[=:]\s*)?["']([^"'$]*)$/.exec(linePrefix);
      if (projectArgMatch) {
        const typedPath = projectArgMatch[1] ?? '';
        const replaceRange = new vscode.Range(
          position.line,
          position.character - typedPath.length,
          position.line,
          position.character
        );
        const candidates = collectAvailableSubprojectPaths(
          workspace,
          effectiveRoot,
          module?.rootDir ?? path.dirname(document.uri.fsPath)
        );
        if (candidates.length > 0) {
          return candidates.map((c) => {
            const item = new vscode.CompletionItem(c.gradlePath, vscode.CompletionItemKind.Module);
            item.detail = c.detail;
            item.range = replaceRange;
            item.insertText = c.gradlePath;
            return item;
          });
        }
      }

      // Handle `libs.` / `libs.versions.` / `libs.bundles.` / `libs.plugins.` completions
      const libsMatch = /\blibs\.(versions\.|bundles\.|plugins\.)?([A-Za-z0-9_.]*)$/.exec(linePrefix);
      if (libsMatch && catalog) {
        const sub = libsMatch[1];
        const typedSuffix = libsMatch[2] ?? '';
        const replaceRange = new vscode.Range(
          position.line,
          position.character - typedSuffix.length,
          position.line,
          position.character
        );
        const items: vscode.CompletionItem[] = [];
        if (!sub) {
          for (const sec of ['versions', 'bundles', 'plugins']) {
            const si = new vscode.CompletionItem(sec, vscode.CompletionItemKind.Module);
            si.detail = `libs.${sec} (gradle/libs.versions.toml)`;
            si.range = replaceRange;
            items.push(si);
          }
          for (const e of catalog.entries.filter((x) => x.section === 'libraries')) {
            const ci = new vscode.CompletionItem(e.accessor, vscode.CompletionItemKind.Reference);
            ci.detail = e.value;
            ci.range = replaceRange;
            items.push(ci);
          }
        } else {
          const targetSec = sub.slice(0, -1) as VersionCatalogEntry['section'];
          for (const e of catalog.entries.filter((x) => x.section === targetSec)) {
            const ci = new vscode.CompletionItem(e.accessor, vscode.CompletionItemKind.Reference);
            ci.detail = e.value;
            ci.range = replaceRange;
            items.push(ci);
          }
        }
        return items;
      }

      // For .gradle.kts, K2 LSP provides full type-aware completions; avoid duplicating generic DSL items.
      if (!isGroovy) {
        return undefined;
      }

      let blockPath: string[] = [];
      const analyzed = await deps.analyzeGroovyScript({
        uri: document.uri.toString(),
        content: document.getText(),
        line: position.line,
        character: position.character,
      });
      if (analyzed && analyzed.blockPath && analyzed.blockPath.length > 0) {
        blockPath = analyzed.blockPath;
      } else {
        const fallbackBlock = detectEnclosingBlock(document, position);
        if (fallbackBlock) blockPath = [fallbackBlock];
      }

      const block = blockPath.length > 0 ? blockPath[blockPath.length - 1] : undefined;
      const items: vscode.CompletionItem[] = [];
      const seen = new Set<string>();
      const pushUnique = (item: vscode.CompletionItem): void => {
        const key = typeof item.label === 'string' ? item.label : item.label.label;
        if (!seen.has(key)) {
          seen.add(key);
          items.push(item);
        }
      };

      if (block === 'repositories') {
        REPO_DSL.forEach((e) => pushUnique(toCompletionItem(e, isGroovy)));
      } else if (block === 'dependencies') {
        if (dslMeta?.configurations) {
          for (const cfg of dslMeta.configurations) {
            const ci = new vscode.CompletionItem(cfg, vscode.CompletionItemKind.Function);
            ci.insertText = new vscode.SnippetString(isGroovy ? `${cfg} '$1'` : `${cfg}("$1")`);
            ci.detail = `Gradle configuration (${module?.name ?? 'project'})`;
            pushUnique(ci);
          }
        }
        DEP_DSL.forEach((e) => pushUnique(toCompletionItem(e, isGroovy)));
        if (workspace) {
          const wsRootNorm = path.resolve(workspace.projectRoot);
          for (const mod of workspace.modules) {
            const modRootNorm = path.resolve(mod.rootDir);
            if (modRootNorm !== wsRootNorm) {
              const rel = path.relative(wsRootNorm, modRootNorm);
              const gradlePath =
                rel && !rel.startsWith('..')
                  ? `:${rel.split(path.sep).join(':')}`
                  : `:${mod.name}`;
              const label = isGroovy
                ? `implementation project('${gradlePath}')`
                : `implementation(project("${gradlePath}"))`;
              const pItem = new vscode.CompletionItem(label, vscode.CompletionItemKind.Reference);
              pItem.insertText = label;
              pItem.detail = `Subproject at ${mod.rootDir}`;
              pushUnique(pItem);
            }
          }
        }
        if (catalog) {
          for (const e of catalog.entries.filter((x) => x.section === 'libraries' || x.section === 'bundles')) {
            const ref = e.section === 'bundles' ? `libs.bundles.${e.accessor}` : `libs.${e.accessor}`;
            const ci = new vscode.CompletionItem(ref, vscode.CompletionItemKind.Reference);
            ci.detail = e.value;
            pushUnique(ci);
          }
        }
      } else if (block === 'plugins') {
        PLUGIN_DSL.forEach((e) => pushUnique(toCompletionItem(e, isGroovy)));
        if (catalog) {
          for (const e of catalog.entries.filter((x) => x.section === 'plugins')) {
            const label = isGroovy ? `alias libs.plugins.${e.accessor}` : `alias(libs.plugins.${e.accessor})`;
            const ci = new vscode.CompletionItem(label, vscode.CompletionItemKind.Module);
            ci.detail = e.value;
            pushUnique(ci);
          }
        }
      } else if (block && dslMeta?.extensions?.some((e) => e.name === block)) {
        const ext = dslMeta.extensions.find((e) => e.name === block)!;
        for (const p of ext.properties ?? []) {
          const ci = new vscode.CompletionItem(p, vscode.CompletionItemKind.Property);
          ci.detail = `${ext.name}.${p} (${ext.typeFqn ?? 'extension'})`;
          pushUnique(ci);
        }
        for (const m of ext.methods ?? []) {
          const ci = new vscode.CompletionItem(m, vscode.CompletionItemKind.Method);
          ci.detail = `${ext.name}.${m}(...) (${ext.typeFqn ?? 'extension'})`;
          pushUnique(ci);
        }
      } else {
        if (dslMeta?.extensions) {
          for (const ext of dslMeta.extensions) {
            const ci = new vscode.CompletionItem(ext.name, vscode.CompletionItemKind.Module);
            ci.insertText = new vscode.SnippetString(`${ext.name} {\n\t$0\n}`);
            ci.detail = ext.typeFqn ? `Gradle extension (${ext.typeFqn})` : 'Gradle extension';
            pushUnique(ci);
          }
        }
        TOP_LEVEL_DSL.forEach((e) => pushUnique(toCompletionItem(e, isGroovy)));
        if (isGroovy) {
          GROOVY_EXTRA_TOP_LEVEL.forEach((e) => pushUnique(toCompletionItem(e, true)));
        }
        for (const extra of dslMeta?.extraProperties ?? []) {
          const ci = new vscode.CompletionItem(extra, vscode.CompletionItemKind.Variable);
          ci.detail = 'Gradle ext property';
          pushUnique(ci);
        }
        for (const prop of props) {
          const ci = new vscode.CompletionItem(prop.key, vscode.CompletionItemKind.Property);
          ci.detail = `gradle.properties = ${prop.value}`;
          pushUnique(ci);
        }
      }
      return items;
    },
  };

  const hoverProvider: vscode.HoverProvider = {
    provideHover(document, position) {
      const isGroovy = isGroovyGradleFile(document);
      const workspaces = deps.getWorkspaces();
      const { workspace, module } = findOwningWorkspaceAndModule(document.uri.fsPath, workspaces);
      const effectiveRoot = workspace?.projectRoot ?? findNearestGradleRoot(document.uri.fsPath);

      // 0. Subproject / includeBuild / applyFrom string references (both .gradle.kts and .gradle)
      const scriptRef = findGradleScriptReferenceAtPosition(document, position);
      if (scriptRef) {
        if (scriptRef.kind === 'include' || scriptRef.kind === 'project') {
          const resolved = resolveGradleSubprojectBuildFile(
            scriptRef.target,
            effectiveRoot,
            workspace,
            !isGroovy
          );
          if (resolved) {
            const relBuild = effectiveRoot
              ? path.relative(effectiveRoot, resolved.buildFile).replace(/\\/g, '/')
              : resolved.buildFile;
            const md = new vscode.MarkdownString();
            md.appendMarkdown(`**Gradle Subproject** \`${resolved.gradlePath}\`\n\n`);
            md.appendMarkdown(`Build script: \`${relBuild}\``);
            return new vscode.Hover(md, scriptRef.contentRange);
          }
        } else if (scriptRef.kind === 'includeBuild') {
          const targetFile = resolveIncludeBuildFile(scriptRef.target, document.uri.fsPath, !isGroovy);
          if (targetFile) {
            const rel = effectiveRoot
              ? path.relative(effectiveRoot, targetFile).replace(/\\/g, '/')
              : targetFile;
            const md = new vscode.MarkdownString();
            md.appendMarkdown(`**Gradle Included Build** \`${scriptRef.target}\`\n\n`);
            md.appendMarkdown(`Script: \`${rel}\``);
            return new vscode.Hover(md, scriptRef.contentRange);
          }
        } else if (scriptRef.kind === 'applyFrom') {
          const targetFile = path.resolve(path.dirname(document.uri.fsPath), scriptRef.target);
          if (fs.existsSync(targetFile) && fs.statSync(targetFile).isFile()) {
            const rel = effectiveRoot
              ? path.relative(effectiveRoot, targetFile).replace(/\\/g, '/')
              : targetFile;
            const md = new vscode.MarkdownString();
            md.appendMarkdown(`**Gradle Script** \`${rel}\``);
            return new vscode.Hover(md, scriptRef.contentRange);
          }
        }
      }

      const range = document.getWordRangeAtPosition(position, /[A-Za-z0-9_.-]+/);
      if (!range) return undefined;
      const word = document.getText(range);

      // 1. Version catalog `libs.*`
      if (word.startsWith('libs.')) {
        const catalog = parseVersionCatalog(effectiveRoot);
        const hit = findCatalogEntry(catalog, word);
        if (hit) {
          const md = new vscode.MarkdownString();
          md.appendCodeblock(`${word} = ${hit.value}`, 'toml');
          md.appendMarkdown(`\n\nDefined in \`gradle/libs.versions.toml\` (line ${hit.line + 1}).`);
          return new vscode.Hover(md, range);
        }
      }

      // For .gradle.kts, let K2 LSP handle type/DSL hover; only supplement gradle.properties here.
      if (!isGroovy) {
        const prop = parseGradleProperties(effectiveRoot, module?.rootDir).find((p) => p.key === word);
        if (prop) {
          const md = new vscode.MarkdownString();
          md.appendCodeblock(`${prop.key}=${prop.value}`, 'properties');
          md.appendMarkdown(`\n\nDefined in \`gradle.properties\` (line ${prop.line + 1}).`);
          return new vscode.Hover(md, range);
        }
        return undefined;
      }

      // 2. Live Gradle extension metadata
      const ext = module?.groovyDsl?.extensions?.find((e) => e.name === word);
      if (ext) {
        const md = new vscode.MarkdownString();
        md.appendCodeblock(`extension ${ext.name}: ${ext.typeFqn ?? 'Object'}`, isGroovy ? 'groovy' : 'kotlin');
        if (ext.properties && ext.properties.length > 0) {
          md.appendMarkdown(`\n\n**Properties:** \`${ext.properties.slice(0, 10).join('`, `')}\``);
        }
        return new vscode.Hover(md, range);
      }

      // 3. Live Gradle configuration
      if (module?.groovyDsl?.configurations?.includes(word)) {
        const md = new vscode.MarkdownString();
        md.appendCodeblock(`configuration ${word}`, isGroovy ? 'groovy' : 'kotlin');
        md.appendMarkdown(`\n\nGradle dependency configuration in module \`${module.name}\`.`);
        return new vscode.Hover(md, range);
      }

      // 4. gradle.properties
      const prop = parseGradleProperties(effectiveRoot, module?.rootDir).find((p) => p.key === word);
      if (prop) {
        const md = new vscode.MarkdownString();
        md.appendCodeblock(`${prop.key}=${prop.value}`, 'properties');
        md.appendMarkdown(`\n\nDefined in \`gradle.properties\` (line ${prop.line + 1}).`);
        return new vscode.Hover(md, range);
      }

      // 5. Built-in Gradle DSL docs
      const entry = ALL_ENTRIES.find((e) => e.label === word || e.label === `${word}()`);
      if (!entry) return undefined;
      const md = new vscode.MarkdownString();
      md.appendCodeblock(entry.label, isGroovy ? 'groovy' : 'kotlin');
      md.appendMarkdown(`\n\n${entry.documentation}`);
      return new vscode.Hover(md, range);
    },
  };

  const definitionProvider: vscode.DefinitionProvider = {
    async provideDefinition(document, position) {
      const workspaces = deps.getWorkspaces();
      const { workspace, module } = findOwningWorkspaceAndModule(document.uri.fsPath, workspaces);
      const effectiveRoot = workspace?.projectRoot ?? findNearestGradleRoot(document.uri.fsPath);

      // Gradle Kotlin DSL (.gradle.kts): jump from include(...)/project(":...")/includeBuild(...)/apply(from=...) and libs.*
      if (!isGroovyGradleFile(document)) {
        const ktsRef = findGradleScriptReferenceAtPosition(document, position);
        if (ktsRef) {
          if (ktsRef.kind === 'include' || ktsRef.kind === 'project') {
            const resolved = resolveGradleSubprojectBuildFile(
              ktsRef.target,
              effectiveRoot,
              workspace,
              true
            );
            if (resolved) {
              return [makeLocationLink(ktsRef.contentRange, resolved.buildFile)];
            }
          } else if (ktsRef.kind === 'includeBuild') {
            const targetFile = resolveIncludeBuildFile(ktsRef.target, document.uri.fsPath, true);
            if (targetFile) {
              return [makeLocationLink(ktsRef.contentRange, targetFile)];
            }
          } else if (ktsRef.kind === 'applyFrom') {
            const resolved = path.resolve(path.dirname(document.uri.fsPath), ktsRef.target);
            if (fs.existsSync(resolved) && fs.statSync(resolved).isFile()) {
              return [makeLocationLink(ktsRef.contentRange, resolved)];
            }
          }
        }

        const wordRange = document.getWordRangeAtPosition(position, /[A-Za-z0-9_.-]+/);
        if (!wordRange) return undefined;
        const word = document.getText(wordRange);
        if (word === 'libs' || word.startsWith('libs.')) {
          const catalog = parseVersionCatalog(effectiveRoot);
          return resolveVersionCatalogLocation(catalog, word);
        }
        const prop = parseGradleProperties(effectiveRoot, module?.rootDir).find((p) => p.key === word);
        if (prop) {
          return new vscode.Location(vscode.Uri.file(prop.filePath), new vscode.Position(prop.line, 0));
        }
        return undefined;
      }

      const analyzed = await deps.analyzeGroovyScript({
        uri: document.uri.toString(),
        content: document.getText(),
      });
      if (analyzed) {
        for (const ref of analyzed.references) {
          const refRange = new vscode.Range(ref.startLine, ref.startCharacter, ref.endLine, ref.endCharacter);
          if (!isPositionInRange(position, refRange)) continue;

          // Narrow originSelectionRange inside quotes when refRange is a single-line string literal
          let originRange = refRange;
          if (ref.startLine === ref.endLine) {
            const lineText = document.lineAt(ref.startLine).text;
            const rawSlice = lineText.slice(ref.startCharacter, ref.endCharacter);
            if (
              rawSlice.length >= 2 &&
              ((rawSlice.startsWith("'") && rawSlice.endsWith("'")) ||
                (rawSlice.startsWith('"') && rawSlice.endsWith('"')))
            ) {
              originRange = new vscode.Range(
                ref.startLine,
                ref.startCharacter + 1,
                ref.endLine,
                ref.endCharacter - 1
              );
            }
          }

          if (ref.kind === 'project' || ref.kind === 'include') {
            const resolved = resolveGradleSubprojectBuildFile(
              ref.target,
              effectiveRoot,
              workspace,
              false
            );
            if (resolved) {
              return [makeLocationLink(originRange, resolved.buildFile)];
            }
          } else if (ref.kind === 'includeBuild') {
            const targetFile = resolveIncludeBuildFile(ref.target, document.uri.fsPath, false);
            if (targetFile) {
              return [makeLocationLink(originRange, targetFile)];
            }
          } else if (ref.kind === 'applyFrom') {
            const resolved = path.resolve(path.dirname(document.uri.fsPath), ref.target);
            if (fs.existsSync(resolved) && fs.statSync(resolved).isFile()) {
              return [makeLocationLink(originRange, resolved)];
            }
          } else if (ref.kind === 'versionCatalog') {
            const catalog = parseVersionCatalog(effectiveRoot);
            const loc = resolveVersionCatalogLocation(catalog, ref.target);
            if (loc) {
              return loc;
            }
          }
        }
      }

      // Direct Groovy script reference fallback (works even if kb-gradle-server is still starting)
      const directGroovyRef = findGradleScriptReferenceAtPosition(document, position);
      if (directGroovyRef) {
        if (directGroovyRef.kind === 'project' || directGroovyRef.kind === 'include') {
          const resolved = resolveGradleSubprojectBuildFile(
            directGroovyRef.target,
            effectiveRoot,
            workspace,
            false
          );
          if (resolved) {
            return [makeLocationLink(directGroovyRef.contentRange, resolved.buildFile)];
          }
        } else if (directGroovyRef.kind === 'includeBuild') {
          const targetFile = resolveIncludeBuildFile(directGroovyRef.target, document.uri.fsPath, false);
          if (targetFile) {
            return [makeLocationLink(directGroovyRef.contentRange, targetFile)];
          }
        } else if (directGroovyRef.kind === 'applyFrom') {
          const resolved = path.resolve(path.dirname(document.uri.fsPath), directGroovyRef.target);
          if (fs.existsSync(resolved) && fs.statSync(resolved).isFile()) {
            return [makeLocationLink(directGroovyRef.contentRange, resolved)];
          }
        }
      }

      // Fallback 1: libs.* or gradle.properties key jump
      const wordRange = document.getWordRangeAtPosition(position, /[A-Za-z0-9_.-]+/);
      if (wordRange) {
        const word = document.getText(wordRange);
        if (word === 'libs' || word.startsWith('libs.')) {
          const catalog = parseVersionCatalog(effectiveRoot);
          const loc = resolveVersionCatalogLocation(catalog, word);
          if (loc) {
            return loc;
          }
        }
        const prop = parseGradleProperties(effectiveRoot, module?.rootDir).find((p) => p.key === word);
        if (prop) {
          return new vscode.Location(vscode.Uri.file(prop.filePath), new vscode.Position(prop.line, 0));
        }

        // Fallback 2: Gradle runtime extension API class jump via kb-jar:// (no static FQN fallback table)
        if (deps.resolveGradleApiClass && workspace?.scriptClasspath && workspace.scriptClasspath.length > 0) {
          const extMatch = module?.groovyDsl?.extensions?.find((e) => e.name === word);
          const targetFqn = extMatch?.typeFqn;
          if (targetFqn) {
            const jarUri = await deps.resolveGradleApiClass(targetFqn, workspace.scriptClasspath);
            if (jarUri) {
              return new vscode.Location(vscode.Uri.parse(jarUri), new vscode.Position(0, 0));
            }
          }
        }
      }
      return undefined;
    },
  };

  const tomlDefinitionProvider: vscode.DefinitionProvider = {
    provideDefinition(document, position) {
      const tomlPath = path.resolve(document.uri.fsPath);
      const projectRoot = path.dirname(path.dirname(tomlPath));
      const catalog = parseVersionCatalog(projectRoot);
      if (!catalog || path.resolve(catalog.filePath) !== tomlPath) {
        return undefined;
      }
      const lineText = document.lineAt(position.line).text;
      // 1. version.ref = "xxx" or ref = "xxx" -> jump to [versions]
      const refRegex = /\b(?:version\.ref|ref)\s*=\s*"([^"]+)"/g;
      let m: RegExpExecArray | null;
      while ((m = refRegex.exec(lineText)) !== null) {
        const key = m[1];
        const valStart = m.index + m[0].lastIndexOf(key);
        const valEnd = valStart + key.length;
        if (position.character >= valStart && position.character <= valEnd) {
          const hit = catalog.entries.find((e) => e.section === 'versions' && e.rawKey === key);
          if (hit) {
            return new vscode.Location(
              vscode.Uri.file(catalog.filePath),
              new vscode.Range(hit.line, hit.column, hit.line, hit.column + hit.rawKey.length)
            );
          }
        }
      }
      // 2. Inside [bundles] section: quoted library alias -> jump to [libraries]
      const bundleStart = catalog.sectionLines.bundles;
      if (bundleStart !== undefined && position.line > bundleStart) {
        let inBundles = true;
        for (const [sec, secLine] of Object.entries(catalog.sectionLines)) {
          if (sec !== 'bundles' && secLine !== undefined && secLine > bundleStart && secLine <= position.line) {
            inBundles = false;
            break;
          }
        }
        if (inBundles) {
          const quoteRegex = /"([A-Za-z0-9_.-]+)"/g;
          while ((m = quoteRegex.exec(lineText)) !== null) {
            const key = m[1];
            const valStart = m.index + 1;
            const valEnd = valStart + key.length;
            if (position.character >= valStart && position.character <= valEnd) {
              const hit = catalog.entries.find((e) => e.section === 'libraries' && e.rawKey === key);
              if (hit) {
                return new vscode.Location(
                  vscode.Uri.file(catalog.filePath),
                  new vscode.Range(hit.line, hit.column, hit.line, hit.column + hit.rawKey.length)
                );
              }
            }
          }
        }
      }
      return undefined;
    },
  };

  const symbolProvider: vscode.DocumentSymbolProvider = {
    async provideDocumentSymbols(document) {
      if (isGroovyGradleFile(document)) {
        const analyzed = await deps.analyzeGroovyScript({
          uri: document.uri.toString(),
          content: document.getText(),
        });
        if (analyzed && analyzed.symbols.length > 0) {
          return analyzed.symbols.map((s) => toDocumentSymbol(document, s));
        }
      }
      return [];
    },
  };

  const foldingProvider: vscode.FoldingRangeProvider = {
    async provideFoldingRanges(document) {
      if (!isGroovyGradleFile(document)) return [];
      const analyzed = await deps.analyzeGroovyScript({
        uri: document.uri.toString(),
        content: document.getText(),
      });
      if (!analyzed) return [];
      return analyzed.foldingRanges.map((r) => new vscode.FoldingRange(r.startLine, r.endLine));
    },
  };

  context.subscriptions.push(
    diagnosticCollection,
    {
      dispose: () => {
        for (const t of diagTimers.values()) {
          clearTimeout(t);
        }
        diagTimers.clear();
      },
    },
    vscode.workspace.onDidOpenTextDocument((doc) => scheduleGroovyDiagnostics(doc)),
    vscode.workspace.onDidChangeTextDocument((e) => scheduleGroovyDiagnostics(e.document)),
    vscode.workspace.onDidSaveTextDocument((doc) => scheduleGroovyDiagnostics(doc)),
    vscode.workspace.onDidCloseTextDocument((doc) => {
      const t = diagTimers.get(doc.uri.toString());
      if (t) {
        clearTimeout(t);
        diagTimers.delete(doc.uri.toString());
      }
      diagnosticCollection.delete(doc.uri);
    }),
    vscode.languages.registerCompletionItemProvider(allScriptsSelector, completionProvider, '.', '"', "'", ':'),
    vscode.languages.registerHoverProvider(allScriptsSelector, hoverProvider),
    vscode.languages.registerDefinitionProvider(allScriptsSelector, definitionProvider),
    vscode.languages.registerDefinitionProvider({ pattern: '**/gradle/libs.versions.toml' }, tomlDefinitionProvider),
    vscode.languages.registerDocumentSymbolProvider(groovySelector, symbolProvider),
    vscode.languages.registerFoldingRangeProvider(groovySelector, foldingProvider)
  );
}

function normalizeCatalogChain(chain: string): string {
  if (chain.endsWith('.get')) {
    return chain.slice(0, -'.get'.length);
  }
  if (chain.endsWith('.asProvider')) {
    return chain.slice(0, -'.asProvider'.length);
  }
  return chain;
}

function resolveVersionCatalogLocation(
  catalog: VersionCatalogData | undefined,
  rawChain: string
): vscode.Location | undefined {
  if (!catalog) return undefined;
  const chain = normalizeCatalogChain(rawChain);
  if (chain === 'libs') {
    return new vscode.Location(vscode.Uri.file(catalog.filePath), new vscode.Position(0, 0));
  }
  if (chain === 'libs.versions' || chain === 'libs.bundles' || chain === 'libs.plugins') {
    const sec = chain.slice('libs.'.length) as VersionCatalogEntry['section'];
    const line = catalog.sectionLines[sec] ?? 0;
    return new vscode.Location(vscode.Uri.file(catalog.filePath), new vscode.Position(line, 0));
  }
  const hit = findCatalogEntry(catalog, chain);
  if (!hit) return undefined;
  return new vscode.Location(
    vscode.Uri.file(catalog.filePath),
    new vscode.Range(hit.line, hit.column, hit.line, hit.column + hit.rawKey.length)
  );
}

function findCatalogEntry(
  catalog: VersionCatalogData | undefined,
  rawChain: string
): VersionCatalogEntry | undefined {
  const chain = normalizeCatalogChain(rawChain);
  if (!catalog || !chain.startsWith('libs.')) return undefined;
  const rest = chain.slice('libs.'.length);
  if (rest.startsWith('versions.')) {
    const key = rest.slice('versions.'.length);
    return catalog.entries.find((e) => e.section === 'versions' && (e.accessor === key || e.rawKey === key));
  }
  if (rest.startsWith('bundles.')) {
    const key = rest.slice('bundles.'.length);
    return catalog.entries.find((e) => e.section === 'bundles' && (e.accessor === key || e.rawKey === key));
  }
  if (rest.startsWith('plugins.')) {
    const key = rest.slice('plugins.'.length);
    return catalog.entries.find((e) => e.section === 'plugins' && (e.accessor === key || e.rawKey === key));
  }
  return catalog.entries.find((e) => e.section === 'libraries' && (e.accessor === rest || e.rawKey === rest));
}

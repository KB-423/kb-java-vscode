import { build } from 'esbuild';
import { spawn } from 'node:child_process';
import { createRequire } from 'node:module';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const extensionsRoot = path.resolve(scriptDir, '..');
const repoRoot = path.resolve(extensionsRoot, '..');
const serverRoot = path.join(repoRoot, 'server');
const fixtureRoot = path.join(repoRoot, 'test-fixtures', 'kb-ecosystem-fixture');

function assert(cond, msg) {
  if (!cond) {
    throw new Error(`[E2E ASSERTION FAILED] ${msg}`);
  }
}

function findNthPos(text, token, nth) {
  const lines = text.split('\n');
  let seen = 0;
  for (let i = 0; i < lines.length; i++) {
    let idx = 0;
    while ((idx = lines[i].indexOf(token, idx)) >= 0) {
      seen++;
      if (seen === nth) {
        return { line: i, character: idx + 1 };
      }
      idx += token.length;
    }
  }
  throw new Error(`Could not find occurrence #${nth} of '${token}'`);
}

function findPosInLine(text, lineSub, token) {
  const lines = text.split('\n');
  for (let i = 0; i < lines.length; i++) {
    if (lines[i].includes(lineSub)) {
      const idx = lines[i].indexOf(token);
      if (idx >= 0) {
        return { line: i, character: idx + 1 };
      }
    }
  }
  throw new Error(`Could not find '${token}' in line containing '${lineSub}'`);
}

// ============================================================================
// T7.1: 3-Extension Manifest, Version, View Gating & 7-Fixture Presence Check
// ============================================================================
function verifyExtensionManifests() {
  const expectedExts = ['kb-java', 'kb-gradle', 'kb-maven'];
  for (const name of expectedExts) {
    const pkgPath = path.join(extensionsRoot, name, 'package.json');
    assert(fs.existsSync(pkgPath), `Missing manifest: ${pkgPath}`);
    const pkg = JSON.parse(fs.readFileSync(pkgPath, 'utf8'));
    assert(pkg.version === '0.2.0', `${name} version expected 0.2.0, got ${pkg.version}`);
    if (name !== 'kb-java') {
      assert(
        pkg.extensionDependencies?.includes('kb423.kb-java'),
        `${name} must depend on kb423.kb-java`
      );
    }
  }
  assert(!fs.existsSync(path.join(extensionsRoot, 'kb-workspace')), 'Obsolete kb-workspace extension must be removed');
  assert(!fs.existsSync(path.join(extensionsRoot, 'kb-kotlin')), 'Obsolete kb-kotlin extension must be removed');

  const javaPkg = JSON.parse(
    fs.readFileSync(path.join(extensionsRoot, 'kb-java', 'package.json'), 'utf8')
  );
  assert(
    javaPkg.contributes?.languages?.some((l) => l.id === 'kotlin'),
    'kb-java must declare unified kotlin language support'
  );
  assert(
    javaPkg.activationEvents?.includes('onLanguage:java')
      && javaPkg.activationEvents?.includes('onLanguage:kotlin'),
    'kb-java must activate on both java and kotlin'
  );
  assert(
    javaPkg.contributes?.configuration?.properties?.['kb.java.serverPath']?.default === 'kb-jvm-server',
    'kb.java.serverPath default must be kb-jvm-server'
  );

  const gradlePkg = JSON.parse(
    fs.readFileSync(path.join(extensionsRoot, 'kb-gradle', 'package.json'), 'utf8')
  );
  assert(
    gradlePkg.contributes?.views?.['kb-gradle']?.[0]?.when === 'kb.gradle.hasProjects',
    'kb-gradle view must be gated by kb.gradle.hasProjects'
  );
  assert(
    gradlePkg.contributes?.languages?.some((l) => l.id === 'gradle-groovy'),
    'kb-gradle must declare gradle-groovy language'
  );
  assert(
    !gradlePkg.contributes?.languages?.some((l) => l.id === 'kotlin'),
    'kb-gradle must not duplicate kotlin language declaration'
  );

  const mavenPkg = JSON.parse(
    fs.readFileSync(path.join(extensionsRoot, 'kb-maven', 'package.json'), 'utf8')
  );
  assert(
    mavenPkg.contributes?.views?.['kb-maven']?.[0]?.when === 'kb.maven.hasProjects',
    'kb-maven view must be gated by kb.maven.hasProjects'
  );

  // Verify all 7 standardized test fixtures exist on disk
  const expectedFixtures = [
    'maven-java-multi/pom.xml',
    'gradle-java-multi/settings.gradle.kts',
    'gradle-kotlin-multi/settings.gradle.kts',
    'kb-ecosystem-fixture/settings.gradle.kts',
    'gradle-agp-multi/android/settings.gradle.kts',
    'gradle-groovy-composite/settings.gradle',
    'standalone-and-empty/standalone/QuickScript.java',
    'standalone-and-empty/standalone/QuickScript.kt',
  ];
  for (const rel of expectedFixtures) {
    assert(
      fs.existsSync(path.join(repoRoot, 'test-fixtures', rel)),
      `Missing standardized test fixture file: test-fixtures/${rel}`
    );
  }
  console.log('[PASS] T7.1: 3-extension manifests (kb-java/kb-gradle/kb-maven), view gating & all 7 standardized fixtures verified');
}

// ============================================================================
// T7.2: VS Code Extension Host Activation, Unified Bus, Virtual Docs & Groovy DSL
// ============================================================================
async function verifyExtensionHostWiring() {
  const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'kb-vscode-e2e-'));
  const javaBundle = path.join(tempDir, 'kb-java.cjs');
  const gradleBundle = path.join(tempDir, 'kb-gradle.cjs');
  const mavenBundle = path.join(tempDir, 'kb-maven.cjs');
  const nodeRequire = createRequire(import.meta.url);
  const moduleLoader = nodeRequire('node:module');
  const originalLoad = moduleLoader._load;

  class MockEventEmitter {
    constructor() {
      this.listeners = new Set();
      this.event = (listener) => {
        this.listeners.add(listener);
        return { dispose: () => this.listeners.delete(listener) };
      };
    }
    fire(v) {
      for (const l of [...this.listeners]) l(v);
    }
    dispose() {
      this.listeners.clear();
    }
  }

  class MockCompletionItem {
    constructor(label, kind) {
      this.label = label;
      this.kind = kind;
    }
  }
  class MockSnippetString {
    constructor(value) {
      this.value = value;
    }
  }
  class MockMarkdownString {
    constructor(value = '') {
      this.value = value;
    }
    appendMarkdown(text) {
      this.value += text;
      return this;
    }
  }
  class MockHover {
    constructor(contents, range) {
      this.contents = contents;
      this.range = range;
    }
  }

  const registeredProviders = new Map();
  const registeredCommands = new Set();
  const commandHandlers = new Map();
  const contextValues = new Map();
  const completionProviders = [];
  const hoverProviders = [];
  const definitionProviders = [];
  const treeProviders = new Map();
  const languageUpdates = [];
  const hostSentRequests = [];
  const hostSentNotifications = [];
  let hostStartCount = 0;
  let javaApiRef = null;
  let mockWorkspaceFolders = [
    { uri: { fsPath: path.join(repoRoot, 'test-fixtures', 'standalone-and-empty', 'empty-dir') } },
  ];
  let mockConfigOverrides = {};

  class MockLanguageClient {
    constructor(id, name) {
      this.id = id;
      this.name = name;
    }
    async start() {
      hostStartCount++;
    }
    async stop() {}
    async sendRequest(method, params) {
      hostSentRequests.push({ method, params });
      if (method === 'kb/resolveJarEntry') {
        return { content: `// resolved ${params.uri}`, decompiled: false, sourceOrigin: 'sources-jar' };
      }
      return true;
    }
    async sendNotification(method, params) {
      hostSentNotifications.push({ method, params });
    }
  }

  try {
    await Promise.all([
      build({
        entryPoints: [path.join(extensionsRoot, 'kb-java', 'src', 'extension.ts')],
        outfile: javaBundle,
        bundle: true,
        format: 'cjs',
        platform: 'node',
        external: ['vscode', 'vscode-languageclient/node'],
        logLevel: 'silent',
      }),
      build({
        entryPoints: [path.join(extensionsRoot, 'kb-gradle', 'src', 'extension.ts')],
        outfile: gradleBundle,
        bundle: true,
        format: 'cjs',
        platform: 'node',
        external: ['vscode'],
        logLevel: 'silent',
      }),
      build({
        entryPoints: [path.join(extensionsRoot, 'kb-maven', 'src', 'extension.ts')],
        outfile: mavenBundle,
        bundle: true,
        format: 'cjs',
        platform: 'node',
        external: ['vscode'],
        logLevel: 'silent',
      }),
    ]);

    moduleLoader._load = function (request, parent, isMain) {
      if (request === 'vscode-languageclient/node') {
        return { LanguageClient: MockLanguageClient };
      }
      if (request === 'vscode') {
        return {
          EventEmitter: MockEventEmitter,
          CompletionItem: MockCompletionItem,
          CompletionItemKind: { Function: 2, Keyword: 13, Property: 9, Module: 8, Snippet: 14, Constant: 20 },
          SnippetString: MockSnippetString,
          MarkdownString: MockMarkdownString,
          Hover: MockHover,
          TreeItem: class { constructor(label, collapsibleState) { this.label = label; this.collapsibleState = collapsibleState; } },
          TreeItemCollapsibleState: { None: 0, Collapsed: 1, Expanded: 2 },
          ThemeIcon: class { constructor(id, color) { this.id = id; this.color = color; } },
          StatusBarAlignment: { Left: 1, Right: 2 },
          TextDocumentSaveReason: { Manual: 1, AfterDelay: 2, FocusOut: 3 },
          DiagnosticSeverity: { Error: 0, Warning: 1, Information: 2, Hint: 3 },
          Diagnostic: class { constructor(r, m, s) { this.range = r; this.message = m; this.severity = s; } },
          FoldingRange: class { constructor(s, e) { this.start = s; this.end = e; } },
          Location: class { constructor(u, r) { this.uri = u; this.range = r; } },
          Position: class { constructor(l, c) { this.line = l; this.character = c; } },
          Range: class {
            constructor(a, b, c, d) {
              if (typeof a === 'object' && a !== null && typeof b === 'object' && b !== null) {
                this.start = a;
                this.end = b;
              } else {
                this.start = { line: a, character: b };
                this.end = { line: c, character: d };
              }
            }
            contains() { return false; }
          },
          ThemeColor: class { constructor(id) { this.id = id; } },
          Uri: {
            file: (p) => ({ fsPath: p, path: p, scheme: 'file', toString: () => `file://${p}` }),
            parse: (s) => ({ fsPath: s, path: s, scheme: 'file', toString: () => s }),
            from: (o) => ({ ...o, toString: () => `${o.scheme}://${o.path}` }),
          },
          commands: {
            registerCommand: (cmd, handler) => {
              registeredCommands.add(cmd);
              if (typeof handler === 'function') {
                commandHandlers.set(cmd, handler);
              }
              return { dispose() {} };
            },
            executeCommand: async (cmd, key, value) => {
              if (cmd === 'setContext') {
                contextValues.set(key, value);
              }
              return undefined;
            },
          },
          debug: {
            registerDebugConfigurationProvider: () => ({ dispose() {} }),
            registerDebugAdapterDescriptorFactory: () => ({ dispose() {} }),
          },
          extensions: {
            getExtension: (id) =>
              id === 'kb423.kb-java' ? { isActive: true, exports: javaApiRef, activate: async () => javaApiRef } : undefined,
          },
          languages: {
            setTextDocumentLanguage: async (doc, lang) => {
              languageUpdates.push({ uri: doc.uri.toString(), lang });
              return doc;
            },
            registerCompletionItemProvider: (selector, provider) => {
              completionProviders.push({ selector, provider });
              return { dispose() {} };
            },
            registerHoverProvider: (selector, provider) => {
              hoverProviders.push({ selector, provider });
              return { dispose() {} };
            },
            registerDocumentSymbolProvider: () => ({ dispose() {} }),
            registerDefinitionProvider: (selector, provider) => {
              definitionProviders.push({ selector, provider });
              return { dispose() {} };
            },
            registerFoldingRangeProvider: () => ({ dispose() {} }),
            createDiagnosticCollection: () => ({ set() {}, delete() {}, clear() {}, dispose() {} }),
          },
          workspace: {
            get workspaceFolders() {
              return mockWorkspaceFolders;
            },
            textDocuments: [
              { uri: { scheme: 'kb-kt-jar', path: '/lib/MathKt.kt', toString: () => 'kb-kt-jar:///lib/MathKt.kt' }, languageId: 'plaintext' },
              { uri: { scheme: 'kb-kt-jar', path: '/lib/Math.java', toString: () => 'kb-kt-jar:///lib/Math.java' }, languageId: 'plaintext' },
              { uri: { scheme: 'kb-jar', path: '/jdk/String.java', toString: () => 'kb-jar:///jdk/String.java' }, languageId: 'plaintext' },
            ],
            createFileSystemWatcher: () => ({
              onDidChange: () => ({ dispose() {} }),
              onDidCreate: () => ({ dispose() {} }),
              onDidDelete: () => ({ dispose() {} }),
              dispose() {},
            }),
            getConfiguration: (section) => ({
              get: (key, fallback) => {
                const fullKey = section ? `${section}.${key}` : key;
                if (Object.prototype.hasOwnProperty.call(mockConfigOverrides, fullKey)) {
                  return mockConfigOverrides[fullKey];
                }
                return fallback;
              },
              inspect: () => ({}),
              update: async () => undefined,
            }),
            registerTextDocumentContentProvider: (scheme, provider) => {
              registeredProviders.set(scheme, provider);
              return { dispose() {} };
            },
            onDidOpenTextDocument: () => ({ dispose() {} }),
            onDidChangeTextDocument: () => ({ dispose() {} }),
            onWillSaveTextDocument: () => ({ dispose() {} }),
            onDidSaveTextDocument: () => ({ dispose() {} }),
            onDidCloseTextDocument: () => ({ dispose() {} }),
            onDidChangeConfiguration: () => ({ dispose() {} }),
            onDidChangeWorkspaceFolders: () => ({ dispose() {} }),
            onDidCreateFiles: () => ({ dispose() {} }),
            onDidDeleteFiles: () => ({ dispose() {} }),
            onDidRenameFiles: () => ({ dispose() {} }),
          },
          tasks: {
            registerTaskProvider: () => ({ dispose() {} }),
          },
          TaskGroup: { Build: 'Build', Test: 'Test', Clean: 'Clean' },
          TaskScope: { Workspace: 2 },
          ShellExecution: class ShellExecution {
            constructor(command, args, options) {
              this.command = command;
              this.args = args;
              this.options = options;
            }
          },
          Task: class Task {
            constructor(definition, scope, name, source, execution, problemMatchers) {
              this.definition = definition;
              this.scope = scope;
              this.name = name;
              this.source = source;
              this.execution = execution;
              this.problemMatchers = problemMatchers;
            }
          },
          window: {
            createOutputChannel: () => ({ appendLine() {}, append() {}, show() {}, dispose() {} }),
            createStatusBarItem: () => ({ text: '', tooltip: '', show() {}, dispose() {} }),
            createTreeView: (viewId, opts) => {
              if (opts?.treeDataProvider) {
                treeProviders.set(viewId, opts.treeDataProvider);
              }
              return { dispose() {} };
            },
            showWarningMessage: async () => undefined,
            showInformationMessage: async () => undefined,
            showErrorMessage: async () => undefined,
          },
        };
      }
      return originalLoad.call(this, request, parent, isMain);
    };

    const javaMod = nodeRequire(javaBundle);
    const gradleMod = nodeRequire(gradleBundle);
    const mavenMod = nodeRequire(mavenBundle);
    const javaCtx = { extensionPath: path.join(extensionsRoot, 'kb-java'), subscriptions: [] };
    const wsApi = await javaMod.activate(javaCtx);
    javaApiRef = wsApi;

    assert(registeredCommands.has('kb.kotlin.runMain'), 'kb-java must register kb.kotlin.runMain command');
    assert(registeredCommands.has('kb.kotlin.debugMain'), 'kb-java must register kb.kotlin.debugMain command');
    assert(registeredCommands.has('kb.java.runMain'), 'kb-java must register kb.java.runMain command');
    assert(registeredCommands.has('kb.java.debugMain'), 'kb-java must register kb.java.debugMain command');

    assert(hostStartCount === 1, `Unified kb-java must start kb-jvm-server once, got ${hostStartCount}`);
    const replayed = [];
    wsApi.publishWorkspace({
      workspaceId: 'ws-test',
      projectRoot: fixtureRoot,
      buildTool: 'gradle',
      modules: [],
    });
    wsApi.subscribeWorkspace((w) => replayed.push(w.workspaceId), { replay: true });
    assert(replayed.includes('ws-test'), 'Built-in sticky workspace bus must replay latest snapshot');
    assert(
      hostSentNotifications.some((n) => n.method === 'kb/updateWorkspace' && n.params?.workspaceId === 'ws-test'),
      'Built-in workspace bus must forward kb/updateWorkspace to kb-jvm-server'
    );

    assert(registeredProviders.has('kb-jar'), 'kb-java must register kb-jar virtual document provider');
    assert(registeredProviders.has('kb-class'), 'kb-java must register kb-class virtual document provider');
    assert(registeredProviders.has('kb-kt-jar'), 'kb-java must register kb-kt-jar virtual document provider');
    assert(
      languageUpdates.some((u) => u.uri.endsWith('MathKt.kt') && u.lang === 'kotlin'),
      'kb-kt-jar .kt virtual doc must be assigned kotlin languageId'
    );
    assert(
      languageUpdates.some((u) => u.uri.endsWith('Math.java') && u.lang === 'java'),
      'kb-kt-jar .java virtual doc must be assigned java languageId'
    );
    assert(
      languageUpdates.some((u) => u.uri.endsWith('String.java') && u.lang === 'java'),
      'kb-jar .java virtual doc must be assigned java languageId'
    );
    const content = await registeredProviders.get('kb-kt-jar').provideTextDocumentContent({
      toString: () => 'kb-kt-jar:///lib/MathKt.kt',
    });
    assert(content.includes('// resolved kb-kt-jar:///lib/MathKt.kt'),
      `Unexpected virtual doc content: ${content}`);

    // Verify kb-gradle & kb-maven activation on F7 empty-dir: sidebar contexts must be false & Groovy DSL wired
    const gradleCtx = { extensionPath: path.join(extensionsRoot, 'kb-gradle'), subscriptions: [] };
    await gradleMod.activate(gradleCtx);
    const mavenCtx = { extensionPath: path.join(extensionsRoot, 'kb-maven'), subscriptions: [] };
    await mavenMod.activate(mavenCtx);

    assert(contextValues.get('kb.gradle.hasProjects') === false,
      `T7.4: Empty dir must set kb.gradle.hasProjects=false, got ${contextValues.get('kb.gradle.hasProjects')}`);
    assert(contextValues.get('kb.maven.hasProjects') === false,
      `T7.4: Empty dir must set kb.maven.hasProjects=false, got ${contextValues.get('kb.maven.hasProjects')}`);

    assert(completionProviders.length > 0 && hoverProviders.length > 0,
      'kb-gradle activate() must wire Groovy DSL completion and hover providers');
    const groovyFile = path.join(repoRoot, 'test-fixtures', 'gradle-groovy-composite', 'app', 'build.gradle');
    const groovyText = fs.readFileSync(groovyFile, 'utf8');
    const groovyLines = groovyText.split('\n');
    const mockGroovyDoc = {
      uri: { fsPath: groovyFile, path: groovyFile, scheme: 'file', toString: () => `file://${groovyFile}` },
      fileName: groovyFile,
      languageId: 'gradle-groovy',
      lineCount: groovyLines.length,
      lineAt: (line) => ({ text: groovyLines[line] ?? '' }),
      getText: () => groovyText,
      getWordRangeAtPosition: (pos) => {
        const line = groovyLines[pos.line] ?? '';
        const m = /[a-zA-Z_][a-zA-Z0-9_]*/.exec(line.slice(Math.max(0, pos.character - 4)));
        return m ? { start: pos, end: pos } : undefined;
      },
    };
    const dslItems = await completionProviders[0].provider.provideCompletionItems(mockGroovyDoc, { line: 5, character: 8 });
    assert(Array.isArray(dslItems) && dslItems.some((i) => String(i.label).includes('implementation')),
      'Groovy DSL completion inside dependencies{} must suggest implementation');

    // Verify Gradle Kotlin DSL (.gradle.kts) Go-to-Definition for libs.versions.toml
    const ktsDefEntry = definitionProviders.find((p) =>
      Array.isArray(p.selector) && p.selector.some((s) => s.pattern === '**/*.gradle.kts')
    );
    const tomlDefEntry = definitionProviders.find((p) =>
      !Array.isArray(p.selector) && p.selector?.pattern === '**/gradle/libs.versions.toml'
    );
    assert(ktsDefEntry && tomlDefEntry,
      'kb-gradle must register definition providers for **/*.gradle.kts and **/gradle/libs.versions.toml');

    const ktsProjectDir = path.join(tempDir, 'kts-catalog-test');
    fs.mkdirSync(path.join(ktsProjectDir, 'gradle'), { recursive: true });
    fs.writeFileSync(path.join(ktsProjectDir, 'settings.gradle.kts'), 'rootProject.name = "kts-catalog-test"\n');
    const tomlPath = path.join(ktsProjectDir, 'gradle', 'libs.versions.toml');
    const tomlLines = [
      '[versions]',
      'spring-boot = "3.4.0"',
      '',
      '[libraries]',
      'spring-boot-starter = { module = "org.springframework.boot:spring-boot-starter", version.ref = "spring-boot" }',
      '',
      '[bundles]',
      'web = ["spring-boot-starter"]',
      '',
      '[plugins]',
      'kotlin-jvm = { id = "org.jetbrains.kotlin.jvm", version = "2.1.0" }',
    ];
    fs.writeFileSync(tomlPath, tomlLines.join('\n') + '\n');
    const ktsFilePath = path.join(ktsProjectDir, 'build.gradle.kts');
    const ktsLines = [
      'plugins {',
      '    alias(libs.plugins.kotlin.jvm)',
      '}',
      'val bootVer = libs.versions.spring.boot.get()',
      'dependencies {',
      '    implementation(libs.spring.boot.starter)',
      '    implementation(libs.bundles.web)',
      '}',
    ];
    fs.writeFileSync(ktsFilePath, ktsLines.join('\n') + '\n');
    const makeMockDoc = (filePath, lang, lines) => ({
      uri: { fsPath: filePath, path: filePath, scheme: 'file', toString: () => `file://${filePath}` },
      fileName: filePath,
      languageId: lang,
      lineCount: lines.length,
      lineAt: (l) => ({ text: lines[l] ?? '' }),
      getText: (r) => {
        if (!r) return lines.join('\n');
        return (lines[r.start.line] ?? '').slice(r.start.character, r.end.character);
      },
      getWordRangeAtPosition: (pos, re = /[A-Za-z0-9_.-]+/) => {
        const line = lines[pos.line] ?? '';
        const g = new RegExp(re.source, 'g');
        let match;
        while ((match = g.exec(line)) !== null) {
          const start = match.index;
          const end = start + match[0].length;
          if (pos.character >= start && pos.character <= end) {
            return { start: { line: pos.line, character: start }, end: { line: pos.line, character: end } };
          }
        }
        return undefined;
      },
    });
    const mockKtsDoc = makeMockDoc(ktsFilePath, 'kotlin', ktsLines);
    const pluginLoc = await ktsDefEntry.provider.provideDefinition(mockKtsDoc, { line: 1, character: 25 });
    assert(pluginLoc?.uri?.fsPath === tomlPath && pluginLoc.range.start.line === 10,
      `KTS libs.plugins.kotlin.jvm should jump to line 10, got ${JSON.stringify(pluginLoc)}`);
    const verLoc = await ktsDefEntry.provider.provideDefinition(mockKtsDoc, { line: 3, character: 30 });
    assert(verLoc?.uri?.fsPath === tomlPath && verLoc.range.start.line === 1,
      `KTS libs.versions.spring.boot.get() should jump to line 1, got ${JSON.stringify(verLoc)}`);
    const libLoc = await ktsDefEntry.provider.provideDefinition(mockKtsDoc, { line: 5, character: 30 });
    assert(libLoc?.uri?.fsPath === tomlPath && libLoc.range.start.line === 4,
      `KTS libs.spring.boot.starter should jump to line 4, got ${JSON.stringify(libLoc)}`);
    const bundleLoc = await ktsDefEntry.provider.provideDefinition(mockKtsDoc, { line: 6, character: 30 });
    assert(bundleLoc?.uri?.fsPath === tomlPath && bundleLoc.range.start.line === 7,
      `KTS libs.bundles.web should jump to line 7, got ${JSON.stringify(bundleLoc)}`);

    // Verify inside libs.versions.toml: version.ref -> [versions], bundle item -> [libraries]
    const mockTomlDoc = makeMockDoc(tomlPath, 'toml', tomlLines);
    const refCol = tomlLines[4].indexOf('spring-boot"');
    const refLoc = await tomlDefEntry.provider.provideDefinition(mockTomlDoc, { line: 4, character: refCol + 2 });
    assert(refLoc?.uri?.fsPath === tomlPath && refLoc.range.start.line === 1,
      `TOML version.ref should jump to [versions] line 1, got ${JSON.stringify(refLoc)}`);
    const bItemCol = tomlLines[7].indexOf('spring-boot-starter');
    const bItemLoc = await tomlDefEntry.provider.provideDefinition(mockTomlDoc, { line: 7, character: bItemCol + 2 });
    assert(bItemLoc?.uri?.fsPath === tomlPath && bItemLoc.range.start.line === 4,
      `TOML bundle item should jump to [libraries] line 4, got ${JSON.stringify(bItemLoc)}`);

    // Verify kb-maven pom.xml ${xx.version} hover, definition (parent inheritance), and completion
    const pomHoverEntry = hoverProviders.find((p) =>
      Array.isArray(p.selector) && p.selector.some((s) => s.pattern === '**/pom.xml')
    );
    const pomDefEntry = definitionProviders.find((p) =>
      Array.isArray(p.selector) && p.selector.some((s) => s.pattern === '**/pom.xml')
    );
    const pomCompEntry = completionProviders.find((p) =>
      Array.isArray(p.selector) && p.selector.some((s) => s.pattern === '**/pom.xml')
    );
    assert(pomHoverEntry && pomDefEntry && pomCompEntry,
      'kb-maven activate() must register pom.xml hover, definition, and completion providers');

    const mavenPropDir = path.join(tempDir, 'maven-prop-test');
    const mavenChildDir = path.join(mavenPropDir, 'child-mod');
    fs.mkdirSync(mavenChildDir, { recursive: true });
    const parentPomPath = path.join(mavenPropDir, 'pom.xml');
    fs.writeFileSync(parentPomPath, [
      '<project>',
      '  <groupId>dev.kblang.demo</groupId>',
      '  <artifactId>parent-demo</artifactId>',
      '  <version>1.2.3</version>',
      '  <properties>',
      '    <slf4j.version>2.0.16</slf4j.version>',
      '  </properties>',
      '</project>',
    ].join('\n'));
    const childPomPath = path.join(mavenChildDir, 'pom.xml');
    const childPomText = [
      '<project>',
      '  <parent>',
      '    <groupId>dev.kblang.demo</groupId>',
      '    <artifactId>parent-demo</artifactId>',
      '    <version>1.2.3</version>',
      '  </parent>',
      '  <artifactId>child-mod</artifactId>',
      '  <dependencies>',
      '    <dependency>',
      '      <groupId>org.slf4j</groupId>',
      '      <artifactId>slf4j-api</artifactId>',
      '      <version>${slf4j.version}</version>',
      '    </dependency>',
      '  </dependencies>',
      '</project>',
    ].join('\n');
    fs.writeFileSync(childPomPath, childPomText);
    const childPomLines = childPomText.split('\n');
    const mockPomDoc = {
      uri: { fsPath: childPomPath, path: childPomPath, scheme: 'file', toString: () => `file://${childPomPath}` },
      fileName: childPomPath,
      languageId: 'xml',
      lineCount: childPomLines.length,
      lineAt: (line) => ({ text: childPomLines[line] ?? '' }),
      getText: () => childPomText,
    };
    const versionLineIdx = childPomLines.findIndex((l) => l.includes('${slf4j.version}'));
    const versionCharIdx = childPomLines[versionLineIdx].indexOf('slf4j.version') + 3;

    const pomHover = await pomHoverEntry.provider.provideHover(mockPomDoc, { line: versionLineIdx, character: versionCharIdx });
    assert(pomHover && String(pomHover.contents?.value).includes('2.0.16'),
      `pom.xml hover on \${slf4j.version} must resolve 2.0.16, got: ${JSON.stringify(pomHover)}`);

    const pomDef = await pomDefEntry.provider.provideDefinition(mockPomDoc, { line: versionLineIdx, character: versionCharIdx });
    assert(pomDef && pomDef.uri?.fsPath === parentPomPath && pomDef.range?.start?.line === 5,
      `pom.xml definition on \${slf4j.version} must jump to parent pom.xml line 5, got: ${JSON.stringify(pomDef)}`);

    const pomComp = await pomCompEntry.provider.provideCompletionItems(mockPomDoc, { line: versionLineIdx, character: versionCharIdx });
    assert(Array.isArray(pomComp) && pomComp.some((i) => i.label === 'slf4j.version' && i.detail === '2.0.16'),
      'pom.xml completion inside ${...} must include inherited slf4j.version=2.0.16');

    // Verify kb-maven sidebar stays visible (kb.maven.hasProjects=true) even when a newly opened Maven project fails to import
    const brokenMavenDir = path.join(tempDir, 'broken-maven-project');
    fs.mkdirSync(brokenMavenDir, { recursive: true });
    fs.writeFileSync(path.join(brokenMavenDir, 'pom.xml'), '<project><broken');
    mockWorkspaceFolders = [{ uri: { fsPath: brokenMavenDir } }];
    mockConfigOverrides = { 'kb.maven.serverPath': path.join(tempDir, 'nonexistent-kb-maven-server') };
    const refreshCmd = commandHandlers.get('kb.maven.refreshWorkspace');
    assert(typeof refreshCmd === 'function', 'kb.maven.refreshWorkspace command must be registered');
    await refreshCmd();
    assert(contextValues.get('kb.maven.hasProjects') === true,
      `Broken Maven project must keep kb.maven.hasProjects=true, got ${contextValues.get('kb.maven.hasProjects')}`);
    const mavenTree = treeProviders.get('kbMavenProjects');
    assert(mavenTree, 'kbMavenProjects tree provider must be registered');
    const rootNodes = mavenTree.getChildren();
    assert(rootNodes.length === 1 && rootNodes[0].kind === 'workspace' && rootNodes[0].context.stale === true,
      `Expected 1 stale workspace fallback node for broken Maven project, got: ${JSON.stringify(rootNodes)}`);
    const childNodes = mavenTree.getChildren(rootNodes[0]);
    assert(childNodes.some((n) => n.kind === 'syncWarning'),
      `Expected syncWarning node under failed Maven workspace, got: ${JSON.stringify(childNodes)}`);

    for (const d of [...javaCtx.subscriptions, ...gradleCtx.subscriptions, ...mavenCtx.subscriptions]) d.dispose?.();
    await gradleMod.deactivate();
    await mavenMod.deactivate();
    await javaMod.deactivate();
    console.log('[PASS] T7.2 + T7.4 (empty workspace + broken Maven sidebar + pom.xml ${prop} IntelliSense): Unified 3-extension wiring verified');
  } finally {
    moduleLoader._load = originalLoad;
    fs.rmSync(tempDir, { recursive: true, force: true });
  }
}

// ============================================================================
// T7.3: Real `kb-jvm-server --stdio` JSON-RPC Full-Ecosystem Protocol E2E
// ============================================================================
class StdioLspClient {
  constructor(proc) {
    this.proc = proc;
    this.nextId = 1;
    this.pending = new Map();
    this.buffer = Buffer.alloc(0);
    this.diagnostics = new Map();

    proc.stdout.on('data', (chunk) => {
      this.buffer = Buffer.concat([this.buffer, chunk]);
      this.drain();
    });
  }

  drain() {
    while (true) {
      const headerEnd = this.buffer.indexOf('\r\n\r\n');
      if (headerEnd < 0) return;
      const header = this.buffer.subarray(0, headerEnd).toString('ascii');
      const match = /Content-Length:\s*(\d+)/i.exec(header);
      if (!match) {
        throw new Error(`Invalid LSP stdout frame (protocol pollution!): ${header}`);
      }
      const len = Number(match[1]);
      const total = headerEnd + 4 + len;
      if (this.buffer.length < total) return;
      const payload = this.buffer.subarray(headerEnd + 4, total).toString('utf8');
      this.buffer = this.buffer.subarray(total);
      const msg = JSON.parse(payload);
      if (msg.id !== undefined && this.pending.has(msg.id)) {
        const { resolve, reject } = this.pending.get(msg.id);
        this.pending.delete(msg.id);
        if (msg.error) reject(new Error(`${msg.error.code}: ${msg.error.message}`));
        else resolve(msg.result);
      } else if (msg.method === 'textDocument/publishDiagnostics' && msg.params?.uri) {
        this.diagnostics.set(msg.params.uri, msg.params.diagnostics ?? []);
      }
    }
  }

  sendRaw(obj) {
    const json = JSON.stringify(obj);
    const bytes = Buffer.byteLength(json, 'utf8');
    this.proc.stdin.write(`Content-Length: ${bytes}\r\n\r\n${json}`);
  }

  request(method, params, timeoutMs = 20000) {
    const id = this.nextId++;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`LSP request timed out: ${method}`));
      }, timeoutMs);
      this.pending.set(id, {
        resolve: (v) => {
          clearTimeout(timer);
          resolve(v);
        },
        reject: (e) => {
          clearTimeout(timer);
          reject(e);
        },
      });
      this.sendRaw({ jsonrpc: '2.0', id, method, params });
    });
  }

  notify(method, params) {
    this.sendRaw({ jsonrpc: '2.0', method, params });
  }
}

async function verifyRealStdioJvmServerE2E() {
  const jvmLibDir = process.env.KB_JVM_SERVER_LIB_DIR
    || path.join(serverRoot, 'kb-jvm-server', 'build', 'install', 'kb-jvm-server', 'lib');
  assert(fs.existsSync(jvmLibDir), `Missing kb-jvm-server lib dir: ${jvmLibDir}`);

  const opens = [
    '--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED',
    '--add-opens=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED',
    '--add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED',
    '--add-opens=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED',
    '--add-opens=jdk.compiler/com.sun.tools.javac.jvm=ALL-UNNAMED',
    '--add-opens=jdk.compiler/com.sun.tools.javac.main=ALL-UNNAMED',
    '--add-opens=jdk.compiler/com.sun.tools.javac.model=ALL-UNNAMED',
    '--add-opens=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED',
    '--add-opens=jdk.compiler/com.sun.tools.javac.processing=ALL-UNNAMED',
    '--add-opens=jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED',
    '--add-opens=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED',
  ];

  const proc = spawn('java', [...opens, '-cp', path.join(jvmLibDir, '*'), 'dev.kblang.jvm.Main', '--stdio'], {
    stdio: ['pipe', 'pipe', 'pipe'],
  });
  let stderrLog = '';
  proc.stderr.on('data', (d) => {
    stderrLog += d.toString('utf8');
  });

  const client = new StdioLspClient(proc);
  try {
    // 1. Initialize (Java & Kotlin modules are built into kb-jvm-server — no dynamic registration RPC needed)
    const init = await client.request('initialize', {
      processId: process.pid,
      rootUri: pathToFileURL(fixtureRoot).toString(),
      capabilities: {},
    });
    assert(init?.capabilities?.definitionProvider === true, 'initialize must declare definitionProvider');
    client.notify('initialized', {});

    // 2. Publish fixture WorkspaceContext
    const coreRoot = path.join(fixtureRoot, 'mod-core');
    const mixedRoot = path.join(fixtureRoot, 'mod-mixed');
    const isolatedRoot = path.join(fixtureRoot, 'mod-isolated');
    client.notify('kb/updateWorkspace', {
      workspaceId: fixtureRoot,
      projectRoot: fixtureRoot,
      buildTool: 'gradle',
      targetJavaVersion: '17',
      modules: [
        {
          name: 'mod-core',
          rootDir: coreRoot,
          groupId: 'demo.fixture',
          sourceRoots: [path.join(coreRoot, 'src/main/java'), path.join(coreRoot, 'src/main/kotlin')],
          testSourceRoots: [],
          resourceRoots: [],
          classpath: [],
          sourceJars: [],
          languages: ['java', 'kotlin'],
          dependencies: [],
        },
        {
          name: 'mod-mixed',
          rootDir: mixedRoot,
          groupId: 'demo.fixture',
          sourceRoots: [path.join(mixedRoot, 'src/main/java'), path.join(mixedRoot, 'src/main/kotlin')],
          testSourceRoots: [path.join(mixedRoot, 'src/test/java'), path.join(mixedRoot, 'src/test/kotlin')],
          resourceRoots: [],
          classpath: [],
          sourceJars: [],
          languages: ['java', 'kotlin'],
          dependencies: [{ groupId: 'project', artifactId: 'mod-core', version: '1.0.0', scope: 'compile' }],
        },
        {
          name: 'mod-isolated',
          rootDir: isolatedRoot,
          groupId: 'demo.fixture',
          sourceRoots: [path.join(isolatedRoot, 'src/main/java'), path.join(isolatedRoot, 'src/main/kotlin')],
          testSourceRoots: [],
          resourceRoots: [],
          classpath: [],
          sourceJars: [],
          languages: ['java', 'kotlin'],
          dependencies: [],
        },
      ],
    });

    const javaFile = path.join(mixedRoot, 'src/main/java/demo/mixed/MultiStringJava.java');
    const ktFile = path.join(mixedRoot, 'src/main/kotlin/demo/mixed/KotlinMathExt.kt');
    const javaUri = pathToFileURL(javaFile).toString();
    const ktUri = pathToFileURL(ktFile).toString();
    const javaSrc = fs.readFileSync(javaFile, 'utf8');
    const ktSrc = fs.readFileSync(ktFile, 'utf8');

    client.notify('textDocument/didOpen', {
      textDocument: { uri: javaUri, languageId: 'java', version: 1, text: javaSrc },
    });
    client.notify('textDocument/didOpen', {
      textDocument: { uri: ktUri, languageId: 'kotlin', version: 1, text: ktSrc },
    });

    // 4. Java multiple `String` Hover + LocationLink distinct ranges over real stdio
    const str1 = findNthPos(javaSrc, 'String', 1);
    const str2 = findNthPos(javaSrc, 'String', 2);
    const def1 = await client.request('textDocument/definition', { textDocument: { uri: javaUri }, position: str1 });
    const def2 = await client.request('textDocument/definition', { textDocument: { uri: javaUri }, position: str2 });
    assert(Array.isArray(def1) && def1.length === 1 && def1[0].originSelectionRange, 'Java def1 must be LocationLink with originSelectionRange');
    assert(Array.isArray(def2) && def2.length === 1 && def2[0].originSelectionRange, 'Java def2 must be LocationLink with originSelectionRange');
    assert(def1[0].originSelectionRange.start.line === str1.line, 'def1 originSelectionRange line mismatch');
    assert(def2[0].originSelectionRange.start.line === str2.line, 'def2 originSelectionRange line mismatch');

    const hov1 = await client.request('textDocument/hover', { textDocument: { uri: javaUri }, position: str1 });
    const hov2 = await client.request('textDocument/hover', { textDocument: { uri: javaUri }, position: str2 });
    assert(hov1?.range?.start?.line === str1.line, 'Java hover1 range line mismatch');
    assert(hov2?.range?.start?.line === str2.line, 'Java hover2 range line mismatch');

    // 5. Java -> uncompiled Kotlin `.kt` jump over real stdio
    const stubPos = findPosInLine(javaSrc, 'KotlinMathExtKt.clampScore', 'clampScore');
    const stubDef = await client.request('textDocument/definition', { textDocument: { uri: javaUri }, position: stubPos });
    assert(Array.isArray(stubDef) && stubDef[0]?.targetUri?.endsWith('KotlinMathExt.kt'),
      `Expected Java->Kotlin jump to KotlinMathExt.kt, got: ${JSON.stringify(stubDef)}`);

    // 6. Kotlin `import kotlin.math.min/max` Hover + Definition + SemanticTokens over real stdio
    const minPos = findPosInLine(ktSrc, 'import kotlin.math.min', 'min');
    const maxPos = findPosInLine(ktSrc, 'import kotlin.math.max', 'max');
    const minHover = await client.request('textDocument/hover', { textDocument: { uri: ktUri }, position: minPos });
    assert(minHover?.contents?.value?.includes('min('), `Expected overloaded min hover, got: ${JSON.stringify(minHover)}`);
    assert(minHover?.range?.start?.line === minPos.line, 'Kotlin min hover range line mismatch');

    const maxDef = await client.request('textDocument/definition', { textDocument: { uri: ktUri }, position: maxPos });
    assert(Array.isArray(maxDef) && maxDef[0]?.targetUri?.startsWith('kb-kt-jar://'),
      `Expected kb-kt-jar:// target for import kotlin.math.max, got: ${JSON.stringify(maxDef)}`);

    const ktTokens = await client.request('textDocument/semanticTokens/full', { textDocument: { uri: ktUri } });
    assert(Array.isArray(ktTokens?.data) && ktTokens.data.length > 0 && ktTokens.data.length % 5 === 0,
      'Kotlin semanticTokens/full over stdio must be non-empty valid 5-tuples');

    // 7. Kotlin qualified import completion (`import kotlin.math.mi` -> `min`) & restore original
    client.notify('textDocument/didChange', {
      textDocument: { uri: ktUri, version: 2 },
      contentChanges: [{ text: 'package demo.mixed\n\nimport kotlin.math.mi\n' }],
    });
    const comp = await client.request('textDocument/completion', {
      textDocument: { uri: ktUri },
      position: { line: 2, character: 21 },
    });
    const items = Array.isArray(comp) ? comp : comp?.items ?? [];
    assert(items.some((i) => i.label === 'min'), `Expected 'min' completion, got: ${items.map((i) => i.label)}`);
    client.notify('textDocument/didChange', {
      textDocument: { uri: ktUri, version: 3 },
      contentChanges: [{ text: ktSrc }],
    });

    // 7b. Java completion (member completion on CoreUtil.)
    const javaCompText = javaSrc.replace('CoreUtil.formatBadge(firstLabel)', 'CoreUtil.');
    client.notify('textDocument/didChange', {
      textDocument: { uri: javaUri, version: 2 },
      contentChanges: [{ text: javaCompText }],
    });
    const dotPos = findPosInLine(javaCompText, 'CoreUtil.', 'CoreUtil.');
    const javaComp = await client.request('textDocument/completion', {
      textDocument: { uri: javaUri },
      position: { line: dotPos.line, character: dotPos.character - 1 + 'CoreUtil.'.length },
    });
    const javaCompItems = Array.isArray(javaComp) ? javaComp : javaComp?.items ?? [];
    assert(javaCompItems.some((i) => String(i.label).startsWith('formatBadge')),
      `Expected Java member completion 'formatBadge', got: ${javaCompItems.slice(0, 10).map((i) => i.label)}`);
    client.notify('textDocument/didChange', {
      textDocument: { uri: javaUri, version: 3 },
      contentChanges: [{ text: javaSrc }],
    });

    // 7c. Cross-language Kotlin -> uncompiled Java jump (`JavaMathHelper.clamp` -> `JavaMathHelper.java`)
    const clampCallPos = findPosInLine(ktSrc, 'clamp(raw, 0, 100)', 'clamp');
    const ktToJavaDef = await client.request('textDocument/definition', {
      textDocument: { uri: ktUri },
      position: clampCallPos,
    });
    assert(Array.isArray(ktToJavaDef) && ktToJavaDef[0]?.targetUri?.endsWith('JavaMathHelper.java'),
      `Expected Kotlin->Java jump to JavaMathHelper.java, got: ${JSON.stringify(ktToJavaDef)}`);

    // 7d. Navigation: typeDefinition, references, implementation
    const badgePos = findPosInLine(javaSrc, 'String badge = CoreUtil.formatBadge', 'badge');
    const typeDef = await client.request('textDocument/typeDefinition', {
      textDocument: { uri: javaUri },
      position: badgePos,
    });
    assert(Array.isArray(typeDef) && typeDef.length > 0,
      `Expected Java typeDefinition for 'badge', got: ${JSON.stringify(typeDef)}`);

    const coreUtilFile = path.join(coreRoot, 'src/main/java/demo/core/CoreUtil.java');
    const coreUtilUri = pathToFileURL(coreUtilFile).toString();
    const coreUtilSrc = fs.readFileSync(coreUtilFile, 'utf8');
    client.notify('textDocument/didOpen', {
      textDocument: { uri: coreUtilUri, languageId: 'java', version: 1, text: coreUtilSrc },
    });
    const formatBadgePos = findPosInLine(coreUtilSrc, 'formatBadge(', 'formatBadge');
    const refs = await client.request('textDocument/references', {
      textDocument: { uri: coreUtilUri },
      position: formatBadgePos,
      context: { includeDeclaration: true },
    });
    assert(Array.isArray(refs) && refs.some((r) => r.uri?.endsWith('MultiStringJava.java')),
      `Expected cross-module reference in MultiStringJava.java, got: ${JSON.stringify(refs)}`);
    assert(refs.some((r) => r.uri?.endsWith('KotlinMathExt.kt')),
      `Expected cross-language reference in KotlinMathExt.kt, got: ${JSON.stringify(refs)}`);

    const coreModelsFile = path.join(coreRoot, 'src/main/kotlin/demo/core/CoreModels.kt');
    const coreModelsUri = pathToFileURL(coreModelsFile).toString();
    const coreModelsSrc = fs.readFileSync(coreModelsFile, 'utf8');
    client.notify('textDocument/didOpen', {
      textDocument: { uri: coreModelsUri, languageId: 'kotlin', version: 1, text: coreModelsSrc },
    });
    const greeterPos = findPosInLine(coreModelsSrc, 'interface Greeter', 'Greeter');
    const impls = await client.request('textDocument/implementation', {
      textDocument: { uri: coreModelsUri },
      position: greeterPos,
    });
    assert(Array.isArray(impls) && impls.length > 0,
      `Expected Kotlin implementation for Greeter, got: ${JSON.stringify(impls)}`);

    // 7e. Reading aids & Hints: signatureHelp, inlayHint, semanticTokens (Java), documentSymbol, documentHighlight, foldingRange, selectionRange
    const sigPos = findPosInLine(javaSrc, 'CoreUtil.formatBadge(firstLabel)', 'firstLabel');
    const sigHelp = await client.request('textDocument/signatureHelp', {
      textDocument: { uri: javaUri },
      position: sigPos,
    });
    assert(sigHelp?.signatures?.length > 0, `Expected Java signatureHelp, got: ${JSON.stringify(sigHelp)}`);

    const javaTokens = await client.request('textDocument/semanticTokens/full', { textDocument: { uri: javaUri } });
    assert(Array.isArray(javaTokens?.data) && javaTokens.data.length > 0 && javaTokens.data.length % 5 === 0,
      'Java semanticTokens/full over stdio must be non-empty valid 5-tuples');

    const javaDocSyms = await client.request('textDocument/documentSymbol', { textDocument: { uri: javaUri } });
    assert(Array.isArray(javaDocSyms) && javaDocSyms.length > 0, 'Java documentSymbol must be non-empty');
    const ktDocSyms = await client.request('textDocument/documentSymbol', { textDocument: { uri: ktUri } });
    assert(Array.isArray(ktDocSyms) && ktDocSyms.length > 0, 'Kotlin documentSymbol must be non-empty');

    const fieldPos = findPosInLine(javaSrc, 'private String firstLabel;', 'firstLabel');
    const highlights = await client.request('textDocument/documentHighlight', {
      textDocument: { uri: javaUri },
      position: fieldPos,
    });
    assert(Array.isArray(highlights) && highlights.length >= 2, 'Java documentHighlight must highlight multiple uses');

    const folds = await client.request('textDocument/foldingRange', { textDocument: { uri: javaUri } });
    assert(Array.isArray(folds) && folds.length > 0, 'Java foldingRange must be non-empty');

    const selRanges = await client.request('textDocument/selectionRange', {
      textDocument: { uri: javaUri },
      positions: [fieldPos],
    });
    assert(Array.isArray(selRanges) && selRanges.length === 1, 'Java selectionRange must return 1 chain');

    const inlayHints = await client.request('textDocument/inlayHint', {
      textDocument: { uri: javaUri },
      range: { start: { line: 0, character: 0 }, end: { line: 18, character: 0 } },
    });
    assert(inlayHints === null || Array.isArray(inlayHints), 'Java inlayHint must return array or null');

    // 7f. Refactoring & Formatting: prepareRename, formatting, diagnostics on BrokenJava & BrokenKotlin
    const prepRename = await client.request('textDocument/prepareRename', {
      textDocument: { uri: javaUri },
      position: fieldPos,
    });
    assert(prepRename && (prepRename.start || prepRename.range), `Java prepareRename failed: ${JSON.stringify(prepRename)}`);

    const fmtEdits = await client.request('textDocument/formatting', {
      textDocument: { uri: javaUri },
      options: { tabSize: 4, insertSpaces: true },
    });
    assert(Array.isArray(fmtEdits), 'Java formatting must return TextEdit[]');

    const brokenJavaFile = path.join(mixedRoot, 'src/main/java/demo/mixed/BrokenJava.java');
    const brokenJavaUri = pathToFileURL(brokenJavaFile).toString();
    client.notify('textDocument/didOpen', {
      textDocument: { uri: brokenJavaUri, languageId: 'java', version: 1, text: fs.readFileSync(brokenJavaFile, 'utf8') },
    });
    const brokenKtFile = path.join(mixedRoot, 'src/main/kotlin/demo/mixed/BrokenKotlin.kt');
    const brokenKtUri = pathToFileURL(brokenKtFile).toString();
    client.notify('textDocument/didOpen', {
      textDocument: { uri: brokenKtUri, languageId: 'kotlin', version: 1, text: fs.readFileSync(brokenKtFile, 'utf8') },
    });
    // Wait briefly for publishDiagnostics frames
    const deadline = Date.now() + 5000;
    while (
      Date.now() < deadline &&
      (!client.diagnostics.get(brokenJavaUri)?.length || !client.diagnostics.get(brokenKtUri)?.length)
    ) {
      await new Promise((r) => setTimeout(r, 100));
    }
    assert((client.diagnostics.get(brokenJavaUri) ?? []).some((d) => d.severity === 1),
      'BrokenJava.java must publish Error diagnostics over stdio');
    assert((client.diagnostics.get(brokenKtUri) ?? []).some((d) => d.severity === 1),
      'BrokenKotlin.kt must publish Error diagnostics over stdio');

    // 7g. CodeLens on main() + T7.4 Standalone .java / .kt (F7)
    const standaloneJavaFile = path.join(repoRoot, 'test-fixtures', 'standalone-and-empty', 'standalone', 'QuickScript.java');
    const standaloneJavaUri = pathToFileURL(standaloneJavaFile).toString();
    const standaloneJavaSrc = fs.readFileSync(standaloneJavaFile, 'utf8');
    client.notify('textDocument/didOpen', {
      textDocument: { uri: standaloneJavaUri, languageId: 'java', version: 1, text: standaloneJavaSrc },
    });
    const lenses = await client.request('textDocument/codeLens', { textDocument: { uri: standaloneJavaUri } });
    assert(Array.isArray(lenses) && lenses.length > 0, `Expected Run/Debug CodeLens on QuickScript.java main(), got: ${JSON.stringify(lenses)}`);

    const standaloneKtFile = path.join(repoRoot, 'test-fixtures', 'standalone-and-empty', 'standalone', 'QuickScript.kt');
    const standaloneKtUri = pathToFileURL(standaloneKtFile).toString();
    client.notify('textDocument/didOpen', {
      textDocument: { uri: standaloneKtUri, languageId: 'kotlin', version: 1, text: fs.readFileSync(standaloneKtFile, 'utf8') },
    });
    const standaloneKtSyms = await client.request('textDocument/documentSymbol', { textDocument: { uri: standaloneKtUri } });
    assert(Array.isArray(standaloneKtSyms) && standaloneKtSyms.length > 0,
      'Standalone QuickScript.kt documentSymbol must work without build files');

    // 8. Virtual JAR entry resolution over real stdio (JDK + Kotlin stdlib)
    const jdkJar = await client.request('kb/resolveJarEntry', {
      uri: 'kb-jar://jrt/java.base/java/lang/String.class',
    });
    assert(jdkJar?.content?.includes('class String'), 'kb/resolveJarEntry failed for JDK String');
    const ktJar = await client.request('kb/resolveJarEntry', {
      uri: maxDef[0].targetUri,
    });
    assert(ktJar?.content?.length > 20, `kb/resolveJarEntry failed for Kotlin stdlib: ${maxDef[0].targetUri}`);

    // 9. Unified workspace/symbol aggregation over real stdio (Java + Kotlin)
    const wsSymsJava = await client.request('workspace/symbol', { query: 'MultiString' });
    assert(Array.isArray(wsSymsJava) && wsSymsJava.some((s) => s.name.includes('MultiStringJava')),
      'workspace/symbol did not return MultiStringJava');
    const wsSymsKt = await client.request('workspace/symbol', { query: 'MixedPresenter' });
    assert(Array.isArray(wsSymsKt) && wsSymsKt.some((s) => s.name.includes('MixedPresenter')),
      'workspace/symbol did not return MixedPresenter');

    // 10. Clean shutdown
    await client.request('shutdown', null);
    client.notify('exit', null);
    console.log('[PASS] T7.3 + T7.4: Real `kb-jvm-server --stdio` full-LSP E2E (diagnostics, completion, hover, signatureHelp, inlayHint, definition, typeDefinition, references, implementation, semanticTokens, symbols, highlights, folding, selection, prepareRename, formatting, codeLens, virtual JARs & standalone files) passed');
  } catch (err) {
    console.error('[STDERR FROM kb-jvm-server]\n' + stderrLog);
    throw err;
  } finally {
    proc.kill();
  }
}

try {
  verifyExtensionManifests();
  await verifyExtensionHostWiring();
  await verifyRealStdioJvmServerE2E();
  console.log('\n[ALL E2E CHECKS PASSED]');
} catch (err) {
  console.error(err);
  process.exit(1);
}

import assert from 'node:assert/strict';
import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import { build } from 'esbuild';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const extensionsRoot = path.resolve(scriptDir, '..');
const repoRoot = path.resolve(extensionsRoot, '..');

function createMockDoc(filePath, languageId, text) {
  const lines = text.split('\n');
  return {
    uri: { fsPath: filePath, path: filePath, scheme: 'file', toString: () => `file://${filePath}` },
    fileName: filePath,
    languageId,
    lineCount: lines.length,
    lineAt: (line) => ({ text: lines[line] ?? '' }),
    getText: (range) => {
      if (!range) return text;
      const line = lines[range.start.line] ?? '';
      return line.slice(range.start.character, range.end.character);
    },
    getWordRangeAtPosition: (pos) => {
      const line = lines[pos.line] ?? '';
      let s = pos.character;
      let e = pos.character;
      while (s > 0 && /[A-Za-z0-9_$.-]/.test(line[s - 1])) s--;
      while (e < line.length && /[A-Za-z0-9_$.-]/.test(line[e])) e++;
      return e > s
        ? { start: { line: pos.line, character: s }, end: { line: pos.line, character: e } }
        : undefined;
    },
  };
}

function applyCompletionItemToLine(lineText, item, fallbackPos) {
  const start = item.range ? item.range.start.character : fallbackPos.character;
  const end = item.range ? item.range.end.character : fallbackPos.character;
  const insert = typeof item.insertText === 'string'
    ? item.insertText
    : (item.insertText?.value ?? String(item.label));
  return lineText.slice(0, start) + insert + lineText.slice(end);
}

async function runExtensionContracts() {
  const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'kb-vscode-contracts-'));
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

  const commandHandlers = new Map();
  const contextValues = new Map();
  const completionProviders = [];
  const hoverProviders = [];
  const definitionProviders = [];
  const treeProviders = new Map();
  const willSaveListeners = [];
  const didSaveListeners = [];
  const watchers = [];
  let javaApiRef = null;
  const emptyDir = path.join(tempDir, 'empty-workspace');
  fs.mkdirSync(emptyDir, { recursive: true });
  let mockWorkspaceFolders = [{ uri: { fsPath: emptyDir } }];
  let mockConfigOverrides = {};

  const syncStatusEvents = [];
  const outputClearCounts = new Map();
  const warningMessages = [];

  class MockLanguageClient {
    async start() {}
    async stop() {}
    async sendRequest() { return true; }
    async sendNotification(method, params) {
      if (method === 'kb/syncStatus') {
        syncStatusEvents.push(params);
      }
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
          ThemeColor: class { constructor(id) { this.id = id; } },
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
          Uri: {
            file: (p) => ({ fsPath: p, path: p, scheme: 'file', toString: () => `file://${p}` }),
            parse: (s) => ({ fsPath: s, path: s, scheme: 'file', toString: () => s }),
            from: (o) => ({ ...o, toString: () => `${o.scheme}://${o.path}` }),
          },
          commands: {
            registerCommand: (cmd, handler) => {
              if (typeof handler === 'function') commandHandlers.set(cmd, handler);
              return { dispose() {} };
            },
            executeCommand: async (cmd, key, value) => {
              if (cmd === 'setContext') contextValues.set(key, value);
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
            setTextDocumentLanguage: async (doc) => doc,
            registerCompletionItemProvider: (selector, provider) => {
              completionProviders.push({ selector, provider });
              return { dispose() {} };
            },
            registerHoverProvider: (selector, provider) => {
              hoverProviders.push({ selector, provider });
              return { dispose() {} };
            },
            registerDefinitionProvider: (selector, provider) => {
              definitionProviders.push({ selector, provider });
              return { dispose() {} };
            },
            registerDocumentSymbolProvider: () => ({ dispose() {} }),
            registerFoldingRangeProvider: () => ({ dispose() {} }),
            createDiagnosticCollection: () => ({ set() {}, delete() {}, clear() {}, dispose() {} }),
          },
          workspace: {
            get workspaceFolders() { return mockWorkspaceFolders; },
            textDocuments: [],
            createFileSystemWatcher: (glob) => {
              const changeListeners = [];
              const createListeners = [];
              const deleteListeners = [];
              const watcher = {
                glob,
                fireChange: (uri) => { for (const l of changeListeners) l(uri); },
                fireCreate: (uri) => { for (const l of createListeners) l(uri); },
                fireDelete: (uri) => { for (const l of deleteListeners) l(uri); },
              };
              watchers.push(watcher);
              return {
                onDidChange: (l) => { changeListeners.push(l); return { dispose() {} }; },
                onDidCreate: (l) => { createListeners.push(l); return { dispose() {} }; },
                onDidDelete: (l) => { deleteListeners.push(l); return { dispose() {} }; },
                dispose() {},
              };
            },
            getConfiguration: (section) => ({
              get: (key, fallback) => {
                const fullKey = section ? `${section}.${key}` : key;
                return Object.prototype.hasOwnProperty.call(mockConfigOverrides, fullKey)
                  ? mockConfigOverrides[fullKey]
                  : fallback;
              },
              inspect: () => ({}),
              update: async () => undefined,
            }),
            registerTextDocumentContentProvider: () => ({ dispose() {} }),
            onDidOpenTextDocument: () => ({ dispose() {} }),
            onDidChangeTextDocument: () => ({ dispose() {} }),
            onWillSaveTextDocument: (l) => { willSaveListeners.push(l); return { dispose() {} }; },
            onDidSaveTextDocument: (l) => { didSaveListeners.push(l); return { dispose() {} }; },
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
            createOutputChannel: (name) => ({
              appendLine() {},
              append() {},
              show() {},
              clear() { outputClearCounts.set(name, (outputClearCounts.get(name) ?? 0) + 1); },
              dispose() {},
            }),
            createStatusBarItem: () => ({ text: '', tooltip: '', show() {}, dispose() {} }),
            createTreeView: (viewId, opts) => {
              if (opts?.treeDataProvider) treeProviders.set(viewId, opts.treeDataProvider);
              return { dispose() {} };
            },
            showWarningMessage: async (msg) => { warningMessages.push(String(msg)); return undefined; },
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
    javaApiRef = await javaMod.activate(javaCtx);
    const gradleCtx = { extensionPath: path.join(extensionsRoot, 'kb-gradle'), subscriptions: [] };
    await gradleMod.activate(gradleCtx);
    const mavenCtx = { extensionPath: path.join(extensionsRoot, 'kb-maven'), subscriptions: [] };
    await mavenMod.activate(mavenCtx);

    // =========================================================================
    // Extension Contract 1: Maven & Gradle 4-State Sidebar Resilience
    // =========================================================================
    // State A: Empty workspace -> both sidebars hidden
    assert.equal(contextValues.get('kb.maven.hasProjects'), false, 'Empty dir must hide Maven sidebar');
    assert.equal(contextValues.get('kb.gradle.hasProjects'), false, 'Empty dir must hide Gradle sidebar');
    assert.equal(treeProviders.get('kbMavenProjects').getChildren().length, 0);
    assert.equal(treeProviders.get('kbGradleProjects').getChildren().length, 0);

    // State B: Newly opened broken Maven project -> sidebar MUST remain visible with stale + syncWarning
    const brokenMavenDir = path.join(tempDir, 'broken-maven');
    fs.mkdirSync(brokenMavenDir, { recursive: true });
    fs.writeFileSync(path.join(brokenMavenDir, 'pom.xml'), '<project><broken');
    mockWorkspaceFolders = [{ uri: { fsPath: brokenMavenDir } }];
    mockConfigOverrides = { 'kb.maven.serverPath': path.join(tempDir, 'missing-maven-server') };
    await commandHandlers.get('kb.maven.refreshWorkspace')();

    assert.equal(contextValues.get('kb.maven.hasProjects'), true, 'Broken Maven project must keep sidebar visible');
    const mavenRoots = treeProviders.get('kbMavenProjects').getChildren();
    assert.equal(mavenRoots.length, 1);
    assert.equal(mavenRoots[0].context.stale, true);
    const mavenChildren = treeProviders.get('kbMavenProjects').getChildren(mavenRoots[0]);
    const mavenWarning = mavenChildren.find((n) => n.kind === 'syncWarning');
    assert.ok(mavenWarning, 'Broken Maven project must expose syncWarning node');
    const mavenWarningItem = treeProviders.get('kbMavenProjects').getTreeItem(mavenWarning);
    assert.equal(mavenWarningItem.command?.command, 'kb.maven.showOutput');

    // State C: Newly opened broken Gradle project -> sidebar MUST remain visible with stale + syncWarning
    const brokenGradleDir = path.join(tempDir, 'broken-gradle');
    fs.mkdirSync(brokenGradleDir, { recursive: true });
    fs.writeFileSync(path.join(brokenGradleDir, 'build.gradle'), 'plugins { broken(');
    mockWorkspaceFolders = [{ uri: { fsPath: brokenGradleDir } }];
    mockConfigOverrides = { 'kb.gradle.serverPath': path.join(tempDir, 'missing-gradle-server') };
    await commandHandlers.get('kb.gradle.refreshWorkspace')();

    assert.equal(contextValues.get('kb.gradle.hasProjects'), true, 'Broken Gradle project must keep sidebar visible');
    const gradleRoots = treeProviders.get('kbGradleProjects').getChildren();
    assert.equal(gradleRoots.length, 1);
    assert.equal(gradleRoots[0].context.stale, true);
    const gradleChildren = treeProviders.get('kbGradleProjects').getChildren(gradleRoots[0]);
    const gradleWarning = gradleChildren.find((n) => n.kind === 'syncWarning');
    assert.ok(gradleWarning, 'Broken Gradle project must expose syncWarning node');
    const gradleWarningItem = treeProviders.get('kbGradleProjects').getTreeItem(gradleWarning);
    assert.equal(gradleWarningItem.command?.command, 'kb.gradle.showOutput');

    // State D: Switching back to empty workspace clears both sidebars
    mockWorkspaceFolders = [{ uri: { fsPath: emptyDir } }];
    mockConfigOverrides = {};
    await commandHandlers.get('kb.maven.refreshWorkspace')();
    await commandHandlers.get('kb.gradle.refreshWorkspace')();
    assert.equal(contextValues.get('kb.maven.hasProjects'), false, 'Switching back to empty dir must hide Maven sidebar');
    assert.equal(contextValues.get('kb.gradle.hasProjects'), false, 'Switching back to empty dir must hide Gradle sidebar');
    console.log('[PASS] Extension Contract 1: Maven & Gradle 4-state sidebar resilience verified');

    // =========================================================================
    // Extension Contract 2: pom.xml ${xx.version} Multi-Level Resolution
    // =========================================================================
    const pomHover = hoverProviders.find((p) => Array.isArray(p.selector) && p.selector.some((s) => s.pattern === '**/pom.xml'));
    const pomDef = definitionProviders.find((p) => Array.isArray(p.selector) && p.selector.some((s) => s.pattern === '**/pom.xml'));
    const pomComp = completionProviders.find((p) => Array.isArray(p.selector) && p.selector.some((s) => s.pattern === '**/pom.xml'));
    assert.ok(pomHover && pomDef && pomComp, 'pom.xml providers must be registered');

    const settingsXmlPath = path.join(tempDir, 'custom-settings.xml');
    fs.writeFileSync(settingsXmlPath, [
      '<settings>',
      '  <profiles>',
      '    <profile>',
      '      <id>corp-versions</id>',
      '      <activation><activeByDefault>true</activeByDefault></activation>',
      '      <properties>',
      '        <corp.slf4j.version>2.0.16</corp.slf4j.version>',
      '      </properties>',
      '    </profile>',
      '  </profiles>',
      '</settings>',
    ].join('\n'));
    mockConfigOverrides = { 'kb.maven.userSettingsFile': settingsXmlPath };

    const multiDir = path.join(tempDir, 'maven-chain');
    const childDir = path.join(multiDir, 'service-a');
    fs.mkdirSync(childDir, { recursive: true });
    const parentPom = path.join(multiDir, 'pom.xml');
    fs.writeFileSync(parentPom, [
      '<project>',
      '  <groupId>dev.kblang</groupId>',
      '  <artifactId>root-parent</artifactId>',
      '  <version>3.1.0</version>',
      '  <properties>',
      '    <slf4j.version>${corp.slf4j.version}</slf4j.version>',
      '    <guava.version>33.4.0-jre</guava.version>',
      '  </properties>',
      '</project>',
    ].join('\n'));

    const childPom = path.join(childDir, 'pom.xml');
    const childPomText = [
      '<project>',
      '  <parent>',
      '    <groupId>dev.kblang</groupId>',
      '    <artifactId>root-parent</artifactId>',
      '    <version>3.1.0</version>',
      '  </parent>',
      '  <artifactId>service-a</artifactId>',
      '  <dependencies>',
      '    <dependency><artifactId>slf4j-api</artifactId><version>${slf4j.version}</version></dependency>',
      '    <dependency><artifactId>core</artifactId><version>${project.version}</version></dependency>',
      '    <dependency><artifactId>unknown</artifactId><version>${missing.version}</version></dependency>',
      '    <dependency><artifactId>typing</artifactId><version>${gua</version></dependency>',
      '  </dependencies>',
      '</project>',
    ].join('\n');
    fs.writeFileSync(childPom, childPomText);
    const pomDoc = createMockDoc(childPom, 'xml', childPomText);
    const pomLines = childPomText.split('\n');

    // 2a. Recursive chain: child ${slf4j.version} -> parent ${corp.slf4j.version} -> settings.xml 2.0.16
    const slfLine = pomLines.findIndex((l) => l.includes('${slf4j.version}'));
    const slfCol = pomLines[slfLine].indexOf('slf4j.version') + 2;
    const hSlf = await pomHover.provider.provideHover(pomDoc, { line: slfLine, character: slfCol });
    assert.ok(hSlf && String(hSlf.contents?.value).includes('2.0.16'), `Expected recursive value 2.0.16, got: ${JSON.stringify(hSlf)}`);
    const dSlf = await pomDef.provider.provideDefinition(pomDoc, { line: slfLine, character: slfCol });
    assert.equal(dSlf?.uri?.fsPath, parentPom, 'Definition of ${slf4j.version} must jump to parent pom.xml');
    assert.equal(dSlf?.range?.start?.line, 5);

    // 2b. Built-in ${project.version} inherits 3.1.0 from <parent>
    const pvLine = pomLines.findIndex((l) => l.includes('${project.version}'));
    const pvCol = pomLines[pvLine].indexOf('project.version') + 3;
    const hPv = await pomHover.provider.provideHover(pomDoc, { line: pvLine, character: pvCol });
    assert.ok(hPv && String(hPv.contents?.value).includes('3.1.0'), `Expected project.version=3.1.0, got: ${JSON.stringify(hPv)}`);

    // 2c. Unresolved property shows explicit warning hover
    const missLine = pomLines.findIndex((l) => l.includes('${missing.version}'));
    const missCol = pomLines[missLine].indexOf('missing.version') + 2;
    const hMiss = await pomHover.provider.provideHover(pomDoc, { line: missLine, character: missCol });
    assert.ok(hMiss && String(hMiss.contents?.value).includes('Unresolved property'));

    // 2d. Completion inside unclosed `${gua` inserts `guava.version}` cleanly without breaking XML
    const compLine = pomLines.findIndex((l) => l.includes('${gua'));
    const compCol = pomLines[compLine].indexOf('${gua') + '${gua'.length;
    const compItems = await pomComp.provider.provideCompletionItems(pomDoc, { line: compLine, character: compCol });
    const guavaItem = compItems.find((i) => i.label === 'guava.version');
    assert.ok(guavaItem && guavaItem.detail === '33.4.0-jre', 'Expected guava.version=33.4.0-jre in completion');
    const appliedPomLine = applyCompletionItemToLine(pomLines[compLine], guavaItem, { line: compLine, character: compCol });
    assert.ok(appliedPomLine.includes('<version>${guava.version}</version>'), `Unexpected pom completion edit: ${appliedPomLine}`);
    console.log('[PASS] Extension Contract 2: pom.xml ${xx.version} recursive inheritance, built-ins & completion verified');

    // =========================================================================
    // Extension Contract 3: build.gradle Groovy DSL IntelliSense
    // =========================================================================
    const groovyFixture = path.join(repoRoot, 'test-fixtures', 'gradle-groovy-composite', 'app', 'build.gradle');
    const groovyText = fs.readFileSync(groovyFixture, 'utf8');
    const groovyDoc = createMockDoc(groovyFixture, 'gradle-groovy', groovyText);
    const groovyComp = completionProviders.find((p) => p !== pomComp);
    assert.ok(groovyComp, 'Groovy DSL completion provider must be registered');
    const depsLine = groovyText.split('\n').findIndex((l) => l.includes('dependencies {'));
    const groovyItems = await groovyComp.provider.provideCompletionItems(groovyDoc, { line: depsLine + 1, character: 4 });
    assert.ok(Array.isArray(groovyItems) && groovyItems.some((i) => String(i.label).includes('implementation')),
      'Groovy DSL dependencies{} completion must suggest implementation');
    console.log('[PASS] Extension Contract 3: build.gradle Groovy DSL completion contract verified');

    // =========================================================================
    // Helper: In-process JSON-RPC mock server for Gradle & Maven scoped sync
    // =========================================================================
    const startMockImportServer = async (buildTool) => {
      const importedRoots = [];
      let nextResultOverride = null;
      const sockets = new Set();
      const server = net.createServer((socket) => {
        sockets.add(socket);
        socket.on('close', () => sockets.delete(socket));
        let buf = Buffer.alloc(0);
        socket.on('data', (chunk) => {
          buf = Buffer.concat([buf, chunk]);
          while (true) {
            const sep = buf.indexOf('\r\n\r\n');
            if (sep === -1) return;
            const header = buf.slice(0, sep).toString('ascii');
            const m = /content-length:\s*(\d+)/i.exec(header);
            if (!m) return;
            const len = Number(m[1]);
            if (buf.length < sep + 4 + len) return;
            const body = buf.slice(sep + 4, sep + 4 + len).toString('utf8');
            buf = buf.slice(sep + 4 + len);
            const req = JSON.parse(body);
            if (req.method === 'kb/importProject') {
              const rootDir = path.resolve(req.params.rootDir);
              importedRoots.push(rootDir);
              const baseResult = {
                workspaceId: rootDir,
                projectRoot: rootDir,
                buildTool,
                modules: [{
                  name: path.basename(rootDir),
                  rootDir,
                  sourceRoots: [],
                  testSourceRoots: [],
                  resourceRoots: [],
                  classpath: [],
                  languages: ['java'],
                  tasks: [],
                  dependencies: [],
                }],
                fromCache: false,
                stale: false,
              };
              const result = nextResultOverride ? nextResultOverride(baseResult) : baseResult;
              nextResultOverride = null;
              const respBody = Buffer.from(JSON.stringify({
                jsonrpc: '2.0',
                id: req.id,
                result,
              }), 'utf8');
              socket.write(`Content-Length: ${respBody.length}\r\n\r\n`);
              socket.write(respBody);
            }
          }
        });
      });
      await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
      const port = server.address().port;
      return {
        port,
        importedRoots,
        setNextResultOverride: (fn) => { nextResultOverride = fn; },
        close: async () => {
          for (const s of sockets) s.destroy();
          await new Promise((resolve) => server.close(resolve));
        },
      };
    };

    const fireEditorSave = (filePath, reason) => {
      const doc = { uri: { fsPath: filePath, path: filePath, scheme: 'file', toString: () => `file://${filePath}` } };
      for (const l of willSaveListeners) l({ document: doc, reason });
      for (const l of didSaveListeners) l(doc);
    };

    const waitMs = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

    // =========================================================================
    // Extension Contract 4: Gradle Single-Project Scoped Save
    // =========================================================================
    const gradleServer = await startMockImportServer('gradle');
    try {
      const gProjA = path.join(tempDir, 'gradle-proj-a');
      const gSubA = path.join(gProjA, 'sub-a');
      const gProjB = path.join(tempDir, 'gradle-proj-b');
      const gOther = path.join(tempDir, 'other-gradle');
      fs.mkdirSync(gSubA, { recursive: true });
      fs.mkdirSync(gProjB, { recursive: true });
      fs.mkdirSync(gOther, { recursive: true });
      fs.writeFileSync(path.join(gProjA, 'settings.gradle.kts'), 'include("sub-a")');
      const gSubABuild = path.join(gSubA, 'build.gradle.kts');
      fs.writeFileSync(gSubABuild, 'plugins { java }');
      const gProjBBuild = path.join(gProjB, 'build.gradle.kts');
      fs.writeFileSync(gProjBBuild, 'plugins { java }');
      const gOtherBuild = path.join(gOther, 'build.gradle.kts');
      fs.writeFileSync(gOtherBuild, 'plugins { java }');

      mockWorkspaceFolders = [{ uri: { fsPath: tempDir } }];
      mockConfigOverrides = {
        'kb.gradle.projectPaths': [gProjA, gProjB],
        'kb.gradle.socketPort': gradleServer.port,
        'kb.gradle.syncOnBuildFileChange': 'manual',
        'kb.gradle.syncDebounceMs': 200,
      };
      syncStatusEvents.length = 0;
      outputClearCounts.set('KB Gradle', 0);
      await commandHandlers.get('kb.gradle.refreshWorkspace')();
      assert.deepEqual(gradleServer.importedRoots, [gProjA, gProjB], 'Initial Gradle refresh must import both projects');
      assert.equal(treeProviders.get('kbGradleProjects').getChildren().length, 2);
      assert.deepEqual(syncStatusEvents, [{ syncing: true }, { syncing: false }], 'Initial Gradle load must send kb/syncStatus true->false');
      assert.equal(outputClearCounts.get('KB Gradle'), 1, 'clearOutputBeforeRun=true (default) must clear KB Gradle output before sync');

      // Manual save (Ctrl+S) in sub-a + duplicate FS watcher event -> ONLY gradle-proj-a re-imports, ZERO kb/syncStatus flash
      gradleServer.importedRoots.length = 0;
      syncStatusEvents.length = 0;
      mockConfigOverrides['kb.gradle.clearOutputBeforeRun'] = false;
      outputClearCounts.set('KB Gradle', 0);
      fireEditorSave(gSubABuild, 1 /* Manual */);
      const gradleWatcher = watchers.find((w) => String(w.glob).includes('build.gradle'));
      gradleWatcher?.fireChange({ fsPath: gSubABuild, path: gSubABuild, scheme: 'file' });
      await waitMs(400);
      assert.deepEqual(gradleServer.importedRoots, [gProjA], 'Saving gradle-proj-a/sub-a must ONLY refresh gradle-proj-a');
      assert.equal(syncStatusEvents.length, 0, 'Incremental Gradle re-sync must NOT send kb/syncStatus to flash LSP diagnostics');
      assert.equal(outputClearCounts.get('KB Gradle'), 0, 'clearOutputBeforeRun=false must NOT clear KB Gradle output before sync');
      delete mockConfigOverrides['kb.gradle.clearOutputBeforeRun'];
      assert.deepEqual(
        treeProviders.get('kbGradleProjects').getChildren().map((n) => n.context.projectRoot),
        [gProjA, gProjB],
        'Scoped Gradle refresh must preserve sibling project order in tree'
      );

      // Failed re-sync with last-known-good modules -> ZERO syncWarning child row, root node & toast show relative path:line + root cause without cutting filenames
      gradleServer.importedRoots.length = 0;
      warningMessages.length = 0;
      gradleServer.setNextResultOverride((base) => ({
        ...base,
        fromCache: true,
        stale: true,
        syncError: [
          `Build file '${gProjA}/sub-a/build.gradle.kts' line: 7`,
          'Script compilation error:',
          '  Line 7:     implementation',
          '              ^ Unresolved reference: implementation',
        ].join('\n'),
      }));
      fireEditorSave(gSubABuild, 1 /* Manual */);
      await waitMs(400);
      assert.deepEqual(gradleServer.importedRoots, [gProjA]);
      const gTree = treeProviders.get('kbGradleProjects');
      const gProjANode = gTree.getChildren().find((n) => n.context.projectRoot === gProjA);
      assert.ok(gProjANode, 'gradle-proj-a root node must remain in tree');
      assert.equal(
        gTree.getChildren(gProjANode).some((c) => c.kind === 'syncWarning'),
        false,
        'Stale Gradle workspace with last-known-good modules must NOT insert syncWarning child row'
      );
      const gProjAItem = gTree.getTreeItem(gProjANode);
      assert.ok(
        String(gProjAItem.description).includes('sync failed')
          && String(gProjAItem.description).includes('sub-a/build.gradle.kts:7')
          && String(gProjAItem.description).includes('Unresolved reference: implementation'),
        `Expected relative file:line + root cause on root description, got: ${gProjAItem.description}`
      );
      assert.ok(
        warningMessages.some((m) =>
          m.includes('sub-a/build.gradle.kts:7') && m.includes('Unresolved reference: implementation')
        ),
        `Expected warning toast to include full relative file:line + root cause, got: ${JSON.stringify(warningMessages)}`
      );

      // Auto-save (AfterDelay) in manual mode -> ZERO imports
      gradleServer.importedRoots.length = 0;
      fireEditorSave(gSubABuild, 2 /* AfterDelay */);
      await waitMs(350);
      assert.equal(gradleServer.importedRoots.length, 0, 'Gradle auto-save must be ignored in manual mode');

      // Manual save in unrelated Gradle dir -> ZERO imports
      gradleServer.importedRoots.length = 0;
      fireEditorSave(gOtherBuild, 1 /* Manual */);
      await waitMs(350);
      assert.equal(gradleServer.importedRoots.length, 0, 'Saving unrelated Gradle project must NOT refresh configured projects');
      console.log('[PASS] Extension Contract 4: Gradle single-project scoped save verified');
    } finally {
      await gradleServer.close();
    }

    // =========================================================================
    // Extension Contract 5: Maven Single-Project Scoped Save
    // =========================================================================
    const mavenServer = await startMockImportServer('maven');
    try {
      const mProjA = path.join(tempDir, 'maven-proj-a');
      const mModA = path.join(mProjA, 'mod-a');
      const mProjB = path.join(tempDir, 'maven-proj-b');
      const mOther = path.join(tempDir, 'other-maven');
      fs.mkdirSync(mModA, { recursive: true });
      fs.mkdirSync(mProjB, { recursive: true });
      fs.mkdirSync(mOther, { recursive: true });
      fs.writeFileSync(path.join(mProjA, 'pom.xml'), '<project/>');
      const mModAPom = path.join(mModA, 'pom.xml');
      fs.writeFileSync(mModAPom, '<project/>');
      const mProjBPom = path.join(mProjB, 'pom.xml');
      fs.writeFileSync(mProjBPom, '<project/>');
      const mOtherPom = path.join(mOther, 'pom.xml');
      fs.writeFileSync(mOtherPom, '<project/>');

      mockWorkspaceFolders = [{ uri: { fsPath: tempDir } }];
      mockConfigOverrides = {
        'kb.maven.projectPaths': [mProjA, mProjB],
        'kb.maven.socketPort': mavenServer.port,
        'kb.maven.syncOnBuildFileChange': 'manual',
        'kb.maven.syncDebounceMs': 200,
      };
      syncStatusEvents.length = 0;
      outputClearCounts.set('KB Maven', 0);
      await commandHandlers.get('kb.maven.refreshWorkspace')();
      assert.deepEqual(mavenServer.importedRoots, [mProjA, mProjB], 'Initial Maven refresh must import both projects');
      assert.equal(treeProviders.get('kbMavenProjects').getChildren().length, 2);
      assert.deepEqual(syncStatusEvents, [{ syncing: true }, { syncing: false }], 'Initial Maven load must send kb/syncStatus true->false');
      assert.equal(outputClearCounts.get('KB Maven'), 1, 'clearOutputBeforeRun=true (default) must clear KB Maven output before sync');

      // Manual save (Ctrl+S) in mod-a + duplicate FS watcher event -> ONLY maven-proj-a re-imports, ZERO kb/syncStatus flash
      mavenServer.importedRoots.length = 0;
      syncStatusEvents.length = 0;
      mockConfigOverrides['kb.maven.clearOutputBeforeRun'] = false;
      outputClearCounts.set('KB Maven', 0);
      fireEditorSave(mModAPom, 1 /* Manual */);
      const mavenWatcher = watchers.find((w) => String(w.glob) === '**/pom.xml');
      mavenWatcher?.fireChange({ fsPath: mModAPom, path: mModAPom, scheme: 'file' });
      await waitMs(400);
      assert.deepEqual(mavenServer.importedRoots, [mProjA], 'Saving maven-proj-a/mod-a must ONLY refresh maven-proj-a');
      assert.equal(syncStatusEvents.length, 0, 'Incremental Maven re-sync must NOT send kb/syncStatus to flash LSP diagnostics');
      assert.equal(outputClearCounts.get('KB Maven'), 0, 'clearOutputBeforeRun=false must NOT clear KB Maven output before sync');
      delete mockConfigOverrides['kb.maven.clearOutputBeforeRun'];
      assert.deepEqual(
        treeProviders.get('kbMavenProjects').getChildren().map((n) => n.context.projectRoot),
        [mProjA, mProjB],
        'Scoped Maven refresh must preserve sibling project order in tree'
      );

      // Failed re-sync with last-known-good modules -> ZERO syncWarning child row, root node shows concise error
      mavenServer.importedRoots.length = 0;
      mavenServer.setNextResultOverride((base) => ({
        ...base,
        fromCache: true,
        stale: true,
        syncError: 'Syntax error at line 3',
      }));
      fireEditorSave(mModAPom, 1 /* Manual */);
      await waitMs(400);
      assert.deepEqual(mavenServer.importedRoots, [mProjA]);
      const mTree = treeProviders.get('kbMavenProjects');
      const mProjANode = mTree.getChildren().find((n) => n.context.projectRoot === mProjA);
      assert.ok(mProjANode, 'maven-proj-a root node must remain in tree');
      assert.equal(
        mTree.getChildren(mProjANode).some((c) => c.kind === 'syncWarning'),
        false,
        'Stale Maven workspace with last-known-good modules must NOT insert syncWarning child row'
      );
      const mProjAItem = mTree.getTreeItem(mProjANode);
      assert.ok(
        String(mProjAItem.description).includes('sync failed') && String(mProjAItem.description).includes('Syntax error at line 3'),
        `Expected concise error summary on root description, got: ${mProjAItem.description}`
      );

      // Auto-save (AfterDelay) in manual mode -> ZERO imports
      mavenServer.importedRoots.length = 0;
      fireEditorSave(mModAPom, 2 /* AfterDelay */);
      await waitMs(350);
      assert.equal(mavenServer.importedRoots.length, 0, 'Maven auto-save must be ignored in manual mode');

      // Manual save in unrelated Maven dir -> ZERO imports
      mavenServer.importedRoots.length = 0;
      fireEditorSave(mOtherPom, 1 /* Manual */);
      await waitMs(350);
      assert.equal(mavenServer.importedRoots.length, 0, 'Saving unrelated Maven project must NOT refresh configured projects');
      console.log('[PASS] Extension Contract 5: Maven single-project scoped save verified');
    } finally {
      await mavenServer.close();
    }

    // Extension Contract 6: Gradle IDE run/debug mode removed (always delegate to Gradle)
    const gradlePkg = JSON.parse(
      fs.readFileSync(path.join(extensionsRoot, 'kb-gradle', 'package.json'), 'utf8')
    );
    assert.equal(
      Object.prototype.hasOwnProperty.call(
        gradlePkg.contributes?.configuration?.properties ?? {},
        'kb.gradle.runUsing'
      ),
      false,
      'kb-gradle/package.json must not declare kb.gradle.runUsing'
    );
    const javaPkg = JSON.parse(
      fs.readFileSync(path.join(extensionsRoot, 'kb-java', 'package.json'), 'utf8')
    );
    for (const debuggerType of ['kb-java', 'java']) {
      const dbg = (javaPkg.contributes?.debuggers ?? []).find((d) => d.type === debuggerType);
      assert.ok(dbg, `kb-java/package.json must declare debugger '${debuggerType}'`);
      assert.equal(
        Object.prototype.hasOwnProperty.call(
          dbg.configurationAttributes?.launch?.properties ?? {},
          'runUsing'
        ),
        false,
        `Debugger '${debuggerType}' must not declare launch property runUsing`
      );
    }
    console.log('[PASS] Extension Contract 6: Gradle IDE run/debug mode removed from manifests');

    // Extension Contract 7: Gradle root project is the tree root (not duplicated as a child module)
    {
      const gTree = treeProviders.get('kbGradleProjects');
      const aggRoot = path.join(tempDir, 'tq-voltage-gov');
      const singleRoot = path.join(tempDir, 'single-gradle-app');
      const hybridRoot = path.join(tempDir, 'hybrid-gradle-root');
      const makeModule = (name, rootDir, overrides = {}) => ({
        name,
        rootDir,
        sourceRoots: [],
        testSourceRoots: [],
        resourceRoots: [],
        classpath: [],
        sourceJars: [],
        dependencies: [],
        diagnostics: [],
        tasks: [],
        ...overrides,
      });

      gTree.setWorkspaces([
        {
          workspaceId: aggRoot,
          projectRoot: aggRoot,
          buildTool: 'gradle',
          modules: [
            makeModule('sgit-imessage', aggRoot, {
              tasks: [{ name: 'clean', path: ':clean', group: 'build' }],
            }),
            makeModule('sgit-common', path.join(aggRoot, 'sgit-common'), {
              tasks: [{ name: 'build', path: ':sgit-common:build', group: 'build' }],
            }),
            makeModule('sgit-system', path.join(aggRoot, 'sgit-system'), {
              tasks: [{ name: 'build', path: ':sgit-system:build', group: 'build' }],
            }),
          ],
        },
        {
          workspaceId: singleRoot,
          projectRoot: singleRoot,
          buildTool: 'gradle',
          modules: [
            makeModule('demo-app', singleRoot, {
              sourceRoots: [path.join(singleRoot, 'src/main/java')],
              dependencies: [{ groupId: 'org.slf4j', artifactId: 'slf4j-api', version: '2.0.16', scope: 'COMPILE', configurationName: 'compileClasspath' }],
              tasks: [{ name: 'build', path: ':build', group: 'build' }],
            }),
          ],
        },
        {
          workspaceId: hybridRoot,
          projectRoot: hybridRoot,
          buildTool: 'gradle',
          modules: [
            makeModule('hybrid-root', hybridRoot, {
              sourceRoots: [path.join(hybridRoot, 'src/main/java')],
              dependencies: [{ groupId: 'org.slf4j', artifactId: 'slf4j-api', version: '2.0.16', scope: 'COMPILE', configurationName: 'compileClasspath' }],
              tasks: [{ name: 'build', path: ':build', group: 'build' }],
            }),
            makeModule('hybrid-sub', path.join(hybridRoot, 'hybrid-sub')),
          ],
        },
      ]);

      const wsNodes = gTree.getChildren();
      assert.equal(wsNodes.length, 3);

      // 7a: Multi-module aggregator (tq-voltage-gov -> sgit-imessage)
      const aggItem = gTree.getTreeItem(wsNodes[0]);
      assert.equal(aggItem.label, 'sgit-imessage', 'Root node label must use Gradle rootProject.name');
      assert.equal(
        aggItem.description,
        'tq-voltage-gov',
        'Root description must be root directory basename without Gradle label'
      );
      gTree.setOfflineMode(true);
      assert.equal(
        gTree.getTreeItem(wsNodes[0]).description,
        'tq-voltage-gov · --offline',
        'Offline Gradle root description must keep dirName and --offline flag without Gradle label'
      );
      gTree.setOfflineMode(false);
      const aggChildren = gTree.getChildren(wsNodes[0]);
      assert.deepEqual(
        aggChildren.map((c) => c.kind),
        ['tasksFolder', 'module', 'module'],
        'Aggregator root must expose Tasks + submodules only (no empty deps/sources or duplicate root module)'
      );
      assert.equal(gTree.getTreeItem(aggChildren[0]).label, 'Tasks');
      assert.deepEqual(
        aggChildren.filter((c) => c.kind === 'module').map((c) => c.module.name),
        ['sgit-common', 'sgit-system']
      );

      // 7b: Single-module project
      const singleItem = gTree.getTreeItem(wsNodes[1]);
      assert.equal(singleItem.label, 'demo-app');
      assert.equal(singleItem.description, 'single-gradle-app');
      const singleChildren = gTree.getChildren(wsNodes[1]);
      assert.deepEqual(
        singleChildren.map((c) => c.kind),
        ['tasksFolder', 'depsFolder', 'sourcesFolder'],
        'Single-module root must expose Tasks, Dependencies, Source Roots directly with zero child module nodes'
      );

      // 7c: Multi-module project whose root also has sources and dependencies
      const hybridChildren = gTree.getChildren(wsNodes[2]);
      assert.deepEqual(
        hybridChildren.map((c) => c.kind),
        ['tasksFolder', 'depsFolder', 'sourcesFolder', 'module'],
        'Hybrid root must expose Tasks, Dependencies, Source Roots, and only subproject modules'
      );
      assert.equal(hybridChildren[3].module.name, 'hybrid-sub');
    }
    console.log('[PASS] Extension Contract 7: Gradle root project tree layout aligned with IDEA');

    // Extension Contract 8: Maven root project tree layout aligned with IDEA (no Maven label, dirName description)
    {
      const mTree = treeProviders.get('kbMavenProjects');
      const aggRoot = path.join(tempDir, 'my-maven-repo');
      const singleRoot = path.join(tempDir, 'single-maven-dir');
      const makeModule = (name, rootDir, overrides = {}) => ({
        name,
        rootDir,
        sourceRoots: [],
        testSourceRoots: [],
        resourceRoots: [],
        classpath: [],
        sourceJars: [],
        dependencies: [],
        plugins: [],
        tasks: [],
        ...overrides,
      });

      mTree.setWorkspaces([
        {
          workspaceId: aggRoot,
          projectRoot: aggRoot,
          buildTool: 'maven',
          modules: [
            makeModule('sgit-parent', aggRoot, {
              tasks: [{ name: 'clean', path: 'clean', group: 'lifecycle' }],
            }),
            makeModule('mod-api', path.join(aggRoot, 'mod-api')),
            makeModule('mod-service', path.join(aggRoot, 'mod-service')),
          ],
        },
        {
          workspaceId: singleRoot,
          projectRoot: singleRoot,
          buildTool: 'maven',
          modules: [
            makeModule('single-artifact', singleRoot, {
              sourceRoots: [path.join(singleRoot, 'src/main/java')],
              dependencies: [{ groupId: 'org.slf4j', artifactId: 'slf4j-api', version: '2.0.16', scope: 'compile' }],
              tasks: [{ name: 'compile', path: 'compile', group: 'lifecycle' }],
            }),
          ],
        },
      ]);

      const wsNodes = mTree.getChildren();
      assert.equal(wsNodes.length, 2);

      // 8a: Multi-module Maven aggregator
      const aggItem = mTree.getTreeItem(wsNodes[0]);
      assert.equal(aggItem.label, 'sgit-parent', 'Maven root node label must use root module name');
      assert.equal(
        aggItem.description,
        'my-maven-repo',
        'Maven root description must be root directory basename without Maven label'
      );
      mTree.setOfflineMode(true);
      mTree.setSkipTests(true);
      assert.equal(
        mTree.getTreeItem(wsNodes[0]).description,
        'my-maven-repo · -o -DskipTests',
        'Maven root description must keep dirName and flags without Maven label'
      );
      mTree.setOfflineMode(false);
      mTree.setSkipTests(false);
      const aggChildren = mTree.getChildren(wsNodes[0]);
      assert.deepEqual(
        aggChildren.map((c) => c.kind),
        ['lifecycleFolder', 'module', 'module'],
        'Maven aggregator root must expose Lifecycle + submodules only (no empty deps/sources or duplicate root module)'
      );
      assert.equal(mTree.getTreeItem(aggChildren[0]).label, 'Lifecycle');
      assert.deepEqual(
        aggChildren.filter((c) => c.kind === 'module').map((c) => c.module.name),
        ['mod-api', 'mod-service']
      );

      // 8b: Single-module Maven project
      const singleItem = mTree.getTreeItem(wsNodes[1]);
      assert.equal(singleItem.label, 'single-artifact');
      assert.equal(singleItem.description, 'single-maven-dir');
      const singleChildren = mTree.getChildren(wsNodes[1]);
      assert.deepEqual(
        singleChildren.map((c) => c.kind),
        ['lifecycleFolder', 'depsFolder', 'sourcesFolder'],
        'Single-module Maven root must expose Lifecycle, Dependencies, Source Roots directly with zero child module nodes'
      );
    }
    console.log('[PASS] Extension Contract 8: Maven root project tree layout aligned with IDEA');

    // =========================================================================
    // Extension Contract 9: Submodule Navigation (Gradle KTS/Groovy + Maven POM)
    // =========================================================================
    {
      const gradleDef = definitionProviders.find(
        (p) => Array.isArray(p.selector) && p.selector.some((s) => s.pattern === '**/*.gradle.kts')
      );
      const gradleHover = hoverProviders.find(
        (p) => Array.isArray(p.selector) && p.selector.some((s) => s.pattern === '**/*.gradle.kts')
      );
      const gradleComp = completionProviders.find(
        (p) => Array.isArray(p.selector) && p.selector.some((s) => s.pattern === '**/*.gradle.kts')
      );
      assert.ok(gradleDef && gradleHover && gradleComp, 'Gradle script providers must be registered');

      const sgitRoot = path.join(tempDir, 'sgit-gradle-kts');
      const sgitCommon = path.join(sgitRoot, 'sgit-common');
      const sgitSystem = path.join(sgitRoot, 'sgit-system');
      const sgitFlow = path.join(sgitRoot, 'sgit-flow');
      const sgitCustomIsc = path.join(sgitRoot, 'custom', 'isc');
      const sgitConsole = path.join(sgitRoot, 'sgit-console');
      for (const dir of [sgitCommon, sgitSystem, sgitFlow, sgitCustomIsc, sgitConsole]) {
        fs.mkdirSync(dir, { recursive: true });
        fs.writeFileSync(path.join(dir, 'build.gradle.kts'), '// subproject build\n');
      }

      const settingsKtsPath = path.join(sgitRoot, 'settings.gradle.kts');
      const settingsKtsText = [
        'rootProject.name = "sgit"',
        'include(',
        '    "sgit-common",',
        '    "sgit-system",',
        '    "sgit-flow",',
        '    "sgit-isc",',
        '    "sgit-console",',
        ')',
        'project(":sgit-isc").projectDir = file("custom/isc")',
      ].join('\n');
      fs.writeFileSync(settingsKtsPath, settingsKtsText);

      const consoleBuildPath = path.join(sgitConsole, 'build.gradle.kts');
      const consoleBuildText = [
        'dependencies {',
        '    implementation(project(":sgit-system"))',
        '    implementation(project(":sgit-flow"))',
        '    implementation(project(":sgit-isc"))',
        '    implementation(project(":sgit-"))',
        '}',
      ].join('\n');
      fs.writeFileSync(consoleBuildPath, consoleBuildText);

      // 9a. settings.gradle.kts multi-line include("sgit-system") -> sgit-system/build.gradle.kts
      const settingsDoc = createMockDoc(settingsKtsPath, 'kotlin', settingsKtsText);
      const incDef = await gradleDef.provider.provideDefinition(settingsDoc, { line: 3, character: 8 });
      assert.ok(Array.isArray(incDef) && incDef.length === 1, `Expected LocationLink for include("sgit-system"), got: ${JSON.stringify(incDef)}`);
      assert.equal(incDef[0].targetUri.fsPath, path.join(sgitSystem, 'build.gradle.kts'));
      assert.equal(settingsDoc.getText(incDef[0].originSelectionRange), 'sgit-system');

      // 9b. settings.gradle.kts custom projectDir include("sgit-isc") -> custom/isc/build.gradle.kts
      const customIncDef = await gradleDef.provider.provideDefinition(settingsDoc, { line: 5, character: 8 });
      assert.ok(Array.isArray(customIncDef) && customIncDef.length === 1);
      assert.equal(customIncDef[0].targetUri.fsPath, path.join(sgitCustomIsc, 'build.gradle.kts'));

      // 9c. build.gradle.kts implementation(project(":sgit-system")) -> sgit-system/build.gradle.kts + Hover
      const consoleDoc = createMockDoc(consoleBuildPath, 'kotlin', consoleBuildText);
      const projDef = await gradleDef.provider.provideDefinition(consoleDoc, { line: 1, character: 32 });
      assert.ok(Array.isArray(projDef) && projDef.length === 1, `Expected LocationLink for project(":sgit-system"), got: ${JSON.stringify(projDef)}`);
      assert.equal(projDef[0].targetUri.fsPath, path.join(sgitSystem, 'build.gradle.kts'));
      assert.equal(consoleDoc.getText(projDef[0].originSelectionRange), ':sgit-system');

      const projHover = await gradleHover.provider.provideHover(consoleDoc, { line: 1, character: 32 });
      assert.ok(projHover && String(projHover.contents?.value).includes('sgit-system/build.gradle.kts'));

      // 9d. build.gradle.kts project(":sgit-isc") resolves custom projectDir override
      const customProjDef = await gradleDef.provider.provideDefinition(consoleDoc, { line: 3, character: 32 });
      assert.ok(Array.isArray(customProjDef) && customProjDef.length === 1);
      assert.equal(customProjDef[0].targetUri.fsPath, path.join(sgitCustomIsc, 'build.gradle.kts'));

      // 9e. build.gradle.kts completion inside project(":sgit-") suggests subprojects (excluding self)
      const compItems = await gradleComp.provider.provideCompletionItems(consoleDoc, { line: 4, character: 34 });
      assert.ok(Array.isArray(compItems) && compItems.some((i) => i.label === ':sgit-system'));
      assert.ok(!compItems.some((i) => i.label === ':sgit-console'), 'Self module should be excluded from project() completions');

      // 9f. Groovy build.gradle / settings.gradle jump fallback
      const groovyRoot = path.join(tempDir, 'sgit-gradle-groovy');
      const groovySub = path.join(groovyRoot, 'sgit-core');
      fs.mkdirSync(groovySub, { recursive: true });
      fs.writeFileSync(path.join(groovyRoot, 'settings.gradle'), "include ':sgit-core'\n");
      const groovySubBuild = path.join(groovySub, 'build.gradle');
      fs.writeFileSync(groovySubBuild, "plugins { id 'java' }\n");
      const groovySettingsDoc = createMockDoc(
        path.join(groovyRoot, 'settings.gradle'),
        'gradle-groovy',
        "include ':sgit-core'\n"
      );
      const groovyDefRes = await gradleDef.provider.provideDefinition(groovySettingsDoc, { line: 0, character: 12 });
      assert.ok(Array.isArray(groovyDefRes) && groovyDefRes.length === 1);
      assert.equal(groovyDefRes[0].targetUri.fsPath, groovySubBuild);

      // 9g. Maven pom.xml <module>, <parent>, and reactor <dependency> jump & Hover
      const mvRoot = path.join(tempDir, 'sgit-maven');
      const mvCommonDir = path.join(mvRoot, 'sgit-common');
      const mvSystemDir = path.join(mvRoot, 'sgit-system');
      fs.mkdirSync(mvCommonDir, { recursive: true });
      fs.mkdirSync(mvSystemDir, { recursive: true });
      const mvRootPom = path.join(mvRoot, 'pom.xml');
      const mvRootText = [
        '<project>',
        '  <groupId>com.sgit</groupId>',
        '  <artifactId>sgit-parent</artifactId>',
        '  <version>1.0.0</version>',
        '  <packaging>pom</packaging>',
        '  <modules>',
        '    <module>sgit-common</module>',
        '    <module>sgit-system</module>',
        '  </modules>',
        '</project>',
      ].join('\n');
      fs.writeFileSync(mvRootPom, mvRootText);
      const mvCommonPom = path.join(mvCommonDir, 'pom.xml');
      fs.writeFileSync(
        mvCommonPom,
        [
          '<project>',
          '  <parent>',
          '    <groupId>com.sgit</groupId>',
          '    <artifactId>sgit-parent</artifactId>',
          '    <version>1.0.0</version>',
          '  </parent>',
          '  <artifactId>sgit-common</artifactId>',
          '</project>',
        ].join('\n')
      );
      const mvSystemPom = path.join(mvSystemDir, 'pom.xml');
      const mvSystemText = [
        '<project>',
        '  <parent>',
        '    <groupId>com.sgit</groupId>',
        '    <artifactId>sgit-parent</artifactId>',
        '    <version>1.0.0</version>',
        '  </parent>',
        '  <artifactId>sgit-system</artifactId>',
        '  <dependencies>',
        '    <dependency>',
        '      <groupId>com.sgit</groupId>',
        '      <artifactId>sgit-common</artifactId>',
        '    </dependency>',
        '  </dependencies>',
        '</project>',
      ].join('\n');
      fs.writeFileSync(mvSystemPom, mvSystemText);

      const mvRootDoc = createMockDoc(mvRootPom, 'xml', mvRootText);
      const modDef = await pomDef.provider.provideDefinition(mvRootDoc, { line: 6, character: 15 });
      assert.ok(Array.isArray(modDef) && modDef.length === 1, `Expected LocationLink for <module>sgit-common</module>, got: ${JSON.stringify(modDef)}`);
      assert.equal(modDef[0].targetUri.fsPath, mvCommonPom);

      const mvSysDoc = createMockDoc(mvSystemPom, 'xml', mvSystemText);
      const parentDef = await pomDef.provider.provideDefinition(mvSysDoc, { line: 3, character: 20 });
      assert.ok(Array.isArray(parentDef) && parentDef.length === 1);
      assert.equal(parentDef[0].targetUri.fsPath, mvRootPom);

      const reactorDepDef = await pomDef.provider.provideDefinition(mvSysDoc, { line: 10, character: 22 });
      assert.ok(Array.isArray(reactorDepDef) && reactorDepDef.length === 1, `Expected LocationLink for reactor dependency sgit-common, got: ${JSON.stringify(reactorDepDef)}`);
      assert.equal(reactorDepDef[0].targetUri.fsPath, mvCommonPom);
      assert.equal(reactorDepDef[0].targetRange.start.line, 6);

      const reactorDepHover = await pomHover.provider.provideHover(mvSysDoc, { line: 10, character: 22 });
      assert.ok(reactorDepHover && String(reactorDepHover.contents?.value).includes('sgit-common/pom.xml'));
    }
    console.log('[PASS] Extension Contract 9: Gradle KTS/Groovy & Maven POM submodule navigation verified');

    for (const d of [...javaCtx.subscriptions, ...gradleCtx.subscriptions, ...mavenCtx.subscriptions]) d.dispose?.();
    await gradleMod.deactivate();
    await mavenMod.deactivate();
    await javaMod.deactivate();
    console.log('\n[ALL EXTENSION LAYER-1 CONTRACTS PASSED]');
  } finally {
    moduleLoader._load = originalLoad;
    fs.rmSync(tempDir, { recursive: true, force: true });
  }
}

runExtensionContracts().catch((err) => {
  console.error(err);
  process.exit(1);
});

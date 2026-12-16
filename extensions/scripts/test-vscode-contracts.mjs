import assert from 'node:assert/strict';
import fs from 'node:fs';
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
  let javaApiRef = null;
  const emptyDir = path.join(tempDir, 'empty-workspace');
  fs.mkdirSync(emptyDir, { recursive: true });
  let mockWorkspaceFolders = [{ uri: { fsPath: emptyDir } }];
  let mockConfigOverrides = {};

  class MockLanguageClient {
    async start() {}
    async stop() {}
    async sendRequest() { return true; }
    async sendNotification() {}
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
              id === 'kb-lang.kb-java' ? { isActive: true, exports: javaApiRef, activate: async () => javaApiRef } : undefined,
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
            createFileSystemWatcher: () => ({
              onDidChange: () => ({ dispose() {} }),
              onDidCreate: () => ({ dispose() {} }),
              onDidDelete: () => ({ dispose() {} }),
              dispose() {},
            }),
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
            onWillSaveTextDocument: () => ({ dispose() {} }),
            onDidSaveTextDocument: () => ({ dispose() {} }),
            onDidCloseTextDocument: () => ({ dispose() {} }),
            onDidChangeConfiguration: () => ({ dispose() {} }),
            onDidChangeWorkspaceFolders: () => ({ dispose() {} }),
            onDidCreateFiles: () => ({ dispose() {} }),
            onDidDeleteFiles: () => ({ dispose() {} }),
            onDidRenameFiles: () => ({ dispose() {} }),
          },
          window: {
            createOutputChannel: () => ({ appendLine() {}, append() {}, show() {}, dispose() {} }),
            createStatusBarItem: () => ({ text: '', tooltip: '', show() {}, dispose() {} }),
            createTreeView: (viewId, opts) => {
              if (opts?.treeDataProvider) treeProviders.set(viewId, opts.treeDataProvider);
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

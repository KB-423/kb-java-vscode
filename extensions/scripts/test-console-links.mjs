import assert from 'node:assert/strict';
import { build } from 'esbuild';
import { createRequire } from 'node:module';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const extensionsRoot = path.resolve(scriptDir, '..');
const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'kb-console-links-test-'));
const bundleFile = path.join(tempDir, 'consoleLinks.cjs');
const nodeRequire = createRequire(import.meta.url);
const moduleLoader = nodeRequire('node:module');
const originalLoad = moduleLoader._load;

try {
  await build({
    entryPoints: [path.join(extensionsRoot, 'kb-java', 'src', 'consoleLinks.ts')],
    outfile: bundleFile,
    bundle: true,
    format: 'cjs',
    platform: 'node',
    external: ['vscode'],
    logLevel: 'silent',
    target: 'node18',
  });

  const openedExternal = [];
  const openedDocs = [];
  const shownDocs = [];
  const statusMessages = [];
  let registeredProvider = null;

  const mockVscode = {
    Uri: {
      file: (p) => ({ scheme: 'file', fsPath: p, toString: () => `file://${p}` }),
      parse: (s) => ({ scheme: s.split(':')[0], raw: s, toString: () => s }),
    },
    Position: class Position {
      constructor(line, character) {
        this.line = line;
        this.character = character;
      }
    },
    Range: class Range {
      constructor(start, end) {
        this.start = start;
        this.end = end;
      }
    },
    env: {
      openExternal: async (uri) => {
        openedExternal.push(uri.toString());
        return true;
      },
    },
    workspace: {
      openTextDocument: async (uri) => {
        openedDocs.push(uri.toString());
        return { uri, lineCount: 100 };
      },
    },
    window: {
      registerTerminalLinkProvider: (provider) => {
        registeredProvider = provider;
        return { dispose() {} };
      },
      showTextDocument: async (doc, opts) => {
        shownDocs.push({ uri: doc.uri.toString(), line: opts?.selection?.start?.line });
        return {};
      },
      setStatusBarMessage: (msg) => {
        statusMessages.push(msg);
      },
    },
  };

  moduleLoader._load = function patchedLoad(request, parent, isMain) {
    if (request === 'vscode') {
      return mockVscode;
    }
    return originalLoad.call(this, request, parent, isMain);
  };

  const {
    parseJavaStackTraceLine,
    extractTerminalLinks,
    resolveWorkspaceSourcePath,
    registerKbTerminalLinkProvider,
  } = nodeRequire(bundleFile);

  // 1. Stack trace parsing (Java, Kotlin, <init>, module prefix)
  const st1 = parseJavaStackTraceLine('\tat com.demo.OrderService.process(OrderService.java:88)');
  assert.equal(st1?.fqn, 'com.demo.OrderService');
  assert.equal(st1?.fileName, 'OrderService.java');
  assert.equal(st1?.line, 88);

  const st2 = parseJavaStackTraceLine('    at app/demo.HelperKt.<init>(Helper.kt:15)');
  assert.equal(st2?.fqn, 'demo.HelperKt');
  assert.equal(st2?.fileName, 'Helper.kt');
  assert.equal(st2?.line, 15);

  assert.equal(parseJavaStackTraceLine('INFO Starting application on localhost:8080'), undefined);

  // 2. Terminal link extraction: stacktrace, bare local URLs, FQN, Logback abbreviated names, ignored file names
  const stackLinks = extractTerminalLinks('\tat com.demo.OrderService.process(OrderService.java:88)');
  assert.equal(stackLinks.length, 1);
  assert.equal(stackLinks[0].kind, 'stacktrace');
  assert.equal(stackLinks[0].line, 88);

  const logLinks = extractTerminalLinks(
    '2026-12-30 INFO c.e.s.OrderService - Listening at localhost:8080/api and 0.0.0.0:9090 (config: application.yml)'
  );
  assert.deepEqual(
    logLinks.map((l) => [l.kind, l.fqn ?? l.url]),
    [
      ['class', 'c.e.s.OrderService'],
      ['url', 'http://localhost:8080/api'],
      ['url', 'http://localhost:9090'],
    ]
  );

  // Already-schemed URL should not be duplicated by bare local regex
  const schemedLinks = extractTerminalLinks('Open http://localhost:8080/health now');
  assert.equal(schemedLinks.filter((l) => l.kind === 'url').length, 0);

  // 3. Workspace source resolution (Java + Kotlin *Kt + $Inner)
  const srcRoot = path.join(tempDir, 'src');
  const orderJava = path.join(srcRoot, 'com/demo/OrderService.java');
  const helperKt = path.join(srcRoot, 'com/demo/Helper.kt');
  fs.mkdirSync(path.dirname(orderJava), { recursive: true });
  fs.writeFileSync(orderJava, 'package com.demo; class OrderService {}');
  fs.writeFileSync(helperKt, 'package com.demo\nfun run() = 1');

  const workspaces = [
    {
      workspaceId: tempDir,
      projectRoot: tempDir,
      buildTool: 'maven',
      modules: [{ name: 'demo', rootDir: tempDir, sourceRoots: [srcRoot], testSourceRoots: [], resourceRoots: [], classpath: [], sourceJars: [] }],
    },
  ];
  assert.equal(
    resolveWorkspaceSourcePath(workspaces, 'com.demo.OrderService$Builder', 'OrderService.java')?.path,
    orderJava
  );
  assert.equal(resolveWorkspaceSourcePath(workspaces, 'com.demo.HelperKt')?.path, helperKt);

  // 4. TerminalLinkProvider end-to-end handling (URL, local file + line, remote kb-jar:// fallback)
  const subs = [];
  registerKbTerminalLinkProvider(
    { subscriptions: subs },
    {
      getWorkspaces: () => workspaces,
      resolveTypeLocation: async (fqn) =>
        fqn === 'org.springframework.boot.SpringApplication'
          ? { uri: 'kb-jar:///spring-boot.jar!/org/springframework/boot/SpringApplication.class' }
          : undefined,
    }
  );
  assert.ok(registeredProvider, 'TerminalLinkProvider must be registered');

  const urlLink = registeredProvider.provideTerminalLinks({ line: 'Server at 127.0.0.1:8080/docs' })[0];
  await registeredProvider.handleTerminalLink(urlLink);
  assert.deepEqual(openedExternal, ['http://127.0.0.1:8080/docs']);

  const localLink = registeredProvider.provideTerminalLinks({
    line: '\tat com.demo.OrderService.process(OrderService.java:42)',
  })[0];
  await registeredProvider.handleTerminalLink(localLink);
  assert.equal(shownDocs.at(-1)?.uri, `file://${orderJava}`);
  assert.equal(shownDocs.at(-1)?.line, 41);

  const remoteLink = registeredProvider.provideTerminalLinks({
    line: 'INFO org.springframework.boot.SpringApplication - Started',
  })[0];
  await registeredProvider.handleTerminalLink(remoteLink);
  assert.equal(
    shownDocs.at(-1)?.uri,
    'kb-jar:///spring-boot.jar!/org/springframework/boot/SpringApplication.class'
  );
  assert.equal(shownDocs.at(-1)?.line, 0);

  console.log('[PASS] consoleLinks: stacktrace, class/Logback FQN, localhost URL, and TerminalLinkProvider verified');
} finally {
  moduleLoader._load = originalLoad;
  fs.rmSync(tempDir, { recursive: true, force: true });
}

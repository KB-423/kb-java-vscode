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

  // 1. Stack trace parsing (Java, Kotlin, <init>, module prefix, Logback JAR hint)
  const st1 = parseJavaStackTraceLine('\tat com.demo.OrderService.process(OrderService.java:88)');
  assert.equal(st1?.fqn, 'com.demo.OrderService');
  assert.equal(st1?.fileName, 'OrderService.java');
  assert.equal(st1?.line, 88);
  assert.equal(st1?.jarFileName, undefined);

  const st2 = parseJavaStackTraceLine('    at app/demo.HelperKt.<init>(Helper.kt:15)');
  assert.equal(st2?.fqn, 'demo.HelperKt');
  assert.equal(st2?.fileName, 'Helper.kt');
  assert.equal(st2?.line, 15);

  const nettyLine =
    '        at io.netty.util.internal.ThreadExecutorMap$2.run(ThreadExecutorMap.java:74) ~[netty-common-4.1.123.Final.jar:4.1.123.Final]';
  const stNetty = parseJavaStackTraceLine(nettyLine);
  assert.equal(stNetty?.fqn, 'io.netty.util.internal.ThreadExecutorMap$2');
  assert.equal(stNetty?.fileName, 'ThreadExecutorMap.java');
  assert.equal(stNetty?.line, 74);
  assert.equal(stNetty?.jarFileName, 'netty-common-4.1.123.Final.jar');

  assert.equal(parseJavaStackTraceLine('INFO Starting application on localhost:8080'), undefined);

  // 2. Terminal link extraction: stacktrace (both FQN.method and File.java:line), JAR, bare local URLs, Logback abbreviated names
  const stackLinks = extractTerminalLinks('\tat com.demo.OrderService.process(OrderService.java:88)');
  assert.equal(stackLinks.length, 2);
  assert.deepEqual(
    stackLinks.map((l) => [l.kind, '\tat com.demo.OrderService.process(OrderService.java:88)'.slice(l.startIndex, l.startIndex + l.length), l.line]),
    [
      ['stacktrace', 'com.demo.OrderService.process', 88],
      ['stacktrace', 'OrderService.java:88', 88],
    ]
  );

  const nettyLinks = extractTerminalLinks(nettyLine);
  assert.deepEqual(
    nettyLinks.map((l) => [l.kind, nettyLine.slice(l.startIndex, l.startIndex + l.length), l.jarFileName, l.line]),
    [
      ['stacktrace', 'io.netty.util.internal.ThreadExecutorMap$2.run', 'netty-common-4.1.123.Final.jar', 74],
      ['stacktrace', 'ThreadExecutorMap.java:74', 'netty-common-4.1.123.Final.jar', 74],
      ['jar', 'netty-common-4.1.123.Final.jar:4.1.123.Final', 'netty-common-4.1.123.Final.jar', undefined],
    ]
  );

  // Standalone JAR filename should also be clickable while skipping absolute paths
  const standaloneJarLine = 'Loaded plugin-core-2.0.jar (not /opt/libs/other-1.0.jar)';
  const standaloneJarLinks = extractTerminalLinks(standaloneJarLine);
  assert.deepEqual(
    standaloneJarLinks.map((l) => [l.kind, l.jarFileName]),
    [['jar', 'plugin-core-2.0.jar']]
  );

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

  // 4. TerminalLinkProvider end-to-end handling (URL, local file + line, remote kb-jar:// with jarFileName hint, revealJar)
  const subs = [];
  const resolveCalls = [];
  const revealedJars = [];
  registerKbTerminalLinkProvider(
    { subscriptions: subs },
    {
      getWorkspaces: () => workspaces,
      resolveTypeLocation: async (fqn, fileName, jarFileName) => {
        resolveCalls.push({ fqn, fileName, jarFileName });
        if (fqn === 'org.springframework.boot.SpringApplication') {
          return { uri: 'kb-jar:///spring-boot.jar!/org/springframework/boot/SpringApplication.class' };
        }
        if (
          fqn === 'io.netty.util.internal.ThreadExecutorMap$2' &&
          jarFileName === 'netty-common-4.1.123.Final.jar'
        ) {
          return {
            uri: 'kb-jar:///netty-common-4.1.123.Final.jar!/io/netty/util/internal/ThreadExecutorMap.class',
          };
        }
        return undefined;
      },
      revealJar: async (jarFileName) => {
        revealedJars.push(jarFileName);
        return jarFileName === 'netty-common-4.1.123.Final.jar';
      },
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

  const nettyProvided = registeredProvider.provideTerminalLinks({ line: nettyLine });
  assert.equal(nettyProvided.length, 3);
  await registeredProvider.handleTerminalLink(nettyProvided[0]);
  assert.equal(
    shownDocs.at(-1)?.uri,
    'kb-jar:///netty-common-4.1.123.Final.jar!/io/netty/util/internal/ThreadExecutorMap.class'
  );
  assert.equal(shownDocs.at(-1)?.line, 73);
  assert.deepEqual(resolveCalls.at(-1), {
    fqn: 'io.netty.util.internal.ThreadExecutorMap$2',
    fileName: 'ThreadExecutorMap.java',
    jarFileName: 'netty-common-4.1.123.Final.jar',
  });

  await registeredProvider.handleTerminalLink(nettyProvided[2]);
  assert.deepEqual(revealedJars, ['netty-common-4.1.123.Final.jar']);

  // Missing JAR must report status bar message instead of throwing or silently succeeding
  const missingJarLink = registeredProvider.provideTerminalLinks({
    line: '        at com.missing.Foo.bar(Foo.java:10) ~[missing-1.0.jar:1.0]',
  })[2];
  await registeredProvider.handleTerminalLink(missingJarLink);
  assert.ok(statusMessages.some((m) => m.includes('missing-1.0.jar')));

  console.log(
    '[PASS] consoleLinks: stacktrace (FQN + File:line), Logback JAR hint/reveal, class/Logback FQN, localhost URL, and TerminalLinkProvider verified'
  );
} finally {
  moduleLoader._load = originalLoad;
  fs.rmSync(tempDir, { recursive: true, force: true });
}

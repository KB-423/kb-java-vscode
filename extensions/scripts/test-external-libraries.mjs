import { build } from 'esbuild';
import { createRequire } from 'node:module';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import zlib from 'node:zlib';
import { fileURLToPath } from 'node:url';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const extensionsRoot = path.resolve(scriptDir, '..');
const nodeRequire = createRequire(import.meta.url);
const moduleLoader = nodeRequire('node:module');
const originalLoad = moduleLoader._load;

function assert(cond, msg) {
  if (!cond) {
    throw new Error(`[EXTERNAL-LIBS TEST FAILED] ${msg}`);
  }
}

/**
 * Minimal valid JVM ClassFile header generator for testing class-kind classification.
 */
function buildMinimalClassBytes(accessFlags, superInternalName = 'java/lang/Object') {
  const thisName = Buffer.from('org/example/Test', 'utf8');
  const superName = Buffer.from(superInternalName, 'utf8');
  const parts = [];
  const header = Buffer.alloc(10);
  header.writeUInt32BE(0xcafebabe, 0);
  header.writeUInt16BE(0, 4);
  header.writeUInt16BE(61, 6); // Java 17
  header.writeUInt16BE(5, 8); // 4 entries: 1=Utf8(this), 2=Class(1), 3=Utf8(super), 4=Class(3)
  parts.push(header);

  const utf1 = Buffer.alloc(3 + thisName.length);
  utf1[0] = 1;
  utf1.writeUInt16BE(thisName.length, 1);
  thisName.copy(utf1, 3);
  parts.push(utf1);

  const cls2 = Buffer.alloc(3);
  cls2[0] = 7;
  cls2.writeUInt16BE(1, 1);
  parts.push(cls2);

  const utf3 = Buffer.alloc(3 + superName.length);
  utf3[0] = 1;
  utf3.writeUInt16BE(superName.length, 1);
  superName.copy(utf3, 3);
  parts.push(utf3);

  const cls4 = Buffer.alloc(3);
  cls4[0] = 7;
  cls4.writeUInt16BE(3, 1);
  parts.push(cls4);

  const tail = Buffer.alloc(6);
  tail.writeUInt16BE(accessFlags, 0);
  tail.writeUInt16BE(2, 2); // this_class
  tail.writeUInt16BE(4, 4); // super_class
  parts.push(tail);

  return Buffer.concat(parts);
}

/**
 * Minimal ZIP/JAR writer supporting both Stored (method 0) and Deflate (method 8).
 */
function buildZip(entries) {
  const localParts = [];
  const cdParts = [];
  let offset = 0;

  for (const { name, data, method = 0 } of entries) {
    const nameBuf = Buffer.from(name, 'utf8');
    const rawBuf = Buffer.isBuffer(data) ? data : Buffer.from(data, 'utf8');
    const compBuf = method === 8 ? zlib.deflateRawSync(rawBuf) : rawBuf;

    const lfh = Buffer.alloc(30);
    lfh.writeUInt32LE(0x04034b50, 0);
    lfh.writeUInt16LE(20, 4);
    lfh.writeUInt16LE(0x0800, 6); // UTF-8
    lfh.writeUInt16LE(method, 8);
    lfh.writeUInt32LE(0, 14); // crc ignored by reader
    lfh.writeUInt32LE(compBuf.length, 18);
    lfh.writeUInt32LE(rawBuf.length, 22);
    lfh.writeUInt16LE(nameBuf.length, 26);
    lfh.writeUInt16LE(0, 28);

    const cd = Buffer.alloc(46);
    cd.writeUInt32LE(0x02014b50, 0);
    cd.writeUInt16LE(20, 4);
    cd.writeUInt16LE(20, 6);
    cd.writeUInt16LE(0x0800, 8);
    cd.writeUInt16LE(method, 10);
    cd.writeUInt32LE(0, 16);
    cd.writeUInt32LE(compBuf.length, 20);
    cd.writeUInt32LE(rawBuf.length, 24);
    cd.writeUInt16LE(nameBuf.length, 28);
    cd.writeUInt16LE(0, 30);
    cd.writeUInt16LE(0, 32);
    cd.writeUInt16LE(0, 34);
    cd.writeUInt16LE(0, 36);
    cd.writeUInt32LE(0, 38);
    cd.writeUInt32LE(offset, 42);

    localParts.push(lfh, nameBuf, compBuf);
    cdParts.push(cd, nameBuf);
    offset += lfh.length + nameBuf.length + compBuf.length;
  }

  const cdBuf = Buffer.concat(cdParts);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(0, 4);
  eocd.writeUInt16LE(0, 6);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(cdBuf.length, 12);
  eocd.writeUInt32LE(offset, 16);
  eocd.writeUInt16LE(0, 20);

  return Buffer.concat([...localParts, cdBuf, eocd]);
}

async function run() {
  const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'kb-extlibs-test-'));
  const jarBundle = path.join(tempDir, 'jarArchive.cjs');
  const providerBundle = path.join(tempDir, 'externalLibrariesProvider.cjs');
  const javaProjectsBundle = path.join(tempDir, 'javaProjectsProvider.cjs');

  try {
    await Promise.all([
      build({
        entryPoints: [path.join(extensionsRoot, 'kb-java', 'src', 'jarArchive.ts')],
        outfile: jarBundle,
        bundle: true,
        format: 'cjs',
        platform: 'node',
        logLevel: 'silent',
      }),
      build({
        entryPoints: [path.join(extensionsRoot, 'kb-java', 'src', 'externalLibrariesProvider.ts')],
        outfile: providerBundle,
        bundle: true,
        format: 'cjs',
        platform: 'node',
        external: ['vscode'],
        logLevel: 'silent',
      }),
      build({
        entryPoints: [path.join(extensionsRoot, 'kb-java', 'src', 'javaProjectsProvider.ts')],
        outfile: javaProjectsBundle,
        bundle: true,
        format: 'cjs',
        platform: 'node',
        external: ['vscode'],
        logLevel: 'silent',
      }),
    ]);

    moduleLoader._load = function (request, parent, isMain) {
      if (request === 'vscode') {
        return {
          EventEmitter: class {
            constructor() {
              this.listeners = new Set();
              this.event = (l) => {
                this.listeners.add(l);
                return { dispose: () => this.listeners.delete(l) };
              };
            }
            fire(v) {
              for (const l of this.listeners) l(v);
            }
          },
          TreeItem: class {
            constructor(label, collapsibleState) {
              this.label = label;
              this.collapsibleState = collapsibleState;
            }
          },
          TreeItemCollapsibleState: { None: 0, Collapsed: 1, Expanded: 2 },
          ThemeIcon: class {
            constructor(id, color) {
              this.id = id;
              this.color = color;
            }
          },
          Uri: {
            file: (p) => ({ scheme: 'file', fsPath: p, path: p, toString: () => `file://${p}` }),
            from: (o) => ({
              scheme: o.scheme,
              authority: o.authority || '',
              path: o.path || '',
              toString: () => `${o.scheme}://${o.authority || ''}${o.path || ''}`,
            }),
          },
        };
      }
      return originalLoad.call(this, request, parent, isMain);
    };

    const { listArchiveEntries, readArchiveEntryText, classifyClassBytes, classifyArchiveClassesBatch, clearArchiveCache } = nodeRequire(jarBundle);
    const { ExternalLibrariesTreeProvider, parseVirtualJarUri } = nodeRequire(providerBundle);

    const jarA = path.join(tempDir, 'demo-core-1.0.0.jar');
    const jarB = path.join(tempDir, 'only-b-2.0.0.jar');
    const classesDir = path.join(tempDir, 'target', 'classes');
    fs.mkdirSync(classesDir, { recursive: true });

    const classBytes = buildMinimalClassBytes(0x0021); // public class
    const abstractBytes = buildMinimalClassBytes(0x0421); // public abstract class
    const interfaceBytes = buildMinimalClassBytes(0x0601); // public interface
    const enumBytes = buildMinimalClassBytes(0x4031, 'java/lang/Enum'); // public final enum
    const annotationBytes = buildMinimalClassBytes(0x2601); // public @interface
    const recordBytes = buildMinimalClassBytes(0x0031, 'java/lang/Record'); // public final record

    assert(classifyClassBytes(classBytes) === 'class', 'Expected class');
    assert(classifyClassBytes(abstractBytes) === 'abstractClass', 'Expected abstractClass');
    assert(classifyClassBytes(interfaceBytes) === 'interface', 'Expected interface');
    assert(classifyClassBytes(enumBytes) === 'enum', 'Expected enum');
    assert(classifyClassBytes(annotationBytes) === 'annotation', 'Expected annotation');
    assert(classifyClassBytes(recordBytes) === 'record', 'Expected record');

    fs.writeFileSync(
      jarA,
      buildZip([
        { name: 'META-INF/MANIFEST.MF', data: 'Manifest-Version: 1.0\r\nImplementation-Title: demo\r\n', method: 0 },
        { name: 'config/app.yml', data: 'server:\n  port: 8080\n', method: 8 },
        { name: 'org/example/core/Service.class', data: classBytes, method: 0 },
        { name: 'org/example/core/Service$Inner.class', data: classBytes, method: 8 },
        { name: 'org/example/core/BaseService.class', data: abstractBytes, method: 8 },
        { name: 'org/example/core/Api.class', data: interfaceBytes, method: 8 },
        { name: 'org/example/core/Status.class', data: enumBytes, method: 8 },
        { name: 'org/example/core/MyAnno.class', data: annotationBytes, method: 8 },
        { name: 'org/example/core/UserDto.class', data: recordBytes, method: 8 },
        { name: 'org/example/core/StandaloneKt.class', data: classBytes, method: 8 },
      ])
    );

    fs.writeFileSync(
      jarB,
      buildZip([
        { name: 'com/b/Helper.class', data: classBytes, method: 0 },
      ])
    );

    // 1. Archive reader tests (Stored + Deflate + binary guard)
    const entries = listArchiveEntries(jarA);
    assert(entries.length === 10, `Expected 10 entries in jarA, got ${entries.length}`);
    const manifest = readArchiveEntryText(jarA, 'META-INF/MANIFEST.MF');
    assert(manifest.includes('Manifest-Version: 1.0'), `Unexpected manifest: ${manifest}`);
    const yml = readArchiveEntryText(jarA, 'config/app.yml');
    assert(yml.includes('port: 8080'), `Unexpected deflated yaml: ${yml}`);
    const bin = readArchiveEntryText(jarA, 'org/example/core/Service.class');
    assert(bin.startsWith('// Binary or large file'), `Expected binary guard for .class, got: ${bin}`);

    // 2. URI parser tests
    const p1 = parseVirtualJarUri({ scheme: 'kb-jar', authority: 'jrt', path: '/java.base/java/lang/String.class' });
    assert(p1?.kind === 'jrt' && p1.moduleName === 'java.base' && p1.entryPath === 'java/lang/String.class', `Bad jrt parse: ${JSON.stringify(p1)}`);
    const p2 = parseVirtualJarUri({ scheme: 'kb-jar', authority: '', path: '/jrt/java.base/java/util/List.class' });
    assert(p2?.kind === 'jrt' && p2.moduleName === 'java.base' && p2.entryPath === 'java/util/List.class', `Bad /jrt/ parse: ${JSON.stringify(p2)}`);
    const p3 = parseVirtualJarUri({ scheme: 'kb-kt-jar', authority: '', path: `${jarA}!/org/example/core/Service.class` });
    assert(p3?.kind === 'jar' && p3.jarPath === jarA && p3.entryPath === 'org/example/core/Service.class', `Bad jar parse: ${JSON.stringify(p3)}`);

    // 3. Tree provider tests (single & multi-project + compaction + inner-class hiding + reveal)
    const wsA = {
      workspaceId: 'ws-a',
      projectRoot: path.join(tempDir, 'project-a'),
      buildTool: 'maven',
      modules: [
        {
          name: 'app-a',
          rootDir: path.join(tempDir, 'project-a'),
          sourceRoots: [],
          testSourceRoots: [],
          resourceRoots: [],
          classpath: [jarA, classesDir], // classesDir must be skipped
          sourceJars: [],
          dependencies: [
            {
              groupId: 'org.example',
              artifactId: 'demo-core',
              version: '1.0.0',
              scope: 'compile',
              jarPath: jarA,
              children: [
                {
                  groupId: 'org.example',
                  artifactId: 'demo-core',
                  version: '1.0.0',
                  scope: 'compile',
                  jarPath: jarA, // duplicate must dedupe
                },
              ],
            },
          ],
        },
      ],
    };

    const wsB = {
      workspaceId: 'ws-b',
      projectRoot: path.join(tempDir, 'project-b'),
      buildTool: 'gradle',
      modules: [
        {
          name: 'app-b',
          rootDir: path.join(tempDir, 'project-b'),
          sourceRoots: [],
          testSourceRoots: [],
          resourceRoots: [],
          classpath: [jarB],
          sourceJars: [],
          dependencies: [],
        },
      ],
    };

    const provider = new ExternalLibrariesTreeProvider(
      path.join(extensionsRoot, 'kb-java'),
      async ({ module, classify }) => {
        if (!module) {
          return { jdkVersion: '21', javaHome: '', modules: ['java.base', 'java.logging'] };
        }
        if (classify) {
          const classKinds = {};
          for (const e of classify) {
            classKinds[e] = e.endsWith('Runnable.class') ? 'interface' : 'class';
          }
          return { jdkVersion: '21', javaHome: '', module, classKinds };
        }
        return {
          jdkVersion: '21',
          javaHome: '',
          module,
          entries: module === 'java.base' ? ['java/lang/String.class', 'java/lang/Runnable.class'] : [],
        };
      }
    );

    provider.setWorkspaces([wsA, wsB]);
    assert(provider.getViewDescription().includes('project-a (auto) · 1 libs'), `Unexpected desc: ${provider.getViewDescription()}`);

    const roots = await provider.getChildren();
    assert(roots.length === 2, `Expected JDK + 1 JAR for wsA, got ${roots.length}`);
    assert(roots[0].kind === 'jdk', 'First root must be JDK');
    assert(roots[1].kind === 'jar' && roots[1].label === 'org.example:demo-core:1.0.0', `Unexpected JAR node: ${roots[1].label}`);

    // Expand jarA -> compacted package org.example.core, uncompacted META-INF & config
    const jarChildren = await provider.getChildren(roots[1]);
    const labels = jarChildren.map((c) => c.label);
    assert(labels.includes('META-INF') && labels.includes('config') && labels.includes('org.example.core'), `Unexpected jarChildren labels: ${labels}`);
    const pkgNode = jarChildren.find((c) => c.label === 'org.example.core');
    assert(pkgNode.isPackage === true, 'org.example.core must be marked isPackage=true');
    const metaNode = jarChildren.find((c) => c.label === 'META-INF');
    assert(metaNode.isPackage === false, 'META-INF must not be marked isPackage=true');

    // Verify inner class Service$Inner.class is hidden while all 6 class kinds get distinct IDEA icons
    const pkgChildren = await provider.getChildren(pkgNode);
    const pkgFiles = pkgChildren.map((c) => c.label);
    assert(pkgFiles.includes('Service') && pkgFiles.includes('StandaloneKt'), `Missing classes in pkg: ${pkgFiles}`);
    assert(!pkgFiles.includes('Service$Inner'), `Service$Inner should be hidden when Service exists: ${pkgFiles}`);

    const iconFor = (label) => {
      const node = pkgChildren.find((c) => c.label === label);
      const item = provider.getTreeItem(node);
      return path.basename(item.iconPath.dark.fsPath);
    };
    assert(iconFor('Service') === 'class.svg', `Expected class.svg for Service, got ${iconFor('Service')}`);
    assert(iconFor('BaseService') === 'classAbstract.svg', `Expected classAbstract.svg, got ${iconFor('BaseService')}`);
    assert(iconFor('Api') === 'interface.svg', `Expected interface.svg, got ${iconFor('Api')}`);
    assert(iconFor('Status') === 'enum.svg', `Expected enum.svg, got ${iconFor('Status')}`);
    assert(iconFor('MyAnno') === 'annotation.svg', `Expected annotation.svg, got ${iconFor('MyAnno')}`);
    assert(iconFor('UserDto') === 'record.svg', `Expected record.svg, got ${iconFor('UserDto')}`);

    // Auto-follow editor switch to project-b
    provider.handleActiveEditorChanged({ scheme: 'file', fsPath: path.join(wsB.projectRoot, 'src/Main.java') });
    assert(provider.getViewDescription().includes('project-b (auto) · 1 libs'), `Auto-follow failed: ${provider.getViewDescription()}`);

    // All-projects merge mode
    provider.setSelectionMode('all');
    const mergedRoots = await provider.getChildren();
    assert(mergedRoots.length === 3, `Expected JDK + 2 JARs in all mode, got ${mergedRoots.length}`);

    // Switch back to ws-a and verify reveal target for inner class, resource, kb-kt-jar, and JRT
    provider.setSelectionMode('ws-a');
    const revealInner = await provider.resolveRevealTarget({
      scheme: 'kb-jar',
      authority: '',
      path: `${jarA}!/org/example/core/Service$Inner.class`,
    });
    assert(revealInner?.node.label === 'Service', `Inner class should reveal outer Service, got ${revealInner?.node?.label}`);
    assert(provider.getParent(revealInner.node)?.label === 'org.example.core', 'getParent chain broken for Service');
    assert(provider.getParent(provider.getParent(revealInner.node))?.kind === 'jar', 'getParent chain should reach jar node');

    const revealManifest = await provider.resolveRevealTarget({
      scheme: 'kb-jar',
      authority: '',
      path: `${jarA}!/META-INF/MANIFEST.MF`,
    });
    assert(revealManifest?.node.label === 'MANIFEST.MF', `Failed to reveal MANIFEST.MF: ${revealManifest?.node?.label}`);

    const revealJrt = await provider.resolveRevealTarget({
      scheme: 'kb-jar',
      authority: 'jrt',
      path: '/java.base/java/lang/Runnable.class',
    });
    assert(revealJrt?.node.label === 'Runnable', `Failed to reveal JDK Runnable: ${revealJrt?.node?.label}`);
    assert(path.basename(provider.getTreeItem(revealJrt.node).iconPath.dark.fsPath) === 'interface.svg', 'JDK Runnable must use interface.svg');
    assert(provider.getParent(provider.getParent(revealJrt.node))?.moduleName === 'java.base', 'JDK getParent chain broken');

    // Cross-project auto-switch during reveal
    const revealB = await provider.resolveRevealTarget({
      scheme: 'kb-kt-jar',
      authority: '',
      path: `${jarB}!/com/b/Helper.class`,
    });
    assert(revealB?.switchedWorkspace?.workspaceId === 'ws-b', 'Expected reveal to switch to ws-b');
    assert(revealB?.node.label === 'Helper', `Failed to reveal Helper in ws-b: ${revealB?.node?.label}`);

    clearArchiveCache();

    // 4. Java Projects tree provider + Java/Kotlin source icon classification
    const {
      JavaProjectsTreeProvider,
      classifyJavaSource,
      classifyKotlinSource,
    } = nodeRequire(javaProjectsBundle);

    assert(classifyJavaSource('package a; public class Foo {}', 'Foo') === 'class', 'Java class');
    assert(classifyJavaSource('package a; public abstract class Base {}', 'Base') === 'abstractClass', 'Java abstract class');
    assert(classifyJavaSource('package a; /* class Fake */ public interface Api {}', 'Api') === 'interface', 'Java interface');
    assert(classifyJavaSource('package a; public enum Color { RED }', 'Color') === 'enum', 'Java enum');
    assert(classifyJavaSource('package a; public @interface MyTag {}', 'MyTag') === 'annotation', 'Java annotation');
    assert(classifyJavaSource('package a; public record Point(int x) {}', 'Point') === 'record', 'Java record');

    assert(classifyKotlinSource('package a\ndata class User(val id: Int)', 'User') === 'classKotlin', 'Kotlin data class');
    assert(classifyKotlinSource('package a\nsealed class Result', 'Result') === 'abstractClassKotlin', 'Kotlin sealed class');
    assert(classifyKotlinSource('package a\nfun interface Callback { fun call() }', 'Callback') === 'interfaceKotlin', 'Kotlin fun interface');
    assert(classifyKotlinSource('package a\nenum class Mode { A, B }', 'Mode') === 'enumKotlin', 'Kotlin enum');
    assert(classifyKotlinSource('package a\nannotation class Route', 'Route') === 'annotationKotlin', 'Kotlin annotation');
    assert(classifyKotlinSource('package a\nobject Registry', 'Registry') === 'objectKotlin', 'Kotlin object');
    assert(classifyKotlinSource('package a\nfun helper() = 1', 'Helpers') === 'kotlin', 'Kotlin top-level fun file');

    const srcRoot = path.join(tempDir, 'src-proj', 'src', 'main', 'java');
    const pkgDir = path.join(srcRoot, 'com', 'demo', 'app');
    fs.mkdirSync(pkgDir, { recursive: true });
    const javaIfaceFile = path.join(pkgDir, 'Service.java');
    const ktObjFile = path.join(pkgDir, 'AppConfig.kt');
    fs.writeFileSync(javaIfaceFile, 'package com.demo.app;\npublic interface Service {}\n');
    fs.writeFileSync(ktObjFile, 'package com.demo.app\nobject AppConfig {}\n');

    const jpProvider = new JavaProjectsTreeProvider(path.join(extensionsRoot, 'kb-java'));
    jpProvider.setWorkspaces([
      {
        workspaceId: 'ws-src',
        projectRoot: path.join(tempDir, 'src-proj'),
        buildTool: 'gradle',
        modules: [
          {
            name: 'src-proj',
            rootDir: path.join(tempDir, 'src-proj'),
            sourceRoots: [srcRoot],
            testSourceRoots: [],
            resourceRoots: [],
            classpath: [],
            sourceJars: [],
          },
        ],
      },
    ]);
    const jpMods = await jpProvider.getChildren();
    assert(jpMods.length === 1 && jpMods[0].kind === 'module', 'Expected 1 module in Java Projects');
    const jpRoots = await jpProvider.getChildren(jpMods[0]);
    assert(jpRoots.length === 1 && jpRoots[0].label === 'src/main/java', `Unexpected root: ${jpRoots[0]?.label}`);
    const jpPkgs = await jpProvider.getChildren(jpRoots[0]);
    assert(jpPkgs.length === 1 && jpPkgs[0].label === 'com.demo.app', `Expected compacted pkg com.demo.app, got ${jpPkgs[0]?.label}`);
    const jpFiles = await jpProvider.getChildren(jpPkgs[0]);
    const svcNode = jpFiles.find((f) => f.label === 'Service.java');
    const cfgNode = jpFiles.find((f) => f.label === 'AppConfig.kt');
    assert(path.basename(jpProvider.getTreeItem(svcNode).iconPath.dark.fsPath) === 'interface.svg', 'Service.java must use interface.svg');
    assert(path.basename(jpProvider.getTreeItem(cfgNode).iconPath.dark.fsPath) === 'objectKotlin.svg', 'AppConfig.kt must use objectKotlin.svg');
    const revealed = jpProvider.resolveRevealTarget({ scheme: 'file', fsPath: ktObjFile });
    assert(revealed?.label === 'AppConfig.kt' && jpProvider.getParent(revealed)?.label === 'com.demo.app', 'Java Projects reveal failed');

    // Regression: parseVirtualJarUri must not double-decode literal %20 in already-decoded Uri.path
    const literalPercentUri = { scheme: 'kb-jar', authority: '', path: '/tmp/dir%20literal/demo.jar!/a/B.class' };
    const parsedLiteral = parseVirtualJarUri(literalPercentUri);
    assert(
      parsedLiteral?.kind === 'jar' && parsedLiteral.jarPath === '/tmp/dir%20literal/demo.jar',
      `parseVirtualJarUri double-decoded path: ${parsedLiteral?.jarPath}`
    );

    // Regression: corrupted ZIP with out-of-bounds Central Directory must throw safely without huge allocation
    const badZipPath = path.join(tempDir, 'corrupt-cd.jar');
    const badEocd = Buffer.alloc(22);
    badEocd.writeUInt32LE(0x06054b50, 0);
    badEocd.writeUInt16LE(1, 10);
    badEocd.writeUInt32LE(0x7fffffff, 12); // absurd cdSize > fileSize
    badEocd.writeUInt32LE(0, 16);
    fs.writeFileSync(badZipPath, badEocd);
    let badZipRejected = false;
    try {
      listArchiveEntries(badZipPath);
    } catch (err) {
      badZipRejected = String(err.message || err).includes('Invalid Central Directory bounds');
    }
    assert(badZipRejected, 'Corrupted ZIP with out-of-bounds cdSize must be rejected');

    // Regression: async single-FD batch classifier matches sync results
    const batchKinds = await classifyArchiveClassesBatch(jarA, [
      'org/example/core/Service.class',
      'org/example/core/MyInterface.class',
    ]);
    assert(batchKinds.get('org/example/core/Service.class') === 'class',
      `Expected class from batch classifier, got ${batchKinds.get('org/example/core/Service.class')}`);

    console.log('[PASS] External Libraries & Java Projects: ZIP reader, compaction, class/Kotlin icons, multi-project switching, and reveal chains verified');
  } finally {
    moduleLoader._load = originalLoad;
    fs.rmSync(tempDir, { recursive: true, force: true });
  }
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});

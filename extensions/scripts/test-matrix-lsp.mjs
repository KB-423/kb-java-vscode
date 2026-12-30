import { spawn } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const extensionsRoot = path.resolve(scriptDir, '..');
const repoRoot = path.resolve(extensionsRoot, '..');
const serverRoot = path.join(repoRoot, 'server');
const fixturesRoot = path.join(repoRoot, 'test-fixtures');
const specsDir = path.join(fixturesRoot, 'specs');

function detectLanguageId(filePath) {
  if (filePath.endsWith('.kt') || filePath.endsWith('.kts')) {
    return 'kotlin';
  }
  return 'java';
}

function assert(cond, msg) {
  if (!cond) {
    throw new Error(`[MATRIX ASSERTION FAILED] ${msg}`);
  }
}

function findPosInLine(text, anchor, token) {
  const lines = text.split('\n');
  for (let i = 0; i < lines.length; i++) {
    if (lines[i].includes(anchor)) {
      const idx = lines[i].indexOf(token);
      if (idx >= 0) {
        return { line: i, character: idx + 1 };
      }
    }
  }
  throw new Error(`Could not find token '${token}' in line containing '${anchor}'`);
}

function findLineIndex(text, anchor) {
  const lines = text.split('\n');
  for (let i = 0; i < lines.length; i++) {
    if (lines[i].includes(anchor)) {
      return i;
    }
  }
  throw new Error(`Could not find line containing '${anchor}'`);
}

function applyTextEdits(text, edits) {
  if (!edits || edits.length === 0) return text;
  const lines = text.split('\n');
  const offsetOf = (pos) => {
    let off = 0;
    for (let i = 0; i < pos.line && i < lines.length; i++) {
      off += lines[i].length + 1;
    }
    return off + pos.character;
  };
  const sorted = [...edits].sort((a, b) => {
    const d = offsetOf(b.range.start) - offsetOf(a.range.start);
    return d !== 0 ? d : offsetOf(b.range.end) - offsetOf(a.range.end);
  });
  let out = text;
  for (const e of sorted) {
    out = out.slice(0, offsetOf(e.range.start)) + e.newText + out.slice(offsetOf(e.range.end));
  }
  return out;
}

class StdioLspClient {
  constructor(proc) {
    this.proc = proc;
    this.nextId = 1;
    this.pending = new Map();
    this.buffer = Buffer.alloc(0);
    this.diagnostics = new Map();
    this.diagWaiters = new Map();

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
        throw new Error(`Invalid LSP stdout frame: ${header}`);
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
        const uri = msg.params.uri;
        const diags = msg.params.diagnostics ?? [];
        this.diagnostics.set(uri, diags);
        const waiters = this.diagWaiters.get(uri);
        if (waiters) {
          this.diagWaiters.delete(uri);
          for (const w of waiters) w(diags);
        }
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

  waitForDiagnostics(uri, timeoutMs = 15000) {
    if (this.diagnostics.has(uri)) {
      return Promise.resolve(this.diagnostics.get(uri));
    }
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        reject(new Error(`Timed out waiting for publishDiagnostics: ${uri}`));
      }, timeoutMs);
      const list = this.diagWaiters.get(uri) ?? [];
      list.push((diags) => {
        clearTimeout(timer);
        resolve(diags);
      });
      this.diagWaiters.set(uri, list);
    });
  }
}

function spawnJvmServer() {
  const jvmLibDir = process.env.KB_JVM_SERVER_LIB_DIR
    || path.join(serverRoot, 'kb-jvm-server', 'build', 'install', 'kb-jvm-server', 'lib');
  assert(fs.existsSync(jvmLibDir), `Missing kb-jvm-server lib dir: ${jvmLibDir}. Run ./gradlew :kb-jvm-server:installDist`);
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
  return spawn('java', [...opens, '-cp', path.join(jvmLibDir, '*'), 'dev.kblang.jvm.Main', '--stdio'], {
    stdio: ['pipe', 'pipe', 'pipe'],
  });
}

async function runSpec(specPath) {
  const spec = JSON.parse(fs.readFileSync(specPath, 'utf8'));
  const fixtureDir = path.join(fixturesRoot, spec.fixtureDir);
  assert(fs.existsSync(fixtureDir), `Missing fixture dir: ${fixtureDir}`);

  const proc = spawnJvmServer();
  let stderrLog = '';
  proc.stderr.on('data', (d) => {
    stderrLog += d.toString('utf8');
  });
  const client = new StdioLspClient(proc);
  const failures = [];

  const check = (label, fn) => {
    try {
      fn();
    } catch (err) {
      failures.push(`${label}: ${err.message}`);
    }
  };

  try {
    await client.request('initialize', {
      processId: process.pid,
      rootUri: pathToFileURL(fixtureDir).toString(),
      capabilities: {},
    });
    client.notify('initialized', {});

    if (spec.mode !== 'standalone' && Array.isArray(spec.modules)) {
      const modules = spec.modules.map((m) => {
        const modRoot = path.resolve(fixtureDir, m.rootRel);
        return {
          name: m.name,
          rootDir: modRoot,
          groupId: 'demo.matrix',
          sourceRoots: (m.sourceRoots ?? []).map((r) => path.resolve(modRoot, r)),
          testSourceRoots: (m.testSourceRoots ?? []).map((r) => path.resolve(modRoot, r)),
          generatedSourceRoots: (m.generatedSourceRoots ?? []).map((r) => path.resolve(modRoot, r)),
          resourceRoots: [],
          classpath: [],
          testClasspath: [],
          languages: m.languages ?? ['java'],
          targetJavaVersion: m.targetJavaVersion,
          sourceJavaVersion: m.sourceJavaVersion,
          enablePreview: Boolean(m.enablePreview),
          kotlinLanguageVersion: m.kotlinLanguageVersion,
          kotlinJvmTarget: m.kotlinJvmTarget,
          dependencies: (m.dependsOn ?? []).map((depName) => ({
            groupId: 'project',
            artifactId: depName,
            version: '1.0.0',
            scope: 'compile',
          })),
        };
      });
      client.notify('kb/updateWorkspace', {
        workspaceId: fixtureDir,
        projectRoot: fixtureDir,
        buildTool: spec.buildTool ?? 'maven',
        targetJavaVersion: spec.javaRelease,
        modules,
      });
    }

    const openFile = async (relPath, overrideContent = null) => {
      const abs = path.join(fixtureDir, relPath);
      const text = overrideContent ?? fs.readFileSync(abs, 'utf8');
      const uri = pathToFileURL(abs).toString();
      client.diagnostics.delete(uri);
      client.notify('textDocument/didOpen', {
        textDocument: { uri, languageId: detectLanguageId(relPath), version: 1, text },
      });
      const diags = await client.waitForDiagnostics(uri);
      return { abs, uri, text, diags };
    };

    const opened = new Map();
    for (const rel of spec.validFiles ?? []) {
      const res = await openFile(rel);
      opened.set(rel, res);
      const errors = res.diags.filter((d) => d.severity === 1);
      check(`D1 valid ${rel}`, () => {
        assert(errors.length === 0, `Expected 0 errors, got ${errors.length}: ${JSON.stringify(errors)}`);
      });
    }

    for (const bf of spec.brokenFiles ?? []) {
      const res = await openFile(bf.file);
      const errors = res.diags.filter((d) => d.severity === 1);
      check(`D2 broken ${bf.file}`, () => {
        assert(errors.length >= (bf.minErrors ?? 1), `Expected >=${bf.minErrors ?? 1} errors, got ${errors.length}`);
      });
      client.notify('textDocument/didClose', { textDocument: { uri: res.uri } });
    }

    for (const h of spec.hover ?? []) {
      const doc = opened.get(h.file) ?? (await openFile(h.file));
      const pos = findPosInLine(doc.text, h.anchor, h.token);
      const hover = await client.request('textDocument/hover', {
        textDocument: { uri: doc.uri },
        position: pos,
      });
      const val = typeof hover?.contents === 'string'
        ? hover.contents
        : hover?.contents?.value ?? JSON.stringify(hover?.contents ?? '');
      check(`R1 hover ${h.file}:${h.token}`, () => {
        assert(val.includes(h.contains), `Expected hover to contain '${h.contains}', got: ${val}`);
      });
    }

    for (const def of spec.definition ?? []) {
      const doc = opened.get(def.file) ?? (await openFile(def.file));
      const pos = findPosInLine(doc.text, def.anchor, def.token);
      const res = await client.request('textDocument/definition', {
        textDocument: { uri: doc.uri },
        position: pos,
      });
      const list = Array.isArray(res) ? res : res ? [res] : [];
      const uris = list.map((item) => item.targetUri ?? item.uri ?? '');
      check(`N1 definition ${def.file}:${def.token}`, () => {
        assert(
          uris.some((u) => u.includes(def.targetFileContains)),
          `Expected target URI containing '${def.targetFileContains}', got: ${JSON.stringify(uris)}`
        );
      });
    }

    for (const td of spec.typeDefinition ?? []) {
      const doc = opened.get(td.file) ?? (await openFile(td.file));
      const pos = findPosInLine(doc.text, td.anchor, td.token);
      const res = await client.request('textDocument/typeDefinition', {
        textDocument: { uri: doc.uri },
        position: pos,
      });
      const list = Array.isArray(res) ? res : res ? [res] : [];
      const uris = list.map((item) => item.targetUri ?? item.uri ?? '');
      check(`N3 typeDefinition ${td.file}:${td.token}`, () => {
        assert(
          uris.some((u) => u.includes(td.targetFileContains)),
          `Expected typeDefinition containing '${td.targetFileContains}', got: ${JSON.stringify(uris)}`
        );
      });
    }

    for (const impl of spec.implementation ?? []) {
      const doc = opened.get(impl.file) ?? (await openFile(impl.file));
      const pos = findPosInLine(doc.text, impl.anchor, impl.token);
      const res = await client.request('textDocument/implementation', {
        textDocument: { uri: doc.uri },
        position: pos,
      });
      const list = Array.isArray(res) ? res : res ? [res] : [];
      check(`N3 implementation ${impl.file}:${impl.token}`, () => {
        assert(
          list.length >= (impl.minTargets ?? 1),
          `Expected >=${impl.minTargets ?? 1} implementations, got ${list.length}: ${JSON.stringify(list)}`
        );
      });
    }

    if (spec.inlayHints) {
      const ih = spec.inlayHints;
      const doc = opened.get(ih.file) ?? (await openFile(ih.file));
      const fullRange = {
        start: { line: 0, character: 0 },
        end: { line: doc.text.split('\n').length + 1, character: 0 },
      };
      const litHints = await client.request('textDocument/inlayHint', {
        textDocument: { uri: doc.uri },
        range: fullRange,
      });
      for (const exp of ih.literals ?? []) {
        const lineIdx = findLineIndex(doc.text, exp.anchor);
        const labels = (litHints ?? [])
          .filter((x) => x.position?.line === lineIdx && x.kind === 2)
          .map((x) => (typeof x.label === 'string' ? x.label : ''));
        check(`R3 inlayHints(literals) ${ih.file}@L${lineIdx}`, () => {
          for (const want of exp.expected) {
            assert(labels.includes(want), `Expected '${want}' in ${JSON.stringify(labels)}`);
          }
        });
      }
      if (ih.expectEmpty) {
        check(`R3 inlayHints(empty) ${ih.file}`, () => {
          assert((litHints ?? []).length === 0, `Expected 0 inlay hints, got ${JSON.stringify(litHints)}`);
        });
      }
      if (ih.none?.expectZeroParameterHints) {
        client.notify('workspace/didChangeConfiguration', {
          settings: { kb: { java: { inlayHints: { parameterNames: 'none' } } } },
        });
        const noneHints = await client.request('textDocument/inlayHint', {
          textDocument: { uri: doc.uri },
          range: fullRange,
        });
        const paramHints = (noneHints ?? []).filter((x) => x.kind === 2);
        check(`R4 inlayHints(none) ${ih.file}`, () => {
          assert(paramHints.length === 0, `Expected 0 param hints in none mode, got ${JSON.stringify(paramHints)}`);
        });
        client.notify('workspace/didChangeConfiguration', {
          settings: { kb: { java: { inlayHints: { parameterNames: 'literals' } } } },
        });
      }
    }

    for (const cl of spec.codeLens ?? []) {
      const doc = opened.get(cl.file) ?? (await openFile(cl.file));
      const lenses = await client.request('textDocument/codeLens', {
        textDocument: { uri: doc.uri },
      });
      const cmds = (lenses ?? []).map((l) => l.command?.command).filter(Boolean);
      check(`X1 codeLens ${cl.file}`, () => {
        for (const want of cl.mustIncludeCommands ?? []) {
          assert(cmds.includes(want), `Expected CodeLens command '${want}', got: ${JSON.stringify(cmds)}`);
        }
      });
    }

    for (const rel of spec.semanticTokens ?? []) {
      const doc = opened.get(rel) ?? (await openFile(rel));
      const tok = await client.request('textDocument/semanticTokens/full', {
        textDocument: { uri: doc.uri },
      });
      check(`R5 semanticTokens ${rel}`, () => {
        assert(Array.isArray(tok?.data) && tok.data.length > 0 && tok.data.length % 5 === 0,
          `Invalid semanticTokens data length: ${tok?.data?.length}`);
      });
    }

    for (const rel of spec.formatting ?? []) {
      const doc = opened.get(rel) ?? (await openFile(rel));
      const edits1 = await client.request('textDocument/formatting', {
        textDocument: { uri: doc.uri },
        options: { tabSize: 4, insertSpaces: true },
      });
      const formatted1 = applyTextEdits(doc.text, edits1);
      if (formatted1 !== doc.text) {
        client.notify('textDocument/didChange', {
          textDocument: { uri: doc.uri, version: 2 },
          contentChanges: [{ text: formatted1 }],
        });
        const edits2 = await client.request('textDocument/formatting', {
          textDocument: { uri: doc.uri },
          options: { tabSize: 4, insertSpaces: true },
        });
        check(`E4 formatting idempotent ${rel}`, () => {
          assert(!edits2 || edits2.length === 0, `Formatting not idempotent, 2nd pass edits: ${JSON.stringify(edits2)}`);
        });
        // restore original in-memory
        client.notify('textDocument/didChange', {
          textDocument: { uri: doc.uri, version: 3 },
          contentChanges: [{ text: doc.text }],
        });
      }
    }

    for (const oi of spec.organizeImportsPreserves ?? []) {
      const doc = opened.get(oi.file) ?? (await openFile(oi.file));
      const actions = await client.request('textDocument/codeAction', {
        textDocument: { uri: doc.uri },
        range: { start: { line: 0, character: 0 }, end: { line: 1, character: 0 } },
        context: { diagnostics: [], only: ['source.organizeImports'] },
      });
      const org = (actions ?? []).find((a) => a.kind === 'source.organizeImports');
      check(`E3 organizeImports ${oi.file}`, () => {
        if (org?.edit?.changes?.[doc.uri]) {
          const updated = applyTextEdits(doc.text, org.edit.changes[doc.uri]);
          assert(updated.includes(oi.mustKeep), `Organize Imports dropped '${oi.mustKeep}':\n${updated}`);
        }
      });
    }

    for (const bo of spec.brokenOverlays ?? []) {
      const doc = opened.get(bo.file) ?? (await openFile(bo.file));
      client.diagnostics.delete(doc.uri);
      client.notify('textDocument/didChange', {
        textDocument: { uri: doc.uri, version: 99 },
        contentChanges: [{ text: bo.content }],
      });
      const diags = await client.waitForDiagnostics(doc.uri);
      const errors = diags.filter((d) => d.severity === 1);
      check(`D2 brokenOverlay ${bo.file}`, () => {
        assert(errors.length >= (bo.minErrors ?? 1), `Expected >=${bo.minErrors ?? 1} errors, got ${errors.length}`);
      });
    }

    await client.request('shutdown', null);
    client.notify('exit', null);
  } finally {
    proc.kill();
  }

  if (failures.length > 0) {
    console.error(`[FAIL] ${spec.name} (${failures.length} failure(s)):`);
    for (const f of failures) console.error(`  - ${f}`);
    if (stderrLog.trim()) {
      console.error(`  [stderr tail]\n${stderrLog.split('\n').slice(-12).join('\n')}`);
    }
    return false;
  }
  console.log(`[PASS] ${spec.name}`);
  return true;
}

async function main() {
  const specFiles = fs
    .readdirSync(specsDir)
    .filter((f) => f.endsWith('.spec.json'))
    .sort((a, b) => a.localeCompare(b, undefined, { numeric: true }));
  assert(specFiles.length > 0, `No spec files found in ${specsDir}`);

  let allPassed = true;
  for (const file of specFiles) {
    const ok = await runSpec(path.join(specsDir, file));
    if (!ok) allPassed = false;
  }
  if (!allPassed) {
    process.exit(1);
  }
  console.log(`\n[ALL ${specFiles.length} QUALITY MATRIX SPECS PASSED]`);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});

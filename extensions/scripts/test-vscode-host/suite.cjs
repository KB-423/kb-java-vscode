const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vscode = require('vscode');

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

async function waitUntil(predicate, timeoutMs, label) {
  const deadline = Date.now() + timeoutMs;
  let lastErr;
  while (Date.now() < deadline) {
    try {
      const value = await predicate();
      if (value) {
        return value;
      }
    } catch (err) {
      lastErr = err;
    }
    await sleep(300);
  }
  throw new Error(
    `Timed out after ${timeoutMs}ms waiting for: ${label}` +
      (lastErr ? ` (last error: ${lastErr.message ?? lastErr})` : '')
  );
}

function findPosInLine(doc, anchor, token) {
  for (let i = 0; i < doc.lineCount; i++) {
    const text = doc.lineAt(i).text;
    if (text.includes(anchor)) {
      const idx = text.indexOf(token);
      if (idx >= 0) {
        return new vscode.Position(i, idx + 1);
      }
    }
  }
  throw new Error(`Anchor '${anchor}' / token '${token}' not found in ${doc.uri.fsPath}`);
}

async function runMavenScenario(fixtureDir, javaApi, record) {
  // 3. Wait for Maven importer to publish maven-java-multi onto WorkspaceBus
  const syncedWs = await waitUntil(
    () => {
      const list = javaApi.getAllWorkspaces(['maven']);
      return list.find(
        (ws) =>
          Array.isArray(ws.modules) &&
          ws.modules.some((m) => m.name === 'mod-service') &&
          ws.modules.some((m) => m.name === 'mod-api')
      );
    },
    45000,
    'kb-maven workspace publish on WorkspaceBus'
  );
  assert.ok(syncedWs, 'Maven workspace must publish to WorkspaceBus');
  record(`3/6 Maven workspace synced on WorkspaceBus (${syncedWs.modules.length} modules)`);

  // 4. Open Java files and verify real VS Code LSP providers (diagnostics, hover, definition, codeLens)
  const serviceFile = path.join(
    fixtureDir,
    'mod-service/src/main/java/demo/maven/service/DefaultGreetingService.java'
  );
  const metricFile = path.join(
    fixtureDir,
    'mod-service/src/main/java/demo/maven/service/MetricEvent.java'
  );
  const serviceDoc = await vscode.workspace.openTextDocument(serviceFile);
  await vscode.window.showTextDocument(serviceDoc);
  const metricDoc = await vscode.workspace.openTextDocument(metricFile);

  const cPos = findPosInLine(metricDoc, 'return c.name() + "+" + c.delta();', 'c');
  const hovers = await waitUntil(async () => {
    const res = await vscode.commands.executeCommand(
      'vscode.executeHoverProvider',
      metricDoc.uri,
      cPos
    );
    return Array.isArray(res) && res.length > 0 ? res : null;
  }, 25000, 'Hover provider on MetricEvent.java');
  const hoverText = hovers
    .flatMap((h) => h.contents)
    .map((c) => (typeof c === 'string' ? c : c.value ?? ''))
    .join('\n');
  assert.ok(hoverText.includes('Counter'), `Expected hover to contain Counter, got: ${hoverText}`);

  const gsPos = findPosInLine(
    serviceDoc,
    'public class DefaultGreetingService implements GreetingService',
    'GreetingService'
  );
  const defs = await waitUntil(async () => {
    const res = await vscode.commands.executeCommand(
      'vscode.executeDefinitionProvider',
      serviceDoc.uri,
      gsPos
    );
    return Array.isArray(res) && res.length > 0 ? res : null;
  }, 15000, 'Definition provider on DefaultGreetingService.java');
  const defUris = defs.map((d) => (d.targetUri ?? d.uri)?.fsPath ?? '');
  assert.ok(
    defUris.some((p) => p.endsWith('GreetingService.java')),
    `Expected definition to jump to GreetingService.java, got: ${JSON.stringify(defUris)}`
  );

  const lenses = await waitUntil(async () => {
    const res = await vscode.commands.executeCommand(
      'vscode.executeCodeLensProvider',
      serviceDoc.uri
    );
    return Array.isArray(res) && res.length > 0 ? res : null;
  }, 15000, 'CodeLens provider on DefaultGreetingService.java');
  const lensCmds = lenses.map((l) => l.command?.command).filter(Boolean);
  assert.ok(lensCmds.includes('kb.java.runMain'), `Missing kb.java.runMain in ${JSON.stringify(lensCmds)}`);
  assert.ok(lensCmds.includes('kb.java.debugMain'), `Missing kb.java.debugMain in ${JSON.stringify(lensCmds)}`);

  const serviceErrors = vscode.languages
    .getDiagnostics(serviceDoc.uri)
    .filter((d) => d.severity === vscode.DiagnosticSeverity.Error);
  assert.equal(
    serviceErrors.length,
    0,
    `Expected 0 errors on DefaultGreetingService.java, got: ${JSON.stringify(serviceErrors)}`
  );
  record('4/6 Real LSP hover, cross-module definition, CodeLens & 0-error diagnostics verified');

  // 5. Verify kb.java.toggleInlayHintsMode updates configuration cleanly
  const cfgBefore = vscode.workspace
    .getConfiguration('kb.java')
    .get('inlayHints.parameterNames', 'literals');
  await vscode.commands.executeCommand('kb.java.toggleInlayHintsMode');
  const cfgAfter = vscode.workspace
    .getConfiguration('kb.java')
    .get('inlayHints.parameterNames', 'literals');
  assert.notEqual(cfgAfter, cfgBefore, 'toggleInlayHintsMode must flip inlayHints.parameterNames');
  await vscode.commands.executeCommand('kb.java.toggleInlayHintsMode');
  const cfgRestored = vscode.workspace
    .getConfiguration('kb.java')
    .get('inlayHints.parameterNames', 'literals');
  assert.equal(cfgRestored, cfgBefore, 'Second toggleInlayHintsMode must restore original mode');
  record('5/6 kb.java.toggleInlayHintsMode configuration roundtrip verified');

  // 6. Verify native TaskProvider for kb-maven
  const mavenTasks = await vscode.tasks.fetchTasks({ type: 'kb-maven' });
  const goals = mavenTasks.map((t) => t.definition?.goal);
  for (const want of ['compile', 'package', 'test', 'clean']) {
    assert.ok(goals.includes(want), `Expected kb-maven task '${want}', got: ${JSON.stringify(goals)}`);
  }
  record(`6/6 Native TaskProvider verified (${mavenTasks.length} kb-maven tasks)`);
}

async function runGradleScenario(fixtureDir, javaApi, record) {
  // 3. Wait for Gradle importer to publish kb-ecosystem-fixture onto WorkspaceBus
  const syncedWs = await waitUntil(
    () => {
      const list = javaApi.getAllWorkspaces(['gradle']);
      return list.find(
        (ws) =>
          Array.isArray(ws.modules) &&
          ws.modules.some((m) => m.name === 'mod-mixed') &&
          ws.modules.some((m) => m.name === 'mod-core')
      );
    },
    60000,
    'kb-gradle workspace publish on WorkspaceBus'
  );
  assert.ok(syncedWs, 'Gradle workspace must publish to WorkspaceBus');
  record(`3/5 Gradle workspace synced on WorkspaceBus (${syncedWs.modules.length} modules)`);

  // 4. Open Java & Kotlin files and verify real cross-language Definition & Hover in VS Code
  const javaFile = path.join(fixtureDir, 'mod-mixed/src/main/java/demo/mixed/MultiStringJava.java');
  const ktFile = path.join(fixtureDir, 'mod-mixed/src/main/kotlin/demo/mixed/KotlinMathExt.kt');
  const javaDoc = await vscode.workspace.openTextDocument(javaFile);
  await vscode.window.showTextDocument(javaDoc);
  const ktDoc = await vscode.workspace.openTextDocument(ktFile);
  await vscode.window.showTextDocument(ktDoc);

  // Java -> Kotlin Go to Definition (KotlinMathExtKt.clampScore -> KotlinMathExt.kt)
  const clampScorePos = findPosInLine(
    javaDoc,
    'int clamped = KotlinMathExtKt.clampScore(rawScore);',
    'clampScore'
  );
  const j2kDefs = await waitUntil(async () => {
    const res = await vscode.commands.executeCommand(
      'vscode.executeDefinitionProvider',
      javaDoc.uri,
      clampScorePos
    );
    return Array.isArray(res) && res.length > 0 ? res : null;
  }, 25000, 'Java -> Kotlin definition on MultiStringJava.java');
  const j2kUris = j2kDefs.map((d) => (d.targetUri ?? d.uri)?.fsPath ?? '');
  assert.ok(
    j2kUris.some((p) => p.endsWith('KotlinMathExt.kt')),
    `Expected Java->Kotlin definition to jump to KotlinMathExt.kt, got: ${JSON.stringify(j2kUris)}`
  );

  // Kotlin -> Java Go to Definition (clamp -> JavaMathHelper.java)
  const clampPos = findPosInLine(ktDoc, 'val bounded = clamp(raw, 0, 100)', 'clamp');
  const k2jDefs = await waitUntil(async () => {
    const res = await vscode.commands.executeCommand(
      'vscode.executeDefinitionProvider',
      ktDoc.uri,
      clampPos
    );
    return Array.isArray(res) && res.length > 0 ? res : null;
  }, 25000, 'Kotlin -> Java definition on KotlinMathExt.kt');
  const k2jUris = k2jDefs.map((d) => (d.targetUri ?? d.uri)?.fsPath ?? '');
  assert.ok(
    k2jUris.some((p) => p.endsWith('JavaMathHelper.java')),
    `Expected Kotlin->Java definition to jump to JavaMathHelper.java, got: ${JSON.stringify(k2jUris)}`
  );
  record('4/5 Real cross-language Java <-> Kotlin definitions verified in VS Code');

  // 5. Verify native TaskProvider for kb-gradle
  const gradleTasks = await vscode.tasks.fetchTasks({ type: 'kb-gradle' });
  const taskNames = gradleTasks.map((t) => t.definition?.task);
  for (const want of ['build', 'assemble', 'test', 'clean']) {
    assert.ok(taskNames.includes(want), `Expected kb-gradle task '${want}', got: ${JSON.stringify(taskNames)}`);
  }
  record(`5/5 Native TaskProvider verified (${gradleTasks.length} kb-gradle tasks)`);
}

async function run() {
  const reportPath = process.env.KB_HOST_TEST_REPORT;
  const scenario = process.env.KB_HOST_TEST_SCENARIO || 'maven';
  const steps = [];
  const record = (msg) => {
    steps.push(msg);
    console.log(`[host-test] ${msg}`);
  };
  const writeReport = (status, error) => {
    if (!reportPath) return;
    fs.writeFileSync(
      reportPath,
      JSON.stringify({ status, steps, error: error ? String(error.stack || error) : null }, null, 2)
    );
  };

  try {
    const fixtureDir =
      process.env.KB_HOST_TEST_FIXTURE ||
      vscode.workspace.workspaceFolders?.[0]?.uri.fsPath;
    assert.ok(fixtureDir, 'Fixture workspace folder must be opened in VS Code');

    // 1. Verify all 3 extensions are loaded, version-aligned, and activate cleanly
    const extIds = ['kb423.kb-java', 'kb423.kb-gradle', 'kb423.kb-maven'];
    const exts = {};
    for (const id of extIds) {
      const ext = vscode.extensions.getExtension(id);
      assert.ok(ext, `Extension ${id} must be loaded in Extension Host`);
      assert.equal(ext.packageJSON.version, '0.2.0', `${id} version must be 0.2.0`);
      exts[id] = ext;
    }

    const javaApi = await exts['kb423.kb-java'].activate();
    assert.ok(javaApi && javaApi.apiVersion === 2, `kb-java must export WorkspaceBus API v2, got ${javaApi?.apiVersion}`);
    await exts['kb423.kb-maven'].activate();
    await exts['kb423.kb-gradle'].activate();
    record('1/N All 3 extensions (kb-java, kb-gradle, kb-maven) activated with version 0.2.0');

    // 2. Verify native commands are registered
    const commands = await vscode.commands.getCommands(true);
    for (const cmd of [
      'kb.java.toggleInlayHintsMode',
      'kb.java.showStatusMenu',
      'kb.java.recheckWorkspace',
      'kb.java.hotCodeReplace',
      'kb.java.runMain',
      'kb.java.debugMain',
      'kb.java.runTest',
      'kb.java.debugTest',
    ]) {
      assert.ok(commands.includes(cmd), `Expected command '${cmd}' to be registered`);
    }
    record('2/N Registered commands verified in VS Code command registry');

    if (scenario === 'gradle') {
      await runGradleScenario(fixtureDir, javaApi, record);
    } else {
      await runMavenScenario(fixtureDir, javaApi, record);
    }

    writeReport('passed', null);
  } catch (err) {
    writeReport('failed', err);
    throw err;
  }
}

module.exports = { run };

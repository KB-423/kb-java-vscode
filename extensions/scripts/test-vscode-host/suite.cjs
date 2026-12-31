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

async function runGradleDebugRestartScenario(fixtureDir, javaApi, record) {
  // 3. Wait for Gradle importer to publish gradle-java-multi onto WorkspaceBus
  const syncedWs = await waitUntil(
    () => {
      const list = javaApi.getAllWorkspaces(['gradle']);
      return list.find(
        (ws) =>
          Array.isArray(ws.modules) &&
          ws.modules.some((m) => m.name === 'app-cli') &&
          ws.modules.some((m) => m.name === 'app-lib')
      );
    },
    60000,
    'kb-gradle gradle-java-multi publish on WorkspaceBus'
  );
  assert.ok(syncedWs, 'gradle-java-multi workspace must publish to WorkspaceBus');
  record(`3/6 Gradle workspace synced on WorkspaceBus (${syncedWs.modules.length} modules)`);

  const appMainPath = path.join(
    fixtureDir,
    'app-cli/src/main/java/demo/gjava/cli/AppMain.java'
  );
  const appMainDoc = await vscode.workspace.openTextDocument(appMainPath);
  await vscode.window.showTextDocument(appMainDoc);

  // Set breakpoint on line 7 (0-indexed 6): String label = Formatter.bracket("gradle-java");
  const bpLine = 6;
  assert.ok(
    appMainDoc.lineAt(bpLine).text.includes('Formatter.bracket'),
    `Expected Formatter.bracket on line ${bpLine + 1}`
  );
  const bp = new vscode.SourceBreakpoint(
    new vscode.Location(appMainDoc.uri, new vscode.Position(bpLine, 0)),
    true
  );
  vscode.debug.addBreakpoints([bp]);

  const startedChildren = [];
  const terminatedChildren = [];
  const terminatedParents = [];
  let parentSession;

  const startDisp = vscode.debug.onDidStartDebugSession((s) => {
    if (s.configuration?.__gradleLaunchRequest) {
      parentSession = s;
    } else if (parentSession && s.parentSession?.id === parentSession.id) {
      startedChildren.push(s);
    }
  });
  const termDisp = vscode.debug.onDidTerminateDebugSession((s) => {
    if (parentSession && s.id === parentSession.id) {
      terminatedParents.push(s);
    } else if (parentSession && s.parentSession?.id === parentSession.id) {
      terminatedChildren.push(s);
    }
  });

  try {
    // Wait for Java LSP backend to be fully ready (e.g. CodeLens resolves on AppMain.java)
    await waitUntil(async () => {
      const res = await vscode.commands.executeCommand(
        'vscode.executeCodeLensProvider',
        appMainDoc.uri
      );
      return Array.isArray(res) && res.length > 0 ? res : null;
    }, 30000, 'CodeLens provider ready on AppMain.java');

    // 4. Launch Gradle debug session for AppMain
    await vscode.commands.executeCommand(
      'kb.java.debugMain',
      appMainDoc.uri.toString(),
      'demo.gjava.cli.AppMain'
    );
    await waitUntil(
      () => parentSession && startedChildren.length >= 1,
      60000,
      'initial Gradle parent + Java attach child session #1'
    );
    const child1 = startedChildren[0];
    record(
      `4/7 Initial Gradle debug started (parent=${parentSession.id}, child1=${child1.id}, port=${child1.configuration.port})`
    );

    // Wait briefly for JDWP attach & breakpoint hit (or active session ready)
    await sleep(800);

    // 5. Trigger real VS Code Restart command #1 (Ctrl+Shift+F5 / toolbar Restart)
    await vscode.commands.executeCommand('workbench.action.debug.restart');

    await waitUntil(
      () =>
        terminatedParents.length > 0 ||
        (terminatedChildren.some((c) => c.id === child1.id) && startedChildren.length >= 2),
      60000,
      'Gradle debug restart #1 to recycle child session #1 -> #2 without terminating parent'
    );
    assert.equal(
      terminatedParents.length,
      0,
      `Parent Gradle debug session must NOT terminate on Restart #1, but terminated: ${terminatedParents.map((p) => p.id).join(', ')}`
    );
    const child2 = startedChildren[1];
    assert.ok(child2, 'Expected second Java attach child session after Restart #1');
    assert.notEqual(child2.id, child1.id, 'Child session ID must change across Restart #1');
    assert.equal(child2.parentSession?.id, parentSession.id, 'Child #2 must stay attached to same parent session');
    assert.notEqual(
      child2.configuration.port,
      child1.configuration.port,
      'Child #2 must attach to a freshly allocated JDWP port'
    );
    record(
      `5/7 Real VS Code Restart #1 succeeded (same parent=${parentSession.id}, child2=${child2.id}, port=${child1.configuration.port} -> ${child2.configuration.port})`
    );

    await sleep(800);

    // 6. Trigger real VS Code Restart command #2 to verify zero state leak across consecutive restarts
    await vscode.commands.executeCommand('workbench.action.debug.restart');

    await waitUntil(
      () =>
        terminatedParents.length > 0 ||
        (terminatedChildren.some((c) => c.id === child2.id) && startedChildren.length >= 3),
      60000,
      'Gradle debug restart #2 to recycle child session #2 -> #3 without terminating parent'
    );
    assert.equal(
      terminatedParents.length,
      0,
      `Parent Gradle debug session must NOT terminate on Restart #2, but terminated: ${terminatedParents.map((p) => p.id).join(', ')}`
    );
    const child3 = startedChildren[2];
    assert.ok(child3, 'Expected third Java attach child session after Restart #2');
    assert.notEqual(child3.id, child2.id, 'Child session ID must change across Restart #2');
    assert.equal(child3.parentSession?.id, parentSession.id, 'Child #3 must stay attached to same parent session');
    assert.notEqual(
      child3.configuration.port,
      child2.configuration.port,
      'Child #3 must attach to a freshly allocated JDWP port'
    );
    record(
      `6/7 Real VS Code Restart #2 succeeded (same parent=${parentSession.id}, child3=${child3.id}, port=${child2.configuration.port} -> ${child3.configuration.port})`
    );

    // 7. Clean stop of the parent session tears down child #3 cleanly
    await vscode.debug.stopDebugging(parentSession);
    await waitUntil(
      () =>
        terminatedParents.some((p) => p.id === parentSession.id) &&
        terminatedChildren.some((c) => c.id === child3.id),
      20000,
      'clean stop of parent and child #3'
    );
    record('7/7 Clean stop terminated both parent and child #3');
  } finally {
    vscode.debug.removeBreakpoints([bp]);
    if (parentSession && !terminatedParents.some((p) => p.id === parentSession.id)) {
      try {
        await vscode.debug.stopDebugging(parentSession);
      } catch {
        // ignore cleanup errors
      }
    }
    startDisp.dispose();
    termDisp.dispose();
  }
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
      assert.equal(ext.packageJSON.version, '0.3.0', `${id} version must be 0.3.0`);
      exts[id] = ext;
    }

    const javaApi = await exts['kb423.kb-java'].activate();
    assert.ok(javaApi && javaApi.apiVersion === 2, `kb-java must export WorkspaceBus API v2, got ${javaApi?.apiVersion}`);
    await exts['kb423.kb-maven'].activate();
    await exts['kb423.kb-gradle'].activate();
    record('1/N All 3 extensions (kb-java, kb-gradle, kb-maven) activated with version 0.3.0');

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
    } else if (scenario === 'gradle-debug-restart') {
      await runGradleDebugRestartScenario(fixtureDir, javaApi, record);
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

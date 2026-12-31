import { execFileSync, spawn } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const extensionsRoot = path.resolve(scriptDir, '..', '..');
const repoRoot = path.resolve(extensionsRoot, '..');
const suitePath = path.join(scriptDir, 'suite.cjs');

const SCENARIOS = [
  {
    id: 'maven',
    label: 'Maven Multi-Module (F1 maven-java-multi)',
    fixtureDir: path.join(repoRoot, 'test-fixtures', 'maven-java-multi'),
  },
  {
    id: 'gradle',
    label: 'Gradle Java/Kotlin Mixed (F4 kb-ecosystem-fixture)',
    fixtureDir: path.join(repoRoot, 'test-fixtures', 'kb-ecosystem-fixture'),
  },
  {
    id: 'gradle-debug-restart',
    label: 'Gradle Debug Restart (F3 gradle-java-multi)',
    fixtureDir: path.join(repoRoot, 'test-fixtures', 'gradle-java-multi'),
    timeoutMs: 180000,
  },
];

function resolveVsCodeExecutable() {
  if (process.env.KB_VSCODE_EXECUTABLE && fs.existsSync(process.env.KB_VSCODE_EXECUTABLE)) {
    return process.env.KB_VSCODE_EXECUTABLE;
  }
  const directCandidates =
    process.platform === 'linux'
      ? ['/usr/share/code/code', '/usr/share/code-insiders/code-insiders']
      : process.platform === 'darwin'
        ? ['/Applications/Visual Studio Code.app/Contents/MacOS/Electron']
        : [];
  for (const candidate of directCandidates) {
    if (fs.existsSync(candidate)) {
      return candidate;
    }
  }
  const cmd = process.platform === 'win32' ? 'where' : 'which';
  try {
    const out = execFileSync(cmd, ['code'], { encoding: 'utf8' }).trim();
    const first = out.split(/\r?\n/)[0]?.trim();
    if (first && fs.existsSync(first)) {
      const real = fs.realpathSync(first);
      const siblingElectron = path.resolve(path.dirname(real), '..', 'code');
      if (process.platform === 'linux' && fs.existsSync(siblingElectron)) {
        return siblingElectron;
      }
      return first;
    }
  } catch {
    // ignore
  }
  throw new Error(
    'VS Code Electron executable not found. Install VS Code or set KB_VSCODE_EXECUTABLE.'
  );
}

async function runScenario(codeExe, scenario) {
  const { id, label, fixtureDir } = scenario;
  const tempRoot = fs.mkdtempSync(path.join(os.tmpdir(), `kb-vscode-host-${id}-`));
  const userDataDir = path.join(tempRoot, 'user-data');
  const extensionsDir = path.join(tempRoot, 'extensions');
  fs.mkdirSync(userDataDir, { recursive: true });
  fs.mkdirSync(extensionsDir, { recursive: true });

  // Clean user settings to avoid interference from user's personal VS Code profile
  const userSettingsDir = path.join(userDataDir, 'User');
  fs.mkdirSync(userSettingsDir, { recursive: true });
  const testSettings = {
    'security.workspace.trust.enabled': false,
    'telemetry.telemetryLevel': 'off',
    'update.mode': 'none',
    'kb.java.inlayHints.parameterNames': 'literals',
  };
  if (id === 'gradle-debug-restart') {
    const wrapperName = process.platform === 'win32' ? 'gradlew.bat' : 'gradlew';
    if (!fs.existsSync(path.join(fixtureDir, wrapperName))) {
      const distsRoot = path.join(os.homedir(), '.gradle', 'wrapper', 'dists');
      const propsPath = path.join(fixtureDir, 'gradle', 'wrapper', 'gradle-wrapper.properties');
      let preferredPrefix = '';
      if (fs.existsSync(propsPath)) {
        const propsText = fs.readFileSync(propsPath, 'utf8');
        const m = /gradle-([0-9][0-9A-Za-z._-]*)-(?:bin|all)\.zip/.exec(propsText);
        if (m) {
          preferredPrefix = `gradle-${m[1]}`;
        }
      }
      if (fs.existsSync(distsRoot)) {
        const distEntries = fs.readdirSync(distsRoot).sort().reverse();
        const ordered = preferredPrefix
          ? [
              ...distEntries.filter((e) => e.startsWith(preferredPrefix)),
              ...distEntries.filter((e) => !e.startsWith(preferredPrefix)),
            ]
          : distEntries;
        const binName = process.platform === 'win32' ? 'gradle.bat' : 'gradle';
        for (const distDir of ordered) {
          const fullDist = path.join(distsRoot, distDir);
          if (!fs.statSync(fullDist).isDirectory()) continue;
          for (const hashDir of fs.readdirSync(fullDist)) {
            const fullHash = path.join(fullDist, hashDir);
            if (!fs.statSync(fullHash).isDirectory()) continue;
            for (const sub of fs.readdirSync(fullHash)) {
              const candidateHome = path.join(fullHash, sub);
              if (fs.existsSync(path.join(candidateHome, 'bin', binName))) {
                testSettings['kb.gradle.gradleHome'] = candidateHome;
                break;
              }
            }
            if (testSettings['kb.gradle.gradleHome']) break;
          }
          if (testSettings['kb.gradle.gradleHome']) break;
        }
      }
    }
  }
  fs.writeFileSync(
    path.join(userSettingsDir, 'settings.json'),
    JSON.stringify(testSettings, null, 2)
  );

  const reportPath = path.join(tempRoot, 'host-test-report.json');
  const args = [
    fixtureDir,
    '--no-sandbox',
    '--disable-workspace-trust',
    '--skip-welcome',
    '--skip-release-notes',
    '--disable-updates',
    '--disable-telemetry',
    '--disable-extensions',
    `--user-data-dir=${userDataDir}`,
    `--extensions-dir=${extensionsDir}`,
    `--extensionDevelopmentPath=${path.join(extensionsRoot, 'kb-java')}`,
    `--extensionDevelopmentPath=${path.join(extensionsRoot, 'kb-gradle')}`,
    `--extensionDevelopmentPath=${path.join(extensionsRoot, 'kb-maven')}`,
    `--extensionTestsPath=${suitePath}`,
  ];

  const childEnv = { ...process.env };
  delete childEnv.ELECTRON_RUN_AS_NODE;
  delete childEnv.VSCODE_IPC_HOOK_CLI;
  childEnv.KB_HOST_TEST_SCENARIO = id;
  childEnv.KB_HOST_TEST_FIXTURE = fixtureDir;
  childEnv.KB_HOST_TEST_REPORT = reportPath;

  console.log(`\n[test-vscode-host] Running scenario "${label}" against ${fixtureDir}`);
  const child = spawn(codeExe, args, {
    stdio: 'inherit',
    env: childEnv,
  });

  const timeoutMs = Number(process.env.KB_VSCODE_HOST_TIMEOUT_MS ?? scenario.timeoutMs ?? 120000);
  let timedOut = false;
  const timer = setTimeout(() => {
    timedOut = true;
    console.error(`[test-vscode-host] Timed out after ${timeoutMs}ms, killing VS Code...`);
    child.kill('SIGTERM');
  }, timeoutMs);

  const exitCode = await new Promise((resolve) => {
    child.on('exit', (code) => resolve(code ?? 1));
    child.on('error', (err) => {
      console.error('[test-vscode-host] Spawn error:', err);
      resolve(1);
    });
  });

  clearTimeout(timer);
  let report = null;
  if (fs.existsSync(reportPath)) {
    try {
      report = JSON.parse(fs.readFileSync(reportPath, 'utf8'));
    } catch {
      report = null;
    }
  }
  try {
    fs.rmSync(tempRoot, { recursive: true, force: true });
    if (id === 'gradle-debug-restart') {
      for (const rel of ['app-cli/build', 'app-lib/build']) {
        fs.rmSync(path.join(fixtureDir, rel), { recursive: true, force: true });
      }
    }
  } catch {
    // ignore cleanup errors
  }

  if (timedOut || exitCode !== 0 || !report || report.status !== 'passed') {
    console.error(
      `[FAIL] Scenario "${label}" failed (exitCode=${exitCode}, timedOut=${timedOut}, report=${JSON.stringify(report)})`
    );
    return false;
  }
  for (const step of report.steps ?? []) {
    console.log(`  [PASS] [${id}] ${step}`);
  }
  return true;
}

async function main() {
  const codeExe = resolveVsCodeExecutable();
  const filter = (process.env.KB_HOST_SCENARIO ?? '').trim();
  const selected = filter ? SCENARIOS.filter((s) => s.id === filter) : SCENARIOS;
  if (selected.length === 0) {
    throw new Error(`No matching scenario for KB_HOST_SCENARIO=${filter}`);
  }
  for (const scenario of selected) {
    const ok = await runScenario(codeExe, scenario);
    if (!ok) {
      process.exit(1);
    }
  }
  console.log(
    `\n[PASS] Layer 2 VS Code Extension Host integration suite passed (${selected.length}/${selected.length} scenarios)`
  );
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});

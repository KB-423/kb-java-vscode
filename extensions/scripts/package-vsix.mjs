import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const extensionsRoot = path.resolve(scriptDir, '..');
const repoRoot = path.resolve(extensionsRoot, '..');
const serverRoot = path.join(repoRoot, 'server');
const stageOnly = process.argv.includes('--stage-only');
const skipServerBuild = process.argv.includes('--skip-server-build');
const skipStage = process.argv.includes('--skip-stage');
const isWindows = process.platform === 'win32';

const backends = [
  {
    extension: 'kb-java',
    module: 'kb-jvm-server',
    application: 'kb-jvm-server',
    mainClass: 'dev.kblang.jvm.Main',
  },
  {
    extension: 'kb-gradle',
    module: 'kb-plugin-gradle',
    application: 'kb-gradle-server',
    mainClass: 'dev.kblang.gradle.Main',
  },
  {
    extension: 'kb-maven',
    module: 'kb-plugin-maven',
    application: 'kb-maven-server',
    mainClass: 'dev.kblang.maven.Main',
  },
  {
    extension: 'kb-maven',
    module: 'kb-maven-worker',
    application: 'maven-worker',
    mainClass: 'dev.kblang.maven.worker.Main',
  },
];

function run(command, args, cwd) {
  const batchFile = isWindows && /\.(?:bat|cmd)$/i.test(command);
  const executable = batchFile ? (process.env.ComSpec || 'cmd.exe') : command;
  const commandArgs = batchFile ? ['/d', '/s', '/c', command, ...args] : args;
  const result = spawnSync(executable, commandArgs, {
    cwd,
    env: process.env,
    stdio: 'inherit',
  });
  if (result.error) {
    throw result.error;
  }
  if (result.status !== 0) {
    throw new Error(`${command} exited with code ${result.status ?? 'unknown'}`);
  }
}

function assertInside(parent, child) {
  const relative = path.relative(path.resolve(parent), path.resolve(child));
  if (relative === '' || relative.startsWith('..') || path.isAbsolute(relative)) {
    throw new Error(`Refusing to modify path outside ${parent}: ${child}`);
  }
}

function sha256(filePath) {
  return createHash('sha256').update(fs.readFileSync(filePath)).digest('hex');
}

function stageBackend(backend) {
  const sourceDir =
    backend.module === 'kb-jvm-server'
      ? path.join(serverRoot, backend.module, 'build', 'shrunk-lib')
      : path.join(
          serverRoot,
          backend.module,
          'build',
          'install',
          backend.application,
          'lib'
        );
  if (!fs.existsSync(sourceDir)) {
    throw new Error(
      `Missing ${sourceDir}. Run the Gradle installDist tasks before staging the extension.`
    );
  }

  const jars = fs
    .readdirSync(sourceDir, { withFileTypes: true })
    .filter((entry) => entry.isFile() && entry.name.endsWith('.jar'))
    .map((entry) => entry.name);
  if (jars.length === 0) {
    throw new Error(`No runtime JARs found in ${sourceDir}`);
  }

  const extensionDir = path.join(extensionsRoot, backend.extension);
  const serverDir = path.join(extensionDir, 'server');
  const destinationDir = path.join(serverDir, backend.application);
  assertInside(extensionDir, destinationDir);
  fs.rmSync(destinationDir, { recursive: true, force: true });
  fs.mkdirSync(destinationDir, { recursive: true });
  fs.cpSync(sourceDir, path.join(destinationDir, 'lib'), { recursive: true });

  const extensionPackage = JSON.parse(
    fs.readFileSync(path.join(extensionDir, 'package.json'), 'utf8')
  );
  const manifest = {
    application: backend.application,
    mainClass: backend.mainClass,
    extensionVersion: extensionPackage.version,
    jars: Object.fromEntries(
      jars.map((name) => [name, sha256(path.join(sourceDir, name))])
    ),
  };
  fs.writeFileSync(
    path.join(destinationDir, 'server.json'),
    `${JSON.stringify(manifest, null, 2)}\n`,
    'utf8'
  );
  console.log(
    `[stage] ${backend.extension}: ${backend.application} (${jars.length} JARs)`
  );
}

function packageExtension(extensionName) {
  const extensionDir = path.join(extensionsRoot, extensionName);
  const extensionPackage = JSON.parse(
    fs.readFileSync(path.join(extensionDir, 'package.json'), 'utf8')
  );
  const output = `${extensionName}-${extensionPackage.version}.vsix`;
  const localVsce = path.join(
    extensionsRoot,
    'node_modules',
    '.bin',
    isWindows ? 'vsce.cmd' : 'vsce'
  );
  const packageArgs = [
    'package',
    '--no-dependencies',
    '--out',
    output,
  ];

  if (fs.existsSync(localVsce)) {
    run(localVsce, packageArgs, extensionDir);
  } else {
    run(isWindows ? 'npx.cmd' : 'npx', ['--yes', '@vscode/vsce@3.2.2', ...packageArgs], extensionDir);
  }
  console.log(`[vsix] ${path.join(extensionDir, output)}`);
}

try {
  if (!skipServerBuild) {
    const gradle = path.join(serverRoot, isWindows ? 'gradlew.bat' : 'gradlew');
    run(
      gradle,
      [
        '--no-daemon',
        ...backends.map((backend) =>
          backend.module === 'kb-jvm-server'
            ? ':kb-jvm-server:shrinkRuntime'
            : `:${backend.module}:installDist`
        ),
      ],
      serverRoot
    );
  }

  if (!skipStage) {
    for (const backend of backends) {
      stageBackend(backend);
    }
  }

  if (!stageOnly) {
    for (const extensionName of ['kb-java', 'kb-gradle', 'kb-maven']) {
      packageExtension(extensionName);
    }
  }
} catch (error) {
  console.error(`[package-vsix] ${error instanceof Error ? error.message : String(error)}`);
  process.exitCode = 1;
}

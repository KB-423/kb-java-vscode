import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';

export interface BackendLaunchSpec {
  command: string;
  args: string[];
  origin: 'configured' | 'bundled' | 'development' | 'path';
  javaHome?: string;
}

function containsJar(directory: string): boolean {
  if (!fs.existsSync(directory)) {
    return false;
  }
  return fs
    .readdirSync(directory, { withFileTypes: true })
    .some((entry) => entry.isFile() && entry.name.endsWith('.jar'));
}

function resolveBackendJava(origin: 'bundled' | 'development'): {
  command: string;
  javaHome?: string;
} {
  const configured = vscode.workspace
    .getConfiguration('kb.backend')
    .get<string>('javaHome', '')
    .trim();
  const javaHome = configured
    ? path.resolve(configured)
    : (process.env.JAVA_HOME ?? '').trim();
  if (!javaHome) {
    return { command: 'java' };
  }

  const javaExecutable = path.join(
    javaHome,
    'bin',
    process.platform === 'win32' ? 'java.exe' : 'java'
  );
  if (fs.existsSync(javaExecutable)) {
    return { command: javaExecutable, javaHome };
  }
  if (configured) {
    throw new Error(
      `KB backend Java executable not found: ${javaExecutable}. ` +
        'Set kb.backend.javaHome to a JDK 21+ home directory.'
    );
  }
  console.warn(
    `[KB ${origin}] Ignoring invalid JAVA_HOME=${javaHome}; falling back to java from PATH.`
  );
  return { command: 'java' };
}

export function resolveBackendLaunch(
  context: vscode.ExtensionContext,
  application: string,
  gradleModule: string,
  mainClass: string,
  jvmArgs: string[] = [],
  configuredCommand = ''
): BackendLaunchSpec {
  const configured = configuredCommand.trim();
  if (configured && path.isAbsolute(configured) && fs.existsSync(configured)) {
    return {
      command: configured,
      args: ['--stdio'],
      origin: 'configured',
    };
  }

  const candidates: Array<{
    libDir: string;
    origin: 'bundled' | 'development';
  }> = [
    {
      libDir: path.join(context.extensionPath, 'server', application, 'lib'),
      origin: 'bundled',
    },
    {
      libDir: path.resolve(
        context.extensionPath,
        '..',
        '..',
        'server',
        gradleModule,
        'build',
        'install',
        application,
        'lib'
      ),
      origin: 'development',
    },
  ];

  for (const candidate of candidates) {
    if (!containsJar(candidate.libDir)) {
      continue;
    }
    const backendJava = resolveBackendJava(candidate.origin);
    return {
      command: backendJava.command,
      args: [
        ...jvmArgs,
        '-cp',
        path.join(candidate.libDir, '*'),
        mainClass,
        '--stdio',
      ],
      origin: candidate.origin,
      javaHome: backendJava.javaHome,
    };
  }

  return {
    command: configured || application,
    args: ['--stdio'],
    origin: 'path',
  };
}

export function formatBackendLaunch(spec: BackendLaunchSpec): string {
  return [spec.command, ...spec.args]
    .map((part) => (/[\s"']/.test(part) ? JSON.stringify(part) : part))
    .join(' ');
}

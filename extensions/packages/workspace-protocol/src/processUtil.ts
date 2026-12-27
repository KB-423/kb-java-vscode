import * as cp from 'child_process';

/**
 * Rejects control characters that could split or corrupt command lines on any platform.
 */
export function assertSafeProcessArgs(args: readonly string[]): void {
  for (const arg of args) {
    if (/[\r\n\0]/.test(arg)) {
      throw new Error(`Unsafe control character in process argument: ${JSON.stringify(arg)}`);
    }
  }
}

/**
 * Quotes a single command or argument token safely for `cmd.exe /d /s /c`.
 * Spaces are wrapped in double quotes and cmd metacharacters outside quotes are escaped with `^`.
 * Percent signs are escaped with `%%` to avoid unintended variable expansion, and inner `"` are escaped.
 */
export function quoteWindowsCmdArg(value: string): string {
  if (/[\r\n\0]/.test(value)) {
    throw new Error(`Unsafe control character in Windows cmd argument: ${JSON.stringify(value)}`);
  }
  if (value.length === 0) {
    return '""';
  }
  // Always double-quote when containing whitespace, quotes, or cmd metacharacters.
  if (!/[\s"&|<>^()%!]/.test(value)) {
    return value;
  }
  const escaped = value
    .replace(/(\\*)"/g, '$1$1\\"')
    .replace(/(\\+)$/, '$1$1');
  // Wrap in quotes so spaces and `&|<>^()` are treated literally by cmd.exe.
  return `"${escaped}"`.replace(/([%&|<>^()])/g, '^$1');
}

/**
 * Builds the verbatim command line string for `cmd.exe /d /s /c "..."`.
 */
export function buildWindowsCmdLine(command: string, args: readonly string[]): string {
  assertSafeProcessArgs([command, ...args]);
  const tokens = [quoteWindowsCmdArg(command), ...args.map(quoteWindowsCmdArg)];
  return `"${tokens.join(' ')}"`;
}

/**
 * Cross-platform safe process spawner.
 * - On Unix/macOS: always uses `shell: false`.
 * - On Windows: uses `shell: false` for `.exe` binaries; for `.bat`/`.cmd` (or extensionless wrapper commands
 *   like `mvn` / `gradle`) spawns `ComSpec` with `/d /s /c` and `windowsVerbatimArguments: true` using strict
 *   quoting/escaping so paths with spaces (e.g. `C:\Program Files\...`) and metacharacters are handled safely.
 */
export function spawnCrossPlatform(
  command: string,
  args: string[],
  options: cp.SpawnOptions = {}
): cp.ChildProcess {
  assertSafeProcessArgs([command, ...args]);
  if (process.platform !== 'win32') {
    return cp.spawn(command, args, { ...options, shell: false });
  }
  const lower = command.toLowerCase();
  if (lower.endsWith('.exe')) {
    return cp.spawn(command, args, { ...options, shell: false });
  }
  const comSpec = process.env.ComSpec || 'cmd.exe';
  const cmdLine = buildWindowsCmdLine(command, args);
  return cp.spawn(comSpec, ['/d', '/s', '/c', cmdLine], {
    ...options,
    shell: false,
    windowsVerbatimArguments: true,
  });
}

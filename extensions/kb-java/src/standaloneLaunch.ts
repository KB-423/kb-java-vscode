import * as crypto from 'crypto';
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { spawnCrossPlatform } from '@kb-lang/workspace-protocol';

export interface StandaloneCompileOptions {
  javaFilePath: string;
  outputDir?: string;
  javaHome?: string;
  extraClassPaths?: string[];
  env?: NodeJS.ProcessEnv;
}

export interface StandaloneCompileResult {
  success: boolean;
  outputDir: string;
  durationMs: number;
  errors: string[];
}

export const AUTO_CLASSPATH_TOKEN = '$Auto';

const GLOB_SKIP_DIRS = new Set(['.git', 'node_modules', '.gradle', '.idea']);

function globPatternToRegExp(pattern: string): RegExp {
  const normalized = pattern.replace(/\\/g, '/');
  let regex = '^';
  let i = 0;
  while (i < normalized.length) {
    const ch = normalized[i];
    if (ch === '*') {
      if (normalized[i + 1] === '*') {
        if (normalized[i + 2] === '/') {
          regex += '(?:.*/)?';
          i += 3;
          continue;
        }
        regex += '.*';
        i += 2;
        continue;
      }
      regex += '[^/]*';
      i += 1;
      continue;
    }
    if (ch === '?') {
      regex += '[^/]';
      i += 1;
      continue;
    }
    if ('^$+()|[]{}.\\'.includes(ch)) {
      regex += '\\' + ch;
    } else {
      regex += ch;
    }
    i += 1;
  }
  regex += '$';
  return new RegExp(regex, process.platform === 'win32' ? 'i' : undefined);
}

function walkMatchingFiles(
  rootDir: string,
  relMatcher: RegExp,
  recursive: boolean,
  out: string[]
): void {
  const stack: Array<{ dir: string; relPrefix: string }> = [{ dir: rootDir, relPrefix: '' }];
  while (stack.length > 0) {
    const current = stack.pop()!;
    let entries: fs.Dirent[];
    try {
      entries = fs.readdirSync(current.dir, { withFileTypes: true });
    } catch {
      continue;
    }
    entries.sort((a, b) => a.name.localeCompare(b.name));
    for (const entry of entries) {
      const fullPath = path.join(current.dir, entry.name);
      const relPath = current.relPrefix ? `${current.relPrefix}/${entry.name}` : entry.name;
      if (entry.isDirectory()) {
        if (recursive && !GLOB_SKIP_DIRS.has(entry.name)) {
          stack.push({ dir: fullPath, relPrefix: relPath });
        }
      } else if (entry.isFile()) {
        if (relMatcher.test(relPath)) {
          out.push(path.resolve(fullPath));
        }
      }
    }
  }
}

function expandSinglePattern(rawPattern: string, baseDir?: string): string[] {
  const trimmed = rawPattern.trim();
  if (!trimmed) {
    return [];
  }
  const hasGlob = /[*?]/.test(trimmed);
  const resolvedInput = path.isAbsolute(trimmed)
    ? trimmed
    : baseDir
      ? path.resolve(baseDir, trimmed)
      : path.resolve(trimmed);

  if (!hasGlob) {
    return fs.existsSync(resolvedInput) ? [path.resolve(resolvedInput)] : [];
  }

  const normalized = resolvedInput.replace(/\\/g, '/');
  const firstWildcard = normalized.search(/[*?]/);
  const slashBeforeWildcard = normalized.lastIndexOf('/', firstWildcard);
  const rootDir = slashBeforeWildcard >= 0 ? normalized.slice(0, slashBeforeWildcard) || '/' : '.';
  const relPattern = slashBeforeWildcard >= 0 ? normalized.slice(slashBeforeWildcard + 1) : normalized;
  if (!fs.existsSync(rootDir) || !fs.statSync(rootDir).isDirectory()) {
    return [];
  }
  const recursive = relPattern.includes('**') || relPattern.includes('/');
  const matcher = globPatternToRegExp(relPattern);
  const matches: string[] = [];
  walkMatchingFiles(rootDir, matcher, recursive, matches);
  return matches;
}

/**
 * Resolves `kb.java.referencedLibraries` entries (explicit JARs, class directories, or globs
 * such as `lib/*.jar` / `lib/**\/*.jar`) against workspace base directories and deduplicates them.
 */
export function resolveReferencedLibraries(
  patterns: readonly string[] | undefined,
  baseDirs: readonly string[]
): string[] {
  if (!patterns || patterns.length === 0) {
    return [];
  }
  const seen = new Set<string>();
  const result: string[] = [];
  const add = (p: string) => {
    const resolved = path.resolve(p);
    const key = process.platform === 'win32' ? resolved.toLowerCase() : resolved;
    if (!seen.has(key)) {
      seen.add(key);
      result.push(resolved);
    }
  };
  const validBaseDirs = baseDirs.filter((d) => Boolean(d) && fs.existsSync(d));

  for (const raw of patterns) {
    if (typeof raw !== 'string') {
      continue;
    }
    const trimmed = raw.trim();
    if (!trimmed) {
      continue;
    }
    if (path.isAbsolute(trimmed)) {
      for (const hit of expandSinglePattern(trimmed)) {
        add(hit);
      }
      continue;
    }
    for (const base of validBaseDirs) {
      for (const hit of expandSinglePattern(trimmed, base)) {
        add(hit);
      }
    }
  }
  return result;
}

/**
 * Merges automatically resolved classpaths with user-provided `launch.json` `classPaths`:
 * - Empty/omitted `userEntries` -> `[...requiredPrefix, ...autoEntries]`
 * - `userEntries` containing `"$Auto"` -> expands `"$Auto"` in-place with `autoEntries`
 * - `userEntries` without `"$Auto"` -> overrides `autoEntries` (while preserving `requiredPrefix`)
 */
export function mergeLaunchClassPaths(
  autoEntries: readonly string[],
  userEntries: readonly string[] | undefined,
  requiredPrefix: readonly string[] = []
): string[] {
  const seen = new Set<string>();
  const out: string[] = [];
  const push = (entry: string) => {
    const trimmed = entry.trim();
    if (!trimmed) {
      return;
    }
    const resolved = path.resolve(trimmed);
    const key = process.platform === 'win32' ? resolved.toLowerCase() : resolved;
    if (!seen.has(key)) {
      seen.add(key);
      out.push(resolved);
    }
  };

  for (const req of requiredPrefix) {
    push(req);
  }

  const cleanedUser = (userEntries ?? [])
    .filter((e): e is string => typeof e === 'string' && e.trim().length > 0)
    .map((e) => e.trim());

  if (cleanedUser.length === 0) {
    for (const entry of autoEntries) {
      push(entry);
    }
    return out;
  }

  for (const entry of cleanedUser) {
    if (entry === AUTO_CLASSPATH_TOKEN) {
      for (const autoEntry of autoEntries) {
        push(autoEntry);
      }
    } else {
      push(entry);
    }
  }
  return out;
}

export function resolveStandaloneOutputDir(javaFilePath: string): string {
  const resolved = path.resolve(javaFilePath);
  const key = process.platform === 'win32' ? resolved.toLowerCase() : resolved;
  const hash = crypto.createHash('sha256').update(key).digest('hex').slice(0, 12);
  return path.join(os.tmpdir(), 'kb-java-standalone', hash);
}

export function resolveStandaloneSourceRoot(javaFilePath: string, mainClass?: string): string {
  const dir = path.dirname(path.resolve(javaFilePath));
  let pkg = '';
  if (mainClass && mainClass.includes('.')) {
    pkg = mainClass.slice(0, mainClass.lastIndexOf('.'));
  } else {
    try {
      const content = fs.readFileSync(javaFilePath, 'utf8');
      pkg = content.match(/^\s*package\s+([\w.]+)\s*;/m)?.[1] ?? '';
    } catch {
      pkg = '';
    }
  }
  if (!pkg) {
    return dir;
  }
  const segments = pkg.split('.').filter(Boolean);
  let cursor = dir;
  for (let i = segments.length - 1; i >= 0; i--) {
    const base = path.basename(cursor);
    const matches =
      process.platform === 'win32'
        ? base.toLowerCase() === segments[i].toLowerCase()
        : base === segments[i];
    if (!matches) {
      return dir;
    }
    const parent = path.dirname(cursor);
    if (parent === cursor) {
      return dir;
    }
    cursor = parent;
  }
  return cursor;
}

export function resolveJavacExecutable(javaHome?: string): string {
  const binName = process.platform === 'win32' ? 'javac.exe' : 'javac';
  if (javaHome) {
    const candidate = path.join(path.resolve(javaHome), 'bin', binName);
    if (fs.existsSync(candidate)) {
      return candidate;
    }
  }
  return binName;
}

export function compileStandaloneJavaFile(
  opts: StandaloneCompileOptions
): Promise<StandaloneCompileResult> {
  const startedAt = Date.now();
  const resolvedFile = path.resolve(opts.javaFilePath);
  const outputDir = opts.outputDir
    ? path.resolve(opts.outputDir)
    : resolveStandaloneOutputDir(resolvedFile);

  try {
    fs.mkdirSync(outputDir, { recursive: true });
  } catch (err) {
    return Promise.resolve({
      success: false,
      outputDir,
      durationMs: Date.now() - startedAt,
      errors: [`Failed to create standalone output directory: ${String(err)}`],
    });
  }

  const javacBin = resolveJavacExecutable(opts.javaHome);
  const args: string[] = ['-encoding', 'UTF-8', '-g', '-parameters', '-d', outputDir];
  const cpEntries = (opts.extraClassPaths ?? []).filter((p) => Boolean(p) && fs.existsSync(p));
  if (cpEntries.length > 0) {
    args.push('-cp', cpEntries.join(path.delimiter));
  }
  args.push(resolvedFile);

  return new Promise<StandaloneCompileResult>((resolve) => {
    let combined = '';
    let child;
    try {
      child = spawnCrossPlatform(javacBin, args, {
        cwd: path.dirname(resolvedFile),
        env: opts.env ?? process.env,
      });
    } catch (err) {
      resolve({
        success: false,
        outputDir,
        durationMs: Date.now() - startedAt,
        errors: [`Failed to start ${javacBin}: ${String(err)}`],
      });
      return;
    }

    child.stdout?.on('data', (chunk: Buffer) => {
      combined += chunk.toString('utf8');
    });
    child.stderr?.on('data', (chunk: Buffer) => {
      combined += chunk.toString('utf8');
    });
    child.on('error', (err) => {
      resolve({
        success: false,
        outputDir,
        durationMs: Date.now() - startedAt,
        errors: [`Failed to start ${javacBin}: ${err.message}`],
      });
    });
    child.on('close', (code) => {
      const durationMs = Date.now() - startedAt;
      if (code === 0) {
        resolve({ success: true, outputDir, durationMs, errors: [] });
        return;
      }
      const lines = combined
        .split(/\r?\n/)
        .map((l) => l.trimEnd())
        .filter((l) => l.trim().length > 0)
        .slice(0, 20);
      if (lines.length === 0) {
        lines.push(`${javacBin} exited with code ${code ?? -1}`);
      }
      resolve({ success: false, outputDir, durationMs, errors: lines });
    });
  });
}

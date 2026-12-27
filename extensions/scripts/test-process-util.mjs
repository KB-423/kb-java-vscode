import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import esbuild from 'esbuild';

const require = createRequire(import.meta.url);
const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const extensionsRoot = path.resolve(scriptDir, '..');

const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'kb-process-util-'));
try {
  const out = path.join(tmpDir, 'processUtil.cjs');
  esbuild.buildSync({
    entryPoints: [path.join(extensionsRoot, 'packages/workspace-protocol/src/processUtil.ts')],
    bundle: true,
    platform: 'node',
    format: 'cjs',
    outfile: out,
  });
  const { assertSafeProcessArgs, quoteWindowsCmdArg, buildWindowsCmdLine } = require(out);

  assert.throws(() => assertSafeProcessArgs(['ok', 'bad\narg']), /Unsafe control character/);
  assert.throws(() => assertSafeProcessArgs(['bad\rarg']), /Unsafe control character/);
  assert.throws(() => assertSafeProcessArgs(['bad\0arg']), /Unsafe control character/);

  assert.equal(quoteWindowsCmdArg('plain'), 'plain');
  assert.equal(quoteWindowsCmdArg(''), '""');
  assert.equal(quoteWindowsCmdArg('C:\\Program Files\\Java\\bin\\java.exe'), '"C:\\Program Files\\Java\\bin\\java.exe"');
  const escaped = quoteWindowsCmdArg('foo&calc|bar^baz%PATH%');
  assert.ok(escaped.includes('^&') && escaped.includes('^|') && escaped.includes('^^') && escaped.includes('^%'),
    `Expected cmd metacharacters to be escaped, got: ${escaped}`);

  const cmdLine = buildWindowsCmdLine('C:\\My App\\mvnw.cmd', ['clean', '-Dprop=a b']);
  assert.equal(cmdLine, '""C:\\My App\\mvnw.cmd" clean "-Dprop=a b""');

  console.log('[PASS] processUtil: Windows cmd quoting, metacharacter escaping, and control-char rejection verified');
} finally {
  fs.rmSync(tmpDir, { recursive: true, force: true });
}

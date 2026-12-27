import * as fs from 'fs';
import * as path from 'path';
import * as zlib from 'zlib';

export interface ArchiveEntryInfo {
  path: string;
  compressedSize: number;
  uncompressedSize: number;
  compressionMethod: number;
  localHeaderOffset: number;
}

interface CachedArchive {
  mtimeMs: number;
  size: number;
  entries: ArchiveEntryInfo[];
  byPath: Map<string, ArchiveEntryInfo>;
}

const EOCD_SIG = 0x06054b50;
const ZIP64_LOCATOR_SIG = 0x07064b50;
const ZIP64_EOCD_SIG = 0x06064b50;
const CD_HEADER_SIG = 0x02014b50;
const LOCAL_HEADER_SIG = 0x04034b50;
const ZIP64_EXTRA_ID = 0x0001;
const MAX_CACHE_ENTRIES = 64;
const DEFAULT_MAX_TEXT_BYTES = 2 * 1024 * 1024;
const BINARY_CHECK_BYTES = 8192;

export type JvmClassKind =
  | 'class'
  | 'abstractClass'
  | 'interface'
  | 'enum'
  | 'annotation'
  | 'record'
  | 'unknown';

const archiveCache = new Map<string, CachedArchive>();
const classKindCache = new Map<string, JvmClassKind>();
const MAX_CLASS_KIND_CACHE = 4096;

function readFully(fd: number, buffer: Buffer, length: number, position: number): number {
  let total = 0;
  while (total < length) {
    const read = fs.readSync(fd, buffer, total, length - total, position + total);
    if (read <= 0) {
      break;
    }
    total += read;
  }
  return total;
}

function normalizeEntryPath(raw: string): string {
  return raw.replace(/\\/g, '/').replace(/^\/+/, '');
}

function loadArchiveCached(archivePath: string): CachedArchive {
  const resolved = path.resolve(archivePath);
  const stat = fs.statSync(resolved);
  const existing = archiveCache.get(resolved);
  if (existing && existing.mtimeMs === stat.mtimeMs && existing.size === stat.size) {
    // Refresh LRU order
    archiveCache.delete(resolved);
    archiveCache.set(resolved, existing);
    return existing;
  }

  const fd = fs.openSync(resolved, 'r');
  try {
    const fileSize = stat.size;
    if (fileSize < 22) {
      throw new Error(`Invalid ZIP/JAR archive (too small): ${resolved}`);
    }

    const tailSize = Math.min(fileSize, 65557);
    const tailOffset = fileSize - tailSize;
    const tail = Buffer.allocUnsafe(tailSize);
    readFully(fd, tail, tailSize, tailOffset);

    let eocdRel = -1;
    for (let i = tailSize - 22; i >= 0; i--) {
      if (tail.readUInt32LE(i) === EOCD_SIG) {
        const commentLen = tail.readUInt16LE(i + 20);
        if (i + 22 + commentLen === tailSize) {
          eocdRel = i;
          break;
        }
      }
    }
    if (eocdRel < 0) {
      throw new Error(`ZIP End-of-Central-Directory not found: ${resolved}`);
    }

    const eocdPos = tailOffset + eocdRel;
    let totalEntries = tail.readUInt16LE(eocdRel + 10);
    let cdSize = tail.readUInt32LE(eocdRel + 12);
    let cdOffset = tail.readUInt32LE(eocdRel + 16);

    const MAX_CENTRAL_DIR_BYTES = 64 * 1024 * 1024;
    if (totalEntries === 0xffff || cdSize === 0xffffffff || cdOffset === 0xffffffff) {
      if (eocdPos >= 20) {
        const locBuf = Buffer.allocUnsafe(20);
        readFully(fd, locBuf, 20, eocdPos - 20);
        if (locBuf.readUInt32LE(0) === ZIP64_LOCATOR_SIG) {
          const zip64OffsetBig = locBuf.readBigUInt64LE(8);
          if (zip64OffsetBig <= BigInt(fileSize - 56)) {
            const zip64Offset = Number(zip64OffsetBig);
            const z64Buf = Buffer.allocUnsafe(56);
            readFully(fd, z64Buf, 56, zip64Offset);
            if (z64Buf.readUInt32LE(0) === ZIP64_EOCD_SIG) {
              const totalEntriesBig = z64Buf.readBigUInt64LE(32);
              const cdSizeBig = z64Buf.readBigUInt64LE(40);
              const cdOffsetBig = z64Buf.readBigUInt64LE(48);
              if (
                totalEntriesBig > BigInt(Number.MAX_SAFE_INTEGER) ||
                cdSizeBig > BigInt(MAX_CENTRAL_DIR_BYTES) ||
                cdOffsetBig > BigInt(fileSize)
              ) {
                throw new Error(`ZIP64 Central Directory exceeds safe bounds: ${resolved}`);
              }
              totalEntries = Number(totalEntriesBig);
              cdSize = Number(cdSizeBig);
              cdOffset = Number(cdOffsetBig);
            }
          }
        }
      }
    }

    if (
      !Number.isFinite(cdSize) ||
      !Number.isFinite(cdOffset) ||
      cdSize < 0 ||
      cdOffset < 0 ||
      cdSize > MAX_CENTRAL_DIR_BYTES ||
      cdOffset + cdSize > fileSize
    ) {
      throw new Error(`Invalid Central Directory bounds in archive: ${resolved}`);
    }

    const cdBuf = Buffer.allocUnsafe(cdSize);
    const bytesRead = readFully(fd, cdBuf, cdSize, cdOffset);
    if (bytesRead < cdSize) {
      throw new Error(`Truncated Central Directory in archive: ${resolved}`);
    }

    const entries: ArchiveEntryInfo[] = [];
    const byPath = new Map<string, ArchiveEntryInfo>();
    let offset = 0;

    for (let i = 0; i < totalEntries && offset + 46 <= cdSize; i++) {
      if (cdBuf.readUInt32LE(offset) !== CD_HEADER_SIG) {
        break;
      }
      const flags = cdBuf.readUInt16LE(offset + 8);
      const compressionMethod = cdBuf.readUInt16LE(offset + 10);
      let compressedSize = cdBuf.readUInt32LE(offset + 20);
      let uncompressedSize = cdBuf.readUInt32LE(offset + 24);
      const nameLen = cdBuf.readUInt16LE(offset + 28);
      const extraLen = cdBuf.readUInt16LE(offset + 30);
      const commentLen = cdBuf.readUInt16LE(offset + 32);
      let localHeaderOffset = cdBuf.readUInt32LE(offset + 42);

      const nameStart = offset + 46;
      const extraStart = nameStart + nameLen;
      const nextOffset = extraStart + extraLen + commentLen;
      if (nextOffset > cdSize) {
        break;
      }

      const encoding: BufferEncoding = (flags & 0x0800) !== 0 ? 'utf8' : 'latin1';
      const rawName = cdBuf.toString(encoding, nameStart, extraStart);

      if (
        (uncompressedSize === 0xffffffff ||
          compressedSize === 0xffffffff ||
          localHeaderOffset === 0xffffffff) &&
        extraLen > 0
      ) {
        let ep = extraStart;
        const extraEnd = extraStart + extraLen;
        while (ep + 4 <= extraEnd) {
          const headerId = cdBuf.readUInt16LE(ep);
          const dataSize = cdBuf.readUInt16LE(ep + 2);
          ep += 4;
          if (ep + dataSize > extraEnd) {
            break;
          }
          if (headerId === ZIP64_EXTRA_ID) {
            let zp = ep;
            if (uncompressedSize === 0xffffffff && zp + 8 <= ep + dataSize) {
              uncompressedSize = Number(cdBuf.readBigUInt64LE(zp));
              zp += 8;
            }
            if (compressedSize === 0xffffffff && zp + 8 <= ep + dataSize) {
              compressedSize = Number(cdBuf.readBigUInt64LE(zp));
              zp += 8;
            }
            if (localHeaderOffset === 0xffffffff && zp + 8 <= ep + dataSize) {
              localHeaderOffset = Number(cdBuf.readBigUInt64LE(zp));
            }
            break;
          }
          ep += dataSize;
        }
      }

      offset = nextOffset;

      const entryPath = normalizeEntryPath(rawName);
      if (!entryPath || entryPath.endsWith('/')) {
        continue;
      }
      const info: ArchiveEntryInfo = {
        path: entryPath,
        compressedSize,
        uncompressedSize,
        compressionMethod,
        localHeaderOffset,
      };
      entries.push(info);
      byPath.set(entryPath, info);
    }

    const cached: CachedArchive = {
      mtimeMs: stat.mtimeMs,
      size: stat.size,
      entries,
      byPath,
    };
    if (archiveCache.size >= MAX_CACHE_ENTRIES) {
      const oldestKey = archiveCache.keys().next().value;
      if (oldestKey !== undefined) {
        archiveCache.delete(oldestKey);
      }
    }
    archiveCache.set(resolved, cached);
    return cached;
  } finally {
    fs.closeSync(fd);
  }
}

export function listArchiveEntries(archivePath: string): ArchiveEntryInfo[] {
  return loadArchiveCached(archivePath).entries;
}

export function readArchiveEntryBytes(
  archivePath: string,
  entryPath: string,
  maxBytes = DEFAULT_MAX_TEXT_BYTES
): Buffer | undefined {
  const normalized = normalizeEntryPath(entryPath);
  const cached = loadArchiveCached(archivePath);
  const entry = cached.byPath.get(normalized);
  if (
    !entry ||
    entry.uncompressedSize > maxBytes ||
    entry.compressedSize < 0 ||
    entry.compressedSize > Math.max(maxBytes * 2, 16 * 1024 * 1024)
  ) {
    return undefined;
  }

  const resolved = path.resolve(archivePath);
  const fd = fs.openSync(resolved, 'r');
  try {
    const lfh = Buffer.allocUnsafe(30);
    if (readFully(fd, lfh, 30, entry.localHeaderOffset) < 30) {
      return undefined;
    }
    if (lfh.readUInt32LE(0) !== LOCAL_HEADER_SIG) {
      return undefined;
    }
    const fnameLen = lfh.readUInt16LE(26);
    const extraLen = lfh.readUInt16LE(28);
    const dataStart = entry.localHeaderOffset + 30 + fnameLen + extraLen;

    const compBuf = Buffer.allocUnsafe(entry.compressedSize);
    if (entry.compressedSize > 0) {
      const read = readFully(fd, compBuf, entry.compressedSize, dataStart);
      if (read < entry.compressedSize) {
        return undefined;
      }
    }

    if (entry.compressionMethod === 0) {
      return compBuf;
    }
    if (entry.compressionMethod === 8) {
      return zlib.inflateRawSync(compBuf, { maxOutputLength: maxBytes });
    }
    return undefined;
  } finally {
    fs.closeSync(fd);
  }
}

export function classifyClassBytes(bytes: Buffer): JvmClassKind {
  if (!bytes || bytes.length < 16) {
    return 'unknown';
  }
  if (bytes.readUInt32BE(0) !== 0xcafebabe) {
    return 'unknown';
  }
  const cpCount = bytes.readUInt16BE(8);
  let pos = 10;
  const utf8 = new Map<number, string>();
  const classNameIdx = new Map<number, number>();

  for (let i = 1; i < cpCount; i++) {
    if (pos >= bytes.length) {
      return 'unknown';
    }
    const tag = bytes[pos++];
    switch (tag) {
      case 1: {
        // CONSTANT_Utf8
        if (pos + 2 > bytes.length) return 'unknown';
        const len = bytes.readUInt16BE(pos);
        pos += 2;
        if (pos + len > bytes.length) return 'unknown';
        utf8.set(i, bytes.toString('utf8', pos, pos + len));
        pos += len;
        break;
      }
      case 3:
      case 4:
      case 9:
      case 10:
      case 11:
      case 12:
      case 17:
      case 18:
        pos += 4;
        break;
      case 5:
      case 6:
        pos += 8;
        i++; // Long & Double consume two constant pool slots
        break;
      case 7:
        if (pos + 2 > bytes.length) return 'unknown';
        classNameIdx.set(i, bytes.readUInt16BE(pos));
        pos += 2;
        break;
      case 8:
      case 16:
      case 19:
      case 20:
        pos += 2;
        break;
      case 15:
        pos += 3;
        break;
      default:
        return 'unknown';
    }
  }

  if (pos + 6 > bytes.length) {
    return 'unknown';
  }
  const accessFlags = bytes.readUInt16BE(pos);
  const superClass = bytes.readUInt16BE(pos + 4);
  if ((accessFlags & 0x2000) !== 0) {
    return 'annotation';
  }
  if ((accessFlags & 0x0200) !== 0) {
    return 'interface';
  }
  if ((accessFlags & 0x4000) !== 0) {
    return 'enum';
  }
  const superNameIdx = classNameIdx.get(superClass);
  if (superNameIdx !== undefined && utf8.get(superNameIdx) === 'java/lang/Record') {
    return 'record';
  }
  if ((accessFlags & 0x0400) !== 0) {
    return 'abstractClass';
  }
  return 'class';
}

export function classifyArchiveClass(archivePath: string, entryPath: string): JvmClassKind {
  const normalized = normalizeEntryPath(entryPath);
  const base = path.posix.basename(normalized);
  if (!base.endsWith('.class') || base === 'module-info.class' || base === 'package-info.class') {
    return 'unknown';
  }
  try {
    const cached = loadArchiveCached(archivePath);
    const cacheKey = `${path.resolve(archivePath)}::${cached.mtimeMs}::${normalized}`;
    const hit = classKindCache.get(cacheKey);
    if (hit !== undefined) {
      return hit;
    }
    const bytes = readArchiveEntryBytes(archivePath, normalized);
    const kind = bytes ? classifyClassBytes(bytes) : 'unknown';
    if (classKindCache.size >= MAX_CLASS_KIND_CACHE) {
      const oldest = classKindCache.keys().next().value;
      if (oldest !== undefined) {
        classKindCache.delete(oldest);
      }
    }
    classKindCache.set(cacheKey, kind);
    return kind;
  } catch {
    return 'unknown';
  }
}

/**
 * Classifies multiple `.class` entries inside a single JAR using ONE async file handle
 * (`fs.promises.open`) and async `zlib.inflateRaw`, yielding periodically so expanding large
 * JAR packages never freezes the VS Code Extension Host UI thread.
 */
export async function classifyArchiveClassesBatch(
  archivePath: string,
  entryPaths: string[],
  maxBytes = DEFAULT_MAX_TEXT_BYTES
): Promise<Map<string, JvmClassKind>> {
  const result = new Map<string, JvmClassKind>();
  if (entryPaths.length === 0) {
    return result;
  }
  const resolved = path.resolve(archivePath);
  let cached: CachedArchive;
  try {
    cached = loadArchiveCached(resolved);
  } catch {
    for (const p of entryPaths) result.set(normalizeEntryPath(p), 'unknown');
    return result;
  }

  const pending: Array<{ normalized: string; cacheKey: string; entry: ArchiveEntryInfo }> = [];
  for (const raw of entryPaths) {
    const normalized = normalizeEntryPath(raw);
    const base = path.posix.basename(normalized);
    if (!base.endsWith('.class') || base === 'module-info.class' || base === 'package-info.class') {
      result.set(normalized, 'unknown');
      continue;
    }
    const cacheKey = `${resolved}::${cached.mtimeMs}::${normalized}`;
    const hit = classKindCache.get(cacheKey);
    if (hit !== undefined) {
      result.set(normalized, hit);
      continue;
    }
    const entry = cached.byPath.get(normalized);
    if (
      !entry ||
      entry.uncompressedSize > maxBytes ||
      entry.compressedSize < 0 ||
      entry.compressedSize > Math.max(maxBytes * 2, 16 * 1024 * 1024)
    ) {
      result.set(normalized, 'unknown');
      continue;
    }
    pending.push({ normalized, cacheKey, entry });
  }

  if (pending.length === 0) {
    return result;
  }

  const handle = await fs.promises.open(resolved, 'r');
  try {
    const lfh = Buffer.allocUnsafe(30);
    for (let i = 0; i < pending.length; i++) {
      const { normalized, cacheKey, entry } = pending[i];
      let kind: JvmClassKind = 'unknown';
      try {
        const lfhRes = await handle.read(lfh, 0, 30, entry.localHeaderOffset);
        if (lfhRes.bytesRead === 30 && lfh.readUInt32LE(0) === LOCAL_HEADER_SIG) {
          const fnameLen = lfh.readUInt16LE(26);
          const extraLen = lfh.readUInt16LE(28);
          const dataStart = entry.localHeaderOffset + 30 + fnameLen + extraLen;
          const compBuf = Buffer.allocUnsafe(entry.compressedSize);
          let totalRead = 0;
          while (totalRead < entry.compressedSize) {
            const r = await handle.read(compBuf, totalRead, entry.compressedSize - totalRead, dataStart + totalRead);
            if (r.bytesRead <= 0) break;
            totalRead += r.bytesRead;
          }
          if (totalRead === entry.compressedSize) {
            let rawBytes: Buffer | undefined;
            if (entry.compressionMethod === 0) {
              rawBytes = compBuf;
            } else if (entry.compressionMethod === 8) {
              rawBytes = await new Promise<Buffer>((resolve, reject) => {
                zlib.inflateRaw(compBuf, { maxOutputLength: maxBytes }, (err, out) => {
                  if (err) reject(err);
                  else resolve(out);
                });
              });
            }
            if (rawBytes) {
              kind = classifyClassBytes(rawBytes);
            }
          }
        }
      } catch {
        kind = 'unknown';
      }
      if (classKindCache.size >= MAX_CLASS_KIND_CACHE) {
        const oldest = classKindCache.keys().next().value;
        if (oldest !== undefined) classKindCache.delete(oldest);
      }
      classKindCache.set(cacheKey, kind);
      result.set(normalized, kind);
      if ((i & 31) === 31) {
        await new Promise<void>((r) => setImmediate(r));
      }
    }
  } finally {
    await handle.close();
  }
  return result;
}

export function readArchiveEntryText(
  archivePath: string,
  entryPath: string,
  maxBytes = DEFAULT_MAX_TEXT_BYTES
): string {
  const normalized = normalizeEntryPath(entryPath);
  const cached = loadArchiveCached(archivePath);
  const entry = cached.byPath.get(normalized);
  if (!entry) {
    throw new Error(`Entry not found in ${archivePath}: ${normalized}`);
  }
  if (entry.uncompressedSize > maxBytes) {
    return `// Binary or large file (${entry.uncompressedSize} bytes): ${normalized}`;
  }
  if (entry.compressionMethod !== 0 && entry.compressionMethod !== 8) {
    return `// Unsupported compression method (${entry.compressionMethod}) for ${normalized}`;
  }

  let raw: Buffer | undefined;
  try {
    raw = readArchiveEntryBytes(archivePath, normalized, maxBytes);
  } catch {
    return `// Binary or large file (exceeded ${maxBytes} bytes): ${normalized}`;
  }
  if (!raw) {
    return `// Binary or large file (${entry.uncompressedSize} bytes): ${normalized}`;
  }
  if (raw.length > maxBytes) {
    return `// Binary or large file (${raw.length} bytes): ${normalized}`;
  }
  const checkLen = Math.min(raw.length, BINARY_CHECK_BYTES);
  for (let i = 0; i < checkLen; i++) {
    if (raw[i] === 0) {
      return `// Binary or large file (${raw.length} bytes): ${normalized}`;
    }
  }
  return raw.toString('utf8');
}

export function clearArchiveCache(): void {
  archiveCache.clear();
  classKindCache.clear();
}

import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import * as vscode from 'vscode';
import type { WorkspaceContext } from '@kb-lang/workspace-protocol';

export interface PomIntellisenseDeps {
  getWorkspaces: () => WorkspaceContext[];
}

export interface PomPropertyEntry {
  name: string;
  rawValue: string;
  resolvedValue: string;
  sourceLabel: string;
  filePath?: string;
  range?: vscode.Range;
  builtin?: boolean;
}

interface RawPropertyDef {
  name: string;
  rawValue: string;
  sourceLabel: string;
  filePath?: string;
  range?: vscode.Range;
  builtin?: boolean;
}

interface ParsedPomParent {
  groupId?: string;
  artifactId?: string;
  version?: string;
  relativePath?: string;
  hasExplicitEmptyRelativePath?: boolean;
  range?: vscode.Range;
}

interface ParsedPomInfo {
  filePath: string;
  groupId?: string;
  groupIdRange?: vscode.Range;
  artifactId?: string;
  artifactIdRange?: vscode.Range;
  version?: string;
  versionRange?: vscode.Range;
  packaging?: string;
  name?: string;
  parent?: ParsedPomParent;
  properties: Map<string, RawPropertyDef>;
}

interface ParsedSettingsProperties {
  localRepository?: string;
  activeProfiles: string[];
  properties: Map<string, RawPropertyDef>;
}

const MAX_PARENT_DEPTH = 10;
const MAX_INTERPOLATION_DEPTH = 10;
const PROPERTY_REF_REGEX = /\$\{([^${}\r\n]+)\}/g;

/**
 * Replaces XML comments (`<!-- ... -->`) with spaces while preserving `\n` so
 * character offsets and line/column positions remain exact.
 */
function stripXmlCommentsPreservingOffsets(text: string): string {
  return text.replace(/<!--[\s\S]*?-->/g, (match) => match.replace(/[^\n]/g, ' '));
}

function buildLineStarts(text: string): number[] {
  const starts: number[] = [0];
  for (let i = 0; i < text.length; i++) {
    if (text.charCodeAt(i) === 10) {
      starts.push(i + 1);
    }
  }
  return starts;
}

function offsetToPosition(lineStarts: number[], offset: number): vscode.Position {
  let lo = 0;
  let hi = lineStarts.length - 1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (lineStarts[mid] <= offset) {
      lo = mid + 1;
    } else {
      hi = mid - 1;
    }
  }
  const line = Math.max(0, hi);
  return new vscode.Position(line, Math.max(0, offset - lineStarts[line]));
}

function rangeFromOffsets(lineStarts: number[], start: number, end: number): vscode.Range {
  return new vscode.Range(
    offsetToPosition(lineStarts, start),
    offsetToPosition(lineStarts, end)
  );
}

function findMatchingCloseTag(cleaned: string, tagName: string, searchFrom: number): { contentEnd: number; closeEnd: number } | undefined {
  const tokenRegex = new RegExp(`<(\\/)?${escapeRegex(tagName)}(?:\\s[^>]*)?(\\/)?>`, 'g');
  tokenRegex.lastIndex = searchFrom;
  let depth = 1;
  let match: RegExpExecArray | null;
  while ((match = tokenRegex.exec(cleaned)) !== null) {
    const isClosing = Boolean(match[1]);
    const isSelfClosing = Boolean(match[2]);
    if (isSelfClosing) {
      continue;
    }
    if (isClosing) {
      depth--;
      if (depth === 0) {
        return { contentEnd: match.index, closeEnd: match.index + match[0].length };
      }
    } else {
      depth++;
    }
  }
  return undefined;
}

function escapeRegex(value: string): string {
  return value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

interface DirectChildElement {
  tagName: string;
  text: string;
  tagStart: number;
  tagEnd: number;
  contentStart: number;
  contentEnd: number;
  selfClosing: boolean;
}

/**
 * Extracts direct child elements within `[bodyStart, bodyEnd)` of an XML block.
 */
function parseDirectChildren(cleaned: string, bodyStart: number, bodyEnd: number): DirectChildElement[] {
  const results: DirectChildElement[] = [];
  const tagRegex = /<([A-Za-z_][\w.-]*)(?:\s[^>]*)?(\/)?>/g;
  let cursor = bodyStart;

  while (cursor < bodyEnd) {
    tagRegex.lastIndex = cursor;
    const match = tagRegex.exec(cleaned);
    if (!match || match.index >= bodyEnd) {
      break;
    }
    const tagName = match[1];
    const isSelfClosing = Boolean(match[2]);
    const tagStart = match.index;
    const openEnd = match.index + match[0].length;
    if (isSelfClosing) {
      results.push({
        tagName,
        text: '',
        tagStart,
        tagEnd: openEnd,
        contentStart: openEnd,
        contentEnd: openEnd,
        selfClosing: true,
      });
      cursor = openEnd;
      continue;
    }
    const close = findMatchingCloseTag(cleaned, tagName, openEnd);
    if (!close || close.closeEnd > bodyEnd) {
      cursor = openEnd;
      continue;
    }
    results.push({
      tagName,
      text: cleaned.slice(openEnd, close.contentEnd).trim(),
      tagStart,
      tagEnd: close.closeEnd,
      contentStart: openEnd,
      contentEnd: close.contentEnd,
      selfClosing: false,
    });
    cursor = close.closeEnd;
  }

  return results;
}

function findRootBody(cleaned: string, rootTag: string): { bodyStart: number; bodyEnd: number } | undefined {
  const openRegex = new RegExp(`<${escapeRegex(rootTag)}(?:\\s[^>]*)?>`, 'g');
  const match = openRegex.exec(cleaned);
  if (!match) {
    return undefined;
  }
  const bodyStart = match.index + match[0].length;
  const close = findMatchingCloseTag(cleaned, rootTag, bodyStart);
  if (!close) {
    return { bodyStart, bodyEnd: cleaned.length };
  }
  return { bodyStart, bodyEnd: close.contentEnd };
}

function expandUserHome(rawPath: string): string {
  if (rawPath.startsWith('${user.home}')) {
    return path.join(os.homedir(), rawPath.slice('${user.home}'.length));
  }
  if (rawPath.startsWith('~/')) {
    return path.join(os.homedir(), rawPath.slice(2));
  }
  return rawPath;
}

function getEffectiveSettingsPath(): string {
  const cfg = vscode.workspace.getConfiguration('kb.maven');
  const configured = cfg.get<string>('userSettingsFile', '').trim();
  return configured ? path.resolve(configured) : path.join(os.homedir(), '.m2', 'settings.xml');
}

function getConfiguredActiveProfiles(): string[] {
  const cfg = vscode.workspace.getConfiguration('kb.maven');
  return cfg.get<string[]>('activeProfiles', []);
}

function getEffectiveLocalRepo(settingsLocalRepo?: string): string {
  const cfg = vscode.workspace.getConfiguration('kb.maven');
  const configured = cfg.get<string>('localRepository', '').trim();
  if (configured) {
    return path.resolve(expandUserHome(configured));
  }
  if (settingsLocalRepo) {
    return path.resolve(expandUserHome(settingsLocalRepo));
  }
  return path.join(os.homedir(), '.m2', 'repository');
}

function parseSettingsXmlProperties(
  settingsFile: string,
  configuredActiveProfiles: string[]
): ParsedSettingsProperties {
  const result: ParsedSettingsProperties = {
    activeProfiles: [],
    properties: new Map(),
  };
  if (!fs.existsSync(settingsFile)) {
    return result;
  }
  let rawText: string;
  try {
    rawText = fs.readFileSync(settingsFile, 'utf8');
  } catch {
    return result;
  }
  const cleaned = stripXmlCommentsPreservingOffsets(rawText);
  const lineStarts = buildLineStarts(rawText);
  const rootBody = findRootBody(cleaned, 'settings');
  if (!rootBody) {
    return result;
  }
  const topChildren = parseDirectChildren(cleaned, rootBody.bodyStart, rootBody.bodyEnd);
  for (const child of topChildren) {
    if (child.tagName === 'localRepository' && child.text) {
      result.localRepository = child.text;
    } else if (child.tagName === 'activeProfiles') {
      for (const ap of parseDirectChildren(cleaned, child.contentStart, child.contentEnd)) {
        if (ap.tagName === 'activeProfile' && ap.text) {
          result.activeProfiles.push(ap.text);
        }
      }
    }
  }

  const effectiveActive = new Set(
    configuredActiveProfiles.length > 0 ? configuredActiveProfiles : result.activeProfiles
  );

  for (const child of topChildren) {
    if (child.tagName !== 'profiles') {
      continue;
    }
    for (const profileEl of parseDirectChildren(cleaned, child.contentStart, child.contentEnd)) {
      if (profileEl.tagName !== 'profile') {
        continue;
      }
      const pChildren = parseDirectChildren(cleaned, profileEl.contentStart, profileEl.contentEnd);
      let id = '';
      let activeByDefault = false;
      let propsEl: DirectChildElement | undefined;
      for (const pc of pChildren) {
        if (pc.tagName === 'id') {
          id = pc.text;
        } else if (pc.tagName === 'activation') {
          for (const ac of parseDirectChildren(cleaned, pc.contentStart, pc.contentEnd)) {
            if (ac.tagName === 'activeByDefault' && ac.text.toLowerCase() === 'true') {
              activeByDefault = true;
            }
          }
        } else if (pc.tagName === 'properties') {
          propsEl = pc;
        }
      }
      if (!propsEl || (!activeByDefault && (!id || !effectiveActive.has(id)))) {
        continue;
      }
      const label = id ? `settings.xml (profile: ${id})` : 'settings.xml';
      for (const propEl of parseDirectChildren(cleaned, propsEl.contentStart, propsEl.contentEnd)) {
        result.properties.set(propEl.tagName, {
          name: propEl.tagName,
          rawValue: propEl.text,
          sourceLabel: label,
          filePath: settingsFile,
          range: rangeFromOffsets(lineStarts, propEl.tagStart, propEl.tagEnd),
        });
      }
    }
  }

  return result;
}

function parsePomText(
  filePath: string,
  rawText: string,
  sourceLabel: string,
  activeProfiles: Set<string>
): ParsedPomInfo {
  const info: ParsedPomInfo = {
    filePath,
    properties: new Map(),
  };
  const cleaned = stripXmlCommentsPreservingOffsets(rawText);
  const lineStarts = buildLineStarts(rawText);
  const rootBody = findRootBody(cleaned, 'project');
  if (!rootBody) {
    return info;
  }

  const topChildren = parseDirectChildren(cleaned, rootBody.bodyStart, rootBody.bodyEnd);
  for (const child of topChildren) {
    switch (child.tagName) {
      case 'groupId':
        info.groupId = child.text;
        info.groupIdRange = rangeFromOffsets(lineStarts, child.tagStart, child.tagEnd);
        break;
      case 'artifactId':
        info.artifactId = child.text;
        info.artifactIdRange = rangeFromOffsets(lineStarts, child.tagStart, child.tagEnd);
        break;
      case 'version':
        info.version = child.text;
        info.versionRange = rangeFromOffsets(lineStarts, child.tagStart, child.tagEnd);
        break;
      case 'packaging':
        info.packaging = child.text;
        break;
      case 'name':
        info.name = child.text;
        break;
      case 'parent': {
        const parent: ParsedPomParent = {
          range: rangeFromOffsets(lineStarts, child.tagStart, child.tagEnd),
        };
        for (const pc of parseDirectChildren(cleaned, child.contentStart, child.contentEnd)) {
          if (pc.tagName === 'groupId') parent.groupId = pc.text;
          else if (pc.tagName === 'artifactId') parent.artifactId = pc.text;
          else if (pc.tagName === 'version') parent.version = pc.text;
          else if (pc.tagName === 'relativePath') {
            if (pc.selfClosing || pc.text === '') {
              parent.hasExplicitEmptyRelativePath = true;
              parent.relativePath = '';
            } else {
              parent.relativePath = pc.text;
            }
          }
        }
        info.parent = parent;
        break;
      }
      case 'properties': {
        for (const propEl of parseDirectChildren(cleaned, child.contentStart, child.contentEnd)) {
          info.properties.set(propEl.tagName, {
            name: propEl.tagName,
            rawValue: propEl.text,
            sourceLabel,
            filePath,
            range: rangeFromOffsets(lineStarts, propEl.tagStart, propEl.tagEnd),
          });
        }
        break;
      }
      case 'profiles': {
        for (const profileEl of parseDirectChildren(cleaned, child.contentStart, child.contentEnd)) {
          if (profileEl.tagName !== 'profile') {
            continue;
          }
          const pChildren = parseDirectChildren(cleaned, profileEl.contentStart, profileEl.contentEnd);
          let id = '';
          let activeByDefault = false;
          let propsEl: DirectChildElement | undefined;
          for (const pc of pChildren) {
            if (pc.tagName === 'id') id = pc.text;
            else if (pc.tagName === 'activation') {
              for (const ac of parseDirectChildren(cleaned, pc.contentStart, pc.contentEnd)) {
                if (ac.tagName === 'activeByDefault' && ac.text.toLowerCase() === 'true') {
                  activeByDefault = true;
                }
              }
            } else if (pc.tagName === 'properties') {
              propsEl = pc;
            }
          }
          if (!propsEl || (!activeByDefault && (!id || !activeProfiles.has(id)))) {
            continue;
          }
          const profileLabel = id ? `${sourceLabel} (profile: ${id})` : sourceLabel;
          for (const propEl of parseDirectChildren(cleaned, propsEl.contentStart, propsEl.contentEnd)) {
            info.properties.set(propEl.tagName, {
              name: propEl.tagName,
              rawValue: propEl.text,
              sourceLabel: profileLabel,
              filePath,
              range: rangeFromOffsets(lineStarts, propEl.tagStart, propEl.tagEnd),
            });
          }
        }
        break;
      }
      default:
        break;
    }
  }

  return info;
}

function resolveParentPomPath(currentPomPath: string, parent: ParsedPomParent, localRepoDir: string): { path: string; isLocalRepo: boolean } | undefined {
  if (!parent.hasExplicitEmptyRelativePath) {
    const rel = parent.relativePath || '../pom.xml';
    let candidate = path.resolve(path.dirname(currentPomPath), rel);
    if (fs.existsSync(candidate) && fs.statSync(candidate).isDirectory()) {
      candidate = path.join(candidate, 'pom.xml');
    }
    if (fs.existsSync(candidate) && fs.statSync(candidate).isFile()) {
      return { path: candidate, isLocalRepo: false };
    }
  }
  if (parent.groupId && parent.artifactId && parent.version && !parent.version.includes('${')) {
    const groupPath = parent.groupId.split('.').join(path.sep);
    const repoPom = path.join(
      localRepoDir,
      groupPath,
      parent.artifactId,
      parent.version,
      `${parent.artifactId}-${parent.version}.pom`
    );
    if (fs.existsSync(repoPom) && fs.statSync(repoPom).isFile()) {
      return { path: repoPom, isLocalRepo: true };
    }
  }
  return undefined;
}

function interpolateValue(
  rawValue: string,
  allRaw: Map<string, RawPropertyDef>,
  visiting: Set<string>,
  depth = 0
): string {
  if (!rawValue.includes('${') || depth >= MAX_INTERPOLATION_DEPTH) {
    return rawValue;
  }
  return rawValue.replace(PROPERTY_REF_REGEX, (fullMatch, rawKey: string) => {
    const key = rawKey.trim();
    if (!key || visiting.has(key)) {
      return fullMatch;
    }
    const target = allRaw.get(key);
    if (!target) {
      return fullMatch;
    }
    visiting.add(key);
    const resolved = interpolateValue(target.rawValue, allRaw, visiting, depth + 1);
    visiting.delete(key);
    return resolved;
  });
}

export function resolvePomPropertiesForDocument(
  filePath: string,
  currentText: string,
  options?: {
    settingsFile?: string;
    localRepoDir?: string;
    activeProfiles?: string[];
  }
): Map<string, PomPropertyEntry> {
  const configuredProfiles = options?.activeProfiles ?? getConfiguredActiveProfiles();
  const settingsFile = options?.settingsFile ?? getEffectiveSettingsPath();
  const settings = parseSettingsXmlProperties(settingsFile, configuredProfiles);
  const localRepoDir = options?.localRepoDir ?? getEffectiveLocalRepo(settings.localRepository);
  const activeProfileSet = new Set(
    configuredProfiles.length > 0 ? configuredProfiles : settings.activeProfiles
  );

  // Collect POM chain from current -> parent -> grandparent ...
  const chain: ParsedPomInfo[] = [];
  const visited = new Set<string>();
  const normalizedCurrent = path.resolve(filePath);
  visited.add(normalizedCurrent);
  const currentPom = parsePomText(normalizedCurrent, currentText, 'pom.xml', activeProfileSet);
  chain.push(currentPom);

  let cursorPom = currentPom;
  for (let depth = 0; depth < MAX_PARENT_DEPTH && cursorPom.parent; depth++) {
    const resolvedParent = resolveParentPomPath(cursorPom.filePath, cursorPom.parent, localRepoDir);
    if (!resolvedParent) {
      break;
    }
    const normParent = path.resolve(resolvedParent.path);
    if (visited.has(normParent)) {
      break;
    }
    visited.add(normParent);
    let parentText: string;
    try {
      parentText = fs.readFileSync(normParent, 'utf8');
    } catch {
      break;
    }
    const label = resolvedParent.isLocalRepo
      ? `${cursorPom.parent.artifactId ?? path.basename(normParent)} (local repo)`
      : path.relative(path.dirname(normalizedCurrent), normParent) || path.basename(normParent);
    const parsedParent = parsePomText(normParent, parentText, label, activeProfileSet);
    chain.push(parsedParent);
    cursorPom = parsedParent;
  }

  // Merge properties with Maven precedence:
  // ancestor POMs < child POMs < settings.xml active profile properties
  const mergedRaw = new Map<string, RawPropertyDef>();
  for (let i = chain.length - 1; i >= 0; i--) {
    for (const [key, def] of chain[i].properties.entries()) {
      mergedRaw.set(key, def);
    }
  }
  for (const [key, def] of settings.properties.entries()) {
    mergedRaw.set(key, def);
  }

  // Effective project coordinates (inheriting groupId/version from parent if omitted)
  const effectiveVersion = currentPom.version ?? currentPom.parent?.version;
  const effectiveVersionRange = currentPom.versionRange ?? currentPom.parent?.range;
  const effectiveGroupId = currentPom.groupId ?? currentPom.parent?.groupId;
  const effectiveGroupIdRange = currentPom.groupIdRange ?? currentPom.parent?.range;
  const effectiveArtifactId = currentPom.artifactId;
  const effectiveArtifactIdRange = currentPom.artifactIdRange;
  const basedir = path.dirname(normalizedCurrent);

  const registerBuiltin = (
    name: string,
    rawValue: string | undefined,
    range?: vscode.Range
  ): void => {
    if (rawValue === undefined || mergedRaw.has(name)) {
      return;
    }
    mergedRaw.set(name, {
      name,
      rawValue,
      sourceLabel: 'Maven built-in property',
      filePath: range ? normalizedCurrent : undefined,
      range,
      builtin: true,
    });
  };

  registerBuiltin('project.version', effectiveVersion, effectiveVersionRange);
  registerBuiltin('pom.version', effectiveVersion, effectiveVersionRange);
  registerBuiltin('version', effectiveVersion, effectiveVersionRange);
  registerBuiltin('project.groupId', effectiveGroupId, effectiveGroupIdRange);
  registerBuiltin('pom.groupId', effectiveGroupId, effectiveGroupIdRange);
  registerBuiltin('groupId', effectiveGroupId, effectiveGroupIdRange);
  registerBuiltin('project.artifactId', effectiveArtifactId, effectiveArtifactIdRange);
  registerBuiltin('pom.artifactId', effectiveArtifactId, effectiveArtifactIdRange);
  registerBuiltin('artifactId', effectiveArtifactId, effectiveArtifactIdRange);
  registerBuiltin('project.packaging', currentPom.packaging ?? 'jar');
  registerBuiltin('project.name', currentPom.name);
  registerBuiltin('project.basedir', basedir);
  registerBuiltin('basedir', basedir);
  registerBuiltin('project.build.directory', path.join(basedir, 'target'));
  registerBuiltin('project.build.outputDirectory', path.join(basedir, 'target', 'classes'));
  registerBuiltin('project.build.sourceDirectory', path.join(basedir, 'src', 'main', 'java'));
  registerBuiltin('project.parent.version', currentPom.parent?.version, currentPom.parent?.range);
  registerBuiltin('project.parent.groupId', currentPom.parent?.groupId, currentPom.parent?.range);
  registerBuiltin('project.parent.artifactId', currentPom.parent?.artifactId, currentPom.parent?.range);
  registerBuiltin('user.home', os.homedir());

  const resolvedMap = new Map<string, PomPropertyEntry>();
  for (const [key, def] of mergedRaw.entries()) {
    const resolvedValue = interpolateValue(def.rawValue, mergedRaw, new Set([key]));
    resolvedMap.set(key, {
      name: def.name,
      rawValue: def.rawValue,
      resolvedValue,
      sourceLabel: def.sourceLabel,
      filePath: def.filePath,
      range: def.range,
      builtin: def.builtin,
    });
  }

  return resolvedMap;
}

interface PropertyRefAtPosition {
  name: string;
  range: vscode.Range;
}

function findPropertyRefAtPosition(
  doc: vscode.TextDocument,
  position: vscode.Position
): PropertyRefAtPosition | undefined {
  const lineText = doc.lineAt(position.line).text;
  const regex = /\$\{([^${}\r\n]+)\}/g;
  let match: RegExpExecArray | null;
  while ((match = regex.exec(lineText)) !== null) {
    const start = match.index;
    const end = match.index + match[0].length;
    if (position.character >= start && position.character <= end) {
      return {
        name: match[1].trim(),
        range: new vscode.Range(position.line, start, position.line, end),
      };
    }
  }
  return undefined;
}

function findCompletionContext(
  doc: vscode.TextDocument,
  position: vscode.Position
): { prefix: string; replaceRange: vscode.Range; needsClosingBrace: boolean } | undefined {
  const lineText = doc.lineAt(position.line).text;
  const before = lineText.slice(0, position.character);
  const openIdx = before.lastIndexOf('${');
  if (openIdx < 0) {
    return undefined;
  }
  const between = before.slice(openIdx + 2);
  if (between.includes('}') || between.includes('$')) {
    return undefined;
  }
  const after = lineText.slice(position.character);
  const closeIdx = after.indexOf('}');
  const hasClosingBrace = closeIdx >= 0 && !after.slice(0, closeIdx).includes('${');
  const replaceEnd = hasClosingBrace ? position.character + closeIdx : position.character;
  return {
    prefix: between,
    replaceRange: new vscode.Range(position.line, openIdx + 2, position.line, replaceEnd),
    needsClosingBrace: !hasClosingBrace,
  };
}

interface PomNavigationTarget {
  kind: 'module' | 'parent' | 'dependency';
  label: string;
  originRange: vscode.Range;
  targetFile: string;
  targetRange: vscode.Range;
}

function isPosInRange(pos: vscode.Position, range: vscode.Range): boolean {
  if (pos.line < range.start.line || pos.line > range.end.line) return false;
  if (pos.line === range.start.line && pos.character < range.start.character) return false;
  if (pos.line === range.end.line && pos.character > range.end.character) return false;
  return true;
}

function resolveReactorModulePom(
  currentPomPath: string,
  groupId: string | undefined,
  artifactId: string,
  workspaces: WorkspaceContext[]
): { pomPath: string; targetRange?: vscode.Range } | undefined {
  const normCurrent = path.resolve(currentPomPath);
  const candidatePoms: string[] = [];
  const seen = new Set<string>();
  const addPom = (p: string): void => {
    const resolved = path.resolve(p);
    const key = process.platform === 'win32' ? resolved.toLowerCase() : resolved;
    if (!seen.has(key) && fs.existsSync(resolved) && fs.statSync(resolved).isFile()) {
      seen.add(key);
      candidatePoms.push(resolved);
    }
  };

  // 1. Loaded Maven WorkspaceContext modules
  for (const ws of workspaces) {
    for (const mod of ws.modules ?? []) {
      const modPom = path.join(mod.rootDir, 'pom.xml');
      if (mod.name === artifactId || path.basename(mod.rootDir) === artifactId) {
        if (!groupId || !mod.groupId || mod.groupId === groupId) {
          addPom(modPom);
        }
      }
    }
  }

  // 2. Fallback: inspect parent pom.xml <modules> on disk when workspace isn't synced yet
  const parentPomPath = path.resolve(path.dirname(normCurrent), '..', 'pom.xml');
  if (fs.existsSync(parentPomPath) && fs.statSync(parentPomPath).isFile()) {
    try {
      const parentRaw = fs.readFileSync(parentPomPath, 'utf8');
      const cleaned = stripXmlCommentsPreservingOffsets(parentRaw);
      const rootBody = findRootBody(cleaned, 'project');
      if (rootBody) {
        const parentChildren = parseDirectChildren(cleaned, rootBody.bodyStart, rootBody.bodyEnd);
        for (const child of parentChildren) {
          if (child.tagName === 'modules') {
            for (const modEl of parseDirectChildren(cleaned, child.contentStart, child.contentEnd)) {
              if (modEl.tagName !== 'module' || !modEl.text) continue;
              let modPath = path.resolve(path.dirname(parentPomPath), modEl.text);
              if (fs.existsSync(modPath) && fs.statSync(modPath).isDirectory()) {
                modPath = path.join(modPath, 'pom.xml');
              }
              addPom(modPath);
            }
          }
        }
      }
    } catch {
      // ignore unreadable parent pom
    }
  }

  for (const pomPath of candidatePoms) {
    if (path.resolve(pomPath) === normCurrent) continue;
    try {
      const raw = fs.readFileSync(pomPath, 'utf8');
      const parsed = parsePomText(pomPath, raw, path.basename(path.dirname(pomPath)), new Set());
      const effectiveGroup = parsed.groupId || parsed.parent?.groupId;
      if (parsed.artifactId === artifactId && (!groupId || !effectiveGroup || effectiveGroup === groupId)) {
        return { pomPath, targetRange: parsed.artifactIdRange };
      }
    } catch {
      // ignore unreadable sibling pom
    }
  }
  return undefined;
}

function interpolateMaybe(raw: string | undefined, props: Map<string, PomPropertyEntry>): string | undefined {
  if (!raw) return undefined;
  return raw.replace(PROPERTY_REF_REGEX, (full, key: string) => {
    const hit = props.get(key.trim());
    return hit ? hit.resolvedValue : full;
  });
}

function findPomNavigationTargetAtPosition(
  doc: vscode.TextDocument,
  position: vscode.Position,
  workspaces: WorkspaceContext[]
): PomNavigationTarget | undefined {
  const rawText = doc.getText();
  const cleaned = stripXmlCommentsPreservingOffsets(rawText);
  const lineStarts = buildLineStarts(rawText);
  const rootBody = findRootBody(cleaned, 'project');
  if (!rootBody) return undefined;

  const topChildren = parseDirectChildren(cleaned, rootBody.bodyStart, rootBody.bodyEnd);
  const docDir = path.dirname(doc.uri.fsPath);
  let cachedProps: Map<string, PomPropertyEntry> | undefined;
  const getProps = (): Map<string, PomPropertyEntry> => {
    if (!cachedProps) {
      cachedProps = resolvePomPropertiesForDocument(doc.uri.fsPath, rawText);
    }
    return cachedProps;
  };

  const checkModulesBlock = (modulesEl: DirectChildElement): PomNavigationTarget | undefined => {
    for (const modEl of parseDirectChildren(cleaned, modulesEl.contentStart, modulesEl.contentEnd)) {
      if (modEl.tagName !== 'module' || !modEl.text) continue;
      const contentRange = rangeFromOffsets(lineStarts, modEl.contentStart, modEl.contentEnd);
      if (!isPosInRange(position, contentRange)) continue;
      let target = path.resolve(docDir, modEl.text);
      if (fs.existsSync(target) && fs.statSync(target).isDirectory()) {
        target = path.join(target, 'pom.xml');
      }
      if (fs.existsSync(target) && fs.statSync(target).isFile()) {
        return {
          kind: 'module',
          label: modEl.text,
          originRange: contentRange,
          targetFile: target,
          targetRange: new vscode.Range(0, 0, 0, 0),
        };
      }
    }
    return undefined;
  };

  const checkDependenciesBlock = (depsEl: DirectChildElement): PomNavigationTarget | undefined => {
    for (const depEl of parseDirectChildren(cleaned, depsEl.contentStart, depsEl.contentEnd)) {
      if (depEl.tagName !== 'dependency') continue;
      const depRange = rangeFromOffsets(lineStarts, depEl.tagStart, depEl.tagEnd);
      if (!isPosInRange(position, depRange)) continue;
      const depChildren = parseDirectChildren(cleaned, depEl.contentStart, depEl.contentEnd);
      let groupEl: DirectChildElement | undefined;
      let artifactEl: DirectChildElement | undefined;
      for (const dc of depChildren) {
        if (dc.tagName === 'groupId') groupEl = dc;
        else if (dc.tagName === 'artifactId') artifactEl = dc;
      }
      if (!artifactEl?.text) continue;
      const artifactRange = rangeFromOffsets(lineStarts, artifactEl.contentStart, artifactEl.contentEnd);
      const groupRange = groupEl
        ? rangeFromOffsets(lineStarts, groupEl.contentStart, groupEl.contentEnd)
        : undefined;
      const hitRange = isPosInRange(position, artifactRange)
        ? artifactRange
        : groupRange && isPosInRange(position, groupRange)
          ? groupRange
          : undefined;
      if (!hitRange) continue;

      const props = getProps();
      const resolvedArtifact = interpolateMaybe(artifactEl.text, props);
      const resolvedGroup = interpolateMaybe(groupEl?.text, props);
      if (!resolvedArtifact || resolvedArtifact.includes('${')) continue;
      const sibling = resolveReactorModulePom(doc.uri.fsPath, resolvedGroup, resolvedArtifact, workspaces);
      if (sibling) {
        return {
          kind: 'dependency',
          label: resolvedGroup ? `${resolvedGroup}:${resolvedArtifact}` : resolvedArtifact,
          originRange: hitRange,
          targetFile: sibling.pomPath,
          targetRange: sibling.targetRange ?? new vscode.Range(0, 0, 0, 0),
        };
      }
    }
    return undefined;
  };

  for (const child of topChildren) {
    if (child.tagName === 'modules') {
      const hit = checkModulesBlock(child);
      if (hit) return hit;
    } else if (child.tagName === 'parent') {
      const parentRange = rangeFromOffsets(lineStarts, child.tagStart, child.tagEnd);
      if (!isPosInRange(position, parentRange)) continue;
      const parentChildren = parseDirectChildren(cleaned, child.contentStart, child.contentEnd);
      const parentInfo: ParsedPomParent = { range: parentRange };
      let hitRange: vscode.Range | undefined;
      for (const pc of parentChildren) {
        if (pc.tagName === 'groupId') parentInfo.groupId = pc.text;
        else if (pc.tagName === 'artifactId') parentInfo.artifactId = pc.text;
        else if (pc.tagName === 'version') parentInfo.version = pc.text;
        else if (pc.tagName === 'relativePath') {
          if (pc.selfClosing || pc.text === '') {
            parentInfo.hasExplicitEmptyRelativePath = true;
            parentInfo.relativePath = '';
          } else {
            parentInfo.relativePath = pc.text;
          }
        }
        if (pc.tagName === 'artifactId' || pc.tagName === 'groupId' || pc.tagName === 'relativePath') {
          const r = rangeFromOffsets(lineStarts, pc.contentStart, pc.contentEnd);
          if (isPosInRange(position, r)) {
            hitRange = r;
          }
        }
      }
      if (hitRange) {
        const settingsProps = parseSettingsXmlProperties(
          getEffectiveSettingsPath(),
          getConfiguredActiveProfiles()
        );
        const resolved = resolveParentPomPath(
          doc.uri.fsPath,
          parentInfo,
          getEffectiveLocalRepo(settingsProps.localRepository)
        );
        if (resolved) {
          return {
            kind: 'parent',
            label: parentInfo.artifactId || parentInfo.relativePath || 'parent',
            originRange: hitRange,
            targetFile: resolved.path,
            targetRange: new vscode.Range(0, 0, 0, 0),
          };
        }
      }
    } else if (child.tagName === 'dependencies') {
      const hit = checkDependenciesBlock(child);
      if (hit) return hit;
    } else if (child.tagName === 'dependencyManagement') {
      for (const dmChild of parseDirectChildren(cleaned, child.contentStart, child.contentEnd)) {
        if (dmChild.tagName === 'dependencies') {
          const hit = checkDependenciesBlock(dmChild);
          if (hit) return hit;
        }
      }
    } else if (child.tagName === 'profiles') {
      for (const profileEl of parseDirectChildren(cleaned, child.contentStart, child.contentEnd)) {
        if (profileEl.tagName !== 'profile') continue;
        for (const pc of parseDirectChildren(cleaned, profileEl.contentStart, profileEl.contentEnd)) {
          if (pc.tagName === 'modules') {
            const hit = checkModulesBlock(pc);
            if (hit) return hit;
          } else if (pc.tagName === 'dependencies') {
            const hit = checkDependenciesBlock(pc);
            if (hit) return hit;
          }
        }
      }
    }
  }
  return undefined;
}

export function registerPomIntellisense(
  context: vscode.ExtensionContext,
  deps?: PomIntellisenseDeps
): void {
  const selector: vscode.DocumentSelector = [
    { scheme: 'file', pattern: '**/pom.xml' },
  ];

  const hoverProvider: vscode.HoverProvider = {
    provideHover(doc, position) {
      const ref = findPropertyRefAtPosition(doc, position);
      if (ref) {
        const props = resolvePomPropertiesForDocument(doc.uri.fsPath, doc.getText());
        const entry = props.get(ref.name);
        const md = new vscode.MarkdownString();
        if (!entry) {
          md.appendMarkdown(`**Maven property** \`\${${ref.name}}\`\n\n`);
          md.appendMarkdown(`⚠️ Unresolved property (not found in \`pom.xml\`, parent POMs, or \`settings.xml\`).`);
          return new vscode.Hover(md, ref.range);
        }
        md.appendMarkdown(`**Maven property** \`${entry.name}\` = \`${entry.resolvedValue}\``);
        if (entry.rawValue !== entry.resolvedValue) {
          md.appendMarkdown(`\n\nRaw expression: \`${entry.rawValue}\``);
        }
        const lineInfo = entry.range ? `:${entry.range.start.line + 1}` : '';
        md.appendMarkdown(`\n\nDefined in: \`${entry.sourceLabel}${lineInfo}\``);
        return new vscode.Hover(md, ref.range);
      }

      const nav = findPomNavigationTargetAtPosition(doc, position, deps?.getWorkspaces() ?? []);
      if (nav) {
        const rel = path.relative(path.dirname(doc.uri.fsPath), nav.targetFile).replace(/\\/g, '/');
        const title =
          nav.kind === 'module'
            ? 'Maven Submodule'
            : nav.kind === 'parent'
              ? 'Maven Parent POM'
              : 'Maven Reactor Module';
        const md = new vscode.MarkdownString();
        md.appendMarkdown(`**${title}** \`${nav.label}\`\n\n`);
        md.appendMarkdown(`POM: \`${rel}\``);
        return new vscode.Hover(md, nav.originRange);
      }
      return undefined;
    },
  };

  const definitionProvider: vscode.DefinitionProvider = {
    provideDefinition(doc, position) {
      const ref = findPropertyRefAtPosition(doc, position);
      if (ref) {
        const props = resolvePomPropertiesForDocument(doc.uri.fsPath, doc.getText());
        const entry = props.get(ref.name);
        if (!entry || !entry.filePath || !entry.range) {
          return undefined;
        }
        return new vscode.Location(vscode.Uri.file(entry.filePath), entry.range);
      }

      const nav = findPomNavigationTargetAtPosition(doc, position, deps?.getWorkspaces() ?? []);
      if (nav) {
        const link: vscode.LocationLink = {
          originSelectionRange: nav.originRange,
          targetUri: vscode.Uri.file(nav.targetFile),
          targetRange: nav.targetRange,
          targetSelectionRange: nav.targetRange,
        };
        return [link];
      }
      return undefined;
    },
  };

  const completionProvider: vscode.CompletionItemProvider = {
    provideCompletionItems(doc, position) {
      const ctx = findCompletionContext(doc, position);
      if (!ctx) {
        return undefined;
      }
      const props = resolvePomPropertiesForDocument(doc.uri.fsPath, doc.getText());
      const items: vscode.CompletionItem[] = [];
      for (const entry of props.values()) {
        const item = new vscode.CompletionItem(
          entry.name,
          entry.builtin ? vscode.CompletionItemKind.Constant : vscode.CompletionItemKind.Property
        );
        item.detail = entry.resolvedValue;
        item.documentation = new vscode.MarkdownString(
          `Value: \`${entry.resolvedValue}\`\n\nSource: \`${entry.sourceLabel}\``
        );
        item.range = ctx.replaceRange;
        item.insertText = ctx.needsClosingBrace ? `${entry.name}}` : entry.name;
        item.sortText = `${entry.builtin ? '1' : '0'}_${entry.name}`;
        items.push(item);
      }
      return items;
    },
  };

  context.subscriptions.push(
    vscode.languages.registerHoverProvider(selector, hoverProvider),
    vscode.languages.registerDefinitionProvider(selector, definitionProvider),
    vscode.languages.registerCompletionItemProvider(selector, completionProvider, '{', '$', '.')
  );
}

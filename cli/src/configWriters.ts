import { spawnSync } from 'node:child_process';
import { chmodSync, existsSync, mkdirSync, readdirSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { homedir, userInfo } from 'node:os';
import { basename, dirname, join, resolve } from 'node:path';
import { randomBytes } from 'node:crypto';

export type ClientName = 'claude' | 'codex' | 'opencode';
export type ClientSelection = ClientName | 'all';
export type ConfigScope = 'user' | 'project';

export interface WriterOptions {
  dryRun?: boolean;
  cwd?: string;
  homeDir?: string;
}

export interface ConfigWriteResult {
  client: ClientName;
  path: string;
  scope: ConfigScope;
  action: 'created' | 'updated' | 'unchanged' | 'removed' | 'missing';
  backupPath?: string;
  dryRun: boolean;
}

type JsonObject = Record<string, unknown>;

function isObject(value: unknown): value is JsonObject {
  return !!value && typeof value === 'object' && !Array.isArray(value);
}

function deepEqual(left: unknown, right: unknown): boolean {
  if (Object.is(left, right)) return true;
  if (Array.isArray(left) || Array.isArray(right)) {
    return Array.isArray(left) && Array.isArray(right)
      && left.length === right.length
      && left.every((entry, index) => deepEqual(entry, right[index]));
  }
  if (isObject(left) && isObject(right)) {
    const leftKeys = Object.keys(left);
    const rightKeys = Object.keys(right);
    return leftKeys.length === rightKeys.length
      && leftKeys.every((key) => Object.prototype.hasOwnProperty.call(right, key) && deepEqual(left[key], right[key]));
  }
  return false;
}

function readJsonObject(file: string): JsonObject {
  if (!existsSync(file)) return {};
  const raw = readFileSync(file, 'utf8');
  if (!raw.trim()) return {};
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch (error) {
    throw new Error(`cannot modify ${file}: existing JSON is invalid (${error instanceof Error ? error.message : String(error)})`);
  }
  if (!isObject(parsed)) {
    throw new Error(`cannot modify ${file}: existing JSON root must be an object`);
  }
  return parsed;
}

function cloneJsonObject(value: JsonObject): JsonObject {
  return JSON.parse(JSON.stringify(value)) as JsonObject;
}

type SpawnSyncForAcl = typeof spawnSync;

let spawnSyncForAcl: SpawnSyncForAcl = spawnSync;

export function __setAclSpawnSyncForTest(replacement?: SpawnSyncForAcl): void {
  spawnSyncForAcl = replacement ?? spawnSync;
}

function windowsOwnerPrincipal(): string {
  return process.env.USERNAME || userInfo().username;
}

function restrictFileToOwner(file: string): void {
  if (process.platform === 'win32') {
    const principal = `${windowsOwnerPrincipal()}:F`;
    try {
      const result = spawnSyncForAcl('icacls', [file, '/inheritance:r', '/grant:r', principal], {
        encoding: 'utf8',
        shell: false,
        windowsHide: true
      });
      const detail = result.error?.message || String(result.stderr || result.stdout || '').trim();
      if (result.error || result.status !== 0) {
        console.warn(`warning: could not tighten NTFS ACL on ${file} with icacls${detail ? `: ${detail}` : ''}`);
      }
    } catch (error) {
      console.warn(`warning: could not tighten NTFS ACL on ${file} with icacls: ${error instanceof Error ? error.message : String(error)}`);
    }
    return;
  }
  chmodSync(file, 0o600);
}

function restrictExistingBackupsToOwner(file: string): void {
  const directory = dirname(file);
  if (!existsSync(directory)) return;
  const prefix = `${basename(file)}.backup-`;
  for (const entry of readdirSync(directory)) {
    if (entry.startsWith(prefix)) restrictFileToOwner(join(directory, entry));
  }
}

function backupFile(file: string): string {
  const stamp = new Date().toISOString().replace(/[:.]/g, '-');
  let candidate = `${file}.backup-${stamp}`;
  let counter = 1;
  while (existsSync(candidate)) {
    candidate = `${file}.backup-${stamp}-${counter}`;
    counter += 1;
  }
  const temporary = `${candidate}.${process.pid}.${randomBytes(6).toString('hex')}.tmp`;
  try {
    writeFileSync(temporary, readFileSync(file), { mode: 0o600 });
    restrictFileToOwner(temporary);
    renameSync(temporary, candidate);
    restrictFileToOwner(candidate);
  } catch (error) {
    rmSync(temporary, { force: true });
    throw error;
  }
  return candidate;
}

function writeTextAtomic(file: string, contents: string): void {
  mkdirSync(dirname(file), { recursive: true });
  const temporary = join(dirname(file), `.${basename(file)}.${process.pid}.${randomBytes(6).toString('hex')}.tmp`);
  try {
    writeFileSync(temporary, contents, { encoding: 'utf8', mode: 0o600 });
    restrictFileToOwner(temporary);
    renameSync(temporary, file);
    restrictFileToOwner(file);
  } catch (error) {
    rmSync(temporary, { force: true });
    throw error;
  }
}

function writeJsonFile(file: string, value: JsonObject): void {
  writeTextAtomic(file, `${JSON.stringify(value, null, 2)}\n`);
}

function requireObject(parent: JsonObject, key: string, file: string): JsonObject {
  const existing = parent[key];
  if (existing === undefined) {
    const created: JsonObject = {};
    parent[key] = created;
    return created;
  }
  if (!isObject(existing)) {
    throw new Error(`cannot modify ${file}: "${key}" must be an object`);
  }
  return existing;
}

function updateJsonConfig(
  file: string,
  scope: ConfigScope,
  client: ClientName,
  dryRun: boolean,
  mutate: (root: JsonObject) => void
): ConfigWriteResult {
  const existed = existsSync(file);
  const before = readJsonObject(file);
  const after = cloneJsonObject(before);
  mutate(after);
  if (deepEqual(before, after)) {
    if (!dryRun && existed) {
      restrictFileToOwner(file);
      restrictExistingBackupsToOwner(file);
    }
    return { client, path: file, scope, action: 'unchanged', dryRun };
  }
  const action = existed ? 'updated' : 'created';
  let backupPath: string | undefined;
  if (!dryRun) {
    restrictExistingBackupsToOwner(file);
    if (existed) backupPath = backupFile(file);
    writeJsonFile(file, after);
  }
  return { client, path: file, scope, action, backupPath, dryRun };
}

function updateTextConfig(
  file: string,
  scope: ConfigScope,
  client: ClientName,
  dryRun: boolean,
  replacement: string | undefined
): ConfigWriteResult {
  const existed = existsSync(file);
  const before = existed ? readFileSync(file, 'utf8') : '';
  if (replacement === undefined || replacement === before) {
    if (!dryRun && existed) {
      restrictFileToOwner(file);
      restrictExistingBackupsToOwner(file);
    }
    return { client, path: file, scope, action: existed ? 'unchanged' : 'missing', dryRun };
  }
  const action = existed ? 'updated' : 'created';
  let backupPath: string | undefined;
  if (!dryRun) {
    restrictExistingBackupsToOwner(file);
    if (existed) backupPath = backupFile(file);
    writeTextAtomic(file, replacement);
  }
  return { client, path: file, scope, action, backupPath, dryRun };
}

function escapeTomlBasicString(value: string): string {
  const backslash = String.fromCharCode(92);
  return value
    .split(backslash).join(backslash + backslash)
    .split('"').join(backslash + '"')
    .split(String.fromCharCode(10)).join(backslash + 'n')
    .split(String.fromCharCode(13)).join(backslash + 'r')
    .split(String.fromCharCode(9)).join(backslash + 't');
}

function tomlTableKey(line: string): string | undefined {
  const trimmed = line.trim();
  if (!trimmed.startsWith('[') || trimmed.startsWith('[[')) return undefined;
  const end = trimmed.indexOf(']');
  if (end < 0) return undefined;
  return trimmed.slice(1, end).trim().replace(/\s*\.\s*/g, '.');
}

function isOverphoneTomlTable(key: string | undefined): boolean {
  return key === 'mcp_servers.overphone' || !!key?.startsWith('mcp_servers.overphone.');
}

function codexOverphoneBlock(url: string, token: string): string[] {
  return [
    '[mcp_servers.overphone]',
    `url = "${escapeTomlBasicString(url)}"`,
    `http_headers = { Authorization = "${escapeTomlBasicString(`Bearer ${token}`)}", "X-OverPhone-Agent-Name" = "codex" }`
  ];
}

function rewriteCodexSection(existing: string, replacementBlock: string[] | undefined): string | undefined {
  const normalized = existing.replace(/\r\n/g, '\n');
  const lines = normalized.length ? normalized.split('\n') : [];
  const output: string[] = [];
  let index = 0;
  let insertionIndex = -1;
  let found = false;

  while (index < lines.length) {
    const key = tomlTableKey(lines[index]);
    if (!isOverphoneTomlTable(key)) {
      output.push(lines[index]);
      index += 1;
      continue;
    }

    found = true;
    if (insertionIndex < 0) insertionIndex = output.length;
    index += 1;
    while (index < lines.length) {
      const nextKey = tomlTableKey(lines[index]);
      if (nextKey && !isOverphoneTomlTable(nextKey)) break;
      if (nextKey && isOverphoneTomlTable(nextKey)) {
        index += 1;
        continue;
      }
      index += 1;
    }
  }

  if (!found) {
    if (!replacementBlock) return undefined;
    while (output.length > 0 && output[output.length - 1] === '') output.pop();
    if (output.length > 0) output.push('');
    output.push(...replacementBlock);
    return `${output.join('\n')}\n`;
  }

  if (replacementBlock) {
    output.splice(insertionIndex, 0, ...replacementBlock);
  }
  const rendered = output.join('\n').replace(/\n{3,}/g, '\n\n');
  return `${rendered.replace(/\n*$/, '')}\n`;
}

function simpleTomlAssignmentKey(line: string): string | undefined {
  const trimmed = line.trim();
  if (!trimmed || trimmed.startsWith('#') || trimmed.startsWith('[')) return undefined;
  const equals = trimmed.indexOf('=');
  if (equals < 0) return undefined;
  let key = trimmed.slice(0, equals).trim();
  if ((key.startsWith('"') && key.endsWith('"')) || (key.startsWith("'") && key.endsWith("'"))) {
    key = key.slice(1, -1);
  }
  return key || undefined;
}

function newline(): string {
  return String.fromCharCode(10);
}

function normalizeLineEndings(value: string): string {
  return value.split(String.fromCharCode(13, 10)).join(newline());
}

function splitLines(value: string): string[] {
  return value.length ? value.split(newline()) : [];
}

function ensureTrailingNewline(value: string): string {
  let trimmed = value;
  while (trimmed.endsWith(newline())) trimmed = trimmed.slice(0, -1);
  return trimmed + newline();
}

export function upsertCodexToml(existing: string, url: string, token: string): string {
  const normalized = normalizeLineEndings(existing);
  const lines = splitLines(normalized);
  const block = codexOverphoneBlock(url, token);
  const target = 'mcp_servers.overphone';
  const headerIndex = lines.findIndex((line) => tomlTableKey(line) === target);

  if (headerIndex < 0) {
    while (lines.length > 0 && lines[lines.length - 1] === '') lines.pop();
    if (lines.length > 0) lines.push('');
    lines.push(...block);
    return lines.join(newline()) + newline();
  }

  let endIndex = headerIndex + 1;
  while (endIndex < lines.length && !tomlTableKey(lines[endIndex])) endIndex += 1;
  const preserved = lines
    .slice(headerIndex + 1, endIndex)
    .filter((line) => {
      const key = simpleTomlAssignmentKey(line);
      return key !== 'url' && key !== 'http_headers';
    });

  const output = [
    ...lines.slice(0, headerIndex + 1),
    ...block.slice(1),
    ...preserved,
    ...lines.slice(endIndex)
  ];
  return ensureTrailingNewline(output.join(newline()));
}

export function removeCodexTomlSection(existing: string): string | undefined {
  return rewriteCodexSection(existing, undefined);
}

function home(options: WriterOptions): string {
  return options.homeDir ?? homedir();
}

function cwdPath(options: WriterOptions): string {
  return options.cwd ?? process.cwd();
}

export function claudeConfigPath(scope: ConfigScope, options: WriterOptions = {}): string {
  return scope === 'project'
    ? resolve(cwdPath(options), '.mcp.json')
    : join(home(options), '.claude.json');
}

export function codexConfigPath(options: WriterOptions = {}): string {
  return join(home(options), '.codex', 'config.toml');
}

export function openCodeConfigPath(scope: ConfigScope, options: WriterOptions = {}): string {
  return scope === 'project'
    ? resolve(cwdPath(options), 'opencode.json')
    : join(home(options), '.config', 'opencode', 'opencode.json');
}

export function buildClaudeOverPhoneConfig(url: string, token: string): JsonObject {
  return {
    type: 'http',
    url,
    headers: {
      Authorization: `Bearer ${token}`,
      'X-OverPhone-Agent-Name': 'claude-code'
    }
  };
}

export function buildOpenCodeOverPhoneConfig(url: string, token: string): JsonObject {
  return {
    type: 'remote',
    url,
    enabled: true,
    headers: {
      Authorization: `Bearer ${token}`,
      'X-OverPhone-Agent-Name': 'opencode'
    }
  };
}

export function writeClaudeConfig(url: string, token: string, scope: ConfigScope, options: WriterOptions = {}): ConfigWriteResult {
  const file = claudeConfigPath(scope, options);
  return updateJsonConfig(file, scope, 'claude', !!options.dryRun, (root) => {
    const servers = requireObject(root, 'mcpServers', file);
    servers.overphone = buildClaudeOverPhoneConfig(url, token);
  });
}

export function writeCodexConfig(url: string, token: string, options: WriterOptions = {}): ConfigWriteResult {
  const file = codexConfigPath(options);
  const existing = existsSync(file) ? readFileSync(file, 'utf8') : '';
  const replacement = upsertCodexToml(existing, url, token);
  return updateTextConfig(file, 'user', 'codex', !!options.dryRun, replacement);
}

export function writeOpenCodeConfig(url: string, token: string, scope: ConfigScope, options: WriterOptions = {}): ConfigWriteResult {
  const file = openCodeConfigPath(scope, options);
  return updateJsonConfig(file, scope, 'opencode', !!options.dryRun, (root) => {
    const servers = requireObject(root, 'mcp', file);
    servers.overphone = buildOpenCodeOverPhoneConfig(url, token);
  });
}

export function selectedClients(selection: ClientSelection): ClientName[] {
  return selection === 'all' ? ['claude', 'codex', 'opencode'] : [selection];
}

export function writeClientConfig(
  client: ClientName,
  url: string,
  token: string,
  scope: ConfigScope,
  options: WriterOptions = {}
): ConfigWriteResult {
  if (client === 'claude') return writeClaudeConfig(url, token, scope, options);
  if (client === 'codex') return writeCodexConfig(url, token, options);
  return writeOpenCodeConfig(url, token, scope, options);
}

export function writeClientConfigs(
  selection: ClientSelection,
  url: string,
  token: string,
  scope: ConfigScope,
  options: WriterOptions = {}
): ConfigWriteResult[] {
  return selectedClients(selection).map((client) => writeClientConfig(client, url, token, scope, options));
}

function removeJsonEntry(
  file: string,
  scope: ConfigScope,
  client: ClientName,
  parentKey: string,
  dryRun: boolean
): ConfigWriteResult {
  if (!existsSync(file)) {
    return { client, path: file, scope, action: 'missing', dryRun };
  }
  return updateJsonConfig(file, scope, client, dryRun, (root) => {
    const parent = root[parentKey];
    if (isObject(parent) && Object.prototype.hasOwnProperty.call(parent, 'overphone')) {
      delete parent.overphone;
    }
  });
}

export function disconnectClient(client: ClientName, options: WriterOptions = {}): ConfigWriteResult[] {
  const results: ConfigWriteResult[] = [];
  if (client === 'claude') {
    for (const scope of ['user', 'project'] as const) {
      results.push(removeJsonEntry(claudeConfigPath(scope, options), scope, client, 'mcpServers', !!options.dryRun));
    }
    return results;
  }

  if (client === 'opencode') {
    for (const scope of ['user', 'project'] as const) {
      results.push(removeJsonEntry(openCodeConfigPath(scope, options), scope, client, 'mcp', !!options.dryRun));
    }
    return results;
  }

  const file = codexConfigPath(options);
  if (!existsSync(file)) {
    return [{ client, path: file, scope: 'user', action: 'missing', dryRun: !!options.dryRun }];
  }
  const existing = readFileSync(file, 'utf8');
  const replacement = removeCodexTomlSection(existing);
  results.push(updateTextConfig(file, 'user', client, !!options.dryRun, replacement));
  return results;
}

export function disconnectClients(selection: ClientSelection, options: WriterOptions = {}): ConfigWriteResult[] {
  return selectedClients(selection).flatMap((client) => disconnectClient(client, options));
}

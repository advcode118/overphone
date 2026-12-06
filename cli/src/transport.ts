import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { assertAllowedHost, hostForUrl, isTailscaleIpv4, validateHost } from './hostGuard';

const execFileAsync = promisify(execFile);

export type ConnectMode = 'adb' | 'tailscale' | 'auto';
export type TransportKind = 'adb' | 'tailscale' | 'direct';

export interface ConnectTransportOptions {
  mode: ConnectMode;
  host?: string;
  port: number;
  serial?: string;
  dryRun?: boolean;
}

export interface Endpoint {
  host: string;
  port: number;
  transport: TransportKind;
  baseUrl: string;
  mcpUrl: string;
  serial?: string;
}

export interface CommandResult {
  stdout: string;
  stderr: string;
}

export interface JsonResponse<T = unknown> {
  status: number;
  body: T;
  text: string;
}

export interface ServerInfo {
  raw: unknown;
  ghostModeSupported?: boolean;
  bindHost?: string;
  port?: number;
  name?: string;
  version?: string;
}

function errorMessage(error: unknown): string {
  if (error instanceof Error) return error.message;
  return String(error);
}

export function maskToken(token: string): string {
  if (!token) return '<empty>';
  if (token.length <= 8) return `${token.slice(0, 2)}...`;
  const prefixLength = token.startsWith('dk_') ? 7 : 4;
  const prefix = token.slice(0, Math.min(prefixLength, token.length));
  const suffix = token.slice(-4);
  return `${prefix}...${suffix}`;
}

export function redactToken(text: string, token?: string): string {
  if (!token) return text;
  return text.split(token).join(maskToken(token));
}

export function redactSensitive<T>(value: T, token?: string): T {
  if (!token) return value;
  if (typeof value === 'string') return redactToken(value, token) as T;
  if (Array.isArray(value)) return value.map((entry) => redactSensitive(entry, token)) as T;
  if (value && typeof value === 'object') {
    const output: Record<string, unknown> = {};
    for (const [key, entry] of Object.entries(value as Record<string, unknown>)) {
      output[key] = redactSensitive(entry, token);
    }
    return output as T;
  }
  return value;
}

async function runCommand(command: string, args: string[], timeoutMs = 6000): Promise<CommandResult> {
  try {
    const result = await execFileAsync(command, args, {
      timeout: timeoutMs,
      maxBuffer: 1024 * 1024,
      windowsHide: true
    });
    return {
      stdout: String(result.stdout ?? ''),
      stderr: String(result.stderr ?? '')
    };
  } catch (error) {
    const err = error as NodeJS.ErrnoException & { stdout?: string | Buffer; stderr?: string | Buffer };
    const stderr = err.stderr ? String(err.stderr) : '';
    const stdout = err.stdout ? String(err.stdout) : '';
    const detail = (stderr || stdout || errorMessage(error)).trim();
    throw new Error(`${command} ${args.join(' ')} failed: ${detail}`);
  }
}

function adbArgs(serial: string | undefined, args: string[]): string[] {
  return serial ? ['-s', serial, ...args] : args;
}

export function parseAdbDevices(output: string, serial?: string): boolean {
  const rows = output.split(/\r?\n/).slice(1);
  return rows.some((row) => {
    const match = /^(\S+)\s+device\s*$/.exec(row.trim());
    if (!match) return false;
    return serial ? match[1] === serial : true;
  });
}

export async function checkAdbDevice(serial?: string): Promise<void> {
  const result = await runCommand('adb', ['devices']);
  if (!parseAdbDevices(result.stdout, serial)) {
    throw new Error(serial
      ? `ADB device "${serial}" is not connected and authorized`
      : 'no connected and authorized ADB devices found');
  }
}

export async function prepareAdbForward(port: number, serial?: string, dryRun = false): Promise<void> {
  await checkAdbDevice(serial);
  if (dryRun) return;
  const spec = `tcp:${port}`;
  await runCommand('adb', adbArgs(serial, ['forward', spec, spec]));
}

function objectValues(value: unknown): Record<string, unknown>[] {
  if (!value) return [];
  if (Array.isArray(value)) return value.filter((entry): entry is Record<string, unknown> => !!entry && typeof entry === 'object');
  if (typeof value === 'object') return Object.values(value as Record<string, unknown>).filter((entry): entry is Record<string, unknown> => !!entry && typeof entry === 'object');
  return [];
}

function firstTailscaleIp(entry: Record<string, unknown>): string | undefined {
  const ips = entry.TailscaleIPs ?? entry.tailscaleIPs ?? entry.tailscaleIps;
  if (!Array.isArray(ips)) return undefined;
  return ips.find((ip): ip is string => typeof ip === 'string' && isTailscaleIpv4(ip));
}

export interface TailscalePeerCandidate {
  ip: string;
  hostName?: string;
  os?: string;
  online: boolean;
}

export function listTailscalePeers(statusJson: unknown): TailscalePeerCandidate[] {
  if (!statusJson || typeof statusJson !== 'object') {
    throw new Error('tailscale status did not return a JSON object');
  }
  const root = statusJson as Record<string, unknown>;
  const peers = objectValues(root.Peer ?? root.peers ?? root.Peers);
  if (peers.length === 0) {
    throw new Error('tailscale status did not include any peers');
  }

  const candidates: TailscalePeerCandidate[] = [];
  for (const peer of peers) {
    const ip = firstTailscaleIp(peer);
    if (!ip) continue;
    const onlineValue = peer.Online ?? peer.online;
    const os = String(peer.OS ?? peer.os ?? '');
    const hostName = String(peer.HostName ?? peer.hostName ?? peer.DNSName ?? peer.dnsName ?? '');
    candidates.push({
      ip,
      hostName: hostName || undefined,
      os: os || undefined,
      online: onlineValue !== false
    });
  }

  return candidates.sort((a, b) => a.ip.localeCompare(b.ip));
}

function formatTailscalePeer(peer: TailscalePeerCandidate): string {
  const details = [peer.hostName, peer.os, peer.online ? 'online' : 'offline'].filter(Boolean).join(', ');
  return details ? `${peer.ip} (${details})` : peer.ip;
}

export function selectTailscaleHost(statusJson: unknown): string {
  const candidates = listTailscalePeers(statusJson);
  if (candidates.length === 0) {
    throw new Error('no Tailscale peer with a 100.64.0.0/10 address was found');
  }
  const discovered = candidates.slice(0, 10).map(formatTailscalePeer).join('; ');
  throw new Error(
    `automatic Tailscale peer selection is disabled because the wrong listener could receive the pairing token; ` +
    `select the phone explicitly with --host <tailscale-ip>. Discovered candidates: ${discovered}`
  );
}

export async function discoverTailscaleHost(): Promise<string> {
  const result = await runCommand('tailscale', ['status', '--json']);
  let parsed: unknown;
  try {
    parsed = JSON.parse(result.stdout);
  } catch {
    throw new Error('tailscale status --json returned invalid JSON');
  }
  return selectTailscaleHost(parsed);
}

function makeEndpoint(host: string, port: number, transport: TransportKind, serial?: string): Endpoint {
  const validHost = assertAllowedHost(host);
  const urlHost = hostForUrl(validHost);
  const baseUrl = `http://${urlHost}:${port}`;
  return {
    host: validHost,
    port,
    transport,
    serial,
    baseUrl,
    mcpUrl: `${baseUrl}/mcp`
  };
}

export async function resolveConnectEndpoint(options: ConnectTransportOptions): Promise<Endpoint> {
  if (options.serial && options.mode === 'tailscale') {
    throw new Error('--serial cannot be combined with --mode tailscale');
  }
  if (options.host && options.mode === 'adb') {
    throw new Error('--host cannot be combined with --mode adb; ADB always connects through 127.0.0.1 port forwarding');
  }

  if (options.host) {
    const host = assertAllowedHost(options.host);
    const transport: TransportKind = isTailscaleIpv4(host) ? 'tailscale' : 'direct';
    return makeEndpoint(host, options.port, transport);
  }

  const errors: string[] = [];
  if (options.mode === 'adb' || options.mode === 'auto') {
    try {
      await prepareAdbForward(options.port, options.serial, options.dryRun);
      return makeEndpoint('127.0.0.1', options.port, 'adb', options.serial);
    } catch (error) {
      const message = errorMessage(error);
      if (options.mode === 'adb' || options.serial) throw new Error(message);
      errors.push(`ADB: ${message}`);
    }
  }


  try {
    const host = await discoverTailscaleHost();
    return makeEndpoint(host, options.port, 'tailscale');
  } catch (error) {
    errors.push(`Tailscale: ${errorMessage(error)}`);
  }

  throw new Error(`Unable to establish a safe transport. ${errors.join('; ')}`);
}

export async function requestJson<T = unknown>(
  method: 'GET' | 'POST',
  url: string,
  token?: string,
  timeoutMs = 7000
): Promise<JsonResponse<T>> {
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const headers: Record<string, string> = { Accept: 'application/json' };
    if (token) headers.Authorization = `Bearer ${token}`;
    if (method === 'POST') headers['Content-Type'] = 'application/json';

    const response = await fetch(url, {
      method,
      headers,
      body: method === 'POST' ? '{}' : undefined,
      signal: controller.signal
    });
    const text = await response.text();
    let body: unknown = undefined;
    if (text.trim()) {
      try {
        body = JSON.parse(text);
      } catch {
        body = text;
      }
    }
    if (!response.ok) {
      const snippet = redactToken(text.replace(/\s+/g, ' ').trim().slice(0, 300), token);
      throw new Error(`${method} ${url} failed with HTTP ${response.status}${snippet ? `: ${snippet}` : ''}`);
    }
    return { status: response.status, body: body as T, text };
  } catch (error) {
    if (error instanceof Error && error.name === 'AbortError') {
      throw new Error(`${method} ${url} timed out after ${timeoutMs}ms`);
    }
    throw error;
  } finally {
    clearTimeout(timeout);
  }
}

function asRecord(value: unknown): Record<string, unknown> | undefined {
  return value && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : undefined;
}

function pick<T>(source: Record<string, unknown>, keys: string[], convert: (value: unknown) => T | undefined): T | undefined {
  for (const key of keys) {
    const converted = convert(source[key]);
    if (converted !== undefined) return converted;
  }
  return undefined;
}

function toBoolean(value: unknown): boolean | undefined {
  if (typeof value === 'boolean') return value;
  if (typeof value === 'string') {
    if (value.toLowerCase() === 'true') return true;
    if (value.toLowerCase() === 'false') return false;
  }
  return undefined;
}

function toNumber(value: unknown): number | undefined {
  if (typeof value === 'number' && Number.isFinite(value)) return value;
  if (typeof value === 'string' && /^\d+$/.test(value)) return Number(value);
  return undefined;
}

function toStringValue(value: unknown): string | undefined {
  return typeof value === 'string' && value.length > 0 ? value : undefined;
}

export function normalizeServerInfo(body: unknown): ServerInfo {
  const root = asRecord(body) ?? {};
  const nested = asRecord(root.server) ?? asRecord(root.device) ?? root;
  return {
    raw: body,
    ghostModeSupported: pick(nested, ['ghostModeSupported', 'ghost_mode_supported', 'ghostMode', 'ghost_mode'], toBoolean),
    bindHost: pick(nested, ['bindHost', 'bind_host', 'host'], toStringValue),
    port: pick(nested, ['port', 'serverPort', 'server_port'], toNumber),
    name: pick(nested, ['name', 'serverName', 'server_name'], toStringValue),
    version: pick(nested, ['version', 'serverVersion', 'server_version'], toStringValue)
  };
}

export async function verifyPairing(baseUrl: string, token: string): Promise<ServerInfo> {
  const response = await requestJson('POST', `${baseUrl}/api/pair/verify`, token);
  return normalizeServerInfo(response.body);
}

export async function fetchStatus(baseUrl: string, token?: string): Promise<JsonResponse> {
  return requestJson('GET', `${baseUrl}/api/status`, token);
}

export async function triggerKill(baseUrl: string, token?: string): Promise<JsonResponse> {
  try {
    return await requestJson('POST', `${baseUrl}/api/kill`, token);
  } catch (error) {
    // Older development builds exposed the route under its explicit kill-switch name.
    if (error instanceof Error && error.message.includes('HTTP 404')) {
      return requestJson('POST', `${baseUrl}/api/kill-switch`, token);
    }
    throw error;
  }
}

export function validatePort(port: number): number {
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error(`invalid port "${port}"; expected an integer from 1 to 65535`);
  }
  return port;
}

export function validateEndpointHost(host: string): string {
  const result = validateHost(host);
  if (!result.ok) throw new Error(`Unsafe host "${host}": ${result.reason}`);
  return result.host;
}

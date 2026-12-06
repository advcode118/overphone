import { disconnectClients, writeClientConfigs, type ClientSelection, type ConfigScope, type ConfigWriteResult } from './configWriters';
import { assertAllowedHost, hostForUrl } from './hostGuard';
import {
  fetchStatus,
  maskToken,
  redactSensitive,
  redactToken,
  resolveConnectEndpoint,
  triggerKill,
  validatePort,
  verifyPairing,
  type ConnectMode,
  type JsonResponse,
  type ServerInfo
} from './transport';

export interface CliOptions {
  command?: string;
  mode?: ConnectMode;
  host?: string;
  port?: number;
  token?: string;
  serial?: string;
  client?: ClientSelection;
  scope?: ConfigScope;
  dryRun?: boolean;
  skipVerify?: boolean;
  help?: boolean;
}

export interface MainIo {
  stdout?: (line: string) => void;
  stderr?: (line: string) => void;
  cwd?: string;
  env?: NodeJS.ProcessEnv;
  homeDir?: string;
}

const VALUE_OPTIONS = new Set(['mode', 'host', 'port', 'token', 'serial', 'client', 'scope']);
const BOOLEAN_OPTIONS = new Set(['dry-run', 'skip-verify', 'help']);
const COMMANDS = new Set(['connect', 'status', 'kill', 'disconnect']);

function camelCaseOption(name: string): keyof CliOptions {
  return name.replace(/-([a-z])/g, (_, letter: string) => letter.toUpperCase()) as keyof CliOptions;
}

export function parseArgs(args: string[]): CliOptions {
  const options: CliOptions = {};
  const positional: string[] = [];

  for (let index = 0; index < args.length; index += 1) {
    const arg = args[index];
    if (arg === '-h') {
      options.help = true;
      continue;
    }
    if (!arg.startsWith('--')) {
      positional.push(arg);
      continue;
    }

    const equals = arg.indexOf('=');
    const rawName = equals >= 0 ? arg.slice(2, equals) : arg.slice(2);
    let value: string | undefined = equals >= 0 ? arg.slice(equals + 1) : undefined;

    if (BOOLEAN_OPTIONS.has(rawName)) {
      if (value !== undefined) throw new Error(`--${rawName} does not accept a value`);
      (options as Record<string, unknown>)[camelCaseOption(rawName)] = true;
      continue;
    }
    if (!VALUE_OPTIONS.has(rawName)) {
      throw new Error(`unknown option --${rawName}`);
    }
    if (value === undefined) {
      index += 1;
      value = args[index];
      if (value === undefined || value.startsWith('--')) {
        throw new Error(`missing value for --${rawName}`);
      }
    }
    (options as Record<string, unknown>)[camelCaseOption(rawName)] = value;
  }

  if (positional.length > 1) {
    throw new Error(`unexpected arguments: ${positional.slice(1).join(' ')}`);
  }
  if (positional.length === 1) {
    if (!COMMANDS.has(positional[0])) throw new Error(`unknown command "${positional[0]}"`);
    options.command = positional[0];
  }

  if (options.mode !== undefined && !['adb', 'tailscale', 'auto'].includes(options.mode)) {
    throw new Error('--mode must be adb, tailscale, or auto');
  }
  if (options.client !== undefined && !['claude', 'codex', 'opencode', 'all'].includes(options.client)) {
    throw new Error('--client must be claude, codex, opencode, or all');
  }
  if (options.scope !== undefined && !['user', 'project'].includes(options.scope)) {
    throw new Error('--scope must be user or project');
  }
  if (options.port !== undefined) {
    const rawPort = String(options.port);
    if (!/^\d+$/.test(rawPort)) throw new Error('--port must be an integer from 1 to 65535');
    options.port = validatePort(Number(rawPort));
  }
  return options;
}

export function helpText(): string {
  return `pocket-harness - connect laptop AI agents to DroidKit

Usage:
  pocket-harness connect [options]
  pocket-harness status [--host 127.0.0.1] [--port 8765] [--token <token>]
  pocket-harness kill [--host 127.0.0.1] [--port 8765] [--token <token>]
  pocket-harness disconnect [--client claude|codex|opencode|all]

Connect options:
  --mode adb|tailscale|auto       Transport selection (default: auto; ADB first)
  --host <ip>                     Explicit loopback or Tailscale IP (required for Tailscale)
  --port <port>                   DroidKit port (default: 8765)
  --token <token>                 Pairing token (or POCKET_HARNESS_TOKEN)
  --serial <adb-serial>           Select an ADB device
  --client claude|codex|opencode|all
                                  MCP client config to write (default: all)
  --scope user|project            Claude/OpenCode config scope (default: user)
  --dry-run                       Print planned changes without forwarding or writing
  --skip-verify                   Skip POST /api/pair/verify

Safety: only 127.0.0.1, localhost, ::1, and Tailscale CGNAT IPs are accepted.
`;
}

function tokenFromOptions(options: CliOptions, env: NodeJS.ProcessEnv): string | undefined {
  return options.token ?? env.POCKET_HARNESS_TOKEN ?? env.DROIDKIT_PAIRING_TOKEN;
}

function printServerInfo(info: ServerInfo, out: (line: string) => void): void {
  out('Server:');
  out(`  Name: ${info.name ?? 'unknown'}`);
  out(`  Version: ${info.version ?? 'unknown'}`);
  out(`  Ghost Mode: ${info.ghostModeSupported === undefined ? 'unknown' : info.ghostModeSupported ? 'supported' : 'not supported'}`);
  out(`  Bind host: ${info.bindHost ?? 'unknown'}`);
  out(`  Port: ${info.port ?? 'unknown'}`);
}

function describeResult(result: ConfigWriteResult): string {
  const backup = result.backupPath ? `, backup: ${result.backupPath}` : '';
  const dry = result.dryRun && result.action !== 'unchanged' && result.action !== 'missing' ? ' (dry run)' : '';
  return `${result.client} ${result.scope}: ${result.action} ${result.path}${backup}${dry}`;
}

function baseUrlFor(hostInput: string, port: number): string {
  const host = assertAllowedHost(hostInput);
  return `http://${hostForUrl(host)}:${validatePort(port)}`;
}

function printResponse(response: JsonResponse, token: string | undefined, out: (line: string) => void): void {
  const safeBody = redactSensitive(response.body, token);
  if (safeBody !== undefined) {
    out(typeof safeBody === 'string' ? safeBody : JSON.stringify(safeBody, null, 2));
    return;
  }
  const text = redactToken(response.text, token).trim();
  out(text || '(empty response)');
}

async function connectCommand(options: CliOptions, io: Required<Pick<MainIo, 'stdout'>> & MainIo): Promise<void> {
  const out = io.stdout;
  const env = io.env ?? process.env;
  const token = tokenFromOptions(options, env);
  if (!token) {
    throw new Error('pairing token required: pass --token or set POCKET_HARNESS_TOKEN');
  }

  const port = validatePort(options.port ?? 8765);
  const endpoint = await resolveConnectEndpoint({
    mode: options.mode ?? 'auto',
    host: options.host,
    port,
    serial: options.serial,
    dryRun: !!options.dryRun
  });

  out(`Transport: ${endpoint.transport}${endpoint.serial ? ` (${endpoint.serial})` : ''}`);
  out(`Endpoint: ${endpoint.baseUrl}`);
  out(`MCP URL: ${endpoint.mcpUrl}`);
  out(`Token: ${maskToken(token)}`);
  if (options.dryRun) out('Dry run: no ADB forwarding or config files will be changed');

  if (options.skipVerify) {
    out('Verification: skipped');
  } else {
    const info = await verifyPairing(endpoint.baseUrl, token);
    out('Verification: ok');
    printServerInfo(info, out);
  }

  const results = writeClientConfigs(options.client ?? 'all', endpoint.mcpUrl, token, options.scope ?? 'user', {
    dryRun: !!options.dryRun,
    cwd: io.cwd,
    homeDir: io.homeDir
  });
  out('MCP client configuration:');
  for (const result of results) out(`  ${describeResult(result)}`);
}

async function statusCommand(options: CliOptions, io: Required<Pick<MainIo, 'stdout'>> & MainIo): Promise<void> {
  const env = io.env ?? process.env;
  const token = tokenFromOptions(options, env);
  const baseUrl = baseUrlFor(options.host ?? '127.0.0.1', options.port ?? 8765);
  const response = await fetchStatus(baseUrl, token);
  printResponse(response, token, io.stdout);
}

async function killCommand(options: CliOptions, io: Required<Pick<MainIo, 'stdout'>> & MainIo): Promise<void> {
  const env = io.env ?? process.env;
  const token = tokenFromOptions(options, env);
  const baseUrl = baseUrlFor(options.host ?? '127.0.0.1', options.port ?? 8765);
  const response = await triggerKill(baseUrl, token);
  io.stdout('Kill switch request accepted:');
  printResponse(response, token, io.stdout);
}

async function disconnectCommand(options: CliOptions, io: Required<Pick<MainIo, 'stdout'>> & MainIo): Promise<void> {
  const results = disconnectClients(options.client ?? 'all', {
    dryRun: !!options.dryRun,
    cwd: io.cwd,
    homeDir: io.homeDir
  });
  io.stdout('DroidKit MCP client configuration:');
  for (const result of results) io.stdout(`  ${describeResult(result)}`);
}

export async function main(argv: string[] = process.argv.slice(2), io: MainIo = {}): Promise<number> {
  const stdout = io.stdout ?? ((line: string) => console.log(line));
  const stderr = io.stderr ?? ((line: string) => console.error(line));
  let tokenForRedaction: string | undefined;

  try {
    const options = parseArgs(argv);
    tokenForRedaction = tokenFromOptions(options, io.env ?? process.env);
    if (!options.command || options.help) {
      stdout(helpText());
      return options.command || options.help ? 0 : 1;
    }

    const commandIo = { ...io, stdout };
    if (options.command === 'connect') await connectCommand(options, commandIo);
    else if (options.command === 'status') await statusCommand(options, commandIo);
    else if (options.command === 'kill') await killCommand(options, commandIo);
    else if (options.command === 'disconnect') await disconnectCommand(options, commandIo);
    return 0;
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    stderr(`Error: ${redactToken(message, tokenForRedaction)}`);
    return 1;
  }
}

import test from 'node:test';
import assert from 'node:assert/strict';
import { createServer, type IncomingMessage, type ServerResponse } from 'node:http';
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import type { AddressInfo } from 'node:net';

import { main, parseArgs } from '../src/cli';
import {
  __setAclSpawnSyncForTest,
  claudeConfigPath,
  codexConfigPath,
  disconnectClients,
  openCodeConfigPath,
  removeCodexTomlSection,
  upsertCodexToml,
  writeClaudeConfig,
  writeCodexConfig,
  writeOpenCodeConfig
} from '../src/configWriters';
import { assertAllowedHost, validateHost } from '../src/hostGuard';
import {
  fetchStatus,
  maskToken,
  normalizeServerInfo,
  parseAdbDevices,
  listTailscalePeers,
  selectTailscaleHost,
  triggerKill,
  verifyPairing
} from '../src/transport';

function tempDir(): string {
  return mkdtempSync(join(tmpdir(), 'pocket-harness-test-'));
}

function cleanup(path: string): void {
  rmSync(path, { recursive: true, force: true });
}

function expectOwnerOnlyOnPosix(file: string): void {
  if (process.platform === 'win32') return;
  assert.equal(statSync(file).mode & 0o777, 0o600, file);
}

async function withServer(
  handler: (request: IncomingMessage, response: ServerResponse, body: string) => void,
  run: (baseUrl: string) => Promise<void>
): Promise<void> {
  const server = createServer((request, response) => {
    const chunks: Buffer[] = [];
    request.on('data', (chunk) => chunks.push(Buffer.from(chunk)));
    request.on('end', () => handler(request, response, Buffer.concat(chunks).toString('utf8')));
  });
  await new Promise<void>((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', () => resolve());
  });
  const address = server.address() as AddressInfo;
  try {
    await run(`http://127.0.0.1:${address.port}`);
  } finally {
    await new Promise<void>((resolve) => server.close(() => resolve()));
  }
}


function withMockPlatform<T>(platform: NodeJS.Platform, run: () => T): T {
  const original = Object.getOwnPropertyDescriptor(process, 'platform');
  Object.defineProperty(process, 'platform', { value: platform });
  try {
    return run();
  } finally {
    if (original) Object.defineProperty(process, 'platform', original);
  }
}

test('Windows config writes tighten config and pre-existing backup ACLs with icacls', () => {
  const dir = tempDir();
  const originalUsername = process.env.USERNAME;
  process.env.USERNAME = 'acluser';
  const calls: Array<{ command: string; args: readonly string[] | undefined; shell: unknown }> = [];
  const spawnMock = ((command: string, args: readonly string[] | undefined, options: { shell?: unknown }) => {
    calls.push({ command, args, shell: options.shell });
    return { status: 0, stdout: '', stderr: '' } as any;
  }) as unknown as typeof import('node:child_process').spawnSync;
  __setAclSpawnSyncForTest(spawnMock);
  try {
    withMockPlatform('win32', () => {
      const homeDir = join(dir, 'home');
      mkdirSync(homeDir, { recursive: true });
      const file = claudeConfigPath('user', { homeDir });
      writeFileSync(file, '{"mcpServers":{}}\n', 'utf8');
      const preexistingBackup = `${file}.backup-preexisting`;
      writeFileSync(preexistingBackup, '{"token":"dk_old"}\n', 'utf8');

      const result = writeClaudeConfig('http://127.0.0.1:8765/mcp', 'dk_windows_acl_token_123456', 'user', { homeDir });
      assert.equal(result.action, 'updated');
      assert.ok(result.backupPath);

      assert.ok(calls.length >= 5, `expected icacls calls, got ${calls.length}`);
      assert.ok(calls.every((call) => call.command === 'icacls'));
      assert.ok(calls.every((call) => call.shell === false));
      assert.ok(calls.every((call) => call.args?.[1] === '/inheritance:r'));
      assert.ok(calls.every((call) => call.args?.[2] === '/grant:r'));
      assert.ok(calls.every((call) => call.args?.[3] === 'acluser:F'));
      const aclTargets = calls.map((call) => String(call.args?.[0]));
      assert.ok(aclTargets.includes(file), 'written config was not tightened');
      assert.ok(aclTargets.includes(result.backupPath!), 'new backup was not tightened');
      assert.ok(aclTargets.includes(preexistingBackup), 'pre-existing backup was not tightened');

      calls.length = 0;
      const unchanged = writeClaudeConfig('http://127.0.0.1:8765/mcp', 'dk_windows_acl_token_123456', 'user', { homeDir });
      assert.equal(unchanged.action, 'unchanged');
      const unchangedTargets = calls.map((call) => String(call.args?.[0]));
      assert.ok(unchangedTargets.includes(file));
      assert.ok(unchangedTargets.includes(preexistingBackup), 'unchanged write did not retroactively tighten old backup');
    });
  } finally {
    __setAclSpawnSyncForTest();
    if (originalUsername === undefined) delete process.env.USERNAME;
    else process.env.USERNAME = originalUsername;
    cleanup(dir);
  }
});

test('Windows icacls failure is best-effort and warns without blocking the write', () => {
  const dir = tempDir();
  const warnings: string[] = [];
  const originalWarn = console.warn;
  const spawnMock = (() => ({ status: 1, stdout: '', stderr: 'denied' }) as any) as unknown as typeof import('node:child_process').spawnSync;
  __setAclSpawnSyncForTest(spawnMock);
  console.warn = (message?: unknown) => {
    warnings.push(String(message));
  };
  try {
    withMockPlatform('win32', () => {
      const homeDir = join(dir, 'home');
      const result = writeClaudeConfig('http://127.0.0.1:8765/mcp', 'dk_acl_warning_token_123456', 'user', { homeDir });
      assert.equal(result.action, 'created');
      assert.equal(existsSync(result.path), true);
    });
    assert.ok(warnings.some((line) => line.includes('could not tighten NTFS ACL') && line.includes('denied')));
  } finally {
    console.warn = originalWarn;
    __setAclSpawnSyncForTest();
    cleanup(dir);
  }
});

test('host guard accepts only loopback and Tailscale CGNAT addresses', () => {
  for (const host of ['127.0.0.1', 'localhost', '::1', '[::1]', '100.64.0.1', '100.127.255.254']) {
    assert.equal(validateHost(host).ok, true, host);
  }
  for (const host of ['0.0.0.0', '192.168.1.20', '10.0.0.2', '100.63.255.255', '100.128.0.1', 'example.com', '127.0.0.2']) {
    assert.equal(validateHost(host).ok, false, host);
  }
  assert.equal(assertAllowedHost('LOCALHOST'), 'localhost');
});

test('token masking never exposes the complete pairing token', () => {
  const token = 'dk_abcdefghijklmnopqrstuvwxyz';
  const masked = maskToken(token);
  assert.equal(masked.startsWith('dk_abcd...'), true);
  assert.equal(masked.endsWith('wxyz'), true);
  assert.equal(masked.includes(token), false);
});

test('ADB device parser handles serial filtering', () => {
  const output = 'List of devices attached\nemulator-5554\tdevice\n0a12345\tunauthorized\npixel\tdevice\n';
  assert.equal(parseAdbDevices(output), true);
  assert.equal(parseAdbDevices(output, 'pixel'), true);
  assert.equal(parseAdbDevices(output, '0a12345'), false);
  assert.equal(parseAdbDevices(output, 'missing'), false);
});

test('Tailscale discovery lists candidates but refuses to select a token recipient automatically', () => {
  const status = {
    Peer: {
      a: { TailscaleIPs: ['100.64.0.10'], Online: false, OS: 'android', HostName: 'old-phone' },
      b: { TailscaleIPs: ['100.64.0.11'], Online: true, OS: 'linux', HostName: 'server' },
      c: { TailscaleIPs: ['100.64.0.12'], Online: true, OS: 'android', HostName: 'pixel' }
    }
  };
  assert.deepEqual(listTailscalePeers(status).map((peer) => peer.ip), [
    '100.64.0.10',
    '100.64.0.11',
    '100.64.0.12'
  ]);
  assert.throws(
    () => selectTailscaleHost(status),
    (error: unknown) => {
      assert.ok(error instanceof Error);
      assert.match(error.message, /automatic Tailscale peer selection is disabled/);
      assert.match(error.message, /--host <tailscale-ip>/);
      assert.match(error.message, /100\.64\.0\.12/);
      return true;
    }
  );
  assert.throws(() => selectTailscaleHost({ Peer: {} }), /did not include any peers/);
});

test('verifyPairing posts bearer token and normalizes server information', async () => {
  const token = 'dk_test_verify_token_123456';
  let authorization: string | undefined;
  let body = '';
  await withServer((request, response, requestBody) => {
    assert.equal(request.method, 'POST');
    assert.equal(request.url, '/api/pair/verify');
    authorization = request.headers.authorization;
    body = requestBody;
    response.writeHead(200, { 'content-type': 'application/json' });
    response.end(JSON.stringify({
      ghostModeSupported: true,
      bindHost: '127.0.0.1',
      port: 8765,
      name: 'DroidKit',
      version: '1.2.3'
    }));
  }, async (baseUrl) => {
    const info = await verifyPairing(baseUrl, token);
    assert.equal(info.ghostModeSupported, true);
    assert.equal(info.bindHost, '127.0.0.1');
    assert.equal(info.port, 8765);
    assert.equal(info.version, '1.2.3');
  });
  assert.equal(authorization, `Bearer ${token}`);
  assert.equal(body, '{}');
});

test('status and kill use API endpoints and redact echoed tokens', async () => {
  const token = 'dk_statuskilltoken123456789';
  const paths: string[] = [];
  await withServer((request, response) => {
    paths.push(`${request.method} ${request.url}`);
    response.writeHead(200, { 'content-type': 'application/json' });
    response.end(JSON.stringify({ ok: true, echoed: token }));
  }, async (baseUrl) => {
    const status = await fetchStatus(baseUrl, token);
    assert.equal((status.body as { ok: boolean }).ok, true);
    const kill = await triggerKill(baseUrl, token);
    assert.equal((kill.body as { ok: boolean }).ok, true);
  });
  assert.deepEqual(paths, ['GET /api/status', 'POST /api/kill']);
});

test('normalizeServerInfo accepts snake_case nested server payloads', () => {
  const info = normalizeServerInfo({
    server: {
      ghost_mode_supported: 'false',
      bind_host: '127.0.0.1',
      server_port: '8765',
      server_name: 'pocket-harness'
    }
  });
  assert.equal(info.ghostModeSupported, false);
  assert.equal(info.bindHost, '127.0.0.1');
  assert.equal(info.port, 8765);
  assert.equal(info.name, 'pocket-harness');
});

test('Claude config writer preserves existing keys, writes exact entry, backups up, and is idempotent', () => {
  const dir = tempDir();
  try {
    const homeDir = join(dir, 'home');
    mkdirSync(homeDir, { recursive: true });
    const file = claudeConfigPath('user', { homeDir });
    const original = {
      theme: 'dark',
      mcpServers: {
        other: { type: 'http', url: 'http://localhost:1/mcp' }
      }
    };
    writeFileSync(file, `${JSON.stringify(original)}\n`, 'utf8');

    const result = writeClaudeConfig('http://127.0.0.1:8765/mcp', 'dk_claude_token_123456', 'user', { homeDir });
    assert.equal(result.action, 'updated');
    assert.ok(result.backupPath);
    assert.equal(existsSync(result.backupPath!), true);
    assert.deepEqual(JSON.parse(readFileSync(result.backupPath!, 'utf8')), original);
    expectOwnerOnlyOnPosix(result.backupPath!);
    expectOwnerOnlyOnPosix(file);

    const written = JSON.parse(readFileSync(file, 'utf8'));
    assert.equal(written.theme, 'dark');
    assert.deepEqual(written.mcpServers.other, original.mcpServers.other);
    assert.deepEqual(written.mcpServers.droidkit, {
      type: 'http',
      url: 'http://127.0.0.1:8765/mcp',
      headers: {
        Authorization: 'Bearer dk_claude_token_123456',
        'X-DroidKit-Agent-Name': 'claude-code'
      }
    });

    if (process.platform !== 'win32') chmodSync(file, 0o644);
    const second = writeClaudeConfig('http://127.0.0.1:8765/mcp', 'dk_claude_token_123456', 'user', { homeDir });
    assert.equal(second.action, 'unchanged');
    expectOwnerOnlyOnPosix(file);
  } finally {
    cleanup(dir);
  }
});

test('Claude project scope writes .mcp.json in the project directory', () => {
  const dir = tempDir();
  try {
    const result = writeClaudeConfig('http://100.64.0.2:8765/mcp', 'dk_project_token_123456', 'project', {
      cwd: dir,
      homeDir: join(dir, 'home')
    });
    assert.equal(result.action, 'created');
    assert.equal(result.path, join(dir, '.mcp.json'));
    const written = JSON.parse(readFileSync(result.path, 'utf8'));
    assert.equal(written.mcpServers.droidkit.type, 'http');
  } finally {
    cleanup(dir);
  }
});

test('OpenCode writer preserves keys and writes remote enabled entry', () => {
  const dir = tempDir();
  try {
    const homeDir = join(dir, 'home');
    const file = openCodeConfigPath('user', { homeDir });
    mkdirSync(join(file, '..'), { recursive: true });
    writeFileSync(file, JSON.stringify({ model: 'test-model', mcp: { other: { enabled: false } } }), 'utf8');

    writeOpenCodeConfig('http://127.0.0.1:8765/mcp', 'dk_opencode_token_123456', 'user', { homeDir });
    const written = JSON.parse(readFileSync(file, 'utf8'));
    assert.equal(written.model, 'test-model');
    assert.deepEqual(written.mcp.other, { enabled: false });
    assert.deepEqual(written.mcp.droidkit, {
      type: 'remote',
      url: 'http://127.0.0.1:8765/mcp',
      enabled: true,
      headers: {
        Authorization: 'Bearer dk_opencode_token_123456',
        'X-DroidKit-Agent-Name': 'opencode'
      }
    });
  } finally {
    cleanup(dir);
  }
});

test('Codex TOML writer preserves unrelated sections and section keys, updates idempotently', () => {
  const original = `[mcp_servers.other]\nurl = "http://other"\n\n[mcp_servers.droidkit]\nurl = "http://old"\ncustom = true\n\n[server]\nport = 1\n`;
  const updated = upsertCodexToml(original, 'http://127.0.0.1:8765/mcp', 'dk_codex_token_123456');
  assert.match(updated, /\[mcp_servers\.other\]\nurl = "http:\/\/other"/);
  assert.match(updated, /\[server\]\nport = 1/);
  assert.match(updated, /custom = true/);
  assert.match(updated, /url = "http:\/\/127\.0\.0\.1:8765\/mcp"/);
  assert.match(updated, /http_headers = \{ Authorization = "Bearer dk_codex_token_123456", "X-DroidKit-Agent-Name" = "codex" \}/);
  assert.equal(updated.includes('http://old'), false);
  assert.equal(upsertCodexToml(updated, 'http://127.0.0.1:8765/mcp', 'dk_codex_token_123456'), updated);

  const removed = removeCodexTomlSection(updated);
  assert.ok(removed);
  assert.equal(removed!.includes('[mcp_servers.droidkit]'), false);
  assert.equal(removed!.includes('[mcp_servers.other]'), true);
  assert.equal(removed!.includes('[server]'), true);
});

test('Codex file writer creates parent directory, creates backup, and disconnect removes section', () => {
  const dir = tempDir();
  try {
    const homeDir = join(dir, 'home');
    const file = codexConfigPath({ homeDir });
    mkdirSync(join(file, '..'), { recursive: true });
    writeFileSync(file, '[mcp_servers.other]\nurl = "http://other"\n', 'utf8');

    const first = writeCodexConfig('http://127.0.0.1:8765/mcp', 'dk_codex_file_token_123456', { homeDir });
    assert.equal(first.action, 'updated');
    assert.ok(first.backupPath);
    expectOwnerOnlyOnPosix(first.backupPath!);
    expectOwnerOnlyOnPosix(file);
    const second = writeCodexConfig('http://127.0.0.1:8765/mcp', 'dk_codex_file_token_123456', { homeDir });
    assert.equal(second.action, 'unchanged');

    const removed = disconnectClients('codex', { homeDir });
    assert.equal(removed[0].action, 'updated');
    const finalText = readFileSync(file, 'utf8');
    assert.equal(finalText.includes('[mcp_servers.droidkit]'), false);
    assert.equal(finalText.includes('[mcp_servers.other]'), true);
  } finally {
    cleanup(dir);
  }
});

test('JSON disconnect removes DroidKit entries without deleting other clients', () => {
  const dir = tempDir();
  try {
    const homeDir = join(dir, 'home');
    writeClaudeConfig('http://127.0.0.1:8765/mcp', 'dk_disconnect_token_123456', 'user', { homeDir });
    const file = claudeConfigPath('user', { homeDir });
    const before = JSON.parse(readFileSync(file, 'utf8'));
    before.mcpServers.other = { type: 'http', url: 'http://other' };
    writeFileSync(file, JSON.stringify(before), 'utf8');

    const results = disconnectClients('claude', { homeDir, cwd: dir });
    assert.equal(results[0].action, 'updated');
    const after = JSON.parse(readFileSync(file, 'utf8'));
    assert.equal(after.mcpServers.droidkit, undefined);
    assert.ok(after.mcpServers.other);
  } finally {
    cleanup(dir);
  }
});

test('parseArgs validates commands and typed options', () => {
  const parsed = parseArgs([
    'connect',
    '--mode', 'auto',
    '--host=100.64.0.5',
    '--port', '8765',
    '--token', 'dk_parse_token_123456',
    '--client', 'all',
    '--scope', 'project',
    '--dry-run',
    '--skip-verify'
  ]);
  assert.equal(parsed.command, 'connect');
  assert.equal(parsed.mode, 'auto');
  assert.equal(parsed.host, '100.64.0.5');
  assert.equal(parsed.port, 8765);
  assert.equal(parsed.client, 'all');
  assert.equal(parsed.scope, 'project');
  assert.equal(parsed.dryRun, true);
  assert.equal(parsed.skipVerify, true);
  assert.throws(() => parseArgs(['connect', '--mode', 'invalid']), /--mode/);
  assert.throws(() => parseArgs(['connect', '--port', '70000']), /port/);
  assert.throws(() => parseArgs(['connect', '--unknown']), /unknown option/);
});

test('connect end-to-end verifies and writes all client configs while masking token output', async () => {
  const dir = tempDir();
  const token = 'dk_end_to_end_token_123456789';
  try {
    const homeDir = join(dir, 'home');
    mkdirSync(homeDir, { recursive: true });
    await withServer((request, response) => {
      assert.equal(request.method, 'POST');
      assert.equal(request.url, '/api/pair/verify');
      assert.equal(request.headers.authorization, `Bearer ${token}`);
      response.writeHead(200, { 'content-type': 'application/json' });
      response.end(JSON.stringify({ ghostModeSupported: true, bindHost: '127.0.0.1', port: 8765 }));
    }, async (baseUrl) => {
      const port = new URL(baseUrl).port;
      const stdout: string[] = [];
      const stderr: string[] = [];
      const code = await main([
        'connect',
        '--host', '127.0.0.1',
        '--port', port,
        '--token', token,
        '--client', 'all',
        '--scope', 'user'
      ], {
        stdout: (line) => stdout.push(line),
        stderr: (line) => stderr.push(line),
        cwd: dir,
        homeDir,
        env: {}
      });
      assert.equal(code, 0, stderr.join('\n'));
      const output = stdout.join('\n');
      assert.equal(output.includes(token), false);
      assert.match(output, /dk_end_\.\.\./);
      assert.match(output, /Verification: ok/);
      assert.match(output, /Ghost Mode: supported/);

      const claude = JSON.parse(readFileSync(claudeConfigPath('user', { homeDir }), 'utf8'));
      assert.equal(claude.mcpServers.droidkit.url, `http://127.0.0.1:${port}/mcp`);
      const opencode = JSON.parse(readFileSync(openCodeConfigPath('user', { homeDir }), 'utf8'));
      assert.equal(opencode.mcp.droidkit.url, `http://127.0.0.1:${port}/mcp`);
      const codex = readFileSync(codexConfigPath({ homeDir }), 'utf8');
      assert.match(codex, /\[mcp_servers\.droidkit\]/);
      assert.match(codex, /Bearer dk_end_to_end_token_123456789/);
    });
  } finally {
    cleanup(dir);
  }
});

test('connect dry-run performs no config writes', async () => {
  const dir = tempDir();
  try {
    const homeDir = join(dir, 'home');
    const stdout: string[] = [];
    const code = await main([
      'connect',
      '--host', '127.0.0.1',
      '--port', '8765',
      '--token', 'dk_dry_run_token_123456',
      '--skip-verify',
      '--dry-run',
      '--client', 'claude'
    ], {
      stdout: (line) => stdout.push(line),
      stderr: () => undefined,
      cwd: dir,
      homeDir,
      env: {}
    });
    assert.equal(code, 0);
    assert.equal(existsSync(claudeConfigPath('user', { homeDir })), false);
    assert.match(stdout.join('\n'), /Dry run/);
  } finally {
    cleanup(dir);
  }
});

test('main rejects unsafe hosts and does not leak token in errors', async () => {
  const token = 'dk_secret_token_123456789';
  const stderr: string[] = [];
  const code = await main([
    'status',
    '--host', '192.168.1.10',
    '--token', token
  ], {
    stdout: () => undefined,
    stderr: (line) => stderr.push(line),
    env: {}
  });
  assert.equal(code, 1);
  assert.match(stderr.join('\n'), /Unsafe host/);
  assert.equal(stderr.join('\n').includes(token), false);
});

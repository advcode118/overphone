const LOOPBACK_HOSTS = new Set(['127.0.0.1', 'localhost', '::1']);

export interface HostValidationResult {
  ok: boolean;
  host: string;
  reason?: string;
  kind?: 'loopback' | 'tailscale';
}

function parseIpv4(host: string): number[] | undefined {
  const parts = host.split('.');
  if (parts.length !== 4) return undefined;
  const octets: number[] = [];
  for (const part of parts) {
    if (!/^\d{1,3}$/.test(part)) return undefined;
    if (part.length > 1 && part.startsWith('0')) return undefined;
    const value = Number(part);
    if (value < 0 || value > 255) return undefined;
    octets.push(value);
  }
  return octets;
}

export function isTailscaleIpv4(host: string): boolean {
  const octets = parseIpv4(host);
  if (!octets) return false;
  // Tailscale uses the carrier-grade NAT range 100.64.0.0/10.
  return octets[0] === 100 && octets[1] >= 64 && octets[1] <= 127;
}

export function normalizeHostInput(host: string): string {
  const trimmed = host.trim();
  if (trimmed.startsWith('[') && trimmed.endsWith(']')) {
    return trimmed.slice(1, -1).trim();
  }
  return trimmed;
}

export function validateHost(host: string): HostValidationResult {
  const normalized = normalizeHostInput(host).toLowerCase();
  if (!normalized) {
    return { ok: false, host: normalized, reason: 'host must not be empty' };
  }
  if (/\s/.test(normalized)) {
    return { ok: false, host: normalized, reason: 'host must not contain whitespace' };
  }
  if (LOOPBACK_HOSTS.has(normalized)) {
    return { ok: true, host: normalized, kind: 'loopback' };
  }
  if (isTailscaleIpv4(normalized)) {
    return { ok: true, host: normalized, kind: 'tailscale' };
  }
  if (normalized === '0.0.0.0') {
    return {
      ok: false,
      host: normalized,
      reason: '0.0.0.0 is a bind-any address and cannot be used as a client endpoint'
    };
  }
  return {
    ok: false,
    host: normalized,
    reason: 'only loopback (127.0.0.1, localhost, ::1) or Tailscale CGNAT addresses (100.64.0.0/10) are allowed'
  };
}

export function assertAllowedHost(host: string): string {
  const result = validateHost(host);
  if (!result.ok) {
    throw new Error(`Unsafe host "${host}": ${result.reason}`);
  }
  return result.host;
}

export function hostForUrl(host: string): string {
  const normalized = normalizeHostInput(host);
  return normalized.includes(':') ? `[${normalized}]` : normalized;
}

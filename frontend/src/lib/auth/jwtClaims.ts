import { SOMNISENSE_ROLES, type AuthSession, type SomnisenseRole } from '@/types/api';

const VALID_ROLE_SET = new Set<string>(SOMNISENSE_ROLES);

interface RawJwtClaims {
  sub?: unknown;
  roles?: unknown;
  iss?: unknown;
  iat?: unknown;
  exp?: unknown;
}

function decodeBase64UrlToUtf8(segment: string): string | null {
  try {
    const normalized = segment.replace(/-/g, '+').replace(/_/g, '/');
    const padLength = (4 - (normalized.length % 4)) % 4;
    const padded = normalized + '='.repeat(padLength);
    const binary = atob(padded);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i += 1) {
      bytes[i] = binary.charCodeAt(i);
    }
    return new TextDecoder().decode(bytes);
  } catch {
    return null;
  }
}

function parseRolesClaim(rawRoles: unknown): SomnisenseRole[] {
  if (!Array.isArray(rawRoles)) {
    return [];
  }
  const seen = new Set<SomnisenseRole>();
  for (const item of rawRoles) {
    if (typeof item === 'string') {
      const trimmed = item.trim();
      if (VALID_ROLE_SET.has(trimmed)) {
        seen.add(trimmed as SomnisenseRole);
      }
    }
  }
  return [...seen];
}

export interface ParsedJwtSession {
  session: AuthSession;
  expiresAtMs: number;
}

export function parseJwtSessionMetadata(
  token: string,
  expiresInSeconds: number,
  authMode: AuthSession['authMode'],
): ParsedJwtSession | null {
  const parts = token.split('.');
  if (parts.length !== 3 || !parts[1]) {
    return null;
  }

  const decoded = decodeBase64UrlToUtf8(parts[1]);
  if (decoded === null) {
    return null;
  }

  let claims: RawJwtClaims;
  try {
    const parsed: unknown = JSON.parse(decoded);
    if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
      return null;
    }
    claims = parsed;
  } catch {
    return null;
  }

  const subject = typeof claims.sub === 'string' ? claims.sub.trim() : '';
  if (subject.length === 0) {
    return null;
  }

  const roles = parseRolesClaim(claims.roles);
  const issuer = typeof claims.iss === 'string' && claims.iss.trim().length > 0 ? claims.iss.trim() : null;
  const issuedAtIso =
    typeof claims.iat === 'number' && Number.isFinite(claims.iat)
      ? new Date(claims.iat * 1000).toISOString()
      : null;

  if (!Number.isFinite(expiresInSeconds) || expiresInSeconds <= 0) {
    return null;
  }

  const responseExpiryMs = Date.now() + Math.max(1, expiresInSeconds) * 1000;
  const claimExpiryMs =
    typeof claims.exp === 'number' && Number.isFinite(claims.exp)
      ? claims.exp * 1000
      : Number.POSITIVE_INFINITY;
  const expiresAtMs = Math.min(claimExpiryMs, responseExpiryMs);

  if (!Number.isFinite(expiresAtMs) || expiresAtMs <= Date.now()) {
    return null;
  }

  return {
    expiresAtMs,
    session: {
      subject,
      roles,
      issuer,
      issuedAtIso,
      expiresAtIso: new Date(expiresAtMs).toISOString(),
      authMode,
    },
  };
}

import { refresh } from "../api/auth";

// Single source of truth for the access token. Everything that needs a valid token goes
// through here: REST (axios interceptor), WebSockets (STOMP CONNECT), anything future.
// Plain module state rather than a React context so non-React code can call it directly;
// AuthenticationContext mirrors it into React state via subscribe().

let currentToken: string | null = null;
const subscribers = new Set<(token: string | null) => void>();
const sessionExpiredListeners = new Set<() => void>();
// One refresh at a time: concurrent callers (several 401s, a socket reconnect) all await
// this same promise instead of each sending their own refresh request.
let inFlightRefresh: Promise<string | null> | null = null;
// While an intentional logout is in progress a failed refresh is expected, so it must not
// be reported as an expired session (which caused a spurious "please log in" error).
let loggingOut = false;

// Exported separately so the tokenManager contract stays unchanged; the axios interceptor
// reads it to skip the refresh→retry on 401s that are expected during logout.
export function isLoggingOut(): boolean {
  return loggingOut;
}

// Reads the JWT's exp claim (seconds since epoch). Only used to decide when to refresh;
// the server still verifies the signature. null means "unknown expiry".
function readExp(token: string): number | null {
  try {
    const payload = token.split(".")[1];
    if (!payload) return null;
    const base64 = payload.replace(/-/g, "+").replace(/_/g, "/");
    const padded = base64.padEnd(base64.length + ((4 - (base64.length % 4)) % 4), "=");
    const exp = JSON.parse(atob(padded))?.exp;
    return typeof exp === "number" && Number.isFinite(exp) ? exp : null;
  } catch {
    return null;
  }
}

function secondsUntilExpiry(token: string): number | null {
  const exp = readExp(token);
  return exp === null ? null : exp - Date.now() / 1000;
}

function refreshOnce(): Promise<string | null> {
  if (inFlightRefresh) return inFlightRefresh;

  inFlightRefresh = (async () => {
    try {
      const response = await refresh();
      const newToken = response.accessToken;
      tokenManager.set(newToken);
      return newToken;
    } catch {
      // Refresh cookie expired, revoked or missing: the session is over.
      if (!loggingOut) {
        tokenManager.set(null);
        sessionExpiredListeners.forEach(fn => fn());
      }
      return null;
    } finally {
      inFlightRefresh = null;
    }
  })();

  return inFlightRefresh;
}

export const tokenManager: {
  get(): string | null;
  set(token: string | null): void;
  subscribe(fn: (token: string | null) => void): () => void;
  getValid(minValiditySec?: number): Promise<string | null>;
  handleRejected(): Promise<string | null>;
  onSessionExpired(fn: () => void): () => void;
  setLoggingOut(value: boolean): void;
} = {
  // Current token; may be expired.
  get() {
    return currentToken;
  },

  set(token) {
    currentToken = token;
    subscribers.forEach(fn => fn(token));
  },

  subscribe(fn) {
    subscribers.add(fn);
    return () => {
      subscribers.delete(fn);
    };
  },

  // A token valid for at least minValiditySec more seconds, refreshing first if needed.
  // An unknown expiry is returned as is: if the server rejects it, handleRejected fixes it.
  async getValid(minValiditySec = 30) {
    const token = currentToken;
    if (token === null) return null;

    const remaining = secondsUntilExpiry(token);
    if (remaining === null || remaining > minValiditySec) return token;

    return refreshOnce();
  },

  // The server rejected the current token (REST 401, STOMP CONNECT error): refresh now
  // regardless of exp (clock skew, revoked, rotated).
  handleRejected() {
    return refreshOnce();
  },

  onSessionExpired(fn) {
    sessionExpiredListeners.add(fn);
    return () => {
      sessionExpiredListeners.delete(fn);
    };
  },

  setLoggingOut(value) {
    loggingOut = value;
  },
};

// Proactive refresh on resume: after a long sleep the token has likely expired, so refresh
// as soon as the page is visible instead of letting the first request or reconnect fail.
// Registered once at module load, not per React render.
if (typeof document !== "undefined") {
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState !== "visible") return;

    const token = currentToken;
    if (token === null) return;

    const remaining = secondsUntilExpiry(token);
    if (remaining !== null && remaining <= 60) {
      // Same 60 s window as the check above, so a token about to expire is refreshed too.
      void tokenManager.getValid(60);
    }
  });
}

import type { Client, IFrame, StompSubscription } from "@stomp/stompjs";

// Asks the server whether this connection is still alive. Subscribing to /app/ping gets one
// "pong" reply on this same session (not via the broker). After a suspend the client can
// still believe it's connected while the socket is dead, so only a round trip tells.
// 500 ms: a live socket answers in one round trip, so waiting longer only delays recovery
// when it's dead; a slow answer just costs an unnecessary (harmless) reconnect.
export const PING_TIMEOUT_MS = 500;

export function pingOverSocket(client: Client, timeoutMs = PING_TIMEOUT_MS): Promise<boolean> {
  if (!client.connected) return Promise.resolve(false);

  return new Promise<boolean>((resolve) => {
    let subscription: StompSubscription | null = null;
    let settled = false;

    const finish = (alive: boolean) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      try {
        subscription?.unsubscribe();
      } catch {
        // The socket may already be gone; nothing left to unsubscribe from.
      }
      resolve(alive);
    };

    const timer = setTimeout(() => finish(false), timeoutMs);

    try {
      subscription = client.subscribe("/app/ping", () => finish(true));
      // The reply can't arrive synchronously, but if it somehow did, finish() ran before
      // `subscription` was assigned; unsubscribe now so it doesn't linger.
      if (settled) subscription.unsubscribe();
    } catch {
      finish(false);
    }
  });
}

// On resume, ask the connection whether it's alive instead of guessing from how long we were
// away: a live socket answers the ping; a dead one (killed while suspended) doesn't, so we
// reconnect. forceDisconnect() closes the socket while the client stays active, so STOMP
// reconnects at once, through beforeConnect (which fetches a fresh token).
export async function probeOrReconnect(client: Client): Promise<void> {
  // Deactivated (unmounted, or stopped after a denial): nothing to recover.
  if (!client.active) return;
  if (!client.connected) {
    // Known-dead: reconnect now. (A no-op if a reconnect is already scheduled or in progress.)
    client.forceDisconnect();
    return;
  }
  const alive = await pingOverSocket(client, PING_TIMEOUT_MS);
  if (!alive && client.active) client.forceDisconnect();
}

// Shared onStompError for the app's sockets. The server sends an ERROR frame and closes the
// connection; what we do next depends on why.
// handleTokenRejected comes from AuthenticationContext, so this util knows nothing about auth.
export async function handleStompError(
  client: Client,
  frame: IFrame,
  handleTokenRejected: () => Promise<string | null>,
): Promise<void> {
  const message = frame.headers.message ?? "";
  if (message.includes("Invalid token") || message.includes("Missing or invalid Authorization header")) {
    // CONNECT rejected our token (expired while asleep, rotated, clock skew). Refresh once;
    // STOMP's automatic reconnect then picks up the new token in beforeConnect. null means
    // the session is over (the token manager logs out), so stop retrying.
    const token = await handleTokenRejected();
    if (token === null) await client.deactivate();
    return;
  }
  if (message.startsWith("Subscription denied:")) {
    // Reconnecting would only resubscribe into the same denial (e.g. a player removed from
    // the room), forever. Stop this socket; the REST views still surface the real state.
    console.warn("WebSocket subscription denied; not reconnecting:", message);
    await client.deactivate();
    return;
  }
  console.warn("WebSocket STOMP error:", message);
}

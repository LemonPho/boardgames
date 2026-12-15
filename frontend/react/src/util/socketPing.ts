import type { Client, IFrame } from "@stomp/stompjs";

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
  console.warn("WebSocket STOMP error:", message);
}

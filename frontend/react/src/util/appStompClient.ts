import { Client } from "@stomp/stompjs";
import SockJS from "sockjs-client";
import { handleStompError } from "./socketPing";

// What the client needs from auth (both come from AuthenticationContext), passed in so this
// util stays free of React and of the token manager.
export interface StompAuth {
  getValidToken: () => Promise<string | null>;
  handleTokenRejected: () => Promise<string | null>;
}

// Heartbeat interval both ways, in ms. Must match the backend broker's
// (WebSocketConfig.HEARTBEAT_MS): each side then detects a connection that died silently
// (e.g. a phone that slept or lost the network) instead of sitting on a dead socket.
const HEARTBEAT_MS = 10000;
// Wait before an automatic reconnect after the socket closes.
const RECONNECT_DELAY_MS = 2000;

/**
 * The app's STOMP client with everything every socket shares: SockJS transport, a valid
 * token fetched on every (re)connect (the access token is short-lived, so the one from the
 * first connect may have expired), heartbeats, reconnect delay and STOMP error handling.
 * Callers only supply what's specific to them: what to subscribe to (and resync) on connect.
 * Returned inactive; the caller activates and deactivates it.
 */
export function createAppStompClient(auth: StompAuth, onConnect: (client: Client) => void): Client {
  const client: Client = new Client({
    webSocketFactory: () => new SockJS("/ws"),
    beforeConnect: async () => {
      const token = await auth.getValidToken();
      client.connectHeaders = token ? { Authorization: `Bearer ${token}` } : {};
    },
    heartbeatIncoming: HEARTBEAT_MS,
    heartbeatOutgoing: HEARTBEAT_MS,
    reconnectDelay: RECONNECT_DELAY_MS,
    onStompError: async (frame) => {
      await handleStompError(client, frame, auth.handleTokenRejected);
    },
    onConnect: () => onConnect(client),
  });
  return client;
}

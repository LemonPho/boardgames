import { createContext, useContext, useState, useEffect, useRef } from "react";
import { Client } from "@stomp/stompjs";
import SockJS from "sockjs-client";
import type { NotificationResponse, NotificationSocketMessage } from "../types/notifications";
import { getNotifications } from "../api/notifications";
import { useAlertsContext } from "./AlertsContext";
import { useAuthenticationContext } from "./AuthenticationContext";
import { useUserContext } from "./UserContext";
import { onAppResume } from "../util/appResume";
import { handleStompError, probeOrReconnect } from "../util/socketPing";

interface NotificationsContextType {
  notifications: NotificationResponse[];
  unreadCount: number;
  removeNotification: (id: string) => void;
  refresh: () => void;
}

const NotificationsContext = createContext<NotificationsContextType | null>(null);

export function NotificationsContextProvider({ children }: { children: React.ReactNode }) {
  const { user } = useUserContext();
  const { setErrorMessage } = useAlertsContext();
  const { getValidToken, handleTokenRejected } = useAuthenticationContext();

  const [notifications, setNotifications] = useState<NotificationResponse[]>([]);
  const stompClientRef = useRef<Client | null>(null);

  const refresh = async (): Promise<void> => {
    try {
      const data = await getNotifications(setErrorMessage);
      setNotifications(data);
    } catch {
      /* surfaced via alerts */
    }
  };

  // Prepend a pushed notification, guarding against a duplicate id (e.g. if a
  // fetch and a push race).
  const addNotification = (incoming: NotificationResponse): void => {
    setNotifications((prev) =>
      prev.some((n) => n.id === incoming.id) ? prev : [incoming, ...prev]
    );
  };

  const removeNotification = (id: string): void => {
    setNotifications((prev) => prev.filter((n) => n.id !== id));
  };

  // Seed the list and open the live subscription once we have an authenticated
  // user. Re-runs only when the user changes (login/logout): the token is fetched on each
  // (re)connect, so a token refresh no longer tears the socket down.
  useEffect(() => {
    if (!user) {
      setNotifications([]);
      stompClientRef.current?.deactivate();
      stompClientRef.current = null;
      return;
    }

    refresh();

    const client = new Client({
      webSocketFactory: () => new SockJS("/ws"),
      // Fetch a valid token on every (re)connect: the access token is short-lived, so the
      // one from the first connect may have expired (e.g. after the phone slept).
      beforeConnect: async () => {
        const token = await getValidToken();
        client.connectHeaders = token ? { Authorization: `Bearer ${token}` } : {};
      },
      onStompError: async (frame) => {
        await handleStompError(client, frame, handleTokenRejected);
      },
      onConnect: () => {
        client.subscribe(`/topic/notifications/${user.username}`, (message) => {
          const incoming = JSON.parse(message.body) as NotificationSocketMessage;
          if (incoming.event === "CREATED") {
            addNotification(incoming.notification);
          } else {
            // READ: the notification was dismissed elsewhere (e.g. an invite
            // accepted from the email link) — drop it from the open client.
            removeNotification(incoming.id);
          }
        });
        // Pushes sent while disconnected (e.g. an invite while the phone slept) are lost, so
        // resync on every (re)connect.
        refresh();
      },
    });

    client.activate();
    stompClientRef.current = client;
    const stopResume = onAppResume(() => { void probeOrReconnect(client); });

    return () => {
      stopResume();
      stompClientRef.current?.deactivate();
      stompClientRef.current = null;
    };
  }, [user?.username, getValidToken, handleTokenRejected]);

  const unreadCount = notifications.filter((n) => !n.read).length;

  return (
    <NotificationsContext.Provider
      value={{ notifications, unreadCount, removeNotification, refresh }}
    >
      {children}
    </NotificationsContext.Provider>
  );
}

export function useNotificationsContext() {
  const ctx = useContext(NotificationsContext);
  if (!ctx) throw new Error("Notifications context failed");
  return ctx;
}

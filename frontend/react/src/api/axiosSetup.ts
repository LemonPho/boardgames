import axios from "axios";
import { getCsrfCookie } from "../util/api";
import { isLoggingOut, tokenManager } from "../auth/tokenManager";

export const api = axios.create({
  baseURL: "/api"
});
export const auth = axios.create({
  baseURL: "/auth",
  withCredentials: true,
});

export const ACCESS_TOKEN = "access_token";

function buildConfig(config: any) {
  const csrfToken = getCsrfCookie();
  const accessToken = tokenManager.get();

  if (csrfToken) config.headers["X-XSRF-TOKEN"] = csrfToken;
  if (accessToken) config.headers.Authorization = "Bearer " + accessToken;

  return config;
}

// Kept for existing imports; the token manager owns the flag so it can also skip the
// session-expired reaction while an intentional logout is in progress.
export const setLoggingOut = (value: boolean) => {
  tokenManager.setLoggingOut(value)
}

// React StrictMode runs mount effects twice in dev; registering twice would attach the
// headers twice and run the 401 handling twice per response.
let interceptorsRegistered = false

export const setupInterceptors = () => {
  if (interceptorsRegistered) return
  interceptorsRegistered = true

  auth.interceptors.request.use((config) => {
    return buildConfig(config);
  });

  api.interceptors.request.use((config) => {
    return buildConfig(config);
  });

  api.interceptors.response.use(
    response => response,
    async error => {
      const originalRequest = error.config

      // Only attempt the refresh→retry dance for an authenticated request that
      // hit 401. Skip it when logging out (expected) or when there was no token
      // to begin with (an anonymous request — nothing to refresh, no logout).
      const attemptRefresh =
        error.response?.status === 401 &&
        originalRequest &&
        !originalRequest._retry &&
        !isLoggingOut() &&
        tokenManager.get() !== null;

      if (attemptRefresh) {
        originalRequest._retry = true

        // Concurrent 401s share one refresh inside the token manager. A failed refresh
        // has already cleared the token and notified the session-expired listeners.
        const newToken = await tokenManager.handleRejected()
        if (newToken) {
          originalRequest.headers.Authorization = `Bearer ${newToken}`
          return api(originalRequest)
        }
      }

      return Promise.reject(error)
    }
  )
}

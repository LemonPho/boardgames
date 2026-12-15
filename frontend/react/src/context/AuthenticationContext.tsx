import React, { createContext, useContext, useEffect, useState } from "react";
import { csrf, googleLogin, googleRegister, login, logout, refresh, register } from "../api/auth";
import type { AuthResponse, GoogleAuthResponse, LoginRequest, RegisterRequest } from "../types/auth";
import { useAlertsContext } from "./AlertsContext";
import type { GoogleRegisterErrors, LoginErrors, RegisterErrors } from "../types/components-types/auth";
import { setupInterceptors, setLoggingOut } from "../api/axiosSetup";
import { tokenManager } from "../auth/tokenManager";

interface AuthenticationContextType {
  accessToken: string | null,
  registerUser: (request: RegisterRequest, setErrors: (errors: RegisterErrors | null) => void) => Promise<void>,
  loginUser: (request: LoginRequest, setErrors: (errors: LoginErrors | null) => void) => Promise<AuthResponse>,
  loginWithGoogle: (credential: string) => Promise<GoogleAuthResponse>,
  registerWithGoogle: (
    registrationToken: string,
    username: string,
    setErrors: (errors: GoogleRegisterErrors | null) => void
  ) => Promise<AuthResponse>,
  logoutUser: () => Promise<void>,
  csrfInit: () => Promise<void>,

  deleteAccessToken: () => void,
  restoreSession: () => Promise<void>,

  // For code that needs a token right now (e.g. a socket's CONNECT): one that's valid for a
  // little longer, renewed first if needed. null when signed out.
  getValidToken: () => Promise<string | null>,
  // The server rejected the token (e.g. a socket CONNECT error): renew it now. null means
  // the session is over (the user is logged out).
  handleTokenRejected: () => Promise<string | null>
}

// The public auth API for React code: everything goes through this context, and the token
// manager stays an implementation detail (only this file and the non-React axios setup use
// it). Defined at module level so their identity never changes: the socket contexts list
// them as effect dependencies without ever rebuilding their sockets. They always ask the
// token manager at call time, so they can't hand out a stale token.
const getValidToken = (): Promise<string | null> => tokenManager.getValid();
const handleTokenRejected = (): Promise<string | null> => tokenManager.handleRejected();

export const AuthenticationContext = createContext<AuthenticationContextType | null>(null);

export function AuthenticationContextProvider({ children }: { children: React.ReactNode }) {
  const { setErrorMessage } = useAlertsContext();

  const [loading, setLoading] = useState(true);

  // A React mirror of the token manager, which owns the token so non-React code (axios,
  // STOMP) can read and refresh it. Kept in sync by the subscription below.
  const [accessToken, setAccessToken] = useState<string | null>(() => tokenManager.get());

  const registerUser = async (request: RegisterRequest, setErrors: (errors: RegisterErrors | null) => void): Promise<any> => {
    const response = await register(request, setErrors, setErrorMessage);
    return response;
  }

  const loginUser = async (request: LoginRequest, setErrors: (errors: LoginErrors | null) => void): Promise<AuthResponse> => {
    const response = await login(request, setErrors, setErrorMessage);
    if (response?.accessToken) {
      tokenManager.set(response.accessToken);
    }

    return response;
  }

  // Signs in with a Google ID token. Returns the raw response so the caller can
  // branch: an existing account is now logged in, a new one needs a username.
  const loginWithGoogle = async (credential: string): Promise<GoogleAuthResponse> => {
    const response = await googleLogin(credential, setErrorMessage);
    if (response?.accessToken) {
      tokenManager.set(response.accessToken);
    }

    return response;
  }

  // Completes a first-time Google sign-in, which logs them straight in.
  const registerWithGoogle = async (
    registrationToken: string,
    username: string,
    setErrors: (errors: GoogleRegisterErrors | null) => void
  ): Promise<AuthResponse> => {
    const response = await googleRegister(registrationToken, username, setErrors, setErrorMessage);
    if (response?.accessToken) {
      tokenManager.set(response.accessToken);
    }

    return response;
  }

  const logoutUser = async (): Promise<void> => {
    // Suppress the interceptor's refresh→logout reaction to 401s that fire while
    // auth tears down. Clearing the token drives UserContext to clear the user.
    setLoggingOut(true);
    try {
      await logout();
      deleteAccessToken();
    } finally {
      setLoggingOut(false);
    }
  }

  const csrfInit = async (): Promise<void> => {
    await csrf(setErrorMessage);
  }

  const restoreSession = async (): Promise<void> => {
    try {
      const response = await refresh();
      if (response) {
        tokenManager.set(response.accessToken);
      }
    } finally {
      setLoading(false);
    }
  }

  const deleteAccessToken = (): void => {
    tokenManager.set(null);
  }

  // Declared before the mount effect below, so it's subscribed before restoreSession can
  // set a token.
  useEffect(() => tokenManager.subscribe(setAccessToken), []);

  useEffect(() => {
    // A failed refresh has already cleared the token, which drives UserContext to clear the
    // user. Also end the server-side session (best effort), as the old interceptor's logout did.
    return tokenManager.onSessionExpired(() => {
      void logout();
    });
  }, []);

  useEffect(() => {
    const fetchData = async (): Promise<void> => {
      setupInterceptors();

      await csrfInit();
      await restoreSession();
    }

    fetchData();
  }, []);

  if(loading) return null;

  return (
    <AuthenticationContext.Provider
      value={{ accessToken, registerUser, loginUser, loginWithGoogle, registerWithGoogle, logoutUser, csrfInit, deleteAccessToken, restoreSession, getValidToken, handleTokenRejected }}
    >
      {children}
    </AuthenticationContext.Provider>
  )
}

export function useAuthenticationContext() {
  const ctx = useContext(AuthenticationContext);
  if (!ctx) throw new Error("Authentication context failed");
  return ctx;
}
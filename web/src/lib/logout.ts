export interface LogoutErrorLike {
  status?: number;
  message?: string;
}

export interface PerformLogoutResult {
  ok: boolean;
  error?: string;
}

/**
 * Terminates a server session safely: clears local auth state only when the server
 * confirms logout or reports HTTP 401 (already expired / revoked on an earlier attempt
 * whose response was lost). Network failures and 5xx leave local state intact for retry.
 */
export async function performLogout(deps: {
  callLogout: () => Promise<unknown>;
  clearSession: () => void;
  formatError: (err: unknown) => string;
}): Promise<PerformLogoutResult> {
  try {
    await deps.callLogout();
    deps.clearSession();
    return { ok: true };
  } catch (err) {
    const status = (err as LogoutErrorLike | null | undefined)?.status;
    if (status === 401) {
      deps.clearSession();
      return { ok: true };
    }
    return { ok: false, error: deps.formatError(err) };
  }
}

import { Injectable, inject, signal } from '@angular/core';
import { HttpClient, HttpHeaders } from '@angular/common/http';
import {
  BehaviorSubject,
  Observable,
  Subscription,
  catchError,
  finalize,
  firstValueFrom,
  map,
  of,
  shareReplay,
  switchMap,
  throwError,
  timer
} from 'rxjs';
import { environment } from '../../environments/environment';

export interface UserInfo {
  username: string;
  roles: string[];
  sites: string[];
}

interface RefreshResponse {
  accessToken?: string;
}

/** EXNR-backed identity client. XFCS never authenticates credentials or issues tokens. */
@Injectable({ providedIn: 'root' })
export class AuthService {
  private readonly http = inject(HttpClient);
  private accessToken: string | null = null;
  private redirecting = false;
  private renewalSub: Subscription | null = null;
  private refreshInFlight$: Observable<boolean> | null = null;

  private readonly userSubject = new BehaviorSubject<UserInfo | null>(null);
  readonly user$ = this.userSubject.asObservable();
  readonly currentUser = signal<UserInfo | null>(null);
  readonly token$ = new BehaviorSubject<string | null>(null);

  /**
   * Runs before routing. A valid tab token is reused; otherwise XFCS silently asks
   * EXNR to rotate its HttpOnly refresh cookie and return a new access token.
   */
  async initializeSession(): Promise<void> {
    const stored = sessionStorage.getItem('accessToken');
    if (stored && !this.isExpired(stored)) {
      this.setSession(stored);
      const user = await firstValueFrom(this.loadMe());
      if (user) return;
    } else {
      this.clearSession();
    }

    await firstValueFrom(this.refreshAndLoad().pipe(map(() => void 0)));
  }

  loadMe(): Observable<UserInfo | null> {
    if (!this.getToken()) return of(null);
    return this.http.get<UserInfo>(`${environment.apiUrl}/identity/me`).pipe(
      map(res => ({
        username: res.username,
        roles: Array.isArray(res.roles) ? res.roles.map(r => r.replace(/^ROLE_/, '')) : [],
        sites: Array.isArray(res.sites) ? res.sites : []
      })),
      map(user => {
        this.userSubject.next(user);
        this.currentUser.set(user);
        return user;
      }),
      catchError(() => {
        this.clearSession();
        return of(null);
      })
    );
  }

  handleSsoCallback(token: string): Observable<void> {
    if (!token || this.isExpired(token)) {
      this.clearSession();
      return throwError(() => new Error('EXNR returned an invalid or expired access token'));
    }
    this.setSession(token);
    return this.loadMe().pipe(
      switchMap(user => user ? of(void 0) : throwError(() => new Error('EXNR identity lookup failed')))
    );
  }

  /** Rotates EXNR's Path=/ HttpOnly refresh cookie. Concurrent callers share one request. */
  refreshAccessToken(): Observable<boolean> {
    if (this.refreshInFlight$) return this.refreshInFlight$;

    this.refreshInFlight$ = this.http.post<RefreshResponse>(
      `${environment.exnrAuthUrl}/refresh`,
      null,
      { withCredentials: true }
    ).pipe(
      map(res => {
        if (!res?.accessToken || this.isExpired(res.accessToken)) return false;
        this.setSession(res.accessToken);
        return true;
      }),
      catchError(() => {
        const token = this.getToken();
        if (!token || this.isExpired(token)) this.clearSession();
        return of(false);
      }),
      finalize(() => { this.refreshInFlight$ = null; }),
      shareReplay({ bufferSize: 1, refCount: false })
    );
    return this.refreshInFlight$;
  }

  redirectToExnrLogin(returnUrl?: string): void {
    if (this.redirecting) return;
    this.redirecting = true;
    this.clearSession();

    const callbackApp = `${window.location.origin}/xfcs-reloader/sso-callback`;
    const relativeReturn = this.safeReturnUrl(returnUrl || this.currentReturnUrl());
    const separator = environment.exnrSsoUrl.includes('?') ? '&' : '?';
    window.location.assign(
      `${environment.exnrSsoUrl}${separator}returnUrl=${encodeURIComponent(relativeReturn)}` +
      `&callbackApp=${encodeURIComponent(callbackApp)}`
    );
  }

  logout(): void {
    this.http.post(`${environment.exnrAuthUrl}/logout`, null, { withCredentials: true }).pipe(
      catchError(() => of(null)),
      finalize(() => {
        this.clearSession();
        this.redirectToExnrLogin('/dashboard');
      })
    ).subscribe();
  }

  getToken(): string | null {
    return this.accessToken || sessionStorage.getItem('accessToken');
  }

  getAuthHeaders(): HttpHeaders | null {
    const token = this.getToken();
    return token ? new HttpHeaders({ Authorization: `Bearer ${token}` }) : null;
  }

  isAuthenticated(): boolean {
    const token = this.getToken();
    return !!token && !this.isExpired(token);
  }

  clearSession(): void {
    this.cancelScheduledRenewal();
    this.accessToken = null;
    this.token$.next(null);
    sessionStorage.removeItem('accessToken');
    localStorage.removeItem('auth_token');
    this.userSubject.next(null);
    this.currentUser.set(null);
  }

  private refreshAndLoad(): Observable<UserInfo | null> {
    return this.refreshAccessToken().pipe(
      switchMap(ok => ok ? this.loadMe() : of(null))
    );
  }

  private setSession(token: string): void {
    this.cancelScheduledRenewal();
    this.accessToken = token;
    this.token$.next(token);
    sessionStorage.setItem('accessToken', token);
    localStorage.removeItem('auth_token');
    this.scheduleRenewal(token);
  }

  /** Renew one minute before the 15-minute EXNR access token expires. */
  private scheduleRenewal(token: string): void {
    const exp = this.expiryEpochSeconds(token);
    if (!exp) return;
    const now = Math.floor(Date.now() / 1000);
    const delayMs = Math.max(1_000, (exp - now - 60) * 1_000);
    this.renewalSub = timer(delayMs).subscribe(() => {
      this.refreshAccessToken().subscribe(ok => {
        if (!ok && this.isAuthenticated()) {
          // Transient EXNR/NGINX failure: retry once after 30 seconds while the old token is valid.
          this.renewalSub = timer(30_000).subscribe(() => this.refreshAccessToken().subscribe());
        }
      });
    });
  }

  private cancelScheduledRenewal(): void {
    this.renewalSub?.unsubscribe();
    this.renewalSub = null;
  }

  private isExpired(token: string): boolean {
    const exp = this.expiryEpochSeconds(token);
    return !exp || exp <= Math.floor(Date.now() / 1000);
  }

  private expiryEpochSeconds(token: string): number | null {
    try {
      const part = token.split('.')[1]?.replace(/-/g, '+').replace(/_/g, '/');
      if (!part) return null;
      const padded = part.padEnd(Math.ceil(part.length / 4) * 4, '=');
      const payload = JSON.parse(atob(padded));
      return typeof payload?.exp === 'number' ? payload.exp : null;
    } catch {
      return null;
    }
  }

  private currentReturnUrl(): string {
    const path = window.location.pathname.replace(/^\/xfcs-reloader/, '') || '/dashboard';
    return `${path}${window.location.search}`;
  }

  private safeReturnUrl(value: string): string {
    if (!value || !value.startsWith('/') || value.startsWith('//') || value.includes('://')) return '/dashboard';
    return value;
  }
}

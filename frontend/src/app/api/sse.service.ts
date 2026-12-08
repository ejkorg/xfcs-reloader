import { Injectable, NgZone, OnDestroy } from '@angular/core';
import { Observable, Subject } from 'rxjs';
import { firstValueFrom } from 'rxjs';
import { environment } from '../../environments/environment';
import { ReloadSessionEvent } from './xfcs-models';
import { XfcsApiService } from './xfcs-api.service';
import { AuthService } from '../auth/auth.service';

const BACKOFF_DELAYS_MS = [1000, 2000, 4000, 8000, 16000, 30000];
const MAX_RETRIES = 5;
const FALLBACK_POLL_MS = 10000;
const JITTER_RATIO = 0.2;

/** Transport state exposed to the UI (never set to `live` before the stream opens). */
export type StreamState = 'idle' | 'connecting' | 'live' | 'reconnecting' | 'degraded' | 'closed';

interface SessionStream {
  subject: Subject<ReloadSessionEvent>;
  state: StreamState;
  retries: number;
  lastEventId?: number;
  controller: AbortController | null;
  retryTimer: ReturnType<typeof setTimeout> | null;
  pollTimer: ReturnType<typeof setInterval> | null;
}

/**
 * Authenticated SSE client built on fetch + ReadableStream.
 *
 * Native `EventSource` cannot set an `Authorization` header, which forced the access token into
 * the URL query string (SEC-03). This implementation streams via `fetch`, sends a Bearer token from
 * memory, refreshes the token before reconnect, and keeps exactly one source and one pending retry
 * timer per session (design AD-8, R8.6).
 *
 * The public surface (`connect` / `disconnect`) is unchanged so existing components keep working.
 */
@Injectable({ providedIn: 'root' })
export class SseService implements OnDestroy {

  private streams = new Map<string, SessionStream>();

  constructor(
    private api: XfcsApiService,
    private auth: AuthService,
    private zone: NgZone
  ) {}

  /**
   * Opens an authenticated SSE stream for the session.
   * Reconnects with bounded back-off (with jitter); falls back to polling after MAX_RETRIES.
   */
  connect(sessionId: string, lastEventId?: number): Observable<ReloadSessionEvent> {
    const existing = this.streams.get(sessionId);
    if (existing) {
      if (lastEventId != null) existing.lastEventId = lastEventId;
      return existing.subject.asObservable();
    }

    const stream: SessionStream = {
      subject: new Subject<ReloadSessionEvent>(),
      state: 'connecting',
      retries: 0,
      lastEventId,
      controller: null,
      retryTimer: null,
      pollTimer: null
    };
    this.streams.set(sessionId, stream);
    this.openStream(sessionId, stream);
    return stream.subject.asObservable();
  }

  /** Current transport state for a session, for UI status badges. */
  stateOf(sessionId: string): StreamState {
    return this.streams.get(sessionId)?.state ?? 'closed';
  }

  /** Closes the stream for a session and releases all resources deterministically. */
  disconnect(sessionId: string): void {
    const stream = this.streams.get(sessionId);
    if (!stream) return;
    this.cleanup(stream);
    stream.state = 'closed';
    stream.subject.complete();
    this.streams.delete(sessionId);
  }

  ngOnDestroy(): void {
    for (const sessionId of Array.from(this.streams.keys())) {
      this.disconnect(sessionId);
    }
  }

  // ──────────────────────────────────────────────────────────────────────────

  private async openStream(sessionId: string, stream: SessionStream): Promise<void> {
    if (!this.streams.has(sessionId)) return;

    // Refresh the access token before (re)connecting so a long-lived tab does not reconnect with
    // an expired token and immediately fail.
    const token = await this.ensureFreshToken();
    if (!token) {
      this.zone.run(() => this.scheduleReconnect(sessionId, stream));
      return;
    }
    if (!this.streams.has(sessionId)) return;

    const controller = new AbortController();
    stream.controller = controller;
    stream.state = stream.retries === 0 ? 'connecting' : 'reconnecting';

    const url = this.buildUrl(sessionId, stream.lastEventId);
    try {
      const response = await fetch(url, {
        method: 'GET',
        headers: {
          Authorization: `Bearer ${token}`,
          Accept: 'text/event-stream'
        },
        credentials: 'omit', // auth travels in the header, never a cookie
        signal: controller.signal,
        cache: 'no-store'
      });

      if (!response.ok || !response.body) {
        throw new Error(`SSE connect failed: ${response.status}`);
      }

      this.zone.run(() => { stream.state = 'live'; });
      await this.consume(response.body, sessionId, stream, controller.signal);
    } catch (err) {
      if (controller.signal.aborted) return; // intentional close, not a failure
      this.zone.run(() => this.scheduleReconnect(sessionId, stream));
    }
  }

  /** Parse the SSE byte stream and emit events. Isolates malformed frames. */
  private async consume(
    body: ReadableStream<Uint8Array>,
    sessionId: string,
    stream: SessionStream,
    signal: AbortSignal
  ): Promise<void> {
    const reader = body.getReader();
    const decoder = new TextDecoder('utf-8');
    let buffer = '';

    try {
      while (!signal.aborted) {
        const { value, done } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });

        let boundary: number;
        // Frames are separated by a blank line.
        while ((boundary = this.indexOfFrameBoundary(buffer)) !== -1) {
          const rawFrame = buffer.slice(0, boundary);
          buffer = buffer.slice(this.advancePastBoundary(buffer, boundary));
          this.handleFrame(rawFrame, sessionId, stream);
        }
      }
      // Stream ended without an explicit error: treat as a reconnect.
      if (!signal.aborted) {
        this.zone.run(() => this.scheduleReconnect(sessionId, stream));
      }
    } finally {
      try {
        reader.releaseLock();
      } catch {
        // reader may already be released after abort
      }
    }
  }

  /** Parse one SSE frame (`id:`, `event:`, `data:` lines, `:` comments). */
  private handleFrame(rawFrame: string, sessionId: string, stream: SessionStream): void {
    if (!rawFrame.trim()) return;

    const dataLines: string[] = [];
    let frameId: number | undefined;

    for (const line of rawFrame.split('\n')) {
      const trimmed = line.endsWith('\r') ? line.slice(0, -1) : line;
      if (!trimmed || trimmed.startsWith(':')) {
        continue; // comment / heartbeat
      }
      const colon = trimmed.indexOf(':');
      const field = colon === -1 ? trimmed : trimmed.slice(0, colon);
      let value = colon === -1 ? '' : trimmed.slice(colon + 1);
      if (value.startsWith(' ')) value = value.slice(1);

      if (field === 'data') {
        dataLines.push(value);
      } else if (field === 'id') {
        const parsed = Number(value);
        if (Number.isFinite(parsed)) frameId = parsed;
      }
      // `event:` names are not needed: XFCS sends the type inside the JSON payload.
    }

    if (dataLines.length === 0) return;

    try {
      const parsed: ReloadSessionEvent = JSON.parse(dataLines.join('\n'));
      const id = parsed.id ?? frameId;
      if (id != null) {
        stream.lastEventId = id;
      }
      stream.retries = 0; // a delivered event proves the stream is healthy
      this.zone.run(() => stream.subject.next(parsed));
    } catch {
      // Malformed frame: isolate it, do not tear down the stream.
      console.warn('[SseService] Dropped malformed SSE frame');
    }
  }

  private scheduleReconnect(sessionId: string, stream: SessionStream): void {
    if (!this.streams.has(sessionId)) return;
    if (stream.retryTimer) return; // one pending retry timer max

    if (stream.retries >= MAX_RETRIES) {
      stream.state = 'degraded';
      this.startPollingFallback(sessionId, stream);
      return;
    }

    const base = BACKOFF_DELAYS_MS[Math.min(stream.retries, BACKOFF_DELAYS_MS.length - 1)];
    const jitter = base * JITTER_RATIO * (Math.random() * 2 - 1);
    const delayMs = Math.max(0, Math.round(base + jitter));
    stream.retries += 1;
    stream.state = 'reconnecting';

    stream.retryTimer = setTimeout(() => {
      stream.retryTimer = null;
      this.zone.run(() => this.openStream(sessionId, stream));
    }, delayMs);
  }

  private startPollingFallback(sessionId: string, stream: SessionStream): void {
    if (stream.pollTimer) return; // one poller max

    stream.pollTimer = setInterval(() => {
      if (!this.streams.has(sessionId)) {
        if (stream.pollTimer) clearInterval(stream.pollTimer);
        return;
      }
      const lastId = stream.lastEventId ?? 0;
      this.api.getReloadEvents(sessionId).subscribe({
        next: (events) => {
          for (const ev of events) {
            if (ev.id != null && ev.id > lastId) {
              stream.lastEventId = ev.id;
              this.zone.run(() => stream.subject.next(ev));
            }
          }
        },
        error: () => { /* keep polling silently in degraded mode */ }
      });
    }, FALLBACK_POLL_MS);
  }

  private cleanup(stream: SessionStream): void {
    if (stream.controller) {
      stream.controller.abort();
      stream.controller = null;
    }
    if (stream.retryTimer) {
      clearTimeout(stream.retryTimer);
      stream.retryTimer = null;
    }
    if (stream.pollTimer) {
      clearInterval(stream.pollTimer);
      stream.pollTimer = null;
    }
  }

  /**
   * Return a valid access token, refreshing if it is missing/expired. Returns null when the user
   * is no longer authenticated.
   */
  private async ensureFreshToken(): Promise<string | null> {
    if (this.auth.isAuthenticated()) {
      return this.auth.getToken();
    }
    const refreshed = await firstValueFrom(this.auth.refreshAccessToken()).catch(() => false);
    return refreshed ? this.auth.getToken() : null;
  }

  private buildUrl(sessionId: string, lastEventId?: number): string {
    const base = `${environment.apiUrl}/xfcs/reload/${encodeURIComponent(sessionId)}/stream`;
    // The token is never placed in the URL (SEC-03). Only the replay cursor is a query param.
    return lastEventId != null ? `${base}?lastEventId=${lastEventId}` : base;
  }

  private indexOfFrameBoundary(buffer: string): number {
    const lf = buffer.indexOf('\n\n');
    const crlf = buffer.indexOf('\r\n\r\n');
    if (lf === -1 && crlf === -1) return -1;
    if (lf === -1) return crlf;
    if (crlf === -1) return lf;
    return Math.min(lf, crlf);
  }

  private advancePastBoundary(buffer: string, boundary: number): number {
    return buffer.startsWith('\r\n\r\n', boundary) ? boundary + 4 : boundary + 2;
  }
}

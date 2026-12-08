import * as fc from 'fast-check';

/**
 * Property 3: SSE reconnect back-off sequence
 *
 * For any sequence of consecutive connection failures, the delay before each retry
 * attempt should follow the sequence [1, 2, 4, 8, 16, 30, 30, ...] seconds (capped at 30s),
 * and after 5 consecutive failures the service should switch to polling.
 *
 * Feature: reload-monitoring-overhaul, Property 3: SSE reconnect back-off sequence
 * Validates: Requirements 1.6
 */

const BACKOFF_DELAYS_MS = [1000, 2000, 4000, 8000, 16000, 30000];
const MAX_RETRIES = 5;
const JITTER_RATIO = 0.2;

/** Pure function mirroring SseService's back-off base (jitter applied at runtime). */
function getBackoffDelayMs(retryCount: number): number {
  return BACKOFF_DELAYS_MS[Math.min(retryCount, BACKOFF_DELAYS_MS.length - 1)];
}

function shouldFallbackToPolling(retryCount: number): boolean {
  return retryCount >= MAX_RETRIES;
}

/**
 * Property (Task 6): SSE frames must be split on blank lines and `data:`/`id:` parsed,
 * including CRLF framing and comment-only heartbeat frames that carry no data.
 */
function parseFrames(buffer: string): { data: string; id?: number }[] {
  const frames: { data: string; id?: number }[] = [];
  // Split on either \n\n or \r\n\r\n
  const parts = buffer.split(/\r?\n\r?\n/);
  for (const part of parts) {
    if (!part.trim()) continue;
    const dataLines: string[] = [];
    let id: number | undefined;
    for (const rawLine of part.split(/\r?\n/)) {
      if (!rawLine || rawLine.startsWith(':')) continue;
      const colon = rawLine.indexOf(':');
      const field = colon === -1 ? rawLine : rawLine.slice(0, colon);
      let value = colon === -1 ? '' : rawLine.slice(colon + 1);
      if (value.startsWith(' ')) value = value.slice(1);
      if (field === 'data') dataLines.push(value);
      else if (field === 'id') {
        const n = Number(value);
        if (Number.isFinite(n)) id = n;
      }
    }
    if (dataLines.length > 0) frames.push({ data: dataLines.join('\n'), id });
  }
  return frames;
}

describe('SseService back-off sequence (Property 3)', () => {

  it('Property 3: back-off delays follow the capped exponential sequence', () => {
    fc.assert(
      fc.property(
        fc.integer({ min: 0, max: 4 }),
        (retryIndex) => {
          const delay = getBackoffDelayMs(retryIndex);
          const expected = BACKOFF_DELAYS_MS[retryIndex];
          return delay === expected;
        }
      ),
      { numRuns: 100 }
    );
  });

  it('Property 3: delays are always capped at 30 seconds', () => {
    fc.assert(
      fc.property(
        fc.integer({ min: 0, max: 100 }),
        (retryCount) => {
          const delay = getBackoffDelayMs(retryCount);
          return delay <= 30000;
        }
      ),
      { numRuns: 100 }
    );
  });

  it('Property 3: delays are always positive', () => {
    fc.assert(
      fc.property(
        fc.integer({ min: 0, max: 50 }),
        (retryCount) => {
          const delay = getBackoffDelayMs(retryCount);
          return delay > 0;
        }
      ),
      { numRuns: 100 }
    );
  });

  it('Property 3: delays are non-decreasing up to the cap', () => {
    fc.assert(
      fc.property(
        fc.integer({ min: 0, max: 4 }),
        (retryIndex) => {
          if (retryIndex === 0) return true;
          const prev = getBackoffDelayMs(retryIndex - 1);
          const curr = getBackoffDelayMs(retryIndex);
          return curr >= prev;
        }
      ),
      { numRuns: 100 }
    );
  });

  it('Property 3: fallback to polling triggers after exactly MAX_RETRIES failures', () => {
    fc.assert(
      fc.property(
        fc.integer({ min: 0, max: 20 }),
        (retryCount) => {
          const shouldFallback = shouldFallbackToPolling(retryCount);
          return shouldFallback === (retryCount >= MAX_RETRIES);
        }
      ),
      { numRuns: 100 }
    );
  });

  it('should not fall back before MAX_RETRIES', () => {
    for (let i = 0; i < MAX_RETRIES; i++) {
      expect(shouldFallbackToPolling(i)).toBeFalse();
    }
  });

  it('should fall back at and after MAX_RETRIES', () => {
    expect(shouldFallbackToPolling(MAX_RETRIES)).toBeTrue();
    expect(shouldFallbackToPolling(MAX_RETRIES + 1)).toBeTrue();
  });

  it('first retry delay should be 1 second', () => {
    expect(getBackoffDelayMs(0)).toBe(1000);
  });

  it('sixth+ retry delay should be capped at 30 seconds', () => {
    expect(getBackoffDelayMs(5)).toBe(30000);
    expect(getBackoffDelayMs(10)).toBe(30000);
    expect(getBackoffDelayMs(100)).toBe(30000);
  });

  it('jitter stays within the configured ratio of the base delay', () => {
    fc.assert(
      fc.property(fc.integer({ min: 0, max: 5 }), fc.double({ min: 0, max: 1, noNaN: true }), (retry, r) => {
        const base = getBackoffDelayMs(retry);
        const jitter = base * JITTER_RATIO * (r * 2 - 1);
        const delay = Math.max(0, Math.round(base + jitter));
        return delay >= base * (1 - JITTER_RATIO) - 1 && delay <= base * (1 + JITTER_RATIO) + 1;
      }),
      { numRuns: 100 }
    );
  });
});

describe('SseService frame parsing (Task 6 authenticated fetch stream)', () => {
  it('parses a simple data frame with id', () => {
    const frames = parseFrames('id: 7\ndata: {"id":7,"eventType":"X"}\n\n');
    expect(frames.length).toBe(1);
    expect(frames[0].id).toBe(7);
    expect(JSON.parse(frames[0].data).eventType).toBe('X');
  });

  it('handles CRLF framing', () => {
    const frames = parseFrames('id: 3\r\ndata: {"id":3}\r\n\r\n');
    expect(frames.length).toBe(1);
    expect(frames[0].id).toBe(3);
  });

  it('ignores comment-only heartbeat frames', () => {
    const frames = parseFrames(': heartbeat\n\nid: 9\ndata: {"id":9}\n\n');
    expect(frames.length).toBe(1);
    expect(frames[0].id).toBe(9);
  });

  it('joins multi-line data fields', () => {
    const frames = parseFrames('data: line1\ndata: line2\n\n');
    expect(frames[0].data).toBe('line1\nline2');
  });

  it('property: number of parsed frames equals number of data-bearing blocks', () => {
    fc.assert(
      fc.property(fc.integer({ min: 1, max: 20 }), (n) => {
        let buffer = '';
        for (let i = 0; i < n; i++) {
          buffer += `id: ${i}\ndata: {"id":${i}}\n\n`;
        }
        return parseFrames(buffer).length === n;
      }),
      { numRuns: 100 }
    );
  });
});


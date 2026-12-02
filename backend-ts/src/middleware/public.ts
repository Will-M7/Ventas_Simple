import type { RequestHandler } from 'express';
import { ApiError } from '../utils/errors.js';
export class RateLimiter {
  private windows = new Map<string, { started: number; requests: number }>();
  constructor(
    readonly limit: number,
    readonly capacity = 10000,
  ) {}
  allow(ip: string, now = performance.now()): boolean {
    ip = ip.replace(/^::ffff:/, '');
    if (!this.windows.has(ip) && this.windows.size >= this.capacity) {
      for (const [key, w] of this.windows) if (now - w.started >= 60000) this.windows.delete(key);
      if (this.windows.size >= this.capacity) return false;
    }
    let window = this.windows.get(ip);
    if (!window || now - window.started >= 60000) {
      window = { started: now, requests: 0 };
      this.windows.set(ip, window);
    }
    if (window.requests >= this.limit) return false;
    window.requests++;
    return true;
  }
  middleware(): RequestHandler {
    return (req, res, next) => {
      const ip = req.socket.remoteAddress;
      if (!ip) {
        next(new ApiError(503, 'peer_unavailable', 'Canal público sin información de conexión'));
        return;
      }
      if (!this.allow(ip)) {
        res.set('Retry-After', '60');
        next(new ApiError(429, 'rate_limited', 'Demasiadas solicitudes; reintenta en un minuto'));
        return;
      }
      next();
    };
  }
}

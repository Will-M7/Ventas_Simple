import type { Config } from '../config/index.js';
import type pg from 'pg';
import type { Actor, Scope } from '../services/access.js';
import type { Request, Response, NextFunction } from 'express';
import { requireAuth } from '../services/auth.js';
import { scopeFor } from '../services/access.js';
export interface Context {
  pool: pg.Pool;
  config: Config;
}
export interface AuthRequest extends Request {
  actor: Actor;
  scope: Scope;
}
export const authenticate =
  (c: Context) =>
  async (req: Request, _res: Response, next: NextFunction): Promise<void> => {
    (req as AuthRequest).actor = await requireAuth(c.pool, c.config, req.get('Authorization'));
    next();
  };
export function auth(req: Request): Actor {
  return (req as AuthRequest).actor;
}
export const scoped =
  (c: Context) =>
  async (req: Request, _res: Response, next: NextFunction): Promise<void> => {
    (req as AuthRequest).scope = await scopeFor(
      req,
      c.pool,
      auth(req),
      req.params.store_id as string | undefined,
    );
    next();
  };
export const scope = (req: Request): Scope => (req as AuthRequest).scope;

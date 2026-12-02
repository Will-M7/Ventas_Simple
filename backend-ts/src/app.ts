import express, { type RequestHandler } from 'express';
import helmet from 'helmet';
import cors from 'cors';
import { z } from 'zod';
import type pg from 'pg';
import type { Config } from './config/index.js';
import { scalar } from './db/index.js';
import { login, changePassword } from './services/auth.js';
import { authenticate, auth, type Context } from './routes/context.js';
import { adminRoutes } from './routes/admin.js';
import { catalogRoutes } from './routes/catalog.js';
import { operationRoutes } from './routes/operations.js';
import { reportRoutes } from './routes/reports.js';
import { internalWebRoutes, publicRoutes } from './routes/web.js';
import { RateLimiter } from './middleware/public.js';
import { safeJson } from './utils/json.js';
import { text, password, today } from './utils/validation.js';
import { bad, errorHandler, missing } from './utils/errors.js';
function origins(value: string): string[] {
  return value
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean)
    .map((s) => {
      const url = new URL(s);
      if (
        !['http:', 'https:'].includes(url.protocol) ||
        url.username ||
        url.password ||
        url.pathname !== '/' ||
        url.search ||
        url.hash
      )
        throw new Error('CORS requiere orígenes HTTP(S) sin ruta');
      return s;
    });
}
export function createApp(config: Config, pool: pg.Pool) {
  const app = express(),
    c: Context = { config, pool };
  app.disable('x-powered-by');
  app.set('trust proxy', false);
  app.use(helmet());
  const json: RequestHandler = express.json({
    limit: '1mb',
    strict: true,
    verify: (_req, _res, bytes) => {
      try {
        safeJson(bytes.toString('utf8'));
      } catch {
        throw bad('JSON inválido o campos fuera de rango');
      }
    },
  });
  app.get('/health', async (_req, res) => {
    try {
      const health = await scalar(
        pool,
        "SELECT jsonb_build_object('status','ok','database','connected','version',version(),'timezone',current_setting('TimeZone'),'business_date',to_char(now() AT TIME ZONE 'America/Lima','YYYY-MM-DD'))",
      );
      res.json(health);
    } catch {
      res
        .status(503)
        .json({ status: 'unavailable', database: 'unavailable', version: '2.0.0', timezone: 'America/Lima' });
    }
  });
  const internal = express.Router(),
    internalOrigins = origins(config.CORS_ALLOWED_ORIGINS);
  internal.use(
    cors({
      origin: (origin, cb) => cb(null, !!origin && internalOrigins.includes(origin)),
      methods: ['GET', 'POST', 'PATCH', 'PUT', 'DELETE'],
      allowedHeaders: ['Authorization', 'Content-Type', 'X-Store-Id'],
    }),
  );
  internal.post('/auth/login', json, async (req, res) => {
    const input = z
      .object({ username: text(60), password: z.string() })
      .strict()
      .parse(req.body);
    res.json(await login(pool, config, input.username, input.password));
  });
  internal.use(authenticate(c));
  internal.use(json);
  internal.post('/auth/change-password', async (req, res) => {
    const input = z.object({ current_password: z.string(), new_password: password }).strict().parse(req.body);
    res.json(await changePassword(pool, config, auth(req), input.current_password, input.new_password));
  });
  adminRoutes(internal, c);
  catalogRoutes(internal, c);
  operationRoutes(internal, c);
  reportRoutes(internal, c);
  internalWebRoutes(internal, c);
  app.use('/api/v2', internal);
  const publicRouter = express.Router(),
    publicOrigins = origins(config.PUBLIC_CORS_ALLOWED_ORIGINS);
  publicRouter.use(
    cors({
      origin: (origin, cb) => cb(null, !!origin && publicOrigins.includes(origin)),
      methods: ['GET', 'POST'],
      allowedHeaders: ['Content-Type'],
    }),
  );
  publicRouter.use(new RateLimiter(config.PUBLIC_RATE_LIMIT_PER_MINUTE).middleware());
  publicRoutes(publicRouter, c, json);
  app.use('/api/public/v1', publicRouter);
  app.use((_req, _res, next) => next(missing()));
  app.use(errorHandler);
  return app;
}

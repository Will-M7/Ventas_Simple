import { publicLogos } from './routes/groups.js';
import express, { type RequestHandler } from 'express';
import helmet from 'helmet';
import cors from 'cors';
import { z } from 'zod';
import type pg from 'pg';
import type { Config } from './config/index.js';
import { scalar } from './db/index.js';
import { login, changePassword, verifyElevation, requireElevation, session } from './services/auth.js';
import {
  createGoogleVerifier,
  googleLogin,
  googleSettings,
  recoverGooglePassword,
  linkGoogle,
  unlinkGoogle,
  type GoogleVerifier,
} from './services/google.js';
import { globalRoleRoutes } from './routes/global-roles.js';
import { hasGlobalScreen, globalScreen, write } from './services/access.js';
import { audit } from './services/ledger.js';
import { uuid } from './utils/validation.js';
import { authenticate, auth, type Context } from './routes/context.js';
import { auditFeedRoutes } from './routes/audit-feed.js';
import { adminRoutes } from './routes/admin.js';
import { catalogRoutes } from './routes/catalog.js';
import { expenseRoutes } from './routes/expenses.js';
import { operationRoutes } from './routes/operations.js';
import { reportRoutes } from './routes/reports.js';
import { internalWebRoutes, publicRoutes } from './routes/web.js';
import { RateLimiter } from './middleware/public.js';
import { structuralView, containsFinancialInput } from './services/financial-visibility.js';
import { safeJson } from './utils/json.js';
import { text, password } from './utils/validation.js';
import { ApiError, bad, forbidden, errorHandler, missing } from './utils/errors.js';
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
export function createApp(
  config: Config,
  pool: pg.Pool,
  options: { googleVerify?: GoogleVerifier; googleKeys?: import('jose').JWTVerifyGetKey } = {},
) {
  const googleVerify = async (token: string) => {
    const settings = await googleSettings(pool, config);
    if (!settings.enabled || !settings.client_id)
      throw new ApiError(
        503,
        'google_not_configured',
        settings.client_id
          ? 'El administrador desactivó el acceso con Google.'
          : 'Configura GOOGLE_CLIENT_ID en el servidor o en Perfil → Ajustes del sistema.',
      );
    const verify =
      options.googleVerify ??
      createGoogleVerifier(
        {
          ...config,
          GOOGLE_CLIENT_ID: settings.client_id,
          GOOGLE_ANDROID_CLIENT_ID: settings.android_client_id ?? undefined,
        },
        options.googleKeys,
      );
    return verify(token);
  };
  const app = express(),
    c: Context = { config, pool };
  app.disable('x-powered-by');
  app.set('trust proxy', false);
  app.use(helmet());
  publicLogos(app, { pool, config });
  const jsonParser = (limit: string): RequestHandler =>
    express.json({
      limit,
      strict: true,
      verify: (_req, _res, bytes) => {
        try {
          safeJson(bytes.toString('utf8'));
        } catch {
          throw bad('JSON inválido o campos fuera de rango');
        }
      },
    });
  const json = jsonParser('1mb');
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
      allowedHeaders: ['Authorization', 'Content-Type', 'X-Store-Id', 'X-Elevation-Token'],
    }),
  );
  internal.post('/auth/login', json, async (req, res) => {
    const input = z
      .object({ username: text(60), password: z.string() })
      .strict()
      .parse(req.body);
    res.json(await login(pool, config, input.username, input.password));
  });
  internal.get('/auth/google/config', async (_req, res) => {
    const settings = await googleSettings(pool, config);
    res.set('Cache-Control', 'no-store').json({
      googleEnabled: settings.enabled,
      enabled: settings.enabled,
      reason: settings.enabled ? null : settings.client_id ? 'disabled_by_admin' : 'missing_client_id',
      client_id: settings.enabled ? settings.client_id : null,
    });
  });
  const googleInput = z.object({ id_token: z.string().min(1).max(16384) });
  const googleLimit = new RateLimiter(10).middleware();
  internal.post('/auth/google/login', googleLimit, json, async (req, res) => {
    const input = googleInput.strict().parse(req.body);
    res.json(await googleLogin(pool, config, await googleVerify(input.id_token)));
  });
  internal.post('/auth/google/recover-password', googleLimit, json, async (req, res) => {
    const input = googleInput.extend({ new_password: password }).strict().parse(req.body);
    res.json(await recoverGooglePassword(pool, await googleVerify(input.id_token), input.new_password));
  });
  internal.use(authenticate(c));
  internal.post('/stores/:store_id/expenses', jsonParser('12mb'));
  internal.use(json);
  internal.post('/auth/verify-elevation', new RateLimiter(10).middleware(), async (req, res) => {
    const input = z
      .object({ password: z.string().max(1024) })
      .strict()
      .parse(req.body);
    res.json(await verifyElevation(pool, config, auth(req), input.password));
  });
  internal.use((req, _res, next) => {
    // All administrative writes by supreme accounts require a current elevation.
    if (
      !['GET', 'HEAD', 'OPTIONS'].includes(req.method) &&
      !['/auth/change-password', '/auth/google/link'].includes(req.path)
    )
      requireElevation(config, auth(req), req.get('X-Elevation-Token'));
    next();
  });
  internal.use((req, res, next) => {
    const a = auth(req);
    if (a.system_role === 'SUPER_ADMIN') {
      if (
        /^\/(users|global-roles|governance)(?:\/|$)/.test(req.path) ||
        /^\/stores\/[^/]+\/(roles|staff|assignments)(?:\/|$)/.test(req.path)
      )
        globalScreen(a, 'usuarios');
      else if (/^\/accounting(?:\/|$)/.test(req.path)) globalScreen(a, 'finanzas_globales');
      else if (req.path === '/admin/audit-feed') globalScreen(a, 'auditoria');
      else if (
        req.path === '/stores' ||
        /^\/stores\/[^/]+$/.test(req.path) ||
        /^\/(products|categories|brands)(?:\/|$)/.test(req.path)
      )
        globalScreen(a, 'sucursales');
    }
    if (a.system_role === 'SUPER_ADMIN' && !hasGlobalScreen(a, 'finanzas_globales')) {
      const operationalDetail =
        req.path === '/admin/audit-feed' ||
        /^\/products\/[^/]+\/global-price$/.test(req.path) ||
        /^\/stores\/[^/]+\/(products(?:\/[^/]+)?|expenses|inventory\/(adjust|adjustments|purchases))$/.test(
          req.path,
        ) ||
        /^\/receipts\//.test(req.path);
      if (!operationalDetail) {
        if (containsFinancialInput(req.body)) throw forbidden();
        const send = res.json.bind(res);
        res.json = (body) => send(structuralView(body));
      }
    }
    next();
  });
  internal.get('/settings/google', async (req, res) => {
    globalScreen(auth(req), 'usuarios');
    res.set('Cache-Control', 'no-store').json(await googleSettings(pool, config));
  });
  internal.put('/settings/google', async (req, res) => {
    const actor = auth(req);
    globalScreen(actor, 'usuarios');
    const clientId = z
      .string()
      .trim()
      .max(255)
      .regex(/^[\w.-]+\.apps\.googleusercontent\.com$/);
    const input = z
      .object({ enabled: z.boolean(), client_id: clientId, android_client_id: clientId.nullish() })
      .strict()
      .parse(req.body);
    res.json(
      await write(pool, actor, async (tx) => {
        await tx.query(
          `INSERT INTO google_auth_settings(enabled,client_id,android_client_id,updated_by)
        VALUES($1,$2,$3,$4) ON CONFLICT(singleton) DO UPDATE SET enabled=EXCLUDED.enabled,
        client_id=EXCLUDED.client_id,android_client_id=EXCLUDED.android_client_id,updated_by=EXCLUDED.updated_by,updated_at=now()`,
          [input.enabled, input.client_id, input.android_client_id, actor.id],
        );
        await audit(tx, actor.id, null, 'settings.google', 'google_auth_settings', actor.id, {
          enabled: input.enabled,
        });
        return googleSettings(tx, config);
      }),
    );
  });
  internal.post('/auth/change-password', async (req, res) => {
    const input = z.object({ current_password: z.string(), new_password: password }).strict().parse(req.body);
    res.json(await changePassword(pool, config, auth(req), input.current_password, input.new_password));
  });
  internal.get('/auth/me', async (req, res) => {
    const tx = await pool.connect();
    try {
      const {
        token: _token,
        token_type: _type,
        expires_in: _ttl,
        ...me
      } = await session(config, tx, auth(req));
      res.json(me);
    } finally {
      tx.release();
    }
  });
  internal.post('/auth/google/link', async (req, res) => {
    const input = googleInput.strict().parse(req.body);
    res.json(await linkGoogle(pool, auth(req), await googleVerify(input.id_token)));
  });
  internal.delete('/auth/google/link', async (req, res) => {
    res.json(await unlinkGoogle(pool, auth(req)));
  });
  internal.delete('/users/:user_id/google-link', async (req, res) => {
    globalScreen(auth(req), 'usuarios');
    res.json(await unlinkGoogle(pool, auth(req), uuid.parse(req.params.user_id)));
  });
  globalRoleRoutes(internal, c);
  auditFeedRoutes(internal, c);
  adminRoutes(internal, c);
  catalogRoutes(internal, c);
  operationRoutes(internal, c);
  expenseRoutes(internal, c);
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

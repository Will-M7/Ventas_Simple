import 'dotenv/config';
import { z } from 'zod';
import { password } from '../utils/validation.js';
const envInt = (fallback: number, min: number, max: number) =>
  z.coerce.number().int().min(min).max(max).default(fallback);
const secret = z
  .string()
  .refine(
    (v) => Buffer.byteLength(v) >= 32 && Buffer.byteLength(v) <= 1024,
    'Clave de 32 a 1024 bytes requerida',
  );
const schema = z.object({
  HOST: z.string().default('127.0.0.1'),
  PORT: envInt(3001, 1, 65535),
  DATABASE_URL: z.string().min(1),
  MIGRATION_DATABASE_URL: z.string().optional(),
  DATABASE_MAX_CONNECTIONS: envInt(10, 1, 1000),
  JWT_SECRET: secret,
  JWT_ISSUER: z.string().min(1).default('retail-erp'),
  JWT_AUDIENCE: z.string().min(1).default('retail-internal'),
  JWT_TTL_SECONDS: envInt(604800, 1, 2592000),
  BOOTSTRAP_ADMIN_USER: z.string().optional(),
  BOOTSTRAP_ADMIN_PASS: z.union([z.literal(''), password]).optional(),
  GOOGLE_CLIENT_ID: z.string().trim().optional(),
  GOOGLE_ANDROID_CLIENT_ID: z.string().trim().optional(),
  BUSINESS_TIME_ZONE: z.literal('America/Lima').default('America/Lima'),
  CORS_ALLOWED_ORIGINS: z.string().default(''),
  PUBLIC_CORS_ALLOWED_ORIGINS: z.string().default(''),
  PUBLIC_RATE_LIMIT_PER_MINUTE: envInt(120, 1, 10000),
  WEB_ORDER_TTL_MINUTES: envInt(45, 1, 1440),
  PAYMENT_WEBHOOK_SECRET: secret,
  UPLOAD_DIR: z.string().default('uploads'),
});
export type Config = z.infer<typeof schema>;
export const loadConfig = (env: NodeJS.ProcessEnv = process.env): Config => schema.parse(env);

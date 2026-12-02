import { z } from 'zod';
import { DateTime } from 'luxon';
import { bad } from './errors.js';
export const uuid = z
  .string()
  .uuid()
  .transform((s) => s.toLowerCase());
export const integer = z.number().int();
export const cents = integer.nonnegative();
export const quantity = z.number().int().min(1).max(2147483647);
export const signedQuantity = z.number().int().min(-2147483648).max(2147483647);
export const text = (max: number) =>
  z
    .string()
    .refine((v) => v.trim().length > 0 && [...v].length <= max, `Texto requerido, máximo ${max} caracteres`);
export const password = z
  .string()
  .refine(
    (v) => [...v].length >= 12 && Buffer.byteLength(v) <= 1024,
    'Contraseña: mínimo 12 caracteres y máximo 1024 bytes',
  );
export const optional = <T extends z.ZodType>(schema: T) => schema.nullish().transform((v) => v ?? null);
export const payment = z.enum(['EFECTIVO', 'YAPE_PLIN', 'TARJETA', 'TRANSFERENCIA', 'MIXTO']);
export const digital = z.enum(['YAPE_PLIN', 'TARJETA', 'TRANSFERENCIA']);
export const frequency = z.enum(['DIARIO', 'SEMANAL', 'QUINCENAL', 'MENSUAL']);
export const today = (): string => DateTime.now().setZone('America/Lima').toISODate()!;
export function date(value: string): string {
  const d = DateTime.fromISO(value, { zone: 'America/Lima' });
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value) || !d.isValid || d.toISODate() !== value)
    throw bad('Fecha inválida: usa YYYY-MM-DD');
  return value;
}
export interface Page {
  limit: number;
  offset: number;
  q?: string;
  category_id?: string;
  is_active?: boolean;
  product_id?: string;
  movement_type?: string;
  source_type?: string;
  store_id?: string;
  from?: string;
  to?: string;
  status?: string;
}
export function page(query: Record<string, unknown>): Page {
  const num = (v: unknown, fallback: number): number => {
    if (v === undefined) return fallback;
    if (typeof v !== 'string' || !/^\d+$/.test(v)) throw bad('Paginación inválida');
    return Number(v);
  };
  const p: Page = { limit: num(query.limit, 50), offset: num(query.offset, 0) };
  if (p.limit < 1 || p.limit > 200 || p.offset > 1000000)
    throw bad('Paginación inválida: limit 1..200, offset 0..1000000');
  for (const key of ['q', 'movement_type', 'source_type', 'from', 'to', 'status'] as const) {
    if (query[key] !== undefined) {
      if (typeof query[key] !== 'string') throw bad('Consulta inválida');
      p[key] = query[key];
    }
  }
  if (p.q && Buffer.byteLength(p.q) > 200) throw bad('Paginación inválida');
  for (const key of ['category_id', 'product_id', 'store_id'] as const)
    if (query[key] !== undefined) p[key] = uuid.parse(query[key]);
  if (query.is_active !== undefined) {
    if (!['true', 'false'].includes(String(query.is_active))) throw bad('Consulta inválida');
    p.is_active = query.is_active === 'true';
  }
  return p;
}
export function dates(p: Page): [string, string] {
  const from = p.from ? date(p.from) : p.to ? '1970-01-01' : today();
  const to = p.to ? date(p.to) : today();
  if (from > to) throw bad('Rango de fechas invertido');
  return [
    DateTime.fromISO(from, { zone: 'America/Lima' }).toUTC().toISO()!,
    DateTime.fromISO(to, { zone: 'America/Lima' }).plus({ days: 1 }).toUTC().toISO()!,
  ];
}
export const paged = (items: unknown[], total: number, p: Page) => ({
  items,
  total,
  limit: p.limit,
  offset: p.offset,
});

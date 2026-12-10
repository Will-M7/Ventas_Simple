import type { ErrorRequestHandler } from 'express';
import { ZodError } from 'zod';
export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
  ) {
    super(message);
  }
}
export const bad = (message: string) => new ApiError(400, 'invalid_request', message);
export const forbidden = () => new ApiError(403, 'forbidden', 'Permiso insuficiente');
export const unauthorized = () =>
  new ApiError(401, 'unauthorized', 'Credenciales inválidas o sesión revocada');
export const missing = () => new ApiError(404, 'not_found', 'Recurso no encontrado');
export const conflict = (message: string) => new ApiError(409, 'conflict', message);
export function mapError(error: unknown): ApiError {
  if (error instanceof ApiError) return error;
  if (error instanceof ZodError || error instanceof SyntaxError)
    return bad('JSON inválido o campos fuera de rango');
  const e = error as { code?: string; message?: string; type?: string; status?: number; constraint?: string };
  if (e?.code?.startsWith('LIMIT_')) return bad('Multipart inválido o imagen demasiado grande');
  if (e?.type === 'entity.too.large' || e?.code === 'LIMIT_FILE_SIZE')
    return new ApiError(413, 'invalid_request', 'Límite de payload excedido');
  if (e?.code === '23505' && e.constraint === 'uq_active_user_single_store')
    return conflict('El colaborador ya tiene una sucursal activa. Desasígnalo primero para trasladarlo.');
  if (e?.code === '23505') return conflict('Identificador o registro duplicado');
  if (e?.code === '23503') return conflict('Referencia inválida o recurso en uso');
  if (['23514', '23502', '22003', '22P02'].includes(e?.code ?? ''))
    return bad('Valores fuera de rango o restricción de datos');
  if (e?.code === 'P0001') return conflict(e.message ?? 'Restricción de datos');
  if (['40001', '40P01', '55P03'].includes(e?.code ?? ''))
    return conflict('Conflicto concurrente; reintenta la operación');
  if (e?.code === 'unsafe_integer')
    return new ApiError(500, 'unsafe_integer', 'BIGINT fuera del rango entero seguro de JavaScript');
  return new ApiError(500, 'internal_error', 'Error interno');
}
export const errorHandler: ErrorRequestHandler = (error: unknown, _req, res, next) => {
  if (res.headersSent) {
    next(error);
    return;
  }
  const mapped = mapError(error);
  if (mapped.status === 500)
    console.error('ERP request failed:', error instanceof Error ? error.name : 'unknown');
  res.status(mapped.status).json({ error: { code: mapped.code, message: mapped.message } });
};

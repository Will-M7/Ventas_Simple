/** Node >=22 JSON source context prevents rounding before validation, including 1.0 and 1e0. */
export function safeJson(text: string): unknown {
  const parse = JSON.parse as (
    text: string,
    reviver: (key: string, value: unknown, context?: { source?: string }) => unknown,
  ) => unknown;
  return parse(text, (key, value, context) => {
    if (typeof value === 'number') {
      if (!Number.isFinite(value) || (Number.isInteger(value) && !Number.isSafeInteger(value))) {
        throw Object.assign(new Error('BIGINT fuera del rango entero seguro de JavaScript'), {
          code: 'unsafe_integer',
        });
      }
      if (key.endsWith('_cents') && context?.source && !/^-?\d+$/.test(context.source))
        throw new SyntaxError('Los centavos requieren enteros sin fracciones');
    }
    return value;
  });
}

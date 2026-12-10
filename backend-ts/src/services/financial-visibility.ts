/** Defense in depth for every structural response, including nested role/staff data. */
export function structuralView(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(structuralView);
  if (value && typeof value === 'object')
    return Object.fromEntries(
      Object.entries(value)
        .filter(
          ([key]) =>
            !key.endsWith('_cents') &&
            !['profit_state', 'pay_frequency', 'effective_pay_frequency', 'config'].includes(key),
        )
        .map(([key, item]) => [key, structuralView(item)]),
    );
  return value;
}
export function containsFinancialInput(value: unknown): boolean {
  if (Array.isArray(value)) return value.some(containsFinancialInput);
  return (
    !!value &&
    typeof value === 'object' &&
    Object.entries(value).some(
      ([key, item]) =>
        key.endsWith('_cents') ||
        ['pay_frequency', 'effective_pay_frequency'].includes(key) ||
        containsFinancialInput(item),
    )
  );
}

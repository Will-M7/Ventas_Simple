import { bad } from '../utils/errors.js';
export function safe(value: bigint): number {
  const result = Number(value);
  if (!Number.isSafeInteger(result)) throw bad('Desbordamiento monetario: fuera del rango entero seguro');
  return result;
}
export function amount(value: number): number {
  if (!Number.isSafeInteger(value) || value < 0) throw bad('Importe o cantidad inválido');
  return value;
}
export const add = (a: number, b: number): number => safe(BigInt(a) + BigInt(b));
export const multiply = (a: number, b: number): number => safe(BigInt(amount(a)) * BigInt(b));
export function stockSum(a: number, b: number): number {
  const result = a + b;
  if (!Number.isInteger(result) || result < 0 || result > 2147483647)
    throw bad('Desbordamiento de stock o cantidad');
  return result;
}
export function weightedAverage(stock: number, cost: number, quantity: number, unitCost: number): number {
  if (stock < 0 || quantity <= 0) throw bad('Importe o cantidad inválido');
  const units = BigInt(stockSum(stock, quantity));
  const total = BigInt(stock) * BigInt(amount(cost)) + BigInt(quantity) * BigInt(amount(unitCost));
  return safe((total + units / 2n) / units);
}
export interface Line {
  account_code: string;
  account_name: string;
  debit_cents: number;
  credit_cents: number;
}
export const debit = (code: string, name: string, value: number): Line => ({
  account_code: code,
  account_name: name,
  debit_cents: value,
  credit_cents: 0,
});
export const credit = (code: string, name: string, value: number): Line => ({
  account_code: code,
  account_name: name,
  debit_cents: 0,
  credit_cents: value,
});
export function balanced(lines: Line[]): number {
  if (lines.length < 2 || lines.length > 1000) throw bad('Asiento incompleto o desbalanceado');
  let d = 0n,
    c = 0n;
  for (const line of lines) {
    amount(line.debit_cents);
    amount(line.credit_cents);
    if ((line.debit_cents === 0) === (line.credit_cents === 0))
      throw bad('Asiento incompleto o desbalanceado');
    d += BigInt(line.debit_cents);
    c += BigInt(line.credit_cents);
  }
  if (d !== c) throw bad('Asiento incompleto o desbalanceado');
  return safe(d);
}
export function cashComponent(method: string, total: number, supplied: number | null): number {
  amount(total);
  let cash = 0;
  if (method === 'EFECTIVO') {
    if (supplied !== null && supplied !== total)
      throw bad('EFECTIVO requiere componente de caja igual al total');
    cash = total;
  } else if (method === 'MIXTO') {
    if (supplied === null) throw bad('MIXTO requiere cash_amount_cents explícito');
    cash = supplied;
  } else if (supplied !== null && supplied !== 0) throw bad('El pago digital no contiene efectivo');
  if (cash < 0 || cash > total) throw bad('cash_amount_cents debe estar entre cero y total');
  return cash;
}

import { forbidden } from '../utils/errors.js';
export function validateCreateEconomist(role: string, activeEconomists: number): void {
  if (role !== 'ECONOMISTA' && !(role === 'SUPER_ADMIN' && activeEconomists === 0)) throw forbidden();
}

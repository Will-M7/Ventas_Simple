import { ApiError } from './errors.js';
/** Bounded CPU/memory work: reject excess instead of an unbounded pending queue. */
export class Semaphore {
  private active = 0;
  constructor(
    readonly limit: number,
    readonly code = 'auth_busy',
  ) {}
  async run<T>(body: () => Promise<T>): Promise<T> {
    if (this.active >= this.limit)
      throw new ApiError(429, this.code, 'Demasiadas operaciones simultáneas; reintenta');
    this.active++;
    try {
      return await body();
    } finally {
      this.active--;
    }
  }
}

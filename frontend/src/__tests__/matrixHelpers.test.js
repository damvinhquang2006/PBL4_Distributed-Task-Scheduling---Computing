import { describe, expect, it } from 'vitest';
import {
  MATRIX_SAMPLE_EXAMPLES,
  MAX_MATRIX_CELLS,
  cloneMatrix,
  isUnaryOperation,
  matrixToCsv,
  parseMatrixText,
  validateMatrixDimensions,
} from '../utils/matrixHelpers';
import { formatPercent, validateWorkerDisplayName } from '../utils/formatters';

describe('matrixHelpers', () => {
  it('identifies unary vs binary operations accurately', () => {
    expect(isUnaryOperation('T')).toBe(true);
    expect(isUnaryOperation('inv')).toBe(true);
    expect(isUnaryOperation('det')).toBe(true);
    expect(isUnaryOperation('rank')).toBe(true);
    expect(isUnaryOperation('scalar')).toBe(true);
    expect(isUnaryOperation('+')).toBe(false);
    expect(isUnaryOperation('x')).toBe(false);
  });

  it('validates matrix dimensions matching MatrixJobPlan rules', () => {
    expect(validateMatrixDimensions('+', 3, 3, 3, 3)).toBeNull();
    expect(validateMatrixDimensions('+', 3, 3, 3, 4)).not.toBeNull();

    expect(validateMatrixDimensions('x', 2, 3, 3, 4)).toBeNull();
    expect(validateMatrixDimensions('x', 2, 3, 2, 4)).not.toBeNull();

    expect(validateMatrixDimensions('inv', 4, 4)).toBeNull();
    expect(validateMatrixDimensions('inv', 4, 3)).not.toBeNull();
    expect(validateMatrixDimensions('det', 3, 4)).not.toBeNull();

    expect(validateMatrixDimensions('T', 5000, 5000)).toBeNull();
    expect(validateMatrixDimensions('x', 5000, 5000, 5000, 5000)).toBeNull();
    expect(validateMatrixDimensions('T', 5001, 5000)).not.toBeNull();
    expect(validateMatrixDimensions('x', 5001, 500, 500, 5000)).not.toBeNull();
    expect(25_000_000).toBe(MAX_MATRIX_CELLS);
  });

  it('parses CSV/Excel text and exports CSV cleanly', () => {
    const parsed = parseMatrixText('1, 2, 3\n4\t5\t6');
    expect(parsed.error).toBeNull();
    expect(parsed.matrix).toEqual([
      [1, 2, 3],
      [4, 5, 6],
    ]);
    expect(matrixToCsv(parsed.matrix)).toBe('1,2,3\n4,5,6');

    const bad = parseMatrixText('1, 2\n3, 4, 5');
    expect(bad.matrix).toBeNull();
    expect(bad.error).toContain('Số cột không đồng nhất');
  });

  it('provides valid, mathematically sound built-in matrix sample examples', () => {
    const syncExamples = MATRIX_SAMPLE_EXAMPLES.filter((e) => e.scaleMode === 'sync');
    const asyncExamples = MATRIX_SAMPLE_EXAMPLES.filter((e) => e.scaleMode === 'async');
    expect(syncExamples.length).toBeGreaterThanOrEqual(9);
    expect(asyncExamples.length).toBeGreaterThanOrEqual(5);

    const ids = new Set();
    for (const ex of MATRIX_SAMPLE_EXAMPLES) {
      expect(ids.has(ex.id)).toBe(false);
      ids.add(ex.id);

      const unary = isUnaryOperation(ex.operation);
      if (ex.scaleMode === 'sync') {
        const rA = ex.matrixA.length;
        const cA = ex.matrixA[0].length;
        expect(rA).toBeGreaterThan(0);
        expect(rA).toBeLessThanOrEqual(30);
        expect(cA).toBeLessThanOrEqual(30);
        const rB = unary ? 1 : ex.matrixB.length;
        const cB = unary ? 1 : ex.matrixB[0].length;
        expect(validateMatrixDimensions(ex.operation, rA, cA, rB, cB, ex.scalar ?? 2)).toBeNull();

        if (ex.operation === '%') {
          for (const row of ex.matrixB) {
            for (const cell of row) {
              expect(cell).not.toBe(0);
            }
          }
        }
      } else {
        const rB = unary ? 1 : ex.rowsB;
        const cB = unary ? 1 : ex.colsB;
        expect(validateMatrixDimensions(ex.operation, ex.rowsA, ex.colsA, rB, cB, ex.scalar ?? 2)).toBeNull();
      }
    }

    // Verify unimodular inverse sample: A * A^-1 === I
    const invSample = syncExamples.find((e) => e.id === 'sync-inv-3x3');
    const expectedInv = [
      [-24, 18, 5],
      [20, -15, -4],
      [-5, 4, 1],
    ];
    for (let i = 0; i < 3; i++) {
      for (let j = 0; j < 3; j++) {
        let sum = 0;
        for (let k = 0; k < 3; k++) {
          sum += invSample.matrixA[i][k] * expectedInv[k][j];
        }
        expect(sum).toBe(i === j ? 1 : 0);
      }
    }

    // Verify cloneMatrix prevents mutating the built-in sample
    const mulSample = syncExamples.find((e) => e.id === 'sync-mul-3x3');
    const copied = cloneMatrix(mulSample.matrixA);
    copied[0][0] = 999;
    expect(mulSample.matrixA[0][0]).toBe(1);
  });
});

describe('formatters', () => {
  it('handles null/invalid metrics safely as UNKNOWN', () => {
    expect(formatPercent(null)).toBe('Không rõ (UNKNOWN)');
    expect(formatPercent(undefined)).toBe('Không rõ (UNKNOWN)');
    expect(formatPercent(-1)).toBe('Không rõ (UNKNOWN)');
    expect(formatPercent(45.67)).toBe('45.7%');
  });

  it('validates worker displayName between 1 and 64 visible characters', () => {
    expect(validateWorkerDisplayName('  Laptop A - Node 1  ')).toEqual({
      valid: true,
      value: 'Laptop A - Node 1',
      error: null,
    });
    expect(validateWorkerDisplayName('   ').valid).toBe(false);
    expect(validateWorkerDisplayName('a'.repeat(65)).valid).toBe(false);
    expect(validateWorkerDisplayName('bad\nname').valid).toBe(false);
  });
});

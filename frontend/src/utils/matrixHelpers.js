export const MAX_MATRIX_DIM = 5000;
export const MAX_MATRIX_CELLS = 25_000_000;

export const MATRIX_OPERATIONS = [
  { id: '+', label: 'Cộng (+)', unary: false },
  { id: '-', label: 'Trừ (-)', unary: false },
  { id: '%', label: 'Chia lấy dư (%)', unary: false },
  { id: 'x', label: 'Nhân (x)', unary: false },
  { id: 'scalar', label: 'Nhân vô hướng (scalar)', unary: true },
  { id: 'T', label: 'Chuyển vị (T)', unary: true },
  { id: 'inv', label: 'Nghịch đảo (inv)', unary: true },
  { id: 'det', label: 'Định thức (det)', unary: true },
  { id: 'rank', label: 'Hạng (rank)', unary: true },
];

export const MATRIX_SAMPLE_EXAMPLES = [
  // Sync (small & medium) examples
  {
    id: 'sync-mul-3x3',
    scaleMode: 'sync',
    label: 'Nhân 3×3 (cơ bản)',
    description: 'Nhân hai ma trận vuông 3×3.',
    expectedNote: 'C[0][0] = 30, C[1][1] = 81, C[2][2] = 150',
    operation: 'x',
    matrixA: [
      [1, 2, 3],
      [4, 5, 6],
      [7, 8, 9],
    ],
    matrixB: [
      [9, 8, 7],
      [6, 5, 4],
      [3, 2, 1],
    ],
  },
  {
    id: 'sync-mul-2x3-3x2',
    scaleMode: 'sync',
    label: 'Nhân 2×3 × 3×2',
    description: 'Nhân hai ma trận khác kích thước (A: 2×3, B: 3×2) cho kết quả 2×2.',
    expectedNote: 'Kết quả: [[58, 64], [139, 154]]',
    operation: 'x',
    matrixA: [
      [1, 2, 3],
      [4, 5, 6],
    ],
    matrixB: [
      [7, 8],
      [9, 10],
      [11, 12],
    ],
  },
  {
    id: 'sync-add-3x3',
    scaleMode: 'sync',
    label: 'Cộng 3×3',
    description: 'Cộng hai ma trận 3×3 sao cho mọi phần tử kết quả đều bằng 10.',
    expectedNote: 'Mọi phần tử của A + B đều bằng 10',
    operation: '+',
    matrixA: [
      [1, 2, 3],
      [4, 5, 6],
      [7, 8, 9],
    ],
    matrixB: [
      [9, 8, 7],
      [6, 5, 4],
      [3, 2, 1],
    ],
  },
  {
    id: 'sync-sub-3x3',
    scaleMode: 'sync',
    label: 'Trừ 3×3',
    description: 'Trừ từng phần tử giữa hai ma trận 3×3 (A - B).',
    expectedNote: 'A[0][0] - B[0][0] = 8, A[2][2] - B[2][2] = 0',
    operation: '-',
    matrixA: [
      [10, 12, 14],
      [16, 18, 20],
      [22, 24, 26],
    ],
    matrixB: [
      [2, 5, 7],
      [6, 9, 11],
      [10, 14, 26],
    ],
  },
  {
    id: 'sync-mod-3x3',
    scaleMode: 'sync',
    label: 'Chia lấy dư 3×3',
    description: 'Chia lấy dư từng phần tử A % B với các mẫu số dương khác 0.',
    expectedNote: 'Ví dụ: 17 % 5 = 2, 23 % 4 = 3',
    operation: '%',
    matrixA: [
      [17, 23, 31],
      [14, 29, 40],
      [19, 35, 50],
    ],
    matrixB: [
      [5, 4, 6],
      [3, 7, 9],
      [8, 6, 7],
    ],
  },
  {
    id: 'sync-scalar-3x3',
    scaleMode: 'sync',
    label: 'Nhân vô hướng (k=3)',
    description: 'Nhân ma trận 3×3 với hệ số vô hướng scalar = 3.',
    expectedNote: 'Mọi phần tử trong A được nhân với 3',
    operation: 'scalar',
    scalar: 3,
    matrixA: [
      [1, -2, 3],
      [4, 0, -5],
      [6, 7, 8],
    ],
  },
  {
    id: 'sync-transpose-2x3',
    scaleMode: 'sync',
    label: 'Chuyển vị 2×3',
    description: 'Chuyển vị ma trận chữ nhật 2×3 thành ma trận 3×2.',
    expectedNote: 'Dòng 0 ([1, 2, 3]) chuyển thành cột 0',
    operation: 'T',
    matrixA: [
      [1, 2, 3],
      [4, 5, 6],
    ],
  },
  {
    id: 'sync-inv-3x3',
    scaleMode: 'sync',
    label: 'Nghịch đảo 3×3',
    description: 'Ma trận khả nghịch có det(A) = 1 nên nghịch đảo gồm toàn số nguyên.',
    expectedNote: 'A⁻¹ = [[-24, 18, 5], [20, -15, -4], [-5, 4, 1]]',
    operation: 'inv',
    matrixA: [
      [1, 2, 3],
      [0, 1, 4],
      [5, 6, 0],
    ],
  },
  {
    id: 'sync-det-3x3',
    scaleMode: 'sync',
    label: 'Định thức 3×3',
    description: 'Ma trận vuông 3×3 có định thức khác 0 để kiểm tra phép tính det.',
    expectedNote: 'det(A) = -20',
    operation: 'det',
    matrixA: [
      [2, 5, 3],
      [1, -2, -1],
      [1, 3, 4],
    ],
  },
  {
    id: 'sync-rank-3x3',
    scaleMode: 'sync',
    label: 'Hạng 3×3 (suy biến)',
    description: 'Dòng 3 = dòng 1 + dòng 2 nên ma trận phụ thuộc tuyến tính.',
    expectedNote: 'rank(A) = 2 (nhỏ hơn kích thước 3)',
    operation: 'rank',
    matrixA: [
      [1, 2, 3],
      [4, 5, 6],
      [5, 7, 9],
    ],
  },

  // Async (large-scale) examples
  {
    id: 'async-mul-500-random',
    scaleMode: 'async',
    label: 'Nhân 500×500 (Ngẫu nhiên)',
    description: 'Bài toán nhân hai ma trận ngẫu nhiên 500×500 để kiểm tra nhanh tốc độ phân tán.',
    operation: 'x',
    rowsA: 500,
    colsA: 500,
    rowsB: 500,
    colsB: 500,
    taskCount: 0,
    genA: { generator: 'random-v1', seed: 42, min: 1, max: 10, val: 1 },
    genB: { generator: 'random-v1', seed: 99, min: 1, max: 10, val: 1 },
  },
  {
    id: 'async-mul-1000-sparse',
    scaleMode: 'async',
    label: 'Nhân 1000×1000 (Thưa 90%)',
    description: 'Nhân hai ma trận thưa (90% phần tử bằng 0) kích thước 1000×1000.',
    operation: 'x',
    rowsA: 1000,
    colsA: 1000,
    rowsB: 1000,
    colsB: 1000,
    taskCount: 0,
    genA: { generator: 'sparse-v1', seed: 101, min: 1, max: 10, val: 1 },
    genB: { generator: 'sparse-v1', seed: 202, min: 1, max: 10, val: 1 },
  },
  {
    id: 'async-mul-2000-random',
    scaleMode: 'async',
    label: 'Nhân 2000×2000 (Tải nặng)',
    description: 'Nhân ma trận cỡ lớn 2000×2000 để quan sát chia task và Speedup giữa các Worker.',
    operation: 'x',
    rowsA: 2000,
    colsA: 2000,
    rowsB: 2000,
    colsB: 2000,
    taskCount: 0,
    genA: { generator: 'random-v1', seed: 42, min: 1, max: 5, val: 1 },
    genB: { generator: 'random-v1', seed: 77, min: 1, max: 5, val: 1 },
  },
  {
    id: 'async-add-3000-constant',
    scaleMode: 'async',
    label: 'Cộng 3000×3000 (Hằng số)',
    description: 'Cộng hai ma trận hằng số 3000×3000 (A=2, B=5 → kết quả toàn 7).',
    expectedNote: 'Dễ kiểm chứng: mọi phần tử đều bằng 7',
    operation: '+',
    rowsA: 3000,
    colsA: 3000,
    rowsB: 3000,
    colsB: 3000,
    taskCount: 0,
    genA: { generator: 'constant-v1', seed: 42, min: 1, max: 10, val: 2 },
    genB: { generator: 'constant-v1', seed: 99, min: 1, max: 10, val: 5 },
  },
  {
    id: 'async-transpose-2000x3000',
    scaleMode: 'async',
    label: 'Chuyển vị 2000×3000',
    description: 'Chuyển vị ma trận chữ nhật lớn 2000×3000 thành 3000×2000.',
    operation: 'T',
    rowsA: 2000,
    colsA: 3000,
    taskCount: 0,
    genA: { generator: 'random-v1', seed: 123, min: 1, max: 20, val: 1 },
  },
  {
    id: 'async-inv-500-identity',
    scaleMode: 'async',
    label: 'Nghịch đảo 500×500 (Đơn vị)',
    description: 'Nghịch đảo ma trận đơn vị 500×500 (luôn khả nghịch, kết quả = I).',
    expectedNote: 'Dễ kiểm chứng: I⁻¹ = I',
    operation: 'inv',
    rowsA: 500,
    colsA: 500,
    taskCount: 0,
    genA: { generator: 'identity-v1', seed: 42, min: 1, max: 10, val: 1 },
  },
  {
    id: 'async-det-500-random',
    scaleMode: 'async',
    label: 'Định thức 500×500',
    description: 'Tính định thức ma trận ngẫu nhiên 500×500 trên cụm Worker.',
    operation: 'det',
    rowsA: 500,
    colsA: 500,
    taskCount: 0,
    genA: { generator: 'random-v1', seed: 42, min: 1, max: 5, val: 1 },
  },
  {
    id: 'async-rank-500-random',
    scaleMode: 'async',
    label: 'Hạng 500×500',
    description: 'Tính hạng ma trận ngẫu nhiên 500×500 trên cụm Worker.',
    operation: 'rank',
    rowsA: 500,
    colsA: 500,
    taskCount: 0,
    genA: { generator: 'random-v1', seed: 42, min: 0, max: 5, val: 1 },
  },
];

export function cloneMatrix(matrix) {
  return Array.isArray(matrix) ? matrix.map((row) => [...row]) : [];
}

export function isUnaryOperation(op) {
  const normalized = String(op || '').trim().toLowerCase();
  return ['t', 'transpose', 'inv', 'inverse', 'det', 'determinant', 'rank', 'scalar', '*s', 'k*a'].includes(
    normalized
  );
}

export function validateMatrixDimensions(operation, rowsA, colsA, rowsB = 1, colsB = 1, scalar = 2) {
  const op = String(operation || '').trim().toLowerCase();
  const supported = ['+', '-', '%', 'x', '*', 'scalar', 't', 'inv', 'det', 'rank'];
  if (!supported.includes(op)) {
    return `Phép toán không được hỗ trợ: ${operation}`;
  }

  if (!Number.isInteger(rowsA) || !Number.isInteger(colsA) || rowsA <= 0 || colsA <= 0) {
    return 'Kích thước Ma trận A phải là số nguyên dương lớn hơn 0.';
  }
  if (rowsA > MAX_MATRIX_DIM || colsA > MAX_MATRIX_DIM || rowsA * colsA > MAX_MATRIX_CELLS) {
    return 'Ma trận A vượt quá giới hạn tối đa 5000 × 5000 (25.000.000 phần tử).';
  }

  if (op === 'scalar' && !Number.isFinite(Number(scalar))) {
    return 'Hệ số vô hướng (scalar) phải là số hữu hạn.';
  }

  if (['inv', 'det'].includes(op) && rowsA !== colsA) {
    return `Phép toán '${operation}' yêu cầu Ma trận A phải là ma trận vuông (số dòng = số cột).`;
  }

  if (!isUnaryOperation(op)) {
    if (!Number.isInteger(rowsB) || !Number.isInteger(colsB) || rowsB <= 0 || colsB <= 0) {
      return 'Kích thước Ma trận B phải là số nguyên dương lớn hơn 0.';
    }
    if (rowsB > MAX_MATRIX_DIM || colsB > MAX_MATRIX_DIM || rowsB * colsB > MAX_MATRIX_CELLS) {
      return 'Ma trận B vượt quá giới hạn tối đa 5000 × 5000 (25.000.000 phần tử).';
    }
    if (op === 'x' || op === '*') {
      if (colsA !== rowsB) {
        return `Nhân ma trận (x) yêu cầu số cột của A (${colsA}) phải bằng số dòng của B (${rowsB}).`;
      }
      if (rowsA > MAX_MATRIX_DIM || colsB > MAX_MATRIX_DIM || rowsA * colsB > MAX_MATRIX_CELLS) {
        return 'Ma trận kết quả (rowsA × colsB) vượt quá giới hạn tối đa 5000 × 5000 (25.000.000 phần tử).';
      }
    } else if (rowsA !== rowsB || colsA !== colsB) {
      return `Phép toán '${operation}' yêu cầu Ma trận A ([${rowsA}×${colsA}]) và B ([${rowsB}×${colsB}]) có cùng kích thước.`;
    }
  }

  return null;
}

export function createFilledMatrix(rows, cols, fill = 'random') {
  const matrix = [];
  for (let r = 0; r < rows; r++) {
    const row = [];
    for (let c = 0; c < cols; c++) {
      if (fill === 'identity') {
        row.push(r === c ? 1 : 0);
      } else if (fill === 'zero') {
        row.push(0);
      } else {
        row.push(Math.floor(Math.random() * 9) + 1);
      }
    }
    matrix.push(row);
  }
  return matrix;
}

export function resizeMatrix(prev, newRows, newCols) {
  const out = [];
  for (let r = 0; r < newRows; r++) {
    const row = [];
    for (let c = 0; c < newCols; c++) {
      const existing = prev?.[r]?.[c];
      row.push(Number.isFinite(Number(existing)) ? Number(existing) : 0);
    }
    out.push(row);
  }
  return out;
}

export function parseMatrixText(text) {
  if (!text || !text.trim()) {
    return { error: 'Nội dung dữ liệu ma trận đang trống.', matrix: null };
  }
  const lines = text
    .trim()
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line.length > 0);

  if (lines.length === 0) {
    return { error: 'Không tìm thấy dòng dữ liệu nào.', matrix: null };
  }

  const parsed = [];
  let expectedCols = null;

  for (let i = 0; i < lines.length; i++) {
    const tokens = lines[i].split(/[\s,;|\t]+/).filter(Boolean);
    if (tokens.length === 0) {
      return { error: `Dòng ${i + 1} không chứa giá trị hợp lệ.`, matrix: null };
    }
    if (expectedCols === null) {
      expectedCols = tokens.length;
    } else if (tokens.length !== expectedCols) {
      return {
        error: `Số cột không đồng nhất ở dòng ${i + 1} (có ${tokens.length} cột, cần ${expectedCols} cột).`,
        matrix: null,
      };
    }
    const row = [];
    for (let j = 0; j < tokens.length; j++) {
      const val = Number(tokens[j]);
      if (!Number.isFinite(val)) {
        return { error: `Giá trị không phải số hợp lệ tại dòng ${i + 1}, cột ${j + 1}: "${tokens[j]}"`, matrix: null };
      }
      row.push(val);
    }
    parsed.push(row);
  }

  if (parsed.length > MAX_MATRIX_DIM || expectedCols > MAX_MATRIX_DIM || parsed.length * expectedCols > MAX_MATRIX_CELLS) {
    return { error: 'Ma trận vượt quá giới hạn tối đa 5000 × 5000 (25.000.000 phần tử).', matrix: null };
  }

  return { error: null, matrix: parsed };
}

export function matrixToCsv(matrix) {
  if (!Array.isArray(matrix) || matrix.length === 0) return '';
  return matrix.map((row) => row.join(',')).join('\n');
}

export function downloadTextFile(filename, content, mimeType = 'text/csv;charset=utf-8;') {
  const blob = new Blob([content], { type: mimeType });
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = filename;
  document.body.appendChild(link);
  link.click();
  document.body.removeChild(link);
  URL.revokeObjectURL(url);
}

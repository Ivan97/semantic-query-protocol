/**
 * 种子数据 —— 逐行抄自 `docker/mysql/init/02-seed.sql`，不是另编的一份。
 *
 * 可核对的分组合计（gmv / book_quantity）：
 *   city         北京 3000/8   上海 2500/6   杭州 2000/5      合计 7500/19
 *   seller_id    1001 3700     1002 2300     1003 1500
 *   channel      app  4300     h5   2200     NULL 1000
 *   member_level gold 3300     silver 2500   bronze 1700
 *
 * 两行 `channel` 是 NULL，用来演示 `nulls[i]` 与空字符串必须区分显示。
 * decimal 一律以字符串承载，聚合走整数分，永不经过 Number()。
 */

export interface SeedRow {
  seller_id: number;
  seller_nick: string;
  city: string;
  mobile: string;
  channel: string | null;
  member_level: string;
  order_time: string;
  note: string;
  geo_point: string;
  audit_note: string;
  gmv: string;
  book_quantity: number;
  internal_cost: string;
}

export const SEED_ROWS: readonly SeedRow[] = [
  mk(1001, '亚朵酒店', '北京', '13800000001', 'app', 'gold', '2026-01-05', '连住三晚', '116.40,39.90', '风控留痕 A', '1200.00', 3, '120.00'),
  mk(1001, '亚朵酒店', '北京', '13800000002', 'h5', 'silver', '2026-01-05', '协议价', '116.41,39.91', '风控留痕 B', '800.00', 2, '80.00'),
  mk(1002, '全季酒店', '北京', '13800000003', 'app', 'bronze', '2026-01-06', '含早餐', '116.42,39.92', '风控留痕 C', '600.00', 1, '60.00'),
  mk(1003, '如家', '北京', '13800000004', null, 'gold', '2026-01-12', '免费取消', '116.43,39.93', '风控留痕 D', '400.00', 2, '40.00'),
  mk(1001, '亚朵酒店', '上海', '13800000005', 'app', 'gold', '2026-01-06', '连住两晚', '121.47,31.23', '风控留痕 E', '1000.00', 2, '100.00'),
  mk(1002, '全季酒店', '上海', '13800000006', 'h5', 'silver', '2026-01-12', '协议价', '121.48,31.24', '风控留痕 F', '900.00', 3, '90.00'),
  mk(1003, '如家', '上海', '13800000007', null, 'bronze', '2026-02-02', '含早餐', '121.49,31.25', '风控留痕 G', '600.00', 1, '60.00'),
  mk(1001, '亚朵酒店', '杭州', '13800000008', 'app', 'gold', '2026-02-02', '连住三晚', '120.15,30.28', '风控留痕 H', '700.00', 2, '70.00'),
  mk(1002, '全季酒店', '杭州', '13800000009', 'app', 'silver', '2026-03-10', '免费取消', '120.16,30.29', '风控留痕 I', '800.00', 2, '80.00'),
  mk(1003, '如家', '杭州', '13800000010', 'h5', 'bronze', '2026-03-10', '协议价', '120.17,30.30', '风控留痕 J', '500.00', 1, '50.00'),
];

function mk(
  seller_id: number,
  seller_nick: string,
  city: string,
  mobile: string,
  channel: string | null,
  member_level: string,
  order_time: string,
  note: string,
  geo_point: string,
  audit_note: string,
  gmv: string,
  book_quantity: number,
  internal_cost: string,
): SeedRow {
  return {
    seller_id,
    seller_nick,
    city,
    mobile,
    channel,
    member_level,
    order_time,
    note,
    geo_point,
    audit_note,
    gmv,
    book_quantity,
    internal_cost,
  };
}

export type CellValue = string | number | null;

export function cell(row: SeedRow, field: string): CellValue {
  const value = (row as unknown as Record<string, CellValue>)[field];
  return value === undefined ? null : value;
}

// ---------------------------------------------------------------- decimal

/** 「1200.00」→ 120000（分）。整个 mock 的 decimal 运算都走这条路径。 */
export function toCents(text: string): bigint {
  const negative = text.trim().startsWith('-');
  const [intPart = '0', fracPart = ''] = text.trim().replace('-', '').split('.');
  const frac = (fracPart + '00').slice(0, 2);
  const cents = BigInt(intPart) * 100n + BigInt(frac);
  return negative ? -cents : cents;
}

export function fromCents(cents: bigint): string {
  const negative = cents < 0n;
  const abs = negative ? -cents : cents;
  const int = abs / 100n;
  const frac = (abs % 100n).toString().padStart(2, '0');
  return `${negative ? '-' : ''}${int}.${frac}`;
}

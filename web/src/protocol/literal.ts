/**
 * 类型化字面量的构造、显示与解析。
 *
 * 一条硬规则贯穿全文件：**decimal 的 `v` 必须是字符串**。
 * JSON number 是 IEEE double，金额过一遍必丢精度 —— 所以整个 UI 里
 * decimal 从输入框到请求体全程都是字符串，从不经过 Number()。
 */

import type { FieldSpec, Literal, ValueType } from './types';
import { ValueType as VT } from './types';

/** 字段的语义类型 → 该字段的字面量默认 `t`。 */
export function literalTypeForField(field: FieldSpec): ValueType {
  return field.type;
}

export function emptyLiteral(t: ValueType): Literal {
  switch (t) {
    case VT.STRING:
      return { t, v: '' };
    case VT.INT:
      return { t, v: 0 };
    case VT.DECIMAL:
      return { t, v: '0' }; // 字符串，不是 0
    case VT.BOOL:
      return { t, v: false };
    case VT.DATE:
      return { t, v: todayIso() };
    case VT.TIMESTAMP:
      return { t, v: `${todayIso()}T00:00:00+08:00` };
    case VT.NULL:
      return { t };
    case VT.RELATIVE:
      return { t, v: 'P7D', anchor: 'today', tz: 'Asia/Shanghai' };
  }
}

function todayIso(): string {
  return new Date().toISOString().slice(0, 10);
}

/** 输入框里显示的文本形态。 */
export function literalToText(lit: Literal): string {
  if (lit.t === VT.NULL) return '';
  if (lit.v === undefined) return '';
  return String(lit.v);
}

/**
 * 把输入框文本收回成一个字面量。**类型标签不由文本推断** ——
 * 它来自字段声明（`t` 参数），这正是紧凑绑定「类型从 schema 来」的同一条设计。
 */
export function textToLiteral(t: ValueType, text: string, prev?: Literal): Literal {
  switch (t) {
    case VT.INT: {
      // 空串或非法输入保留原值的数值形态，避免把 NaN 送进请求体。
      const n = Number.parseInt(text, 10);
      return { t, v: Number.isFinite(n) ? n : 0 };
    }
    case VT.BOOL:
      return { t, v: text === 'true' };
    case VT.NULL:
      return { t };
    case VT.RELATIVE:
      return {
        t,
        v: text,
        anchor: prev?.anchor ?? 'today',
        tz: prev?.tz ?? 'Asia/Shanghai',
      };
    // string / decimal / date / timestamp 全部原样承载为字符串
    default:
      return { t, v: text };
  }
}

/** HTML input 的 type 属性。int 用 number，decimal **刻意不用** —— 见文件头。 */
export function inputTypeFor(t: ValueType): string {
  switch (t) {
    case VT.INT:
      return 'number';
    case VT.DATE:
      return 'date';
    default:
      return 'text';
  }
}

export function inputPlaceholder(t: ValueType): string {
  switch (t) {
    case VT.DECIMAL:
      return '1234.56（字符串编码）';
    case VT.TIMESTAMP:
      return '2026-08-20T14:30:00+08:00';
    case VT.DATE:
      return '2026-08-20';
    case VT.RELATIVE:
      return 'P7D';
    default:
      return '';
  }
}

/** 一行摘要，用于 AST 标签与折叠态展示。 */
export function describeLiteral(lit: Literal): string {
  if (lit.t === VT.NULL) return 'null';
  if (lit.t === VT.RELATIVE) {
    return `${lit.v}@${lit.anchor ?? 'now'}[${lit.tz ?? '?'}]`;
  }
  // 单引号：与后端 AST 的 label 一致，也更像 SQL 字面量。
  if (lit.t === VT.STRING) return `'${String(lit.v ?? '').replace(/'/g, "''")}'`;
  return String(lit.v ?? '');
}

/** 字面量的 `t` 与字段声明的 `type` 是否相容。用于 mock 校验器。 */
export function typeCompatible(fieldType: ValueType, lit: Literal): boolean {
  if (lit.t === VT.NULL) return true;
  if (lit.t === VT.RELATIVE) return fieldType === VT.DATE || fieldType === VT.TIMESTAMP;
  return lit.t === fieldType;
}

/**
 * JSON Pointer（RFC 6901）工具 —— 校验违规与 AST 节点共用的坐标系。
 *
 * `violations[i].target` 与 `ast.pointer` 都是这套坐标。整个控制台只有
 * 这一处定位机制：校验面板高亮控件、AST 反查控件，走的是同一个函数。
 */

import { PredicateType, type Predicate, type Query } from './types';

export const ROOT = '';

export function join(base: string, ...segments: (string | number)[]): string {
  return segments.reduce<string>((acc, seg) => `${acc}/${escapeSegment(String(seg))}`, base);
}

export function escapeSegment(segment: string): string {
  return segment.replace(/~/g, '~0').replace(/\//g, '~1');
}

export function unescapeSegment(segment: string): string {
  return segment.replace(/~1/g, '/').replace(/~0/g, '~');
}

export function segments(pointer: string): string[] {
  if (pointer === ROOT) return [];
  return pointer.slice(1).split('/').map(unescapeSegment);
}

/** `child` 是否落在 `ancestor` 之内（含相等）。 */
export function contains(ancestor: string, child: string): boolean {
  if (ancestor === ROOT) return true;
  return child === ancestor || child.startsWith(`${ancestor}/`);
}

/**
 * 把一个 target 归属到最贴近它的**已渲染控件**。
 *
 * 后端给的 target 常常比控件更深（`/where/operands/0/type` 指向运算符本身，
 * 而控件是整条 `/where/operands/0`）。取「所有控件指针里、包含该 target 的
 * 最长那个」——最长即最具体。找不到就归到根，由校验面板兜底展示。
 */
export function ownerOf(target: string, controlPointers: readonly string[]): string {
  let best = ROOT;
  for (const p of controlPointers) {
    if (contains(p, target) && p.length > best.length) best = p;
  }
  return best;
}

/**
 * 枚举当前 query 中所有「有对应控件」的指针。
 *
 * 与 UI 的渲染结构严格对应：加了新控件就要在这里补一条，否则它上面的错误
 * 会被归到父控件 —— 那正是「只在角落弹一句话」的退化形态。
 */
export function collectControlPointers(query: Query): string[] {
  const out: string[] = [ROOT];

  query.select.forEach((projection, i) => {
    const base = join(ROOT, 'select', i);
    out.push(base);
    if (projection.kind === 'measure' && projection.where) {
      collectPredicatePointers(projection.where, join(base, 'where'), out);
    }
  });

  if (query.where) collectPredicatePointers(query.where, join(ROOT, 'where'), out);

  (query.orderBy ?? []).forEach((_, i) => out.push(join(ROOT, 'orderBy', i)));

  out.push(join(ROOT, 'page'));
  out.push(join(ROOT, 'context'));
  out.push(join(ROOT, 'context', 'tenant'));
  out.push(join(ROOT, 'context', 'actor'));
  out.push(join(ROOT, 'context', 'purpose'));
  out.push(join(ROOT, 'options'));
  out.push(join(ROOT, 'options', 'hints'));

  return out;
}

function collectPredicatePointers(node: Predicate, at: string, out: string[]): void {
  out.push(at);
  if (node.type === PredicateType.AND || node.type === PredicateType.OR) {
    node.operands.forEach((child, i) =>
      collectPredicatePointers(child, join(at, 'operands', i), out),
    );
  } else if (node.type === PredicateType.NOT) {
    collectPredicatePointers(node.operand, join(at, 'operand'), out);
  }
}

/** 按指针读取 query 里的子节点。找不到返回 undefined。 */
export function resolve(root: unknown, pointer: string): unknown {
  let cursor: unknown = root;
  for (const seg of segments(pointer)) {
    if (cursor === null || typeof cursor !== 'object') return undefined;
    cursor = (cursor as Record<string, unknown>)[seg];
  }
  return cursor;
}

/** 给人看的短标签，例如 `/where/operands/1` → `where[1]`。 */
export function humanize(pointer: string): string {
  if (pointer === ROOT) return '(整个查询)';
  const parts = segments(pointer);
  let label = '';
  for (const seg of parts) {
    if (/^\d+$/.test(seg)) label += `[${seg}]`;
    else label += label === '' ? seg : `.${seg}`;
  }
  return label;
}

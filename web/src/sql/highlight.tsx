/**
 * 极简 SQL tokenizer。够用就行，不引第三方库 —— 这个面板要展示的是
 * 「值不在 SQL 文本里」，不是语法高亮本身。
 *
 * `?` 单独着色：它是这个面板最该被看见的字符。
 */

import type { ReactNode } from 'react';

const KEYWORDS = new Set([
  'select', 'from', 'where', 'group', 'by', 'having', 'order', 'limit', 'offset',
  'and', 'or', 'not', 'in', 'is', 'null', 'as', 'asc', 'desc', 'case', 'when',
  'then', 'else', 'end', 'between', 'like', 'escape', 'set', 'distinct', 'on',
  'join', 'left', 'inner', 'interval', 'cast',
]);

type Kind =
  | 'keyword'
  | 'function'
  | 'ident'
  | 'string'
  | 'number'
  | 'param'
  | 'comment'
  | 'punct'
  | 'plain';

interface Token {
  kind: Kind;
  text: string;
}

export function tokenize(sql: string): Token[] {
  const out: Token[] = [];
  let i = 0;

  const push = (kind: Kind, text: string) => {
    if (text) out.push({ kind, text });
  };

  while (i < sql.length) {
    const ch = sql[i] as string;

    // 块注释 —— MySQL 的 hint 就长这样：/*+ MAX_EXECUTION_TIME(5000) */
    if (ch === '/' && sql[i + 1] === '*') {
      const end = sql.indexOf('*/', i + 2);
      const stop = end === -1 ? sql.length : end + 2;
      push('comment', sql.slice(i, stop));
      i = stop;
      continue;
    }

    if (ch === '-' && sql[i + 1] === '-') {
      const end = sql.indexOf('\n', i);
      const stop = end === -1 ? sql.length : end;
      push('comment', sql.slice(i, stop));
      i = stop;
      continue;
    }

    if (ch === "'") {
      let j = i + 1;
      while (j < sql.length && sql[j] !== "'") j += 1;
      push('string', sql.slice(i, Math.min(j + 1, sql.length)));
      i = j + 1;
      continue;
    }

    if (ch === '`') {
      let j = i + 1;
      while (j < sql.length && sql[j] !== '`') j += 1;
      push('ident', sql.slice(i, Math.min(j + 1, sql.length)));
      i = j + 1;
      continue;
    }

    if (ch === '?') {
      push('param', ch);
      i += 1;
      continue;
    }

    if (/\d/.test(ch)) {
      let j = i;
      while (j < sql.length && /[\d.]/.test(sql[j] as string)) j += 1;
      push('number', sql.slice(i, j));
      i = j;
      continue;
    }

    if (/[A-Za-z_]/.test(ch)) {
      let j = i;
      while (j < sql.length && /[A-Za-z0-9_.]/.test(sql[j] as string)) j += 1;
      const word = sql.slice(i, j);
      if (KEYWORDS.has(word.toLowerCase())) push('keyword', word);
      else if (sql[j] === '(') push('function', word);
      else push('ident', word);
      i = j;
      continue;
    }

    if (/[(),=<>!*+\-/;]/.test(ch)) {
      push('punct', ch);
      i += 1;
      continue;
    }

    let j = i;
    while (j < sql.length && /\s/.test(sql[j] as string)) j += 1;
    if (j > i) {
      push('plain', sql.slice(i, j));
      i = j;
      continue;
    }

    push('plain', ch);
    i += 1;
  }

  return out;
}

export function HighlightedSql({ sql }: { sql: string }): ReactNode {
  return (
    <pre className="sql mono">
      {tokenize(sql).map((token, index) =>
        token.kind === 'plain' ? (
          token.text
        ) : (
          <span key={index} className={`tok-${token.kind}`}>
            {token.text}
          </span>
        ),
      )}
    </pre>
  );
}

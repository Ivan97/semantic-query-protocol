#!/usr/bin/env python3
"""用例目录的覆盖对账。

从 schema/*.json【推导】出协议面 —— 闭集取值、各对象的属性名 ——
再拿 docs/design/use-case-catalog.md 里的 `covers:` 标签对账。

为什么推导而不是手写一份清单：手写的清单会漂。协议里加一个新的粒度，
手写清单不会自己长出一行，于是「覆盖完整」这句话就悄悄变成假的。
推导出来的清单会自己长，长出来没人认领就红。

两个方向都查：
  缺覆盖   协议里有、没有用例认领 —— 「覆盖完整」是假的
  陈旧豁免 豁免表里有、但其实已经被覆盖，或者协议里已经没有这一项
           （陈旧的豁免和缺失的覆盖一样糟：它让豁免表不再可信）
"""
from __future__ import annotations

import json
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]
DOC = ROOT / 'docs/design/use-case-catalog.md'

# 豁免：协议面里存在，但要求一条用例专门认领它没有意义。
# 每一条都要写清理由 —— 没有理由的豁免就是「测不过就加进来」。
EXEMPT: dict[str, str] = {
    'relation:name':  '关系的内部标识，任何一条用到关系的用例都必然带着它',
    'relation:alias': '同上，且缺省等于 name',
    'physical:alias': '缺省等于表名，纯 SQL 生成细节',
    'literal:v':      'literal 的值槽，不是一个可枚举的取值',
    'literal:t':      '同上：t 的取值已按 literal:<t> 单独对账',
    'literal:anchor': '锚点已按 anchor:<v> 单独对账',
    'literal:tz':     '时区是自由字符串，不是闭集',
}


def load(name: str) -> dict:
    return json.loads((ROOT / 'schema' / name).read_text(encoding='utf-8'))


def surface() -> dict[str, str]:
    """协议面 → {条目: 它从哪推导出来}。"""
    q, m = load('query.schema.json'), load('model.schema.json')
    out: dict[str, str] = {}

    def enum_of(schema: dict, defname: str, prefix: str) -> None:
        for v in schema['$defs'][defname]['enum']:
            out[f'{prefix}:{v}'] = f'{defname}.enum'

    # ---- 查询侧闭集
    for defname, prefix in [('granularity', 'granularity'), ('datePart', 'datePart'),
                            ('agg', 'agg'), ('scope', 'scope'), ('direction', 'direction'),
                            ('nulls', 'nulls'), ('fillMode', 'fillMode'),
                            ('fillRange', 'fillRange'), ('compareOutput', 'compareOutput'),
                            ('anchor', 'anchor')]:
        enum_of(q, defname, prefix)

    # 字面量类型
    for v in q['$defs']['literal']['properties']['t']['enum']:
        out[f'literal:{v}'] = 'literal.t.enum'

    # 谓词：判别式联合里的每一个 type
    for o in q['$defs']['predicate']['oneOf']:
        t = o['properties'].get('type', {})
        vals = t.get('enum') or ([t['const']] if 'const' in t else ['x'])
        for v in vals:
            out[f'predicate:{v}'] = 'predicate.oneOf'

    # ---- 模型侧闭集
    enum_of(m, 'valueType', 'valueType')
    enum_of(m, 'fnName', 'fn')
    for v in m['properties']['weekStart']['enum']:
        out[f'weekStart:{v}'] = 'weekStart.enum'
    for v in m['$defs']['relation']['properties']['kind']['enum']:
        out[f'relKind:{v}'] = 'relation.kind.enum'
    for v in m['$defs']['engine']['properties']['capabilities']['propertyNames']['enum']:
        out[f'cap:{v}'] = 'engine.capabilities.propertyNames'

    # ---- 各对象的属性名（这些是「协议的表面积」，不是闭集取值）
    def props(schema: dict, path: list[str], prefix: str, where: str) -> None:
        node = schema
        for k in path:
            node = node[k]
        for name in node['properties']:
            out[f'{prefix}:{name}'] = where

    props(q, ['$defs', 'options'], 'options', 'query.options')
    props(q, ['$defs', 'page'], 'page', 'query.page')
    props(q, ['$defs', 'context'], 'context', 'query.context')
    props(q, ['$defs', 'literal'], 'literal', 'query.literal')
    props(m, ['$defs', 'field'], 'field', 'model.field')
    props(m, ['$defs', 'limits'], 'limits', 'model.limits')
    props(m, ['$defs', 'engine'], 'engine', 'model.engine')
    props(m, ['$defs', 'physical'], 'physical', 'model.physical')
    props(m, ['$defs', 'relation'], 'relation', 'model.relation')
    for name in m['properties']:
        out[f'model:{name}'] = 'model 顶层'

    # ---- 表达式四型（$defs 名字即形态）
    for defname, tag in [('columnExpr', 'column'), ('fnCall', 'fnCall'),
                         ('nativeExpr', 'native'), ('modelConst', 'const')]:
        assert defname in m['$defs'], defname
        out[f'expr:{tag}'] = f'model.$defs.{defname}'

    # ---- 控制面动词：schema 里没有，只能手列。手列的部分要标出来。
    for v in ['lint', 'create', 'update', 'delete', 'version', 'snapshot']:
        out[f'ctrl:{v}'] = '手列（控制面动词不在 schema 里）'

    return out


def claimed() -> set[str]:
    text = DOC.read_text(encoding='utf-8')
    tags: set[str] = set()
    for block in re.findall(r'<!--\s*covers:(.*?)-->', text, re.S):
        for item in block.split(','):
            item = item.strip()
            if item:
                tags.add(item)
    return tags


def main() -> int:
    surf = surface()
    got = claimed()

    missing = sorted(k for k in surf if k not in got and k not in EXEMPT)
    unknown = sorted(t for t in got if t not in surf)
    stale_covered = sorted(k for k in EXEMPT if k in got)
    stale_gone = sorted(k for k in EXEMPT if k not in surf)

    print(f'协议面 {len(surf)} 项 | 用例认领 {len(got)} 项 | 豁免 {len(EXEMPT)} 项')

    if missing:
        print(f'\n缺覆盖 {len(missing)} 项 —— 协议里有，没有任何一条用例认领：')
        for k in missing:
            print(f'    {k:34} 来自 {surf[k]}')
    if unknown:
        print(f'\n认领了协议面上没有的 {len(unknown)} 项 —— 标签写错了，或协议改过了：')
        for t in unknown:
            print(f'    {t}')
    if stale_covered:
        print(f'\n陈旧豁免 {len(stale_covered)} 项 —— 豁免了却其实被覆盖，删掉豁免：')
        for k in stale_covered:
            print(f'    {k}')
    if stale_gone:
        print(f'\n陈旧豁免 {len(stale_gone)} 项 —— 协议里已经没有这一项：')
        for k in stale_gone:
            print(f'    {k}')

    bad = len(missing) + len(unknown) + len(stale_covered) + len(stale_gone)
    print('\n' + ('全部认领，零陈旧豁免' if not bad else f'**{bad} 处待办**'))
    return 1 if bad else 0


if __name__ == '__main__':
    sys.exit(main())

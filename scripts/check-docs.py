#!/usr/bin/env python3
"""文档对账 —— 把「文档里写的数字」与「仓库里实际的数字」逐条比对。

这个仓库的文档里有大量定量声明（用例条数、错误码个数、测试项数）。
它们会过时，而且**过时得很安静**：没有任何东西会因为 README 少写一条用例而变红。

本轮就抓到两处：执行用例早已从 38 涨到 52，而 §2 还写着 38；
`DatePart` 早已做完，而 §2 还标着「待做」。

用法：

    python3 scripts/check-docs.py        # 退出码非 0 表示有对不上的

它同时检查所有 markdown 里的相对链接与锚点是否解析得到。
"""

from __future__ import annotations

import glob
import json
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]

LINK = re.compile(r'\[[^\]]*\]\(([^)]+)\)')


def anchors_of(path: pathlib.Path) -> set[str]:
    out: set[str] = set()
    try:
        text = path.read_text(encoding='utf-8')
    except OSError:
        return out
    for m in re.finditer(r'<a id="([^"]+)"', text):
        out.add(m.group(1))
    for m in re.finditer(r'^#{1,6}\s+(.+?)\s*$', text, re.M):
        title = re.sub(r'[`*<>]|</?[a-z]+>', '', m.group(1)).strip()
        slug = re.sub(r'[^\w一-鿿\- ]', '', title).strip().lower().replace(' ', '-')
        out.add(slug)
    return out


def check_links() -> list[str]:
    bad: list[str] = []
    files = [pathlib.Path(f) for f in glob.glob(str(ROOT / '**/*.md'), recursive=True)
             if 'node_modules' not in f and '/target/' not in f and '.venv' not in f]
    for f in files:
        for target in LINK.findall(f.read_text(encoding='utf-8')):
            if target.startswith(('http://', 'https://', 'mailto:')):
                continue
            path_part, _, frag = target.partition('#')
            dest = (f.parent / path_part).resolve() if path_part else f
            if not dest.exists():
                bad.append(f'{f.relative_to(ROOT)} -> {target} (文件不存在)')
            elif frag and str(dest).endswith('.md') and frag not in anchors_of(dest):
                bad.append(f'{f.relative_to(ROOT)} -> {target} (锚点不存在)')
    print(f'链接检查：{len(files)} 个 md 文件，{len(bad)} 处失效')
    for b in bad:
        print('   ', b)
    return bad


def main() -> int:
    bad = check_links()

    cases = {pathlib.Path(f).name: len(json.load(open(f, encoding='utf-8'))['cases'])
             for f in glob.glob(str(ROOT / 'conformance/*cases*.json'))}
    cross = sum(n for k, n in cases.items() if 'execution' not in k)
    execution = cases['execution-cases.json']
    codes = len(re.findall(
        r'String\s+\w+\s*=\s*"\w+"',
        (ROOT / 'java/protocol/src/main/java/dev/sqp/validate/ErrorCode.java')
        .read_text(encoding='utf-8')))
    warns = len(re.findall(
        r'String\s+\w+\s*=\s*"\w+"',
        (ROOT / 'java/protocol/src/main/java/dev/sqp/validate/WarningCode.java')
        .read_text(encoding='utf-8')))
    models = len(glob.glob(str(ROOT / 'conformance/model.*.json')))
    # SchemaConformanceTest 的 CASE_FILES —— 改那个列表时这里也要改
    schema_q = sum(cases[k] for k in ('cases.json', 'capability-cases.json',
                                      'partition-cases.json', 'hint-cases.json'))

    handoff = (ROOT / 'HANDOFF.md').read_text(encoding='utf-8')
    readme = (ROOT / 'README.md').read_text(encoding='utf-8')
    arch = (ROOT / 'docs/architecture.md').read_text(encoding='utf-8')

    print(f'\n实际：跨语言 {cross} | 执行 {execution} | 合计 {cross + execution} '
          f'| 错误码 {codes} | 告警码 {warns} | 模型 fixture {models} '
          f'| schema 对账查询 {schema_q}')

    claims = [
        (handoff, f'{cross} 条跨语言'),
        (handoff, f'{execution} 条执行'),
        (handoff, f'{cross + execution} 条一致性用例'),
        (handoff, f'{codes} 个错误码 / {warns} 个告警码'),
        (handoff, f'{models} 个模型 fixture'),
        (handoff, f'{execution} 条用例各跑两遍'),
        (readme, f'**{codes} 个错误码全表**'),
        (readme, f'**{cross} 条跨语言用例**'),
        (readme, f'{execution} 条执行用例'),
        (readme, f'全部 {cross} 条用例'),
        (readme, f'全部 {schema_q} 条查询'),
        # 下面三句曾经各自漂了好几轮 —— 漂得掉，是因为没人盯着它们。
        # 对账脚本抓不到的地方，就是下一个会漂的地方。
        (readme, f'`execution-cases.json` 的 {execution} 条 × 2 个引擎'),
        (arch, f'对全部 {schema_q} 条查询的结构裁决'),
        (arch, f'合计  {cross} 条'),
        (arch, f'执行           {execution} 条'),
    ]
    missing = 0
    for text, claim in claims:
        ok = claim in text
        missing += 0 if ok else 1
        print(('  OK   ' if ok else '  MISS '), claim)

    missing += check_breakdown(arch, cases)
    return 1 if (bad or missing) else 0


def check_breakdown(arch: str, cases: dict[str, int]) -> int:
    """docs/architecture.md 里那张<b>逐文件</b>的用例清单。

    只对总数是不够的：加 11 条 lint 用例时总数被改对了，而
    ``lint-cases.json  模型定义 lint  44 条`` 那一行原地留着 ——
    总数对得上，分项是错的，而没有任何东西会因此变红。

    这就是这个脚本存在的那类失败：**安静地过时**。
    """
    print()
    missing = 0
    for name, n in sorted(cases.items()):
        if 'execution' in name:
            continue
        m = re.search(re.escape(name) + r'\s+\S.*?(\d+) 条', arch)
        if m is None:
            print(f'  MISS  architecture.md 里没有 {name} 那一行')
            missing += 1
        elif int(m.group(1)) != n:
            print(f'  MISS  architecture.md: {name} 写着 {m.group(1)} 条，实际 {n} 条')
            missing += 1
        else:
            print(f'  OK    architecture.md: {name} {n} 条')
    return missing


if __name__ == '__main__':
    sys.exit(main())

import { useEffect, useState } from 'react';

import { useApp } from '../state/AppContext';
import { Badge, Empty, Section } from './common/ui';
import { FieldRow } from './FieldRow';

/** 左栏：模型清单 + 选中模型的字段能力。 */
export function ModelBrowser() {
  const { api, models, state, dispatch, connectionError } = useApp();
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [filter, setFilter] = useState('');

  const selected = state.model;
  const dialect = state.dialect;

  // 模型随方言重取：没有自己声明画像的模型，能力清单是按当前方言注入的，
  // 换方言就该换一套。构建器的禁用状态跟着校验器走才不会出现
  // 「界面允许、后端拒绝」。
  useEffect(() => {
    if (!api) return;
    const name = selected?.name ?? models[0]?.name;
    if (!name) return;
    let cancelled = false;
    setLoading(true);
    setError(null);
    api
      .model(name, dialect)
      .then((model) => {
        if (cancelled) return;
        // 同一个模型只是换了画像时保留已搭好的查询，换模型才重置。
        dispatch(
          model.name === selected?.name
            ? { type: 'refreshModel', model }
            : { type: 'selectModel', model },
        );
      })
      .catch((e: unknown) => {
        if (!cancelled) setError(e instanceof Error ? e.message : String(e));
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
    };
    // selected?.name 而不是 selected：模型对象每次重取都是新引用，会自激。
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [api, models, selected?.name, dialect, dispatch]);

  const choose = (name: string) => {
    if (!api) return;
    setLoading(true);
    setError(null);
    api
      .model(name, dialect)
      .then((model) => dispatch({ type: 'selectModel', model }))
      .catch((e: unknown) => setError(e instanceof Error ? e.message : String(e)))
      .finally(() => setLoading(false));
  };

  const fields = (selected?.fields ?? []).filter(
    (f) => filter === '' || f.name.includes(filter) || (f.displayName ?? '').includes(filter),
  );

  const requiredPartitions = selected?.partitionFilterRequired ?? [];

  return (
    <div className="column">
      <div className="column-scroll">
        <Section title="模型">
          {connectionError ? (
            <div className="verdict bad">连不上后端：{connectionError}</div>
          ) : null}
          {models.length === 0 ? (
            <Empty>{api ? '没有模型' : '加载中…'}</Empty>
          ) : (
            <div className="model-list">
              {models.map((m) => (
                <button
                  type="button"
                  key={m.name}
                  aria-pressed={selected?.name === m.name}
                  onClick={() => choose(m.name)}
                >
                  <div className="row">
                    <span className="field-name">{m.name}</span>
                    <span className="spacer" style={{ flex: 1 }} />
                    <Badge tone="dim">{m.fieldCount} 字段</Badge>
                  </div>
                  <div className="row wrap" style={{ marginTop: 2 }}>
                    <span className="field-display">{m.displayName ?? '—'}</span>
                    <Badge
                      tone={m.engineDeclared === false ? 'emulated' : 'dim'}
                      title={
                        m.engineDeclared === false
                          ? '模型文件里没有 engine 块 —— 这份画像是控制台按当前方言注入的'
                          : '模型自己声明的引擎画像'
                      }
                    >
                      {m.engineFamily ?? '无引擎画像'}
                      {m.engineDeclared === false ? ' (注入)' : ''}
                    </Badge>
                    {m.executable ? null : (
                      <Badge
                        tone="unsupported"
                        title="没有对应的物理表：只能校验与预览 SQL，不能执行"
                      >
                        不可执行
                      </Badge>
                    )}
                  </div>
                </button>
              ))}
            </div>
          )}
        </Section>

        <Section
          title={`字段能力${selected ? ` · ${selected.name}` : ''}`}
          actions={
            <input
              value={filter}
              placeholder="过滤字段"
              onChange={(e) => setFilter(e.target.value)}
              style={{ width: 90 }}
            />
          }
        >
          <div className="hint-text" style={{ marginBottom: 6 }}>
            <code>allowedOps</code> 默认全禁：未声明即该字段不可用于任何过滤条件。
            下面的运算符列表就是筛选器控件唯一的渲染依据。
          </div>

          {selected?.engineDeclared === false ? (
            <div className="verdict warn" style={{ marginBottom: 6 }}>
              这个模型自己**没有声明**引擎画像 —— 当前这份是控制台按方言{' '}
              <code>{dialect}</code> 注入的。协议里「无画像 ⇒ 能力检查整体关闭」，
              但 hint 例外：<strong>无画像时任何 hint 都是未声明的</strong>。
            </div>
          ) : null}

          {selected?.hasRowFilter ? (
            <div className="verdict warn" style={{ marginBottom: 6 }}>
              该模型声明了行级安全谓词。响应里只有 <code>hasRowFilter</code> 这一个布尔 ——
              你不该知道过滤的是哪个字段，但该知道自己看到的是被收窄过的数据。
            </div>
          ) : null}

          {requiredPartitions.length > 0 ? (
            <div className="verdict warn" style={{ marginBottom: 6 }}>
              分区表：必须对 {requiredPartitions.join('、')} 带裁剪条件，
              否则 <code>PARTITION_FILTER_REQUIRED</code>。能裁剪的运算符只有
              eq / in / between / gt / gte / lt / lte —— ne、notIn、isNull、like 都不算，
              它们不缩小扫描范围。
            </div>
          ) : null}

          {loading ? <Empty>加载中…</Empty> : null}
          {error ? <div className="verdict bad">{error}</div> : null}
          {!loading && fields.length === 0 ? <Empty>选一个模型</Empty> : null}
          {fields.map((field) => (
            <FieldRow key={field.name} field={field} />
          ))}
        </Section>
      </div>
    </div>
  );
}

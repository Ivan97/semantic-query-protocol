import { makeGroup } from '../../protocol/mutate';
import { join, ROOT } from '../../protocol/pointer';
import { useApp } from '../../state/AppContext';
import { Empty, Section } from '../common/ui';
import { MetaEditor } from './MetaEditor';
import { OrderByEditor } from './OrderByEditor';
import { PredicateNode } from './PredicateNode';
import { ProjectionRow } from './ProjectionRow';

/** 中栏：查询构建器。每个控件都挂着自己的 JSON Pointer。 */
export function QueryBuilder() {
  const { state, dispatch } = useApp();
  const { model, query } = state;

  if (!model) {
    return (
      <div className="column">
        <div className="column-scroll">
          <Empty>左侧选一个模型开始</Empty>
        </div>
      </div>
    );
  }

  return (
    <div className="column">
      <div className="column-scroll">
        <Section
          title={`select · ${query.select.length} 列`}
          actions={
            query.select.length > 0 ? (
              <button
                type="button"
                onClick={() => dispatch({ type: 'setQuery', query: { ...query, select: [] } })}
              >
                清空
              </button>
            ) : null
          }
        >
          {query.select.length === 0 ? (
            <Empty>从左栏点「+ 投影」加列。顺序即列序。</Empty>
          ) : (
            query.select.map((projection, index) => (
              <ProjectionRow
                key={`${index}-${projection.kind}`}
                model={model}
                projection={projection}
                index={index}
                total={query.select.length}
              />
            ))
          )}
        </Section>

        <Section
          title="where"
          actions={
            query.where ? (
              <button
                type="button"
                onClick={() => dispatch({ type: 'setRootPredicate', node: null })}
              >
                清空
              </button>
            ) : null
          }
        >
          {query.where ? (
            <PredicateNode model={model} node={query.where} pointer={join(ROOT, 'where')} />
          ) : (
            <div>
              <Empty>
                没有筛选条件。要「不过滤」就不要传这个条件 —— 协议里没有恒真运算符，
                那是一个过滤器绕过原语。
              </Empty>
              <button
                type="button"
                onClick={() => dispatch({ type: 'setRootPredicate', node: makeGroup('and') })}
              >
                + 条件组
              </button>
            </div>
          )}
        </Section>

        <Section title="orderBy">
          <OrderByEditor query={query} />
        </Section>

        <Section title="page · context · options">
          <MetaEditor model={model} />
        </Section>
      </div>
    </div>
  );
}

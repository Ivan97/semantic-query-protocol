import { useEffect, useId, useState } from 'react';

import {
  inputPlaceholder,
  inputTypeFor,
  literalToText,
  textToLiteral,
} from '../../protocol/literal';
import type { FieldSpec, Literal } from '../../protocol/types';
import { ValueType } from '../../protocol/types';
import type { FieldValue } from '../../api/types';
import { useApp } from '../../state/AppContext';
import { Badge } from '../common/ui';

/**
 * 单个类型化字面量的编辑器。
 *
 * 类型标签 `t` 始终显示 —— 它不是装饰，是协议的一部分：值永远携带自己的类型。
 * decimal 用文本框而不是 number 输入框：一旦经过 Number()，金额就丢精度了。
 */
export function LiteralInput({
  field,
  value,
  onChange,
  suggest = false,
}: {
  field: FieldSpec;
  value: Literal;
  onChange: (next: Literal) => void;
  /** 是否拉候选值联想（只对 filterable 字段有意义）。 */
  suggest?: boolean;
}) {
  const listId = useId();
  const options = useFieldValues(field, suggest);

  if (value.t === ValueType.BOOL) {
    return (
      <span className="row">
        <Badge tone="dim" title="类型化字面量：值永远携带自己的类型">
          {value.t}
        </Badge>
        <select
          value={String(value.v ?? false)}
          onChange={(e) => onChange(textToLiteral(ValueType.BOOL, e.target.value, value))}
        >
          <option value="true">true</option>
          <option value="false">false</option>
        </select>
      </span>
    );
  }

  if (value.t === ValueType.RELATIVE) {
    return (
      <span className="row wrap">
        <Badge tone="dim">relative</Badge>
        <input
          value={String(value.v ?? '')}
          placeholder="P7D"
          onChange={(e) => onChange({ ...value, v: e.target.value })}
          style={{ width: 70 }}
        />
        <select
          value={value.anchor ?? 'today'}
          onChange={(e) => onChange({ ...value, anchor: e.target.value })}
        >
          {['now', 'today', 'weekStart', 'monthStart', 'quarterStart', 'yearStart'].map((a) => (
            <option key={a} value={a}>
              {a}
            </option>
          ))}
        </select>
        <input
          value={value.tz ?? ''}
          placeholder="tz 必填"
          title="跨时区的「昨天」是不同的一天，所以 tz 必填"
          onChange={(e) => onChange({ ...value, tz: e.target.value })}
          style={{ width: 110 }}
        />
      </span>
    );
  }

  return (
    <span className="row">
      <Badge tone="dim" title="类型化字面量：值永远携带自己的类型">
        {value.t}
      </Badge>
      <input
        type={inputTypeFor(value.t)}
        value={literalToText(value)}
        placeholder={inputPlaceholder(value.t)}
        list={options.length > 0 ? listId : undefined}
        onChange={(e) => onChange(textToLiteral(value.t, e.target.value, value))}
      />
      {options.length > 0 ? (
        <datalist id={listId}>
          {options.map((o) => (
            <option key={String(o.value)} value={String(o.value)} />
          ))}
        </datalist>
      ) : null}
    </span>
  );
}

/**
 * 候选值联想。`filterable:false` 的字段后端会回 403 ——
 * 不可筛选的字段不该能被联想出值来，那等于旁路了 allowedOps 的声明。
 *
 * <p>取的是**全量取值**而不是按前缀去服务端查：`datalist` 本来就会在浏览器端
 * 随用户输入过滤，多打的那些往返没有收益。副作用是这个界面走不到后端
 * 「字段未声明 startsWith 就不给前缀联想」那条 403 —— 那条挡的是
 * 直接打接口的调用方，不是这里。
 *
 * <p>**带上 actor**：行级安全据此生效。不带的话联想出来的候选值会超出该主体
 * 实际能看到的范围，用户选中一个之后筛出零行 —— 而那看起来像「数据没了」。
 */
function useFieldValues(field: FieldSpec, enabled: boolean) {
  const { api, state } = useApp();
  const [options, setOptions] = useState<FieldValue[]>([]);
  const modelName = state.model?.name;
  const actor = state.query.context?.actor;
  const tenant = state.query.context?.tenant;

  useEffect(() => {
    // 不可筛 / 不可分组的字段没有候选值 —— 后端会 403，前端也别去要。
    // 「联想接口能做的操作不该超过该字段声明允许的操作」。
    if (!enabled || !api || !modelName || !field.filterable || field.groupable === false) {
      setOptions([]);
      return;
    }
    let cancelled = false;
    Promise.resolve()
      .then(() => api.fieldValues(modelName, field.name, '', { actor, tenant }))
      .then((response) => {
        // null 是取值不是候选项 —— 要筛 NULL 得用 isNull 运算符。
        if (!cancelled) setOptions(response.values.filter((v) => v.value !== null));
      })
      .catch(() => {
        if (!cancelled) setOptions([]);
      });
    return () => {
      cancelled = true;
    };
  }, [api, modelName, field.name, field.filterable, field.groupable, enabled, actor, tenant]);

  return options;
}

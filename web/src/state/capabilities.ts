import { CAPABILITY_TRIGGER } from '../protocol/ops';
import type { Capability, ModelSpec } from '../protocol/types';
import { Support } from '../protocol/types';
import { useApp } from './AppContext';

export interface CapabilityVerdict {
  support: Support | null;
  /** 引擎表达不了 —— 控件应当直接禁用，而不是等引擎抛异常。 */
  blocked: boolean;
  reason: string;
}

export function capabilityOf(model: ModelSpec | null, name: Capability): CapabilityVerdict {
  const engine = model?.engine;
  // engine 缺省 → 能力检查整体关闭，存量模型不受影响。
  if (!engine) {
    return {
      support: null,
      blocked: false,
      reason: '模型未声明引擎画像 —— 能力检查整体关闭。',
    };
  }
  // 一旦声明，未列出的能力 = unsupported。默认拒绝。
  const support = engine.capabilities[name] ?? Support.UNSUPPORTED;
  const trigger = CAPABILITY_TRIGGER[name] ?? name;
  switch (support) {
    case Support.NATIVE:
      return { support, blocked: false, reason: `${engine.family} 原生支持 ${name}。` };
    case Support.EMULATED:
      return {
        support,
        blocked: false,
        reason: `${engine.family} 模拟实现 ${name}（语义等价），执行时会回一条 warning。`,
      };
    default:
      return {
        support,
        blocked: true,
        reason: `${engine.family} 不支持 ${name}（触发它的是 ${trigger}）。校验期就会被拒绝。`,
      };
  }
}

export function useCapability(name: Capability): CapabilityVerdict {
  const { state } = useApp();
  return capabilityOf(state.model, name);
}

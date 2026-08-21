/**
 * 引擎画像 —— 逐字段抄自 `engines/mysql.json` 与 `engines/maxcompute.json`。
 *
 * 那两个文件由 Java 侧的 Dialect 导出，不是手写的：声明的能力与实际能生成的
 * SQL 由同一份代码负责，不会漂移。mock 抄它们，也就继承了这个性质。
 */

import type { EngineSpec } from '../../protocol/types';

export const MYSQL_ENGINE: EngineSpec = {
  family: 'mysql',
  capabilities: {
    nullsOrdering: 'emulated',
    caseInsensitiveMatch: 'native',
    filteredMeasure: 'native',
    comparePeriod: 'unsupported',
    scopeAll: 'native',
    timeFill: 'unsupported',
    orPredicate: 'native',
    notPredicate: 'native',
    cursorPagination: 'native',
  },
  hints: [
    {
      name: 'maxExecutionMs',
      type: 'int',
      min: 100,
      max: 300000,
      unit: 'ms',
      description: '单条 SQL 最长执行时间',
    },
  ],
};

export const MAXCOMPUTE_ENGINE: EngineSpec = {
  family: 'maxcompute',
  capabilities: {
    nullsOrdering: 'emulated',
    caseInsensitiveMatch: 'unsupported',
    filteredMeasure: 'native',
    comparePeriod: 'unsupported',
    scopeAll: 'native',
    timeFill: 'unsupported',
    orPredicate: 'native',
    notPredicate: 'native',
    cursorPagination: 'native',
  },
  hints: [
    { name: 'splitSize', type: 'int', min: 64, max: 1024, unit: 'MB', description: 'map 阶段切分大小' },
    { name: 'priority', type: 'int', min: 1, max: 9, description: '作业优先级' },
    {
      name: 'engineMode',
      type: 'string',
      values: ['batch', 'interactive'],
      description: '执行模式',
    },
    { name: 'dryRun', type: 'bool', description: '只编译不执行' },
  ],
};

export const MOCK_ENGINES: EngineSpec[] = [MYSQL_ENGINE, MAXCOMPUTE_ENGINE];

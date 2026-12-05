# 全量数据导出（迁移包）

管理员可在「管理 → 管理操作 → 数据导出」下载全部用户的业务数据 JSON 迁移包，对应接口：

```text
GET /api/admin/export
```

响应沿用平台统一包装，迁移包位于 `data` 字段：

```json
{"success": true, "data": {"format": "fundpilot-export", ...}, "code": null, "message": null}
```

该接口只允许管理员调用（`/api/admin/**` 由认证过滤器统一校验角色），只读扫描数据库，
不写入任何表。

## 导出内容

按 `site_user` 分组，使用稳定键组织，避免绑定源实例的自增 ID：

| 数据 | 说明 |
| --- | --- |
| 用户 | `username`、角色、启用状态、提醒邮箱、创建时间、关注指数列表 |
| 组合基金 | 基金代码/名称、产品类型、跟踪指数、有效性、仓位提醒、作废审计字段；`key` 形如 `pf-<id>` |
| 持仓投影 | `status`、`openedAt`、`costPerShare` |
| 交易流水 | 全部状态（`PENDING`/`CONFIRMED`/`CANCELLED`），含费用、份额、净值、关联转换腿与定投计划键 |
| FIFO lot 与赎回明细 | 买入批次、剩余份额、成本单价、卖出消耗与持有期费率，保证导入后成本与后续卖出规则一致 |
| 自定义分组 | 名称、排序、成员组合基金键 |
| 定投计划 | 计划参数、状态、每日执行记录；`key` 形如 `plan-<id>` |
| 定投预算 | 用户月度预算 |
| 提醒规则 | 条件 JSON、建议型参数、启用状态；`key` 形如 `rule-<id>` |
| 提醒建议状态 | 阶段、周期峰值、冷静期 |
| 提醒发送记录 | 条件快照、交易日期、发送状态与失败原因 |

包结构：

```json
{
  "format": "fundpilot-export",
  "formatVersion": 1,
  "exportedAt": "2026-12-05T02:00:00Z",
  "schemaVersion": "64",
  "users": [
    {
      "username": "alice",
      "portfolioFunds": [
        {"key": "pf-1", "fundCode": "510300", "transactions": []}
      ],
      "fundGroups": [{"name": "核心", "sortOrder": 1, "portfolioFundKeys": ["pf-1"]}],
      "investmentPlans": [{"key": "plan-1", "portfolioFundKey": "pf-1"}],
      "alertRules": [{"key": "rule-1", "portfolioFundKey": "pf-1"}]
    }
  ]
}
```

## 刻意不导出

- `site_user.password_hash`、Open API Token：属于凭据。目标实例需重新设置密码并重新签发 Token。
- 行情/净值、指数 K 线、基金费率与研究快照：共享且可重新拉取。
- 收益快照、账本重建状态：由交易账本重放得到。
- Yangjibao 导入会话与回执：一次性操作记录。
- 作废（软删）的交易、计划、提醒记录：不进入导出，无法通过本包恢复。

## 迁移注意

1. 先在同一版本的目标实例完成 Flyway 迁移，再导入。
2. 组合基金按 `fundCode` 关联产品目录；导入时会复用已有 `fund_product`，缺少时自动创建。
3. `pf-*`、`plan-*`、`rule-*` 是源实例内的稳定引用键，导入器需建立「源键 → 目标 ID」映射。
4. 交易、lot 与持仓投影会按原值恢复；收益快照不在包内，导入后由目标实例按新交易继续累积。
5. 导入流程、冲突处理与临时密码说明见 [`data-import.md`](data-import.md)。

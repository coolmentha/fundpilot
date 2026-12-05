package com.fundpilot.backend.importing.infrastructure.persistence.dataimport;

import com.fundpilot.backend.importing.application.gateway.dataimport.DataImportStore;
import com.fundpilot.backend.platform.export.AdminDataExportService.ExportAlertNotification;
import com.fundpilot.backend.platform.export.AdminDataExportService.ExportAlertRule;
import com.fundpilot.backend.platform.export.AdminDataExportService.ExportAlertSuggestionState;
import com.fundpilot.backend.platform.export.AdminDataExportService.ExportFundGroup;
import com.fundpilot.backend.platform.export.AdminDataExportService.ExportInvestmentPlan;
import com.fundpilot.backend.platform.export.AdminDataExportService.ExportInvestmentPlanExecution;
import com.fundpilot.backend.platform.export.AdminDataExportService.ExportLot;
import com.fundpilot.backend.platform.export.AdminDataExportService.ExportLotRedemption;
import com.fundpilot.backend.platform.export.AdminDataExportService.ExportPortfolioFund;
import com.fundpilot.backend.platform.export.AdminDataExportService.ExportPosition;
import com.fundpilot.backend.platform.export.AdminDataExportService.ExportTransaction;
import com.fundpilot.backend.platform.export.AdminDataExportService.ExportUser;
import com.fundpilot.backend.platform.web.error.BusinessException;
import com.fundpilot.backend.platform.web.error.ErrorCode;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 迁移包的直接落库实现。数据来自本应用自身的导出包，导入视为管理员显式发起的恢复操作，
 * 因此按原值写回业务表并保持源包内的稳定键映射；不经过领域层的重新计算，避免净值历史
 * 缺失时改写金额/份额。业务不变量由导出源保证，导入侧只做格式、枚举和引用完整性校验。
 */
@Repository
@RequiredArgsConstructor
public class JdbcDataImportStore implements DataImportStore {

    private static final Set<String> SOURCES = Set.of(
            "INCREASE", "DECREASE", "TRANSFER_IN", "TRANSFER_OUT", "INVEST",
            "ADJUST_IN", "ADJUST_OUT", "COST_BASIS_RESET");
    private static final Set<String> STATUSES = Set.of("PENDING", "CONFIRMED", "CANCELLED");
    private static final Set<String> POSITION_STATUSES = Set.of("EMPTY", "OPEN", "CLEARED");
    private static final BigDecimal DEFAULT_WARNING_RATIO = new BigDecimal("0.30");

    private final JdbcTemplate jdbc;

    @Override
    public void importUserData(long ownerId, ExportUser user) {
        Map<String, Long> portfolioFundIds = new LinkedHashMap<>();
        Map<Long, Long> legacyFundIds = new LinkedHashMap<>();
        Map<Long, Long> transactionIds = new LinkedHashMap<>();
        Map<Long, Long> lotIds = new LinkedHashMap<>();
        Map<Long, String> planKeyByTransaction = new LinkedHashMap<>();
        Map<Long, Long> relatedSourceByTransaction = new LinkedHashMap<>();
        Map<String, Long> planIds = new LinkedHashMap<>();
        Map<String, Long> ruleIds = new LinkedHashMap<>();

        List<ExportPortfolioFund> funds = nullSafe(user.portfolioFunds());
        for (ExportPortfolioFund fund : funds) {
            String key = requireText(fund.key(), "组合基金缺少稳定键");
            if (portfolioFundIds.containsKey(key)) {
                throw invalid("组合基金稳定键重复: " + key);
            }
            long productId = ensureProduct(fund);
            long legacyFundId = createLegacyFund(ownerId, productId, fund);
            long portfolioFundId = createPortfolioFund(ownerId, productId, legacyFundId, fund);
            portfolioFundIds.put(key, portfolioFundId);
            legacyFundIds.put(portfolioFundId, legacyFundId);
            createPosition(ownerId, portfolioFundId, fund);
        }

        for (ExportPortfolioFund fund : funds) {
            importTransactions(fund, portfolioFundIds.get(fund.key()), legacyFundIds, transactionIds,
                    planKeyByTransaction, relatedSourceByTransaction);
        }
        for (ExportPortfolioFund fund : funds) {
            importLots(fund, portfolioFundIds.get(fund.key()), legacyFundIds, transactionIds, lotIds);
        }
        importGroups(user, ownerId, portfolioFundIds, legacyFundIds);
        importPlans(user, ownerId, portfolioFundIds, planIds);
        resolveTransactionReferences(transactionIds, planIds, planKeyByTransaction,
                relatedSourceByTransaction);
        importBudget(user, ownerId);
        importAlerts(user, ownerId, portfolioFundIds, ruleIds);
        importWatchedIndices(user, ownerId);
    }

    private long ensureProduct(ExportPortfolioFund fund) {
        String fundCode = requireText(fund.fundCode(), "组合基金缺少基金代码");
        List<Long> existing = jdbc.queryForList("""
                SELECT id FROM fund_product
                WHERE fund_code = ? AND deleted_date IS NULL
                ORDER BY id
                """, Long.class, fundCode);
        if (!existing.isEmpty()) {
            return existing.getFirst();
        }
        return jdbc.queryForObject("""
                INSERT INTO fund_product (version, created_date, updated_date, fund_code, fund_name,
                                          product_type, investment_target, benchmark_index_code)
                VALUES (0, now(), now(), ?, ?, ?, ?, ?)
                RETURNING id
                """, Long.class, fundCode, defaultText(fund.fundName(), fundCode),
                fund.productType(), fund.investmentTarget(), fund.benchmarkIndexCode());
    }

    private long createLegacyFund(long ownerId, long productId, ExportPortfolioFund fund) {
        Timestamp deletedDate = isVoided(fund) ? timestamp(fund.voidedAt()) : null;
        ExportPosition position = fund.position();
        return jdbc.queryForObject("""
                INSERT INTO fund (version, created_date, updated_date, deleted_date, fund_code,
                                  fund_name, owner_id, product_id, status, opened_at, cost_per_share)
                VALUES (0, ?, now(), ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """, Long.class, timestampOrNow(fund.createdAt()), deletedDate,
                requireText(fund.fundCode(), "组合基金缺少基金代码"),
                defaultText(fund.fundName(), fund.fundCode()), ownerId, productId,
                legacyFundStatus(fund),
                position == null ? null : timestamp(position.openedAt()),
                position == null ? null : position.costPerShare());
    }

    private long createPortfolioFund(long ownerId, long productId, long legacyFundId,
                                     ExportPortfolioFund fund) {
        boolean voided = isVoided(fund);
        if (voided && (timestamp(fund.voidedAt()) == null || isBlank(fund.voidReason()))) {
            throw invalid("作废组合基金缺少作废时间或原因: " + fund.key());
        }
        if (!voided && !"TRACKED".equals(fund.validity())) {
            throw invalid("无法识别的组合基金有效性: " + fund.validity());
        }
        BigDecimal warningRatio = fund.positionWarningRatio() == null
                ? DEFAULT_WARNING_RATIO : fund.positionWarningRatio();
        if (warningRatio.signum() <= 0 || warningRatio.compareTo(BigDecimal.ONE) > 0) {
            throw invalid("仓位提醒比例必须在 (0, 1] 内: " + fund.key());
        }
        return jdbc.queryForObject("""
                INSERT INTO portfolio_fund (version, created_date, updated_date, owner_id,
                                            fund_product_id, legacy_fund_id, validity,
                                            position_warning_enabled, position_warning_ratio,
                                            voided_at, voided_by, void_reason)
                VALUES (0, ?, now(), ?, ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """, Long.class, timestampOrNow(fund.createdAt()), ownerId, productId, legacyFundId,
                voided ? "VOIDED" : "TRACKED", fund.positionWarningEnabled(), warningRatio,
                voided ? timestamp(fund.voidedAt()) : null,
                voided ? ownerId : null,
                voided ? fund.voidReason().trim() : null);
    }

    private void createPosition(long ownerId, long portfolioFundId, ExportPortfolioFund fund) {
        ExportPosition position = fund.position();
        String status = position == null ? derivePositionStatus(fund.transactions()) : position.status();
        if (!POSITION_STATUSES.contains(status)) {
            throw invalid("无法识别的持仓状态: " + status);
        }
        jdbc.update("""
                INSERT INTO accounting_position (version, created_date, updated_date,
                                                 portfolio_fund_id, owner_id, status,
                                                 opened_at, cost_per_share)
                VALUES (0, now(), now(), ?, ?, ?, ?, ?)
                """, portfolioFundId, ownerId, status,
                position == null ? null : timestamp(position.openedAt()),
                position == null ? null : position.costPerShare());
    }

    private String derivePositionStatus(List<ExportTransaction> transactions) {
        boolean confirmed = false;
        BigDecimal netShares = BigDecimal.ZERO;
        for (ExportTransaction transaction : nullSafe(transactions)) {
            if (!"CONFIRMED".equals(transaction.status())) {
                continue;
            }
            confirmed = true;
            BigDecimal shares = transaction.shares() == null ? BigDecimal.ZERO : transaction.shares();
            switch (requireSource(transaction.source())) {
                case "INCREASE", "TRANSFER_IN", "INVEST", "ADJUST_IN" -> netShares = netShares.add(shares);
                case "DECREASE", "TRANSFER_OUT", "ADJUST_OUT" -> netShares = netShares.subtract(shares);
                default -> { /* COST_BASIS_RESET 不改变份额。 */ }
            }
        }
        if (!confirmed) {
            return "EMPTY";
        }
        return netShares.signum() > 0 ? "OPEN" : "CLEARED";
    }

    private void importTransactions(ExportPortfolioFund fund, long portfolioFundId,
                                    Map<Long, Long> legacyFundIds, Map<Long, Long> transactionIds,
                                    Map<Long, String> planKeyByTransaction,
                                    Map<Long, Long> relatedSourceByTransaction) {
        long legacyFundId = legacyFundIds.get(portfolioFundId);
        for (ExportTransaction transaction : nullSafe(fund.transactions())) {
            String source = requireSource(transaction.source());
            String status = requireStatus(transaction.status());
            if (transactionIds.containsKey(transaction.sourceId())) {
                throw invalid("交易源 ID 重复: " + transaction.sourceId());
            }
            Long newId = jdbc.queryForObject("""
                    INSERT INTO fund_transaction (version, created_date, updated_date, fund_id,
                                                  portfolio_fund_id, source, status, amount,
                                                  shares, nav, fee, fee_rate, trade_date,
                                                  confirm_time, cancel_time)
                    VALUES (0, ?, now(), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    RETURNING id
                    """, Long.class, timestampOrNow(transaction.createdAt()), legacyFundId,
                    portfolioFundId, source, status, transaction.amount(), transaction.shares(),
                    transaction.nav(), transaction.fee(), transaction.feeRate(),
                    timestamp(transaction.tradeDate()), timestamp(transaction.confirmTime()),
                    timestamp(transaction.cancelTime()));
            transactionIds.put(transaction.sourceId(), newId);
            if (transaction.investmentPlanKey() != null) {
                planKeyByTransaction.put(newId, transaction.investmentPlanKey());
            }
            if (transaction.relatedSourceId() != null) {
                relatedSourceByTransaction.put(newId, transaction.relatedSourceId());
            }
        }
    }

    private void importLots(ExportPortfolioFund fund, long portfolioFundId,
                            Map<Long, Long> legacyFundIds, Map<Long, Long> transactionIds,
                            Map<Long, Long> lotIds) {
        long legacyFundId = legacyFundIds.get(portfolioFundId);
        for (ExportLot lot : nullSafe(fund.lots())) {
            Long acquireTransactionId = transactionIds.get(lot.acquireSourceId());
            if (acquireTransactionId == null) {
                throw invalid("lot 引用了不存在的买入交易: " + lot.acquireSourceId());
            }
            if (lotIds.containsKey(lot.sourceId())) {
                throw invalid("lot 源 ID 重复: " + lot.sourceId());
            }
            Long newLotId = jdbc.queryForObject("""
                    INSERT INTO fund_lot (version, created_date, updated_date, fund_id,
                                          portfolio_fund_id, acquire_tx_id, acquire_date,
                                          acquire_shares, remaining_shares, acquire_cost_per_share)
                    VALUES (0, now(), now(), ?, ?, ?, ?, ?, ?, ?)
                    RETURNING id
                    """, Long.class, legacyFundId, portfolioFundId, acquireTransactionId,
                    timestampOrNow(lot.acquireDate()),
                    requireDecimal(lot.acquireShares(), "lot 缺少买入份额"),
                    requireDecimal(lot.remainingShares(), "lot 缺少剩余份额"),
                    requireDecimal(lot.acquireCostPerShare(), "lot 缺少成本单价"));
            lotIds.put(lot.sourceId(), newLotId);
        }
        for (ExportLotRedemption redemption : nullSafe(fund.redemptions())) {
            Long lotId = lotIds.get(redemption.lotSourceId());
            Long sellTransactionId = transactionIds.get(redemption.sellSourceId());
            if (lotId == null || sellTransactionId == null) {
                throw invalid("赎回明细引用了不存在的 lot 或卖出交易");
            }
            if (redemption.holdingDays() < 0) {
                throw invalid("赎回明细的持有天数不能为负");
            }
            jdbc.update("""
                    INSERT INTO fund_lot_redemption (version, created_date, updated_date, lot_id,
                                                     sell_tx_id, shares_consumed, holding_days,
                                                     redemption_rate)
                    VALUES (0, now(), now(), ?, ?, ?, ?, ?)
                    """, lotId, sellTransactionId,
                    requireDecimal(redemption.sharesConsumed(), "赎回明细缺少消耗份额"),
                    redemption.holdingDays(),
                    requireDecimal(redemption.redemptionRate(), "赎回明细缺少赎回费率"));
        }
    }

    private void importGroups(ExportUser user, long ownerId, Map<String, Long> portfolioFundIds,
                              Map<Long, Long> legacyFundIds) {
        for (ExportFundGroup group : nullSafe(user.fundGroups())) {
            String name = requireText(group.name(), "分组名称不能为空");
            if (name.codePointCount(0, name.length()) > 20) {
                throw invalid("分组名称超过 20 个字符: " + name);
            }
            Long groupId = jdbc.queryForObject("""
                    INSERT INTO fund_group (version, created_date, updated_date, name, sort_order, owner_id)
                    VALUES (0, now(), now(), ?, ?, ?)
                    RETURNING id
                    """, Long.class, name, group.sortOrder(), ownerId);
            for (String portfolioFundKey : nullSafe(group.portfolioFundKeys())) {
                Long portfolioFundId = requireReference(portfolioFundIds, portfolioFundKey,
                        "分组引用了不存在的组合基金");
                jdbc.update("""
                        INSERT INTO portfolio_fund_group_member (portfolio_fund_id, group_id)
                        VALUES (?, ?) ON CONFLICT DO NOTHING
                        """, portfolioFundId, groupId);
                Long legacyFundId = legacyFundIds.get(portfolioFundId);
                if (legacyFundId != null) {
                    jdbc.update("""
                            INSERT INTO fund_group_member (fund_id, group_id)
                            VALUES (?, ?) ON CONFLICT DO NOTHING
                            """, legacyFundId, groupId);
                }
            }
        }
    }

    private void importPlans(ExportUser user, long ownerId, Map<String, Long> portfolioFundIds,
                             Map<String, Long> planIds) {
        for (ExportInvestmentPlan plan : nullSafe(user.investmentPlans())) {
            String key = requireText(plan.key(), "定投计划缺少稳定键");
            if (planIds.containsKey(key)) {
                throw invalid("定投计划稳定键重复: " + key);
            }
            long portfolioFundId = requireReference(portfolioFundIds, plan.portfolioFundKey(),
                    "定投计划引用了不存在的组合基金");
            if (plan.amount() == null) {
                throw invalid("定投计划缺少金额: " + key);
            }
            String amountStrategy = defaultText(plan.amountStrategy(), "FIXED");
            Long planId = jdbc.queryForObject("""
                    INSERT INTO investment_plan (version, created_date, updated_date,
                                                 portfolio_fund_id, owner_id, enabled, amount,
                                                 frequency, day_of_week, day_of_month,
                                                 amount_strategy, reference_index_code,
                                                 moving_average_days, status)
                    VALUES (0, ?, now(), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    RETURNING id
                    """, Long.class, timestampOrNow(plan.createdAt()), portfolioFundId,
                    ownerId, plan.enabled(), plan.amount(),
                    requireText(plan.frequency(), "定投计划缺少频率"),
                    plan.dayOfWeek(), plan.dayOfMonth(), amountStrategy,
                    plan.referenceIndexCode(), plan.movingAverageDays(),
                    requireText(plan.status(), "定投计划缺少状态"));
            planIds.put(key, planId);
            for (ExportInvestmentPlanExecution execution : nullSafe(plan.executions())) {
                insertExecution(planId, execution);
            }
        }
    }

    private void insertExecution(long planId, ExportInvestmentPlanExecution execution) {
        jdbc.update("""
                INSERT INTO investment_plan_execution (version, created_date, updated_date,
                                                       investment_plan_id, business_date,
                                                       amount_strategy, rule_version, result,
                                                       reason_code, reason, base_amount,
                                                       actual_amount, deduction_rate, data_date,
                                                       reference_index_code, moving_average_days,
                                                       primary_metric, secondary_metric)
                VALUES (0, now(), now(), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, planId, timestampOrNow(execution.businessDate()),
                requireText(execution.amountStrategy(), "定投执行记录缺少金额策略"),
                requireText(execution.ruleVersion(), "定投执行记录缺少规则版本"),
                requireText(execution.result(), "定投执行记录缺少结果"),
                requireText(execution.reasonCode(), "定投执行记录缺少原因码"),
                requireText(execution.reason(), "定投执行记录缺少原因"),
                requireDecimal(execution.baseAmount(), "定投执行记录缺少基础金额"),
                execution.actualAmount(), execution.deductionRate(),
                timestamp(execution.dataDate()), execution.referenceIndexCode(),
                execution.movingAverageDays(), execution.primaryMetric(), execution.secondaryMetric());
    }

    private void resolveTransactionReferences(Map<Long, Long> transactionIds,
                                              Map<String, Long> planIds,
                                              Map<Long, String> planKeyByTransaction,
                                              Map<Long, Long> relatedSourceByTransaction) {
        planKeyByTransaction.forEach((transactionId, planKey) -> {
            Long planId = planIds.get(planKey);
            if (planId != null) {
                jdbc.update("UPDATE fund_transaction SET investment_plan_id = ? WHERE id = ?",
                        planId, transactionId);
            }
        });
        relatedSourceByTransaction.forEach((transactionId, relatedSourceId) -> {
            Long relatedId = transactionIds.get(relatedSourceId);
            if (relatedId != null) {
                jdbc.update("UPDATE fund_transaction SET related_fund_transaction_id = ? WHERE id = ?",
                        relatedId, transactionId);
            }
        });
    }

    private void importBudget(ExportUser user, long ownerId) {
        if (user.investmentPlanBudget() == null
                || user.investmentPlanBudget().monthlyBudget() == null) {
            return;
        }
        jdbc.update("""
                INSERT INTO investment_plan_budget (version, created_date, updated_date,
                                                    owner_id, monthly_budget)
                VALUES (0, now(), now(), ?, ?)
                """, ownerId, user.investmentPlanBudget().monthlyBudget());
    }

    private void importAlerts(ExportUser user, long ownerId, Map<String, Long> portfolioFundIds,
                              Map<String, Long> ruleIds) {
        for (ExportAlertRule rule : nullSafe(user.alertRules())) {
            String key = requireText(rule.key(), "提醒规则缺少稳定键");
            if (ruleIds.containsKey(key)) {
                throw invalid("提醒规则稳定键重复: " + key);
            }
            String scope = requireText(rule.scope(), "提醒规则缺少作用域");
            Long portfolioFundId = null;
            if (rule.portfolioFundKey() != null) {
                portfolioFundId = requireReference(portfolioFundIds, rule.portfolioFundKey(),
                        "提醒规则引用了不存在的组合基金");
            }
            if (!"GLOBAL".equals(scope) && !"FUND".equals(scope)) {
                throw invalid("无法识别的提醒规则作用域: " + scope);
            }
            if ("GLOBAL".equals(scope) && portfolioFundId != null
                    || "FUND".equals(scope) && portfolioFundId == null) {
                throw invalid("提醒规则作用域与目标基金不一致: " + key);
            }
            Long ruleId = jdbc.queryForObject("""
                    INSERT INTO alert_rule (version, created_date, updated_date, owner_id, scope,
                                            portfolio_fund_id, kind, conditions, parameters,
                                            enabled, rule_type, threshold)
                    VALUES (0, ?, now(), ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    RETURNING id
                    """, Long.class, timestampOrNow(rule.createdAt()), ownerId, scope,
                    portfolioFundId, requireText(rule.kind(), "提醒规则缺少种类"),
                    rule.conditions(), rule.parameters(), rule.enabled(),
                    rule.legacyRuleType(), rule.legacyThreshold());
            ruleIds.put(key, ruleId);
        }
        for (ExportAlertSuggestionState state : nullSafe(user.alertSuggestionStates())) {
            Long ruleId = requireReference(ruleIds, state.alertRuleKey(), "建议状态引用了不存在的规则");
            Long portfolioFundId = requireReference(portfolioFundIds, state.portfolioFundKey(),
                    "建议状态引用了不存在的组合基金");
            jdbc.update("""
                    INSERT INTO alert_suggestion_state (version, created_date, updated_date,
                                                        alert_rule_id, owner_id, portfolio_fund_id,
                                                        phase, cycle_started_at, cycle_peak_nav,
                                                        cooldown_started_at)
                    VALUES (0, now(), now(), ?, ?, ?, ?, ?, ?, ?)
                    """, ruleId, ownerId, portfolioFundId,
                    requireText(state.phase(), "建议状态缺少阶段"),
                    timestamp(state.cycleStartedAt()), state.cyclePeakNav(),
                    timestamp(state.cooldownStartedAt()));
        }
        for (ExportAlertNotification notification : nullSafe(user.alertNotifications())) {
            Long ruleId = requireReference(ruleIds, notification.alertRuleKey(),
                    "提醒记录引用了不存在的规则");
            jdbc.update("""
                    INSERT INTO alert_notification (version, created_date, updated_date, owner_id,
                                                    alert_rule_id, trigger_type, threshold,
                                                    conditions_snapshot, trading_date, status,
                                                    recipient_email, fund_count, trigger_summary,
                                                    failure_reason, sent_at)
                    VALUES (0, now(), now(), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, ownerId, ruleId, notification.legacyTriggerType(),
                    notification.legacyThreshold(), notification.conditionsSnapshot(),
                    timestamp(notification.tradingDate()),
                    requireText(notification.status(), "提醒记录缺少状态"),
                    notification.recipientEmail(), notification.fundCount(),
                    requireText(notification.triggerSummary(), "提醒记录缺少触发摘要"),
                    notification.failureReason(), timestamp(notification.sentAt()));
        }
    }

    private void importWatchedIndices(ExportUser user, long ownerId) {
        Set<String> codes = new LinkedHashSet<>();
        for (String code : nullSafe(user.watchedIndices())) {
            if (code == null || code.isBlank()) {
                continue;
            }
            String normalized = code.trim();
            if (normalized.length() > 64) {
                throw invalid("关注指数代码过长: " + normalized);
            }
            codes.add(normalized);
        }
        int order = 0;
        for (String code : codes) {
            jdbc.update("""
                    INSERT INTO market_watched_index (version, created_date, updated_date,
                                                      owner_id, index_code, display_order)
                    VALUES (0, now(), now(), ?, ?, ?)
                    """, ownerId, code, order++);
        }
    }

    private static String legacyFundStatus(ExportPortfolioFund fund) {
        ExportPosition position = fund.position();
        if (position == null) {
            return "PENDING_HOLDING";
        }
        return switch (position.status()) {
            case "OPEN" -> "HOLDING";
            case "CLEARED" -> "CLEARED";
            default -> "PENDING_HOLDING";
        };
    }

    private static boolean isVoided(ExportPortfolioFund fund) {
        return "VOIDED".equals(fund.validity());
    }

    private static String requireSource(String source) {
        if (source == null || !SOURCES.contains(source)) {
            throw invalid("无法识别的交易来源: " + source);
        }
        return source;
    }

    private static String requireStatus(String status) {
        if (status == null || !STATUSES.contains(status)) {
            throw invalid("无法识别的交易状态: " + status);
        }
        return status;
    }

    private static Timestamp timestamp(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Timestamp.from(Instant.parse(value));
        } catch (DateTimeParseException exception) {
            throw invalid("时间格式不正确: " + value);
        }
    }

    private static Timestamp timestampOrNow(String value) {
        Timestamp parsed = timestamp(value);
        return parsed == null ? Timestamp.from(Instant.now()) : parsed;
    }

    private static String requireText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw invalid(message);
        }
        return value.trim();
    }

    private static String defaultText(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static BigDecimal requireDecimal(BigDecimal value, String message) {
        if (value == null) {
            throw invalid(message);
        }
        return value;
    }

    private static long requireReference(Map<String, Long> ids, String key, String message) {
        Long id = key == null ? null : ids.get(key);
        if (id == null) {
            throw invalid(message + ": " + key);
        }
        return id;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static <T> List<T> nullSafe(List<T> values) {
        return values == null ? List.of() : values;
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.DATA_IMPORT_INVALID, message);
    }
}

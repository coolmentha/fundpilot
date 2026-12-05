package com.fundpilot.backend.platform.export;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 管理员全量数据导出：只读扫描业务表，生成按用户分组、使用稳定键组织的 JSON 迁移包。
 *
 * <p>这是一个跨模块的运维快照能力，刻意使用 {@link JdbcTemplate} 而不是逐模块调用
 * {@code adapter.api}：导出只读、不改变任何表所有权，也不希望为了导出在每个模块新增一套
 * 查询契约。写入仍严格由各业务模块负责。
 *
 * <p>不导出秘密与可重建数据：{@code site_user.password_hash}、Open API Token、行情/净值、
 * FIFO lot、赎回明细、收益快照和导入会话。目标实例需要重新设置用户密码，并在导入交易后
 * 按账本重放 lot 与收益快照。
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class AdminDataExportService {

    public static final String FORMAT = "fundpilot-export";
    public static final int FORMAT_VERSION = 1;

    private final JdbcTemplate jdbc;

    public ExportBundle export() {
        List<UserRow> userRows = jdbc.query("""
                SELECT id, username, role, enabled, email, created_date
                FROM site_user
                WHERE deleted_date IS NULL
                ORDER BY id
                """, (rs, rowNum) -> new UserRow(
                rs.getLong("id"),
                rs.getString("username"),
                rs.getString("role"),
                rs.getBoolean("enabled"),
                rs.getString("email"),
                iso(rs, "created_date")));

        List<ExportUser> users = userRows.stream().map(this::exportUser).toList();
        return new ExportBundle(FORMAT, FORMAT_VERSION, Instant.now().toString(), schemaVersion(), users);
    }

    private ExportUser exportUser(UserRow user) {
        List<ExportPortfolioFund> portfolioFunds = portfolioFunds(user.id());
        return new ExportUser(
                user.username(),
                user.role(),
                user.enabled(),
                user.email(),
                user.createdDate(),
                watchedIndices(user.id()),
                fundGroups(user.id()),
                portfolioFunds,
                investmentPlanBudget(user.id()),
                investmentPlans(user.id()),
                alertRules(user.id()),
                alertSuggestionStates(user.id()),
                alertNotifications(user.id()));
    }

    private List<ExportPortfolioFund> portfolioFunds(long ownerId) {
        List<FundRow> funds = jdbc.query("""
                SELECT pf.id, pf.validity, pf.position_warning_enabled, pf.position_warning_ratio,
                       pf.created_date, pf.voided_at, pf.void_reason,
                       fp.fund_code, fp.fund_name, fp.product_type, fp.investment_target,
                       fp.benchmark_index_code
                FROM portfolio_fund pf
                JOIN fund_product fp ON fp.id = pf.fund_product_id
                WHERE pf.owner_id = ?
                ORDER BY pf.id
                """, (rs, rowNum) -> new FundRow(
                rs.getLong("id"),
                rs.getString("validity"),
                rs.getBoolean("position_warning_enabled"),
                rs.getBigDecimal("position_warning_ratio"),
                iso(rs, "created_date"),
                iso(rs, "voided_at"),
                rs.getString("void_reason"),
                rs.getString("fund_code"),
                rs.getString("fund_name"),
                rs.getString("product_type"),
                rs.getString("investment_target"),
                rs.getString("benchmark_index_code")), ownerId);

        Map<Long, ExportPosition> positions = positions(ownerId);
        Map<Long, List<ExportTransaction>> transactions = transactions(ownerId);
        Map<Long, List<ExportLot>> lots = lots(ownerId);
        Map<Long, List<ExportLotRedemption>> redemptions = redemptions(ownerId);

        return funds.stream().map(fund -> new ExportPortfolioFund(
                portfolioFundKey(fund.id()),
                fund.fundCode(),
                fund.fundName(),
                fund.productType(),
                fund.investmentTarget(),
                fund.benchmarkIndexCode(),
                fund.validity(),
                fund.positionWarningEnabled(),
                fund.positionWarningRatio(),
                fund.createdDate(),
                fund.voidedAt(),
                fund.voidReason(),
                lots.getOrDefault(fund.id(), List.of()),
                redemptions.getOrDefault(fund.id(), List.of()),
                positions.get(fund.id()),
                transactions.getOrDefault(fund.id(), List.of()))).toList();
    }

    private Map<Long, ExportPosition> positions(long ownerId) {
        Map<Long, ExportPosition> positions = new LinkedHashMap<>();
        jdbc.query("""
                SELECT portfolio_fund_id, status, opened_at, cost_per_share
                FROM accounting_position
                WHERE owner_id = ? AND deleted_date IS NULL
                ORDER BY portfolio_fund_id
                """, rs -> {
            positions.put(rs.getLong("portfolio_fund_id"), new ExportPosition(
                    rs.getString("status"),
                    iso(rs, "opened_at"),
                    rs.getBigDecimal("cost_per_share")));
        }, ownerId);
        return positions;
    }

    private Map<Long, List<ExportTransaction>> transactions(long ownerId) {
        Map<Long, List<ExportTransaction>> grouped = new LinkedHashMap<>();
        jdbc.query("""
                SELECT t.id, t.portfolio_fund_id, t.source, t.status, t.amount, t.shares, t.nav,
                       t.fee, t.fee_rate, t.trade_date, t.confirm_time, t.cancel_time,
                       t.created_date, t.related_fund_transaction_id, t.investment_plan_id
                FROM fund_transaction t
                JOIN portfolio_fund pf ON pf.id = t.portfolio_fund_id
                WHERE pf.owner_id = ? AND t.deleted_date IS NULL
                ORDER BY t.trade_date, t.id
                """, rs -> {
            Long investmentPlanId = longOrNull(rs, "investment_plan_id");
            grouped.computeIfAbsent(rs.getLong("portfolio_fund_id"), ignored -> new ArrayList<>())
                    .add(new ExportTransaction(
                            rs.getLong("id"),
                            rs.getString("source"),
                            rs.getString("status"),
                            rs.getBigDecimal("amount"),
                            rs.getBigDecimal("shares"),
                            rs.getBigDecimal("nav"),
                            rs.getBigDecimal("fee"),
                            rs.getBigDecimal("fee_rate"),
                            iso(rs, "trade_date"),
                            iso(rs, "confirm_time"),
                            iso(rs, "cancel_time"),
                            iso(rs, "created_date"),
                            longOrNull(rs, "related_fund_transaction_id"),
                            investmentPlanId == null ? null : investmentPlanKey(investmentPlanId)));
        }, ownerId);
        return grouped;
    }

    private Map<Long, List<ExportLot>> lots(long ownerId) {
        Map<Long, List<ExportLot>> grouped = new LinkedHashMap<>();
        jdbc.query("""
                SELECT lot.id, lot.portfolio_fund_id, lot.acquire_tx_id, lot.acquire_date,
                       lot.acquire_shares, lot.remaining_shares, lot.acquire_cost_per_share
                FROM fund_lot lot
                JOIN portfolio_fund portfolio_fund ON portfolio_fund.id = lot.portfolio_fund_id
                WHERE portfolio_fund.owner_id = ? AND lot.deleted_date IS NULL
                ORDER BY lot.portfolio_fund_id, lot.acquire_date, lot.id
                """, rs -> {
            grouped.computeIfAbsent(rs.getLong("portfolio_fund_id"), ignored -> new ArrayList<>())
                    .add(new ExportLot(
                            rs.getLong("id"),
                            rs.getLong("acquire_tx_id"),
                            iso(rs, "acquire_date"),
                            rs.getBigDecimal("acquire_shares"),
                            rs.getBigDecimal("remaining_shares"),
                            rs.getBigDecimal("acquire_cost_per_share")));
        }, ownerId);
        return grouped;
    }

    private Map<Long, List<ExportLotRedemption>> redemptions(long ownerId) {
        Map<Long, List<ExportLotRedemption>> grouped = new LinkedHashMap<>();
        jdbc.query("""
                SELECT redemption.lot_id, redemption.sell_tx_id, lot.portfolio_fund_id,
                       redemption.shares_consumed, redemption.holding_days,
                       redemption.redemption_rate
                FROM fund_lot_redemption redemption
                JOIN fund_lot lot ON lot.id = redemption.lot_id
                JOIN portfolio_fund portfolio_fund ON portfolio_fund.id = lot.portfolio_fund_id
                WHERE portfolio_fund.owner_id = ? AND redemption.deleted_date IS NULL
                ORDER BY lot.portfolio_fund_id, redemption.id
                """, rs -> {
            grouped.computeIfAbsent(rs.getLong("portfolio_fund_id"), ignored -> new ArrayList<>())
                    .add(new ExportLotRedemption(
                            rs.getLong("lot_id"),
                            rs.getLong("sell_tx_id"),
                            rs.getBigDecimal("shares_consumed"),
                            rs.getInt("holding_days"),
                            rs.getBigDecimal("redemption_rate")));
        }, ownerId);
        return grouped;
    }

    private List<String> watchedIndices(long ownerId) {
        return jdbc.queryForList("""
                SELECT index_code
                FROM market_watched_index
                WHERE owner_id = ? AND deleted_date IS NULL
                ORDER BY display_order, id
                """, String.class, ownerId);
    }

    private List<ExportFundGroup> fundGroups(long ownerId) {
        Map<Long, GroupBuilder> groups = new LinkedHashMap<>();
        jdbc.query("""
                SELECT g.id, g.name, g.sort_order, pf.id AS portfolio_fund_id
                FROM fund_group g
                LEFT JOIN portfolio_fund_group_member pfgm ON pfgm.group_id = g.id
                LEFT JOIN portfolio_fund pf ON pf.id = pfgm.portfolio_fund_id AND pf.owner_id = g.owner_id
                WHERE g.owner_id = ? AND g.deleted_date IS NULL
                ORDER BY g.sort_order, g.id, pf.id
                """, rs -> {
            long groupId = rs.getLong("id");
            String groupName = rs.getString("name");
            int sortOrder = rs.getInt("sort_order");
            GroupBuilder group = groups.computeIfAbsent(groupId, ignored ->
                    new GroupBuilder(groupName, sortOrder));
            Long portfolioFundId = longOrNull(rs, "portfolio_fund_id");
            if (portfolioFundId != null) {
                group.fundKeys().add(portfolioFundKey(portfolioFundId));
            }
        }, ownerId);
        return groups.values().stream()
                .map(group -> new ExportFundGroup(group.name(), group.sortOrder(),
                        List.copyOf(group.fundKeys())))
                .toList();
    }

    private ExportInvestmentPlanBudget investmentPlanBudget(long ownerId) {
        List<BigDecimal> budgets = jdbc.queryForList("""
                SELECT monthly_budget
                FROM investment_plan_budget
                WHERE owner_id = ?
                """, BigDecimal.class, ownerId);
        BigDecimal monthlyBudget = budgets.isEmpty() ? null : budgets.getFirst();
        return monthlyBudget == null ? null : new ExportInvestmentPlanBudget(monthlyBudget);
    }

    private List<ExportInvestmentPlan> investmentPlans(long ownerId) {
        List<PlanRow> plans = jdbc.query("""
                SELECT ip.id, ip.portfolio_fund_id, product.fund_code, ip.enabled, ip.amount,
                       ip.frequency, ip.day_of_week, ip.day_of_month, ip.amount_strategy,
                       ip.reference_index_code, ip.moving_average_days, ip.status, ip.created_date
                FROM investment_plan ip
                JOIN portfolio_fund portfolio_fund ON portfolio_fund.id = ip.portfolio_fund_id
                JOIN fund_product product ON product.id = portfolio_fund.fund_product_id
                WHERE ip.owner_id = ? AND ip.deleted_date IS NULL
                ORDER BY ip.id
                """, (rs, rowNum) -> new PlanRow(
                rs.getLong("id"),
                rs.getLong("portfolio_fund_id"),
                rs.getString("fund_code"),
                rs.getBoolean("enabled"),
                rs.getBigDecimal("amount"),
                rs.getString("frequency"),
                intOrNull(rs, "day_of_week"),
                intOrNull(rs, "day_of_month"),
                rs.getString("amount_strategy"),
                rs.getString("reference_index_code"),
                intOrNull(rs, "moving_average_days"),
                rs.getString("status"),
                iso(rs, "created_date")), ownerId);

        Map<Long, List<ExportInvestmentPlanExecution>> executions = investmentPlanExecutions(ownerId);
        return plans.stream().map(plan -> new ExportInvestmentPlan(
                investmentPlanKey(plan.id()),
                portfolioFundKey(plan.portfolioFundId()),
                plan.fundCode(),
                plan.enabled(),
                plan.amount(),
                plan.frequency(),
                plan.dayOfWeek(),
                plan.dayOfMonth(),
                plan.amountStrategy(),
                plan.referenceIndexCode(),
                plan.movingAverageDays(),
                plan.status(),
                plan.createdDate(),
                executions.getOrDefault(plan.id(), List.of()))).toList();
    }

    private Map<Long, List<ExportInvestmentPlanExecution>> investmentPlanExecutions(long ownerId) {
        Map<Long, List<ExportInvestmentPlanExecution>> grouped = new LinkedHashMap<>();
        jdbc.query("""
                SELECT ipe.investment_plan_id, ipe.business_date,
                       ipe.amount_strategy, ipe.rule_version, ipe.result,
                       ipe.reason_code, ipe.reason, ipe.base_amount,
                       ipe.actual_amount, ipe.deduction_rate, ipe.data_date,
                       ipe.reference_index_code, ipe.moving_average_days,
                       ipe.primary_metric, ipe.secondary_metric
                FROM investment_plan_execution ipe
                JOIN investment_plan ip ON ip.id = ipe.investment_plan_id
                WHERE ip.owner_id = ? AND ip.deleted_date IS NULL
                ORDER BY ipe.investment_plan_id, ipe.business_date
                """, rs -> {
            grouped.computeIfAbsent(rs.getLong("investment_plan_id"), ignored -> new ArrayList<>())
                    .add(new ExportInvestmentPlanExecution(
                            iso(rs, "business_date"),
                            rs.getString("amount_strategy"),
                            rs.getString("rule_version"),
                            rs.getString("result"),
                            rs.getString("reason_code"),
                            rs.getString("reason"),
                            rs.getBigDecimal("base_amount"),
                            rs.getBigDecimal("actual_amount"),
                            rs.getBigDecimal("deduction_rate"),
                            iso(rs, "data_date"),
                            rs.getString("reference_index_code"),
                            intOrNull(rs, "moving_average_days"),
                            rs.getBigDecimal("primary_metric"),
                            rs.getBigDecimal("secondary_metric")));
        }, ownerId);
        return grouped;
    }

    private List<ExportAlertRule> alertRules(long ownerId) {
        return jdbc.query("""
                SELECT ar.id, ar.scope, ar.portfolio_fund_id, product.fund_code, ar.kind,
                       ar.conditions, ar.parameters, ar.enabled, ar.created_date,
                       ar.rule_type, ar.threshold
                FROM alert_rule ar
                LEFT JOIN portfolio_fund portfolio_fund ON portfolio_fund.id = ar.portfolio_fund_id
                LEFT JOIN fund_product product ON product.id = portfolio_fund.fund_product_id
                WHERE ar.owner_id = ? AND ar.deleted_date IS NULL
                ORDER BY ar.id
                """, (rs, rowNum) -> {
            Long portfolioFundId = longOrNull(rs, "portfolio_fund_id");
            return new ExportAlertRule(
                    alertRuleKey(rs.getLong("id")),
                    rs.getString("scope"),
                    portfolioFundId == null ? null : portfolioFundKey(portfolioFundId),
                    rs.getString("fund_code"),
                    rs.getString("kind"),
                    rs.getString("conditions"),
                    rs.getString("parameters"),
                    rs.getBoolean("enabled"),
                    iso(rs, "created_date"),
                    rs.getString("rule_type"),
                    rs.getBigDecimal("threshold"));
        }, ownerId);
    }

    private List<ExportAlertSuggestionState> alertSuggestionStates(long ownerId) {
        return jdbc.query("""
                SELECT state.alert_rule_id, state.portfolio_fund_id, state.phase,
                       state.cycle_started_at, state.cycle_peak_nav, state.cooldown_started_at
                FROM alert_suggestion_state state
                JOIN alert_rule ar ON ar.id = state.alert_rule_id AND ar.deleted_date IS NULL
                WHERE state.owner_id = ? AND state.deleted_date IS NULL
                ORDER BY state.id
                """, (rs, rowNum) -> new ExportAlertSuggestionState(
                alertRuleKey(rs.getLong("alert_rule_id")),
                portfolioFundKey(rs.getLong("portfolio_fund_id")),
                rs.getString("phase"),
                iso(rs, "cycle_started_at"),
                rs.getBigDecimal("cycle_peak_nav"),
                iso(rs, "cooldown_started_at")), ownerId);
    }

    private List<ExportAlertNotification> alertNotifications(long ownerId) {
        return jdbc.query("""
                SELECT notification.alert_rule_id, notification.trigger_type, notification.threshold,
                       notification.conditions_snapshot, notification.trading_date, notification.status,
                       notification.recipient_email, notification.fund_count,
                       notification.trigger_summary, notification.failure_reason, notification.sent_at
                FROM alert_notification notification
                JOIN alert_rule ar ON ar.id = notification.alert_rule_id AND ar.deleted_date IS NULL
                WHERE notification.owner_id = ? AND notification.deleted_date IS NULL
                ORDER BY notification.trading_date, notification.id
                """, (rs, rowNum) -> new ExportAlertNotification(
                alertRuleKey(rs.getLong("alert_rule_id")),
                rs.getString("trigger_type"),
                rs.getBigDecimal("threshold"),
                rs.getString("conditions_snapshot"),
                iso(rs, "trading_date"),
                rs.getString("status"),
                rs.getString("recipient_email"),
                rs.getInt("fund_count"),
                rs.getString("trigger_summary"),
                rs.getString("failure_reason"),
                iso(rs, "sent_at")), ownerId);
    }

    private String schemaVersion() {
        try {
            List<String> versions = jdbc.queryForList("""
                    SELECT version FROM flyway_schema_history
                    WHERE success = TRUE
                    ORDER BY installed_rank DESC
                    LIMIT 1
                    """, String.class);
            return versions.isEmpty() ? null : versions.getFirst();
        } catch (DataAccessException exception) {
            log.debug("无法读取 Flyway 版本，导出包省略 schemaVersion：{}", exception.getMessage());
            return null;
        }
    }

    private static String portfolioFundKey(long portfolioFundId) {
        return "pf-" + portfolioFundId;
    }

    private static String investmentPlanKey(long investmentPlanId) {
        return "plan-" + investmentPlanId;
    }

    private static String alertRuleKey(long alertRuleId) {
        return "rule-" + alertRuleId;
    }

    private static String iso(ResultSet resultSet, String column) throws SQLException {
        OffsetDateTime value = resultSet.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant().toString();
    }

    private static Long longOrNull(ResultSet resultSet, String column) throws SQLException {
        long value = resultSet.getLong(column);
        return resultSet.wasNull() ? null : value;
    }

    private static Integer intOrNull(ResultSet resultSet, String column) throws SQLException {
        int value = resultSet.getInt(column);
        return resultSet.wasNull() ? null : value;
    }

    private record UserRow(long id, String username, String role, boolean enabled,
                           String email, String createdDate) {
    }

    private record FundRow(long id, String validity, boolean positionWarningEnabled,
                           BigDecimal positionWarningRatio, String createdDate, String voidedAt,
                           String voidReason, String fundCode, String fundName, String productType,
                           String investmentTarget, String benchmarkIndexCode) {
    }

    private record PlanRow(long id, long portfolioFundId, String fundCode, boolean enabled,
                           BigDecimal amount, String frequency, Integer dayOfWeek, Integer dayOfMonth,
                           String amountStrategy, String referenceIndexCode, Integer movingAverageDays,
                           String status, String createdDate) {
    }

    private static final class GroupBuilder {
        private final String name;
        private final int sortOrder;
        private final List<String> fundKeys = new ArrayList<>();

        private GroupBuilder(String name, int sortOrder) {
            this.name = name;
            this.sortOrder = sortOrder;
        }

        private String name() {
            return name;
        }

        private int sortOrder() {
            return sortOrder;
        }

        private List<String> fundKeys() {
            return fundKeys;
        }
    }

    public record ExportBundle(String format, int formatVersion, String exportedAt,
                               String schemaVersion, List<ExportUser> users) {
    }

    public record ExportUser(String username, String role, boolean enabled, String email,
                             String createdAt, List<String> watchedIndices,
                             List<ExportFundGroup> fundGroups,
                             List<ExportPortfolioFund> portfolioFunds,
                             ExportInvestmentPlanBudget investmentPlanBudget,
                             List<ExportInvestmentPlan> investmentPlans,
                             List<ExportAlertRule> alertRules,
                             List<ExportAlertSuggestionState> alertSuggestionStates,
                             List<ExportAlertNotification> alertNotifications) {
    }

    /** 用户自定义分组；成员使用组合基金稳定键，避免依赖目标实例的自增 ID。 */
    public record ExportFundGroup(String name, int sortOrder, List<String> portfolioFundKeys) {
    }

    public record ExportPortfolioFund(String key, String fundCode, String fundName,
                                      String productType, String investmentTarget,
                                      String benchmarkIndexCode, String validity,
                                      boolean positionWarningEnabled, BigDecimal positionWarningRatio,
                                      String createdAt, String voidedAt, String voidReason,
                                      List<ExportLot> lots, List<ExportLotRedemption> redemptions,
                                      ExportPosition position, List<ExportTransaction> transactions) {
    }

    public record ExportLot(long sourceId, long acquireSourceId, String acquireDate,
                            BigDecimal acquireShares, BigDecimal remainingShares,
                            BigDecimal acquireCostPerShare) {
    }

    public record ExportLotRedemption(long lotSourceId, long sellSourceId,
                                      BigDecimal sharesConsumed, int holdingDays,
                                      BigDecimal redemptionRate) {
    }

    public record ExportPosition(String status, String openedAt, BigDecimal costPerShare) {
    }

    public record ExportTransaction(long sourceId, String source, String status, BigDecimal amount,
                                    BigDecimal shares, BigDecimal nav, BigDecimal fee, BigDecimal feeRate,
                                    String tradeDate, String confirmTime, String cancelTime,
                                    String createdAt, Long relatedSourceId,
                                    String investmentPlanKey) {
    }

    public record ExportInvestmentPlan(String key, String portfolioFundKey, String fundCode,
                                       boolean enabled, BigDecimal amount, String frequency,
                                       Integer dayOfWeek, Integer dayOfMonth, String amountStrategy,
                                       String referenceIndexCode, Integer movingAverageDays,
                                       String status, String createdAt,
                                       List<ExportInvestmentPlanExecution> executions) {
    }

    public record ExportInvestmentPlanExecution(String businessDate, String amountStrategy,
                                                String ruleVersion, String result, String reasonCode,
                                                String reason, BigDecimal baseAmount,
                                                BigDecimal actualAmount, BigDecimal deductionRate,
                                                String dataDate, String referenceIndexCode,
                                                Integer movingAverageDays, BigDecimal primaryMetric,
                                                BigDecimal secondaryMetric) {
    }

    public record ExportInvestmentPlanBudget(BigDecimal monthlyBudget) {
    }

    public record ExportAlertRule(String key, String scope, String portfolioFundKey, String fundCode,
                                  String kind, String conditions, String parameters, boolean enabled,
                                  String createdAt, String legacyRuleType, BigDecimal legacyThreshold) {
    }

    public record ExportAlertSuggestionState(String alertRuleKey, String portfolioFundKey,
                                             String phase, String cycleStartedAt,
                                             BigDecimal cyclePeakNav, String cooldownStartedAt) {
    }

    public record ExportAlertNotification(String alertRuleKey, String legacyTriggerType,
                                          BigDecimal legacyThreshold, String conditionsSnapshot,
                                          String tradingDate, String status, String recipientEmail,
                                          int fundCount, String triggerSummary,
                                          String failureReason, String sentAt) {
    }
}

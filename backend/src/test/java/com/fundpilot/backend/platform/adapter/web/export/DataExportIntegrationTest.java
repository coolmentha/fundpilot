package com.fundpilot.backend.platform.adapter.web.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fundpilot.backend.identityaccess.adapter.web.authentication.AuthenticationFilter;
import com.fundpilot.backend.identityaccess.application.gateway.authentication.SessionTokenGateway;
import com.fundpilot.backend.identityaccess.domain.user.UserRole;
import com.fundpilot.backend.support.AbstractIntegrationTest;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@AutoConfigureMockMvc
@TestPropertySource(properties = "fundpilot.admin.api-key=test-admin-key")
class DataExportIntegrationTest extends AbstractIntegrationTest {

    @Autowired MockMvc mockMvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired SessionTokenGateway sessions;
    @Autowired JsonMapper jsonMapper;

    @Test
    void 管理员可导出全部用户业务数据且不包含秘密() throws Exception {
        String suffix = Long.toUnsignedString(System.nanoTime(), 36);
        long ownerId = insertUser("export-owner-" + suffix);
        String fundCode = "E" + suffix;
        long productId = insertProduct(fundCode);
        long legacyFundId = insertLegacyFund(fundCode, ownerId, productId);
        long portfolioFundId = insertPortfolioFund(ownerId, productId, legacyFundId);
        insertPosition(portfolioFundId, ownerId);
        insertWatchedIndex(ownerId);
        long groupId = insertGroup(ownerId);
        jdbc.update("INSERT INTO portfolio_fund_group_member (portfolio_fund_id, group_id) VALUES (?, ?)",
                portfolioFundId, groupId);
        long transactionId = insertTransaction(portfolioFundId, legacyFundId);
        insertLot(portfolioFundId, legacyFundId, transactionId);
        long planId = insertPlan(portfolioFundId, ownerId);
        insertPlanExecution(planId);
        insertBudget(ownerId);
        long ruleId = insertAlertRule(portfolioFundId, ownerId);
        insertSuggestionState(ruleId, portfolioFundId, ownerId);
        insertNotification(ruleId, ownerId);

        Cookie admin = new Cookie(AuthenticationFilter.COOKIE_NAME,
                sessions.issue(testActorId(), UserRole.ADMIN, 0L));

        String body = mockMvc.perform(get("/api/admin/export").cookie(admin))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode root = jsonMapper.readTree(body);
        assertThat(root.path("success").asBoolean()).isTrue();
        assertThat(root.path("data").path("format").asText()).isEqualTo("fundpilot-export");
        assertThat(root.path("data").path("formatVersion").asInt()).isEqualTo(1);

        JsonNode user = findUser(root.path("data").path("users"), "export-owner-" + suffix);
        assertThat(user).isNotNull();
        JsonNode fund = user.path("portfolioFunds").get(0);
        assertThat(fund.path("fundCode").asText()).isEqualTo(fundCode);
        assertThat(fund.path("transactions").get(0).path("source").asText()).isEqualTo("INCREASE");
        assertThat(fund.path("lots").get(0).path("acquireShares").decimalValue())
                .isEqualByComparingTo(new BigDecimal("500"));
        assertThat(user.path("watchedIndices").get(0).asText()).isEqualTo("1.000300");
        assertThat(user.path("fundGroups").get(0).path("portfolioFundKeys").get(0).asText())
                .isEqualTo("pf-" + portfolioFundId);
        assertThat(user.path("investmentPlans").get(0).path("key").asText()).isEqualTo("plan-" + planId);
        assertThat(user.path("investmentPlans").get(0).path("executions").get(0).path("result").asText())
                .isEqualTo("EXECUTED");
        assertThat(user.path("investmentPlanBudget").path("monthlyBudget").decimalValue())
                .isEqualByComparingTo(new BigDecimal("5000"));
        assertThat(user.path("alertRules").get(0).path("key").asText()).isEqualTo("rule-" + ruleId);
        assertThat(user.path("alertSuggestionStates").get(0).path("phase").asText()).isEqualTo("OBSERVING");
        assertThat(user.path("alertNotifications").get(0).path("status").asText()).isEqualTo("SENT");
        assertThat(body).doesNotContain("password", "token_hash");
    }

    private JsonNode findUser(JsonNode users, String username) {
        for (JsonNode user : users) {
            if (username.equals(user.path("username").asText())) {
                return user;
            }
        }
        return null;
    }

    @Test
    void 普通用户不能调用全量导出() throws Exception {
        long userId = insertUser("export-nonadmin-" + System.nanoTime());
        Cookie user = new Cookie(AuthenticationFilter.COOKIE_NAME,
                sessions.issue(userId, UserRole.USER, 0L));

        mockMvc.perform(get("/api/admin/export").cookie(user))
                .andExpect(status().isForbidden());
    }

    private long insertUser(String username) {
        jdbc.update("""
                INSERT INTO site_user (version, created_date, updated_date, username, password_hash,
                                       role, enabled, email)
                VALUES (0, now(), now(), ?, '$2a$10$export-test-password-hash', 'USER', true, ?)
                """, username, username + "@example.com");
        return jdbc.queryForObject("SELECT id FROM site_user WHERE username = ?", Long.class, username);
    }

    private long insertProduct(String fundCode) {
        jdbc.update("""
                INSERT INTO fund_product (version, created_date, updated_date, fund_code, fund_name,
                                          product_type, investment_target, benchmark_index_code,
                                          default_discipline_category)
                VALUES (0, now(), now(), ?, '导出测试基金', 'ETF', 'STOCK', '000300', 'BROAD_BASE')
                """, fundCode);
        return jdbc.queryForObject("SELECT id FROM fund_product WHERE fund_code = ?", Long.class, fundCode);
    }

    private long insertLegacyFund(String fundCode, long ownerId, long productId) {
        jdbc.update("""
                INSERT INTO fund (version, created_date, updated_date, fund_code, fund_name,
                                  owner_id, product_id)
                VALUES (0, now(), now(), ?, '导出测试基金', ?, ?)
                """, fundCode, ownerId, productId);
        return jdbc.queryForObject("SELECT id FROM fund WHERE fund_code = ?", Long.class, fundCode);
    }

    private long insertPortfolioFund(long ownerId, long productId, long legacyFundId) {
        jdbc.update("""
                INSERT INTO portfolio_fund (version, created_date, updated_date, owner_id,
                                            fund_product_id, legacy_fund_id, validity,
                                            position_warning_enabled, position_warning_ratio)
                VALUES (0, now(), now(), ?, ?, ?, 'TRACKED', true, 0.3)
                """, ownerId, productId, legacyFundId);
        return jdbc.queryForObject("""
                SELECT id FROM portfolio_fund WHERE legacy_fund_id = ?
                """, Long.class, legacyFundId);
    }

    private void insertPosition(long portfolioFundId, long ownerId) {
        jdbc.update("""
                INSERT INTO accounting_position (version, created_date, updated_date,
                                                 portfolio_fund_id, owner_id, status,
                                                 opened_at, cost_per_share)
                VALUES (0, now(), now(), ?, ?, 'OPEN', now(), 2.0)
                """, portfolioFundId, ownerId);
    }

    private void insertWatchedIndex(long ownerId) {
        jdbc.update("""
                INSERT INTO market_watched_index (version, created_date, updated_date,
                                                  owner_id, index_code, display_order)
                VALUES (0, now(), now(), ?, '1.000300', 0)
                """, ownerId);
    }

    private long insertGroup(long ownerId) {
        jdbc.update("""
                INSERT INTO fund_group (version, created_date, updated_date, name, sort_order, owner_id)
                VALUES (0, now(), now(), '导出分组', 1, ?)
                """, ownerId);
        return jdbc.queryForObject("SELECT id FROM fund_group WHERE owner_id = ?", Long.class, ownerId);
    }

    private long insertTransaction(long portfolioFundId, long legacyFundId) {
        jdbc.update("""
                INSERT INTO fund_transaction (version, created_date, updated_date, fund_id,
                                              portfolio_fund_id, source, status, amount, shares,
                                              nav, fee, fee_rate, trade_date, confirm_time)
                VALUES (0, now(), now(), ?, ?, 'INCREASE', 'CONFIRMED', 1000, 500, 2, 0, 0,
                        now(), now())
                """, legacyFundId, portfolioFundId);
        return jdbc.queryForObject("""
                SELECT id FROM fund_transaction WHERE portfolio_fund_id = ?
                """, Long.class, portfolioFundId);
    }

    private void insertLot(long portfolioFundId, long legacyFundId, long transactionId) {
        jdbc.update("""
                INSERT INTO fund_lot (version, created_date, updated_date, fund_id,
                                      portfolio_fund_id, acquire_tx_id, acquire_date,
                                      acquire_shares, remaining_shares, acquire_cost_per_share)
                VALUES (0, now(), now(), ?, ?, ?, now(), 500, 500, 2)
                """, legacyFundId, portfolioFundId, transactionId);
    }

    private long insertPlan(long portfolioFundId, long ownerId) {
        jdbc.update("""
                INSERT INTO investment_plan (version, created_date, updated_date, portfolio_fund_id,
                                             owner_id, enabled, amount, frequency, day_of_month,
                                             amount_strategy, status)
                VALUES (0, now(), now(), ?, ?, true, 1000, 'MONTHLY', 5, 'FIXED', 'DRAFT')
                """, portfolioFundId, ownerId);
        return jdbc.queryForObject("""
                SELECT id FROM investment_plan WHERE portfolio_fund_id = ?
                """, Long.class, portfolioFundId);
    }

    private void insertPlanExecution(long planId) {
        jdbc.update("""
                INSERT INTO investment_plan_execution (version, created_date, updated_date,
                                                       investment_plan_id, business_date,
                                                       amount_strategy, rule_version, result,
                                                       reason_code, reason, base_amount)
                VALUES (0, now(), now(), ?, now(), 'FIXED', 'v1', 'EXECUTED', 'FIXED_AMOUNT',
                        '固定金额', 1000)
                """, planId);
    }

    private void insertBudget(long ownerId) {
        jdbc.update("""
                INSERT INTO investment_plan_budget (version, created_date, updated_date,
                                                    owner_id, monthly_budget)
                VALUES (0, now(), now(), ?, 5000)
                """, ownerId);
    }

    private long insertAlertRule(long portfolioFundId, long ownerId) {
        jdbc.update("""
                INSERT INTO alert_rule (version, created_date, updated_date, owner_id, scope,
                                        portfolio_fund_id, kind, conditions, enabled)
                VALUES (0, now(), now(), ?, 'FUND', ?, 'CONDITION',
                        '{"match":"ALL","conditions":[]}', true)
                """, ownerId, portfolioFundId);
        return jdbc.queryForObject("""
                SELECT id FROM alert_rule WHERE owner_id = ?
                """, Long.class, ownerId);
    }

    private void insertSuggestionState(long ruleId, long portfolioFundId, long ownerId) {
        jdbc.update("""
                INSERT INTO alert_suggestion_state (version, created_date, updated_date,
                                                    alert_rule_id, owner_id, portfolio_fund_id, phase)
                VALUES (0, now(), now(), ?, ?, ?, 'OBSERVING')
                """, ruleId, ownerId, portfolioFundId);
    }

    private void insertNotification(long ruleId, long ownerId) {
        jdbc.update("""
                INSERT INTO alert_notification (version, created_date, updated_date, owner_id,
                                                alert_rule_id, trading_date, status, fund_count,
                                                trigger_summary)
                VALUES (0, now(), now(), ?, ?, now(), 'SENT', 1, '测试提醒')
                """, ownerId, ruleId);
    }
}

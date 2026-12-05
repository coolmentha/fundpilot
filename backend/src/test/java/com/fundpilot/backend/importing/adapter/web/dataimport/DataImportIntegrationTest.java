package com.fundpilot.backend.importing.adapter.web.dataimport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@AutoConfigureMockMvc
@TestPropertySource(properties = "fundpilot.admin.api-key=test-admin-key")
class DataImportIntegrationTest extends AbstractIntegrationTest {

    @Autowired MockMvc mockMvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired SessionTokenGateway sessions;
    @Autowired JsonMapper jsonMapper;

    @Test
    void 管理员导入迁移包后恢复业务数据且重复导入跳过已有用户() throws Exception {
        String suffix = Long.toUnsignedString(System.nanoTime(), 36);
        String username = "import-owner-" + suffix;
        String fundCode = "I" + suffix;
        String body = bundle(username, fundCode);
        Cookie admin = adminCookie();

        JsonNode first = importBundle(body, admin);
        assertThat(first.path("importedUserCount").asInt()).isEqualTo(1);
        assertThat(first.path("skippedUserCount").asInt()).isZero();
        JsonNode imported = first.path("importedUsers").get(0);
        String temporaryPassword = imported.path("temporaryPassword").asText();
        assertThat(imported.path("username").asText()).isEqualTo(username);
        assertThat(temporaryPassword).hasSize(20);

        Long ownerId = jdbc.queryForObject(
                "SELECT id FROM site_user WHERE username = ?", Long.class, username);
        assertThat(ownerId).isNotNull();
        assertThat(jdbc.queryForObject("""
                SELECT role FROM site_user WHERE id = ?
                """, String.class, ownerId)).isEqualTo("USER");
        assertThat(jdbc.queryForObject("""
                SELECT password_hash FROM site_user WHERE id = ?
                """, String.class, ownerId))
                .isNotBlank()
                .isNotEqualTo(temporaryPassword);

        Long portfolioFundId = jdbc.queryForObject("""
                SELECT id FROM portfolio_fund WHERE owner_id = ?
                """, Long.class, ownerId);
        assertThat(jdbc.queryForObject("""
                SELECT status FROM accounting_position WHERE portfolio_fund_id = ?
                """, String.class, portfolioFundId)).isEqualTo("OPEN");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM market_watched_index WHERE owner_id = ?
                """, Long.class, ownerId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM portfolio_fund_group_member pfgm
                JOIN fund_group g ON g.id = pfgm.group_id
                WHERE g.owner_id = ?
                """, Long.class, ownerId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM fund_group_member fgm
                JOIN fund f ON f.id = fgm.fund_id
                WHERE f.owner_id = ?
                """, Long.class, ownerId)).isEqualTo(1);

        Long transactionId = jdbc.queryForObject("""
                SELECT id FROM fund_transaction WHERE portfolio_fund_id = ? AND source = 'INCREASE'
                """, Long.class, portfolioFundId);
        assertThat(jdbc.queryForObject("""
                SELECT shares FROM fund_transaction WHERE id = ?
                """, BigDecimal.class, transactionId)).isEqualByComparingTo("500");
        assertThat(jdbc.queryForObject("""
                SELECT investment_plan_id IS NOT NULL FROM fund_transaction WHERE id = ?
                """, Boolean.class, transactionId)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT remaining_shares FROM fund_lot WHERE portfolio_fund_id = ?
                """, BigDecimal.class, portfolioFundId)).isEqualByComparingTo("400");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM fund_lot_redemption
                WHERE lot_id = (SELECT id FROM fund_lot WHERE portfolio_fund_id = ?)
                """, Long.class, portfolioFundId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM investment_plan_execution
                WHERE investment_plan_id = (SELECT id FROM investment_plan WHERE owner_id = ?)
                """, Long.class, ownerId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT monthly_budget FROM investment_plan_budget WHERE owner_id = ?
                """, BigDecimal.class, ownerId)).isEqualByComparingTo("5000");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM alert_rule WHERE owner_id = ?
                """, Long.class, ownerId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM alert_suggestion_state WHERE owner_id = ?
                """, Long.class, ownerId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM alert_notification WHERE owner_id = ?
                """, Long.class, ownerId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT status FROM fund WHERE owner_id = ?
                """, String.class, ownerId)).isEqualTo("HOLDING");

        JsonNode second = importBundle(body, admin);
        assertThat(second.path("importedUserCount").asInt()).isZero();
        assertThat(second.path("skippedUserCount").asInt()).isEqualTo(1);
        assertThat(second.path("skippedUsers").get(0).path("reason").asText())
                .contains("已存在同名用户");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM portfolio_fund WHERE owner_id = ?
                """, Long.class, ownerId)).isEqualTo(1);
    }

    @Test
    void 普通用户不能导入迁移包() throws Exception {
        long userId = insertUser("import-nonadmin-" + System.nanoTime());
        Cookie user = new Cookie(AuthenticationFilter.COOKIE_NAME,
                sessions.issue(userId, UserRole.USER, 0L));

        mockMvc.perform(post("/api/admin/import").cookie(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bundle("import-forbidden", "IF1")))
                .andExpect(status().isForbidden());
    }

    @Test
    void 非法迁移包返回业务错误码() throws Exception {
        JsonNode malformed = postForError("{", adminCookie());
        assertThat(malformed.path("code").asText()).isEqualTo("DATA_IMPORT_INVALID");

        JsonNode wrongFormat = postForError("""
                {"format":"other","formatVersion":1,"users":[]}
                """, adminCookie());
        assertThat(wrongFormat.path("code").asText()).isEqualTo("DATA_IMPORT_INVALID");
        assertThat(wrongFormat.path("message").asText()).contains("不是 FundPilot 迁移包");
    }

    private long insertUser(String username) {
        jdbc.update("""
                INSERT INTO site_user (version, created_date, updated_date, username, password_hash,
                                       role, enabled)
                VALUES (0, now(), now(), ?, 'pbkdf2$test-hash', 'USER', true)
                """, username);
        return jdbc.queryForObject("SELECT id FROM site_user WHERE username = ?", Long.class, username);
    }

    private Cookie adminCookie() {
        return new Cookie(AuthenticationFilter.COOKIE_NAME,
                sessions.issue(testActorId(), UserRole.ADMIN, 0L));
    }

    private JsonNode importBundle(String body, Cookie cookie) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/admin/import").cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode root = jsonMapper.readTree(result.getResponse().getContentAsString());
        assertThat(root.path("success").asBoolean()).isTrue();
        return root.path("data");
    }

    private JsonNode postForError(String body, Cookie cookie) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/admin/import").cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andReturn();
        return jsonMapper.readTree(result.getResponse().getContentAsString());
    }

    private String bundle(String username, String fundCode) {
        return """
                {
                  "format": "fundpilot-export",
                  "formatVersion": 1,
                  "exportedAt": "2026-01-03T00:00:00Z",
                  "schemaVersion": "64",
                  "users": [{
                    "username": "%1$s",
                    "role": "USER",
                    "enabled": true,
                    "email": "%1$s@example.com",
                    "createdAt": "2026-01-01T00:00:00Z",
                    "watchedIndices": ["1.000300"],
                    "fundGroups": [{"name": "导入分组", "sortOrder": 1, "portfolioFundKeys": ["pf-1"]}],
                    "portfolioFunds": [{
                      "key": "pf-1",
                      "fundCode": "%2$s",
                      "fundName": "导入测试基金",
                      "productType": "ETF",
                      "investmentTarget": "STOCK",
                      "benchmarkIndexCode": "000300",
                      "validity": "TRACKED",
                      "positionWarningEnabled": true,
                      "positionWarningRatio": 0.3,
                      "createdAt": "2026-01-01T00:00:00Z",
                      "voidedAt": null,
                      "voidReason": null,
                      "lots": [{
                        "sourceId": 11, "acquireSourceId": 101,
                        "acquireDate": "2026-01-02T00:00:00Z",
                        "acquireShares": 500, "remainingShares": 400,
                        "acquireCostPerShare": 2
                      }],
                      "redemptions": [{
                        "lotSourceId": 11, "sellSourceId": 102,
                        "sharesConsumed": 100, "holdingDays": 5, "redemptionRate": 0.015
                      }],
                      "position": {"status": "OPEN", "openedAt": "2026-01-02T00:00:00Z",
                                   "costPerShare": 2},
                      "transactions": [{
                        "sourceId": 101, "source": "INCREASE", "status": "CONFIRMED",
                        "amount": 1000, "shares": 500, "nav": 2, "fee": 0, "feeRate": 0,
                        "tradeDate": "2026-01-02T00:00:00Z",
                        "confirmTime": "2026-01-02T00:00:00Z",
                        "cancelTime": null,
                        "createdAt": "2026-01-02T00:00:00Z",
                        "relatedSourceId": null,
                        "investmentPlanKey": "plan-1"
                      }, {
                        "sourceId": 102, "source": "DECREASE", "status": "CONFIRMED",
                        "amount": 200, "shares": 100, "nav": 2, "fee": 0, "feeRate": 0,
                        "tradeDate": "2026-01-07T00:00:00Z",
                        "confirmTime": "2026-01-07T00:00:00Z",
                        "cancelTime": null,
                        "createdAt": "2026-01-07T00:00:00Z",
                        "relatedSourceId": null,
                        "investmentPlanKey": null
                      }]
                    }],
                    "investmentPlanBudget": {"monthlyBudget": 5000},
                    "investmentPlans": [{
                      "key": "plan-1",
                      "portfolioFundKey": "pf-1",
                      "fundCode": "%2$s",
                      "enabled": true,
                      "amount": 1000,
                      "frequency": "MONTHLY",
                      "dayOfWeek": null,
                      "dayOfMonth": 5,
                      "amountStrategy": "FIXED",
                      "referenceIndexCode": null,
                      "movingAverageDays": null,
                      "status": "EFFECTIVE",
                      "createdAt": "2026-01-01T00:00:00Z",
                      "executions": [{
                        "businessDate": "2026-01-05T00:00:00Z",
                        "amountStrategy": "FIXED",
                        "ruleVersion": "v1",
                        "result": "EXECUTED",
                        "reasonCode": "FIXED_AMOUNT",
                        "reason": "固定金额",
                        "baseAmount": 1000,
                        "actualAmount": 1000,
                        "deductionRate": 0,
                        "dataDate": null,
                        "referenceIndexCode": null,
                        "movingAverageDays": null,
                        "primaryMetric": null,
                        "secondaryMetric": null
                      }]
                    }],
                    "alertRules": [{
                      "key": "rule-1",
                      "scope": "FUND",
                      "portfolioFundKey": "pf-1",
                      "fundCode": "%2$s",
                      "kind": "CONDITION",
                      "conditions": "{\\"match\\":\\"ALL\\",\\"conditions\\":[]}",
                      "parameters": null,
                      "enabled": true,
                      "createdAt": "2026-01-01T00:00:00Z",
                      "legacyRuleType": null,
                      "legacyThreshold": null
                    }],
                    "alertSuggestionStates": [{
                      "alertRuleKey": "rule-1",
                      "portfolioFundKey": "pf-1",
                      "phase": "OBSERVING",
                      "cycleStartedAt": null,
                      "cyclePeakNav": null,
                      "cooldownStartedAt": null
                    }],
                    "alertNotifications": [{
                      "alertRuleKey": "rule-1",
                      "legacyTriggerType": null,
                      "legacyThreshold": null,
                      "conditionsSnapshot": null,
                      "tradingDate": "2026-01-02T00:00:00Z",
                      "status": "SENT",
                      "recipientEmail": null,
                      "fundCount": 1,
                      "triggerSummary": "测试提醒",
                      "failureReason": null,
                      "sentAt": "2026-01-02T00:00:00Z"
                    }]
                  }]
                }
                """.formatted(username, fundCode);
    }
}

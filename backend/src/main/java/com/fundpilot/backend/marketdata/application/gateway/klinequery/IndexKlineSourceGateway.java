package com.fundpilot.backend.marketdata.application.gateway.klinequery;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface IndexKlineSourceGateway {
    List<Bar> fetch(String secid, String period, String limit);

    /**
     * 拉取目标交易日的最新单日 K 线（用于盘中或收盘落库前动态拼接当天 K 线）。
     * 拉取失败或当日尚无有效数据时返回 empty，由调用方静默降级为历史缓存。
     */
    default Optional<Bar> fetchTodayBar(String secid, Instant tradeDate) {
        return Optional.empty();
    }

    record Bar(Instant tradeDate, BigDecimal open, BigDecimal high, BigDecimal low,
               BigDecimal close, long volume) {}
}

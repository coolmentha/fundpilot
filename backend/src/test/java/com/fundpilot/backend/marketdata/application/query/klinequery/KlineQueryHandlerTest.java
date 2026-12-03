package com.fundpilot.backend.marketdata.application.query.klinequery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fundpilot.backend.marketdata.application.command.indexkline.IndexKlineCommandHandler;
import com.fundpilot.backend.marketdata.application.gateway.klinequery.IndexKlineSourceGateway;
import com.fundpilot.backend.marketdata.application.gateway.portfoliofund.OwnedFundProductGateway;
import com.fundpilot.backend.marketdata.application.query.indexkline.IndexKlineQueryHandler;
import com.fundpilot.backend.marketdata.application.query.navhistory.NavHistoryQueryHandler;
import com.fundpilot.backend.marketdata.application.query.tradingcalendar.TradingCalendarQueryHandler;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class KlineQueryHandlerTest {
    private static final Clock DEFAULT_CLOCK = Clock.fixed(Instant.parse("2026-06-25T06:00:00Z"), ZoneOffset.UTC);

    @Test
    void 按组合基金查询使用组合基金所有权() {
        var products = mock(OwnedFundProductGateway.class);
        var cached = mock(IndexKlineQueryHandler.class);
        var handler = new KlineQueryHandler(products, cached, mock(IndexKlineSourceGateway.class),
                mock(NavHistoryQueryHandler.class), mock(IndexKlineCommandHandler.class),
                mock(TradingCalendarQueryHandler.class), DEFAULT_CLOCK);
        when(products.findOwnedByPortfolioFundId(9L)).thenReturn(Optional.of(
                new OwnedFundProductGateway.Product(11L, "510300", "000300.SH",
                        OwnedFundProductGateway.ProductType.INDEX)));
        when(cached.findAll("000300.SH")).thenReturn(List.of(bar("2026-06-22", "100", "105", "99", "103", 1000L)));

        var result = handler.getKlineForPortfolioFund(9L, "daily");

        assertThat(result.bars()).singleElement().extracting(KlineQueryHandler.Bar::close)
                .isEqualTo(new BigDecimal("103"));
    }

    @Test
    void weekly_聚合本地日K缓存() {
        var products = mock(OwnedFundProductGateway.class);
        var cached = mock(IndexKlineQueryHandler.class);
        var handler = new KlineQueryHandler(products, cached, mock(IndexKlineSourceGateway.class),
                mock(NavHistoryQueryHandler.class), mock(IndexKlineCommandHandler.class),
                mock(TradingCalendarQueryHandler.class), DEFAULT_CLOCK);
        when(products.findOwnedByPortfolioFundId(9L)).thenReturn(Optional.of(new OwnedFundProductGateway.Product(11L, "510300", "000300.SH",
                OwnedFundProductGateway.ProductType.INDEX)));
        when(cached.findAll("000300.SH")).thenReturn(List.of(
                bar("2026-06-22", "100", "105", "99", "103", 1000L),
                bar("2026-06-23", "103", "106", "102", "104", 1200L),
                bar("2026-06-24", "104", "107", "103", "106", 900L)));

        var result = handler.getKlineForPortfolioFund(9L, "weekly");

        assertThat(result.chartType()).isEqualTo("kline");
        assertThat(result.bars()).singleElement().satisfies(value -> {
            assertThat(value.open()).isEqualByComparingTo("100");
            assertThat(value.high()).isEqualByComparingTo("107");
            assertThat(value.low()).isEqualByComparingTo("99");
            assertThat(value.close()).isEqualByComparingTo("106");
            assertThat(value.volume()).isEqualTo(3100L);
        });
    }

    @Test
    void 日K缓存过浅时回拉更深历史并入库() {
        var products = mock(OwnedFundProductGateway.class);
        var cached = mock(IndexKlineQueryHandler.class);
        var source = mock(IndexKlineSourceGateway.class);
        var klineCommands = mock(IndexKlineCommandHandler.class);
        var handler = new KlineQueryHandler(products, cached, source,
                mock(NavHistoryQueryHandler.class), klineCommands,
                mock(TradingCalendarQueryHandler.class), DEFAULT_CLOCK);
        when(products.findOwnedByPortfolioFundId(9L)).thenReturn(Optional.of(new OwnedFundProductGateway.Product(11L, "008888",
                "980017.SZ", OwnedFundProductGateway.ProductType.ETF)));
        when(cached.findAll("980017.SZ")).thenReturn(
                List.of(bar("2025-01-22", "100", "105", "99", "103", 1000L)),
                List.of(bar("2020-01-02", "100", "105", "99", "103", 1000L),
                        bar("2025-01-22", "100", "105", "99", "103", 1000L)));
        when(source.fetch(eq("0.980017"), eq("101"), eq("1200"))).thenReturn(List.of(
                new IndexKlineSourceGateway.Bar(Instant.parse("2020-01-02T00:00:00Z"), new BigDecimal("100"),
                        new BigDecimal("105"), new BigDecimal("99"), new BigDecimal("103"), 1000L),
                new IndexKlineSourceGateway.Bar(Instant.parse("2025-01-22T00:00:00Z"), new BigDecimal("100"),
                        new BigDecimal("105"), new BigDecimal("99"), new BigDecimal("103"), 1000L)));

        var result = handler.getKlineForPortfolioFund(9L, "monthly");

        verify(klineCommands).upsert(eq("980017.SZ"), anyList());
        assertThat(result.bars()).hasSize(2);
    }

    @Test
    void 回补拉取失败时降级沿用现有缓存且不写库() {
        var products = mock(OwnedFundProductGateway.class);
        var cached = mock(IndexKlineQueryHandler.class);
        var source = mock(IndexKlineSourceGateway.class);
        var klineCommands = mock(IndexKlineCommandHandler.class);
        var handler = new KlineQueryHandler(products, cached, source,
                mock(NavHistoryQueryHandler.class), klineCommands,
                mock(TradingCalendarQueryHandler.class), DEFAULT_CLOCK);
        when(products.findOwnedByPortfolioFundId(9L)).thenReturn(Optional.of(new OwnedFundProductGateway.Product(11L, "008888",
                "980017.SZ", OwnedFundProductGateway.ProductType.ETF)));
        when(cached.findAll("980017.SZ")).thenReturn(
                List.of(bar("2025-01-22", "100", "105", "99", "103", 1000L)),
                List.of(bar("2025-01-22", "100", "105", "99", "103", 1000L)));
        // 回补拉取失败：不写库、不抛出，降级沿用现有缓存
        when(source.fetch(eq("0.980017"), eq("101"), eq("1200"))).thenThrow(new RuntimeException("remote down"));

        var result = handler.getKlineForPortfolioFund(9L, "monthly");

        verify(klineCommands, never()).upsert(anyString(), anyList());
        assertThat(result.bars()).hasSize(1);
    }

    @Test
    void 交易日开盘后缓存缺当天时动态拼接当日实时K线且不落库() {
        var products = mock(OwnedFundProductGateway.class);
        var cached = mock(IndexKlineQueryHandler.class);
        var source = mock(IndexKlineSourceGateway.class);
        var klineCommands = mock(IndexKlineCommandHandler.class);
        var calendar = mock(TradingCalendarQueryHandler.class);
        // 北京时间 2026-06-25 14:00（UTC 06:00），交易日盘中
        var handler = new KlineQueryHandler(products, cached, source,
                mock(NavHistoryQueryHandler.class), klineCommands, calendar, DEFAULT_CLOCK);
        when(products.findOwnedByPortfolioFundId(9L)).thenReturn(Optional.of(
                new OwnedFundProductGateway.Product(11L, "510300", "000300.SH",
                        OwnedFundProductGateway.ProductType.INDEX)));
        when(cached.findAll("000300.SH")).thenReturn(List.of(
                bar("2026-06-23", "100", "105", "99", "103", 1000L),
                bar("2026-06-24", "103", "106", "102", "105", 1200L)));
        Instant today = Instant.parse("2026-06-25T00:00:00Z");
        when(calendar.isTradingDay(today)).thenReturn(true);
        when(source.fetchTodayBar("1.000300", today)).thenReturn(Optional.of(
                new IndexKlineSourceGateway.Bar(today, new BigDecimal("105"), new BigDecimal("110"),
                        new BigDecimal("104"), new BigDecimal("109"), 1500L)));

        var daily = handler.getKlineForPortfolioFund(9L, "daily");
        var weekly = handler.getKlineForPortfolioFund(9L, "weekly");

        assertThat(daily.bars()).hasSize(3);
        assertThat(daily.bars().getLast().date()).isEqualTo(today);
        assertThat(daily.bars().getLast().close()).isEqualByComparingTo("109");
        assertThat(weekly.bars()).singleElement().satisfies(bar -> {
            assertThat(bar.date()).isEqualTo(today);
            assertThat(bar.high()).isEqualByComparingTo("110");
            assertThat(bar.close()).isEqualByComparingTo("109");
            assertThat(bar.volume()).isEqualTo(3700L);
        });
        verify(klineCommands, never()).upsert(anyString(), anyList());
    }

    @Test
    void 盘前不尝试拉取当日K线() {
        var products = mock(OwnedFundProductGateway.class);
        var cached = mock(IndexKlineQueryHandler.class);
        var source = mock(IndexKlineSourceGateway.class);
        var calendar = mock(TradingCalendarQueryHandler.class);
        // 北京时间 2026-06-25 09:00（UTC 01:00），尚未开盘
        Clock preOpen = Clock.fixed(Instant.parse("2026-06-25T01:00:00Z"), ZoneOffset.UTC);
        var handler = new KlineQueryHandler(products, cached, source,
                mock(NavHistoryQueryHandler.class), mock(IndexKlineCommandHandler.class), calendar, preOpen);
        when(products.findOwnedByPortfolioFundId(9L)).thenReturn(Optional.of(
                new OwnedFundProductGateway.Product(11L, "510300", "000300.SH",
                        OwnedFundProductGateway.ProductType.INDEX)));
        when(cached.findAll("000300.SH")).thenReturn(List.of(bar("2026-06-24", "103", "106", "102", "105", 1200L)));

        var result = handler.getKlineForPortfolioFund(9L, "daily");

        assertThat(result.bars()).hasSize(1);
        verify(source, never()).fetchTodayBar(anyString(), eq(Instant.parse("2026-06-25T00:00:00Z")));
    }

    private static IndexKlineQueryHandler.Bar bar(String date, String open, String high, String low,
                                                   String close, long volume) {
        return new IndexKlineQueryHandler.Bar(Instant.parse(date + "T00:00:00Z"), new BigDecimal(open),
                new BigDecimal(high), new BigDecimal(low), new BigDecimal(close), volume);
    }
}

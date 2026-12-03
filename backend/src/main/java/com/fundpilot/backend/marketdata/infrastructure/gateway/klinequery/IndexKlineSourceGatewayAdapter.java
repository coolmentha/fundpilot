package com.fundpilot.backend.marketdata.infrastructure.remote.marketfeed;

import com.fundpilot.backend.marketdata.application.gateway.klinequery.IndexKlineSourceGateway;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Component
@RequiredArgsConstructor
class IndexKlineSourceGatewayAdapter implements IndexKlineSourceGateway {
    private static final Duration TODAY_BAR_CACHE_TTL = Duration.ofSeconds(30);

    private final IndexKlineSource source;
    private final EastmoneyPush2Client push2Client;
    private final ThsMarketDataSource thsMarketDataSource;
    private final TencentIndexMarketDataSource tencentIndexMarketDataSource;
    private final Clock clock;

    private final Map<String, CachedBar> todayBarCache = new ConcurrentHashMap<>();

    @Override
    public List<Bar> fetch(String secid, String period, String limit) {
        return source.fetchIndexKlineWithPeriod(secid, period, limit).bars().stream().map(bar ->
                new Bar(bar.date(), bar.open(), bar.high(), bar.low(), bar.close(), bar.volume())).toList();
    }

    @Override
    public Optional<Bar> fetchTodayBar(String secid, Instant tradeDate) {
        Instant now = clock.instant();
        CachedBar cached = todayBarCache.get(secid);
        if (cached != null && cached.tradeDate().equals(tradeDate)
                && cached.fetchedAt().plus(TODAY_BAR_CACHE_TTL).isAfter(now)) {
            return Optional.ofNullable(cached.bar());
        }
        Bar fetched = fetchFromPush2(secid, tradeDate)
                .or(() -> fetchFromKlineSource("ths", secid, tradeDate,
                        () -> thsMarketDataSource.fetchIndexKline(secid, "10")))
                .or(() -> fetchFromKlineSource("tencent", secid, tradeDate,
                        () -> tencentIndexMarketDataSource.fetchIndexKline(secid, "10")))
                .orElse(null);
        todayBarCache.put(secid, new CachedBar(tradeDate, fetched, now));
        return Optional.ofNullable(fetched);
    }

    private Optional<Bar> fetchFromPush2(String secid, Instant tradeDate) {
        try {
            IndexKline.Bar bar = EastmoneyJsParser.parseIndexRealtimeBar(push2Client.fetchIndexRealtimeBarRaw(secid));
            if (bar != null && tradeDate.equals(bar.date())) {
                return Optional.of(toGatewayBar(bar));
            }
        } catch (RuntimeException ex) {
            log.debug("东方财富 push2 当日 K 线拉取失败 secid={}", secid, ex);
        }
        return Optional.empty();
    }

    private Optional<Bar> fetchFromKlineSource(String name, String secid, Instant tradeDate,
                                               java.util.function.Supplier<IndexKline> supplier) {
        try {
            IndexKline kline = supplier.get();
            if (kline == null || kline.bars() == null || kline.bars().isEmpty()) {
                return Optional.empty();
            }
            IndexKline.Bar last = kline.bars().getLast();
            if (tradeDate.equals(last.date())) {
                return Optional.of(toGatewayBar(last));
            }
        } catch (UnsupportedOperationException ignored) {
            // 该源不支持此市场（如腾讯不支持 CSI 指数），静默跳过
        } catch (RuntimeException ex) {
            log.debug("备用源[{}]当日 K 线拉取失败 secid={}", name, secid, ex);
        }
        return Optional.empty();
    }

    private static Bar toGatewayBar(IndexKline.Bar bar) {
        return new Bar(bar.date(), bar.open(), bar.high(), bar.low(), bar.close(), bar.volume());
    }

    private record CachedBar(Instant tradeDate, Bar bar, Instant fetchedAt) {}
}

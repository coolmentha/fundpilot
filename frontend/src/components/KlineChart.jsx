import {useContext, useEffect, useMemo, useRef, useState} from 'react';
import {Empty, Segmented} from 'antd';
import {date as formatDate, money} from '../constants.js';
import {useFundKline, useFundTransactions} from '../api/hooks.js';
import {ThemeModeContext} from '../themeMode.js';
import QueryErrorState from './QueryErrorState.jsx';
import {disposeChart, initChart, observeChartResize} from './chartUtils.js';
import {calculateMacd, getChartColors, LINE_COLORS, MA_PERIODS, MACD_MIN_BARS, movingAverage} from './chartMath.js';

const KLINE_MAX_BARS = {daily: 120, weekly: 104, monthly: 60};
const PERIOD_LABELS = {daily: '日线', weekly: '周线', monthly: '月线'};
const TRADE_DIRECTION = {INCREASE: 'buy', INVEST: 'buy', DECREASE: 'sell'};

function finiteOr(value, fallback) {
    const number = Number(value);
    return Number.isFinite(number) ? number : fallback;
}

function toKlineData(bar) {
    const close = Number(bar.close);
    return {
        date: bar.date,
        open: finiteOr(bar.open, close),
        high: finiteOr(bar.high, close),
        low: finiteOr(bar.low, close),
        close,
        volume: finiteOr(bar.volume, 0),
    };
}

/** 北京自然日(YYYY-MM-DD)，与后端 tradeDate / K 线日期标签同一口径。 */
function tradeDay(value) {
    const day = formatDate(value);
    return day === '-' ? null : day;
}

/** 周 K 按周一、月 K 按月聚合，与后端 aggregate 的分组键保持一致。 */
function tradeBucket(day, period) {
    if (period === 'weekly') {
        const [year, month, date] = day.split('-').map(Number);
        const utc = new Date(Date.UTC(year, month - 1, date));
        utc.setUTCDate(utc.getUTCDate() - ((utc.getUTCDay() + 6) % 7));
        return utc.toISOString().slice(0, 10);
    }
    if (period === 'monthly') return day.slice(0, 7);
    return day;
}

/**
 * 已确认的真实买卖按 K 线周期聚合：日线精确到天，周/月线归入同一周一/月的 K 线。
 * 返回 Map<bar.date, {buyCount, buyAmount, sellCount, sellAmount}>。
 */
function buildTradeMarks(bars, transactions, period) {
    const marks = new Map();
    if (!bars.length) return marks;
    const trades = (transactions || []).filter(
        (transaction) => transaction.status === 'CONFIRMED' && TRADE_DIRECTION[transaction.source],
    );
    if (!trades.length) return marks;
    const barDateByBucket = new Map();
    for (const bar of bars) {
        const day = tradeDay(bar.date);
        if (day) barDateByBucket.set(tradeBucket(day, period), bar.date);
    }
    for (const transaction of trades) {
        const day = tradeDay(transaction.tradeDate);
        if (!day) continue;
        const barDate = barDateByBucket.get(tradeBucket(day, period));
        if (!barDate) continue;
        const aggregate = marks.get(barDate) || {buyCount: 0, buyAmount: 0, sellCount: 0, sellAmount: 0};
        const amount = Number(transaction.amount) || 0;
        if (TRADE_DIRECTION[transaction.source] === 'buy') {
            aggregate.buyCount += 1;
            aggregate.buyAmount += amount;
        } else {
            aggregate.sellCount += 1;
            aggregate.sellAmount += amount;
        }
        marks.set(barDate, aggregate);
    }
    return marks;
}

function tradeBadge(bar, aggregate, colors) {
    const items = [];
    if (aggregate.buyCount > 0) {
        items.push({
            coord: [bar.date, bar.low],
            symbol: 'roundRect',
            symbolSize: aggregate.buyCount > 9 ? [28, 18] : [18, 18],
            symbolOffset: [0, 13],
            itemStyle: {color: colors.up, borderColor: '#FFFFFF', borderWidth: 1},
            label: {
                show: true, position: 'inside', color: '#FFFFFF', fontSize: 10, fontWeight: 600,
                formatter: aggregate.buyCount > 1 ? `B${aggregate.buyCount}` : 'B',
            },
            silent: true,
        });
    }
    if (aggregate.sellCount > 0) {
        items.push({
            coord: [bar.date, bar.high],
            symbol: 'roundRect',
            symbolSize: aggregate.sellCount > 9 ? [28, 18] : [18, 18],
            symbolOffset: [0, -13],
            itemStyle: {color: colors.down, borderColor: '#FFFFFF', borderWidth: 1},
            label: {
                show: true, position: 'inside', color: '#FFFFFF', fontSize: 10, fontWeight: 600,
                formatter: aggregate.sellCount > 1 ? `S${aggregate.sellCount}` : 'S',
            },
            silent: true,
        });
    }
    return items;
}

function tradeMarkPointData(bars, tradeMarks, colors) {
    const items = [];
    for (const bar of bars) {
        const aggregate = tradeMarks.get(bar.date);
        if (aggregate) items.push(...tradeBadge(bar, aggregate, colors));
    }
    return items;
}

function priceText(value) {
    if (!Number.isFinite(value)) return '-';
    return Math.abs(value) >= 100 ? value.toFixed(2) : value.toFixed(4);
}

function signedPriceText(value) {
    if (!Number.isFinite(value)) return '-';
    const abs = Math.abs(value);
    const formatted = abs >= 100 ? value.toFixed(2) : value.toFixed(4);
    return value > 0 ? `+${formatted}` : formatted;
}

function signedPctText(value) {
    if (!Number.isFinite(value)) return '-';
    const formatted = `${(value * 100).toFixed(2)}%`;
    return value > 0 ? `+${formatted}` : formatted;
}

function compactVolumeText(value) {
    if (!Number.isFinite(value)) return '-';
    const abs = Math.abs(value);
    if (abs >= 1e8) return `${(value / 1e8).toFixed(2)}亿`;
    if (abs >= 1e4) return `${(value / 1e4).toFixed(2)}万`;
    return Math.round(value).toLocaleString('zh-CN');
}

function slashDate(value) {
    const text = formatDate(value);
    return text === '-' ? '-' : text.replaceAll('-', '/');
}

function directionColor(value, colors) {
    if (!Number.isFinite(value) || value === 0) return colors.strongText;
    return value > 0 ? colors.up : colors.down;
}

function dateAxis(dates, colors, gridIndex = 0, showLabel = true) {
    const interval = Math.max(0, Math.ceil(dates.length / 6) - 1);
    return {
        type: 'category',
        gridIndex,
        data: dates,
        boundaryGap: true,
        axisLine: {lineStyle: {color: colors.border}},
        axisTick: {lineStyle: {color: colors.border}, alignWithLabel: true},
        axisPointer: {
            label: {
                show: gridIndex === 0,
                backgroundColor: colors.primary,
                color: '#FFFFFF',
                formatter: ({value}) => slashDate(value),
            },
        },
        axisLabel: {
            show: showLabel,
            color: colors.text,
            interval,
            formatter: (value) => formatDate(value),
        },
    };
}

function valueAxis(colors, gridIndex = 0, extra = {}) {
    return {
        type: 'value',
        gridIndex,
        scale: true,
        axisLine: {show: true, lineStyle: {color: colors.border}},
        axisTick: {lineStyle: {color: colors.border}},
        axisPointer: {
            label: {
                backgroundColor: colors.primary,
                color: '#FFFFFF',
                formatter: ({value}) => (gridIndex === 1 && extra.isVolume ? compactVolumeText(Number(value)) : priceText(Number(value))),
            },
        },
        axisLabel: {color: colors.text, formatter: (value) => priceText(Number(value))},
        splitLine: {lineStyle: {color: colors.grid}},
        ...extra,
    };
}

function computeBarMetrics(bars, index) {
    if (!bars.length) return null;
    const clamped = Math.max(0, Math.min(index, bars.length - 1));
    const bar = bars[clamped];
    const prev = clamped > 0 ? bars[clamped - 1] : null;
    const latest = bars[bars.length - 1];
    const changeAmount = prev ? bar.close - prev.close : bar.close - bar.open;
    const baseForDay = prev && prev.close > 0 ? prev.close : (bar.open > 0 ? bar.open : null);
    const changePct = baseForDay ? (bar.close - baseForDay) / baseForDay : null;
    const changeToNowPct = bar.close > 0 ? (latest.close - bar.close) / bar.close : null;
    const cyclesToNow = bars.length - clamped;
    return {
        index: clamped,
        bar,
        changeAmount,
        changePct,
        changeToNowPct,
        cyclesToNow,
    };
}

function buildNavOption(bars, colors, tradeMarks) {
    const dates = bars.map((bar) => bar.date);
    return {
        animation: false,
        grid: {left: 8, right: 56, top: 16, bottom: 28, containLabel: true},
        tooltip: {
            trigger: 'axis',
            axisPointer: {type: 'cross'},
            showContent: false,
        },
        xAxis: dateAxis(dates, colors),
        yAxis: valueAxis(colors),
        dataZoom: [{type: 'inside', xAxisIndex: [0], filterMode: 'none'}],
        series: [{
            name: '净值',
            type: 'line',
            data: bars.map((bar) => bar.close),
            showSymbol: false,
            lineStyle: {color: colors.primary, width: 2},
            areaStyle: {color: colors.area},
            markPoint: {silent: true, data: tradeMarkPointData(bars, tradeMarks, colors)},
        }],
    };
}

function buildKlineOption(bars, period, maSelected, sub, colors, maSeriesMap, macd, tradeMarks) {
    const dataOffset = Math.max(0, bars.length - (KLINE_MAX_BARS[period] || KLINE_MAX_BARS.daily));
    const visibleBars = bars.slice(dataOffset);
    const dates = visibleBars.map((bar) => bar.date);
    const periods = [...maSelected].sort((a, b) => a - b);
    const showSub = sub !== 'NONE';
    const macdInsufficient = sub === 'MACD' && bars.length < MACD_MIN_BARS;
    const grids = showSub
        ? [
            {left: 8, right: 56, top: 16, bottom: '29%', containLabel: true},
            {left: 8, right: 56, top: '76%', height: '18%', containLabel: true},
        ]
        : [{left: 8, right: 56, top: 16, bottom: 28, containLabel: true}];
    const xAxes = [dateAxis(dates, colors, 0, !showSub)];
    const yAxes = [valueAxis(colors)];
    if (showSub) {
        xAxes.push(dateAxis(dates, colors, 1));
        yAxes.push(sub === 'VOL'
            ? valueAxis(colors, 1, {
                min: 0,
                isVolume: true,
                axisLabel: {color: colors.text, formatter: compactVolumeText},
            })
            : valueAxis(colors, 1, {
                axisLabel: {color: colors.text, formatter: (value) => Number(value).toFixed(2)},
            }));
    }
    const series = [{
        name: 'K线',
        type: 'candlestick',
        large: false,
        data: visibleBars.map((bar) => [bar.open, bar.close, bar.low, bar.high]),
        itemStyle: {
            color: 'transparent',
            color0: colors.down,
            borderColor: colors.up,
            borderColor0: colors.down,
            borderWidth: 1.2,
        },
        markPoint: {
            symbol: 'circle',
            symbolSize: 4,
            silent: true,
            itemStyle: {color: colors.text},
            label: {
                color: colors.strongText,
                fontSize: 11,
                distance: 4,
                formatter: ({value}) => priceText(Number(value)),
            },
            data: [
                {type: 'max', valueDim: 'highest', label: {position: 'top'}},
                {type: 'min', valueDim: 'lowest', label: {position: 'bottom'}},
                ...tradeMarkPointData(visibleBars, tradeMarks, colors),
            ],
        },
    }];
    for (const maPeriod of periods) {
        series.push({
            name: `MA${maPeriod}`,
            type: 'line',
            data: (maSeriesMap.get(maPeriod) || []).slice(dataOffset),
            showSymbol: false,
            connectNulls: false,
            lineStyle: {color: LINE_COLORS[MA_PERIODS.indexOf(maPeriod) % LINE_COLORS.length], width: 1},
            xAxisIndex: 0,
            yAxisIndex: 0,
        });
    }
    if (sub === 'VOL') {
        series.push({
            name: 'VOL',
            type: 'bar',
            xAxisIndex: 1,
            yAxisIndex: 1,
            data: visibleBars.map((bar) => ({
                value: bar.volume,
                itemStyle: {
                    color: bar.close >= bar.open ? 'transparent' : colors.down,
                    borderColor: bar.close >= bar.open ? colors.up : colors.down,
                    borderWidth: 1,
                },
            })),
        });
    }
    if (sub === 'MACD' && !macdInsufficient) {
        series.push(
            {
                name: 'MACD',
                type: 'bar',
                xAxisIndex: 1,
                yAxisIndex: 1,
                barWidth: 2,
                data: macd.histogram.slice(dataOffset).map((value) => ({
                    value,
                    itemStyle: {color: Number(value) >= 0 ? colors.up : colors.down},
                })),
            },
            {name: 'DIF', type: 'line', xAxisIndex: 1, yAxisIndex: 1, data: macd.dif.slice(dataOffset), showSymbol: false, lineStyle: {color: '#F59E0B', width: 1}},
            {name: 'DEA', type: 'line', xAxisIndex: 1, yAxisIndex: 1, data: macd.dea.slice(dataOffset), showSymbol: false, lineStyle: {color: '#3B82F6', width: 1}},
        );
    }
    return {
        animation: false,
        grid: grids,
        graphic: macdInsufficient ? [{
            type: 'text',
            left: 'center',
            top: '83%',
            style: {text: `K线不足 ${MACD_MIN_BARS} 根，无法计算 MACD`, fill: colors.text, fontSize: 12},
        }] : [],
        tooltip: {
            trigger: 'axis',
            axisPointer: {type: 'cross'},
            showContent: false,
        },
        axisPointer: {link: [{xAxisIndex: 'all'}]},
        xAxis: xAxes,
        yAxis: yAxes,
        dataZoom: [{
            type: 'inside',
            xAxisIndex: showSub ? [0, 1] : [0],
            filterMode: 'none',
            startValue: 0,
            endValue: dates.length - 1,
        }],
        series,
    };
}

export default function KlineChart({portfolioFundId, fundSubType}) {
    const [period, setPeriod] = useState('daily');
    const [maSelected, setMaSelected] = useState(() => new Set([5, 10, 20, 30]));
    const [sub, setSub] = useState('VOL');
    const [hoverState, setHoverState] = useState({key: null, index: null});
    const {themeMode} = useContext(ThemeModeContext);
    const containerRef = useRef(null);
    const chartRef = useRef(null);
    const {data: kline, isLoading, isError, refetch} = useFundKline(portfolioFundId, period);
    const {data: transactions} = useFundTransactions(portfolioFundId);
    const chartType = kline?.chartType;
    const isIndexLike = ['ETF', 'INDEX', 'INDEX_ENHANCED'].includes(fundSubType);
    const bars = useMemo(() => (kline?.bars || [])
        .filter((bar) => Number.isFinite(Number(bar.close)))
        .map(toKlineData), [kline]);
    const tradeMarks = useMemo(
        () => buildTradeMarks(bars, transactions, chartType === 'kline' ? period : 'daily'),
        [bars, transactions, chartType, period],
    );
    const hasData = !!chartType && bars.length > 0;
    const showToolbar = isIndexLike && chartType === 'kline' && hasData;
    const colors = useMemo(() => getChartColors(themeMode), [themeMode]);

    const hoverScopeKey = `${portfolioFundId ?? ''}:${period}:${chartType ?? ''}`;
    const hoverIndex = hoverState.key === hoverScopeKey ? hoverState.index : null;
    const dataOffset = useMemo(() => (
        chartType === 'kline' ? Math.max(0, bars.length - (KLINE_MAX_BARS[period] || KLINE_MAX_BARS.daily)) : 0
    ), [bars.length, chartType, period]);
    const dataOffsetRef = useRef(dataOffset);
    const hoverScopeKeyRef = useRef(hoverScopeKey);

    useEffect(() => {
        dataOffsetRef.current = dataOffset;
        hoverScopeKeyRef.current = hoverScopeKey;
    }, [dataOffset, hoverScopeKey]);

    const closes = useMemo(() => bars.map((bar) => bar.close), [bars]);
    const sortedMaPeriods = useMemo(() => [...maSelected].sort((a, b) => a - b), [maSelected]);
    const maSeriesMap = useMemo(() => {
        const map = new Map();
        for (const maPeriod of sortedMaPeriods) {
            map.set(maPeriod, movingAverage(closes, maPeriod));
        }
        return map;
    }, [closes, sortedMaPeriods]);
    const macd = useMemo(() => calculateMacd(closes), [closes]);

    useEffect(() => {
        if (!containerRef.current || !chartType) return undefined;
        const chart = initChart(containerRef.current);
        chartRef.current = chart;
        const handleAxisPointer = (event) => {
            const axisInfo = event?.axesInfo?.find((info) => info.axisDim === 'x' && Number.isInteger(info.value));
            if (axisInfo) {
                setHoverState({key: hoverScopeKeyRef.current, index: axisInfo.value + dataOffsetRef.current});
            }
        };
        const handleGlobalOut = () => setHoverState({key: hoverScopeKeyRef.current, index: null});
        chart.on?.('updateAxisPointer', handleAxisPointer);
        chart.on?.('globalout', handleGlobalOut);
        const stopResize = observeChartResize(containerRef.current, chart);
        return () => {
            chart.off?.('updateAxisPointer', handleAxisPointer);
            chart.off?.('globalout', handleGlobalOut);
            stopResize();
            disposeChart(chart);
            if (chartRef.current === chart) chartRef.current = null;
        };
    }, [chartType]);

    useEffect(() => {
        const chart = chartRef.current;
        if (!chart) return;
        if (!kline || bars.length === 0) {
            chart.clear();
            return;
        }
        const option = chartType === 'nav'
            ? buildNavOption(bars, colors, tradeMarks)
            : buildKlineOption(bars, period, maSelected, sub, colors, maSeriesMap, macd, tradeMarks);
        chart.setOption(option, {notMerge: true});
        chart.resize();
    }, [bars, chartType, colors, kline, maSelected, maSeriesMap, macd, period, sub, tradeMarks]);

    const height = chartType === 'kline' ? (sub === 'NONE' ? 420 : 520) : 360;
    const activeIndex = hoverIndex !== null && hoverIndex < bars.length ? hoverIndex : bars.length - 1;
    const activeMetrics = useMemo(() => computeBarMetrics(bars, activeIndex), [bars, activeIndex]);
    const activeTrade = activeMetrics ? tradeMarks.get(activeMetrics.bar.date) : null;
    const isHovering = hoverIndex !== null && activeMetrics !== null;

    const toggleMa = (value) => {
        setMaSelected((previous) => {
            const next = new Set(previous);
            if (next.has(value)) next.delete(value);
            else next.add(value);
            return next;
        });
    };

    const dayColor = activeMetrics ? directionColor(activeMetrics.changePct, colors) : colors.strongText;
    const toNowColor = activeMetrics ? directionColor(activeMetrics.changeToNowPct, colors) : colors.strongText;

    return (
        <div className="kline-chart-wrap">
            {hasData && activeMetrics && (
                <div className="kline-quote-header">
                    <div className="kline-quote-main">
                        <span className="kline-quote-price" style={{color: dayColor}}>
                            {priceText(activeMetrics.bar.close)}
                        </span>
                        <span className="kline-quote-delta" style={{color: dayColor}}>
                            <span>{signedPriceText(activeMetrics.changeAmount)}</span>
                            <span>{signedPctText(activeMetrics.changePct)}</span>
                        </span>
                        {chartType === 'kline' && (
                            <div className="kline-quote-ohlcv">
                                <span><em className="muted">高</em> <strong style={{color: colors.up}}>{priceText(activeMetrics.bar.high)}</strong></span>
                                <span><em className="muted">开</em> <strong>{priceText(activeMetrics.bar.open)}</strong></span>
                                <span><em className="muted">量</em> <strong>{compactVolumeText(activeMetrics.bar.volume)}</strong></span>
                                <span><em className="muted">低</em> <strong style={{color: colors.down}}>{priceText(activeMetrics.bar.low)}</strong></span>
                                <span><em className="muted">日</em> <strong>{slashDate(activeMetrics.bar.date)}</strong></span>
                            </div>
                        )}
                    </div>
                    <div className="kline-range-strip" data-testid="kline-range-strip">
                        {isHovering ? (
                            <>
                                <span className="kline-range-date">{slashDate(activeMetrics.bar.date)}</span>
                                <span className="muted">至今涨幅</span>
                                <strong style={{color: toNowColor}}>{signedPctText(activeMetrics.changeToNowPct)}</strong>
                                <span className="muted">{activeMetrics.cyclesToNow}周期</span>
                            </>
                        ) : (
                            <span className="muted">
                                移动光标查看任意交易日至今涨跌幅（最新 {slashDate(activeMetrics.bar.date)}）
                            </span>
                        )}
                    </div>
                </div>
            )}
            {activeTrade && (
                <div className="kline-trade-readout" data-testid="kline-trade-readout">
                    {activeTrade.buyCount > 0 && (
                        <span style={{color: colors.up}}>
                            买入 {activeTrade.buyCount}笔 {money(activeTrade.buyAmount)}
                        </span>
                    )}
                    {activeTrade.sellCount > 0 && (
                        <span style={{color: colors.down}}>
                            卖出 {activeTrade.sellCount}笔 {money(activeTrade.sellAmount)}
                        </span>
                    )}
                </div>
            )}
            {showToolbar && (
                <div className="kline-toolbar">
                    <Segmented size="small" value={period} onChange={setPeriod}
                               options={[{label: '日K', value: 'daily'}, {label: '周K', value: 'weekly'}, {label: '月K', value: 'monthly'}]}/>
                    <span className="kline-ma-group">
                        <span className="muted" style={{fontSize: 12}}>MA</span>
                        {MA_PERIODS.map((value) => (
                            <span key={value}
                                  className={`kline-ma-tag${maSelected.has(value) ? ' active' : ''}`}
                                  style={maSelected.has(value) ? {color: LINE_COLORS[MA_PERIODS.indexOf(value) % LINE_COLORS.length]} : null}
                                  role="button"
                                  tabIndex={0}
                                  aria-pressed={maSelected.has(value)}
                                  aria-label={`MA${value} 均线${maSelected.has(value) ? '已显示' : '已隐藏'},点击切换`}
                                  onClick={() => toggleMa(value)}
                                  onKeyDown={(event) => {
                                      if (event.key === 'Enter' || event.key === ' ') {
                                          event.preventDefault();
                                          toggleMa(value);
                                      }
                                  }}>{value}</span>
                        ))}
                    </span>
                    <Segmented size="small" value={sub} onChange={setSub}
                               options={[{label: '成交量', value: 'VOL'}, {label: 'MACD', value: 'MACD'}, {label: '无', value: 'NONE'}]}/>
                    {kline?.benchmark && <span className="kline-benchmark muted">{kline.benchmark}</span>}
                </div>
            )}
            {chartType === 'kline' && hasData && activeMetrics && (
                <div className="kline-indicator-row" data-testid="kline-ma-readout">
                    <span className="kline-indicator-label muted">{PERIOD_LABELS[period] || '日线'}</span>
                    {sortedMaPeriods.map((maPeriod) => {
                        const color = LINE_COLORS[MA_PERIODS.indexOf(maPeriod) % LINE_COLORS.length];
                        const value = maSeriesMap.get(maPeriod)?.[activeMetrics.index];
                        return (
                            <span key={maPeriod} className="kline-indicator-item" style={{color}}>
                                M{maPeriod}:{priceText(value)}
                            </span>
                        );
                    })}
                </div>
            )}
            <div ref={containerRef} className="kline-container" style={{height}}/>
            {chartType === 'kline' && hasData && activeMetrics && sub !== 'NONE' && (
                <div className="kline-sub-readout" data-testid="kline-sub-readout">
                    {sub === 'VOL' ? (
                        <>
                            <span className="muted">成交量</span>
                            <span>{compactVolumeText(activeMetrics.bar.volume)}</span>
                        </>
                    ) : (
                        <>
                            <span className="muted">MACD(12,26,9)</span>
                            <span style={{color: directionColor(macd.histogram[activeMetrics.index], colors)}}>
                                MACD:{signedPriceText(macd.histogram[activeMetrics.index])}
                            </span>
                            <span style={{color: '#F59E0B'}}>DIF:{signedPriceText(macd.dif[activeMetrics.index])}</span>
                            <span style={{color: '#3B82F6'}}>DEA:{signedPriceText(macd.dea[activeMetrics.index])}</span>
                        </>
                    )}
                </div>
            )}
            {isLoading && !kline && <div className="kline-loading muted">加载中...</div>}
            {isError && <QueryErrorState onRetry={refetch} description="K 线数据加载失败"/>}
            {!isLoading && !isError && kline && bars.length === 0 && <Empty description="暂无 K 线数据"/>}
        </div>
    );
}

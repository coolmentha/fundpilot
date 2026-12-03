import React, {act} from 'react';
import {afterEach, describe, expect, it, vi} from 'vitest';
import {createRoot} from 'react-dom/client';

const {chart, listeners, useFundKline} = vi.hoisted(() => {
    const handlers = new Map();
    return {
        listeners: handlers,
        chart: {
            clear: vi.fn(),
            resize: vi.fn(),
            setOption: vi.fn(),
            on: vi.fn((event, fn) => handlers.set(event, fn)),
            off: vi.fn((event, fn) => {
                if (handlers.get(event) === fn) handlers.delete(event);
            }),
        },
        useFundKline: vi.fn(),
    };
});

vi.mock('./chartUtils.js', () => ({
    initChart: vi.fn(() => chart),
    disposeChart: vi.fn(),
    observeChartResize: vi.fn(() => vi.fn()),
}));
vi.mock('../api/hooks.js', () => ({useFundKline}));

globalThis.IS_REACT_ACT_ENVIRONMENT = true;
globalThis.React = React;
window.matchMedia = window.matchMedia || (() => ({matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn()}));

const {default: KlineChart} = await import('./KlineChart.jsx');
const {disposeChart} = await import('./chartUtils.js');

function makeKline(chartType = 'kline', length = 40) {
    return {
        chartType,
        benchmark: '沪深300',
        bars: Array.from({length}, (_, index) => {
            const close = 1 + index * 0.01;
            return {
                date: new Date(Date.UTC(2026, 0, index + 1)).toISOString(),
                open: close - 0.01,
                high: close + 0.02,
                low: close - 0.02,
                close,
                volume: 1000 + index,
            };
        }),
    };
}

describe('KlineChart', () => {
    let container;
    let root;

    afterEach(async () => {
        if (root) await act(async () => root.unmount());
        container?.remove();
        listeners.clear();
        vi.clearAllMocks();
    });

    it('保留 K 线、空心阳线样式、MA 和成交量/MACD 切换', async () => {
        useFundKline.mockReturnValue({data: makeKline(), isLoading: false, isError: false, refetch: vi.fn()});
        container = document.createElement('div');
        document.body.appendChild(container);
        root = createRoot(container);

        await act(async () => root.render(<KlineChart portfolioFundId={1} fundSubType="ETF"/>));
        const initialOption = chart.setOption.mock.lastCall[0];
        const candle = initialOption.series.find((series) => series.type === 'candlestick');
        expect(candle.large).toBe(false);
        expect(candle.data[0]).toEqual([0.99, 1, 0.98, 1.02]);
        expect(candle.itemStyle.color).toBe('transparent');
        expect(candle.markPoint.data).toHaveLength(2);
        expect(initialOption.series.find((series) => series.name === 'MA5').data.slice(0, 4))
            .toEqual([null, null, null, null]);
        expect(initialOption.series.some((series) => series.name === 'VOL')).toBe(true);
        expect(initialOption.dataZoom[0]).toMatchObject({startValue: 0, endValue: 39});
        expect(container.querySelector('[data-testid="kline-ma-readout"]').textContent).toContain('M5:');

        const macd = [...container.querySelectorAll('.ant-segmented-item')]
            .find((item) => item.textContent.includes('MACD'));
        await act(async () => macd.click());
        const macdOption = chart.setOption.mock.lastCall[0];
        expect(macdOption.series.some((series) => series.name === 'DIF')).toBe(true);
        expect(macdOption.series.some((series) => series.name === 'DEA')).toBe(true);
        expect(macdOption.series.some((series) => series.name === 'VOL')).toBe(false);
        expect(container.querySelector('[data-testid="kline-sub-readout"]').textContent).toContain('MACD(12,26,9)');

        const ma2 = [...container.querySelectorAll('.kline-ma-tag')].find((item) => item.textContent === '2');
        await act(async () => ma2.click());
        expect(chart.setOption.mock.lastCall[0].series.some((series) => series.name === 'MA2')).toBe(true);
    });

    it('十字光标悬停某一天时在顶部展示至今涨幅与周期数，移出后恢复默认', async () => {
        useFundKline.mockReturnValue({data: makeKline('kline', 10), isLoading: false, isError: false, refetch: vi.fn()});
        container = document.createElement('div');
        document.body.appendChild(container);
        root = createRoot(container);

        await act(async () => root.render(<KlineChart portfolioFundId={1} fundSubType="ETF"/>));
        const strip = container.querySelector('[data-testid="kline-range-strip"]');
        expect(strip.textContent).toContain('移动光标查看任意交易日至今涨跌幅');

        // 悬停到第 3 根（index=2，close=1.02，最新 index=9，close=1.09，至今涨幅=(1.09-1.02)/1.02=+6.86%，8周期）
        await act(async () => {
            listeners.get('updateAxisPointer')?.({axesInfo: [{axisDim: 'x', value: 2}]});
        });
        expect(strip.textContent).toContain('2026/01/03');
        expect(strip.textContent).toContain('至今涨幅');
        expect(strip.textContent).toContain('+6.86%');
        expect(strip.textContent).toContain('8周期');

        await act(async () => {
            listeners.get('globalout')?.();
        });
        expect(strip.textContent).toContain('移动光标查看任意交易日至今涨跌幅');
    });

    it('K线根数不足 34 根时 MACD 副图显示提示而非空白', async () => {
        useFundKline.mockReturnValue({data: makeKline('kline', 21), isLoading: false, isError: false, refetch: vi.fn()});
        container = document.createElement('div');
        document.body.appendChild(container);
        root = createRoot(container);

        await act(async () => root.render(<KlineChart portfolioFundId={1} fundSubType="ETF"/>));
        const macd = [...container.querySelectorAll('.ant-segmented-item')]
            .find((item) => item.textContent.includes('MACD'));
        await act(async () => macd.click());
        const option = chart.setOption.mock.lastCall[0];
        expect(option.series.some((series) => series.name === 'DIF')).toBe(false);
        expect(option.series.some((series) => series.name === 'DEA')).toBe(false);
        expect(option.series.some((series) => series.name === 'MACD')).toBe(false);
        expect(option.graphic[0].style.text).toContain('K线不足 34 根');
    });

    it('NAV 类型使用面积图并在卸载时销毁实例', async () => {
        useFundKline.mockReturnValue({data: makeKline('nav'), isLoading: false, isError: false, refetch: vi.fn()});
        container = document.createElement('div');
        document.body.appendChild(container);
        root = createRoot(container);

        await act(async () => root.render(<KlineChart portfolioFundId={1} fundSubType="ACTIVE"/>));
        const option = chart.setOption.mock.lastCall[0];
        expect(option.series).toHaveLength(1);
        expect(option.series[0]).toMatchObject({name: '净值', type: 'line'});
        expect(container.querySelector('.kline-toolbar')).toBeNull();

        await act(async () => root.unmount());
        expect(disposeChart).toHaveBeenCalledTimes(1);
        root = null;
    });

    it('按日周月周期只向图表传入最近的K线且光标索引按偏移正确映射', async () => {
        useFundKline.mockReturnValue({data: makeKline('kline', 400), isLoading: false, isError: false, refetch: vi.fn()});
        container = document.createElement('div');
        document.body.appendChild(container);
        root = createRoot(container);

        await act(async () => root.render(<KlineChart portfolioFundId={1} fundSubType="ETF"/>));
        const dailyOption = chart.setOption.mock.lastCall[0];
        expect(dailyOption.xAxis.every((axis) => axis.data.length === 120)).toBe(true);
        expect(dailyOption.xAxis[0].data[0]).toBe('2026-10-08T00:00:00.000Z');
        expect(dailyOption.xAxis[0].axisLabel.formatter(dailyOption.xAxis[0].data[10], 0)).toBe('2026-10-18');
        expect(dailyOption.series.every((series) => series.data.length === 120)).toBe(true);
        expect(Number.isFinite(dailyOption.series.find((series) => series.name === 'MA30').data[0])).toBe(true);
        expect(dailyOption.dataZoom[0]).toMatchObject({startValue: 0, endValue: 119});

        await act(async () => {
            listeners.get('updateAxisPointer')?.({axesInfo: [{axisDim: 'x', value: 0}]});
        });
        expect(container.querySelector('[data-testid="kline-range-strip"]').textContent).toContain('2026/10/08');

        const weekly = [...container.querySelectorAll('.ant-segmented-item')]
            .find((item) => item.textContent.includes('周K'));
        await act(async () => weekly.click());
        const weeklyOption = chart.setOption.mock.lastCall[0];
        expect(weeklyOption.xAxis.every((axis) => axis.data.length === 104)).toBe(true);
        expect(weeklyOption.xAxis[0].data[0]).toBe('2026-10-24T00:00:00.000Z');
        expect(weeklyOption.series.every((series) => series.data.length === 104)).toBe(true);
        expect(weeklyOption.dataZoom[0]).toMatchObject({startValue: 0, endValue: 103});

        const monthly = [...container.querySelectorAll('.ant-segmented-item')]
            .find((item) => item.textContent.includes('月K'));
        await act(async () => monthly.click());
        const monthlyOption = chart.setOption.mock.lastCall[0];
        expect(monthlyOption.xAxis.every((axis) => axis.data.length === 60)).toBe(true);
        expect(monthlyOption.xAxis[0].data[0]).toBe('2026-12-07T00:00:00.000Z');
        expect(monthlyOption.series.every((series) => series.data.length === 60)).toBe(true);
        expect(monthlyOption.dataZoom[0]).toMatchObject({startValue: 0, endValue: 59});
    });
});

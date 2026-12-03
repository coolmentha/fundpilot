package com.fundpilot.backend.marketdata.infrastructure.remote.marketfeed;

import feign.Param;
import feign.RequestLine;

/**
 * 东方财富 push2.eastmoney.com 实时行情 Feign 客户端(独立接口,实时行情接口在 push2 域名,
 * 与历史 K 线的 push2his.eastmoney.com 不同,故单独配置 target)。
 *
 * <p>两条数据线:
 * <ul>
 *   <li>{@link #fetchIndexRealtimeRaw(String)} 批量指数实时行情(ulist.np/get)</li>
 *   <li>{@link #fetchSectorListRaw(int, String)} 行业板块涨跌 + 资金流向(clist/get,fs=m:90 t:2)</li>
 * </ul>
 * 请求头/限流复用 {@link EastmoneyClientConfig} 的共享拦截器与令牌桶。
 * fields 中的逗号用 {@code %2C} 编码(同 {@link EastmoneyKlineClient},Feign URI template 会截断字面逗号)。
 */
public interface EastmoneyPush2Client {

    /**
     * 批量指数实时行情。secids 用逗号分隔(此处不编码,东方财富按字面逗号解析)。
     * <p>fields:f2 最新价、f3 涨跌幅、f4 涨跌额、f6 成交额、f12 代码、f14 名称、
     * f10 量比、f124 行情时间戳、f104 上涨家数、f105 下跌家数、f106 平盘家数。
     *
     * @param secids secid 列表(逗号分隔,如 "1.000001,1.000300,0.399006")
     */
    @RequestLine("GET /api/qt/ulist.np/get?fields=f2%2Cf3%2Cf4%2Cf6%2Cf10%2Cf12%2Cf13%2Cf14%2Cf104%2Cf105%2Cf106%2Cf124&secids={secids}")
    String fetchIndexRealtimeRaw(@Param("secids") String secids);

    /**
     * 单只指数当日实时 OHLCV（用于盘中动态拼接当天 K 线）。
     * <p>fields:f2 最新价、f5 成交量(手)、f12 代码、f13 市场、f15 最高、f16 最低、f17 开盘、f124 行情时间戳。
     *
     * @param secid secid 格式(如 "1.000300"、"2.930713")
     */
    @RequestLine("GET /api/qt/ulist.np/get?fields=f2%2Cf5%2Cf12%2Cf13%2Cf15%2Cf16%2Cf17%2Cf124&secids={secid}")
    String fetchIndexRealtimeBarRaw(@Param("secid") String secid);

    /**
     * 行业板块涨跌 + 资金流向。fs=m:90 t:2 是行业板块过滤条件。
     * <p>fields:f3 涨跌幅、f6 成交额、f12 板块代码、f14 板块名称、f62 主力净流入。
     * <p>单页最多返回 100 条(实测 pz 调到 200/500 仍只返回 100),行业板块总数约 500,
     * 取全必须翻页——只取第一页等于只拿排序字段的前 100 名。
     *
     * @param page 页码(从 1 开始)
     * @param sort 排序字段(如 "f3" 按涨跌幅、"f6" 按成交额)
     */
    @RequestLine("GET /api/qt/clist/get?pn={page}&pz=100&po=1&np=1&fields=f3%2Cf6%2Cf12%2Cf14%2Cf62&fs=m:90+t:2&fid={sort}")
    String fetchSectorListRaw(@Param("page") int page, @Param("sort") String sort);
}

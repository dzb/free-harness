package com.jujin.freeway.agent.data.provider;

import com.jujin.freeway.agent.data.adapter.TencentQuoteAdapter;
import com.jujin.freeway.agent.data.adapter.SinaQuoteAdapter;
import com.jujin.freeway.agent.data.adapter.DbKLineAdapter;
import com.jujin.freeway.agent.data.adapter.SinaKLineAdapter;
import com.jujin.freeway.agent.data.adapter.YahooKLineAdapter;
import com.jujin.freeway.agent.data.adapter.MootdxKLineAdapter;
import com.jujin.freeway.agent.data.adapter.EastMoneyNewsAdapter;
import com.jujin.freeway.agent.data.adapter.GubaSentimentAdapter;
import com.jujin.freeway.agent.data.adapter.EastMoneyFundamentalsAdapter;
import com.jujin.freeway.agent.data.adapter.FundFlowAdapter;
import com.jujin.freeway.agent.data.adapter.SignalDataAdapter;
import com.jujin.freeway.agent.data.model.DataTopic;

import java.util.List;

/** Wires all adapters into the DataProvider with default fallback chains. */
public final class DataProviderFactory {

    private DataProviderFactory() {}

    public static DataProvider createDefault() {
        var provider = new DataProvider();

        // Market data
        provider.register(new TencentQuoteAdapter());
        provider.register(new SinaQuoteAdapter());

        // K-line
        provider.register(new DbKLineAdapter());
        provider.register(new MootdxKLineAdapter());
        provider.register(new SinaKLineAdapter());
        provider.register(new YahooKLineAdapter());

        // News + Sentiment
        provider.register(new EastMoneyNewsAdapter());
        provider.register(new GubaSentimentAdapter());

        // Fundamentals
        provider.register(new EastMoneyFundamentalsAdapter());

        // Fund flow
        provider.register(new FundFlowAdapter());

        // Signals + Industry
        provider.register(new SignalDataAdapter());

        // Fallback chains
        provider.setFallbackChain(DataTopic.QUOTE, List.of(
            "tencent-quote", "sina-quote"));
        provider.setFallbackChain(DataTopic.KLINE, List.of(
            "db-kline", "sina-kline", "yahoo-kline"));
        provider.setFallbackChain(DataTopic.NEWS, List.of("eastmoney-news"));

        return provider;
    }
}

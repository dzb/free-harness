package com.jujin.freeway.agent.data.provider;

import com.jujin.freeway.agent.data.adapter.*;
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
        provider.setFallbackChain(DataTopic.NEWS, List.of("eastmoney-news"));

        return provider;
    }
}

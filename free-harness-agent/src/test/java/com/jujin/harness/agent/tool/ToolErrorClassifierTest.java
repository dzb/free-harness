package com.jujin.harness.agent.tool;

import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/** 错误分类：异常类型优先、文案兜底、可重试/契约边界。 */
class ToolErrorClassifierTest {

    @Test
    void exceptionTypesMapToStableKinds() {
        assertEquals(ToolErrorKind.INVALID_ARGUMENT,
            ToolErrorClassifier.classify(new IllegalArgumentException("bad")));
        assertEquals(ToolErrorKind.TIMEOUT,
            ToolErrorClassifier.classify(new SocketTimeoutException("read timed out")));
        assertEquals(ToolErrorKind.TIMEOUT,
            ToolErrorClassifier.classify(new HttpTimeoutException("request timed out")));
        assertEquals(ToolErrorKind.NETWORK,
            ToolErrorClassifier.classify(new ConnectException("connection refused")));
    }

    @Test
    void textFallbackRecognizesCommonFamilies() {
        assertEquals(ToolErrorKind.RATE_LIMIT, ToolErrorClassifier.infer("HTTP 429 too many requests"));
        assertEquals(ToolErrorKind.AUTH, ToolErrorClassifier.infer("401 unauthorized"));
        assertEquals(ToolErrorKind.HTTP_5XX, ToolErrorClassifier.infer("上游 503 服务不可用"));
        assertEquals(ToolErrorKind.MISSING_ARGUMENT, ToolErrorClassifier.infer("参数缺失或非法"));
        assertEquals(ToolErrorKind.INVALID_ARGUMENT, ToolErrorClassifier.infer("invalid argument: code"));
        assertEquals(ToolErrorKind.TIMEOUT, ToolErrorClassifier.infer("执行超时（15000ms）"));
        assertEquals(ToolErrorKind.NO_DATA, ToolErrorClassifier.infer("无数据"));
        assertEquals(ToolErrorKind.RATE_LIMIT,
            ToolErrorClassifier.infer("Another thread holds an active transaction on this Database"));
        assertEquals(ToolErrorKind.RATE_LIMIT, ToolErrorClassifier.infer("[SQLITE_BUSY] database busy"));
        assertEquals(ToolErrorKind.OTHER, ToolErrorClassifier.infer("boom"));
        assertEquals(ToolErrorKind.OTHER, ToolErrorClassifier.infer(""));
    }

    @Test
    void onlyStrongLegacyPrefixesEnterContractCounter() {
        assertEquals("missing_argument",
            ToolErrorClassifier.legacyContractCategory("参数缺失：code"));
        assertEquals("invalid_argument",
            ToolErrorClassifier.legacyContractCategory("Error: invalid argument code"));
        assertNull(ToolErrorClassifier.legacyContractCategory(
            "{\"note\":\"实时行情不可用，基于本地最近收盘\"}"),
            "成功载荷里的说明不得进契约熔断");
        assertNull(ToolErrorClassifier.legacyContractCategory("无数据"));
    }

    @Test
    void retryPolicyIsReadOnlyFriendly() {
        assertTrue(ToolErrorKind.NETWORK.retryableReadOnly());
        assertFalse(ToolErrorKind.TIMEOUT.retryableReadOnly(), "超时不自动重试，避免翻倍等待");
        assertTrue(ToolErrorKind.HTTP_5XX.retryableReadOnly());
        assertTrue(ToolErrorKind.RATE_LIMIT.retryableReadOnly());
        assertFalse(ToolErrorKind.INVALID_ARGUMENT.retryableReadOnly());
        assertFalse(ToolErrorKind.MISSING_ARGUMENT.retryableReadOnly());
        assertFalse(ToolErrorKind.AUTH.retryableReadOnly());
        assertFalse(ToolErrorKind.NOT_FOUND.retryableReadOnly());
    }

    @Test
    void contractKindsAreExplicit() {
        assertTrue(ToolErrorKind.MISSING_ARGUMENT.contractError());
        assertTrue(ToolErrorKind.INVALID_ARGUMENT.contractError());
        assertTrue(ToolErrorKind.PARSE.contractError());
        assertFalse(ToolErrorKind.NETWORK.contractError());
        assertFalse(ToolErrorKind.OTHER.contractError());
        assertEquals(ToolErrorKind.OTHER, ToolErrorKind.parse(null));
        assertEquals(ToolErrorKind.OTHER, ToolErrorKind.parse("not-a-kind"));
        assertEquals(ToolErrorKind.NETWORK, ToolErrorKind.parse("network"));
    }
}

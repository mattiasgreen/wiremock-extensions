package com.github.mattiasgreen.wiremock.casual;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import se.laz.casual.api.buffer.CasualBufferUtils;
import se.laz.casual.api.flags.ErrorState;
import se.laz.casual.api.flags.TransactionState;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallReplyMessage;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallRequestMessage;

/**
 * Pure WireMock Admin API stub mapping and discovery payload helpers for {@link CasualWireMockGateway}.
 */
final class CasualWireMockStubMapper {

    private CasualWireMockStubMapper() {}

    static Set<String> extractLocalServiceNames(Map<?, ?> root) {
        Set<String> services = new LinkedHashSet<>();
        Object mappingsObj = root.get("mappings");
        if (!(mappingsObj instanceof List<?> list)) {
            return services;
        }
        for (Object item : list) {
            extractServiceNameFromMapping(item).ifPresent(services::add);
        }
        return services;
    }

    static Map<String, Object> buildRecordedStubMapping(
            String serviceName,
            String requestPayload,
            String replyPayload,
            CasualServiceCallRequestMessage req,
            CasualServiceCallReplyMessage upstreamReply) {
        String reqType = CasualWireMockMapper.resolveBufferType(req.getServiceBuffer());
        String replyType = CasualWireMockMapper.resolveBufferType(upstreamReply.getServiceBuffer());

        Map<String, Object> mapping = new LinkedHashMap<>();
        mapping.put("request", buildRecordedRequestMap(serviceName, requestPayload, reqType));
        mapping.put("response", buildRecordedResponseMap(replyPayload, replyType, upstreamReply));
        return mapping;
    }

    private static Map<String, Object> buildRecordedRequestMap(
            String serviceName, String requestPayload, String reqType) {
        Map<String, Object> requestMap = new LinkedHashMap<>();
        requestMap.put("method", "POST");
        requestMap.put("url", CasualWireMockMapper.CASUAL_SERVICE_PREFIX + serviceName);
        if (requestPayload != null && !requestPayload.trim().isEmpty()) {
            String matcherKey = CasualBufferUtils.isJsonType(reqType) ? "equalToJson" : "equalTo";
            requestMap.put("bodyPatterns", List.of(Map.of(matcherKey, requestPayload)));
        }
        Map<String, Object> reqHeaders = new LinkedHashMap<>();
        reqHeaders.put("X-Casual-Buffer-Type", Map.of("equalTo", reqType));
        requestMap.put("headers", reqHeaders);
        return requestMap;
    }

    private static Map<String, Object> buildRecordedResponseMap(
            String replyPayload, String replyType, CasualServiceCallReplyMessage upstreamReply) {
        ErrorState errorState = upstreamReply.getError();
        Map<String, String> responseHeaders = new LinkedHashMap<>();
        responseHeaders.put(
                "Content-Type",
                CasualBufferUtils.isJsonType(replyType) ? "application/json" : "application/octet-stream");
        responseHeaders.put("X-Casual-Buffer-Type", replyType);
        responseHeaders.put("X-Casual-Error-State", errorState.name());
        if (upstreamReply.getUserDefinedCode() != 0) {
            responseHeaders.put("X-Casual-User-Supplied-Error", String.valueOf(upstreamReply.getUserDefinedCode()));
        }
        if (upstreamReply.getTransactionState() != TransactionState.TX_ACTIVE) {
            responseHeaders.put(
                    "X-Casual-Transaction-State",
                    upstreamReply.getTransactionState().name());
        }

        Map<String, Object> responseMap = new LinkedHashMap<>();
        responseMap.put("status", toRecordedHttpStatus(errorState));
        responseMap.put("body", replyPayload != null ? replyPayload : "");
        responseMap.put("headers", responseHeaders);
        return responseMap;
    }

    private static Optional<String> extractServiceNameFromMapping(Object item) {
        if (!(item instanceof Map<?, ?> stubMap) || !(stubMap.get("request") instanceof Map<?, ?> reqMap)) {
            return Optional.empty();
        }
        String rawUrl = firstNonNullString(reqMap, "url", "urlPath", "urlPathTemplate", "urlPattern");
        if (rawUrl == null || !rawUrl.startsWith(CasualWireMockMapper.CASUAL_SERVICE_PREFIX)) {
            return Optional.empty();
        }
        String svc = rawUrl.substring(CasualWireMockMapper.CASUAL_SERVICE_PREFIX.length());
        if (svc.isBlank() || svc.contains("*") || svc.contains(".")) {
            return Optional.empty();
        }
        return Optional.of(svc);
    }

    private static String firstNonNullString(Map<?, ?> map, String... keys) {
        for (String key : keys) {
            Object value = map.get(key);
            if (value instanceof String str) {
                return str;
            }
        }
        return null;
    }

    private static int toRecordedHttpStatus(ErrorState errorState) {
        return switch (errorState) {
            case OK -> 200;
            case TPENOENT -> 404;
            case TPEINVAL -> 400;
            case TPETIME -> 504;
            default -> 500;
        };
    }
}

package com.github.mattiasgreen.wiremock.ui;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * Headless in-browser unit tests verifying ES modules without external JS bundlers or Node.js.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class UiModuleUnitTest {

    private WireMockServer wireMockServer;
    private Page page;

    @BeforeAll
    void startAll() {
        wireMockServer =
                new WireMockServer(WireMockConfiguration.options().dynamicPort().extensions(new UiAdminApiEndpoint()));
        wireMockServer.start();

        Browser browser = AbstractUiPlaywrightTest.getSharedBrowser();
        page = browser.newPage();

        // Navigate to the UI to ensure same-origin context for ES module imports
        page.navigate(wireMockServer.baseUrl() + "/__admin/ui/");
    }

    @AfterAll
    void stopAll() {
        if (page != null) {
            page.close();
        }
        if (wireMockServer != null && wireMockServer.isRunning()) {
            wireMockServer.stop();
        }
    }

    private Object evalJs(String expression) {
        return page.evaluate(expression);
    }

    @Test
    @DisplayName("evaluateQuery: Basic free-text and boolean AND / OR expression parsing")
    void testEvaluateQueryExpressions() {
        String script =
                """
            async () => {
                const { evaluateQuery } = await import('./modules/filter.js');

                const corpus = "customer 1234 product abc5 region emea";
                const matcher = token => corpus.includes(token.toLowerCase());

                return {
                    emptyMatches: evaluateQuery("", matcher),
                    singleTermMatches: evaluateQuery("1234", matcher),
                    singleTermMisses: evaluateQuery("9999", matcher),
                    andExplicitMatches: evaluateQuery("1234 AND abc5", matcher),
                    andExplicitMisses: evaluateQuery("1234 AND 9999", matcher),
                    andImplicitWhitespaceMatches: evaluateQuery("1234 abc5", matcher),
                    andImplicitWhitespaceMisses: evaluateQuery("1234 9999", matcher),
                    orMatchesFirst: evaluateQuery("1234 OR 9999", matcher),
                    orMatchesSecond: evaluateQuery("9999 OR abc5", matcher),
                    orMissesBoth: evaluateQuery("8888 OR 9999", matcher),
                    andBindsTighterThanOr: evaluateQuery("1234 AND 9999 OR emea", matcher),
                    caseInsensitiveOperators: evaluateQuery("1234 and abc5 or 9999", matcher)
                };
            }
        """;

        @SuppressWarnings("unchecked")
        java.util.Map<String, Boolean> result = (java.util.Map<String, Boolean>) evalJs(script);

        assertThat(result.get("emptyMatches")).isTrue();
        assertThat(result.get("singleTermMatches")).isTrue();
        assertThat(result.get("singleTermMisses")).isFalse();
        assertThat(result.get("andExplicitMatches")).isTrue();
        assertThat(result.get("andExplicitMisses")).isFalse();
        assertThat(result.get("andImplicitWhitespaceMatches")).isTrue();
        assertThat(result.get("andImplicitWhitespaceMisses")).isFalse();
        assertThat(result.get("orMatchesFirst")).isTrue();
        assertThat(result.get("orMatchesSecond")).isTrue();
        assertThat(result.get("orMissesBoth")).isFalse();
        assertThat(result.get("andBindsTighterThanOr")).isTrue();
        assertThat(result.get("caseInsensitiveOperators")).isTrue();
    }

    @Test
    @DisplayName("matchesStub: Basic URL, method, name, and tag baseline matching")
    void testMatchesStubBaseline() {
        String script =
                """
            async () => {
                const { matchesStub } = await import('./modules/filter.js');

                const stub = {
                    id: "stub-1",
                    name: "Get User Orders",
                    request: {
                        method: "GET",
                        url: "/api/v1/orders"
                    },
                    metadata: {
                        tags: ["ecommerce", "checkout"]
                    }
                };

                return {
                    matchByMethod: matchesStub(stub, "get", "/api/v1/orders"),
                    matchByUrl: matchesStub(stub, "orders", "/api/v1/orders"),
                    matchByName: matchesStub(stub, "User Orders", "/api/v1/orders"),
                    matchByTag: matchesStub(stub, "checkout", "/api/v1/orders"),
                    noMatch: matchesStub(stub, "payments", "/api/v1/orders"),
                    matchAnd: matchesStub(stub, "orders AND checkout", "/api/v1/orders"),
                    matchOr: matchesStub(stub, "payments OR orders", "/api/v1/orders")
                };
            }
        """;

        @SuppressWarnings("unchecked")
        java.util.Map<String, Boolean> result = (java.util.Map<String, Boolean>) evalJs(script);

        assertThat(result.get("matchByMethod")).isTrue();
        assertThat(result.get("matchByUrl")).isTrue();
        assertThat(result.get("matchByName")).isTrue();
        assertThat(result.get("matchByTag")).isTrue();
        assertThat(result.get("noMatch")).isFalse();
        assertThat(result.get("matchAnd")).isTrue();
        assertThat(result.get("matchOr")).isTrue();
    }

    @Test
    @DisplayName("matchesJournalEntry: Method, URL, status, and stateful entity baseline matching")
    void testMatchesJournalEntryBaseline() {
        String script =
                """
            async () => {
                const { matchesJournalEntry } = await import('./modules/filter.js');

                const req = {
                    id: "req-1",
                    request: {
                        method: "POST",
                        url: "/api/v1/checkout"
                    },
                    response: {
                        status: 201
                    },
                    stubMapping: {
                        name: "Create Order"
                    }
                };

                return {
                    matchByMethod: matchesJournalEntry(req, "POST"),
                    matchByUrl: matchesJournalEntry(req, "checkout"),
                    matchByStatus: matchesJournalEntry(req, "201"),
                    matchByStubName: matchesJournalEntry(req, "Order"),
                    noMatch: matchesJournalEntry(req, "customers"),
                    matchAnd: matchesJournalEntry(req, "POST AND 201"),
                    matchOr: matchesJournalEntry(req, "500 OR 201")
                };
            }
        """;

        @SuppressWarnings("unchecked")
        java.util.Map<String, Boolean> result = (java.util.Map<String, Boolean>) evalJs(script);

        assertThat(result.get("matchByMethod")).isTrue();
        assertThat(result.get("matchByUrl")).isTrue();
        assertThat(result.get("matchByStatus")).isTrue();
        assertThat(result.get("matchByStubName")).isTrue();
        assertThat(result.get("noMatch")).isFalse();
        assertThat(result.get("matchAnd")).isTrue();
        assertThat(result.get("matchOr")).isTrue();
    }

    @Test
    @DisplayName("matchesStub: Deep search across headers, bodyPatterns, metadata, and correlation IDs with AND / OR")
    void testMatchesStubDeepInspection() {
        String script =
                """
            async () => {
                const { matchesStub } = await import('./modules/filter.js');

                // 2 stubs on identical URL with different correlation IDs in headers/metadata
                const stub1 = {
                    id: "stub-order-1",
                    name: "Create Order",
                    request: {
                        method: "POST",
                        url: "/api/orders",
                        headers: {
                            "X-Correlation-Id": {
                                "equalTo": "CORR-AAA-1234"
                            }
                        },
                        bodyPatterns: [
                            { "matches": ".*product_type=abc5.*" }
                        ]
                    },
                    metadata: {
                        customerId: "1234",
                        productType: "abc5"
                    }
                };

                const stub2 = {
                    id: "stub-order-2",
                    name: "Create Order",
                    request: {
                        method: "POST",
                        url: "/api/orders",
                        headers: {
                            "X-Correlation-Id": {
                                "equalTo": "CORR-BBB-789"
                            }
                        }
                    },
                    metadata: {
                        customerId: "789"
                    }
                };

                return {
                    // Match header matcher value
                    matchStub1Header: matchesStub(stub1, "CORR-AAA-1234", "/api/orders"),
                    missStub2Header: matchesStub(stub2, "CORR-AAA-1234", "/api/orders"),
                    // Match body pattern matcher
                    matchStub1BodyPattern: matchesStub(stub1, "product_type=abc5", "/api/orders"),
                    // Match metadata
                    matchStub1Customer: matchesStub(stub1, "customerId", "/api/orders"),
                    // AND boolean: "1234 AND abc5" matches stub1 but not stub2
                    stub1AndMatches: matchesStub(stub1, "1234 AND abc5", "/api/orders"),
                    stub2AndMisses: matchesStub(stub2, "1234 AND abc5", "/api/orders"),
                    // OR boolean: "1234 OR 789" matches both
                    stub1OrMatches: matchesStub(stub1, "1234 OR 789", "/api/orders"),
                    stub2OrMatches: matchesStub(stub2, "1234 OR 789", "/api/orders")
                };
            }
        """;

        @SuppressWarnings("unchecked")
        java.util.Map<String, Boolean> result = (java.util.Map<String, Boolean>) evalJs(script);

        assertThat(result.get("matchStub1Header")).isTrue();
        assertThat(result.get("missStub2Header")).isFalse();
        assertThat(result.get("matchStub1BodyPattern")).isTrue();
        assertThat(result.get("matchStub1Customer")).isTrue();
        assertThat(result.get("stub1AndMatches")).isTrue();
        assertThat(result.get("stub2AndMisses")).isFalse();
        assertThat(result.get("stub1OrMatches")).isTrue();
        assertThat(result.get("stub2OrMatches")).isTrue();
    }

    @Test
    @DisplayName("matchesJournalEntry: Deep search across request headers, queryParams, and payload bodies")
    void testMatchesJournalEntryDeepInspection() {
        String script =
                """
            async () => {
                const { matchesJournalEntry } = await import('./modules/filter.js');

                const req1 = {
                    id: "req-1",
                    request: {
                        method: "POST",
                        url: "/api/orders",
                        headers: {
                            "X-Correlation-Id": "J-CORR-1234",
                            "Content-Type": "application/json"
                        },
                        body: '{"customerId": "1234", "product": "abc5"}'
                    },
                    response: {
                        status: 201,
                        body: '{"orderId": "ORD-999"}'
                    }
                };

                const req2 = {
                    id: "req-2",
                    request: {
                        method: "POST",
                        url: "/api/orders",
                        headers: {
                            "X-Correlation-Id": "J-CORR-789"
                        },
                        body: '{"customerId": "789"}'
                    },
                    response: {
                        status: 200
                    }
                };

                return {
                    matchHeaderCorrId: matchesJournalEntry(req1, "J-CORR-1234"),
                    missHeaderCorrId: matchesJournalEntry(req2, "J-CORR-1234"),
                    matchResponseBody: matchesJournalEntry(req1, "ORD-999"),
                    matchAndCustomerAndProduct: matchesJournalEntry(req1, "1234 AND abc5"),
                    missAndCustomerAndProduct: matchesJournalEntry(req2, "1234 AND abc5"),
                    matchOrCustomer: matchesJournalEntry(req1, "1234 OR 789"),
                    matchOrCustomer2: matchesJournalEntry(req2, "1234 OR 789")
                };
            }
        """;

        @SuppressWarnings("unchecked")
        java.util.Map<String, Boolean> result = (java.util.Map<String, Boolean>) evalJs(script);

        assertThat(result.get("matchHeaderCorrId")).isTrue();
        assertThat(result.get("missHeaderCorrId")).isFalse();
        assertThat(result.get("matchResponseBody")).isTrue();
        assertThat(result.get("matchAndCustomerAndProduct")).isTrue();
        assertThat(result.get("missAndCustomerAndProduct")).isFalse();
        assertThat(result.get("matchOrCustomer")).isTrue();
        assertThat(result.get("matchOrCustomer2")).isTrue();
    }

    @Test
    @DisplayName("generateCreateStubCurl: Multi-line JSON stub creation cURL command with EOF heredoc")
    void testGenerateCreateStubCurl() {
        String script =
                """
            async () => {
                const { generateCreateStubCurl } = await import('./modules/stubs.js');

                const standardStub = {
                    id: "stub-1234",
                    name: "Get User",
                    request: {
                        method: "GET",
                        url: "/api/users/1234"
                    },
                    response: {
                        status: 200,
                        body: '{"id": 1234, "name": "Alice"}'
                    }
                };

                const dynamicStub = {
                    id: "dynamic-cases-0",
                    isDynamic: true,
                    rule: {
                        route: { method: "POST", pathPattern: "/api/cases" },
                        mutations: [{ type: "init_entity", idParam: "caseId" }],
                        response: { status: 201 }
                    }
                };

                return {
                    standardCurl: generateCreateStubCurl(standardStub),
                    dynamicCurl: generateCreateStubCurl(dynamicStub)
                };
            }
        """;

        @SuppressWarnings("unchecked")
        java.util.Map<String, String> result = (java.util.Map<String, String>) evalJs(script);

        String standardCurl = result.get("standardCurl");
        assertThat(standardCurl).contains("curl -X POST ");
        assertThat(standardCurl).contains("/__admin/mappings");
        assertThat(standardCurl).contains("-H \"Content-Type: application/json\"");
        assertThat(standardCurl).contains("--data-binary @- << 'EOF'");
        assertThat(standardCurl).contains("\"name\": \"Get User\"");
        assertThat(standardCurl).contains("\"url\": \"/api/users/1234\"");
        assertThat(standardCurl).endsWith("\nEOF");

        String dynamicCurl = result.get("dynamicCurl");
        assertThat(dynamicCurl).contains("curl -X POST ");
        assertThat(dynamicCurl).contains("/__admin/stateful/rules");
        assertThat(dynamicCurl).contains("--data-binary @- << 'EOF'");
        assertThat(dynamicCurl).contains("\"pathPattern\": \"/api/cases\"");
        assertThat(dynamicCurl).endsWith("\nEOF");
    }

    @Test
    @DisplayName("app-state.js: RemoteData constructors and predicates")
    void testRemoteDataAdt() {
        String script =
                """
            async () => {
                const {
                    notAsked,
                    loading,
                    failure,
                    success,
                    isNotAsked,
                    isLoading,
                    isFailure,
                    isSuccess
                } = await import('./modules/core/app-state.js');

                const rdNotAsked = notAsked();
                const rdLoading = loading();
                const rdFailure = failure('Network error');
                const rdSuccess = success([1, 2, 3]);

                return {
                    notAskedKind: rdNotAsked.kind,
                    loadingKind: rdLoading.kind,
                    failureKind: rdFailure.kind,
                    failureError: rdFailure.error,
                    successKind: rdSuccess.kind,
                    successLen: rdSuccess.data.length,
                    isNotAskedTrue: isNotAsked(rdNotAsked),
                    isNotAskedFalse: isNotAsked(rdLoading),
                    isLoadingTrue: isLoading(rdLoading),
                    isLoadingFalse: isLoading(rdSuccess),
                    isFailureTrue: isFailure(rdFailure),
                    isFailureFalse: isFailure(rdSuccess),
                    isSuccessTrue: isSuccess(rdSuccess),
                    isSuccessFalse: isSuccess(rdFailure),
                    nullSafeLoading: isLoading(null),
                    nullSafeSuccess: isSuccess(undefined)
                };
            }
        """;

        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> result = (java.util.Map<String, Object>) evalJs(script);

        assertThat(result.get("notAskedKind")).isEqualTo("not_asked");
        assertThat(result.get("loadingKind")).isEqualTo("loading");
        assertThat(result.get("failureKind")).isEqualTo("failure");
        assertThat(result.get("failureError")).isEqualTo("Network error");
        assertThat(result.get("successKind")).isEqualTo("success");
        assertThat(result.get("successLen")).isEqualTo(3);
        assertThat(result.get("isNotAskedTrue")).isEqualTo(true);
        assertThat(result.get("isNotAskedFalse")).isEqualTo(false);
        assertThat(result.get("isLoadingTrue")).isEqualTo(true);
        assertThat(result.get("isLoadingFalse")).isEqualTo(false);
        assertThat(result.get("isFailureTrue")).isEqualTo(true);
        assertThat(result.get("isFailureFalse")).isEqualTo(false);
        assertThat(result.get("isSuccessTrue")).isEqualTo(true);
        assertThat(result.get("isSuccessFalse")).isEqualTo(false);
        assertThat(result.get("nullSafeLoading")).isEqualTo(false);
        assertThat(result.get("nullSafeSuccess")).isEqualTo(false);
    }

    @Test
    @DisplayName("app-state.js: Pure target URL, strategy, URI computation, initial state, and selectors")
    void testAppStateCoreHelpersAndSelectors() {
        String script =
                """
            async () => {
                const {
                    parseTargetUrl,
                    resolveTargetFromParams,
                    resolveStrategyFromParams,
                    computeWireMockUri,
                    createInitialAppState,
                    withStubsSlice,
                    getTargetConfig,
                    isRemoteTarget,
                    hasActiveStubSelection,
                    getTotalStubCount
                } = await import('./modules/core/app-state.js');

                const parsedSimple = parseTargetUrl('localhost:9090/');
                const parsedPrefix = parseTargetUrl('https://mock.internal:8443/wiremock/v1///');
                const parsedEmpty = parseTargetUrl('   ');

                const targetFromSearch = resolveTargetFromParams('?wiremock=http://remote:8081/', '');
                const targetFromAlias = resolveTargetFromParams('?target=http://alias:8082/', '');
                const targetFromHash = resolveTargetFromParams('', '#/stubs?wiremock=http://hash:8083/');
                const targetNone = resolveTargetFromParams('', '#/stubs');

                const stratDirect = resolveStrategyFromParams('?strategy=direct', '');
                const stratHashDirect = resolveStrategyFromParams('', '#/stubs?strategy=direct');
                const stratFallback = resolveStrategyFromParams('?strategy=unknown', '');

                const uriFromTarget = computeWireMockUri(parsedPrefix, 'http://localhost:8080', '/__admin/ui/');
                const uriFromOriginPrefix = computeWireMockUri(null, 'https://gw.example.com', '/proxy/svc/__admin/ui/');
                const uriFallback = computeWireMockUri(null, 'null', '');

                const localState = createInitialAppState('', 'proxy');
                const remoteState = createInitialAppState('https://remote.example:8443/', 'direct');
                remoteState.stubsResource = withStubsSlice(remoteState.stubsResource, {
                    active: [{ id: 'a' }, { id: 'b' }],
                    disabled: [{ id: 'c' }]
                });
                remoteState.selectedStubIds.add('a');

                return {
                    simpleProto: parsedSimple.proto,
                    simpleHost: parsedSimple.host,
                    simpleFull: parsedSimple.fullUrl,
                    prefixPath: parsedPrefix.prefix,
                    prefixFull: parsedPrefix.fullUrl,
                    emptyIsNull: parsedEmpty === null,
                    targetFromSearch,
                    targetFromAlias,
                    targetFromHash,
                    targetNone,
                    stratDirect,
                    stratHashDirect,
                    stratFallback,
                    uriFromTarget,
                    uriFromOriginPrefix,
                    uriFallback,
                    localIsRemote: isRemoteTarget(localState),
                    remoteIsRemote: isRemoteTarget(remoteState),
                    remoteDerivedHost: getTargetConfig(remoteState).host,
                    remoteStrategy: remoteState.connectionStrategy,
                    remoteApiBaseUrl: remoteState.apiBaseUrl,
                    localHasSelection: hasActiveStubSelection(localState),
                    remoteHasSelection: hasActiveStubSelection(remoteState),
                    localTotalStubs: getTotalStubCount(localState),
                    remoteTotalStubs: getTotalStubCount(remoteState)
                };
            }
        """;

        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> result = (java.util.Map<String, Object>) evalJs(script);

        assertThat(result.get("simpleProto")).isEqualTo("http");
        assertThat(result.get("simpleHost")).isEqualTo("localhost:9090");
        assertThat(result.get("simpleFull")).isEqualTo("http://localhost:9090");
        assertThat(result.get("prefixPath")).isEqualTo("/wiremock/v1");
        assertThat(result.get("prefixFull")).isEqualTo("https://mock.internal:8443/wiremock/v1");
        assertThat(result.get("emptyIsNull")).isEqualTo(true);
        assertThat(result.get("targetFromSearch")).isEqualTo("http://remote:8081");
        assertThat(result.get("targetFromAlias")).isEqualTo("http://alias:8082");
        assertThat(result.get("targetFromHash")).isEqualTo("http://hash:8083");
        assertThat(result.get("targetNone")).isEqualTo("");
        assertThat(result.get("stratDirect")).isEqualTo("direct");
        assertThat(result.get("stratHashDirect")).isEqualTo("direct");
        assertThat(result.get("stratFallback")).isEqualTo("proxy");
        assertThat(result.get("uriFromTarget")).isEqualTo("https://mock.internal:8443/wiremock/v1");
        assertThat(result.get("uriFromOriginPrefix")).isEqualTo("https://gw.example.com/proxy/svc");
        assertThat(result.get("uriFallback")).isEqualTo("http://localhost:8080");
        assertThat(result.get("localIsRemote")).isEqualTo(false);
        assertThat(result.get("remoteIsRemote")).isEqualTo(true);
        assertThat(result.get("remoteDerivedHost")).isEqualTo("remote.example:8443");
        assertThat(result.get("remoteStrategy")).isEqualTo("direct");
        assertThat(result.get("remoteApiBaseUrl")).isEqualTo("https://remote.example:8443");
        assertThat(result.get("localHasSelection")).isEqualTo(false);
        assertThat(result.get("remoteHasSelection")).isEqualTo(true);
        assertThat(result.get("localTotalStubs")).isEqualTo(0);
        assertThat(result.get("remoteTotalStubs")).isEqualTo(3);
    }

    @Test
    @DisplayName("app-state.js: State-space invariants, RemoteData resources, ModalState ADT, and derived selectors")
    void testStateSpaceReductionAndSelectors() {
        String script =
                """
            async () => {
                const {
                    createInitialAppState,
                    notAsked,
                    loading,
                    failure,
                    success,
                    isNotAsked,
                    isLoading,
                    isSuccess,
                    withStubsSlice,
                    getActiveStubs,
                    getDisabledStubs,
                    getStatefulModels,
                    getStaticStubs,
                    getAllStubs,
                    isStubDisabled,
                    findStubById,
                    findStaticStubById,
                    getSelectedStub,
                    getContextStub,
                    getDynamicRuleCount,
                    getTotalStubCount,
                    getJournalRequests,
                    getJournalMeta,
                    getScenarios,
                    getCapabilities,
                    areCapabilitiesDetected,
                    closedModal,
                    stubEditorModal,
                    importModal,
                    dynamicStubModal,
                    targetHostModal,
                    netemToxicModal,
                    isModalOpen,
                    getEditingStub,
                    isStubEditorClone
                } = await import('./modules/core/app-state.js');

                const st = createInitialAppState('', 'proxy');

                // Verify eliminated redundant/derived fields do not exist on initial state
                const forbiddenFields = [
                    'targetConfig',
                    'currentStubs',
                    'disabledStubs',
                    'statefulModels',
                    'currentRequests',
                    'journalMeta',
                    'journalServerFiltered',
                    'allScenarios',
                    'capabilities',
                    'capabilitiesDetected',
                    'contextStub',
                    'journalCurrentPage'
                ];
                const presentForbidden = forbiddenFields.filter(f => Object.prototype.hasOwnProperty.call(st, f));

                // Verify all 4 async resources start as notAsked
                const initialResourcesNotAsked =
                    isNotAsked(st.stubsResource)
                    && isNotAsked(st.journalResource)
                    && isNotAsked(st.scenariosResource)
                    && isNotAsked(st.capabilitiesResource);

                // Transition stubsResource incrementally with withStubsSlice
                st.stubsResource = loading();
                const stubsWasLoading = isLoading(st.stubsResource);
                st.stubsResource = withStubsSlice(st.stubsResource, {
                    active: [{ id: 's-1', name: 'Active One', request: { method: 'GET', url: '/a' } }]
                });
                st.stubsResource = withStubsSlice(st.stubsResource, {
                    disabled: [{ id: 's-2', name: 'Disabled One', request: { method: 'POST', url: '/b' } }]
                });
                st.stubsResource = withStubsSlice(st.stubsResource, {
                    statefulModels: [{ entity: 'cases', rules: [{ route: { method: 'GET', pathPattern: '/cases/{id}' } }] }]
                });

                st.selectedStubId = 's-2';
                st.contextStubId = 's-1';

                // Journal & scenarios RemoteData transitions
                st.journalResource = success({
                    requests: [{ id: 'req-1' }, { id: 'req-2' }],
                    meta: { total: 42, filtered: 2 },
                    serverFiltered: true
                });
                st.scenariosResource = success([{ name: 'OrderFlow', state: 'Started' }]);

                // Capabilities RemoteData lifecycle
                const defaultCapsLifecycle = getCapabilities(st).lifecycle;
                const detectedBefore = areCapabilitiesDetected(st);
                st.capabilitiesResource = loading();
                const detectedWhileLoading = areCapabilitiesDetected(st);
                st.capabilitiesResource = success({
                    core: true,
                    lifecycle: false,
                    stateful: false,
                    netem: false,
                    metrics: false
                });
                const detectedAfterSuccess = areCapabilitiesDetected(st);
                const degradedCapsLifecycle = getCapabilities(st).lifecycle;
                st.capabilitiesResource = failure('timeout');
                const detectedAfterFailure = areCapabilitiesDetected(st);
                const fallbackCapsOnFailure = getCapabilities(st).lifecycle;
                st.capabilitiesResource = notAsked();
                const detectedAfterReset = areCapabilitiesDetected(st);

                // ModalState tagged union transitions
                const initiallyClosed = isModalOpen(st, 'closed');
                st.modal = stubEditorModal('s-2', true, null);
                const editorOpen = isModalOpen(st, 'stub-editor');
                const editingStubId = getEditingStub(st) ? getEditingStub(st).id : null;
                const cloneFlag = isStubEditorClone(st);

                const draft = { name: 'Draft from req', request: { method: 'POST', url: '/unmatched' } };
                st.modal = stubEditorModal(null, false, draft);
                const draftName = getEditingStub(st) ? getEditingStub(st).name : null;

                st.modal = importModal('bundle');
                const importOpen = isModalOpen(st, 'import') && st.modal.activeTab === 'bundle';
                st.modal = dynamicStubModal();
                const dynamicOpen = isModalOpen(st, 'dynamic-stub');
                st.modal = targetHostModal();
                const targetOpen = isModalOpen(st, 'target-host');
                st.modal = netemToxicModal();
                const netemOpen = isModalOpen(st, 'netem-toxic');
                st.modal = closedModal();
                const closedAgain = isModalOpen(st, 'closed') && getEditingStub(st) === null;

                return {
                    presentForbiddenCount: presentForbidden.length,
                    initialResourcesNotAsked,
                    stubsWasLoading,
                    stubsIsSuccess: isSuccess(st.stubsResource),
                    activeLen: getActiveStubs(st).length,
                    disabledLen: getDisabledStubs(st).length,
                    modelsLen: getStatefulModels(st).length,
                    staticLen: getStaticStubs(st).length,
                    allLen: getAllStubs(st).length,
                    dynamicRuleCount: getDynamicRuleCount(st),
                    totalStubCount: getTotalStubCount(st),
                    s2Disabled: isStubDisabled(st, 's-2'),
                    s1Disabled: isStubDisabled(st, 's-1'),
                    selectedName: getSelectedStub(st) ? getSelectedStub(st).name : null,
                    contextName: getContextStub(st) ? getContextStub(st).name : null,
                    foundDynamic: findStubById(st, 'dynamic-cases-0') !== null,
                    staticExcludesDynamic: findStaticStubById(st, 'dynamic-cases-0') === null,
                    journalLen: getJournalRequests(st).length,
                    journalMetaTotal: getJournalMeta(st) ? getJournalMeta(st).total : -1,
                    scenariosLen: getScenarios(st).length,
                    defaultCapsLifecycle,
                    detectedBefore,
                    detectedWhileLoading,
                    detectedAfterSuccess,
                    degradedCapsLifecycle,
                    detectedAfterFailure,
                    fallbackCapsOnFailure,
                    detectedAfterReset,
                    initiallyClosed,
                    editorOpen,
                    editingStubId,
                    cloneFlag,
                    draftName,
                    importOpen,
                    dynamicOpen,
                    targetOpen,
                    netemOpen,
                    closedAgain
                };
            }
        """;

        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> result = (java.util.Map<String, Object>) evalJs(script);

        assertThat(result.get("presentForbiddenCount")).isEqualTo(0);
        assertThat(result.get("initialResourcesNotAsked")).isEqualTo(true);
        assertThat(result.get("stubsWasLoading")).isEqualTo(true);
        assertThat(result.get("stubsIsSuccess")).isEqualTo(true);
        assertThat(result.get("activeLen")).isEqualTo(1);
        assertThat(result.get("disabledLen")).isEqualTo(1);
        assertThat(result.get("modelsLen")).isEqualTo(1);
        assertThat(result.get("staticLen")).isEqualTo(2);
        assertThat(result.get("allLen")).isEqualTo(3);
        assertThat(result.get("dynamicRuleCount")).isEqualTo(1);
        assertThat(result.get("totalStubCount")).isEqualTo(3);
        assertThat(result.get("s2Disabled")).isEqualTo(true);
        assertThat(result.get("s1Disabled")).isEqualTo(false);
        assertThat(result.get("selectedName")).isEqualTo("Disabled One");
        assertThat(result.get("contextName")).isEqualTo("Active One");
        assertThat(result.get("foundDynamic")).isEqualTo(true);
        assertThat(result.get("staticExcludesDynamic")).isEqualTo(true);
        assertThat(result.get("journalLen")).isEqualTo(2);
        assertThat(result.get("journalMetaTotal")).isEqualTo(42);
        assertThat(result.get("scenariosLen")).isEqualTo(1);
        assertThat(result.get("defaultCapsLifecycle")).isEqualTo(true);
        assertThat(result.get("detectedBefore")).isEqualTo(false);
        assertThat(result.get("detectedWhileLoading")).isEqualTo(false);
        assertThat(result.get("detectedAfterSuccess")).isEqualTo(true);
        assertThat(result.get("degradedCapsLifecycle")).isEqualTo(false);
        assertThat(result.get("detectedAfterFailure")).isEqualTo(true);
        assertThat(result.get("fallbackCapsOnFailure")).isEqualTo(true);
        assertThat(result.get("detectedAfterReset")).isEqualTo(false);
        assertThat(result.get("initiallyClosed")).isEqualTo(true);
        assertThat(result.get("editorOpen")).isEqualTo(true);
        assertThat(result.get("editingStubId")).isEqualTo("s-2");
        assertThat(result.get("cloneFlag")).isEqualTo(true);
        assertThat(result.get("draftName")).isEqualTo("Draft from req");
        assertThat(result.get("importOpen")).isEqualTo(true);
        assertThat(result.get("dynamicOpen")).isEqualTo(true);
        assertThat(result.get("targetOpen")).isEqualTo(true);
        assertThat(result.get("netemOpen")).isEqualTo(true);
        assertThat(result.get("closedAgain")).isEqualTo(true);
    }
}

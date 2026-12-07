package com.github.mattiasgreen.wiremock.journal.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.mattiasgreen.wiremock.journal.model.JournalStats;
import com.github.mattiasgreen.wiremock.journal.store.CompressedRequestJournalStore;
import com.github.tomakehurst.wiremock.admin.Router;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.core.Admin;
import com.github.tomakehurst.wiremock.http.QueryParameter;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.store.Stores;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Humble Admin API Extension exposing real-time journal compression statistics, ad-hoc compaction
 * triggers, and fast free-text search across compressed journal entries.
 */
public class JournalAdminEndpoint implements com.github.tomakehurst.wiremock.extension.AdminApiExtension {

    public static final String EXTENSION_NAME = "journal-admin-endpoint";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String JSON_CONTENT_TYPE = "application/json";

    private final Stores stores;
    private final CompressedRequestJournalStore directStore;

    public JournalAdminEndpoint(Stores stores) {
        this.stores = stores;
        this.directStore = extractCompressedStore(stores);
    }

    public JournalAdminEndpoint(CompressedRequestJournalStore directStore) {
        this.stores = null;
        this.directStore = directStore;
    }

    @Override
    public String getName() {
        return EXTENSION_NAME;
    }

    @Override
    public void contributeAdminApiRoutes(Router router) {
        router.add(RequestMethod.GET, "/journal/stats", (admin, serveEvent, pathParams) -> handleStats(admin));
        router.add(
                RequestMethod.POST,
                "/journal/compact",
                (admin, serveEvent, pathParams) -> handleRebalance(admin, false));
        router.add(
                RequestMethod.POST,
                "/journal/rebalance",
                (admin, serveEvent, pathParams) -> handleRebalance(admin, parseFullFlag(serveEvent)));
        router.add(
                RequestMethod.GET,
                "/journal/search",
                (admin, serveEvent, pathParams) -> handleSearch(admin, serveEvent));
    }

    private ResponseDefinition handleStats(Admin admin) {
        try {
            Stores currentStores = extractAdminStores(admin);
            CompressedRequestJournalStore store = resolveStore(currentStores);
            JournalStats stats = store != null ? store.getStats() : fallbackStats(currentStores);
            return jsonResponse(200, MAPPER.writeValueAsString(stats));
        } catch (Exception e) {
            return errorResponse(e);
        }
    }

    private ResponseDefinition handleRebalance(Admin admin, boolean full) {
        try {
            CompressedRequestJournalStore store = resolveStore(extractAdminStores(admin));
            if (store == null) {
                return jsonResponse(200, "{\"status\": \"noop\"}");
            }
            store.rebalanceAsync(full);
            return jsonResponse(200, MAPPER.writeValueAsString(store.getStats()));
        } catch (Exception e) {
            return errorResponse(e);
        }
    }

    private ResponseDefinition handleSearch(Admin admin, ServeEvent serveEvent) {
        try {
            String query = extractQueryParam(serveEvent, "query");
            CompressedRequestJournalStore store = resolveStore(extractAdminStores(admin));
            List<UUID> matchingIds = store != null ? store.search(query) : Collections.emptyList();

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("query", query);
            resp.put("totalMatches", matchingIds.size());
            resp.put("matchedEventIds", matchingIds);
            return jsonResponse(200, MAPPER.writeValueAsString(resp));
        } catch (Exception e) {
            return errorResponse(e);
        }
    }

    private static boolean parseFullFlag(ServeEvent serveEvent) {
        return "true".equalsIgnoreCase(extractQueryParam(serveEvent, "full"));
    }

    private static String extractQueryParam(ServeEvent serveEvent, String name) {
        QueryParameter param = serveEvent.getRequest().queryParameter(name);
        return param != null && param.isPresent() ? param.firstValue() : "";
    }

    private static Stores extractAdminStores(Admin admin) {
        return admin != null && admin.getOptions() != null ? admin.getOptions().getStores() : null;
    }

    private CompressedRequestJournalStore resolveStore(Stores currentStores) {
        if (directStore != null) {
            return directStore;
        }
        CompressedRequestJournalStore fromConfigured = extractCompressedStore(stores);
        return fromConfigured != null ? fromConfigured : extractCompressedStore(currentStores);
    }

    private static CompressedRequestJournalStore extractCompressedStore(Stores candidate) {
        if (candidate != null && candidate.getRequestJournalStore() instanceof CompressedRequestJournalStore c) {
            return c;
        }
        return null;
    }

    private static JournalStats fallbackStats(Stores currentStores) {
        long count = 0;
        if (currentStores != null && currentStores.getRequestJournalStore() != null) {
            count = currentStores.getRequestJournalStore().getAll().count();
        }
        return new JournalStats(count, 0, 0, 1.0, 0, 0, 0, Runtime.getRuntime().maxMemory());
    }

    private static ResponseDefinition jsonResponse(int status, String body) {
        return ResponseDefinitionBuilder.responseDefinition()
                .withStatus(status)
                .withHeader("Content-Type", JSON_CONTENT_TYPE)
                .withBody(body)
                .build();
    }

    private static ResponseDefinition errorResponse(Exception e) {
        return jsonResponse(500, "{\"error\": \"" + e.getMessage() + "\"}");
    }
}

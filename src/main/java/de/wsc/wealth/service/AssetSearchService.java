package de.wsc.wealth.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

@Service
public class AssetSearchService {

    private static final Logger log = LoggerFactory.getLogger(AssetSearchService.class);
    private static final String SEARCH_URL = "https://query2.finance.yahoo.com/v1/finance/search?q={q}&quotesCount=15&newsCount=0&enableFuzzyQuery=true";

    private final RestClient restClient;
    private final ObjectMapper objectMapper;

    public AssetSearchService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.restClient = RestClient.builder()
            .defaultHeader("User-Agent", "Mozilla/5.0")
            .build();
    }

    public Map<String, String> getQuoteDetails(String symbol) {
        try {
            String json = restClient.get()
                .uri("https://query1.finance.yahoo.com/v8/finance/chart/{symbol}?range=1d&interval=1d", symbol)
                .retrieve()
                .body(String.class);
            JsonNode meta = objectMapper.readTree(json).path("chart").path("result").get(0).path("meta");
            return Map.of("currency", meta.path("currency").asString(""));
        } catch (Exception e) {
            log.warn("Quote details fetch failed for '{}': {}", symbol, e.getMessage());
            return Map.of();
        }
    }

    private static final String ONVISTA_SEARCH_URL = "https://api.onvista.de/api/v1/instruments/search/facet?searchValue={q}";

    /**
     * ISIN for a German WKN. Yahoo can't search by WKN, so this asks onvista's (undocumented) search.
     * Empty if nothing matches exactly or the service is unavailable.
     */
    public Optional<String> findIsinByWkn(String wkn) {
        try {
            String json = restClient.get().uri(ONVISTA_SEARCH_URL, wkn).retrieve().body(String.class);
            return parseIsinForWkn(json, wkn);
        } catch (Exception e) {
            log.warn("ISIN lookup for WKN '{}' failed: {}", wkn, e.getMessage());
            return Optional.empty();
        }
    }

    /** Picks the ISIN of the hit whose WKN equals the requested one; other (fuzzy) hits are ignored. */
    static Optional<String> parseIsinForWkn(String json, String wkn) {
        return onvistaValue(json, "wkn", wkn, "isin").map(isin -> isin.toUpperCase(Locale.ROOT));
    }

    /** Picks the exchange symbol (e.g. "4GLD") of the onvista hit with exactly this ISIN. */
    static Optional<String> parseSymbolForIsin(String json, String isin) {
        return onvistaValue(json, "isin", isin, "symbol");
    }

    /**
     * onvista answers an exact match in {@code instrument} (for some securities, e.g. ETCs, only there)
     * and further hits in {@code facets[].results}.
     */
    private static Optional<String> onvistaValue(String json, String keyField, String key, String valueField) {
        try {
            JsonNode root = new tools.jackson.databind.ObjectMapper().readTree(json);
            List<JsonNode> hits = new ArrayList<>();
            hits.add(root.path("instrument"));
            for (JsonNode facet : root.path("facets")) {
                for (JsonNode hit : facet.path("results")) hits.add(hit);
            }
            for (JsonNode hit : hits) {
                String value = hit.path(valueField).asString("");
                if (!value.isBlank() && key.equalsIgnoreCase(hit.path(keyField).asString(""))) {
                    return Optional.of(value.strip());
                }
            }
        } catch (Exception e) {
            log.debug("Unparseable onvista response: {}", e.getMessage());
        }
        return Optional.empty();
    }

    public List<Map<String, String>> search(String query, String baseCurrency) {
        try {
            String json = restClient.get()
                .uri(SEARCH_URL, query)
                .retrieve()
                .body(String.class);

            JsonNode quotes = objectMapper.readTree(json).path("quotes");
            List<Map<String, String>> results = new ArrayList<>();

            for (JsonNode q : quotes) {
                String quoteType = q.path("quoteType").asString("");
                if (quoteType.isBlank() || quoteType.equals("OPTION") || quoteType.equals("FUTURE")) continue;

                Map<String, String> r = new HashMap<>();
                String exchange = q.path("exchange").asString("");
                String currency = q.path("currency").asString("");
                String longName = q.path("longname").asString("");
                String name = q.path("shortname").asString("");
                // The search usually has no currency and often no full name; the chart data has both.
                // The exchange says little about the currency (London lists many funds in USD).
                if (currency.isBlank() || longName.isBlank()) {
                    JsonNode meta = chartMeta(q.path("symbol").asString(""));
                    if (longName.isBlank()) longName = meta.path("longName").asString("");
                    if (currency.isBlank()) currency = meta.path("currency").asString("").toUpperCase(Locale.ROOT);
                }
                if (currency.isBlank()) currency = currencyForExchange(exchange);
                r.put("name", longName.isBlank() ? name : longName);
                r.put("symbol", q.path("symbol").asString(""));
                r.put("exchange", exchange);
                r.put("currency", currency);
                r.put("type", mapType(quoteType));
                r.put("category", mapCategory(quoteType));
                r.put("assetAllocation", mapAssetAllocation(r.get("name"), r.get("symbol"), quoteType, r.get("currency"), baseCurrency));
                String isin = q.path("isin").asString("");
                if (!isin.isBlank()) r.put("isin", isin);
                String dp = mapDistributionPolicy(r.get("name"), r.get("symbol"));
                if (dp != null) r.put("distributionPolicy", dp);
                results.add(r);
            }
            if (results.isEmpty()) {
                Map<String, String> direct = tryDirectSymbol(query, baseCurrency);
                if (direct.isEmpty()) direct = tryXetraSymbol(query, baseCurrency);
                if (!direct.isEmpty()) results.add(direct);
            }
            addXetraListingIfSterling(query, results, baseCurrency);
            shareDistributionPolicy(query, results);
            return results;
        } catch (Exception e) {
            log.warn("Asset search failed for '{}': {}", query, e.getMessage());
            // Fallback: try query as direct symbol
            Map<String, String> direct = tryDirectSymbol(query, baseCurrency);
            return direct.isEmpty() ? Collections.emptyList() : List.of(direct);
        }
    }

    /** The "meta" block of the chart data; empty if the symbol is unknown or the request fails. */
    private JsonNode chartMeta(String symbol) {
        if (symbol.isBlank()) return objectMapper.createObjectNode();
        try {
            String json = restClient.get()
                .uri("https://query1.finance.yahoo.com/v8/finance/chart/{symbol}?range=1d&interval=1d", symbol)
                .retrieve().body(String.class);
            return objectMapper.readTree(json).path("chart").path("result").path(0).path("meta");
        } catch (Exception e) {
            log.debug("Chart lookup failed for '{}': {}", symbol, e.getMessage());
            return objectMapper.createObjectNode();
        }
    }

    /**
     * For an ISIN, Yahoo often names only the London listing, in pounds or pence, although the security is
     * also traded in EUR. Imports take the first result, so the Xetra listing is put in front of it.
     */
    private void addXetraListingIfSterling(String query, List<Map<String, String>> results, String baseCurrency) {
        String isin = query.strip().toUpperCase(Locale.ROOT);
        if (!isin.matches("[A-Z]{2}[A-Z0-9]{9}[0-9]") || results.isEmpty()
                || !"GBP".equals(results.get(0).get("currency"))) return;
        Map<String, String> london = results.get(0);
        Optional<String> onvistaSymbol = Optional.empty();
        try {
            String json = restClient.get().uri(ONVISTA_SEARCH_URL, isin).retrieve().body(String.class);
            onvistaSymbol = parseSymbolForIsin(json, isin);
        } catch (Exception e) {
            log.warn("Symbol lookup for ISIN '{}' failed: {}", isin, e.getMessage());
        }
        xetraListing(london, onvistaSymbol, this::chartMeta).ifPresent(xetra -> {
            String type = "AKTIE".equals(xetra.get("type")) ? "EQUITY" : "";
            xetra.put("assetAllocation",
                mapAssetAllocation(xetra.get("name"), xetra.get("symbol"), type, "EUR", baseCurrency));
            results.add(0, xetra);
        });
    }

    /**
     * The EUR listing on Xetra of the security listed in London. onvista's symbol belongs to the ISIN and is
     * trusted; the London ticker may stand for something else on Xetra, so there the names must be equal.
     */
    static Optional<Map<String, String>> xetraListing(Map<String, String> london, Optional<String> onvistaSymbol,
                                                      Function<String, JsonNode> chartMeta) {
        if (onvistaSymbol.isPresent()) {
            String symbol = onvistaSymbol.get() + ".DE";
            if ("EUR".equals(chartMeta.apply(symbol).path("currency").asString(""))) {
                return Optional.of(onXetra(london, symbol));
            }
        }
        String symbol = london.getOrDefault("symbol", "").replaceFirst("\\.[A-Z]+$", "") + ".DE";
        JsonNode meta = chartMeta.apply(symbol);
        boolean sameName = meta.path("longName").asString("").equalsIgnoreCase(london.getOrDefault("name", ""));
        return "EUR".equals(meta.path("currency").asString("")) && sameName
            ? Optional.of(onXetra(london, symbol))
            : Optional.empty();
    }

    private static Map<String, String> onXetra(Map<String, String> london, String symbol) {
        Map<String, String> r = new HashMap<>(london);
        r.put("symbol", symbol);
        r.put("exchange", "GER");
        r.put("currency", "EUR");
        return r;
    }

    /**
     * Yahoo's search doesn't know every ISIN (e.g. Xetra-Gold, DE000A0S9GB0). onvista names the exchange
     * symbol, under which Yahoo lists the security on Xetra.
     */
    private Map<String, String> tryXetraSymbol(String query, String baseCurrency) {
        String isin = query.strip().toUpperCase(Locale.ROOT);
        if (!isin.matches("[A-Z]{2}[A-Z0-9]{9}[0-9]")) return Map.of();
        try {
            String json = restClient.get().uri(ONVISTA_SEARCH_URL, isin).retrieve().body(String.class);
            return parseSymbolForIsin(json, isin)
                .map(symbol -> tryDirectSymbol(symbol + ".DE", baseCurrency))
                .orElseGet(Map::of);
        } catch (Exception e) {
            log.warn("Symbol lookup for ISIN '{}' failed: {}", isin, e.getMessage());
            return Map.of();
        }
    }

    /**
     * All hits of an ISIN search are listings of the same security, so a distribution policy
     * recognised from one listing's name also applies to those whose name doesn't reveal it.
     */
    static void shareDistributionPolicy(String query, List<Map<String, String>> results) {
        if (!query.strip().toUpperCase().matches("[A-Z]{2}[A-Z0-9]{9}[0-9]")) return;
        List<String> policies = results.stream()
            .map(r -> r.get("distributionPolicy"))
            .filter(Objects::nonNull)
            .distinct()
            .toList();
        if (policies.size() == 1) {
            results.forEach(r -> r.put("distributionPolicy", policies.get(0)));
        }
    }

    private Map<String, String> tryDirectSymbol(String symbol, String baseCurrency) {
        try {
            String json = restClient.get()
                .uri("https://query1.finance.yahoo.com/v8/finance/chart/{symbol}?range=1d&interval=1d", symbol)
                .retrieve().body(String.class);
            JsonNode result = objectMapper.readTree(json).path("chart").path("result");
            if (!result.isArray() || result.size() == 0) return Map.of();
            JsonNode meta = result.get(0).path("meta");
            String sym = meta.path("symbol").asString("");
            if (sym.isBlank()) return Map.of();
            String exchange = meta.path("exchangeName").asString("");
            String currency = meta.path("currency").asString("");
            Map<String, String> r = new HashMap<>();
            r.put("name", meta.path("longName").asString(meta.path("shortName").asString(sym)));
            r.put("symbol", sym);
            r.put("exchange", exchange);
            r.put("currency", currency.isBlank() ? currencyForExchange(exchange) : currency);
            r.put("type", "SONSTIGE");
            r.put("category", "BOERSENGEHANDELT");
            r.put("assetAllocation", mapAssetAllocation(r.get("name"), r.get("symbol"), "", r.get("currency"), baseCurrency));
            String dp = mapDistributionPolicy(r.get("name"), r.get("symbol"));
            if (dp != null) r.put("distributionPolicy", dp);
            return r;
        } catch (Exception e) {
            log.debug("Direct symbol lookup failed for '{}': {}", symbol, e.getMessage());
            return Map.of();
        }
    }

    private String mapType(String quoteType) {
        return switch (quoteType) {
            case "ETF"            -> "ETF";
            case "MUTUALFUND"     -> "AKTIENFONDS";
            case "EQUITY"         -> "AKTIE";
            case "CURRENCY"       -> "WAEHRUNG";
            case "CRYPTOCURRENCY" -> "KRYPTO";
            default               -> "SONSTIGE";
        };
    }

    private String currencyForExchange(String exchange) {
        return switch (exchange) {
            case "GER", "FRA", "HAM", "HAN", "MUN", "STU", "DUS", "BER",
                 "PAR", "AMS", "MIL", "MCE", "ATH", "HEL", "LIS", "VIE" -> "EUR";
            case "LSE", "IOB"                                              -> "GBP";
            case "TOR"                                                     -> "CAD";
            case "ASX"                                                     -> "AUD";
            case "TSE", "TYO"                                              -> "JPY";
            case "HKG"                                                     -> "HKD";
            case "SHH", "SHZ"                                              -> "CNY";
            case "BSE", "NSI"                                              -> "INR";
            case "SAO"                                                     -> "BRL";
            default                                                        -> "USD";
        };
    }

    private String mapAssetAllocation(String name, String symbol, String quoteType, String currency, String baseCurrency) {
        if ("EQUITY".equals(quoteType) || "CRYPTOCURRENCY".equals(quoteType)) return "RISIKOBEHAFTET";
        String combined = ((name != null ? name : "") + " " + (symbol != null ? symbol : "")).toUpperCase();
        boolean isBond = combined.contains("BOND") || combined.contains("ANLEIHE") || combined.contains("RENTEN")
                || combined.contains("FIXED INCOME") || combined.contains("TREASUR")
                || combined.contains("AGGREGATE") || combined.contains("SOVEREIGN") || combined.contains("GILT")
                || combined.contains("OVERNIGHT") || combined.contains("MONEY MARKET") || combined.contains("GELDMARKT");
        if (isBond && baseCurrency.equals(currency)) return "RISIKOFREI";
        return "RISIKOBEHAFTET";
    }

    private String mapDistributionPolicy(String name, String symbol) {
        String combined = ((name != null ? name : "") + " " + (symbol != null ? symbol : "")).toUpperCase();
        if (combined.contains("ACC") || combined.contains("ACCUMUL") || combined.contains("THESAUR")) return "THESAURIEREND";
        if (combined.contains("DIST") || combined.contains("INCOME") || combined.contains("AUSSCH")) return "AUSSCHUETTEND";
        return null;
    }

    private String mapCategory(String quoteType) {
        return switch (quoteType) {
            case "ETF", "MUTUALFUND", "EQUITY", "CRYPTOCURRENCY" -> "BOERSENGEHANDELT";
            default -> "SONSTIGE";
        };
    }
}

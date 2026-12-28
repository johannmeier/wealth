package de.wsc.wealth.service;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AssetSearchServiceTest {

    @Test
    void shareDistributionPolicy_isinQuery_fillsListingsWithoutPolicy() {
        Map<String, String> known = listing("THESAURIEREND");
        Map<String, String> unknown = listing(null);

        AssetSearchService.shareDistributionPolicy("IE000VAHT5T0", List.of(known, unknown));

        assertThat(unknown).containsEntry("distributionPolicy", "THESAURIEREND");
    }

    @Test
    void shareDistributionPolicy_nameQuery_leavesResultsUnchanged() {
        Map<String, String> unknown = listing(null);

        AssetSearchService.shareDistributionPolicy("Vanguard", List.of(listing("THESAURIEREND"), unknown));

        assertThat(unknown).doesNotContainKey("distributionPolicy");
    }

    @Test
    void shareDistributionPolicy_contradictingPolicies_leavesResultsUnchanged() {
        Map<String, String> unknown = listing(null);

        AssetSearchService.shareDistributionPolicy("IE000VAHT5T0",
            List.of(listing("THESAURIEREND"), listing("AUSSCHUETTEND"), unknown));

        assertThat(unknown).doesNotContainKey("distributionPolicy");
    }

    @Test
    void parseIsinForWkn_exactWknHit_returnsIsin() {
        String json = "{\"facets\":[{\"results\":[{\"isin\":\"LU0000000002\",\"wkn\":\"OTHER1\"},"
            + "{\"isin\":\"LU0000000001\",\"wkn\":\"DBX1MW\"}]}]}";

        assertThat(AssetSearchService.parseIsinForWkn(json, "dbx1mw")).contains("LU0000000001");
    }

    @Test
    void parseIsinForWkn_onlyFuzzyHits_returnsEmpty() {
        String json = "{\"facets\":[{\"results\":[{\"isin\":\"LU0000000002\",\"wkn\":\"OTHER1\"}]}]}";

        assertThat(AssetSearchService.parseIsinForWkn(json, "DBX1MW")).isEmpty();
    }

    @Test
    void parseIsinForWkn_garbage_returnsEmpty() {
        assertThat(AssetSearchService.parseIsinForWkn("<html>", "DBX1MW")).isEmpty();
    }

    @Test
    void parseIsinForWkn_hitOnlyInInstrument_returnsIsin() {
        String json = "{\"facets\":[{\"results\":null}],"
            + "\"instrument\":{\"isin\":\"DE000A0S9GB0\",\"wkn\":\"A0S9GB\",\"symbol\":\"4GLD\"}}";

        assertThat(AssetSearchService.parseIsinForWkn(json, "A0S9GB")).contains("DE000A0S9GB0");
    }

    @Test
    void parseSymbolForIsin_exactIsinHit_returnsSymbol() {
        String json = "{\"instrument\":{\"isin\":\"DE000A0S9GB0\",\"symbol\":\"4GLD\"}}";

        assertThat(AssetSearchService.parseSymbolForIsin(json, "DE000A0S9GB0")).contains("4GLD");
        assertThat(AssetSearchService.parseSymbolForIsin(json, "IE00B4L5Y983")).isEmpty();
    }

    @Test
    void xetraListing_usesOnvistaSymbol() {
        var result = AssetSearchService.xetraListing(london("VALL.L", "Fund"), java.util.Optional.of("VGLA"),
            charts(Map.of("VGLA.DE", "{\"currency\":\"EUR\"}")));

        assertThat(result).hasValueSatisfying(r ->
            assertThat(r).containsEntry("symbol", "VGLA.DE").containsEntry("currency", "EUR"));
    }

    @Test
    void xetraListing_fallsBackToLondonTickerWithSameName() {
        var result = AssetSearchService.xetraListing(london("XGSD.L", "Fund"), java.util.Optional.of("DXSB"),
            charts(Map.of("XGSD.DE", "{\"currency\":\"EUR\",\"longName\":\"Fund\"}")));

        assertThat(result).hasValueSatisfying(r -> assertThat(r).containsEntry("symbol", "XGSD.DE"));
    }

    @Test
    void xetraListing_sameTickerOfAnotherSecurity_returnsEmpty() {
        var result = AssetSearchService.xetraListing(london("XGSD.L", "Fund"), java.util.Optional.empty(),
            charts(Map.of("XGSD.DE", "{\"currency\":\"EUR\",\"longName\":\"Other\"}")));

        assertThat(result).isEmpty();
    }

    private static Map<String, String> london(String symbol, String name) {
        return Map.of("symbol", symbol, "name", name, "currency", "GBP");
    }

    private static java.util.function.Function<String, tools.jackson.databind.JsonNode> charts(Map<String, String> metas) {
        return symbol -> new tools.jackson.databind.ObjectMapper().readTree(metas.getOrDefault(symbol, "{}"));
    }

    private static Map<String, String> listing(String distributionPolicy) {
        Map<String, String> r = new HashMap<>();
        if (distributionPolicy != null) r.put("distributionPolicy", distributionPolicy);
        return r;
    }
}

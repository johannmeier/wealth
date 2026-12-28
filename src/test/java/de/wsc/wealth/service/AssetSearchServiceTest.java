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

    private static Map<String, String> listing(String distributionPolicy) {
        Map<String, String> r = new HashMap<>();
        if (distributionPolicy != null) r.put("distributionPolicy", distributionPolicy);
        return r;
    }
}

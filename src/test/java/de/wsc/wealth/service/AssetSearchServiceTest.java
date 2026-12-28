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

    private static Map<String, String> listing(String distributionPolicy) {
        Map<String, String> r = new HashMap<>();
        if (distributionPolicy != null) r.put("distributionPolicy", distributionPolicy);
        return r;
    }
}

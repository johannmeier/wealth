package de.wsc.wealth.service;

import de.wsc.wealth.domain.Asset;
import de.wsc.wealth.domain.AssetQuantity;
import de.wsc.wealth.domain.Depot;
import de.wsc.wealth.repository.AssetQuantityRepository;
import de.wsc.wealth.repository.DepotRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DepotServiceTest {

    @Mock private DepotRepository depotRepository;
    @Mock private AssetQuantityRepository quantityRepository;
    @InjectMocks private DepotService depotService;

    @Test
    void getQuantities_sortsByIsinWithMissingIsinLast() {
        Depot depot = new Depot();
        when(depotRepository.findById(1L)).thenReturn(Optional.of(depot));
        when(quantityRepository.findByDepotOrderByDateDesc(depot)).thenReturn(List.of(
                position(1L, "US0000000001", "C"),
                position(2L, null, "B"),
                position(3L, "DE0000000001", "D"),
                position(4L, "", "A")));

        assertThat(depotService.getQuantities(1L))
                .extracting(q -> q.getAsset().getId())
                .containsExactly(3L, 1L, 4L, 2L);
    }

    private AssetQuantity position(Long assetId, String isin, String name) {
        Asset asset = new Asset();
        asset.setId(assetId);
        asset.setIsin(isin);
        asset.setName(name);
        AssetQuantity q = new AssetQuantity();
        q.setAsset(asset);
        return q;
    }

    @org.junit.jupiter.api.Test
    void nameMentionsBank_bankInDepotName_true() {
        assertThat(DepotService.nameMentionsBank("DKB Depot", "DKB")).isTrue();
        assertThat(DepotService.nameMentionsBank("Consors Depot", "Consorsbank")).isTrue();
        assertThat(DepotService.nameMentionsBank("mein dkb-depot", "DKB")).isTrue();
    }

    @org.junit.jupiter.api.Test
    void nameMentionsBank_bankNotInDepotName_false() {
        assertThat(DepotService.nameMentionsBank("Langfristdepot", "DKB")).isFalse();
        assertThat(DepotService.nameMentionsBank("Langfristdepot", "Bank")).isFalse();
    }
}

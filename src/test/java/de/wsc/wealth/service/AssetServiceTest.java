package de.wsc.wealth.service;

import de.wsc.wealth.domain.Asset;
import de.wsc.wealth.domain.Coin;
import de.wsc.wealth.domain.CoinMetal;
import de.wsc.wealth.domain.Depot;
import de.wsc.wealth.domain.PriceHistory;
import de.wsc.wealth.repository.AssetQuantityRepository;
import de.wsc.wealth.repository.AssetRepository;
import de.wsc.wealth.repository.CoinRepository;
import de.wsc.wealth.repository.DepotRepository;
import de.wsc.wealth.repository.PriceHistoryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AssetServiceTest {

    @Mock private AssetRepository assetRepository;
    @Mock private AssetQuantityRepository quantityRepository;
    @Mock private DepotRepository depotRepository;
    @Mock private PriceHistoryRepository priceHistoryRepository;
    @Mock private CoinRepository coinRepository;
    @Mock private de.wsc.wealth.repository.AssetCriteriaValueRepository criteriaValueRepository;

    private AssetService assetService;

    @BeforeEach
    void setUp() {
        assetService = new AssetService(assetRepository, quantityRepository, depotRepository,
                priceHistoryRepository, coinRepository, criteriaValueRepository);
    }

    @Test
    void hardDelete_removesCriteriaValuesAndPriceHistoryBeforeAsset() {
        Asset asset = new Asset();
        asset.setId(45L);
        when(assetRepository.findById(45L)).thenReturn(Optional.of(asset));
        when(quantityRepository.existsByAsset(asset)).thenReturn(false);
        when(coinRepository.existsByAsset(asset)).thenReturn(false);

        assetService.hardDelete(45L);

        var order = org.mockito.Mockito.inOrder(priceHistoryRepository, criteriaValueRepository, assetRepository);
        order.verify(priceHistoryRepository).deleteByAsset(asset);
        order.verify(criteriaValueRepository).deleteByAsset(asset);
        order.verify(assetRepository).delete(asset);
    }

    @Test
    void getEffectivePrice_withCurrentPrice_returnsCurrentPrice() {
        Asset asset = asset(1L, new BigDecimal("100.00"));

        assertThat(assetService.getEffectivePrice(asset)).isEqualByComparingTo("100.00");
    }

    @Test
    void getEffectivePrice_withoutCurrentPrice_fallsBackToLatestHistory() {
        Asset asset = asset(1L, null);
        when(priceHistoryRepository.findFirstByAssetOrderByDateDesc(asset))
                .thenReturn(Optional.of(priceHistory(asset, new BigDecimal("93.50"))));

        assertThat(assetService.getEffectivePrice(asset)).isEqualByComparingTo("93.50");
    }

    @Test
    void getEffectivePrice_withoutCurrentPriceOrHistory_returnsNull() {
        Asset asset = asset(1L, null);
        when(priceHistoryRepository.findFirstByAssetOrderByDateDesc(asset))
                .thenReturn(Optional.empty());

        assertThat(assetService.getEffectivePrice(asset)).isNull();
    }

    @Test
    void getEffectivePricesByAssetId_currentPriceTakesPrecedenceOverHistory() {
        Asset withCurrent = asset(1L, new BigDecimal("100.00"));
        Asset withoutCurrent = asset(2L, null);

        when(priceHistoryRepository.findLatestPerAsset()).thenReturn(List.of(
                priceHistory(withCurrent, new BigDecimal("42.00")),
                priceHistory(withoutCurrent, new BigDecimal("77.00"))
        ));
        when(assetRepository.findAll()).thenReturn(List.of(withCurrent, withoutCurrent));

        Map<Long, BigDecimal> prices = assetService.getEffectivePricesByAssetId();

        assertThat(prices.get(1L)).isEqualByComparingTo("100.00");
        assertThat(prices.get(2L)).isEqualByComparingTo("77.00");
    }

    @Test
    void getDepotsByAssetId_includesCoinOnlyDepot_viaMetalSpotAsset() {
        // A coin without a manually linked asset (e.g. physical bullion in a private safe) should
        // still show up under its resolved metal-spot-price asset's depot list.
        Asset spotAsset = asset(3L, null);
        spotAsset.setSymbol("GC=F");
        when(assetRepository.findAllByArchivedFalseOrderByNameAsc()).thenReturn(List.of(spotAsset));
        when(quantityRepository.findByAssetOrderByDateDesc(spotAsset)).thenReturn(List.of());
        when(assetRepository.findFirstBySymbolAndArchivedFalse("GC=F")).thenReturn(Optional.of(spotAsset));

        Depot depot = new Depot();
        depot.setId(10L);
        depot.setName("Schließfach (Privat)");
        Coin coin = new Coin();
        coin.setMetal(CoinMetal.GOLD);
        coin.setDepot(depot);
        when(coinRepository.findAllWithDepot()).thenReturn(List.of(coin));

        Map<Long, Map<Long, String>> depotsByAsset = assetService.getDepotsByAssetId();

        assertThat(depotsByAsset.get(3L)).containsEntry(10L, "Schließfach (Privat)");
    }

    @Test
    void savePrice_newestDate_updatesHistoryAndCurrentPrice() {
        Asset asset = asset(1L, new BigDecimal("100"));
        when(assetRepository.findById(1L)).thenReturn(Optional.of(asset));
        when(priceHistoryRepository.findFirstByAssetOrderByDateDesc(asset))
                .thenReturn(Optional.of(priceHistory(asset, new BigDecimal("100"))));
        when(priceHistoryRepository.findByAssetAndDate(asset, LocalDate.now())).thenReturn(Optional.empty());

        assetService.savePrice(1L, LocalDate.now(), new BigDecimal("110"));

        verify(priceHistoryRepository).save(any(PriceHistory.class));
        assertThat(asset.getCurrentPrice()).isEqualByComparingTo("110");
    }

    @Test
    void savePrice_backdated_keepsCurrentPrice() {
        Asset asset = asset(1L, new BigDecimal("100"));
        LocalDate date = LocalDate.of(2024, 6, 1);
        when(assetRepository.findById(1L)).thenReturn(Optional.of(asset));
        when(priceHistoryRepository.findFirstByAssetOrderByDateDesc(asset))
                .thenReturn(Optional.of(priceHistory(asset, new BigDecimal("100"))));
        when(priceHistoryRepository.findByAssetAndDate(asset, date)).thenReturn(Optional.empty());

        assetService.savePrice(1L, date, new BigDecimal("80"));

        verify(priceHistoryRepository).save(any(PriceHistory.class));
        assertThat(asset.getCurrentPrice()).isEqualByComparingTo("100");
    }

    @Test
    void savePrice_futureDateOrNonPositivePrice_isRejected() {
        assertThatThrownBy(() -> assetService.savePrice(1L, LocalDate.now().plusDays(1), BigDecimal.TEN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> assetService.savePrice(1L, LocalDate.now(), BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(priceHistoryRepository);
    }

    @Test
    void deletePrice_latestEntry_restoresPreviousCurrentPrice() {
        Asset asset = asset(1L, new BigDecimal("110"));
        PriceHistory wrong = priceHistory(asset, new BigDecimal("110"));
        wrong.setId(2L);
        PriceHistory previous = priceHistory(asset, new BigDecimal("100"));
        previous.setId(1L);
        when(assetRepository.findById(1L)).thenReturn(Optional.of(asset));
        when(priceHistoryRepository.findById(2L)).thenReturn(Optional.of(wrong));
        when(priceHistoryRepository.findFirstByAssetOrderByDateDesc(asset))
                .thenReturn(Optional.of(wrong), Optional.of(previous));

        assetService.deletePrice(1L, 2L);

        verify(priceHistoryRepository).delete(wrong);
        assertThat(asset.getCurrentPrice()).isEqualByComparingTo("100");
    }

    @Test
    void deletePrice_olderEntry_keepsCurrentPrice() {
        Asset asset = asset(1L, new BigDecimal("100"));
        PriceHistory older = priceHistory(asset, new BigDecimal("100"));
        older.setId(1L);
        PriceHistory latest = priceHistory(asset, new BigDecimal("100"));
        latest.setId(2L);
        when(assetRepository.findById(1L)).thenReturn(Optional.of(asset));
        when(priceHistoryRepository.findById(1L)).thenReturn(Optional.of(older));
        when(priceHistoryRepository.findFirstByAssetOrderByDateDesc(asset)).thenReturn(Optional.of(latest));

        assetService.deletePrice(1L, 1L);

        verify(priceHistoryRepository).delete(older);
        assertThat(asset.getCurrentPrice()).isEqualByComparingTo("100");
    }

    @Test
    void setWkn_trimsUppercasesAndTurnsBlankIntoNull() {
        Asset asset = new Asset();

        asset.setWkn(" a0rpwh ");
        assertThat(asset.getWkn()).isEqualTo("A0RPWH");

        asset.setWkn("  ");
        assertThat(asset.getWkn()).isNull();
    }

    private Asset asset(Long id, BigDecimal currentPrice) {
        Asset a = new Asset();
        a.setId(id);
        a.setCurrentPrice(currentPrice);
        a.setCurrency("EUR");
        return a;
    }

    private PriceHistory priceHistory(Asset asset, BigDecimal price) {
        PriceHistory h = new PriceHistory();
        h.setAsset(asset);
        h.setDate(LocalDate.of(2025, 1, 1));
        h.setPrice(price);
        h.setCurrency(asset.getCurrency());
        return h;
    }
}

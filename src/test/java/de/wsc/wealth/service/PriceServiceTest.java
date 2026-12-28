package de.wsc.wealth.service;

import de.wsc.wealth.domain.Asset;
import de.wsc.wealth.domain.PriceHistory;
import de.wsc.wealth.repository.AssetRepository;
import de.wsc.wealth.repository.PriceHistoryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PriceServiceTest {

    @Mock AssetRepository assetRepository;
    @Mock PriceHistoryRepository priceHistoryRepository;

    PriceService service;
    Asset asset;

    @BeforeEach
    void setUp() {
        service = spy(new PriceService(assetRepository, priceHistoryRepository, null));
        asset = new Asset();
        asset.setName("Bitcoin");
        asset.setSymbol("BTC-USD");
        asset.setCurrency("USD");
        when(assetRepository.findAll()).thenReturn(List.of(asset));
    }

    @Test
    void backfill_monthWithOnlyDailyEntries_getsMonthlyEntryOnFirst() {
        LocalDate firstOfThisMonth = LocalDate.now().withDayOfMonth(1);
        LocalDate lastMonth = firstOfThisMonth.minusMonths(1);
        // first month on the 1st (monthly), last month only a daily entry mid-month, this month on the 1st
        List<PriceHistory> history = List.of(
            entry(lastMonth.minusMonths(1), true),
            entry(lastMonth.plusDays(14), false),
            entry(firstOfThisMonth, true));
        when(priceHistoryRepository.findByAssetOrderByDateAsc(asset)).thenReturn(history);
        doReturn(new BigDecimal("100")).when(service).fetchHistoricalPrice("BTC-USD", lastMonth);

        service.backfillMissingMonthlyHistory();

        ArgumentCaptor<PriceHistory> saved = ArgumentCaptor.forClass(PriceHistory.class);
        verify(priceHistoryRepository).save(saved.capture());
        assertThat(saved.getValue().getDate()).isEqualTo(lastMonth);
        assertThat(saved.getValue().isMonthly()).isTrue();
        assertThat(saved.getValue().getPrice()).isEqualByComparingTo("100");
    }

    @Test
    void backfill_dailyEntryOnFirst_isFlaggedMonthlyInsteadOfDuplicated() {
        LocalDate firstOfThisMonth = LocalDate.now().withDayOfMonth(1);
        PriceHistory daily = entry(firstOfThisMonth, false);
        when(priceHistoryRepository.findByAssetOrderByDateAsc(asset)).thenReturn(List.of(daily));

        service.backfillMissingMonthlyHistory();

        assertThat(daily.isMonthly()).isTrue();
        verify(priceHistoryRepository).save(daily);
        verify(service, never()).fetchHistoricalPrice(any(), any());
    }

    @Test
    void backfill_noMonthBeforeFirstEntryIsFilled() {
        LocalDate firstOfThisMonth = LocalDate.now().withDayOfMonth(1);
        // the only entry is mid-month: nothing earlier exists, and the current month's 1st predates it
        PriceHistory only = entry(firstOfThisMonth.plusDays(1), false);
        when(priceHistoryRepository.findByAssetOrderByDateAsc(asset)).thenReturn(List.of(only));

        service.backfillMissingMonthlyHistory();

        verify(priceHistoryRepository, never()).save(any());
    }

    private PriceHistory entry(LocalDate date, boolean monthly) {
        PriceHistory h = new PriceHistory();
        h.setAsset(asset);
        h.setDate(date);
        h.setPrice(BigDecimal.ONE);
        h.setMonthly(monthly);
        return h;
    }
}

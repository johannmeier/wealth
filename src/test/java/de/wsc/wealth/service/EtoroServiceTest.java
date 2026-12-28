package de.wsc.wealth.service;

import de.wsc.wealth.domain.*;
import de.wsc.wealth.repository.*;
import de.wsc.wealth.service.EtoroService.CryptoQuote;
import de.wsc.wealth.service.EtoroService.Instrument;
import de.wsc.wealth.service.EtoroService.Portfolio;
import de.wsc.wealth.service.EtoroService.Position;
import de.wsc.wealth.service.EtoroService.SyncResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class EtoroServiceTest {

    @Mock private EtoroConfigRepository configRepository;
    @Mock private EtoroInstrumentRepository instrumentRepository;
    @Mock private BankRepository bankRepository;
    @Mock private AccountRepository accountRepository;
    @Mock private AccountBalanceRepository balanceRepository;
    @Mock private DepotRepository depotRepository;
    @Mock private AssetRepository assetRepository;
    @Mock private AssetQuantityRepository quantityRepository;
    @Mock private AssetSearchService assetSearchService;
    @Mock private PriceService priceService;
    @Mock private PlatformTransactionManager transactionManager;

    private EtoroService service;
    private Bank bank;
    private Depot depot;

    @BeforeEach
    void setUp() {
        service = new EtoroService(configRepository, instrumentRepository, bankRepository, accountRepository,
            balanceRepository, depotRepository, assetRepository, quantityRepository, assetSearchService,
            priceService, new ObjectMapper(), transactionManager);
        bank = new Bank();
        bank.setId(1L);
        bank.setName("etoro");
        depot = new Depot();
        depot.setId(2L);
        depot.setName("etoro");
        depot.setBank(bank);
    }

    private static Portfolio parse(String json) {
        return EtoroService.parsePortfolio(new ObjectMapper().readTree(json));
    }

    @Test
    void parsePortfolio_addsCopiedPositionsAndTheirCash_andMarksNonRealOnes() {
        Portfolio p = parse("""
            {"clientPortfolio":{"credit":100.5,
              "positions":[
                {"positionID":1,"instrumentID":10,"units":2,"isBuy":true,"leverage":1,"settlementTypeID":1},
                {"positionID":2,"instrumentID":11,"units":3,"isBuy":true,"leverage":5,"settlementTypeID":0},
                {"positionID":3,"instrumentID":12,"units":4,"isBuy":false,"leverage":1,"settlementTypeID":1}],
              "mirrors":[{"availableAmount":20,
                "positions":[{"positionID":4,"instrumentID":10,"units":1,"isBuy":true,"leverage":1,"settlementTypeID":1}]}]}}
            """);

        assertThat(p.cash()).isEqualByComparingTo("120.5");
        assertThat(p.positions()).extracting(Position::realAsset).containsExactly(true, false, false, true);
    }

    @Test
    void parsePortfolio_withoutPortfolio_throws() {
        assertThatThrownBy(() -> parse("{}")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void yahooSymbol_translatesSuffixesAndCrypto() {
        assertThat(EtoroService.yahooSymbol("ASML.NV", 5, "EUR")).isEqualTo("ASML.AS");
        assertThat(EtoroService.yahooSymbol("VWCE.DE", 6, "EUR")).isEqualTo("VWCE.DE");
        assertThat(EtoroService.yahooSymbol("BTC", 10, "EUR")).isEqualTo("BTC-EUR");
    }

    @Test
    void sync_withoutUserKey_throwsEvenIfTheApiKeyIsStored() {
        EtoroConfig config = new EtoroConfig();
        config.setApiKey("public");
        when(configRepository.findAll()).thenReturn(List.of(config));

        assertThatThrownBy(() -> service.sync(null, " ", null, "EUR")).isInstanceOf(IllegalStateException.class);
        verify(configRepository, never()).save(any());
    }

    private void existingBankAndDepot() {
        when(bankRepository.findById(1L)).thenReturn(Optional.of(bank));
        when(depotRepository.findByBankIdOrderByNameAsc(1L)).thenReturn(List.of(depot));
        when(accountRepository.findByBankIdOrderByAccountNumberAsc(1L)).thenReturn(Collections.emptyList());
        when(accountRepository.save(any(Account.class))).thenAnswer(i -> i.getArgument(0));
    }

    private static Asset asset(long id, String symbol) {
        Asset a = new Asset();
        a.setId(id);
        a.setName(symbol);
        a.setSymbol(symbol);
        return a;
    }

    @Test
    void persist_sumsPositionsIntoTheAssetWithTheSameSymbol() {
        existingBankAndDepot();
        Asset apple = asset(5L, "AAPL");
        when(assetRepository.findFirstBySymbolAndArchivedFalse("AAPL")).thenReturn(Optional.of(apple));

        SyncResult result = service.persist(new EtoroConfig(), 1L,
            new Portfolio(new BigDecimal("50"), List.of(
                new Position(1, 10, new BigDecimal("2"), true),
                new Position(2, 10, new BigDecimal("1.5"), true))),
            Map.of(10L, new Instrument(10, "Apple", "AAPL", 5)), Map.of());

        ArgumentCaptor<AssetQuantity> quantity = ArgumentCaptor.forClass(AssetQuantity.class);
        verify(quantityRepository).save(quantity.capture());
        assertThat(quantity.getValue().getQuantity()).isEqualByComparingTo("3.5");
        assertThat(result.newAccounts()).containsExactly("eToro USD");
        assertThat(result.unassigned()).isEmpty();
    }

    @Test
    void persist_searchHitWithAnotherName_leavesInstrumentUnassigned() {
        existingBankAndDepot();
        when(assetSearchService.search("ABC", "EUR"))
            .thenReturn(List.of(Map.of("symbol", "ABC", "name", "Other Corp")));

        SyncResult result = service.persist(new EtoroConfig(), 1L,
            new Portfolio(BigDecimal.ZERO, List.of(new Position(1, 10, BigDecimal.ONE, true))),
            Map.of(10L, new Instrument(10, "Abc Inc", "ABC", 5)), Map.of());

        assertThat(result.unassigned()).containsExactly("ABC");
        verify(assetRepository, never()).save(any());
        verify(quantityRepository, never()).save(any());
    }

    @Test
    void persist_securityNoLongerReported_isRecordedAsSold() {
        existingBankAndDepot();
        EtoroInstrument sold = new EtoroInstrument(10);
        sold.setAssetId(5L);
        sold.setSynced(true);
        when(instrumentRepository.findAll()).thenReturn(List.of(sold));
        Asset apple = asset(5L, "AAPL");
        when(assetRepository.findById(5L)).thenReturn(Optional.of(apple));
        AssetQuantity held = new AssetQuantity();
        held.setQuantity(BigDecimal.TEN);
        when(quantityRepository.findFirstByAssetAndDepotOrderByDateDesc(apple, depot)).thenReturn(Optional.of(held));

        SyncResult result = service.persist(new EtoroConfig(), 1L,
            new Portfolio(BigDecimal.ZERO, Collections.emptyList()), Map.of(), Map.of());

        assertThat(result.changedPositions()).hasSize(1);
        assertThat(result.changedPositions().get(0).newQuantity()).isEqualByComparingTo("0");
        assertThat(sold.isSynced()).isFalse();
    }

    @Test
    void fetchCryptoQuotes_usesTheCurrencyAndFallsBackToUsd() {
        when(priceService.fetchPrice("BTC-CHF")).thenReturn(BigDecimal.TEN);
        when(priceService.fetchPrice("ABC-CHF")).thenThrow(new IllegalStateException("unknown"));
        when(priceService.fetchPrice("ABC-USD")).thenReturn(BigDecimal.ONE);

        var quotes = service.fetchCryptoQuotes(List.of(new Instrument(1, "Bitcoin", "BTC", 10),
            new Instrument(2, "Abc", "ABC", 10), new Instrument(3, "Apple", "AAPL", 5)), "chf");

        assertThat(quotes).containsOnly(
            Map.entry(1L, new CryptoQuote("BTC-CHF", "CHF", BigDecimal.TEN)),
            Map.entry(2L, new CryptoQuote("ABC-USD", "USD", BigDecimal.ONE)));
    }

    @Test
    void persist_switchesAUsdCryptocurrencyToTheCurrency() {
        existingBankAndDepot();
        Asset bitcoin = asset(5L, "BTC-USD");
        bitcoin.setName("Bitcoin USD");
        bitcoin.setCurrency("USD");
        when(assetRepository.findFirstBySymbolAndArchivedFalse("BTC-EUR")).thenReturn(Optional.empty());
        when(assetRepository.findFirstByArchivedTrueAndSymbol("BTC-EUR")).thenReturn(Optional.empty());
        when(assetRepository.findFirstBySymbolAndArchivedFalse("BTC-USD")).thenReturn(Optional.of(bitcoin));

        service.persist(new EtoroConfig(), 1L,
            new Portfolio(BigDecimal.ZERO, List.of(new Position(1, 10, BigDecimal.ONE, true))),
            Map.of(10L, new Instrument(10, "Bitcoin", "BTC", 10)),
            Map.of(10L, new CryptoQuote("BTC-EUR", "EUR", BigDecimal.TEN)));

        assertThat(bitcoin.getSymbol()).isEqualTo("BTC-EUR");
        assertThat(bitcoin.getCurrency()).isEqualTo("EUR");
        assertThat(bitcoin.getName()).isEqualTo("Bitcoin EUR");
        assertThat(bitcoin.getCurrentPrice()).isEqualByComparingTo("10");
        verify(priceService).updatePrice(bitcoin);
    }
}

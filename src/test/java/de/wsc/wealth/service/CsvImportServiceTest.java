package de.wsc.wealth.service;

import de.wsc.wealth.domain.Asset;
import de.wsc.wealth.domain.AssetQuantity;
import de.wsc.wealth.domain.Depot;
import de.wsc.wealth.repository.AssetQuantityRepository;
import de.wsc.wealth.repository.AssetRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CsvImportServiceTest {

    private static final String CONSORS_CSV = "\uFEFFDepot;Inhaber;Portfolio Ansicht;Exportdatum\n"
        + "123456789;Max Mustermann;Kompakt;28.12.2026, 10:45:12\n"
        + "\n"
        + "Gesamtdepot\n"
        + "Gesamtdepotwert (EUR);Entwicklung seit Kauf (EUR)\n"
        + "1.000,00;100,00\n"
        + "Positionen\n"
        + "Name;WKN;Gattung;Stück/Nominal;Einstandskurs inkl. NK;Kurs\n"
        + "X(IE)-MSCI WORLD 1C;A1XB5U;ETF;1.143,0582;88,873865;144,455\n"
        + "INVESTOR B (FRIA)  O.N.;A3CMTG;Aktie;224,00;8,93308;37,97\n";

    @Mock AssetRepository assetRepository;
    @Mock AssetQuantityRepository quantityRepository;
    @Mock AssetSearchService assetSearchService;

    CsvImportService service;
    Depot depot;

    @BeforeEach
    void setUp() {
        service = new CsvImportService(assetRepository, quantityRepository, assetSearchService);
        depot = new Depot();
        depot.setName("Consorsbank Depot");
    }

    @Test
    void detectFormat_consorsDepot_returnsConsors() {
        assertThat(CsvImportService.detectFormat(depot)).isEqualTo("consors");
    }

    @Test
    void importConsors_knownAsset_matchedByWknAndQuantityWritten() throws IOException {
        Asset world = asset("A1XB5U", "World");
        Asset investor = asset("A3CMTG", "Investor");
        when(assetRepository.findFirstByWknAndArchivedFalse("A1XB5U")).thenReturn(Optional.of(world));
        when(assetRepository.findFirstByWknAndArchivedFalse("A3CMTG")).thenReturn(Optional.of(investor));
        when(quantityRepository.findFirstByAssetAndDepotOrderByDateDesc(any(), any())).thenReturn(Optional.empty());
        when(quantityRepository.findByAssetAndDepotAndDate(any(), any(), any())).thenReturn(Optional.empty());

        CsvImportService.ImportResult result = service.importConsors(stream(CONSORS_CSV), depot);

        ArgumentCaptor<AssetQuantity> saved = ArgumentCaptor.forClass(AssetQuantity.class);
        verify(quantityRepository, org.mockito.Mockito.times(2)).save(saved.capture());
        assertThat(saved.getAllValues()).extracting(AssetQuantity::getQuantity)
            .usingComparatorForType(BigDecimal::compareTo, BigDecimal.class)
            .containsExactly(new BigDecimal("1143.0582"), new BigDecimal("224.00"));
        assertThat(result.positionsUpdated()).isEqualTo(2);
        assertThat(result.newAssets()).isEmpty();
    }

    @Test
    void importConsors_unchangedQuantity_isNotWritten() throws IOException {
        Asset world = asset("A1XB5U", "World");
        Asset investor = asset("A3CMTG", "Investor");
        when(assetRepository.findFirstByWknAndArchivedFalse("A1XB5U")).thenReturn(Optional.of(world));
        when(assetRepository.findFirstByWknAndArchivedFalse("A3CMTG")).thenReturn(Optional.of(investor));
        AssetQuantity q1 = quantity("1143.0582");
        AssetQuantity q2 = quantity("224");
        when(quantityRepository.findFirstByAssetAndDepotOrderByDateDesc(world, depot)).thenReturn(Optional.of(q1));
        when(quantityRepository.findFirstByAssetAndDepotOrderByDateDesc(investor, depot)).thenReturn(Optional.of(q2));

        CsvImportService.ImportResult result = service.importConsors(stream(CONSORS_CSV), depot);

        assertThat(result.changed()).isEmpty();
        verify(quantityRepository, never()).save(any());
    }

    @Test
    void importConsors_unknownWkn_isSkippedAndNoAssetCreated() throws IOException {
        String csv = "Name;WKN;Gattung;Stück/Nominal\nNeu ETF;ETF999;ETF;10,5\n";
        when(assetRepository.findFirstByWknAndArchivedFalse("ETF999")).thenReturn(Optional.empty());
        when(assetRepository.findFirstByArchivedTrueAndWkn("ETF999")).thenReturn(Optional.empty());
        when(assetSearchService.findIsinByWkn("ETF999")).thenReturn(Optional.empty());

        CsvImportService.ImportResult result = service.importConsors(stream(csv), depot);

        assertThat(result.skipped()).hasSize(1);
        assertThat(result.skipped().get(0)).contains("Neu ETF").contains("ETF999");
        assertThat(result.newAssets()).isEmpty();
        assertThat(result.changed()).isEmpty();
        verify(assetRepository, never()).save(any());
        verify(quantityRepository, never()).save(any());
    }

    @Test
    void importConsors_unknownWknResolvedToExistingIsin_assignsWknAndImports() throws IOException {
        String csv = "Name;WKN;Gattung;Stück/Nominal\nNeu ETF;ETF999;ETF;10,5\n";
        Asset existing = asset(null, "Existing");
        when(assetRepository.findFirstByWknAndArchivedFalse("ETF999")).thenReturn(Optional.empty());
        when(assetRepository.findFirstByArchivedTrueAndWkn("ETF999")).thenReturn(Optional.empty());
        when(assetSearchService.findIsinByWkn("ETF999")).thenReturn(Optional.of("LU0000000001"));
        when(assetRepository.findFirstByIsinAndArchivedFalse("LU0000000001")).thenReturn(Optional.of(existing));
        when(quantityRepository.findFirstByAssetAndDepotOrderByDateDesc(any(), any())).thenReturn(Optional.empty());
        when(quantityRepository.findByAssetAndDepotAndDate(any(), any(), any())).thenReturn(Optional.empty());

        CsvImportService.ImportResult result = service.importConsors(stream(csv), depot);

        assertThat(existing.getWkn()).isEqualTo("ETF999");
        verify(assetRepository).save(existing);
        assertThat(result.positionsUpdated()).isEqualTo(1);
        assertThat(result.skipped()).isEmpty();
    }

    @Test
    void importConsors_resolvedIsinWithoutExistingAsset_createsAssetWithWkn() throws IOException {
        String csv = "Name;WKN;Gattung;Stück/Nominal\nNeu ETF;ETF999;ETF;10,5\n";
        when(assetRepository.findFirstByWknAndArchivedFalse("ETF999")).thenReturn(Optional.empty());
        when(assetRepository.findFirstByArchivedTrueAndWkn("ETF999")).thenReturn(Optional.empty());
        when(assetSearchService.findIsinByWkn("ETF999")).thenReturn(Optional.of("LU0000000001"));
        when(assetRepository.findFirstByIsinAndArchivedFalse("LU0000000001")).thenReturn(Optional.empty());
        when(assetRepository.findFirstByArchivedTrueAndIsin("LU0000000001")).thenReturn(Optional.empty());
        when(assetSearchService.search("LU0000000001", "EUR")).thenReturn(java.util.List.of(
            java.util.Map.of("name", "Neu ETF Long", "symbol", "NEU.DE", "currency", "EUR")));
        when(assetRepository.save(any(Asset.class))).thenAnswer(i -> i.getArgument(0));
        when(quantityRepository.findFirstByAssetAndDepotOrderByDateDesc(any(), any())).thenReturn(Optional.empty());
        when(quantityRepository.findByAssetAndDepotAndDate(any(), any(), any())).thenReturn(Optional.empty());

        CsvImportService.ImportResult result = service.importConsors(stream(csv), depot);

        ArgumentCaptor<Asset> saved = ArgumentCaptor.forClass(Asset.class);
        verify(assetRepository, org.mockito.Mockito.atLeastOnce()).save(saved.capture());
        Asset created = saved.getAllValues().get(saved.getAllValues().size() - 1);
        assertThat(created.getIsin()).isEqualTo("LU0000000001");
        assertThat(created.getWkn()).isEqualTo("ETF999");
        assertThat(created.getName()).isEqualTo("Neu ETF Long");
        assertThat(result.newAssets()).containsExactly("LU0000000001");
        assertThat(result.positionsUpdated()).isEqualTo(1);
        assertThat(result.skipped()).isEmpty();
    }

    @Test
    void importConsors_invalidQuantity_isSkipped() throws IOException {
        String csv = "Name;WKN;Gattung;Stück/Nominal\nKaputt;BAD123;ETF;abc\n";

        CsvImportService.ImportResult result = service.importConsors(stream(csv), depot);

        assertThat(result.skipped()).hasSize(1);
        assertThat(result.changed()).isEmpty();
    }

    @Test
    void importConsors_missingHeader_throws() {
        assertThatThrownBy(() -> service.importConsors(stream("a;b\n1;2\n"), depot))
            .isInstanceOf(IllegalArgumentException.class);
    }

    private static Asset asset(String wkn, String name) {
        Asset a = new Asset();
        a.setWkn(wkn);
        a.setName(name);
        return a;
    }

    private static AssetQuantity quantity(String value) {
        AssetQuantity q = new AssetQuantity();
        q.setQuantity(new BigDecimal(value));
        return q;
    }

    private static ByteArrayInputStream stream(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }
}

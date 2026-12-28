package de.wsc.wealth.service;

import de.wsc.wealth.domain.*;
import de.wsc.wealth.dto.ChangedPosition;
import de.wsc.wealth.repository.AssetQuantityRepository;
import de.wsc.wealth.repository.AssetRepository;
import de.wsc.wealth.repository.BankRepository;
import de.wsc.wealth.repository.DepotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Function;

@Service
public class CsvImportService {

    /** CSV format matching the depot's or its bank's name, or null if no import is available for it. */
    public static String detectFormat(Depot depot) {
        String name = (depot.getName() + " " +
                       (depot.getBank() != null ? depot.getBank().getName() : "")).toLowerCase();
        if (name.contains("dkb") || name.contains("deutsche kreditbank")) return "dkb";
        if (name.contains("fondsdepot") || name.contains("fonds depot") || name.contains("fdb")) return "fdb";
        if (name.contains("consors")) return "consors";
        return null;
    }

    private static final Logger log = LoggerFactory.getLogger(CsvImportService.class);

    public record ImportResult(List<ChangedPosition> changed, List<String> newAssets, List<String> skipped) {
        public int positionsUpdated() { return changed.size(); }
    }

    private final AssetRepository assetRepository;
    private final AssetQuantityRepository quantityRepository;
    private final AssetSearchService assetSearchService;
    private final DepotRepository depotRepository;
    private final BankRepository bankRepository;

    public CsvImportService(AssetRepository assetRepository,
                            AssetQuantityRepository quantityRepository,
                            AssetSearchService assetSearchService,
                            DepotRepository depotRepository,
                            BankRepository bankRepository) {
        this.depotRepository = depotRepository;
        this.bankRepository = bankRepository;
        this.assetRepository = assetRepository;
        this.quantityRepository = quantityRepository;
        this.assetSearchService = assetSearchService;
    }

    public ImportResult importDkb(InputStream in, Depot depot) throws IOException {
        DkbFile file = parseDkb(in);
        return persist(file.positions(), depot, file.skipped(), withWkn(file.wkns()));
    }

    /** A parsed DKB export: the depot number from its rows and the positions by ISIN. */
    private record DkbFile(String depotNumber, Map<String, BigDecimal> positions,
                           Map<String, String> wkns, List<String> skipped) {}

    /**
     * Imports a DKB export into the depot with the file's depot number. The depot is found by its depot
     * number (or by a name equal to the number); if none exists, it is created, together with the DKB bank
     * if there is no bank of that name yet. Unknown securities are created as for every CSV import.
     */
    public AutoImportResult importDkbCreatingDepot(InputStream in) throws IOException {
        DkbFile file = parseDkb(in);
        String number = file.depotNumber();
        if (number == null || number.isBlank()) {
            throw new IllegalArgumentException("DKB CSV: Depotnummer nicht gefunden.");
        }
        return importCreatingDepot(number, "dkb", "DKB",
            depot -> persist(file.positions(), depot, file.skipped(), withWkn(file.wkns())));
    }

    private DkbFile parseDkb(InputStream in) throws IOException {
        // Semicolon-separated, UTF-8 (with BOM), quoted fields
        // Header: Datum der Erstellung;Depotnummer;Wertpapierbezeichnung;WKN;ISIN;Einstiegskurs;Bewertungskurs;Stückzahl;...
        Map<String, BigDecimal> positions = new LinkedHashMap<>();
        Map<String, String> wkns = new HashMap<>();
        List<String> skipped = new ArrayList<>();
        String depotNumber = null;

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String headerLine = reader.readLine();
            if (headerLine == null) return new DkbFile(null, positions, wkns, skipped);
            if (headerLine.startsWith("﻿")) headerLine = headerLine.substring(1);

            List<String> headers = parseCsvLine(headerLine, ';');
            int numberIdx = headers.indexOf("Depotnummer");
            int isinIdx = headers.indexOf("ISIN");
            int qtyIdx  = headers.indexOf("Stückzahl");
            int wknIdx  = headers.indexOf("WKN");
            if (isinIdx < 0 || qtyIdx < 0) {
                throw new IllegalArgumentException("DKB CSV: Spalten ISIN oder Stückzahl nicht gefunden.");
            }

            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                List<String> fields = parseCsvLine(line, ';');
                if (fields.size() <= Math.max(isinIdx, qtyIdx)) continue;
                String isin = fields.get(isinIdx).trim();
                String qtyRaw = fields.get(qtyIdx).trim();
                if (depotNumber == null && numberIdx >= 0 && fields.size() > numberIdx
                        && !fields.get(numberIdx).isBlank()) {
                    depotNumber = fields.get(numberIdx).trim();
                }
                if (isin.isBlank() || qtyRaw.isBlank()) continue;
                if (wknIdx >= 0 && fields.size() > wknIdx && !fields.get(wknIdx).isBlank()) {
                    wkns.put(isin, fields.get(wknIdx).trim());
                }
                try {
                    positions.put(isin, parseGermanNumber(qtyRaw));
                } catch (NumberFormatException e) {
                    skipped.add(isin + " (ungültige Menge: " + qtyRaw + ")");
                }
            }
        }
        return new DkbFile(depotNumber, positions, wkns, skipped);
    }

    public ImportResult importFdb(InputStream in, Depot depot) throws IOException {
        // Semicolon-separated, ISO-8859-1
        // Header: Wertpapier;ISIN;WKN;KAG;Produkt;Unterkontonummer;akt. Preis;Datum;Dev. Kurs;Stück;...
        Map<String, BigDecimal> positions = new LinkedHashMap<>();
        Map<String, String> wkns = new HashMap<>();
        List<String> skipped = new ArrayList<>();

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(in, Charset.forName("ISO-8859-1")))) {
            String headerLine = reader.readLine();
            if (headerLine == null) return new ImportResult(Collections.emptyList(), Collections.emptyList(), Collections.emptyList());

            List<String> headers = parseCsvLine(headerLine, ';');
            int isinIdx = headers.indexOf("ISIN");
            int wknIdx = headers.indexOf("WKN");
            // "Stück" may contain umlauts differently depending on encoding — match by prefix
            int qtyIdx = -1;
            for (int i = 0; i < headers.size(); i++) {
                if (headers.get(i).trim().toLowerCase().startsWith("st")) {
                    // match "Stück" / "Stueck" / "St?ck"
                    String h = headers.get(i).trim();
                    if (h.length() >= 2 && h.charAt(0) == 'S' && h.charAt(1) == 't') {
                        qtyIdx = i;
                        break;
                    }
                }
            }
            if (isinIdx < 0 || qtyIdx < 0) {
                throw new IllegalArgumentException("FondsDepotBank CSV: Spalten ISIN oder Stück nicht gefunden.");
            }

            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                List<String> fields = parseCsvLine(line, ';');
                if (fields.size() <= Math.max(isinIdx, qtyIdx)) continue;
                String isin = fields.get(isinIdx).trim();
                String qtyRaw = fields.get(qtyIdx).trim();
                // FDB encodes quantity like "188,201 Stück" — strip trailing unit
                qtyRaw = qtyRaw.replaceAll("[^0-9.,].*", "").trim();
                if (isin.isBlank() || qtyRaw.isBlank()) continue;
                if (wknIdx >= 0 && fields.size() > wknIdx && !fields.get(wknIdx).isBlank()) {
                    wkns.put(isin, fields.get(wknIdx).trim());
                }
                try {
                    positions.put(isin, parseGermanNumber(qtyRaw));
                } catch (NumberFormatException e) {
                    skipped.add(isin + " (ungültige Menge: " + qtyRaw + ")");
                }
            }
        }
        return persist(positions, depot, skipped, withWkn(wkns));
    }

    /** A parsed Consorsbank export: the depot number from its header and the positions by WKN. */
    private record ConsorsFile(String depotNumber, Map<String, BigDecimal> positions,
                               Map<String, String> names, List<String> skipped) {}

    /** Outcome of an import that finds or creates the depot itself. */
    public record AutoImportResult(ImportResult result, Depot depot, boolean depotCreated, String createdBank) {}

    /** Imports a Consorsbank export into the given depot, after checking that the file's depot number fits it. */
    public ImportResult importConsors(InputStream in, Depot depot) throws IOException {
        ConsorsFile file = parseConsors(in);
        verifyDepotNumber(file.depotNumber(), depot);
        return persistConsors(file, depot);
    }

    /**
     * Imports a Consorsbank export into the depot with the file's depot number. The depot is found by its
     * depot number (or by a name equal to the number); if none exists, it is created, together with the
     * Consorsbank bank if there is no bank of that name yet.
     */
    public AutoImportResult importConsorsCreatingDepot(InputStream in) throws IOException {
        ConsorsFile file = parseConsors(in);
        String number = file.depotNumber();
        if (number == null || number.isBlank()) {
            throw new IllegalArgumentException("Consorsbank CSV: Depotnummer nicht gefunden.");
        }
        return importCreatingDepot(number, "consors", "Consorsbank", depot -> persistConsors(file, depot));
    }

    /**
     * Finds the depot by its number (or a name equal to the number) or creates it, with the bank (found by a
     * name containing {@code bankKeyword}, else created as {@code bankName}), then runs the import into it.
     */
    private AutoImportResult importCreatingDepot(String number, String bankKeyword, String bankName,
                                                 Function<Depot, ImportResult> importer) {
        Optional<Depot> existing = depotRepository.findFirstByDepotNumber(number)
            .or(() -> depotRepository.findAll().stream()
                .filter(d -> d.getName() != null && number.equals(d.getName().strip()))
                .findFirst());
        Depot depot;
        boolean depotCreated = false;
        String createdBank = null;
        if (existing.isPresent()) {
            depot = existing.get();
            if (depot.getDepotNumber() == null) {
                depot.setDepotNumber(number);
                depot = depotRepository.save(depot);
            }
        } else {
            Bank bank = bankRepository.findAll().stream()
                .filter(b -> b.getName() != null && b.getName().toLowerCase(Locale.ROOT).contains(bankKeyword))
                .findFirst().orElse(null);
            if (bank == null) {
                bank = new Bank();
                bank.setName(bankName);
                bank = bankRepository.save(bank);
                createdBank = bank.getName();
                log.info("Bank {} angelegt", bank.getName());
            }
            depot = new Depot();
            depot.setName(number);
            depot.setDepotNumber(number);
            depot.setBank(bank);
            depot = depotRepository.save(depot);
            depotCreated = true;
            log.info("Depot {} bei {} angelegt", number, bank.getName());
        }
        return new AutoImportResult(importer.apply(depot), depot, depotCreated, createdBank);
    }

    /**
     * The depot must be the one the file was exported from. A depot with a number has to match it; one
     * without takes the number over (the first import fixes it), unless its name is a different number.
     */
    private void verifyDepotNumber(String fileNumber, Depot depot) {
        if (fileNumber == null || fileNumber.isBlank()) return;
        String own = depot.getDepotNumber();
        if (own != null) {
            if (!own.equals(fileNumber)) {
                throw new IllegalArgumentException("Die Depotnummer in der Datei (" + fileNumber
                    + ") passt nicht zum Depot \"" + depot.getName() + "\" (Depotnummer " + own + ").");
            }
            return;
        }
        String name = depot.getName() == null ? "" : depot.getName().strip();
        if (name.matches("\\d+") && !name.equals(fileNumber)) {
            throw new IllegalArgumentException("Die Depotnummer in der Datei (" + fileNumber
                + ") passt nicht zum Depot \"" + depot.getName() + "\".");
        }
        depot.setDepotNumber(fileNumber);
        depotRepository.save(depot);
        log.info("Depotnummer {} am Depot {} gespeichert", fileNumber, depot.getName());
    }

    /**
     * Consorsbank "Depotübersicht" export (UTF-8 with BOM, semicolon-separated). It starts with the line
     * {@code Depot;Inhaber;...} and the depot number, then a few summary lines, followed by a "Positionen"
     * section whose header row is {@code Name;WKN;Gattung;Stück/Nominal;...}. The export has no ISIN, so
     * securities are matched by WKN.
     */
    private ConsorsFile parseConsors(InputStream in) throws IOException {
        Map<String, BigDecimal> positions = new LinkedHashMap<>();
        Map<String, String> names = new HashMap<>();
        List<String> skipped = new ArrayList<>();
        String depotNumber = null;

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            int wknIdx = -1, qtyIdx = -1, nameIdx = -1;
            boolean numberNext = false;
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("\uFEFF")) line = line.substring(1);
                List<String> fields = parseCsvLine(line, ';');
                if (wknIdx < 0) {
                    if (numberNext) {
                        numberNext = false;
                        if (!fields.get(0).isBlank()) depotNumber = fields.get(0).trim();
                        continue;
                    }
                    if (fields.size() > 1 && "Depot".equals(fields.get(0).trim()) && fields.contains("Inhaber")) {
                        numberNext = true;
                        continue;
                    }
                    // Skip the summary lines until the positions header row
                    int w = fields.indexOf("WKN");
                    int q = -1;
                    for (int i = 0; i < fields.size(); i++) {
                        if (fields.get(i).trim().startsWith("Stück")) { q = i; break; }
                    }
                    if (w >= 0 && q >= 0) { wknIdx = w; qtyIdx = q; nameIdx = fields.indexOf("Name"); }
                    continue;
                }
                if (line.isBlank()) break; // end of the positions section
                if (fields.size() <= Math.max(wknIdx, qtyIdx)) continue;
                String wkn = fields.get(wknIdx).trim().toUpperCase(Locale.ROOT);
                String qtyRaw = fields.get(qtyIdx).trim();
                if (wkn.isBlank() || qtyRaw.isBlank()) continue;
                try {
                    positions.merge(wkn, parseGermanNumber(qtyRaw), BigDecimal::add);
                    if (nameIdx >= 0 && nameIdx < fields.size()) names.putIfAbsent(wkn, fields.get(nameIdx).trim());
                } catch (NumberFormatException e) {
                    skipped.add(wkn + " (ungültige Menge: " + qtyRaw + ")");
                }
            }
            if (wknIdx < 0) {
                throw new IllegalArgumentException("Consorsbank CSV: Spalten WKN oder Stück/Nominal nicht gefunden.");
            }
        }
        return new ConsorsFile(depotNumber, positions, names, skipped);
    }

    private ImportResult persistConsors(ConsorsFile file, Depot depot) {
        List<String> skipped = file.skipped();
        return persist(file.positions(), depot, skipped, (wkn, newAssets) -> findByWkn(wkn, newAssets).orElseGet(() -> {
            String name = file.names().get(wkn);
            skipped.add((name != null && !name.isBlank() ? name + " " : "") + "(WKN " + wkn
                + ": keine ISIN gefunden, bitte WKN beim Wertpapier eintragen)");
            return null;
        }));
    }

    private Asset findOrCreateByIsin(String isin, List<String> newAssets) {
        return assetRepository.findFirstByIsinAndArchivedFalse(isin)
            .or(() -> assetRepository.findFirstByArchivedTrueAndIsin(isin))
            .orElseGet(() -> createAsset(isin, newAssets));
    }

    /** Resolves by ISIN and fills in the file's WKN where the security has none yet. */
    private BiFunction<String, List<String>, Asset> withWkn(Map<String, String> wkns) {
        return (isin, newAssets) -> {
            Asset asset = findOrCreateByIsin(isin, newAssets);
            String wkn = wkns.get(isin);
            if (wkn != null && asset.getWkn() == null) {
                asset.setWkn(wkn);
                assetRepository.save(asset);
            }
            return asset;
        };
    }

    /**
     * An unknown WKN is resolved to an ISIN (onvista), because Yahoo can't search by WKN. The ISIN decides:
     * an existing security with it gets the WKN assigned, and if there is none, one is created from the
     * ISIN (Yahoo search, as for the other formats). Without an ISIN nothing is created, since a guessed
     * security would duplicate an existing one; the position is skipped and the WKN can be entered by hand.
     */
    private Optional<Asset> findByWkn(String wkn, List<String> newAssets) {
        Optional<Asset> byWkn = assetRepository.findFirstByWknAndArchivedFalse(wkn)
            .or(() -> assetRepository.findFirstByArchivedTrueAndWkn(wkn));
        if (byWkn.isPresent()) return byWkn;

        Optional<String> isin = assetSearchService.findIsinByWkn(wkn);
        if (isin.isEmpty()) return Optional.empty();

        Asset asset = findOrCreateByIsin(isin.get(), newAssets);
        if (asset.getWkn() == null) {
            asset.setWkn(wkn);
            assetRepository.save(asset);
            log.info("WKN {} dem Wertpapier {} zugeordnet", wkn, isin.get());
        }
        return Optional.of(asset);
    }

    private ImportResult persist(Map<String, BigDecimal> positions, Depot depot, List<String> skipped,
                                 BiFunction<String, List<String>, Asset> resolver) {
        LocalDate today = LocalDate.now();
        List<ChangedPosition> changed = new ArrayList<>();
        List<String> newAssets = new ArrayList<>();

        for (Map.Entry<String, BigDecimal> entry : positions.entrySet()) {
            String isin = entry.getKey();
            BigDecimal newQty = entry.getValue().multiply(depot.getOwnershipFactor());

            Asset asset = resolver.apply(isin, newAssets);
            if (asset == null) continue;

            BigDecimal oldQty = quantityRepository
                .findFirstByAssetAndDepotOrderByDateDesc(asset, depot)
                .map(AssetQuantity::getQuantity)
                .orElse(null);

            if (oldQty == null || oldQty.compareTo(newQty) != 0) {
                AssetQuantity q = quantityRepository.findByAssetAndDepotAndDate(asset, depot, today)
                    .orElseGet(() -> {
                        AssetQuantity aq = new AssetQuantity();
                        aq.setAsset(asset);
                        aq.setDepot(depot);
                        aq.setDate(today);
                        return aq;
                    });
                q.setQuantity(newQty);
                quantityRepository.save(q);
                changed.add(new ChangedPosition(asset.getName(), isin, oldQty, newQty));
            }
        }
        return new ImportResult(changed, newAssets, skipped);
    }

    private Asset createAsset(String isin, List<String> newAssets) {
        Asset a = new Asset();
        a.setIsin(isin);
        try {
            var results = assetSearchService.search(isin, "EUR");
            if (!results.isEmpty()) {
                var r = results.get(0);
                a.setName(r.getOrDefault("name", isin));
                String sym = r.get("symbol");
                if (sym != null && !sym.isBlank()) a.setSymbol(sym);
                a.setCurrency(r.getOrDefault("currency", "EUR"));
            } else {
                a.setName(isin);
                a.setCurrency("EUR");
            }
        } catch (Exception e) {
            log.warn("Yahoo Finance Suche fehlgeschlagen für ISIN {}: {}", isin, e.getMessage());
            a.setName(isin);
            a.setCurrency("EUR");
        }
        Asset saved = assetRepository.save(a);
        newAssets.add(isin);
        log.info("Neues Wertpapier aus CSV angelegt: {}", isin);
        return saved;
    }

    // Parses a single CSV line respecting double-quoted fields.
    private List<String> parseCsvLine(String line, char delimiter) {
        List<String> fields = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                inQuotes = !inQuotes;
            } else if (c == delimiter && !inQuotes) {
                fields.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        fields.add(current.toString());
        return fields;
    }

    // German number format: dot = thousands separator, comma = decimal separator.
    private BigDecimal parseGermanNumber(String s) {
        String clean = s.trim()
            .replaceAll("[^0-9,.]", "")  // strip currency symbols, spaces, %
            .replace(".", "")             // remove thousands dots
            .replace(",", ".");           // decimal comma → dot
        if (clean.isEmpty()) throw new NumberFormatException("Leerer Wert");
        return new BigDecimal(clean);
    }
}

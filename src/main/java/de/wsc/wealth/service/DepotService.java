package de.wsc.wealth.service;

import de.wsc.wealth.domain.Asset;
import de.wsc.wealth.domain.AssetQuantity;
import de.wsc.wealth.domain.Coin;
import de.wsc.wealth.domain.CoinQuantity;
import de.wsc.wealth.domain.Depot;
import de.wsc.wealth.repository.AssetQuantityRepository;
import de.wsc.wealth.repository.AssetRepository;
import de.wsc.wealth.repository.CoinQuantityRepository;
import de.wsc.wealth.repository.CoinRepository;
import de.wsc.wealth.repository.DepotRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

@Service
@Transactional
public class DepotService {

    private final DepotRepository depotRepository;
    private final AssetRepository assetRepository;
    private final AssetQuantityRepository quantityRepository;
    private final CoinRepository coinRepository;
    private final CoinQuantityRepository coinQuantityRepository;
    private final ExchangeRateService exchangeRateService;
    private final CoinService coinService;
    private final AssetService assetService;

    public DepotService(DepotRepository depotRepository,
                        AssetRepository assetRepository,
                        AssetQuantityRepository quantityRepository,
                        CoinRepository coinRepository,
                        CoinQuantityRepository coinQuantityRepository,
                        ExchangeRateService exchangeRateService,
                        CoinService coinService,
                        AssetService assetService) {
        this.depotRepository = depotRepository;
        this.assetRepository = assetRepository;
        this.quantityRepository = quantityRepository;
        this.coinRepository = coinRepository;
        this.coinQuantityRepository = coinQuantityRepository;
        this.exchangeRateService = exchangeRateService;
        this.assetService = assetService;
        this.coinService = coinService;
    }

    /**
     * Bank names to show next to a depot name, by depot id. Depots without a bank, and depots whose
     * name already reveals the bank, are left out.
     */
    @Transactional(readOnly = true)
    public Map<Long, String> getBankHintsByDepotId() {
        Map<Long, String> hints = new java.util.HashMap<>();
        for (Depot d : depotRepository.findAll()) {
            if (d.getBank() == null || d.getBank().getName() == null || d.getBank().getName().isBlank()) continue;
            String bank = d.getBank().getName().strip();
            if (!nameMentionsBank(d.getName(), bank)) hints.put(d.getId(), bank);
        }
        return hints;
    }

    /** True if the depot name contains the bank name, ignoring case and a trailing "bank" ("Consorsbank" ~ "Consors Depot"). */
    static boolean nameMentionsBank(String depotName, String bankName) {
        if (depotName == null) return false;
        String depot = depotName.toLowerCase(java.util.Locale.ROOT);
        String bank = bankName.toLowerCase(java.util.Locale.ROOT).strip();
        if (depot.contains(bank)) return true;
        String stem = bank.replaceFirst("\\s*bank$", "").strip();
        return !stem.isEmpty() && depot.contains(stem);
    }

    // Positions are listed by ISIN; assets without one follow at the end, by name
    private static final Comparator<AssetQuantity> POSITION_ORDER = Comparator
        .comparing((AssetQuantity q) -> q.getAsset().getIsin() == null || q.getAsset().getIsin().isBlank()
                ? null : q.getAsset().getIsin(),
            Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
        .thenComparing(q -> q.getAsset().getName(), Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER));

    private static final Comparator<Depot> DEPOT_ORDER = Comparator
        .comparing((Depot d) -> d.getBank() != null ? d.getBank().getName() : "", String.CASE_INSENSITIVE_ORDER)
        .thenComparing(Depot::getName, String.CASE_INSENSITIVE_ORDER);

    @Transactional(readOnly = true)
    public List<Depot> findAll() {
        return depotRepository.findAll().stream().sorted(DEPOT_ORDER).collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public List<Depot> findByBankId(Long bankId) { return depotRepository.findByBankIdOrderByNameAsc(bankId); }

    @Transactional(readOnly = true)
    public List<Depot> findWithoutBank() { return depotRepository.findByBankIsNullOrderByNameAsc(); }

    @Transactional(readOnly = true)
    public Optional<Depot> findById(Long id) { return depotRepository.findById(id); }

    public Depot save(Depot depot) { return depotRepository.save(depot); }

    /**
     * Deletes a depot together with its position history (AssetQuantity rows would otherwise
     * block the delete via their foreign key). Coins that still live in the depot are real user
     * data and are not removed implicitly.
     */
    public void delete(Long id) {
        Depot depot = depotRepository.findById(id).orElseThrow();
        if (!coinRepository.findByDepotOrderByMetalAscNameAscMintYearAsc(depot).isEmpty()) {
            throw new IllegalStateException("Depot kann nicht gelöscht werden – es sind noch Münzen zugeordnet.");
        }
        quantityRepository.deleteAll(quantityRepository.findByDepotOrderByDateDesc(depot));
        depotRepository.delete(depot);
    }

    @Transactional(readOnly = true)
    public List<AssetQuantity> getQuantities(Long depotId) {
        Depot depot = depotRepository.findById(depotId).orElseThrow();
        List<AssetQuantity> all = quantityRepository.findByDepotOrderByDateDesc(depot);
        // Keep only the most recent entry per asset (list is already sorted date desc)
        Map<Long, AssetQuantity> latest = new LinkedHashMap<>();
        for (AssetQuantity q : all) {
            latest.putIfAbsent(q.getAsset().getId(), q);
        }
        return latest.values().stream().sorted(POSITION_ORDER).toList();
    }

    public AssetQuantity saveQuantity(Long depotId, Long assetId, AssetQuantity quantity) {
        Depot depot = depotRepository.findById(depotId).orElseThrow();
        Asset asset = assetRepository.findById(assetId).orElseThrow();
        AssetQuantity entry = quantityRepository
            .findByAssetAndDepotAndDate(asset, depot, quantity.getDate())
            .orElseGet(() -> {
                AssetQuantity q = new AssetQuantity();
                q.setDepot(depot);
                q.setAsset(asset);
                q.setDate(quantity.getDate());
                return q;
            });
        entry.setQuantity(quantity.getQuantity() != null
            ? quantity.getQuantity().multiply(depot.getOwnershipFactor()) : null);
        return quantityRepository.save(entry);
    }

    public void updateQuantity(Long quantityId, Long assetId, LocalDate date, BigDecimal quantity) {
        AssetQuantity q = quantityRepository.findById(quantityId).orElseThrow();
        Asset asset = assetRepository.findById(assetId).orElseThrow();
        q.setAsset(asset);
        q.setDate(date);
        q.setQuantity(quantity);
        quantityRepository.save(q);
    }

    public void deleteQuantity(Long quantityId) {
        quantityRepository.deleteById(quantityId);
    }

    @Transactional(readOnly = true)
    public List<Asset> findAllAssets() { return assetRepository.findAllByArchivedFalseOrderByNameAsc(); }

    @Transactional(readOnly = true)
    public Optional<Asset> findAssetById(Long assetId) { return assetRepository.findById(assetId); }

    @Transactional(readOnly = true)
    public List<AssetQuantity> getQuantitiesForAsset(Long depotId, Long assetId) {
        Depot depot = depotRepository.findById(depotId).orElseThrow();
        Asset asset = assetRepository.findById(assetId).orElseThrow();
        return quantityRepository.findByAssetAndDepotOrderByDateDesc(asset, depot);
    }

    @Transactional(readOnly = true)
    public Map<Long, BigDecimal> getCurrentValueByDepotId() {
        Map<Long, BigDecimal> effectivePrices = assetService.getEffectivePricesByAssetId();

        // Bulk-load: latest quantity per depot+asset
        Map<Long, Map<Long, AssetQuantity>> latestQtyByDepotAsset = new java.util.HashMap<>();
        for (AssetQuantity q : quantityRepository.findAllWithAssetAndDepot()) {
            if (q.getQuantity() == null) continue;
            latestQtyByDepotAsset
                .computeIfAbsent(q.getDepot().getId(), k -> new java.util.HashMap<>())
                .merge(q.getAsset().getId(), q, (a, b) ->
                    b.getDate().isAfter(a.getDate()) ? b : a);
        }

        // Bulk-load: coin values per depot
        Map<Long, BigDecimal> coinValueByDepotId = new java.util.HashMap<>();
        for (de.wsc.wealth.domain.Coin c : coinRepository.findAllWithDepot()) {
            if (c.getDepot() == null) continue;
            BigDecimal val = coinService.valueEur(c);
            if (val != null) coinValueByDepotId.merge(c.getDepot().getId(), val, BigDecimal::add);
        }

        Map<Long, BigDecimal> result = new LinkedHashMap<>();
        for (Depot depot : depotRepository.findAllByOrderByNameAsc()) {
            BigDecimal assetValue = latestQtyByDepotAsset
                .getOrDefault(depot.getId(), java.util.Map.of()).values().stream()
                .filter(q -> q.getQuantity().compareTo(BigDecimal.ZERO) > 0)
                .map(q -> {
                    BigDecimal price = effectivePrices.get(q.getAsset().getId());
                    BigDecimal eur = exchangeRateService.toEur(price, q.getAsset().getCurrency());
                    return eur != null
                        ? q.getQuantity().multiply(eur).setScale(2, RoundingMode.HALF_UP)
                        : null;
                })
                .filter(v -> v != null)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

            BigDecimal coinValue = coinValueByDepotId.getOrDefault(depot.getId(), BigDecimal.ZERO);
            result.put(depot.getId(), assetValue.add(coinValue));
        }
        return result;
    }

    @Transactional(readOnly = true)
    public Map<Long, LocalDate> getLastChangedDateByDepotId() {
        Map<Long, LocalDate> result = new java.util.HashMap<>();
        for (AssetQuantity q : quantityRepository.findAllWithAssetAndDepot()) {
            result.merge(q.getDepot().getId(), q.getDate(),
                (a, b) -> b.isAfter(a) ? b : a);
        }
        for (CoinQuantity cq : coinQuantityRepository.findAllWithCoin()) {
            Coin coin = cq.getCoin();
            if (coin.getDepot() == null) continue;
            result.merge(coin.getDepot().getId(), cq.getDate(),
                (a, b) -> b.isAfter(a) ? b : a);
        }
        return result;
    }
}

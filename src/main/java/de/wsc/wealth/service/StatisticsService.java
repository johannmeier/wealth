package de.wsc.wealth.service;

import de.wsc.wealth.domain.*;
import de.wsc.wealth.dto.Holding;
import de.wsc.wealth.dto.MonthlyWealth;
import de.wsc.wealth.dto.StatisticsGroup;
import de.wsc.wealth.dto.WealthPosition;
import de.wsc.wealth.license.LicenseFeature;
import de.wsc.wealth.license.LicenseService;
import de.wsc.wealth.repository.*;
import java.util.TreeMap;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

@Service
@Transactional(readOnly = true)
public class StatisticsService {

    private final AssetRepository assetRepository;
    private final AccountRepository accountRepository;
    private final AssetQuantityRepository quantityRepository;
    private final AccountBalanceRepository balanceRepository;
    private final PriceHistoryRepository priceHistoryRepository;
    private final ExchangeRateService exchangeRateService;
    private final CoinRepository coinRepository;
    private final CoinQuantityRepository coinQuantityRepository;
    private final CoinService coinService;
    private final AssetService assetService;
    private final AssetCriteriaService assetCriteriaService;
    private final LicenseService licenseService;

    public StatisticsService(AssetRepository assetRepository,
                             AccountRepository accountRepository,
                             AssetQuantityRepository quantityRepository,
                             AccountBalanceRepository balanceRepository,
                             PriceHistoryRepository priceHistoryRepository,
                             ExchangeRateService exchangeRateService,
                             CoinRepository coinRepository,
                             CoinQuantityRepository coinQuantityRepository,
                             CoinService coinService,
                             AssetService assetService,
                             AssetCriteriaService assetCriteriaService,
                             LicenseService licenseService) {
        this.assetRepository = assetRepository;
        this.accountRepository = accountRepository;
        this.quantityRepository = quantityRepository;
        this.balanceRepository = balanceRepository;
        this.priceHistoryRepository = priceHistoryRepository;
        this.exchangeRateService = exchangeRateService;
        this.coinRepository = coinRepository;
        this.coinQuantityRepository = coinQuantityRepository;
        this.coinService = coinService;
        this.assetService = assetService;
        this.assetCriteriaService = assetCriteriaService;
        this.licenseService = licenseService;
    }

    public List<WealthPosition> getAllPositions() {
        List<WealthPosition> positions = new ArrayList<>();

        // Bulk-load all quantities and balances to avoid N+1 queries
        Map<Long, Map<Long, AssetQuantity>> latestQtyByAssetDepot = new HashMap<>();
        for (AssetQuantity q : quantityRepository.findAllWithAssetAndDepot()) {
            if (q.getDate() == null || q.getQuantity() == null) continue;
            latestQtyByAssetDepot
                .computeIfAbsent(q.getAsset().getId(), k -> new HashMap<>())
                .merge(q.getDepot().getId(), q, (a, b) ->
                    b.getDate().isAfter(a.getDate()) ? b : a);
        }

        Map<Long, AccountBalance> latestBalByAccount = new HashMap<>();
        for (AccountBalance b : balanceRepository.findAllWithAccount()) {
            if (b.getDate() == null) continue;
            latestBalByAccount.merge(b.getAccount().getId(), b, (a, c) ->
                c.getDate().isAfter(a.getDate()) ? c : a);
        }

        Map<Long, BigDecimal> effectivePrices = assetService.getEffectivePricesByAssetId();
        for (Asset asset : assetRepository.findAllByArchivedFalseOrderByNameAsc()) {
            BigDecimal priceEur = exchangeRateService.toEur(effectivePrices.get(asset.getId()), asset.getCurrency());
            BigDecimal totalQuantity = BigDecimal.ZERO;
            BigDecimal totalValue = BigDecimal.ZERO;
            List<Depot> assetDepots = new ArrayList<>();

            Map<Long, AssetQuantity> byDepot = latestQtyByAssetDepot.getOrDefault(asset.getId(), Map.of());
            for (AssetQuantity latest : byDepot.values()) {
                // Already scaled to the depot's ownership share at save time (see
                // DepotService/AssetService.saveQuantity and each import service's persist step).
                BigDecimal qty = latest.getQuantity();
                if (qty.compareTo(BigDecimal.ZERO) <= 0) continue;
                totalQuantity = totalQuantity.add(qty);
                totalValue = totalValue.add(computeValue(qty, priceEur));
                assetDepots.add(latest.getDepot());
            }

            if (totalQuantity.compareTo(BigDecimal.ZERO) > 0) {
                WealthPosition p = new WealthPosition();
                p.setId(asset.getId());
                p.setName(asset.getName());
                p.setType("ASSET");
                p.setQuantity(totalQuantity);
                p.setPrice(priceEur);
                p.setCurrency("EUR");
                p.setValue(totalValue);
                addDepots(p, assetDepots);
                positions.add(p);
            }
        }

        for (Account account : accountRepository.findAllByOrderByBankNameAscAccountNumberAsc()) {
            AccountBalance latest = latestBalByAccount.get(account.getId());
            if (latest == null) continue;
            // Account balances are already scaled to the ownership share at save time (see
            // AccountService.saveBalance / FintsService.persistData) — no further scaling here.
            BigDecimal balEur = exchangeRateService.toEur(latest.getBalance(), account.getCurrency());
            if (balEur == null) continue;
            WealthPosition p = new WealthPosition();
            p.setId(account.getId());
            p.setName(account.getDisplayName());
            p.setType("ACCOUNT");
            p.setValue(balEur);
            p.setCurrency("EUR");
            positions.add(p);
        }

        if (licenseService.isFeatureEnabled(LicenseFeature.COINS)) {
            Map<Long, BigDecimal> coinValueByAssetId = new HashMap<>();
            Map<Long, Set<Depot>> coinDepotsByAssetId = new HashMap<>();
            Map<Long, Asset> coinAssetObjects = new HashMap<>();
            for (Coin coin : coinRepository.findAllByOrderByMetalAscNameAscMintYearAsc()) {
                Asset resolvedAsset = coinService.resolveAssetForPricing(coin);
                if (resolvedAsset == null) continue;
                BigDecimal val = coinService.valueEur(coin);
                if (val == null) continue;
                Long aid = resolvedAsset.getId();
                coinValueByAssetId.merge(aid, val, BigDecimal::add);
                coinAssetObjects.put(aid, resolvedAsset);
                if (coin.getDepot() != null) {
                    coinDepotsByAssetId.computeIfAbsent(aid, k -> new LinkedHashSet<>()).add(coin.getDepot());
                }
            }
            // Coin-Werte zu den verknüpften Wertpapier-Positionen addieren und Depot ergänzen
            Set<Long> mergedAssetIds = new HashSet<>();
            for (WealthPosition p : positions) {
                if (!"ASSET".equals(p.getType())) continue;
                BigDecimal extra = coinValueByAssetId.get(p.getId());
                if (extra == null) continue;
                mergedAssetIds.add(p.getId());
                p.setValue(p.getValue() != null ? p.getValue().add(extra) : extra);
                Set<Depot> coinDepots = coinDepotsByAssetId.get(p.getId());
                if (coinDepots != null) addDepots(p, coinDepots);
            }
            // Coins, deren verknüpftes Wertpapier keine eigene Depotposition hat, als eigene Position einfügen
            for (Map.Entry<Long, BigDecimal> entry : coinValueByAssetId.entrySet()) {
                Long assetId = entry.getKey();
                if (mergedAssetIds.contains(assetId)) continue;
                Asset asset = coinAssetObjects.get(assetId);
                WealthPosition p = new WealthPosition();
                p.setId(assetId);
                p.setName(asset.getName());
                p.setType("COIN");
                p.setValue(entry.getValue());
                p.setCurrency("EUR");
                Set<Depot> coinDepots = coinDepotsByAssetId.get(assetId);
                if (coinDepots != null) addDepots(p, coinDepots);
                positions.add(p);
            }
        }

        BigDecimal total = totalValue(positions);
        if (total.compareTo(BigDecimal.ZERO) > 0) {
            positions.forEach(p -> {
                if (p.getValue() != null) {
                    p.setPercentage(p.getValue().multiply(BigDecimal.valueOf(100))
                        .divide(total, 2, RoundingMode.HALF_UP));
                }
            });
        }
        positions.sort(Comparator.comparing(WealthPosition::getPercentage,
            Comparator.nullsLast(Comparator.reverseOrder())));
        return positions;
    }

    /** The values of the criterion that at least one current position carries, sorted. */
    public List<String> getHoldingValues(Long definitionId) {
        Map<Long, String> valueByAssetId = assetCriteriaService.getValuesByAssetId(definitionId);
        Map<Long, String> valueByAccountId = assetCriteriaService.getValuesByAccountId(definitionId);
        return getAllPositions().stream()
            .map(p -> "ACCOUNT".equals(p.getType()) ? valueByAccountId.get(p.getId()) : valueByAssetId.get(p.getId()))
            .filter(Objects::nonNull)
            .distinct()
            .sorted(String.CASE_INSENSITIVE_ORDER)
            .toList();
    }

    /**
     * The securities and accounts carrying the given criterion value, one line per depot.
     * Coins count towards the security they are priced by, as in {@link #getAllPositions()}.
     */
    public List<Holding> getHoldings(Long definitionId, String value) {
        Map<Long, String> valueByAssetId = assetCriteriaService.getValuesByAssetId(definitionId);
        Map<Long, String> valueByAccountId = assetCriteriaService.getValuesByAccountId(definitionId);
        List<Holding> holdings = new ArrayList<>();

        Map<String, AssetQuantity> latest = new HashMap<>();
        for (AssetQuantity q : quantityRepository.findAllWithAssetAndDepot()) {
            if (q.getDate() == null || q.getQuantity() == null) continue;
            latest.merge(q.getAsset().getId() + "_" + q.getDepot().getId(), q,
                (a, b) -> b.getDate().isAfter(a.getDate()) ? b : a);
        }
        Map<Long, BigDecimal> prices = assetService.getEffectivePricesByAssetId();
        for (AssetQuantity q : latest.values()) {
            Asset asset = q.getAsset();
            if (asset.isArchived() || !value.equals(valueByAssetId.get(asset.getId()))) continue;
            if (q.getQuantity().compareTo(BigDecimal.ZERO) <= 0) continue;
            BigDecimal priceEur = exchangeRateService.toEur(prices.get(asset.getId()), asset.getCurrency());
            holdings.add(new Holding(asset.getId(), null, asset.getName(), asset.getIsin(), asset.getWkn(),
                q.getDepot().getId(), q.getDepot().getName(), q.getQuantity(), false,
                computeValue(q.getQuantity(), priceEur)));
        }

        if (licenseService.isFeatureEnabled(LicenseFeature.COINS)) {
            Map<String, Holding> coins = new HashMap<>();
            for (Coin coin : coinRepository.findAllByOrderByMetalAscNameAscMintYearAsc()) {
                Asset asset = coinService.resolveAssetForPricing(coin);
                if (asset == null || !value.equals(valueByAssetId.get(asset.getId()))) continue;
                BigDecimal val = coinService.valueEur(coin);
                if (val == null) continue;
                Depot depot = coin.getDepot();
                BigDecimal oz = coin.getWeightOz() == null || coin.getQuantity() == null ? BigDecimal.ZERO
                    : coin.getWeightOz().multiply(BigDecimal.valueOf(coin.getQuantity()));
                Holding holding = new Holding(asset.getId(), null, asset.getName(), asset.getIsin(), asset.getWkn(),
                    depot != null ? depot.getId() : null, depot != null ? depot.getName() : null, oz, true, val);
                coins.merge(asset.getId() + "_" + holding.depotId(), holding, (a, b) -> new Holding(
                    a.assetId(), null, a.name(), a.isin(), a.wkn(), a.depotId(), a.depotName(),
                    a.quantity().add(b.quantity()), true, a.value().add(b.value())));
            }
            holdings.addAll(coins.values());
        }

        Map<Long, AccountBalance> latestBalances = new HashMap<>();
        for (AccountBalance b : balanceRepository.findAllWithAccount()) {
            if (b.getDate() == null || !value.equals(valueByAccountId.get(b.getAccount().getId()))) continue;
            latestBalances.merge(b.getAccount().getId(), b, (a, c) -> c.getDate().isAfter(a.getDate()) ? c : a);
        }
        for (AccountBalance b : latestBalances.values()) {
            Account account = b.getAccount();
            BigDecimal balEur = exchangeRateService.toEur(b.getBalance(), account.getCurrency());
            if (balEur == null) continue;
            holdings.add(new Holding(null, account.getId(), account.getDisplayName(), null, null,
                null, null, null, false, balEur));
        }

        holdings.sort(Comparator.comparing(Holding::name, String.CASE_INSENSITIVE_ORDER)
            .thenComparing(Holding::depotName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        return holdings;
    }

    public BigDecimal getTotalWealth() {
        return totalValue(getAllPositions());
    }

    public List<MonthlyWealth> getWealthHistory() {
        List<AssetQuantity> allQuantities = quantityRepository.findAllWithAssetAndDepot();
        List<PriceHistory> allPrices = priceHistoryRepository.findAllWithAsset();
        List<AccountBalance> allBalances = balanceRepository.findAllWithAccount();
        List<CoinQuantity> allCoinQuantities = coinQuantityRepository.findAllWithCoin();

        boolean coinsLicensed = licenseService.isFeatureEnabled(LicenseFeature.COINS);

        // coinId -> assetId (pure ID mapping, no entity proxies)
        Map<Long, Long> coinToAssetId = new HashMap<>();
        if (coinsLicensed) {
            for (Object[] row : coinRepository.findCoinIdToAssetId()) {
                coinToAssetId.put((Long) row[0], (Long) row[1]);
            }
        }
        // coinId -> current quantity (from Coin entity)
        Map<Long, Integer> coinCurrentQty = new HashMap<>();
        if (coinsLicensed) {
            for (Coin coin : coinRepository.findAllByOrderByMetalAscNameAscMintYearAsc()) {
                if (coin.getQuantity() != null && coin.getQuantity() > 0
                        && coinToAssetId.containsKey(coin.getId())) {
                    coinCurrentQty.put(coin.getId(), coin.getQuantity());
                }
            }
        }
        // coinId -> weightOz
        Map<Long, BigDecimal> coinWeightOz = new HashMap<>();
        if (coinsLicensed) {
            for (Coin coin : coinRepository.findAllByOrderByMetalAscNameAscMintYearAsc()) {
                BigDecimal oz = coin.getWeightOz();
                if (oz != null) coinWeightOz.put(coin.getId(), oz);
            }
        }

        // (assetId)_(depotId) -> date -> quantity
        Map<String, TreeMap<LocalDate, BigDecimal>> quantityMap = new HashMap<>();
        // assetId -> date -> PriceHistory
        Map<Long, TreeMap<LocalDate, PriceHistory>> priceMap = new HashMap<>();
        // accountId -> date -> balance
        Map<Long, TreeMap<LocalDate, BigDecimal>> balanceMap = new HashMap<>();
        // coinId -> date -> quantity
        Map<Long, TreeMap<LocalDate, Integer>> coinQtyMap = new HashMap<>();

        LocalDate minDate = null;
        for (AssetQuantity q : allQuantities) {
            String key = q.getAsset().getId() + "_" + q.getDepot().getId();
            quantityMap.computeIfAbsent(key, k -> new TreeMap<>()).put(q.getDate(), q.getQuantity());
            if (minDate == null || q.getDate().isBefore(minDate)) minDate = q.getDate();
        }
        for (PriceHistory p : allPrices) {
            priceMap.computeIfAbsent(p.getAsset().getId(), k -> new TreeMap<>()).put(p.getDate(), p);
        }
        for (AccountBalance b : allBalances) {
            balanceMap.computeIfAbsent(b.getAccount().getId(), k -> new TreeMap<>()).put(b.getDate(), b.getBalance());
            if (minDate == null || b.getDate().isBefore(minDate)) minDate = b.getDate();
        }
        for (CoinQuantity cq : allCoinQuantities) {
            coinQtyMap.computeIfAbsent(cq.getCoin().getId(), k -> new TreeMap<>()).put(cq.getDate(), cq.getQuantity());
            if (minDate == null || cq.getDate().isBefore(minDate)) minDate = cq.getDate();
        }
        // Ensure coins with no CoinQuantity history are included from their acquisition date
        if (!coinCurrentQty.isEmpty() && minDate == null) {
            minDate = LocalDate.now();
        }

        if (minDate == null) return Collections.emptyList();

        Map<Long, Asset> assetById = assetRepository.findAll().stream()
            .collect(Collectors.toMap(Asset::getId, a -> a));
        Map<Long, Account> accountById = accountRepository.findAll().stream()
            .collect(Collectors.toMap(Account::getId, a -> a));

        LocalDate firstMonth = minDate.withDayOfMonth(1);
        LocalDate currentMonth = LocalDate.now().withDayOfMonth(1);

        List<MonthlyWealth> result = new ArrayList<>();
        for (LocalDate month = firstMonth; !month.isAfter(currentMonth); month = month.plusMonths(1)) {
            LocalDate valuationDate = month.equals(currentMonth)
                ? LocalDate.now()
                : month.withDayOfMonth(month.lengthOfMonth());

            BigDecimal assetsValue = BigDecimal.ZERO;
            BigDecimal accountsValue = BigDecimal.ZERO;
            BigDecimal coinsValue = BigDecimal.ZERO;

            for (Map.Entry<String, TreeMap<LocalDate, BigDecimal>> entry : quantityMap.entrySet()) {
                Map.Entry<LocalDate, BigDecimal> qtEntry = entry.getValue().floorEntry(valuationDate);
                if (qtEntry == null) continue;
                BigDecimal qty = qtEntry.getValue();
                if (qty == null || qty.compareTo(BigDecimal.ZERO) <= 0) continue;

                Long assetId = Long.parseLong(entry.getKey().split("_")[0]);
                Asset asset = assetById.get(assetId);
                if (asset == null) continue;
                // Already scaled to the depot's ownership share at save time.

                BigDecimal priceEur = null;
                TreeMap<LocalDate, PriceHistory> prMap = priceMap.get(assetId);
                if (prMap != null) {
                    Map.Entry<LocalDate, PriceHistory> prEntry = prMap.floorEntry(valuationDate);
                    if (prEntry != null) {
                        PriceHistory ph = prEntry.getValue();
                        priceEur = exchangeRateService.toEur(ph.getPrice(), ph.getCurrency());
                    }
                }
                if (priceEur == null) {
                    priceEur = exchangeRateService.toEur(asset.getCurrentPrice(), asset.getCurrency());
                }
                if (priceEur == null) continue;

                assetsValue = assetsValue.add(qty.multiply(priceEur).setScale(2, RoundingMode.HALF_UP));
            }

            for (Map.Entry<Long, TreeMap<LocalDate, BigDecimal>> entry : balanceMap.entrySet()) {
                Map.Entry<LocalDate, BigDecimal> balEntry = entry.getValue().floorEntry(valuationDate);
                if (balEntry == null || balEntry.getValue() == null) continue;
                Account account = accountById.get(entry.getKey());
                if (account == null) continue;
                // Already scaled to the ownership share at save time (see saveBalance/persistData).
                BigDecimal balEur = exchangeRateService.toEur(balEntry.getValue(), account.getCurrency());
                if (balEur != null) accountsValue = accountsValue.add(balEur);
            }

            for (Map.Entry<Long, Long> entry : coinToAssetId.entrySet()) {
                Long coinId = entry.getKey();
                Long assetId = entry.getValue();

                // Quantity: prefer historical record, fall back to current quantity
                int qty;
                TreeMap<LocalDate, Integer> cqMap = coinQtyMap.get(coinId);
                if (cqMap != null && !cqMap.isEmpty()) {
                    Map.Entry<LocalDate, Integer> cqEntry = cqMap.floorEntry(valuationDate);
                    qty = cqEntry != null ? cqEntry.getValue()
                                         : coinCurrentQty.getOrDefault(coinId, 0);
                } else {
                    qty = coinCurrentQty.getOrDefault(coinId, 0);
                }
                if (qty <= 0) continue;

                BigDecimal oz = coinWeightOz.get(coinId);
                if (oz == null) continue;

                // Price: prefer historical price history, fall back to current asset price
                BigDecimal priceEur = null;
                TreeMap<LocalDate, PriceHistory> prMap = priceMap.get(assetId);
                if (prMap != null) {
                    Map.Entry<LocalDate, PriceHistory> prEntry = prMap.floorEntry(valuationDate);
                    if (prEntry != null) {
                        PriceHistory ph = prEntry.getValue();
                        priceEur = exchangeRateService.toEur(ph.getPrice(), ph.getCurrency());
                    }
                }
                if (priceEur == null) {
                    Asset coinAsset = assetById.get(assetId);
                    if (coinAsset != null) {
                        priceEur = exchangeRateService.toEur(coinAsset.getCurrentPrice(), coinAsset.getCurrency());
                    }
                }
                if (priceEur == null) continue;
                coinsValue = coinsValue.add(
                    BigDecimal.valueOf(qty).multiply(oz).multiply(priceEur).setScale(2, RoundingMode.HALF_UP));
            }

            result.add(new MonthlyWealth(month, assetsValue, accountsValue, coinsValue));
        }

        Collections.reverse(result);
        return result;
    }

    public List<StatisticsGroup> getStatsByCriteria(Long definitionId) {
        List<WealthPosition> all = getAllPositions();
        BigDecimal total = totalValue(all);

        Map<Long, String> valueByAssetId = assetCriteriaService.getValuesByAssetId(definitionId);
        Map<Long, String> valueByAccountId = assetCriteriaService.getValuesByAccountId(definitionId);

        Map<String, List<WealthPosition>> grouped = all.stream()
            .collect(Collectors.groupingBy(
                p -> "ACCOUNT".equals(p.getType())
                    ? valueByAccountId.getOrDefault(p.getId(), "KEIN_WERT")
                    : valueByAssetId.getOrDefault(p.getId(), "KEIN_WERT"),
                LinkedHashMap::new, Collectors.toList()
            ));

        return buildGroups(grouped, total);
    }

    private List<StatisticsGroup> buildGroups(Map<String, List<WealthPosition>> grouped, BigDecimal total) {
        return grouped.entrySet().stream().map(entry -> {
            List<WealthPosition> sorted = entry.getValue().stream()
                .sorted(Comparator.comparing(WealthPosition::getPercentage,
                    Comparator.nullsLast(Comparator.reverseOrder())))
                .collect(Collectors.toList());
            BigDecimal groupTotal = totalValue(sorted);
            BigDecimal pct = total.compareTo(BigDecimal.ZERO) > 0
                ? groupTotal.multiply(BigDecimal.valueOf(100)).divide(total, 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;
            return new StatisticsGroup(entry.getKey(), sorted, groupTotal, pct);
        })
        .sorted(Comparator.comparing(StatisticsGroup::getPercentage,
            Comparator.nullsLast(Comparator.reverseOrder())))
        .collect(Collectors.toList());
    }

    private void addDepots(WealthPosition p, Collection<Depot> additional) {
        Map<Long, String> byId = new HashMap<>(p.getDepots());
        additional.forEach(d -> byId.put(d.getId(), d.getName()));
        Map<Long, String> sorted = new LinkedHashMap<>();
        byId.entrySet().stream()
            .sorted(Map.Entry.comparingByValue())
            .forEach(e -> sorted.put(e.getKey(), e.getValue()));
        p.setDepots(sorted);
        p.setDepotName(String.join(", ", sorted.values()));
    }

    private BigDecimal totalValue(List<WealthPosition> positions) {
        return positions.stream()
            .map(WealthPosition::getValue)
            .filter(Objects::nonNull)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private BigDecimal computeValue(BigDecimal quantity, BigDecimal price) {
        if (quantity == null || price == null) return BigDecimal.ZERO;
        return quantity.multiply(price).setScale(2, RoundingMode.HALF_UP);
    }
}

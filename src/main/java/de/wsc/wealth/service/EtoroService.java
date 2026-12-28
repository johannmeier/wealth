package de.wsc.wealth.service;

import de.wsc.wealth.domain.*;
import de.wsc.wealth.dto.ChangedPosition;
import de.wsc.wealth.repository.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Read-only sync with the eToro public API: the cash of the account and the securities really owned.
 * CFDs, leveraged and short positions are no securities holdings; they are only reported as skipped.
 */
@Service
public class EtoroService {

    private static final Logger log = LoggerFactory.getLogger(EtoroService.class);

    private static final String BASE_URL = "https://public-api.etoro.com/api/v1";
    private static final int INSTRUMENT_BATCH = 50;
    private static final int SETTLEMENT_REAL_ASSET = 1;
    private static final int TYPE_CRYPTO = 10;
    private static final String NAME = "eToro";

    /** eToro's exchange suffixes that differ from Yahoo's. */
    private static final Map<String, String> YAHOO_SUFFIXES = Map.of("NV", ".AS", "ZU", ".SW", "US", "");

    private final EtoroConfigRepository configRepository;
    private final EtoroInstrumentRepository instrumentRepository;
    private final BankRepository bankRepository;
    private final AccountRepository accountRepository;
    private final AccountBalanceRepository balanceRepository;
    private final DepotRepository depotRepository;
    private final AssetRepository assetRepository;
    private final AssetQuantityRepository quantityRepository;
    private final AssetSearchService assetSearchService;
    private final PriceService priceService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    public EtoroService(EtoroConfigRepository configRepository,
                        EtoroInstrumentRepository instrumentRepository,
                        BankRepository bankRepository,
                        AccountRepository accountRepository,
                        AccountBalanceRepository balanceRepository,
                        DepotRepository depotRepository,
                        AssetRepository assetRepository,
                        AssetQuantityRepository quantityRepository,
                        AssetSearchService assetSearchService,
                        PriceService priceService,
                        ObjectMapper objectMapper,
                        PlatformTransactionManager transactionManager) {
        this.configRepository = configRepository;
        this.instrumentRepository = instrumentRepository;
        this.bankRepository = bankRepository;
        this.accountRepository = accountRepository;
        this.balanceRepository = balanceRepository;
        this.depotRepository = depotRepository;
        this.assetRepository = assetRepository;
        this.quantityRepository = quantityRepository;
        this.assetSearchService = assetSearchService;
        this.priceService = priceService;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public record SyncResult(int balancesUpdated, List<String> newAccounts, List<ChangedPosition> changedPositions,
                             List<String> newAssets, List<String> unassigned, List<String> skipped, Long bankId) {
        public int positionsUpdated() { return changedPositions.size(); }
    }

    record Position(long positionId, long instrumentId, BigDecimal units, boolean realAsset) {}
    record Portfolio(BigDecimal cash, List<Position> positions) {}
    record Instrument(long id, String name, String symbol, int type) {}
    /** A cryptocurrency's Yahoo pair in the currency it is to be kept in, with its current price. */
    record CryptoQuote(String symbol, String currency, BigDecimal price) {}

    @Transactional(readOnly = true)
    public Optional<EtoroConfig> findConfig() {
        return configRepository.findAll().stream().findFirst();
    }

    @Transactional(readOnly = true)
    public List<EtoroInstrument> findInstruments() {
        return instrumentRepository.findAllByOrderByNameAsc();
    }

    @Transactional(readOnly = true)
    public List<Bank> findAllBanks() {
        return bankRepository.findAll().stream()
            .sorted(Comparator.comparing(Bank::getName, String.CASE_INSENSITIVE_ORDER))
            .toList();
    }

    @Transactional(readOnly = true)
    public List<Asset> findAllAssets() {
        return assetRepository.findAllByArchivedFalseOrderByNameAsc();
    }

    /**
     * The API key is stored right away, a blank one means "use the stored one"; the Private Key is required every time and only used for
     * the requests of this call. A null bank id means "keep or find the bank". Cryptocurrencies are kept
     * in the given currency.
     */
    public SyncResult sync(String apiKey, String userKey, Long bankId, String currency) {
        EtoroConfig config = findConfig().orElseGet(EtoroConfig::new);
        if (apiKey != null && !apiKey.isBlank()) config.setApiKey(apiKey.strip());
        if (config.getApiKey() == null || userKey == null || userKey.isBlank()) {
            throw new IllegalStateException("Bitte Public API Key und Private Key angeben.");
        }

        String privateKey = userKey.strip();
        // Kept even if the fetch fails, so that the form is pre-filled for the next attempt
        configRepository.save(config);

        // Network first, outside of any database transaction
        Portfolio portfolio = parsePortfolio(get("/trading/info/real/pnl", config, privateKey));
        Map<Long, Instrument> instruments = new HashMap<>();
        List<Long> ids = portfolio.positions().stream().map(Position::instrumentId).distinct().toList();
        for (int from = 0; from < ids.size(); from += INSTRUMENT_BATCH) {
            String batch = ids.subList(from, Math.min(from + INSTRUMENT_BATCH, ids.size())).stream()
                .map(String::valueOf).collect(Collectors.joining(","));
            instruments.putAll(parseInstruments(get("/market-data/instruments?instrumentIds=" + batch, config, privateKey)));
        }
        log.info("eToro: {} Positionen in {} Instrumenten", portfolio.positions().size(), ids.size());

        Map<Long, CryptoQuote> quotes = fetchCryptoQuotes(instruments.values(), currency);

        return transactionTemplate.execute(status -> persist(config, bankId, portfolio, instruments, quotes));
    }

    /** Cryptocurrencies Yahoo does not quote in the wished currency are kept in USD. */
    Map<Long, CryptoQuote> fetchCryptoQuotes(Collection<Instrument> instruments, String currency) {
        String code = currency != null && currency.strip().matches("[A-Za-z]{3}")
            ? currency.strip().toUpperCase(Locale.ROOT) : "EUR";
        Map<Long, CryptoQuote> quotes = new HashMap<>();
        for (Instrument i : instruments) {
            if (i.type() != TYPE_CRYPTO || i.symbol().isBlank()) continue;
            for (String c : new LinkedHashSet<>(List.of(code, "USD"))) {
                String symbol = yahooSymbol(i.symbol(), i.type(), c);
                try {
                    quotes.put(i.id(), new CryptoQuote(symbol, c, priceService.fetchPrice(symbol)));
                    break;
                } catch (Exception e) {
                    log.warn("eToro: kein Kurs für {}: {}", symbol, e.getMessage());
                }
            }
        }
        return quotes;
    }

    /** Assigns a security to an eToro instrument (or removes the assignment); takes effect with the next sync. */
    @Transactional
    public void assign(Long rowId, Long assetId) {
        EtoroInstrument row = instrumentRepository.findById(rowId)
            .orElseThrow(() -> new IllegalStateException("eToro-Instrument nicht gefunden."));
        if (Objects.equals(row.getAssetId(), assetId)) return;
        // The quantity recorded for the previous security was this instrument's, so it has to go
        boolean shared = instrumentRepository.findAll().stream()
            .anyMatch(o -> o != row && o.isSynced() && Objects.equals(o.getAssetId(), row.getAssetId()));
        if (row.isSynced() && row.getAssetId() != null && !shared) {
            findConfig().flatMap(c -> Optional.ofNullable(c.getDepotId()))
                .flatMap(depotRepository::findById)
                .ifPresent(depot -> assetRepository.findById(row.getAssetId())
                    .ifPresent(asset -> record(asset, depot, BigDecimal.ZERO, new ArrayList<>())));
        }
        row.setAssetId(assetId);
        row.setSynced(false);
        instrumentRepository.save(row);
    }

    private JsonNode get(String path, EtoroConfig config, String userKey) {
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(BASE_URL + path))
            .timeout(Duration.ofSeconds(30))
            .header("x-request-id", UUID.randomUUID().toString())
            .header("x-api-key", config.getApiKey())
            .header("x-user-key", userKey)
            .header("Accept", "application/json")
            .GET().build();
        try {
            HttpResponse<String> response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()
                .send(request, HttpResponse.BodyHandlers.ofString());
            int code = response.statusCode();
            if (code == 401 || code == 403) {
                throw new IllegalStateException("eToro lehnt den Zugriff ab (HTTP " + code + "). Bitte Schlüssel und Berechtigung prüfen.");
            }
            if (code != 200) {
                throw new IllegalStateException("eToro antwortet mit HTTP " + code + ".");
            }
            return objectMapper.readTree(response.body());
        } catch (IOException e) {
            throw new IllegalStateException("Verbindung zu eToro fehlgeschlagen: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Verbindung unterbrochen.");
        }
    }

    /** Own positions and those of copied traders; the cash includes what copying has not invested yet. */
    static Portfolio parsePortfolio(JsonNode root) {
        JsonNode portfolio = root.path("clientPortfolio");
        if (!portfolio.path("credit").isNumber()) {
            throw new IllegalStateException("Unerwartete Antwort von eToro: kein Portfolio enthalten.");
        }
        BigDecimal cash = portfolio.path("credit").decimalValue();
        Map<Long, Position> positions = new LinkedHashMap<>();
        addPositions(portfolio.path("positions"), positions);
        for (JsonNode mirror : portfolio.path("mirrors")) {
            if (mirror.path("availableAmount").isNumber()) {
                cash = cash.add(mirror.path("availableAmount").decimalValue());
            }
            addPositions(mirror.path("positions"), positions);
        }
        return new Portfolio(cash, List.copyOf(positions.values()));
    }

    private static void addPositions(JsonNode nodes, Map<Long, Position> positions) {
        for (JsonNode p : nodes) {
            boolean settled = p.path("settlementTypeID").isNumber()
                ? p.path("settlementTypeID").asInt() == SETTLEMENT_REAL_ASSET
                : p.path("isSettled").asBoolean(false);
            boolean real = settled && p.path("isBuy").asBoolean(false) && p.path("leverage").asInt(0) == 1;
            long id = p.path("positionID").asLong();
            positions.put(id, new Position(id, p.path("instrumentID").asLong(),
                p.path("units").decimalValue(), real));
        }
    }

    static Map<Long, Instrument> parseInstruments(JsonNode root) {
        Map<Long, Instrument> result = new HashMap<>();
        for (JsonNode i : root.path("instrumentDisplayDatas")) {
            long id = i.path("instrumentID").asLong();
            result.put(id, new Instrument(id, i.path("instrumentDisplayName").asString(""),
                i.path("symbolFull").asString(""), i.path("instrumentTypeID").asInt(0)));
        }
        return result;
    }

    static String yahooSymbol(String symbol, int instrumentType, String cryptoCurrency) {
        String s = symbol.strip().toUpperCase(Locale.ROOT);
        if (instrumentType == TYPE_CRYPTO) return s + "-" + cryptoCurrency;
        int dot = s.lastIndexOf('.');
        String suffix = dot > 0 ? YAHOO_SUFFIXES.get(s.substring(dot + 1)) : null;
        return suffix != null ? s.substring(0, dot) + suffix : s;
    }

    /** Guards against a ticker that means something else elsewhere: the first word of the names must agree. */
    static boolean sameName(String a, String b) {
        String first = firstWord(a);
        return !first.isEmpty() && first.equals(firstWord(b));
    }

    private static String firstWord(String name) {
        return name == null ? "" : name.toLowerCase(Locale.ROOT).strip().split("[^\\p{L}\\p{N}]+", 2)[0];
    }

    SyncResult persist(EtoroConfig config, Long bankId, Portfolio portfolio, Map<Long, Instrument> instruments,
                       Map<Long, CryptoQuote> quotes) {
        Bank bank = resolveBank(config, bankId);
        Depot depot = resolveDepot(config, bank);
        configRepository.save(config);

        List<String> newAccounts = new ArrayList<>();
        saveCash(bank, portfolio.cash(), newAccounts);

        Map<Long, BigDecimal> units = new LinkedHashMap<>();
        Set<String> skipped = new LinkedHashSet<>();
        for (Position p : portfolio.positions()) {
            if (p.realAsset()) {
                units.merge(p.instrumentId(), p.units(), BigDecimal::add);
            } else {
                Instrument i = instruments.get(p.instrumentId());
                skipped.add(i != null ? i.symbol() : "#" + p.instrumentId());
            }
        }

        List<String> newAssets = new ArrayList<>();
        List<String> unassigned = new ArrayList<>();
        Map<Long, Asset> assets = new LinkedHashMap<>();
        Map<Long, BigDecimal> quantities = new HashMap<>();
        units.forEach((instrumentId, amount) -> {
            Instrument instrument = instruments.get(instrumentId);
            EtoroInstrument row = instrumentRepository.findByInstrumentId(instrumentId)
                .orElseGet(() -> new EtoroInstrument(instrumentId));
            if (instrument != null) {
                row.setSymbol(instrument.symbol());
                row.setName(instrument.name());
            }
            Optional<Asset> asset = Optional.ofNullable(row.getAssetId()).flatMap(assetRepository::findById);
            CryptoQuote quote = quotes.get(instrumentId);
            if (asset.isEmpty() && instrument != null) {
                asset = findOrCreateAsset(instrument, quote, newAssets);
                row.setSynced(false);
            }
            if (quote != null) asset.ifPresent(a -> applyQuote(a, instrument, quote));
            row.setAssetId(asset.map(Asset::getId).orElse(null));
            if (asset.isPresent()) {
                row.setSynced(true);
                assets.put(asset.get().getId(), asset.get());
                quantities.merge(asset.get().getId(), amount, BigDecimal::add);
            } else {
                unassigned.add(instrument != null ? instrument.symbol() : "#" + instrumentId);
            }
            instrumentRepository.save(row);
        });

        List<ChangedPosition> changed = new ArrayList<>();
        assets.forEach((id, asset) ->
            record(asset, depot, quantities.get(id).multiply(depot.getOwnershipFactor()), changed));
        recordSales(depot, assets.keySet(), changed);

        return new SyncResult(1, newAccounts, changed, newAssets, unassigned, List.copyOf(skipped), bank.getId());
    }

    /** Securities a former sync reported and this one doesn't are sold: their quantity becomes zero. */
    private void recordSales(Depot depot, Set<Long> held, List<ChangedPosition> changed) {
        for (EtoroInstrument row : instrumentRepository.findAll()) {
            if (!row.isSynced() || row.getAssetId() == null || held.contains(row.getAssetId())) continue;
            assetRepository.findById(row.getAssetId())
                .ifPresent(asset -> record(asset, depot, BigDecimal.ZERO, changed));
            row.setSynced(false);
            instrumentRepository.save(row);
        }
    }

    private void record(Asset asset, Depot depot, BigDecimal quantity, List<ChangedPosition> changed) {
        BigDecimal old = quantityRepository.findFirstByAssetAndDepotOrderByDateDesc(asset, depot)
            .map(AssetQuantity::getQuantity).orElse(null);
        if (old != null && old.compareTo(quantity) == 0) return;
        if (old == null && quantity.signum() == 0) return;
        LocalDate today = LocalDate.now();
        AssetQuantity entry = quantityRepository.findByAssetAndDepotAndDate(asset, depot, today)
            .orElseGet(() -> {
                AssetQuantity q = new AssetQuantity();
                q.setAsset(asset);
                q.setDepot(depot);
                q.setDate(today);
                return q;
            });
        entry.setQuantity(quantity);
        quantityRepository.save(entry);
        changed.add(new ChangedPosition(asset.getName(), asset.getIsin() != null ? asset.getIsin() : asset.getSymbol(),
            old, quantity));
    }

    /**
     * Brings the price of a cryptocurrency up to date and switches a pair in another currency to the wished one.
     * Earlier price history entries keep their own currency. Securities with another symbol (assigned by hand)
     * and those with a manual price are left alone.
     */
    private void applyQuote(Asset asset, Instrument instrument, CryptoQuote quote) {
        String pair = yahooSymbol(instrument.symbol(), instrument.type(), "");
        String old = asset.getSymbol();
        if (!asset.isAutoPrice() || old == null || !old.toUpperCase(Locale.ROOT).matches(Pattern.quote(pair) + "[A-Z]{3}")) {
            return;
        }
        if (!old.equalsIgnoreCase(quote.symbol())) {
            // Another security already stands for the wished pair: do not create a second one
            if (assetRepository.findFirstBySymbolAndArchivedFalse(quote.symbol()).isPresent()) return;
            String oldSuffix = " " + old.substring(pair.length()).toUpperCase(Locale.ROOT);
            if (asset.getName().endsWith(oldSuffix)) {
                asset.setName(asset.getName().substring(0, asset.getName().length() - oldSuffix.length())
                    + " " + quote.currency());
            }
            asset.setSymbol(quote.symbol());
            asset.setCurrency(quote.currency());
            asset.setCurrentPrice(quote.price());
        }
        priceService.updatePrice(asset);
    }

    private Optional<Asset> findOrCreateAsset(Instrument instrument, CryptoQuote quote, List<String> newAssets) {
        if (instrument.symbol().isBlank()) return Optional.empty();
        String symbol = quote != null ? quote.symbol() : yahooSymbol(instrument.symbol(), instrument.type(), "USD");
        Optional<Asset> existing = findBySymbol(symbol);
        if (existing.isEmpty() && instrument.type() == TYPE_CRYPTO) {
            existing = findBySymbol(yahooSymbol(instrument.symbol(), instrument.type(), "USD"));
        }
        if (existing.isPresent()) return existing;

        return assetSearchService.search(symbol, quote != null ? quote.currency() : "EUR").stream()
            .filter(r -> symbol.equalsIgnoreCase(r.get("symbol")) && sameName(instrument.name(), r.get("name")))
            .findFirst()
            .map(r -> {
                Asset a = new Asset();
                a.setName(r.get("name"));
                a.setSymbol(r.get("symbol"));
                a.setCurrency(quote != null ? quote.currency() : r.getOrDefault("currency", "USD"));
                a.setIsin(r.get("isin"));
                Asset saved = assetRepository.save(a);
                newAssets.add(saved.getName());
                return saved;
            });
    }

    private Optional<Asset> findBySymbol(String symbol) {
        return assetRepository.findFirstBySymbolAndArchivedFalse(symbol)
            .or(() -> assetRepository.findFirstByArchivedTrueAndSymbol(symbol));
    }

    private Bank resolveBank(EtoroConfig config, Long chosenBankId) {
        Long wanted = chosenBankId != null ? chosenBankId : config.getBankId();
        Bank bank = Optional.ofNullable(wanted).flatMap(bankRepository::findById)
            .or(() -> bankRepository.findAll().stream()
                .filter(b -> b.getName() != null && b.getName().toLowerCase(Locale.ROOT).contains("etoro"))
                .findFirst())
            .orElseGet(() -> {
                Bank b = new Bank();
                b.setName(NAME);
                return bankRepository.save(b);
            });
        config.setBankId(bank.getId());
        return bank;
    }

    private Depot resolveDepot(EtoroConfig config, Bank bank) {
        Depot depot = Optional.ofNullable(config.getDepotId()).flatMap(depotRepository::findById)
            .filter(d -> d.getBank() != null && Objects.equals(d.getBank().getId(), bank.getId()))
            .orElseGet(() -> {
                List<Depot> depots = depotRepository.findByBankIdOrderByNameAsc(bank.getId());
                if (depots.size() == 1) return depots.get(0);
                return depotRepository.findByBankIdAndName(bank.getId(), NAME).orElseGet(() -> {
                    Depot d = new Depot();
                    d.setName(NAME);
                    d.setBank(bank);
                    return depotRepository.save(d);
                });
            });
        config.setDepotId(depot.getId());
        return depot;
    }

    private void saveCash(Bank bank, BigDecimal cash, List<String> newAccounts) {
        Account account = accountRepository.findByBankIdOrderByAccountNumberAsc(bank.getId()).stream()
            .filter(a -> "USD".equalsIgnoreCase(a.getCurrency()))
            .findFirst()
            .orElseGet(() -> {
                Account a = new Account();
                a.setBank(bank);
                a.setCurrency("USD");
                a.setAccountNumber(NAME + " USD");
                a.setAssetAllocation(AssetAllocation.RISIKOFREI);
                newAccounts.add(a.getAccountNumber());
                return accountRepository.save(a);
            });
        LocalDate today = LocalDate.now();
        AccountBalance balance = balanceRepository.findByAccountAndDate(account, today)
            .orElseGet(() -> {
                AccountBalance b = new AccountBalance();
                b.setAccount(account);
                b.setDate(today);
                return b;
            });
        balance.setBalance(cash.multiply(account.getOwnershipFactor()));
        balanceRepository.save(balance);
    }
}

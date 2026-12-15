package de.wsc.wealth.service;

import de.wsc.wealth.domain.*;
import de.wsc.wealth.dto.ChangedPosition;
import de.wsc.wealth.repository.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class TradeRepublicService {

    private static final Logger log = LoggerFactory.getLogger(TradeRepublicService.class);

    private static final String TR_BASE    = "https://api.traderepublic.com";
    private static final String TR_LOGIN   = TR_BASE + "/api/v1/auth/web/login";
    private static final String TR_SESSION = TR_BASE + "/api/v1/auth/web/session";
    private static final String TR_ACCOUNT = TR_BASE + "/api/v2/auth/account";
    private static final String TR_WS      = "wss://api.traderepublic.com";

    private static final String USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    private static final String TR_PLATFORM = "web-pro";

    private final String appVersion;
    private String deviceInfoHeader;

    private final ObjectMapper objectMapper;
    private final AssetSearchService assetSearchService;
    private final TradeRepublicConfigRepository configRepository;
    private final BankRepository bankRepository;
    private final AccountRepository accountRepository;
    private final AccountBalanceRepository balanceRepository;
    private final DepotRepository depotRepository;
    private final AssetRepository assetRepository;
    private final AssetQuantityRepository quantityRepository;

    public TradeRepublicService(ObjectMapper objectMapper,
                                AssetSearchService assetSearchService,
                                TradeRepublicConfigRepository configRepository,
                                BankRepository bankRepository,
                                AccountRepository accountRepository,
                                AccountBalanceRepository balanceRepository,
                                DepotRepository depotRepository,
                                AssetRepository assetRepository,
                                AssetQuantityRepository quantityRepository,
                                @Value("${traderepublic.app-version:2.2637.14}") String appVersion) {
        this.appVersion         = appVersion;
        this.objectMapper       = objectMapper;
        this.assetSearchService = assetSearchService;
        this.configRepository   = configRepository;
        this.bankRepository     = bankRepository;
        this.accountRepository  = accountRepository;
        this.balanceRepository  = balanceRepository;
        this.depotRepository    = depotRepository;
        this.assetRepository    = assetRepository;
        this.quantityRepository = quantityRepository;
    }

    public record SyncResult(
        int balancesUpdated,
        List<String> newAccounts,
        List<ChangedPosition> changedPositions,
        List<String> newAssets,
        Long bankId
    ) {
        public int positionsUpdated() { return changedPositions.size(); }
    }

    @Transactional(readOnly = true)
    public Optional<TradeRepublicConfig> findConfig() {
        return configRepository.findAll().stream().findFirst();
    }

    /**
     * Saves a new WAF token for the given phone number (creates config if needed).
     */
    @Transactional
    public void saveWafToken(String phoneNumber, String wafToken) {
        TradeRepublicConfig config = configRepository.findByPhoneNumber(phoneNumber)
            .orElseGet(() -> {
                TradeRepublicConfig c = new TradeRepublicConfig();
                c.setPhoneNumber(phoneNumber);
                return c;
            });
        config.setWafToken(wafToken.strip());
        configRepository.save(config);
    }

    /**
     * Step 1: Initiates OTP login. Returns processId for step 2.
     * PIN is used only here and never stored.
     */
    @Transactional(readOnly = true)
    public String requestOtp(String phoneNumber, String pin) {
        String wafToken = configRepository.findByPhoneNumber(phoneNumber)
            .map(TradeRepublicConfig::getWafToken)
            .filter(t -> t != null && !t.isBlank())
            .orElseThrow(() -> new IllegalStateException(
                "Kein WAF-Token hinterlegt. Bitte zuerst den Token aus dem Browser eintragen."));
        try {
            CookieManager cookieManager = new CookieManager();
            addWafCookie(cookieManager, wafToken);
            HttpClient client = HttpClient.newBuilder()
                .cookieHandler(cookieManager)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

            String body = objectMapper.writeValueAsString(
                Map.of("phoneNumber", phoneNumber, "pin", pin));

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(TR_LOGIN))
                .header("Content-Type", "application/json")
                .header("User-Agent", USER_AGENT)
                .header("Origin", "https://app.traderepublic.com")
                .header("Referer", "https://app.traderepublic.com/login")
                .POST(HttpRequest.BodyPublishers.ofString(body));
            loginHeaders().forEach(reqBuilder::header);

            HttpResponse<String> resp = client.send(
                reqBuilder.build(),
                HttpResponse.BodyHandlers.ofString()
            );

            if (resp.statusCode() != 200) {
                log.warn("Trade Republic Login fehlgeschlagen: HTTP {} - Body: {}",
                    resp.statusCode(), resp.body());
                String detail = resp.body() == null || resp.body().isBlank()
                    ? "kein Antworttext"
                    : resp.body().strip();
                if (detail.length() > 300) detail = detail.substring(0, 300) + "...";
                throw new IllegalStateException(
                    "Anmeldung fehlgeschlagen (HTTP " + resp.statusCode() +
                    "). Antwort: " + detail +
                    " — Bitte WAF-Token prüfen, er könnte abgelaufen sein.");
            }

            JsonNode json = objectMapper.readTree(resp.body());
            if (!json.has("processId")) {
                throw new IllegalStateException("Unerwartete Antwort von Trade Republic: " + resp.body());
            }
            log.info("Trade Republic OTP angefordert für {}", phoneNumber);
            return json.get("processId").asText();

        } catch (IllegalStateException e) {
            throw e;
        } catch (IOException e) {
            throw new IllegalStateException("Verbindung zu Trade Republic fehlgeschlagen: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Verbindung unterbrochen.");
        }
    }

    /**
     * Trade Republic rejects web login calls without these since ~2026.
     * X-TR-Device-Info is a base64-encoded JSON description of the "browser".
     */
    private Map<String, String> loginHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-TR-Device-Info", deviceInfoHeader());
        headers.put("X-TR-App-Version", appVersion);
        headers.put("X-Tr-Platform", TR_PLATFORM);
        headers.put("Accept-Language", "de");
        return headers;
    }

    private String deviceInfoHeader() {
        if (deviceInfoHeader == null) {
            int offsetMinutes = ZoneId.systemDefault().getRules().getOffset(Instant.now()).getTotalSeconds() / 60;
            Map<String, Object> device = new LinkedHashMap<>();
            device.put("stableDeviceId", stableDeviceId());
            device.put("browser", "Chrome");
            device.put("browserVersion", "120.0.0.0");
            device.put("os", System.getProperty("os.name", "Windows"));
            device.put("osVersion", System.getProperty("os.version", "10"));
            device.put("timezone", ZoneId.systemDefault().getId());
            device.put("timezoneOffset", -offsetMinutes);
            device.put("screen", "1920x1080x24");
            device.put("preferredLanguages", List.of("de"));
            device.put("numberOfCores", Runtime.getRuntime().availableProcessors());
            String json = objectMapper.writeValueAsString(device);
            deviceInfoHeader = Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
        }
        return deviceInfoHeader;
    }

    private String stableDeviceId() {
        try {
            String seed = System.getProperty("os.name", "") + "|" + System.getProperty("os.arch", "")
                + "|" + System.getProperty("user.name", "");
            MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
            byte[] hash = sha512.digest(seed.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-512 nicht verfügbar", e);
        }
    }

    private void addWafCookie(CookieManager cookieManager, String wafToken) {
        HttpCookie cookie = new HttpCookie("aws-waf-token", wafToken);
        cookie.setDomain(".traderepublic.com");
        cookie.setPath("/");
        cookie.setVersion(0);
        cookieManager.getCookieStore().add(URI.create("https://api.traderepublic.com"), cookie);
    }

    /**
     * Step 2: Completes OTP login and syncs portfolio + cash.
     * No credentials are stored; session is closed after the sync.
     */
    @Transactional
    public SyncResult sync(String phoneNumber, String processId, String otp) {
        String wafToken = configRepository.findByPhoneNumber(phoneNumber)
            .map(TradeRepublicConfig::getWafToken)
            .filter(t -> t != null && !t.isBlank())
            .orElse(null);
        try {
            CookieManager cookieManager = new CookieManager();
            if (wafToken != null) addWafCookie(cookieManager, wafToken);
            HttpClient client = HttpClient.newBuilder()
                .cookieHandler(cookieManager)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

            // Complete OTP verification — session cookies set by server
            HttpRequest.Builder otpBuilder = HttpRequest.newBuilder()
                .uri(URI.create(TR_LOGIN + "/" + processId + "/" + otp.strip()))
                .header("User-Agent", USER_AGENT)
                .header("Origin", "https://app.traderepublic.com")
                .POST(HttpRequest.BodyPublishers.noBody());
            loginHeaders().forEach(otpBuilder::header);

            HttpResponse<String> otpResp = client.send(
                otpBuilder.build(),
                HttpResponse.BodyHandlers.ofString()
            );
            if (otpResp.statusCode() != 200) {
                log.warn("Trade Republic OTP-Verifikation fehlgeschlagen: HTTP {} - Body: {}",
                    otpResp.statusCode(), otpResp.body());
                String detail = otpResp.body() == null || otpResp.body().isBlank()
                    ? "kein Antworttext"
                    : otpResp.body().strip();
                if (detail.length() > 300) detail = detail.substring(0, 300) + "...";
                throw new IllegalStateException(
                    "OTP-Verifikation fehlgeschlagen (HTTP " + otpResp.statusCode() + "). Antwort: " + detail);
            }

            // Refresh session before WebSocket use
            client.send(
                HttpRequest.newBuilder()
                    .uri(URI.create(TR_SESSION))
                    .header("User-Agent", USER_AGENT)
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );

            // Get securities account number (needed for portfolio subscription)
            HttpResponse<String> accountResp = client.send(
                HttpRequest.newBuilder()
                    .uri(URI.create(TR_ACCOUNT))
                    .header("User-Agent", USER_AGENT)
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            JsonNode accountJson = objectMapper.readTree(accountResp.body());
            String secAccNo = accountJson.get("securitiesAccountNumber").asText();
            log.info("Trade Republic Depotnummer: {}", secAccNo);

            // Fetch cash + positions via WebSocket
            Map<String, BigDecimal> cashBalances = new LinkedHashMap<>();
            Map<String, BigDecimal> positions    = new LinkedHashMap<>();
            fetchViaWebSocket(client, secAccNo, cashBalances, positions);

            // Persist to database
            return persistData(phoneNumber, cashBalances, positions);

        } catch (IllegalStateException e) {
            throw e;
        } catch (IOException e) {
            throw new IllegalStateException("Verbindung zu Trade Republic fehlgeschlagen: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Verbindung unterbrochen.");
        }
    }

    // -------------------------------------------------------------------------
    // WebSocket data fetch
    // -------------------------------------------------------------------------

    private void fetchViaWebSocket(HttpClient client, String secAccNo,
                                    Map<String, BigDecimal> cashBalances,
                                    Map<String, BigDecimal> positions) {
        Map<Integer, CompletableFuture<String>> pending = new ConcurrentHashMap<>();
        AtomicInteger idCounter = new AtomicInteger(1);
        CompletableFuture<Void> connected = new CompletableFuture<>();

        WebSocket ws = client.newWebSocketBuilder()
            .header("User-Agent", USER_AGENT)
            .header("Origin", "https://app.traderepublic.com")
            .buildAsync(URI.create(TR_WS), new TrListener(pending, connected))
            .join();

        try {
            // Handshake
            send(ws, "connect 31 {\"locale\":\"de\",\"platformId\":\"webtrading\"," +
                "\"platformVersion\":\"chrome - 120.0.0.0\"," +
                "\"clientId\":\"app.traderepublic.com\",\"clientVersion\":\"5582\"}");
            connected.get(10, TimeUnit.SECONDS);

            // Cash balance
            String cashJson = sub(ws, pending, idCounter, "{\"type\":\"cash\"}");
            parseCash(cashJson, cashBalances);
            log.info("Trade Republic: {} Barpositionen", cashBalances.size());

            // Portfolio positions
            String portfolioJson = sub(ws, pending, idCounter,
                "{\"type\":\"compactPortfolioByType\",\"secAccNo\":\"" + secAccNo + "\"}");
            parsePortfolio(portfolioJson, positions);
            log.info("Trade Republic: {} Depot-Positionen", positions.size());

        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Fehler beim Datenabruf via WebSocket: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Verbindung unterbrochen.");
        } finally {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    private void send(WebSocket ws, String text) {
        ws.sendText(text, true).join();
    }

    private String sub(WebSocket ws, Map<Integer, CompletableFuture<String>> pending,
                       AtomicInteger idCounter, String payload)
            throws ExecutionException, TimeoutException, InterruptedException {
        int id = idCounter.getAndIncrement();
        CompletableFuture<String> future = new CompletableFuture<>();
        pending.put(id, future);
        ws.sendText("sub " + id + " " + payload, true).join();
        return future.get(15, TimeUnit.SECONDS);
    }

    private void parseCash(String json, Map<String, BigDecimal> out) {
        try {
            JsonNode arr = objectMapper.readTree(json);
            if (arr.isArray()) {
                for (JsonNode item : arr) {
                    String currency = item.get("currencyId").asText();
                    BigDecimal amount = new BigDecimal(item.get("amount").asText());
                    out.put(currency, amount);
                }
            }
        } catch (Exception e) {
            log.warn("Fehler beim Parsen der Barsalden: {}", e.getMessage());
        }
    }

    private void parsePortfolio(String json, Map<String, BigDecimal> out) {
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode categories = root.get("categories");
            if (categories == null || !categories.isArray()) return;
            for (JsonNode category : categories) {
                JsonNode posArr = category.get("positions");
                if (posArr == null || !posArr.isArray()) continue;
                for (JsonNode pos : posArr) {
                    JsonNode idNode = pos.has("instrumentId") ? pos.get("instrumentId") : pos.get("isin");
                    if (idNode == null) continue;
                    String isin = idNode.asText();
                    String sizeStr = pos.has("netSize") ? pos.get("netSize").asText() : "0";
                    BigDecimal qty = new BigDecimal(sizeStr);
                    if (qty.compareTo(BigDecimal.ZERO) > 0) {
                        out.put(isin, qty);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Fehler beim Parsen der Depot-Positionen: {}", e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // Database persistence
    // -------------------------------------------------------------------------

    private SyncResult persistData(String phoneNumber,
                                    Map<String, BigDecimal> cashBalances,
                                    Map<String, BigDecimal> positions) {
        TradeRepublicConfig config = configRepository.findByPhoneNumber(phoneNumber)
            .orElseGet(() -> {
                TradeRepublicConfig c = new TradeRepublicConfig();
                c.setPhoneNumber(phoneNumber);
                return c;
            });

        if (config.getBank() == null) {
            Bank bank = new Bank();
            bank.setName("Trade Republic");
            config.setBank(bankRepository.save(bank));
        }
        Bank bank = config.getBank();
        configRepository.save(config);

        LocalDate today = LocalDate.now();
        int balancesUpdated = 0;
        List<String> newAccounts = new ArrayList<>();

        for (Map.Entry<String, BigDecimal> entry : cashBalances.entrySet()) {
            String currency = entry.getKey();
            BigDecimal amount = entry.getValue();

            Account account = accountRepository.findByBankIdOrderByAccountNumberAsc(bank.getId())
                .stream()
                .filter(a -> currency.equalsIgnoreCase(a.getCurrency()))
                .findFirst()
                .orElseGet(() -> {
                    Account a = new Account();
                    a.setBank(bank);
                    a.setCurrency(currency);
                    a.setAccountNumber("Trade Republic " + currency);
                    a.setAssetAllocation(AssetAllocation.RISIKOFREI);
                    newAccounts.add(currency);
                    return accountRepository.save(a);
                });

            AccountBalance bal = balanceRepository.findByAccountAndDate(account, today)
                .orElseGet(() -> {
                    AccountBalance b = new AccountBalance();
                    b.setAccount(account);
                    b.setDate(today);
                    return b;
                });
            bal.setBalance(amount.multiply(account.getOwnershipFactor()));
            balanceRepository.save(bal);
            balancesUpdated++;
        }

        Depot depot = depotRepository.findByBankIdAndName(bank.getId(), "Trade Republic")
            .orElseGet(() -> {
                Depot d = new Depot();
                d.setName("Trade Republic");
                d.setBank(bank);
                return depotRepository.save(d);
            });

        List<ChangedPosition> changedPositions = new ArrayList<>();
        List<String> newAssets = new ArrayList<>();

        for (Map.Entry<String, BigDecimal> entry : positions.entrySet()) {
            String isin = entry.getKey();
            BigDecimal newQty = entry.getValue().multiply(depot.getOwnershipFactor());

            Asset asset = assetRepository.findFirstByIsinAndArchivedFalse(isin)
                .or(() -> assetRepository.findFirstByArchivedTrueAndIsin(isin))
                .orElseGet(() -> createAssetFromIsin(isin, newAssets));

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
                changedPositions.add(new ChangedPosition(asset.getName(), isin, oldQty, newQty));
            }
        }

        return new SyncResult(balancesUpdated, newAccounts, changedPositions, newAssets, bank.getId());
    }

    private Asset createAssetFromIsin(String isin, List<String> newAssets) {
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
                log.info("Asset via Yahoo Finance aufgelöst: {} → {}", isin, a.getName());
            } else {
                a.setName(isin);
                a.setCurrency("EUR");
                log.warn("Kein Yahoo-Finance-Treffer für ISIN {}, verwende ISIN als Namen", isin);
            }
        } catch (Exception e) {
            a.setName(isin);
            a.setCurrency("EUR");
            log.warn("Yahoo-Finance-Suche für {} fehlgeschlagen: {}", isin, e.getMessage());
        }
        Asset saved = assetRepository.save(a);
        newAssets.add(saved.getName());
        return saved;
    }

    // -------------------------------------------------------------------------
    // WebSocket listener
    // -------------------------------------------------------------------------

    private static class TrListener implements WebSocket.Listener {

        private final Map<Integer, CompletableFuture<String>> pending;
        private final CompletableFuture<Void> connected;
        private final StringBuilder buf = new StringBuilder();

        TrListener(Map<Integer, CompletableFuture<String>> pending, CompletableFuture<Void> connected) {
            this.pending   = pending;
            this.connected = connected;
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String msg = buf.toString();
                buf.setLength(0);
                dispatch(msg);
            }
            ws.request(1);
            return null;
        }

        private void dispatch(String msg) {
            if ("connected".equals(msg)) {
                connected.complete(null);
                return;
            }
            int sp = msg.indexOf(' ');
            if (sp < 0) return;
            try {
                int id = Integer.parseInt(msg.substring(0, sp));
                if (msg.length() <= sp + 2) return;
                char code = msg.charAt(sp + 1);
                String payload = msg.substring(sp + 2).strip();
                CompletableFuture<String> f = pending.remove(id);
                if (f == null) return;
                if (code == 'A') {
                    f.complete(payload);
                } else if (code == 'E') {
                    f.completeExceptionally(new IllegalStateException("Trade Republic Fehler: " + payload));
                }
            } catch (NumberFormatException ignored) {}
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            connected.completeExceptionally(error);
            pending.values().forEach(f -> f.completeExceptionally(error));
        }
    }
}

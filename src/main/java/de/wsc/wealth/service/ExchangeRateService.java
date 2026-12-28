package de.wsc.wealth.service;

import de.wsc.wealth.repository.AssetRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
public class ExchangeRateService {

    private static final Logger log = LoggerFactory.getLogger(ExchangeRateService.class);

    private final AssetRepository assetRepository;
    private final PriceService priceService;
    private final Map<String, BigDecimal> rateCache = new ConcurrentHashMap<>();

    private final Map<String, Instant> failedAt = new ConcurrentHashMap<>();
    private static final Duration RETRY_AFTER = Duration.ofMinutes(5);

    public ExchangeRateService(AssetRepository assetRepository, PriceService priceService) {
        this.assetRepository = assetRepository;
        this.priceService = priceService;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(cron = "0 30 18 * * MON-FRI")
    public void refresh() {
        Set<String> currencies = assetRepository.findAll().stream()
            .map(a -> a.getCurrency())
            .filter(c -> c != null && !"EUR".equalsIgnoreCase(c))
            .collect(Collectors.toSet());

        for (String currency : currencies) {
            try {
                BigDecimal rate = priceService.fetchPrice(currency + "EUR=X");
                rateCache.put(currency.toUpperCase(), rate);
                log.debug("EUR rate for {}: {}", currency, rate);
            } catch (Exception e) {
                log.warn("Failed to fetch EUR rate for {}: {}", currency, e.getMessage());
            }
        }
    }

    public BigDecimal toEur(BigDecimal price, String currency) {
        if (price == null) return null;
        if (currency == null || "EUR".equalsIgnoreCase(currency)) return price;
        BigDecimal rate = rateToEur(currency);
        return rate != null ? price.multiply(rate).setScale(4, RoundingMode.HALF_UP) : null;
    }

    public BigDecimal getEurToRate(String currency) {
        if (currency == null || "EUR".equalsIgnoreCase(currency)) return BigDecimal.ONE;
        BigDecimal toEurRate = rateToEur(currency);
        if (toEurRate == null || toEurRate.compareTo(BigDecimal.ZERO) == 0) return null;
        return BigDecimal.ONE.divide(toEurRate, 6, RoundingMode.HALF_UP);
    }

    /**
     * The cached rate, fetched on demand: a currency that first appears after startup (e.g. through an
     * import into a new database) must not wait for the next scheduled refresh. A failed fetch is not
     * repeated for a few minutes, so that pages stay fast without a network.
     */
    private BigDecimal rateToEur(String currency) {
        String key = currency.toUpperCase();
        BigDecimal cached = rateCache.get(key);
        if (cached != null) return cached;
        Instant failed = failedAt.get(key);
        if (failed != null && failed.isAfter(Instant.now().minus(RETRY_AFTER))) return null;
        try {
            BigDecimal rate = priceService.fetchPrice(key + "EUR=X");
            if (rate != null) {
                rateCache.put(key, rate);
                return rate;
            }
        } catch (Exception e) {
            log.warn("Failed to fetch EUR rate for {}: {}", currency, e.getMessage());
        }
        failedAt.put(key, Instant.now());
        return null;
    }

    public Map<String, BigDecimal> getRates() {
        return Collections.unmodifiableMap(rateCache);
    }
}

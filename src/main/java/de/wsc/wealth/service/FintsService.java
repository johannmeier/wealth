package de.wsc.wealth.service;

import de.wsc.wealth.domain.*;
import de.wsc.wealth.dto.ChangedPosition;
import de.wsc.wealth.repository.*;
import org.kapott.hbci.GV.HBCIJob;
import org.kapott.hbci.GV_Result.GVRSaldoReq;
import org.kapott.hbci.GV_Result.GVRWPDepotList;
import org.kapott.hbci.callback.AbstractHBCICallback;
import org.kapott.hbci.callback.HBCICallback;
import org.kapott.hbci.exceptions.HBCI_Exception;
import org.kapott.hbci.exceptions.ProcessException;
import org.kapott.hbci.manager.BankInfo;
import org.kapott.hbci.manager.HBCIHandler;
import org.kapott.hbci.manager.HBCIUtils;
import org.kapott.hbci.manager.HBCIVersion;
import org.kapott.hbci.manager.MatrixCode;
import org.kapott.hbci.manager.QRCode;
import org.kapott.hbci.passport.HBCIPassport;
import org.kapott.hbci.passport.HBCIPassportPinTanMemory;
import org.kapott.hbci.status.HBCIExecStatus;
import org.kapott.hbci.structures.Konto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Read-only FinTS (HKSAL/HKWPD) integration.
 *
 * Unlike {@link TradeRepublicService} — where the remote server tracks the OTP dialog itself —
 * HBCI4Java blocks synchronously inside {@link HBCIHandler#execute()} and asks for the TAN via a
 * callback. To offer the same two-phase HTTP flow (start → show TAN challenge → submit TAN), the
 * whole HBCI dialog runs on a background thread per process id, and the callback blocks on a
 * future that {@link #submitTan(String, String)} completes.
 *
 * Credentials are never persisted: userId and PIN only ever exist as method parameters / in the
 * in-memory {@link DialogState} for the duration of one dialog, matching {@link TradeRepublicService}
 * (PIN never written to an entity).
 */
@Service
public class FintsService {

    private static final Logger log = LoggerFactory.getLogger(FintsService.class);

    private static final Duration CHALLENGE_WAIT = Duration.ofSeconds(30);
    private static final Duration TAN_WAIT = Duration.ofMinutes(10);

    /**
     * HBCIUtils.init()/setParam() are process-wide static state, and it's not documented
     * whether HBCI4Java tolerates concurrent dialogs from different threads. Serializing all
     * dialogs through this lock trades away cross-bank concurrency for correctness; acceptable
     * for a single-user desktop app. Uses a ReentrantLock (not `synchronized`) specifically so a
     * thread waiting for its turn can still be cancelled via Future#cancel(true) — see
     * runDialog()/startDialog()'s CHALLENGE_WAIT timeout handling.
     */
    private static final ReentrantLock HBCI_LOCK = new ReentrantLock();

    /** Suggested defaults for the config form — researched, not guaranteed current, always overridable. See FinTS.md. */
    public record BankDefault(String bankName, String blz, String fintsUrl, String tanVerfahren, String hbciVersion) {}

    /** Default HBCI/FinTS protocol version for connections that don't specify one. */
    static final String DEFAULT_HBCI_VERSION = HBCIVersion.HBCI_300.getId();

    public static final List<BankDefault> SUGGESTED_DEFAULTS = Collections.unmodifiableList(Arrays.asList(
        new BankDefault("Norisbank", "76020070", "https://fints.norisbank.de/", "photoTAN", HBCIVersion.HBCI_300.getId()),
        new BankDefault("DKB", "12030000", "https://fints.dkb.de/fints", "pushTAN", HBCIVersion.HBCI_300.getId()),
        // BLZ 76030080 (not 76330000, the account/IBAN BLZ shown on statements) is what the
        // institute itself expects in the HBCI handshake — confirmed by HBCI4Java's own bundled
        // bank registry (blz.properties), which maps exactly this BLZ to this same FinTS URL and
        // HBCI_300. Sending 76330000 instead gets rejected with "9110: Unbekanntes Kreditinstitut".
        // An earlier version of this default also used HBCIVersion.HBCI_400 ("FinTS 4.0"), based on
        // a misreading of Consorsbank's own documentation — but FinTS 4.0 was never adopted by any
        // bank (the market stayed on FinTS 3.0), and HBCI4Java has never shipped a "hbci-400.xml"
        // syntax file for it at all, in any version checked (3.x through 4.1.18).
        new BankDefault("Consorsbank", "76030080", "https://brokerage-hbci.consorsbank.de/hbci", "901", HBCIVersion.HBCI_300.getId())
    ));

    private final FintsConfigRepository configRepository;
    private final BankRepository bankRepository;
    private final AccountRepository accountRepository;
    private final AccountBalanceRepository balanceRepository;
    private final DepotRepository depotRepository;
    private final AssetRepository assetRepository;
    private final AssetQuantityRepository quantityRepository;
    private final AssetSearchService assetSearchService;
    private final TransactionTemplate transactionTemplate;

    private final Map<String, DialogState> pendingDialogs = new ConcurrentHashMap<>();
    private final ExecutorService dialogExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "fints-dialog");
        t.setDaemon(true);
        return t;
    });

    public FintsService(FintsConfigRepository configRepository,
                        BankRepository bankRepository,
                        AccountRepository accountRepository,
                        AccountBalanceRepository balanceRepository,
                        DepotRepository depotRepository,
                        AssetRepository assetRepository,
                        AssetQuantityRepository quantityRepository,
                        AssetSearchService assetSearchService,
                        PlatformTransactionManager transactionManager) {
        this.configRepository = configRepository;
        this.bankRepository = bankRepository;
        this.accountRepository = accountRepository;
        this.balanceRepository = balanceRepository;
        this.depotRepository = depotRepository;
        this.assetRepository = assetRepository;
        this.quantityRepository = quantityRepository;
        this.assetSearchService = assetSearchService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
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

    /** Either {@code challenge} (TAN needed, call {@link #submitTan}) or {@code result} (bank allowed a TAN-free read) is set. */
    public record DialogStartResult(TanChallenge challenge, SyncResult result) {}

    public record TanChallenge(String processId, String message, String imageBase64, String imageMimeType,
                               boolean decoupled) {}

    @Transactional(readOnly = true)
    public List<FintsConfig> findAll() {
        return configRepository.findAll();
    }

    /** For the "link to existing bank" dropdown on the config form. */
    @Transactional(readOnly = true)
    public List<Bank> findAllBanks() {
        return bankRepository.findAll().stream()
            .sorted(Comparator.comparing(Bank::getName, String.CASE_INSENSITIVE_ORDER))
            .toList();
    }

    @Transactional
    public void deleteConfig(Long id) {
        configRepository.deleteById(id);
    }

    @Transactional
    public FintsConfig saveConfig(Long id, String blz, String fintsUrl, String tanVerfahren, Long bankId,
                                  BigDecimal ownershipShare, String hbciVersion) {
        FintsConfig config = id != null
            ? configRepository.findById(id).orElseGet(FintsConfig::new)
            : new FintsConfig();
        config.setBlz(blz.strip());
        config.setFintsUrl(fintsUrl.strip());
        config.setTanVerfahren(tanVerfahren == null ? null : tanVerfahren.strip());
        config.setHbciVersion(hbciVersion == null || hbciVersion.isBlank() ? null : hbciVersion.strip());
        config.setOwnershipShare(ownershipShare);
        if (bankId != null) {
            Bank bank = bankRepository.findById(bankId)
                .orElseThrow(() -> new IllegalStateException("Bank nicht gefunden."));
            configRepository.findByBankId(bankId)
                .filter(other -> !java.util.Objects.equals(other.getId(), config.getId()))
                .ifPresent(other -> {
                    throw new IllegalStateException(
                        "Diese Bank ist bereits mit einer anderen FinTS-Verbindung verknüpft (BLZ " + other.getBlz() + ").");
                });
            config.setBank(bank);
        }
        FintsConfig saved = configRepository.save(config);
        // The connection is the single source of truth for its bank's ownership share: setting
        // it here immediately applies to every account/depot already linked to that bank, not
        // just ones created by future syncs.
        if (ownershipShare != null && saved.getBank() != null) {
            applyOwnershipShare(saved.getBank(), ownershipShare);
        }
        return saved;
    }

    private void applyOwnershipShare(Bank bank, BigDecimal ownershipShare) {
        for (Account a : accountRepository.findByBankIdOrderByAccountNumberAsc(bank.getId())) {
            a.setOwnershipShare(ownershipShare);
            accountRepository.save(a);
        }
        for (Depot d : depotRepository.findByBankIdOrderByNameAsc(bank.getId())) {
            d.setOwnershipShare(ownershipShare);
            depotRepository.save(d);
        }
    }

    // -------------------------------------------------------------------------
    // Phase 1: start dialog, run HBCI4Java on a background thread until a TAN
    // challenge is available (or the bank didn't require one at all).
    // -------------------------------------------------------------------------

    public DialogStartResult startDialog(Long configId, String userId, String pin) {
        FintsConfig config = configRepository.findById(configId)
            .orElseThrow(() -> new IllegalStateException("FinTS-Konfiguration nicht gefunden."));

        String strippedUserId = userId.strip();
        if (!strippedUserId.equals(config.getUserId())) {
            config.setUserId(strippedUserId);
            configRepository.save(config);
        }

        String processId = UUID.randomUUID().toString();
        DialogState state = new DialogState(config, strippedUserId, pin.strip());
        pendingDialogs.put(processId, state);

        state.executorFuture = dialogExecutor.submit(() -> runDialog(processId, state));

        try {
            CompletableFuture.anyOf(state.challengeReady, state.rawResultFuture)
                .get(CHALLENGE_WAIT.toSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            pendingDialogs.remove(processId);
            // Best-effort: frees the thread if it's still waiting for the HBCI_LOCK or blocked in
            // an interruptible wait; a thread already stuck in blocking bank I/O may still run on
            // until its own internal timeout (sweepStaleDialogs() bounds the map-entry lifetime).
            state.executorFuture.cancel(true);
            throw new IllegalStateException("Zeitüberschreitung beim Verbindungsaufbau zur Bank.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Verbindung unterbrochen.");
        } catch (ExecutionException e) {
            pendingDialogs.remove(processId);
            throw unwrap(e);
        }

        if (state.rawResultFuture.isDone() && !state.rawResultFuture.isCompletedExceptionally()) {
            // Bank didn't require a TAN for this read-only request — finish immediately.
            pendingDialogs.remove(processId);
            RawFintsResult raw = join(state.rawResultFuture);
            SyncResult result = transactionTemplate.execute(status -> persistData(config, raw));
            return new DialogStartResult(null, result);
        }
        if (state.rawResultFuture.isCompletedExceptionally()) {
            pendingDialogs.remove(processId);
            join(state.rawResultFuture);
        }

        TanChallenge challenge = state.challenge;
        if (challenge == null) {
            pendingDialogs.remove(processId);
            throw new IllegalStateException("Unerwarteter Zustand: keine TAN-Abfrage und kein Ergebnis.");
        }
        return new DialogStartResult(challenge, null);
    }

    // -------------------------------------------------------------------------
    // Phase 2: deliver the user-entered TAN, wait for the dialog thread to
    // finish the HBCI jobs, then persist the result.
    // -------------------------------------------------------------------------

    public SyncResult submitTan(String processId, String tan) {
        DialogState state = pendingDialogs.remove(processId);
        if (state == null) {
            throw new IllegalStateException("Kein offener FinTS-Vorgang mit dieser Prozess-ID (evtl. abgelaufen).");
        }
        state.tanFuture.complete(tan.strip());

        // Deliberately not @Transactional: this wait is network I/O against the bank (up to
        // TAN_WAIT), not a DB operation — wrapping it in a transaction would hold a pooled DB
        // connection idle for the whole wait. Only the actual persistData() call below runs
        // inside a (short-lived) transaction.
        RawFintsResult raw;
        try {
            raw = state.rawResultFuture.get(TAN_WAIT.toSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new IllegalStateException("Zeitüberschreitung beim Abschluss der FinTS-Abfrage.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Verbindung unterbrochen.");
        } catch (ExecutionException e) {
            throw unwrap(e);
        }
        return transactionTemplate.execute(status -> persistData(state.config, raw));
    }

    // -------------------------------------------------------------------------
    // Background dialog execution (HBCI4Java) — runs on dialogExecutor.
    // -------------------------------------------------------------------------

    private void runDialog(String processId, DialogState state) {
        HBCICallback callback = new FintsCallback(processId, state);
        HBCIPassport passport = null;
        HBCIHandler handle = null;
        boolean locked = false;
        try {
            HBCI_LOCK.lockInterruptibly();
            locked = true;

            Properties props = new Properties();
            // HBCI4Java keeps one client (incl. its callback) per thread group and reuses it if it
            // still exists. Without discarding it, a later dialog was served by the PREVIOUS
            // dialog's callback — i.e. with its old user ID/PIN — and the bank rejected the login
            // although the freshly entered credentials were correct.
            HBCIUtils.done();
            HBCIUtils.init(props, callback);
            HBCIUtils.setParam("client.passport.default", "PinTan");
            HBCIUtils.setParam("client.passport.PinTan.init", "1");

            // In-memory passport: no passport file is written to disk, nothing survives the dialog.
            passport = new HBCIPassportPinTanMemory(null);
            passport.setCountry("DE");
            passport.setFilterType("Base64");

            HostPort hostPort = resolveHostPort(state.config);
            if (hostPort == null) {
                throw new IllegalStateException("Keine FinTS-Server-Adresse ermittelbar (BLZ/URL prüfen).");
            }
            // Redundant with the NEED_HOST callback below for the common case, but
            // HBCIPassportPinTanMemory's constructor already runs its own askForMissingData()
            // pass (client.passport.PinTan.init=1) before this line ever executes — so the
            // callback is what actually supplies the host in practice; this is a harmless
            // no-op once that has already happened.
            passport.setHost(hostPort.host() + hostPort.path());
            passport.setPort(hostPort.port());

            String hbciVersion = state.config.getHbciVersion() != null && !state.config.getHbciVersion().isBlank()
                ? state.config.getHbciVersion()
                : DEFAULT_HBCI_VERSION;
            handle = new HBCIHandler(hbciVersion, passport);

            Konto[] konten = passport.getAccounts();
            if (konten == null || konten.length == 0) {
                throw new IllegalStateException("Keine Konten für diese Zugangsdaten ermittelbar.");
            }

            // Konto.allowedGVs (per hbci4j's own Javadoc) is an optional hint, not the authority on
            // what a job supports — the binding check happens inside newJob()/addToQueue() itself,
            // which tryAddJob() already guards. Pre-filtering on allowedGVs risked silently
            // skipping jobs the bank does support if its string format doesn't match what we'd
            // guess, so every job is attempted against every account and let HBCI4Java decide.
            List<HBCIJob> saldoJobs = new ArrayList<>();
            List<HBCIJob> depotJobs = new ArrayList<>();
            BankInfo bankInfo = HBCIUtils.getBankInfo(state.config.getBlz());
            for (Konto k : konten) {
                // HKSAL v7+/HKWPD require the BIC in the Kontoverbindung (KTV.bic); many banks
                // (e.g. DKB) don't return it in the UPD, which makes the request fail with
                // "9160 Datenelement fehlt (KTV.bic)". Fill it from the BLZ registry.
                if ((k.bic == null || k.bic.isBlank()) && bankInfo != null && bankInfo.getBic() != null) {
                    k.bic = bankInfo.getBic();
                }
            }

            // DKB (and others) accept only ONE TAN-protected job per message: queueing one HKSAL
            // per account made HBCI4Java append one HKTAN each, and the bank rejected the lot with
            // 9010/9160 (TAN2Step7). So: a single "all accounts" HKSAL if possible, otherwise one
            // job per execute().
            List<String> errors = new ArrayList<>();
            boolean saldoDone = false;
            if (konten.length > 1) {
                saldoDone = runSingleJob(handle, "SaldoReqAll", konten[0], saldoJobs, errors);
            }
            if (!saldoDone) {
                for (Konto k : konten) {
                    runSingleJob(handle, "SaldoReq", k, saldoJobs, errors);
                }
            }

            // Depots likewise one job per execute(); HKWPD only for accounts the bank lists it for
            // (sending it for a plain Girokonto gets the message rejected). A depot failure must
            // not discard the balances already fetched.
            boolean anyAllowedGvs = false;
            for (Konto k : konten) {
                if (k.allowedGVs != null && !k.allowedGVs.isEmpty()) anyAllowedGvs = true;
            }
            for (Konto k : konten) {
                boolean supportsDepot = !anyAllowedGvs
                    || (k.allowedGVs != null && k.allowedGVs.stream().anyMatch(gv -> gv != null && gv.toString().contains("HKWPD")));
                if (supportsDepot) {
                    runSingleJob(handle, "WPDepotList", k, depotJobs, errors);
                } else {
                    log.info("Depotabfrage für Konto {} übersprungen (HKWPD nicht erlaubt)", k.number);
                }
            }
            if (saldoJobs.isEmpty() && depotJobs.isEmpty()) {
                throw new IllegalStateException(errors.isEmpty()
                    ? "Weder Saldo- noch Depotabfrage von der Bank unterstützt."
                    : "FinTS-Abfrage fehlgeschlagen: " + errors.get(errors.size() - 1));
            }
            if (!errors.isEmpty()) {
                log.warn("Teilweise fehlgeschlagene FinTS-Abfragen (übrige Ergebnisse werden übernommen): {}", errors);
            }

            RawFintsResult raw = extractResult(saldoJobs, depotJobs);
            state.rawResultFuture.complete(raw);

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("FinTS-Dialog {} abgebrochen (Timeout/Interrupt)", processId);
            // rawResultFuture must settle before challengeReady: startDialog() races both futures
            // via CompletableFuture.anyOf(...), so completing rawResultFuture first guarantees the
            // waiting thread observes the real (exceptional) outcome instead of a still-pending
            // challenge with no result — see fixed startDialog() error handling.
            state.rawResultFuture.completeExceptionally(new IllegalStateException("FinTS-Vorgang abgebrochen."));
            state.challengeReady.complete(null);
        } catch (Exception e) {
            // HBCIHandler's constructor (and other HBCI4Java entry points) wrap every failure
            // during the actual bank handshake in a generic "can not create HBCI handle" /
            // similar outer message, with the real cause only reachable via getCause() — walk
            // the chain so the log and the user-facing message show what actually went wrong.
            String detail = state.lastBankError != null ? state.lastBankError : describeErrorChain(e);
            log.warn("FinTS-Dialog {} fehlgeschlagen: {}", processId, detail);
            state.rawResultFuture.completeExceptionally(
                e instanceof IllegalStateException ? e : new IllegalStateException("FinTS-Fehler: " + detail, e));
            state.challengeReady.complete(null);
        } finally {
            if (handle != null) handle.close();
            if (passport != null) passport.close();
            if (locked) {
                HBCIUtils.done();
                HBCI_LOCK.unlock();
            }
        }
    }

    /** Queues one job and executes it in its own message; returns true and records the job on success. */
    private boolean runSingleJob(HBCIHandler handle, String jobName, Konto k, List<HBCIJob> okJobs, List<String> errors) {
        List<HBCIJob> tmp = new ArrayList<>();
        tryAddJob(handle, jobName, k, tmp);
        if (tmp.isEmpty()) return false;
        HBCIExecStatus status = handle.execute();
        if (!status.isOK()) {
            errors.add(jobName + " (" + k.number + "): " + status.getErrorString());
            return false;
        }
        okJobs.addAll(tmp);
        return true;
    }

    /**
     * Not every account supports every job (e.g. a plain Girokonto has no Wertpapierdepot, so
     * WPDepotList genuinely doesn't apply) — a missing GV must skip that job for that account,
     * not abort the whole sync. HBCI4Java throws on newJob()/addToQueue() when a GV isn't
     * actually available, which is the expected, common case here.
     */
    private void tryAddJob(HBCIHandler handle, String jobName, Konto k, List<HBCIJob> jobs) {
        try {
            HBCIJob job = handle.newJob(jobName);
            job.setParam("my", k);
            job.addToQueue();
            jobs.add(job);
        } catch (Exception e) {
            log.info("{} für Konto {} nicht verfügbar: {}", jobName, k.number, e.getMessage());
        }
    }

    /**
     * Purges dialogs the user abandoned after seeing a TAN challenge (closed the tab, never
     * submitted). Purely in-memory bookkeeping — never touches the DB or the bank, so it doesn't
     * conflict with the "no automatic FinTS sync" design decision in FinTS.md.
     */
    @Scheduled(fixedDelay = 5 * 60 * 1000)
    void sweepStaleDialogs() {
        Instant cutoff = Instant.now().minus(TAN_WAIT).minusSeconds(60);
        pendingDialogs.entrySet().removeIf(e -> e.getValue().createdAt.isBefore(cutoff));
    }

    /**
     * Falls back to HBCI4Java's own BLZ registry when the configured FinTS URL doesn't yield a
     * usable host (e.g. blank, or the bank's PIN/TAN address isn't in the registry either — in
     * which case this returns null and the caller must fail with a clear message).
     *
     * HBCI4Java's PinTan passport treats "host" as host[/path] combined (CommPinTan.ping() splits
     * it back apart on the first "/", with the numeric port coming from a separate field) — so
     * the path segment of the FinTS URL (e.g. "/hbci") MUST be preserved here. Dropping it made
     * every request hit the bank's bare hostname root instead of the actual FinTS endpoint, which
     * many banks answer with an HTTP redirect — and since the POST body is sent in fixed-length
     * streaming mode, Java can't replay it to follow the redirect, failing with
     * "HttpRetryException: cannot retry due to redirection, in streaming mode".
     */
    private HostPort resolveHostPort(FintsConfig config) {
        HostPort fromConfig = extractHostPort(config.getFintsUrl());
        if (fromConfig != null && !fromConfig.host().isBlank()) {
            return fromConfig;
        }
        BankInfo info = HBCIUtils.getBankInfo(config.getBlz());
        HostPort fromRegistry = info != null ? extractHostPort(info.getPinTanAddress()) : null;
        return fromRegistry != null && !fromRegistry.host().isBlank() ? fromRegistry : null;
    }

    /**
     * Walks an exception's cause chain and joins each distinct message, since HBCI4Java wraps
     * real failures (network/TLS errors, bank-side rejections, etc.) in generic outer messages
     * like "can not create HBCI handle" — the useful detail is only in the cause(s).
     *
     * A {@link ProcessException} (e.g. the sync-sysid step in HBCIDialogSync) is a special case:
     * its message is itself just another generic wrapper ("error while fetching new sysid from
     * institute") — the bank's actual Rückmeldungscode/text lives in its HBCIMsgStatus, not in
     * getMessage(), so it has to be pulled out separately.
     */
    private static String describeErrorChain(Throwable e) {
        StringBuilder sb = new StringBuilder();
        Throwable current = e;
        String last = null;
        while (current != null) {
            String msg = current.getMessage();
            if (msg != null && !msg.isBlank() && !msg.equals(last)) {
                if (sb.length() > 0) sb.append(" – ursächlich: ");
                sb.append(msg);
                last = msg;
            }
            if (current instanceof ProcessException pe && pe.getMsgStatus() != null) {
                String bankError = pe.getMsgStatus().getErrorString();
                if (bankError != null && !bankError.isBlank() && !bankError.equals(last)) {
                    sb.append(" (").append(bankError).append(")");
                    last = bankError;
                }
            }
            current = current.getCause() == current ? null : current.getCause();
        }
        return sb.length() > 0 ? sb.toString() : e.getClass().getSimpleName();
    }

    private record HostPort(String host, int port, String path) {}

    /** Very small URL→host[:port]+path extraction; FinTS URLs are plain https://host[:port][/path]. */
    private HostPort extractHostPort(String url) {
        if (url == null || url.isBlank()) return null;
        String stripped = url.strip().replaceFirst("^https?://", "");
        int slash = stripped.indexOf('/');
        String hostPort = slash >= 0 ? stripped.substring(0, slash) : stripped;
        String path = slash >= 0 ? stripped.substring(slash) : "";
        int colon = hostPort.indexOf(':');
        if (colon < 0) return new HostPort(hostPort, 443, path);
        try {
            return new HostPort(hostPort.substring(0, colon), Integer.parseInt(hostPort.substring(colon + 1)), path);
        } catch (NumberFormatException e) {
            return new HostPort(hostPort.substring(0, colon), 443, path);
        }
    }

    // Package-private (not private) so FintsServiceTest can exercise persistData() directly
    // without going through a live HBCI4Java dialog.
    record RawFintsResult(List<RawBalance> balances, List<RawPosition> positions) {}
    record RawBalance(String accountNumber, String iban, String currency, BigDecimal amount) {}
    record RawPosition(String depotAccountNumber, String isin, String name, BigDecimal quantity) {}

    private RawFintsResult extractResult(List<HBCIJob> saldoJobs, List<HBCIJob> depotJobs) {
        List<RawBalance> balances = new ArrayList<>();
        for (HBCIJob job : saldoJobs) {
            GVRSaldoReq result = (GVRSaldoReq) job.getJobResult();
            if (!result.isOK()) {
                log.warn("HKSAL fehlgeschlagen: {}", result);
                continue;
            }
            for (GVRSaldoReq.Info info : result.getEntries()) {
                if (info.ready == null || info.ready.value == null) continue;
                balances.add(new RawBalance(
                    info.konto != null ? info.konto.number : null,
                    info.konto != null ? info.konto.iban : null,
                    info.ready.value.getCurr(),
                    info.ready.value.getBigDecimalValue()));
            }
        }

        List<RawPosition> positions = new ArrayList<>();
        for (HBCIJob job : depotJobs) {
            GVRWPDepotList result = (GVRWPDepotList) job.getJobResult();
            if (!result.isOK()) {
                log.warn("HKWPD fehlgeschlagen: {}", result);
                continue;
            }
            for (GVRWPDepotList.Entry entry : result.getEntries()) {
                String depotAccountNumber = entry.depot != null ? entry.depot.number : null;
                for (GVRWPDepotList.Entry.Gattung g : entry.getEntries()) {
                    if (g.saldo == null || g.saldo_type != GVRWPDepotList.Entry.SALDO_TYPE_STCK) continue;
                    positions.add(new RawPosition(depotAccountNumber, g.isin, g.name, g.saldo.getValue()));
                }
            }
        }
        return new RawFintsResult(balances, positions);
    }

    // -------------------------------------------------------------------------
    // Database persistence — mirrors TradeRepublicService.persistData.
    // -------------------------------------------------------------------------

    /**
     * The BLZ's official Bundesbank-registered institute name (from HBCIUtils) is often not the
     * consumer-facing brand — e.g. BLZ 76020070 resolves to "UniCredit Bank - HypoVereinsbank"
     * even though the bank is marketed as "norisbank". Prefer the known brand name for the banks
     * this app ships defaults for; fall back to the BLZ registry, then a plain placeholder.
     */
    private String resolveBankName(String blz) {
        for (BankDefault d : SUGGESTED_DEFAULTS) {
            if (d.blz().equals(blz)) return d.bankName();
        }
        String name = HBCIUtils.getNameForBLZ(blz);
        return name != null && !name.isBlank() ? name : ("FinTS " + blz);
    }

    SyncResult persistData(FintsConfig config, RawFintsResult raw) {
        if (config.getBank() == null) {
            Bank bank = new Bank();
            bank.setName(resolveBankName(config.getBlz()));
            config.setBank(bankRepository.save(bank));
        }
        Bank bank = config.getBank();
        configRepository.save(config);

        LocalDate today = LocalDate.now();
        int balancesUpdated = 0;
        List<String> newAccounts = new ArrayList<>();

        for (RawBalance rb : raw.balances()) {
            String accountNumber = rb.accountNumber() != null ? rb.accountNumber() : rb.iban();
            if (accountNumber == null) continue;
            String currency = rb.currency() != null ? rb.currency() : "EUR";

            // Matched by IBAN alone (normalized, whitespace-insensitive) — it uniquely identifies
            // the account, including distinguishing currency sub-accounts that share a Kontonummer.
            // Existing accounts may have it stored with spaces (e.g. copied from a statement).
            String finalAccountNumber = accountNumber;
            String normalizedIban = normalizeIdentifier(rb.iban());
            Account account = accountRepository.findByBankIdOrderByAccountNumberAsc(bank.getId())
                .stream()
                .filter(a -> normalizedIban != null && normalizedIban.equals(normalizeIdentifier(a.getIban())))
                .findFirst()
                .or(() -> normalizedIban != null ? Optional.empty()
                    : findByAccountNumberOnly(bank, finalAccountNumber))
                .orElseGet(() -> {
                    Account a = new Account();
                    a.setBank(bank);
                    a.setAccountNumber(finalAccountNumber);
                    a.setIban(rb.iban());
                    a.setCurrency(currency);
                    a.setAssetAllocation(AssetAllocation.RISIKOFREI);
                    a.setOwnershipShare(config.getOwnershipShare());
                    newAccounts.add(finalAccountNumber);
                    return accountRepository.save(a);
                });

            AccountBalance bal = balanceRepository.findByAccountAndDate(account, today)
                .orElseGet(() -> {
                    AccountBalance b = new AccountBalance();
                    b.setAccount(account);
                    b.setDate(today);
                    return b;
                });
            // Scaled by the account's ownership share at write time, e.g. for a jointly owned
            // account: only this user's portion of the reported balance is stored.
            bal.setBalance(rb.amount().multiply(account.getOwnershipFactor()));
            balanceRepository.save(bal);
            balancesUpdated++;
        }

        // One FinTS connection can report several real depots (e.g. Consorsbank: multiple
        // Wertpapierdepots under one login) — resolved per depot number, cached per sync run.
        Map<String, Depot> depotsByNumber = new HashMap<>();
        long distinctDepotNumbers = raw.positions().stream()
            .map(RawPosition::depotAccountNumber)
            .filter(n -> n != null && !n.isBlank())
            .distinct().count();

        List<ChangedPosition> changedPositions = new ArrayList<>();
        List<String> newAssets = new ArrayList<>();

        for (RawPosition rp : raw.positions()) {
            if (rp.isin() == null || rp.isin().isBlank()) continue;
            String isin = rp.isin();
            Depot depot = depotsByNumber.computeIfAbsent(
                rp.depotAccountNumber() == null ? "" : rp.depotAccountNumber(),
                num -> resolveDepot(bank, num, config.getOwnershipShare(), distinctDepotNumbers == 1));
            // Scaled by the depot's ownership share at write time, e.g. for a jointly owned
            // depot: only this user's portion of the reported quantity is stored.
            BigDecimal newQty = rp.quantity().multiply(depot.getOwnershipFactor());

            Asset asset = assetRepository.findFirstByIsinAndArchivedFalse(isin)
                .or(() -> assetRepository.findFirstByArchivedTrueAndIsin(isin))
                .orElseGet(() -> createAssetFromIsin(isin, rp.name(), newAssets));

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

    /**
     * Fallback for banks that report no IBAN (e.g. DKB): matches an existing account whose stored
     * Kontonummer or IBAN ends in the reported account number. Only a unique match counts, and
     * very short numbers are ignored, so two different accounts are never merged by accident.
     */
    private Optional<Account> findByAccountNumberOnly(Bank bank, String accountNumber) {
        String num = accountNumber == null ? "" : accountNumber.replaceAll("\\s+", "").replaceFirst("^0+", "");
        if (num.length() < 6) return Optional.empty();
        List<Account> matches = accountRepository.findByBankIdOrderByAccountNumberAsc(bank.getId()).stream()
            .filter(a -> {
                String an = normalizeIdentifier(a.getAccountNumber());
                String iban = normalizeIdentifier(a.getIban());
                return (an != null && an.replaceFirst("^0+", "").equals(num))
                    || (iban != null && iban.endsWith(num));
            })
            .toList();
        return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
    }

    /** Strips whitespace and normalizes case so "DE12 3456 ..." matches "DE123456...". */
    private static String normalizeIdentifier(String s) {
        return s == null ? null : s.replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
    }

    /**
     * Reuses an existing Depot of this bank, preferably the one with the bank-reported depot number,
     * else one whose name contains it (e.g. "Consorsbank 123456789") — avoids collapsing multiple
     * real depots under one login into a single Depot record. A depot carrying a different number is
     * never taken. A matched depot without a number takes it over if the match is unambiguous.
     * Falls back to a single bank-named depot when no number was reported at all (e.g. a bank that
     * doesn't expose one), and creates a new depot when nothing matches a reported number.
     */
    private Depot resolveDepot(Bank bank, String depotNumber, BigDecimal ownershipShare, boolean onlyDepotReported) {
        if (depotNumber.isBlank()) {
            return depotRepository.findByBankIdAndName(bank.getId(), bank.getName())
                .orElseGet(() -> createDepot(bank, bank.getName(), null, ownershipShare));
        }
        String number = depotNumber.strip();
        List<Depot> bankDepots = depotRepository.findByBankIdOrderByNameAsc(bank.getId());
        Optional<Depot> byNumber = bankDepots.stream()
            .filter(d -> number.equals(d.getDepotNumber()))
            .findFirst();
        if (byNumber.isPresent()) return byNumber.get();

        List<Depot> unnumbered = bankDepots.stream().filter(d -> d.getDepotNumber() == null).toList();
        List<Depot> byName = unnumbered.stream()
            .filter(d -> d.getName() != null && d.getName().contains(number))
            .toList();
        if (!byName.isEmpty()) {
            return byName.size() == 1 ? assignDepotNumber(byName.get(0), number) : byName.get(0);
        }
        // The bank reports exactly one depot and the user has exactly one manually created
        // depot for it (e.g. named just "DKB", without the number): that's the same depot.
        // Not if its name is itself a number, i.e. another depot's number.
        if (onlyDepotReported && bankDepots.size() == 1 && unnumbered.size() == 1) {
            Depot only = unnumbered.get(0);
            if (only.getName() == null || !only.getName().strip().matches("\\d+")) {
                return assignDepotNumber(only, number);
            }
        }
        return createDepot(bank, bank.getName() + " " + number, number, ownershipShare);
    }

    private Depot assignDepotNumber(Depot depot, String number) {
        depot.setDepotNumber(number);
        return depotRepository.save(depot);
    }

    private Depot createDepot(Bank bank, String name, String depotNumber, BigDecimal ownershipShare) {
        Depot d = new Depot();
        d.setName(name);
        d.setDepotNumber(depotNumber);
        d.setBank(bank);
        d.setOwnershipShare(ownershipShare);
        return depotRepository.save(d);
    }

    private Asset createAssetFromIsin(String isin, String fallbackName, List<String> newAssets) {
        Asset a = new Asset();
        a.setIsin(isin);
        try {
            var results = assetSearchService.search(isin, "EUR");
            if (!results.isEmpty()) {
                var r = results.get(0);
                a.setName(r.getOrDefault("name", fallbackName != null ? fallbackName : isin));
                String sym = r.get("symbol");
                if (sym != null && !sym.isBlank()) a.setSymbol(sym);
                a.setCurrency(r.getOrDefault("currency", "EUR"));
                log.info("Asset via Yahoo Finance aufgelöst: {} → {}", isin, a.getName());
            } else {
                a.setName(fallbackName != null && !fallbackName.isBlank() ? fallbackName : isin);
                a.setCurrency("EUR");
                log.warn("Kein Yahoo-Finance-Treffer für ISIN {}, verwende Bank-Namen/ISIN", isin);
            }
        } catch (Exception e) {
            a.setName(fallbackName != null && !fallbackName.isBlank() ? fallbackName : isin);
            a.setCurrency("EUR");
            log.warn("Yahoo-Finance-Suche für {} fehlgeschlagen: {}", isin, e.getMessage());
        }
        Asset saved = assetRepository.save(a);
        newAssets.add(saved.getName());
        return saved;
    }

    private static RuntimeException unwrap(ExecutionException e) {
        Throwable cause = e.getCause();
        return cause instanceof RuntimeException re ? re : new IllegalStateException(cause);
    }

    private static <T> T join(CompletableFuture<T> future) {
        try {
            return future.get();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Verbindung unterbrochen.");
        } catch (ExecutionException e) {
            throw unwrap(e);
        }
    }

    // -------------------------------------------------------------------------
    // Per-dialog state shared between the background HBCI thread and the two
    // HTTP-facing methods above.
    // -------------------------------------------------------------------------

    private static final class DialogState {
        final FintsConfig config;
        final String userId;
        final String pin;
        final Instant createdAt = Instant.now();
        final CompletableFuture<Void> challengeReady = new CompletableFuture<>();
        final CompletableFuture<String> tanFuture = new CompletableFuture<>();
        final CompletableFuture<RawFintsResult> rawResultFuture = new CompletableFuture<>();
        volatile TanChallenge challenge;
        volatile Future<?> executorFuture;
        /** Last HAVE_ERROR message from the bank during this dialog — HBCI4Java only relays
            the real cause of a failed handshake via this callback, wrapping the exception
            itself in a generic message (e.g. "can not create HBCI handle"). */
        volatile String lastBankError;

        DialogState(FintsConfig config, String userId, String pin) {
            this.config = config;
            this.userId = userId;
            this.pin = pin;
        }
    }

    /**
     * Bridges HBCI4Java's synchronous, blocking callback to the two-phase HTTP flow: publishes
     * the TAN challenge (text or, for photoTAN/QR-TAN, an image) and blocks on {@link DialogState#tanFuture}
     * until {@link #submitTan(String, String)} completes it.
     */
    private final class FintsCallback extends AbstractHBCICallback {

        private final String processId;
        private final DialogState state;
        private boolean pinRejected;

        FintsCallback(String processId, DialogState state) {
            this.processId = processId;
            this.state = state;
        }

        @Override
        public void log(String msg, int level, Date date, StackTraceElement trace) {
            // Intentionally quiet; HBCIExecStatus already surfaces errors to the caller.
        }

        @Override
        public void status(HBCIPassport passport, int statusTag, Object[] o) {
        }

        @Override
        public void callback(HBCIPassport passport, int reason, String msg, int datatype, StringBuffer retData) {
            switch (reason) {
                case NEED_PASSPHRASE_LOAD:
                case NEED_PASSPHRASE_SAVE:
                    // In-memory passport isn't written to disk; any value satisfies the API.
                    retData.replace(0, retData.length(), state.pin);
                    break;

                case WRONG_PIN:
                    // The bank rejected the PIN. Remember it so NEED_PT_PIN below never resends it:
                    // repeated wrong PINs lock the online-banking user (DKB locks quickly).
                    pinRejected = true;
                    break;

                case NEED_PT_PIN:
                    // HBCI4Java legitimately asks for the PIN several times per dialog (e.g. once
                    // per sub-dialog), so only refuse after the bank actually rejected it.
                    if (pinRejected) {
                        state.lastBankError = "PIN wurde von der Bank abgelehnt – kein erneuter Versuch, um eine Sperre zu vermeiden.";
                        retData.replace(0, retData.length(), "");
                        break;
                    }
                    retData.replace(0, retData.length(), state.pin);
                    break;

                case NEED_BLZ:
                    retData.replace(0, retData.length(), state.config.getBlz());
                    break;

                case NEED_HOST: {
                    // Fires during HBCIPassportPinTanMemory's own constructor-time
                    // askForMissingData() pass, before runDialog()'s explicit passport.setHost()
                    // ever runs — its own fallback (HBCIUtils.getPinTanURLForBLZ) only covers
                    // banks in HBCI4Java's bundled registry, which doesn't include every bank
                    // (e.g. Consorsbank), so this must supply it from our own config too.
                    HostPort hostPort = resolveHostPort(state.config);
                    if (hostPort != null) {
                        retData.replace(0, retData.length(), hostPort.host() + hostPort.path());
                    }
                    break;
                }

                case NEED_USERID:
                case NEED_CUSTOMERID:
                    retData.replace(0, retData.length(), state.userId);
                    break;

                case NEED_PT_SECMECH: {
                    String selected = selectSecMech(retData.toString(), state.config.getTanVerfahren());
                    retData.replace(0, retData.length(), selected);
                    break;
                }

                case NEED_PT_TANMEDIA: {
                    // split() on a string with no "|" returns the whole string as its one
                    // element, so this also covers the (common) single-registered-medium case.
                    String selected = retData.toString().split("\\|")[0];
                    retData.replace(0, retData.length(), selected);
                    break;
                }

                case NEED_PT_TAN: {
                    String flicker = retData.toString();
                    if (flicker != null && !flicker.isBlank()) {
                        // chipTAN optical (flicker code): rendering this as a static/animated image
                        // for the web UI is not implemented yet (FlickerRenderer is paint()-based,
                        // not a plain byte[] image) — see FinTS.md / implementation notes.
                        throw new HBCI_Exception("chipTAN optisch wird aktuell nicht unterstützt (nur Text-TAN, photoTAN, QR-TAN).");
                    }
                    String tan = waitForTan(new TanChallenge(processId, msg, null, null, false));
                    retData.replace(0, retData.length(), tan);
                    break;
                }

                case NEED_PT_PHOTOTAN: {
                    String tan = requestImageTan(retData.toString(), msg, true);
                    retData.replace(0, retData.length(), tan);
                    break;
                }

                case NEED_PT_QRTAN: {
                    String tan = requestImageTan(retData.toString(), msg, false);
                    retData.replace(0, retData.length(), tan);
                    break;
                }

                case NEED_PT_DECOUPLED_RETRY:
                    // Consorsbank-style decoupled TAN (app push confirmation, no code to type):
                    // HBCI4Java itself sleeps and resends the status request (HKTAN process "S")
                    // internally per the bank's BPD-supplied timing until confirmed or exhausted —
                    // this callback just fires once per retry to report progress. Publish an
                    // informational, input-less challenge on the first occurrence so startDialog()
                    // returns to the browser promptly instead of blocking for however long the
                    // whole decoupled wait ends up taking; must not block here itself, since that
                    // would stall the retry loop this very callback is reporting on.
                    log.info("FinTS-Dialog {}: Decoupled-Bestätigung ausstehend, Bank wartet erneut ({})", processId, msg);
                    if (state.challenge == null) {
                        state.challenge = new TanChallenge(processId,
                            "Bitte den Abruf in Ihrer Banking-App bestätigen. Wird automatisch fortgesetzt, sobald die Bestätigung erfolgt ist.",
                            null, null, true);
                        state.challengeReady.complete(null);
                    }
                    break;

                case HAVE_ERROR:
                    log.warn("FinTS-Fehler ({}): {}", processId, msg);
                    if (msg != null && !msg.isBlank()) state.lastBankError = msg;
                    break;

                default:
                    // Not needed for a read-only HKSAL/HKWPD flow.
                    break;
            }
        }

        private String requestImageTan(String rawPayload, String msg, boolean photoTan) {
            try {
                byte[] image;
                String mimeType;
                if (photoTan) {
                    MatrixCode code = MatrixCode.tryParse(rawPayload);
                    if (code == null) return waitForTan(new TanChallenge(processId, msg, null, null, false));
                    image = code.getImage();
                    mimeType = code.getMimetype();
                } else {
                    QRCode code = QRCode.tryParse(rawPayload, msg);
                    if (code == null) return waitForTan(new TanChallenge(processId, msg, null, null, false));
                    image = code.getImage();
                    mimeType = code.getMimetype();
                }
                String base64 = image != null ? Base64.getEncoder().encodeToString(image) : null;
                return waitForTan(new TanChallenge(processId, msg, base64, mimeType, false));
            } catch (Exception e) {
                throw new HBCI_Exception("Fehler beim Aufbereiten der TAN-Grafik: " + e.getMessage(), e);
            }
        }

        private String waitForTan(TanChallenge challenge) {
            state.challenge = challenge;
            state.challengeReady.complete(null);
            try {
                return state.tanFuture.get(TAN_WAIT.toSeconds(), TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new HBCI_Exception("Verbindung unterbrochen.");
            } catch (ExecutionException | TimeoutException e) {
                throw new HBCI_Exception("Keine TAN erhalten: " + e.getMessage());
            }
        }

        private String selectSecMech(String options, String preferred) {
            String[] entries = options.split("\\|");
            if (preferred != null && !preferred.isBlank()) {
                for (String entry : entries) {
                    if (entry.toLowerCase(Locale.ROOT).contains(preferred.toLowerCase(Locale.ROOT))) {
                        return entry.split(":")[0];
                    }
                }
                log.warn("Konfiguriertes TAN-Verfahren '{}' nicht in Bank-Angebot {} gefunden, verwende erstes Verfahren.",
                    preferred, options);
            }
            return entries.length > 0 ? entries[0].split(":")[0] : "";
        }
    }
}

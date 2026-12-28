package de.wsc.wealth.domain;

import jakarta.persistence.*;

/**
 * Which security an eToro instrument is. eToro names no ISIN, so the assignment is remembered and
 * can be corrected by the user. {@code assetId} is null while the instrument is unassigned.
 */
@Entity
@Table(name = "etoro_instrument")
public class EtoroInstrument {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true)
    private long instrumentId;

    private String symbol;
    private String name;
    private Long assetId;

    /** Whether a sync has written a quantity for the assigned security, so that a sale can be recorded. */
    @Column(nullable = false)
    private boolean synced;

    public EtoroInstrument() {}

    public EtoroInstrument(long instrumentId) { this.instrumentId = instrumentId; }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public long getInstrumentId() { return instrumentId; }
    public String getSymbol() { return symbol; }
    public void setSymbol(String symbol) { this.symbol = symbol; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public Long getAssetId() { return assetId; }
    public void setAssetId(Long assetId) { this.assetId = assetId; }
    public boolean isSynced() { return synced; }
    public void setSynced(boolean synced) { this.synced = synced; }
}

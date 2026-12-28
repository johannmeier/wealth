package de.wsc.wealth.domain;

import jakarta.persistence.*;

/**
 * The eToro connection (there is only one). Bank and depot are plain ids rather than relations,
 * so that deleting them stays possible; a missing one is simply resolved again on the next sync.
 * The User Key is the private key and is deliberately not part of this entity: it is never stored.
 */
@Entity
@Table(name = "etoro_config")
public class EtoroConfig {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 2048)
    private String apiKey;

    private Long bankId;
    private Long depotId;

    public EtoroConfig() {}

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    public Long getBankId() { return bankId; }
    public void setBankId(Long bankId) { this.bankId = bankId; }
    public Long getDepotId() { return depotId; }
    public void setDepotId(Long depotId) { this.depotId = depotId; }
}

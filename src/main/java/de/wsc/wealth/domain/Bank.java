package de.wsc.wealth.domain;

import jakarta.persistence.*;
import jakarta.validation.constraints.NotBlank;

import java.math.BigDecimal;

@Entity
@Table(name = "bank")
public class Bank {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @NotBlank
    private String name;

    /** German tax exemption order (Freistellungsauftrag) granted to this bank, always in EUR. */
    @Column(precision = 12, scale = 2)
    private BigDecimal exemptionOrder;

    public Bank() {}

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public BigDecimal getExemptionOrder() { return exemptionOrder; }
    public void setExemptionOrder(BigDecimal exemptionOrder) { this.exemptionOrder = exemptionOrder; }
}

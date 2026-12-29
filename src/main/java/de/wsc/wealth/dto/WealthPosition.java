package de.wsc.wealth.dto;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

public class WealthPosition {
    private Long id;
    private String name;
    private String type; // "ASSET" or "ACCOUNT"
    private BigDecimal quantity;
    private BigDecimal price;
    private BigDecimal value;
    private BigDecimal percentage;
    private String currency;
    private String depotName;
    private Map<Long, String> depots = new LinkedHashMap<>(); // depot id -> name, sorted by name

    public WealthPosition() {}

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getType() { return type; }
    public void setType(String type) { this.type = type; }
    public BigDecimal getQuantity() { return quantity; }
    public void setQuantity(BigDecimal quantity) { this.quantity = quantity; }
    public BigDecimal getPrice() { return price; }
    public void setPrice(BigDecimal price) { this.price = price; }
    public BigDecimal getValue() { return value; }
    public void setValue(BigDecimal value) { this.value = value; }
    public BigDecimal getPercentage() { return percentage; }
    public void setPercentage(BigDecimal percentage) { this.percentage = percentage; }
    public String getCurrency() { return currency; }
    public void setCurrency(String currency) { this.currency = currency; }
    public String getDepotName() { return depotName; }
    public void setDepotName(String depotName) { this.depotName = depotName; }
    public Map<Long, String> getDepots() { return depots; }
    public void setDepots(Map<Long, String> depots) { this.depots = depots; }
}

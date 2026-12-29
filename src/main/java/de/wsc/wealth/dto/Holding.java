package de.wsc.wealth.dto;

import java.math.BigDecimal;

/**
 * One line of the overview behind a criterion value: a security in one depot, or an account
 * (then depotId and quantity are null). ounces marks coin holdings, whose quantity is in oz.
 */
public record Holding(Long assetId, Long accountId, String name, String isin, String wkn,
                      Long depotId, String depotName, BigDecimal quantity, boolean ounces,
                      BigDecimal value) {}

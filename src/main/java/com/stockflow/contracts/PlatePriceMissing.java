package com.stockflow.contracts;

import java.time.Instant;

/**
 * Published by <b>order</b> when a plate set was born with no cost because the plate price list has no price for it.
 * Nothing is refused, so nobody would notice: the quote of its SKU stays unsent until the Sales Manager saves a price.
 * The Sales Managers are told once per method while its list stays as it is. Facts only: no figure (R5).
 *
 * @param methodCode    the print method with no price
 * @param methodName    its name
 * @param listChangedAt when a price of the method was last saved or removed; null when it never had one. A list that
 *                      changed and still misses a price is worth telling again; one nobody touched is not
 */
public record PlatePriceMissing(String methodCode, String methodName, Instant listChangedAt) {
}

package com.stockflow.contracts;

import java.util.UUID;

/**
 * Published by <b>order</b> when the Sales Manager saved the price of one plate: created or changed, never for a removal,
 * which changes no plate set. Order itself prices the sets it concerns after the commit, in a transaction of their own:
 * the save holds the price's lock, and asking for the sets' locks under it would meet a set being born the other way
 * round. Facts only: no price, since the list is read again when it is used.
 *
 * @param methodCode         the print method
 * @param printProductTypeId the print product type the price is for; null for the method's general price
 * @param savedBy            who saved it: the change of each set's cost is theirs
 */
public record PlatePriceSaved(String methodCode, UUID printProductTypeId, UUID savedBy) {
}

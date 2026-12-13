package com.stockflow.product.internal.domain;

/**
 * What happens to a design over its colour limit ({@code ck_print_methods_policy}): {@code BLOCK} refuses
 * the submission, {@code REVIEW} sends it to review with the reason stated.
 */
public enum OverLimitPolicy {
    BLOCK,
    REVIEW
}

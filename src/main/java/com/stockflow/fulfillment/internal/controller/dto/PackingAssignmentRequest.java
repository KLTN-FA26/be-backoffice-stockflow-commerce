package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotNull;

import java.util.UUID;

/**
 * Hands the carton-check session of a task to another worker (08 BR-12).
 *
 * @param assignedUserId an active warehouse staff member or manager assigned to the task's warehouse
 */
public record PackingAssignmentRequest(@NotNull UUID assignedUserId) { }

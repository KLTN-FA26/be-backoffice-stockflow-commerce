package com.stockflow.product.internal.entity;

import com.stockflow.product.internal.domain.PrintLayout;
import com.stockflow.product.internal.domain.PrintRuleChangeAction;
import com.stockflow.product.internal.domain.PrintRuleTier;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * {@code product.print_rule_changes} (V20270410000100): one create, change or removal of the print configuration.
 * Append-only ({@code tg_print_rule_changes_append_only}); it names its subject by id with no key to the row, so a
 * removed row keeps its history. Not a {@code BaseEntity}: a log row has no version and is never modified.
 *
 * <p>{@link Persistable} with an explicit new flag, as every append-only log here.</p>
 */
@Entity
@Table(name = "print_rule_changes", schema = "product")
public class PrintRuleChangeJpaEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "change_set_id", nullable = false, updatable = false) private UUID changeSetId;
    @Enumerated(EnumType.STRING)
    @Column(name = "tier", nullable = false, updatable = false, length = 16) private PrintRuleTier tier;
    @Enumerated(EnumType.STRING)
    @Column(name = "action", nullable = false, updatable = false, length = 8) private PrintRuleChangeAction action;
    @Column(name = "print_method_id", updatable = false) private UUID printMethodId;
    @Column(name = "print_product_type_id", updatable = false) private UUID printProductTypeId;
    @Column(name = "variant_id", updatable = false) private UUID variantId;
    @Column(name = "print_material_id", updatable = false) private UUID printMaterialId;
    @Enumerated(EnumType.STRING)
    @Column(name = "print_layout", updatable = false, length = 16) private PrintLayout layout;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "before", updatable = false, columnDefinition = "jsonb") private Map<String, Object> before;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "after", updatable = false, columnDefinition = "jsonb") private Map<String, Object> after;
    @Column(name = "reason", updatable = false, length = 500) private String reason;
    @Column(name = "changed_by", nullable = false, updatable = false) private UUID changedBy;
    @Column(name = "changed_at", nullable = false, updatable = false) private Instant changedAt;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;

    @Transient
    private boolean fresh;

    protected PrintRuleChangeJpaEntity() {
    }

    @SuppressWarnings("java:S107") // one argument per column of the log row
    public PrintRuleChangeJpaEntity(UUID id, UUID changeSetId, PrintRuleTier tier, PrintRuleChangeAction action,
                                    UUID printMethodId, UUID printProductTypeId, UUID variantId, PrintLayout layout,
                                    Map<String, Object> before, Map<String, Object> after, String reason,
                                    UUID changedBy, Instant changedAt, UUID printMaterialId) {
        this.id = id;
        this.printMaterialId = printMaterialId;
        this.changeSetId = changeSetId;
        this.tier = tier;
        this.action = action;
        this.printMethodId = printMethodId;
        this.printProductTypeId = printProductTypeId;
        this.variantId = variantId;
        this.layout = layout;
        this.before = before;
        this.after = after;
        this.reason = reason;
        this.changedBy = changedBy;
        this.changedAt = changedAt;
        this.createdAt = changedAt;
        this.fresh = true;
    }

    @PostLoad
    @PostPersist
    void stored() {
        fresh = false;
    }

    @Override
    public UUID getId() { return id; }

    @Override
    public boolean isNew() { return fresh; }

    public UUID getChangeSetId() { return changeSetId; }
    public PrintRuleTier getTier() { return tier; }
    public PrintRuleChangeAction getAction() { return action; }
    public UUID getPrintMethodId() { return printMethodId; }
    public UUID getPrintProductTypeId() { return printProductTypeId; }
    public UUID getVariantId() { return variantId; }
    public UUID getPrintMaterialId() { return printMaterialId; }
    public PrintLayout getLayout() { return layout; }
    public Map<String, Object> getBefore() { return before; }
    public Map<String, Object> getAfter() { return after; }
    public String getReason() { return reason; }
    public UUID getChangedBy() { return changedBy; }
    public Instant getChangedAt() { return changedAt; }
    public Instant getCreatedAt() { return createdAt; }
}

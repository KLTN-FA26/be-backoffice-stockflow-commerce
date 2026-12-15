package com.stockflow.support;

import com.stockflow.common.id.Identifiers;
import jakarta.persistence.EntityManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/**
 * A customer SKU whose approved design revises another SKU's (ADR-0021; BR-Q31), as the design module leaves one: the
 * revision drawn from the parent's approved snapshot ({@code design_draft.parent_snapshot_id}), approved with a snapshot
 * of its own - screen on one side like {@link ApprovedPrint}, with {@code plateCount} plates (a white underbase) and two
 * inks in its frozen layout - and the SKU issued for that snapshot. The parent is a {@link CustomerSkuRows#issueApproved}
 * SKU (no inks, two plates), so the two differ in plates and inks only.
 */
public final class RevisionSkus {

    /** The inks of the revision's layout: what the comparison reads back. */
    public static final String INKS = "[{\"hex\":\"#CC0000\",\"name\":\"Do\",\"ref\":\"PANTONE 186 C\",\"spot\":true},"
            + "{\"hex\":\"#FFFFFF\",\"white\":true}]";

    private RevisionSkus() {
    }

    /** A revision of {@code parent} for {@code customerId}, with {@code plateCount} plates (2 to 4) and two colours. */
    public static CustomerSkuRows.Issued revise(JdbcTemplate jdbc, TransactionTemplate tx, EntityManager em,
                                                UUID customerId, CustomerSkuRows.Issued parent, int plateCount) {
        ReferenceRows.ProductRow product = tx.execute(s -> ReferenceRows.publishedProduct(em));
        UUID reviewer = tx.execute(s -> ReferenceRows.user(em));
        String document = "{\"print\":{\"methodCode\":\"SCREEN\",\"layout\":\"ONE_SIDE\",\"inks\":" + INKS + "}}";
        return tx.execute(s -> {
            jdbc.update("UPDATE product.products SET kind = 'CUSTOMIZABLE', tax_class = 'EXEMPT' WHERE id = ?",
                    product.productId());
            UUID draft = Identifiers.newId();
            UUID snapshot = Identifiers.newId();
            UUID art = Identifiers.newId();
            jdbc.update("""
                    INSERT INTO design.design_draft (id, customer_id, product_id, status, created_at, current_artifacts,
                        name, reviewed_by, reviewed_at, project_id, parent_snapshot_id)
                    VALUES (?, ?, ?, 'APPROVED', NOW(), '{}'::jsonb, 'Ly in logo khach - ban sua', ?, NOW(), ?, ?)""",
                    draft, customerId, product.productId(), reviewer, ReferenceRows.designProject(jdbc, customerId),
                    parent.snapshotId());
            jdbc.update("""
                    INSERT INTO design.design_artifact (id, draft_id, storage_key, original_name, content_type,
                        size_bytes, stored_at, checksum, created_at, artifact_role)
                    VALUES (?, ?, ?, 'art.pdf', 'application/pdf', 1, NOW(), ?, NOW(), 'PRINT_READY')""",
                    art, draft, "design/" + art + "/art.pdf", "d".repeat(64));
            jdbc.update("""
                    INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, created_at,
                        artifact_manifest, artifact_id, confirmed_by, reviewed_by, spec, document, document_checksum,
                        assets, template, print_method_code, print_layout, colour_count, plate_count, print_rule)
                    VALUES (?, ?, ?, 'https://example.com/print.pdf', NOW(), NOW(), '[]'::jsonb, ?, ?, ?,
                        'Logo front, 2 colours, white underbase', ?, ?, '[]'::jsonb, '{}'::jsonb, 'SCREEN', 'ONE_SIDE',
                        2, ?, product.effective_print_rule(?::uuid, 'SCREEN', 'ONE_SIDE'))""",
                    snapshot, draft, "d".repeat(64), art, reviewer, reviewer, document, sha256(document), plateCount,
                    DemoData.demoId("demo:wf02:template:LY-GIAY-DEMO-12OZ").toString());
            UUID id = Identifiers.newId();
            String sku = product.sku() + "-R" + id.toString().substring(24, 28).toUpperCase();
            jdbc.update("""
                    INSERT INTO product.customer_skus (id, product_id, variant_id, customer_id, design_snapshot_id, sku,
                        name, status, version, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'Ly in logo khach - ban sua', 'ACTIVE', 0, NOW())""",
                    id, product.productId(), product.variantId(), customerId, snapshot, sku);
            UUID carton = CartonRows.ofVariant(jdbc, product.variantId(), parent.unitsPerCarton(), "4.2", "60", "40",
                    "35");
            return new CustomerSkuRows.Issued(sku, id, product.productId(), snapshot, product.variantId(), carton,
                    parent.unitsPerCarton());
        });
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}

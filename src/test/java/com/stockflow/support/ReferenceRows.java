package com.stockflow.support;

import com.stockflow.common.id.Identifiers;
import jakarta.persistence.EntityManager;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;

/**
 * Minimal rows for the tables other modules point at, for persistence tests on an empty database.
 *
 * <p>Since ADR-0007 a reference to another module's row is a foreign key: a design draft's
 * {@code customer_id}, its owner and reviewer, a customer's {@code user_id} must exist. A test that
 * invents {@code Identifiers.newId()} for them is refused at flush. These insert the smallest valid
 * row with native SQL, so a test of one module does not need another module's service wired up.
 * The user cannot sign in: its password hash is not a hash.</p>
 */
public final class ReferenceRows {

    private ReferenceRows() {
    }

    /**
     * A warehouse address's point as the Goong picker gives it (D146): inside Vietnam, at the scale every point is kept
     * ({@code numeric(9,6)}), from a suggestion. What a test registering a warehouse, or setting its address once,
     * sends; the demo warehouses have none.
     */
    public static final com.stockflow.common.domain.GeoPoint WAREHOUSE_POINT = new com.stockflow.common.domain.GeoPoint(
            new java.math.BigDecimal("10.800000"), new java.math.BigDecimal("106.650000"),
            com.stockflow.common.domain.GeoPoint.Source.GOONG);

    /** {@link #WAREHOUSE_POINT} as the JSON fields of a warehouse request body, without braces. */
    public static String warehousePointJson() {
        return "\"latitude\":%s,\"longitude\":%s,\"geoSource\":\"%s\"".formatted(
                WAREHOUSE_POINT.latitude().toPlainString(), WAREHOUSE_POINT.longitude().toPlainString(),
                WAREHOUSE_POINT.source().name());
    }

    /**
     * A warehouse prefix no other test's warehouse has: {@code lead}, then random hex up to the ten characters
     * {@code ck_warehouse_prefix} allows (nine digits after "E", about 7e10 values). Every test shares one database,
     * and the "elsewhere" warehouses used to be "E" and five hex digits - a million values for every warehouse those
     * tests made, which met now and then on {@code uk_warehouse_prefix} (FtlDispatchIntegrationTest, CI 2026-11-24).
     */
    public static String warehousePrefix(String lead) {
        String hex = UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        return lead + hex.substring(0, 10 - lead.length());
    }

    /**
     * The design project a test's design rows of {@code customerId} go into, made on first use; returns its id. Every
     * design is in a project of its own customer (kltn-docs 12 BR-23.1, {@code V20270203000100}), so a test that writes
     * a design row with native SQL names this one. Owned by the customer's account, else by the first user of the
     * database: a project needs an owner, and a test that inserts designs does not care whose it is.
     */
    public static UUID designProject(JdbcTemplate jdbc, UUID customerId) {
        UUID id = UUID.nameUUIDFromBytes(("test:design-project:" + customerId).getBytes(StandardCharsets.UTF_8));
        jdbc.update("""
                INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                SELECT ?, c.id, COALESCE(c.user_id, (SELECT u.id FROM identity.app_user u ORDER BY u.id LIMIT 1)),
                       'Test project', 'ACTIVE', NOW()
                  FROM customer.customer c WHERE c.id = ?
                ON CONFLICT (id) DO NOTHING""", id, customerId);
        return id;
    }

    /**
     * {@link #designProject(JdbcTemplate, UUID)} for a persistence test, on a database that may hold no user yet: one is
     * made to own the project when the customer has no account and nobody else could.
     */
    public static UUID designProject(EntityManager em, UUID customerId) {
        UUID id = UUID.nameUUIDFromBytes(("test:design-project:" + customerId).getBytes(StandardCharsets.UTF_8));
        Number users = (Number) em.createNativeQuery("SELECT count(*) FROM identity.app_user").getSingleResult();
        if (users.longValue() == 0) {
            user(em);
        }
        em.createNativeQuery("""
                        INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                        SELECT ?1, c.id, COALESCE(c.user_id, (SELECT u.id FROM identity.app_user u ORDER BY u.id
                               LIMIT 1)), 'Test project', 'ACTIVE', NOW()
                          FROM customer.customer c WHERE c.id = ?2
                        ON CONFLICT (id) DO NOTHING""")
                .setParameter(1, id)
                .setParameter(2, customerId)
                .executeUpdate();
        return id;
    }

    /** An {@code identity.app_user} row; returns its id. */
    public static UUID user(EntityManager em) {
        UUID id = Identifiers.newId();
        em.createNativeQuery("""
                        INSERT INTO identity.app_user (id, username, email, password_hash, status, version, created_at)
                        VALUES (?1, ?2, ?3, '!test-no-login', 'ACTIVE', 0, NOW())""")
                .setParameter(1, id)
                .setParameter(2, "test-" + id)
                .setParameter(3, "test-" + id + "@example.com")
                .executeUpdate();
        return id;
    }

    /** A {@code customer.customer} row with no account; returns its id. */
    public static UUID customer(EntityManager em) {
        UUID id = Identifiers.newId();
        em.createNativeQuery("""
                        INSERT INTO customer.customer (id, full_name, email, status, version, created_at)
                        VALUES (?1, 'Test customer', ?2, 'ACTIVE', 0, NOW())""")
                .setParameter(1, id)
                .setParameter(2, "customer-" + id + "@example.com")
                .executeUpdate();
        return id;
    }

    /** A product and its default variant, as product creation leaves them. */
    public record ProductRow(UUID productId, UUID variantId, String sku) {
    }

    /**
     * A DRAFT {@code product.products} row with its default DRAFT variant - a catalogue variant, which has no
     * inventory item and holds no stock (V20270105000100): a test that stocks, quotes or orders goods issues a
     * customer's SKU on it ({@link CustomerSkuRows}). Since C1 a design draft's {@code product_id} is a foreign key
     * to these.
     */
    public static ProductRow product(EntityManager em) {
        UUID productId = Identifiers.newId();
        UUID variantId = Identifiers.newId();
        String code = "T" + productId.toString().replace("-", "").substring(20).toUpperCase();
        em.createNativeQuery("""
                        INSERT INTO product.products (id, code, name, status, version, created_at)
                        VALUES (?1, ?2, 'Test product', 'DRAFT', 0, NOW())""")
                .setParameter(1, productId)
                .setParameter(2, code)
                .executeUpdate();
        em.createNativeQuery("""
                        INSERT INTO product.variants (id, product_id, sku, name, status, is_default,
                                                      attribute_signature, position, version, created_at)
                        VALUES (?1, ?2, ?3, 'Test product', 'DRAFT', TRUE, 'DEFAULT', 0, 0, NOW())""")
                .setParameter(1, variantId)
                .setParameter(2, productId)
                .setParameter(3, code)
                .executeUpdate();
        return new ProductRow(productId, variantId, code);
    }

    /**
     * A PUBLISHED {@code product.products} row with its default variant PUBLISHED: a SKU a quote or an order line may
     * take, and a customer's SKU drawn on it is sellable (kltn-docs 01 §5, chốt lại 2026-12-04, vòng đời mới).
     * {@link #product} is a DRAFT, which a quote refuses. Both rows are written in the caller's transaction, so the
     * deferred check that a PUBLISHED variant's product is PUBLISHED sees them together at commit.
     */
    public static ProductRow publishedProduct(EntityManager em) {
        ProductRow row = product(em);
        em.createNativeQuery("""
                        UPDATE product.products SET status = 'PUBLISHED', published_at = NOW() WHERE id = ?1""")
                .setParameter(1, row.productId())
                .executeUpdate();
        em.createNativeQuery("""
                        UPDATE product.variants SET status = 'PUBLISHED', published_at = NOW(), published_by = 'fixture'
                         WHERE id = ?1""")
                .setParameter(1, row.variantId())
                .executeUpdate();
        standardPriceOfOne(em, row.sku());
        return row;
    }

    /**
     * 14 BR-10 (2026-11-26): {@code variantSku} gets a standard price of 1 VND a piece from 1 carton, so a quote of a
     * customer's SKU drawn on it, priced as a test prices it, is sent rather than held for the Sales Manager. Every
     * {@link #publishedProduct} has it; a test of the approval removes or raises it. Nothing when it has one already.
     */
    public static void standardPriceOfOne(EntityManager em, String variantSku) {
        em.createNativeQuery("""
                        INSERT INTO catalog.standard_price (id, sku, currency, version, created_at, created_by)
                        VALUES (?1, ?2, 'VND', 0, NOW(), 'fixture') ON CONFLICT (sku) DO NOTHING""")
                .setParameter(1, Identifiers.newId())
                .setParameter(2, variantSku)
                .executeUpdate();
        em.createNativeQuery("""
                        INSERT INTO catalog.standard_price_tier (id, standard_price_id, min_quantity, unit_price, version,
                            created_at, created_by)
                        SELECT ?1, p.id, 1, 1, 0, NOW(), 'fixture' FROM catalog.standard_price p WHERE p.sku = ?2
                        ON CONFLICT (standard_price_id, min_quantity) DO NOTHING""")
                .setParameter(1, Identifiers.newId())
                .setParameter(2, variantSku)
                .executeUpdate();
    }

    /** Every fixture order number starts with this, after the date: real numbers never reach 9 followed by 11 digits. */
    public static final String ORDER_NUMBER_INFIX = "-9";

    /**
     * A well-formed order number ({@code SO-yyyyMMdd-NNNNNN...}, what {@code OrderNumber} accepts - the reporting
     * rebuild and the order API parse every order in the table) that is still recognisable as a fixture's:
     * {@code SO-<placed day>-9<11 digits from the id>}.
     */
    static String orderNumber(UUID order) {
        long digits = Long.remainderUnsigned(order.getLeastSignificantBits(), 100_000_000_000L);
        return "SO-%s%s%011d".formatted(java.time.LocalDate.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh"))
                .format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE), ORDER_NUMBER_INFIX, digits);
    }

    /**
     * A placed order with one line of {@code sku}, in {@code status}, on credit (the payment term every status
     * accepts); {@code releasedBy} and {@code warehouseId} are what an order that has been released needs.
     * Returns the order id. For tests of what refers to a SKU.
     */
    public static UUID orderWithLine(EntityManager em, String sku, String status, UUID customerId, UUID releasedBy,
                                     UUID warehouseId) {
        UUID order = Identifiers.newId();
        boolean released = status.equals("IN_PRODUCTION") || status.equals("READY_TO_FULFILL");
        boolean cancelled = status.equals("CANCELLED");
        em.createNativeQuery("""
                        INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount,
                            currency, placed_at, contract_signed_at, released_at, released_by, warehouse_id,
                            cancellation_reason, cancellation_reason_code, hold_reason, shipped_at, delivered_at,
                            completed_at, version, created_at)
                        VALUES (?1, ?2, ?3, ?4, ?5, 1000, 'VND', NOW(), CASE WHEN ?5 = 'CONFIRMED' THEN NOW() END, ?6, ?7, ?8, ?9, ?10,
                                CASE WHEN ?5 = 'ON_HOLD' THEN 'CREDIT' END,
                                CASE WHEN ?5 IN ('SHIPPED', 'DELIVERY_FAILED', 'DELIVERED', 'COMPLETED') THEN NOW() END,
                                CASE WHEN ?5 IN ('DELIVERED', 'COMPLETED') THEN NOW() END,
                                CASE WHEN ?5 = 'COMPLETED' THEN NOW() END, 0, NOW())""")
                .setParameter(1, order)
                .setParameter(2, orderNumber(order))
                .setParameter(3, customerId)
                .setParameter(4, Identifiers.newId())
                .setParameter(5, status)
                .setParameter(6, released ? java.sql.Timestamp.from(java.time.Instant.now()) : null)
                .setParameter(7, released ? releasedBy : null)
                .setParameter(8, released ? warehouseId : null)
                .setParameter(9, cancelled ? "x" : null)
                .setParameter(10, cancelled ? "OTHER" : null)
                .executeUpdate();
        em.createNativeQuery("INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency) "
                        + "VALUES (?1, ?2, ?3, 1, 1000, 'VND')")
                .setParameter(1, Identifiers.newId())
                .setParameter(2, order)
                .setParameter(3, sku)
                .executeUpdate();
        return order;
    }
}

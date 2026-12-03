package com.stockflow.catalog.internal.repository;

import com.stockflow.catalog.internal.domain.SearchQuery;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The storefront's variant pages (kltn-docs 13 chốt lại 2026-12-02): one catalog entry per variant marked for the
 * storefront, searched and listed on its own - a hit names a variant, not a product. Text matches the entry's
 * accent-folded {@code search_document} (the last word as a prefix), a SKU starting with the input, or - when
 * nothing else does - a title within trigram distance. The product search ({@link CatalogSearchRepository}) stays
 * for {@code /catalog/products} until the storefront has moved.
 */
@Repository
public class CatalogVariantSearchRepository {

    /** One visible variant page. */
    public record Row(UUID variantId, UUID productId, String sku, String slug, String title, String seoTitle,
                      String seoDescription, Instant listedAt) {}

    public record Page(List<Row> rows, long total) {}

    /** Order of the result: by relevance (needs a text), newest first, or by title. */
    public enum Order { RELEVANCE, NEWEST, TITLE }

    private static final String FOLDED_TITLE = "catalog.immutable_unaccent(lower(x.title))";
    private static final String COLUMNS = "x.id, x.product_id, x.sku, x.slug, x.title, x.seo_title, x.seo_description,"
            + " x.created_at";

    private final JdbcTemplate jdbc;

    public CatalogVariantSearchRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * A page of visible variant pages, among {@code only} products when not null, matching {@code query} when it is
     * not empty. Ties break on the variant id, so pages never overlap.
     */
    public Page search(SearchQuery query, Order order, Set<UUID> only, int page, int size) {
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" from catalog.catalog_entry x");
        String rank = "0::float8";
        if (!query.isEmpty()) {
            where.append(" cross join (select ").append(tsquery(query, args)).append(" as q) tsq");
        }
        where.append(" where x.published and x.product_id is not null");
        if (only != null) {
            where.append(" and x.product_id = any(?::uuid[])");
            args.add(only.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}")));
        }
        if (!query.isEmpty()) {
            where.append(" and (x.search_document @@ tsq.q or ").append(FOLDED_TITLE)
                    .append(" operator(public.%) ?");
            args.add(query.text());
            for (String key : query.skuKeys()) {
                where.append(" or lower(x.sku) like ? escape '\\'");
                args.add(key.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
            }
            where.append(")");
            rank = "ts_rank_cd(x.search_document, tsq.q) + public.similarity(" + FOLDED_TITLE + ", ?)"
                    + " + case when lower(x.sku) = ? then 10 else 0 end";
        }
        long total = jdbc.queryForObject("select count(*)" + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>();
        if (!query.isEmpty()) {
            pageArgs.add(query.text());
            pageArgs.add(query.skuKeys().isEmpty() ? "" : query.skuKeys().getFirst());
        }
        pageArgs.addAll(args);
        pageArgs.add(size);
        pageArgs.add((long) page * size);
        String orderBy = switch (order) {
            case RELEVANCE -> "score desc, " + FOLDED_TITLE + ", x.id";
            case NEWEST -> "x.created_at desc, x.id desc";
            case TITLE -> FOLDED_TITLE + ", x.id";
        };
        // The score's parameters come first in the select, before those of the where clause.
        List<Row> rows = jdbc.query("select " + COLUMNS + ", (" + rank + ") as score" + where + " order by " + orderBy
                + " limit ? offset ?", CatalogVariantSearchRepository::map, pageArgs.toArray());
        return new Page(rows, total);
    }

    /** The visible entry with this slug. */
    public Optional<Row> bySlug(String slug) {
        return jdbc.query("select " + COLUMNS + " from catalog.catalog_entry x where x.published and x.slug = ?",
                CatalogVariantSearchRepository::map, slug).stream().findFirst();
    }

    /** The visible entries of a product - a variant's siblings on its page. */
    public List<Row> ofProduct(UUID productId) {
        return jdbc.query("select " + COLUMNS + " from catalog.catalog_entry x where x.published and x.product_id = ?"
                + " order by x.sku", CatalogVariantSearchRepository::map, productId);
    }

    /** A page of products that have visible variant pages, with how many there are in all. */
    public record ProductPage(List<UUID> productIds, long total) {}

    /**
     * Products with a visible variant page, by product name (the title's head), paged by product - the groups of the
     * "new design" chooser (kltn-docs 13 §4.5, Q11). {@code text} matches a variant's title or a SKU prefix, ignoring
     * case and accents; {@code productId} narrows to one product.
     */
    public ProductPage designableProducts(String text, UUID productId, int page, int size) {
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" from catalog.catalog_entry x where x.published and x.product_id is not null");
        if (productId != null) {
            where.append(" and x.product_id = ?");
            args.add(productId);
        }
        if (text != null && !text.isBlank()) {
            String folded = "%" + text.strip().toLowerCase(java.util.Locale.ROOT).replace("\\", "\\\\")
                    .replace("%", "\\%").replace("_", "\\_") + "%";
            where.append(" and (").append(FOLDED_TITLE).append(" like catalog.immutable_unaccent(?) escape '\\'")
                    .append(" or lower(x.sku) like ? escape '\\')");
            args.add(folded);
            args.add(folded);
        }
        long total = jdbc.queryForObject("select count(distinct x.product_id)" + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(size);
        pageArgs.add((long) page * size);
        List<UUID> ids = jdbc.query("select x.product_id, min(" + FOLDED_TITLE + ") as name" + where
                + " group by x.product_id order by name, x.product_id limit ? offset ?",
                (r, n) -> r.getObject(1, UUID.class), pageArgs.toArray());
        return new ProductPage(ids, total);
    }

    /** All words, the last one as a prefix ("ly nh" finds "ly nhua"), as the product search reads them. */
    private static String tsquery(SearchQuery query, List<Object> args) {
        if (query.terms().size() == 1) {
            args.add(query.lastTerm() + ":*");
            return "to_tsquery('simple', ?)";
        }
        args.add(query.head());
        args.add(query.lastTerm() + ":*");
        return "(websearch_to_tsquery('simple', ?) && to_tsquery('simple', ?))";
    }

    private static Row map(ResultSet r, int n) throws SQLException {
        var listed = r.getTimestamp(8);
        return new Row(r.getObject(1, UUID.class), r.getObject(2, UUID.class), r.getString(3), r.getString(4),
                r.getString(5), r.getString(6), r.getString(7), listed == null ? null : listed.toInstant());
    }
}

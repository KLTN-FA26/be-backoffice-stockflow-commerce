package com.stockflow.catalog.internal.service;

import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.StorageException;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.PrintConfigs;
import com.stockflow.product.api.PrintMethods;
import com.stockflow.product.api.PrintOption;
import com.stockflow.product.api.ProductKind;
import com.stockflow.product.api.ProductPublication;
import com.stockflow.product.api.ProductStatus;
import com.stockflow.product.api.TemplateModel3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What a customer may design on a published product (kltn-docs 13 BR-14, 12 BR-02; the storefront's P2): the active
 * customization template of each PUBLISHED variant, with the print areas computed from its model. A product that is not
 * published reads as absent, like its detail page; one that cannot be customized is refused, so the studio is never
 * opened on a product it cannot print on.
 *
 * <p>Each template also says whether its variant has a carton specification (FE request 2026-11-13 A-2), so the studio
 * can warn when the design is opened rather than when it is submitted ({@code CARTON_SPEC_MISSING}); the units of every
 * variant are read in one call. And it carries a signed link to the template's {@code .glb} (B-3), valid
 * {@link FileTransfers#LONGEST_LINK} so the studio can cache the model for a working session. The object-storage bucket
 * (AWS S3 in the deployment) must allow a CORS {@code GET} from the storefront's origin, the same rule design images
 * already need; {@code infra/aws} configures it for the frontend origins.</p>
 */
@Service
public class CatalogCustomizationService {

    private static final Logger log = LoggerFactory.getLogger(CatalogCustomizationService.class);

    private final ProductPublication products;
    private final PrintConfigs printConfigs;
    private final PrintMethods printMethods;
    private final UomConversionService units;
    private final FileTransfers files;

    public CatalogCustomizationService(ProductPublication products, PrintConfigs printConfigs,
                                       PrintMethods printMethods, UomConversionService units, FileTransfers files) {
        this.products = products;
        this.printConfigs = printConfigs;
        this.printMethods = printMethods;
        this.units = units;
        this.files = files;
    }

    /**
     * A published product's templates, by variant position. {@code productTitle} is the variant page's title, the
     * {@code title} the page and the list card show, so the studio names a design without reading the page.
     */
    public record Customization(UUID productId, ProductKind kind, List<Template> templates, String productTitle) {
    }

    /**
     * One variant's active template, whether the variant has a carton specification, a link to its {@code .glb}
     * (null when the template has none, or this storage provider signs no browser links), and the print options the
     * customer chooses from (design-3d-print plan §3.5: method and layout, with their effective rule).
     */
    public record Template(PrintConfig config, boolean hasCartonSpec, String modelUrl, List<PrintOption> printOptions) {
    }

    /**
     * The templates of one variant's page (kltn-docs 13 chốt lại 2026-12-02): the variant must be marked for the
     * storefront and its product published; a variant with no active template answers with none (Q14: it is on the
     * storefront all the same, the customer chats with Sales).
     */
    @Transactional(readOnly = true)
    public Customization variantCustomization(UUID productId, String sku, String title) {
        return customizationOf(productId, sku, title);
    }

    /**
     * The print options of one variant, for its page as a guest reads it: the customization without the template and
     * without the link to its {@code .glb}, which only a signed-in user gets. Empty when nothing can be printed on it.
     */
    @Transactional(readOnly = true)
    public List<PrintOption> variantPrintOptions(UUID productId, String sku) {
        var product = products.read(productId);
        // The projection may lag a variant taken off the storefront by an event (13 BR-19).
        if (product.status() != ProductStatus.PUBLISHED
                || product.skus().stream().noneMatch(marked -> marked.sku().equals(sku))) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        if (product.kind() != ProductKind.CUSTOMIZABLE) {
            return List.of();
        }
        return printConfigs.activeOfProduct(productId).stream().filter(config -> config.sku().equals(sku))
                .flatMap(config -> printMethods.optionsOf(config.templateId()).stream()).toList();
    }

    /** {@code onlySku} null: every marked variant's templates (the product page); else that variant's alone. */
    private Customization customizationOf(UUID productId, String onlySku, String title) {
        var product = products.read(productId);
        if (product.status() != ProductStatus.PUBLISHED) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        if (product.kind() != ProductKind.CUSTOMIZABLE) {
            throw new BusinessException(ErrorCode.PRODUCT_NOT_CUSTOMIZABLE,
                    "This product cannot be designed on");
        }
        // 13 BR-19: a customer designs only on a variant marked for the storefront (product.skus() are those).
        var marked = product.skus().stream().map(sku -> sku.sku()).collect(java.util.stream.Collectors.toSet());
        if (onlySku != null && !marked.contains(onlySku)) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        List<PrintConfig> configs = printConfigs.activeOfProduct(productId).stream()
                .filter(config -> marked.contains(config.sku()) && (onlySku == null || onlySku.equals(config.sku())))
                .toList();
        Map<String, List<UomConversion>> unitsBySku = configs.isEmpty() ? Map.of()
                : units.conversionsOf(configs.stream().map(config -> new Sku(config.sku())).distinct().toList());
        Map<UUID, List<PrintOption>> optionsByTemplate = configs.isEmpty() ? Map.of()
                : printMethods.optionsOf(configs.stream().map(PrintConfig::templateId).toList());
        return new Customization(productId, product.kind(), configs.stream()
                .map(config -> new Template(config,
                        unitsBySku.getOrDefault(config.sku(), List.of()).stream()
                                .anyMatch(UomConversion::cartonCandidate),
                        modelUrl(config.model3d()),
                        optionsByTemplate.getOrDefault(config.templateId(), List.of())))
                .toList(), title);
    }

    private String modelUrl(TemplateModel3d model3d) {
        if (!model3d.hasFile()) {
            return null;
        }
        try {
            return files.sessionViewLink(model3d.fileKey()).url();
        } catch (StorageException unsignable) {
            log.warn("No browser link for the 3D model {}: {}", model3d.fileKey(), unsignable.getMessage());
            return null;
        }
    }
}

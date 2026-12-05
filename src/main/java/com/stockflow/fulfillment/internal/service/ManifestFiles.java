package com.stockflow.fulfillment.internal.service;

import com.stockflow.customer.api.CustomerLegalProfile;
import com.stockflow.customer.api.CustomerLegalProfiles;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.product.api.ProductService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The manifest of a vehicle as files (kltn-docs 09 §3 Output, BR-39; decisions XUAT-MANIFEST-WEB, XUAT-EXCEL): the PDF
 * ({@link ManifestDocument}) and the workbook ({@link ManifestWorkbook}), both drawn from {@link Dispatching#manifest} so
 * they say exactly what the manifest screen says, under the same checks: 404 {@code LOAD_NOT_FOUND}, the caller's
 * warehouses only ({@code OUT_OF_DATA_SCOPE}). What the screen does not carry and the papers name - the catalogue's name
 * of each SKU, the company each order is for, who printed - is read here, once for the whole vehicle.
 */
@Service
@Transactional(readOnly = true)
public class ManifestFiles {

    /** A file and the name it is offered under (ASCII: "bien-ban-ban-giao-" and the load code). */
    public record File(String fileName, byte[] content) {
    }

    /**
     * What the papers name beyond the manifest.
     *
     * @param skuNames      the catalogue's name by SKU; a SKU absent from it prints by its code
     * @param customerNames the company each order is for, by customer id
     * @param printedBy     who printed it; null when not known
     */
    record Names(Map<String, String> skuNames, Map<UUID, String> customerNames, String printedBy) {

        static final Names NONE = new Names(Map.of(), Map.of(), null);
    }

    private final Dispatching dispatching;
    private final ManifestDocument document;
    private final ManifestWorkbook workbook;
    private final ProductService products;
    private final CustomerLegalProfiles legalProfiles;
    private final CustomerService customers;
    private final IdentityService identities;

    @SuppressWarnings("java:S107")
    ManifestFiles(Dispatching dispatching, ManifestDocument document, ManifestWorkbook workbook,
                  ProductService products, CustomerLegalProfiles legalProfiles, CustomerService customers,
                  IdentityService identities) {
        this.dispatching = dispatching;
        this.document = document;
        this.workbook = workbook;
        this.products = products;
        this.legalProfiles = legalProfiles;
        this.customers = customers;
        this.identities = identities;
    }

    public File pdf(UUID loadId) {
        return pdf(loadId, null);
    }

    /** The PDF with the name of {@code printedBy}, the user who prints it (null leaves it out). */
    public File pdf(UUID loadId, UUID printedBy) {
        Dispatching.Manifest manifest = dispatching.manifest(loadId);
        return new File("bien-ban-ban-giao-%s.pdf".formatted(manifest.loadCode()),
                document.render(manifest, names(manifest, printedBy)));
    }

    public File xlsx(UUID loadId) {
        Dispatching.Manifest manifest = dispatching.manifest(loadId);
        return new File("bien-ban-ban-giao-%s.xlsx".formatted(manifest.loadCode()),
                workbook.write(manifest, names(manifest, null)));
    }

    private Names names(Dispatching.Manifest manifest, UUID printedBy) {
        Set<String> skus = new HashSet<>();
        Set<UUID> buyers = new HashSet<>();
        manifest.shipments().forEach(s -> {
            s.packages().stream().map(Dispatching.ManifestParcel::sku).filter(Objects::nonNull).forEach(skus::add);
            if (s.customerId() != null) {
                buyers.add(s.customerId());
            }
        });
        Map<String, String> skuNames = skus.isEmpty() ? Map.of() : products.variantNamesOf(skus);
        // The company the contract names as the buyer, or the customer's own name while no legal profile is recorded.
        Map<UUID, String> customerNames = new HashMap<>();
        if (!buyers.isEmpty()) {
            Map<UUID, String> full = customers.fullNames(buyers);
            for (UUID id : buyers) {
                String name = legalProfiles.legalProfile(id).map(CustomerLegalProfile::companyName)
                        .orElse(full.get(id));
                if (name != null) {
                    customerNames.put(id, name);
                }
            }
        }
        String by = printedBy == null ? null : identities.displayNames(List.of(printedBy)).get(printedBy);
        return new Names(skuNames, customerNames, by);
    }
}

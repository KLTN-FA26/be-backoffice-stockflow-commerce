package com.stockflow.catalog.internal.controller.dto;

import com.stockflow.product.api.PrintOption;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.UUID;

/**
 * {@code GET /api/v1/catalog/variants/{slug}/customization} (the storefront's P2): the shape the design studio parses
 * with its {@code customizationDtoSchema} - every length in millimetres, the model and shapes discriminated by
 * {@code kind} and {@code type}.
 */
@Schema(description = "The templates a customer may design on, one per PUBLISHED variant that has an active template")
public record CatalogCustomizationResponse(
        UUID productId, String kind, List<Template> templates,
        @Schema(description = "The variant page's title: the same value as `title` on GET "
                + "/api/v1/catalog/variants/{slug} and on the list cards, so the studio needs no second call to name "
                + "a design")
        String productTitle) {

    /**
     * One variant's active template. {@code hasCartonSpec}: the variant has an active packing unit of more than one
     * piece, without which a design cannot be submitted ({@code CARTON_SPEC_MISSING}). {@code model3d}: the template's
     * {@code .glb} and which mesh each print area is drawn on, or null when it has no file - the studio then draws the
     * parametric {@code model}. {@code printOptions}: each print method and layout the customer may choose, with
     * its effective rule and {@code fingerprint} (empty: the variant offers none - the customer chats with Sales).
     * {@code material}: what the model is made of, from the print materials (product owner, 2026-12-20).
     */
    public record Template(UUID templateId, String code, String name, String sku, int minDpi,
                           List<String> allowedFileFormats, int maxFileSizeMb,
                           List<String> allowedFontCodes, Model model, List<Area> printAreas, boolean hasCartonSpec,
                           Model3d model3d, List<PrintOption> printOptions, Material material) {
    }

    /**
     * The model's material: {@code tone} WHITE (white is the stock, white artwork is no ink), DARK (light colours
     * barely show: the studio warns) or OTHER; {@code customerNote} is shown beside the colour disclaimer, or null.
     */
    public record Material(String code, String name, String tone, String customerNote) {
    }

    /**
     * A signed link to the template's {@code .glb} (valid one hour, readable by the storefront's origin), and the mesh
     * of it each print area is drawn on.
     */
    public record Model3d(String url, List<Surface> surfaces) {
    }

    /** The mesh a print area is drawn on. */
    public record Surface(String printAreaCode, String meshName) {
    }

    /** The parametric model; only the fields of its {@code kind} are present. */
    public record Model(String kind, Double topDiameterMm, Double bottomDiameterMm, Double heightMm, Double rimMm,
                        Double bandTopOffsetMm, Double bandBottomOffsetMm, Double widthMm, Double gussetMm,
                        Double topFoldMm, Double bottomMarginMm, Double depthMm, String material) {
    }

    /** A print area; its size is the area's flat bounding box. */
    public record Area(String code, String name, double xMm, double yMm, double widthMm, double heightMm,
                       Shape shape, UvMapping uvMapping) {
    }

    /** {@code rect}, or {@code annular-sector} with its radii and sweep. */
    public record Shape(String type, Double innerRadiusMm, Double outerRadiusMm, Double sweepRad) {
    }

    /** The 3D model part the area is wrapped on. */
    public record UvMapping(String meshPart) {
    }
}

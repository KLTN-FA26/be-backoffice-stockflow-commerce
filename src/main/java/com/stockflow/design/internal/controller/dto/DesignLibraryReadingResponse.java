package com.stockflow.design.internal.controller.dto;

import com.stockflow.design.internal.domain.LibraryDrawing;
import java.util.List;

/** What an SVG would become in the library: a drawing, or every reason it cannot. Nothing was kept. */
public record DesignLibraryReadingResponse(List<Problem> problems, Drawing drawing) {

    public record Problem(String code, String message) {
    }

    /** @param key what a design names the drawing by */
    public record Drawing(double width, double height, List<LibraryDrawing.Shape> shapes, List<String> colours,
                          String key) {
    }
}

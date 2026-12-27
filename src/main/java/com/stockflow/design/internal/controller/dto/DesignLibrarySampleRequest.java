package com.stockflow.design.internal.controller.dto;

import com.stockflow.design.internal.domain.LibrarySample;
import com.stockflow.design.internal.domain.LibrarySample.Face;
import com.stockflow.design.internal.domain.LibrarySample.Family;
import com.stockflow.design.internal.domain.LibrarySample.Ink;
import com.stockflow.design.internal.domain.LibrarySample.LabelStyle;
import com.stockflow.design.internal.domain.LibrarySample.Layout;
import com.stockflow.design.internal.domain.LibrarySample.PieceRole;
import com.stockflow.design.internal.domain.LibrarySample.Room;
import com.stockflow.design.internal.domain.TextTemplate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

/** A finished sample's form; {@code version} only on a change. */
public record DesignLibrarySampleRequest(String name, Layout layout, Map<Family, Integer> placements,
                                         Map<Ink, String> colours, Face face, Ink nameInk, Ink lineInk,
                                         LabelStyle labelStyle, Ink labelFill, Ink labelLine, boolean spaced,
                                         boolean saySmall, List<Piece> pieces, Long version) {

    /**
     * A piece names what it shows in exactly one way: an item of the library, a drawing some sample already keeps, or a
     * copy of a text template.
     *
     * @param name left out, the item's own
     */
    public record Piece(PieceRole role, String name, List<Ink> inks, UUID itemId, String drawingKey, TextTemplate text,
                        Room room) {
    }

    public LibrarySample sample() {
        return new LibrarySample(layout, placements, colours, face, nameInk, lineInk, labelStyle, labelFill, labelLine,
                spaced, saySmall, sent().map(piece -> new LibrarySample.Piece(piece.role(), piece.name(), piece.inks(),
                        piece.drawingKey(), null, null, piece.room(), piece.text())).toList());
    }

    /** The item each piece of {@link #sample} is copied from, null where it is none. */
    public List<UUID> itemIds() {
        return sent().map(Piece::itemId).toList();
    }

    private Stream<Piece> sent() {
        return pieces == null ? Stream.empty() : pieces.stream().filter(Objects::nonNull);
    }
}

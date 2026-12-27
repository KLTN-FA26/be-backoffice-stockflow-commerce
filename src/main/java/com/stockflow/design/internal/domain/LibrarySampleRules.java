package com.stockflow.design.internal.domain;

import com.stockflow.design.internal.domain.LibrarySample.Family;
import com.stockflow.design.internal.domain.LibrarySample.Ink;
import com.stockflow.design.internal.domain.LibrarySample.Layout;
import com.stockflow.design.internal.domain.LibrarySample.Piece;
import com.stockflow.design.internal.domain.LibrarySample.PieceRole;
import com.stockflow.design.internal.domain.LibrarySample.Room;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * What a finished sample must be before it is kept (kltn-docs 12 §4.13 steps 51-53, BR-30). Every reason is reported,
 * each on the field it is about. What a layout has no use for is dropped rather than refused.
 */
public final class LibrarySampleRules {

    public static final int MAX_PLACE = 9999;
    static final int MAX_PIECE_NAME = 100;
    /** WCAG 1.4.11: below this the words cannot be told from what they lie on. */
    static final double MIN_CONTRAST = 3;
    private static final String WHITE = "#FFFFFF";
    private static final String HEX = "#[0-9A-F]{6}";
    private static final List<Ink> ROLES = List.of(Ink.A, Ink.B, Ink.C, Ink.D);
    private static final Set<PieceRole> HOLDS_WORDS = Set.of(PieceRole.FRAME, PieceRole.RING);

    /** How many pieces of a role a layout takes. */
    private record Count(int min, int max) {
    }

    private static final Map<Layout, Map<PieceRole, Count>> PIECES = Map.of(
            Layout.LABEL, Map.of(PieceRole.GROUND, new Count(1, 1), PieceRole.FRAME, new Count(0, 4),
                    PieceRole.SAY, new Count(0, 1)),
            Layout.RING, Map.of(PieceRole.RING, new Count(1, 1)),
            Layout.STAND, Map.of(PieceRole.STAND, new Count(1, 3), PieceRole.SAY, new Count(0, 1)),
            Layout.BAND, Map.of(PieceRole.BAND, new Count(1, 1), PieceRole.GROUND, new Count(1, 1)),
            Layout.WORDS, Map.of(PieceRole.GROUND, new Count(0, 1), PieceRole.SAY, new Count(0, 1)));

    private LibrarySampleRules() {
    }

    /**
     * @param field the request's path, {@code pieces[0].inks}
     * @param key   the message, under {@code refusal.designLibrary.}
     */
    public record Problem(String field, String key, List<Object> args) {
    }

    /** A sample that may be kept, or why it may not; one of the two is empty. */
    public record Checked(LibrarySample sample, List<Problem> problems) {
    }

    /** @param colourCounts how many colours each drawing the pieces name has; one that is not there is unknown */
    public static Checked check(LibrarySample sent, Map<String, Integer> colourCounts) {
        LibrarySample sample = tidied(sent);
        List<Problem> problems = new ArrayList<>();
        placements(sample.placements(), problems);
        boolean coloured = colours(sample.colours(), problems);
        required(sample.layout(), "layout", "LAYOUT", problems);
        required(sample.face(), "face", "FACE", problems);
        required(sample.nameInk(), "nameInk", "INK", problems);
        required(sample.lineInk(), "lineInk", "INK", problems);
        if (sample.layout() == Layout.LABEL) {
            label(sample, problems);
        }
        if (coloured) {
            contrast(sample, problems);
        }
        pieces(sample, colourCounts, problems);
        return new Checked(problems.isEmpty() ? sample : null, List.copyOf(problems));
    }

    private static LibrarySample tidied(LibrarySample sent) {
        boolean label = sent.layout() == Layout.LABEL;
        List<Piece> pieces = sent.pieces() == null ? List.of()
                : sent.pieces().stream().map(LibrarySampleRules::tidied).toList();
        Map<Family, Integer> placements = new EnumMap<>(Family.class);
        if (sent.placements() != null) {
            sent.placements().forEach((family, at) -> {
                if (at != null) {
                    placements.put(family, at);
                }
            });
        }
        Map<Ink, String> colours = new EnumMap<>(Ink.class);
        for (Ink role : ROLES) {
            String hex = sent.colours() == null ? null : sent.colours().get(role);
            colours.put(role, hex == null ? "" : hex.toUpperCase(Locale.ROOT));
        }
        return new LibrarySample(sent.layout(), placements, colours, sent.face(), sent.nameInk(), sent.lineInk(),
                label ? sent.labelStyle() : null, label ? sent.labelFill() : null, label ? sent.labelLine() : null,
                sent.spaced() && sent.layout() == Layout.STAND,
                sent.saySmall() && pieces.stream().anyMatch(p -> p.role() == PieceRole.SAY && p.text() == null),
                pieces);
    }

    private static Piece tidied(Piece piece) {
        return new Piece(piece.role(), piece.name() == null ? "" : piece.name().strip(),
                piece.inks() == null ? List.of() : piece.inks(), piece.drawingKey(), piece.width(), piece.height(),
                piece.role() != null && HOLDS_WORDS.contains(piece.role()) ? piece.room() : null,
                piece.text() == null ? null : piece.text().capitalised());
    }

    private static void placements(Map<Family, Integer> placements, List<Problem> problems) {
        if (placements.isEmpty()) {
            problems.add(problem("placements", "PLACEMENTS"));
        }
        placements.forEach((family, at) -> {
            if (at < 0 || at > MAX_PLACE) {
                problems.add(problem("placements." + family, "PLACE", MAX_PLACE));
            }
        });
    }

    private static boolean colours(Map<Ink, String> colours, List<Problem> problems) {
        int before = problems.size();
        colours.forEach((role, hex) -> {
            if (!hex.matches(HEX)) {
                problems.add(problem("colours." + role, "COLOUR"));
            }
        });
        return problems.size() == before;
    }

    private static void required(Object value, String field, String code, List<Problem> problems) {
        if (value == null) {
            problems.add(problem(field, code));
        }
    }

    private static void label(LibrarySample sample, List<Problem> problems) {
        required(sample.labelStyle(), "labelStyle", "LABEL_STYLE", problems);
        required(sample.labelFill(), "labelFill", "INK", problems);
        required(sample.labelLine(), "labelLine", "INK", problems);
        // In a frame the words lie on bare stock, so their colours would be chosen for a label that is not there.
        if (sample.labelFill() != null && sample.labelFill() != Ink.PAPER
                && sample.pieces().stream().anyMatch(piece -> piece.role() == PieceRole.FRAME)) {
            problems.add(problem("labelFill", "FRAME_ON_PAPER"));
        }
    }

    private static void contrast(LibrarySample sample, List<Problem> problems) {
        // With too few inks for the sample everything is printed in B, and then its words lie on white.
        if (contrast(sample.colours().get(Ink.B), WHITE) < MIN_CONTRAST) {
            problems.add(problem("colours.B", "LETTERS_ON_WHITE"));
        }
        Ink under = sample.labelFill() == null ? Ink.PAPER : sample.labelFill();
        String ground = hexOf(sample, under);
        String code = under == Ink.PAPER ? "WORDS_ON_WHITE" : "WORDS_ON_LABEL";
        if (sample.nameInk() != null && contrast(hexOf(sample, sample.nameInk()), ground) < MIN_CONTRAST) {
            problems.add(problem("nameInk", code));
        }
        if (sample.lineInk() != null && contrast(hexOf(sample, sample.lineInk()), ground) < MIN_CONTRAST) {
            problems.add(problem("lineInk", code));
        }
    }

    private static String hexOf(LibrarySample sample, Ink ink) {
        return ink == Ink.PAPER ? WHITE : sample.colours().get(ink);
    }

    private static void pieces(LibrarySample sample, Map<String, Integer> colourCounts, List<Problem> problems) {
        Map<PieceRole, Count> takes = sample.layout() == null ? Map.of() : PIECES.get(sample.layout());
        Map<PieceRole, Integer> seen = new EnumMap<>(PieceRole.class);
        for (int i = 0; i < sample.pieces().size(); i++) {
            Piece piece = sample.pieces().get(i);
            String at = "pieces[" + i + "].";
            if (piece.role() == null) {
                problems.add(problem(at + "role", "ROLE"));
            } else if (sample.layout() != null) {
                Count count = takes.get(piece.role());
                if (count == null) {
                    problems.add(problem(at + "role", "ROLE"));
                } else if (seen.merge(piece.role(), 1, Integer::sum) > count.max()) {
                    problems.add(problem(at + "role", "TOO_MANY", count.max()));
                }
            }
            piece(piece, at, colourCounts, problems);
        }
        for (PieceRole role : PieceRole.values()) {
            Count count = takes.get(role);
            if (count != null && seen.getOrDefault(role, 0) < count.min()) {
                problems.add(problem("pieces", "NEEDS_" + role));
            }
        }
    }

    private static void piece(Piece piece, String at, Map<String, Integer> colourCounts, List<Problem> problems) {
        if (piece.name().isEmpty() || piece.name().length() > MAX_PIECE_NAME) {
            problems.add(problem(at + "name", "PIECE_NAME", MAX_PIECE_NAME));
        }
        Integer colours = null;
        if (piece.text() != null && piece.drawingKey() == null && piece.role() == PieceRole.SAY) {
            var checked = TextTemplateRules.check(piece.text());
            checked.problems().forEach(wrong -> problems.add(
                    new Problem(at + "text." + wrong.field(), "text." + wrong.code(), wrong.args())));
            colours = piece.text().colours().size();
        } else if (piece.text() == null && piece.drawingKey() != null) {
            colours = colourCounts.get(piece.drawingKey());
        }
        if (colours == null) {
            problems.add(problem(at + "drawingKey", "DRAWING"));
        } else if (piece.inks().size() != colours || piece.inks().stream().anyMatch(Objects::isNull)) {
            problems.add(problem(at + "inks", "INKS", colours));
        }
        if (piece.role() != null && HOLDS_WORDS.contains(piece.role()) && !isRoom(piece.room())) {
            problems.add(problem(at + "room", "ROOM"));
        }
    }

    private static boolean isRoom(Room room) {
        return room != null && between(room.width(), 0.1, 1) && between(room.height(), 0.1, 3)
                && between(room.bulge(), 2, 10);
    }

    /** Written so that a NaN is out too. */
    private static boolean between(Double value, double from, double to) {
        return value != null && value >= from && value <= to;
    }

    private static Problem problem(String field, String code, Object... args) {
        return new Problem(field, "sample." + code, List.of(args));
    }

    /** WCAG 2 contrast of two {@code #RRGGBB}, 1 to 21. */
    static double contrast(String one, String other) {
        double a = luminance(one);
        double b = luminance(other);
        return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
    }

    private static double luminance(String hex) {
        return 0.2126 * channel(hex, 1) + 0.7152 * channel(hex, 3) + 0.0722 * channel(hex, 5);
    }

    private static double channel(String hex, int at) {
        double value = (Character.digit(hex.charAt(at), 16) * 16 + Character.digit(hex.charAt(at + 1), 16)) / 255.0;
        return value <= 0.04045 ? value / 12.92 : Math.pow((value + 0.055) / 1.055, 2.4);
    }
}

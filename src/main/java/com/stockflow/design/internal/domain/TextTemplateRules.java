package com.stockflow.design.internal.domain;

import com.stockflow.product.api.PrintFont;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * What a text template must be before it is kept (kltn-docs 12 §4.13 step 48, BR-28). Every reason is reported, each on
 * the field it is about, so the page can point at the part.
 *
 * <p>A bold or italic a font has no face for is refused: the browser would thicken or slant the letters itself, and the
 * print page would lose their outlines.</p>
 */
public final class TextTemplateRules {

    public static final int MAX_PARTS = 40;
    public static final int MAX_COLOURS = 6;
    static final int MAX_CONTENT = 500;
    private static final String HEX = "#[0-9A-F]{6}";

    private TextTemplateRules() {
    }

    /** @param field the request's path, {@code parts[2].sizePt} */
    public record Problem(String field, Code code, List<Object> args) {
    }

    public enum Code {
        PARTS, CONTENT, FONT, BOLD, ITALIC, ALIGN, SIZE, SPACING, LINE_HEIGHT, POSITION, OUTLINE, COLOURS, COLOUR,
        COLOUR_TWICE, COLOUR_UNUSED, SLOT
    }

    /** A template that may be kept, or why it may not; one of the two is empty. */
    public record Checked(TextTemplate template, List<Problem> problems) {
    }

    public static Checked check(TextTemplate sent) {
        TextTemplate template = sent.capitalised();
        List<Problem> problems = new ArrayList<>();
        Set<Integer> used = new HashSet<>();
        int slots = template.colours().size();
        if (template.parts().isEmpty() || template.parts().size() > MAX_PARTS) {
            problems.add(new Problem("parts", Code.PARTS, List.of(MAX_PARTS)));
        }
        for (int i = 0; i < Math.min(template.parts().size(), MAX_PARTS); i++) {
            part(template.parts().get(i), "parts[" + i + "].", slots, used, problems);
        }
        if (slots < 1 || slots > MAX_COLOURS) {
            problems.add(new Problem("colours", Code.COLOURS, List.of(MAX_COLOURS)));
        } else {
            colours(template.colours(), used, problems);
        }
        return new Checked(problems.isEmpty() ? template : null, List.copyOf(problems));
    }

    private static void colours(List<String> colours, Set<Integer> used, List<Problem> problems) {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < colours.size(); i++) {
            String hex = colours.get(i);
            Code wrong = !hex.matches(HEX) ? Code.COLOUR
                    : !seen.add(hex) ? Code.COLOUR_TWICE
                    : !used.contains(i) ? Code.COLOUR_UNUSED : null;
            if (wrong != null) {
                problems.add(new Problem("colours[" + i + "]", wrong, List.of(hex)));
            }
        }
    }

    private static void part(TextTemplate.Part part, String at, int slots, Set<Integer> used,
                             List<Problem> problems) {
        String content = part.content() == null ? "" : part.content();
        if (content.isBlank() || content.codePointCount(0, content.length()) > MAX_CONTENT) {
            problems.add(new Problem(at + "content", Code.CONTENT, List.of(MAX_CONTENT)));
        }
        Optional<PrintFont> font = PrintFont.of(part.fontCode());
        if (font.isEmpty()) {
            problems.add(new Problem(at + "fontCode", Code.FONT, List.of()));
        }
        font.filter(f -> part.bold() && !f.hasBold()).ifPresent(f -> problems.add(
                new Problem(at + "bold", Code.BOLD, List.of(f.label()))));
        font.filter(f -> part.italic() && !f.hasItalic()).ifPresent(f -> problems.add(
                new Problem(at + "italic", Code.ITALIC, List.of(f.label()))));
        if (part.align() == null) {
            problems.add(new Problem(at + "align", Code.ALIGN, List.of()));
        }
        between(part.sizePt(), 4, 400, at + "sizePt", Code.SIZE, problems);
        between(part.letterSpacingEm(), -0.2, 2, at + "letterSpacingEm", Code.SPACING, problems);
        between(part.lineHeight(), 0.5, 3, at + "lineHeight", Code.LINE_HEIGHT, problems);
        between(part.xMm(), -500, 500, at + "xMm", Code.POSITION, problems);
        between(part.yMm(), -500, 500, at + "yMm", Code.POSITION, problems);
        slot(part.slot(), at + "slot", slots, used, problems);
        if (part.outline() != null) {
            between(part.outline().widthMm(), 0.1, 5, at + "outline.widthMm", Code.OUTLINE, problems);
            slot(part.outline().slot(), at + "outline.slot", slots, used, problems);
        }
    }

    private static void between(Double value, double from, double to, String field, Code code,
                                List<Problem> problems) {
        // Written so that a NaN is refused too.
        if (value == null || !(value >= from && value <= to)) {
            problems.add(new Problem(field, code, List.of(from, to)));
        }
    }

    private static void slot(Integer slot, String field, int slots, Set<Integer> used, List<Problem> problems) {
        if (slot == null || slot < 0 || slot >= slots) {
            problems.add(new Problem(field, Code.SLOT, List.of()));
        } else {
            used.add(slot);
        }
    }
}

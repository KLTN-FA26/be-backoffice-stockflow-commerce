package com.stockflow.design.internal.domain;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * The presentation properties an SVG element declares, as CSS orders them: attribute, then {@code <style>} by tag, class
 * and id, then its own {@code style}. Only single selectors are read, which is all drawing programs write; a rule with
 * any other selector that would paint something is reported by {@link #unreadRule}, never guessed at.
 */
final class SvgStyles {

    private static final Set<String> READ = Set.of("fill", "stroke", "stroke-width", "fill-rule", "fill-opacity",
            "opacity", "display", "visibility", "mask", "filter", "clip-path", "transform", "transform-origin",
            "mix-blend-mode");

    /** Selector ({@code *}, {@code path}, {@code .cls}, {@code #id}) → its declarations. */
    private final Map<String, Map<String, String>> rules = new HashMap<>();
    private boolean unreadRule;

    SvgStyles(Document document) {
        NodeList styles = document.getElementsByTagNameNS("*", "style");
        for (int i = 0; i < styles.getLength(); i++) {
            read(withoutComments(styles.item(i).getTextContent()));
        }
    }

    boolean unreadRule() {
        return unreadRule;
    }

    Map<String, String> of(Element element) {
        Map<String, String> declared = new HashMap<>();
        for (String property : READ) {
            if (element.hasAttribute(property)) {
                declared.put(property, clean(element.getAttribute(property)));
            }
        }
        if (!rules.isEmpty()) {
            declared.putAll(rules.getOrDefault("*", Map.of()));
            declared.putAll(rules.getOrDefault(SvgDocuments.local(element), Map.of()));
            for (String name : element.getAttribute("class").split("\\s+")) {
                declared.putAll(rules.getOrDefault("." + name, Map.of()));
            }
            declared.putAll(rules.getOrDefault("#" + element.getAttribute("id"), Map.of()));
        }
        declared.putAll(declarations(element.getAttribute("style")));
        return declared;
    }

    private void read(String css) {
        int at = 0;
        while (true) {
            int open = css.indexOf('{', at);
            int close = open < 0 ? -1 : css.indexOf('}', open);
            if (close < 0) {
                return;
            }
            Map<String, String> body = declarations(css.substring(open + 1, close));
            if (!body.isEmpty()) {
                for (String selector : css.substring(at, open).split(",")) {
                    add(selector.trim(), body);
                }
            }
            at = close + 1;
        }
    }

    private void add(String selector, Map<String, String> body) {
        boolean name = !selector.isEmpty();
        for (int i = 0; i < selector.length() && name; i++) {
            char c = selector.charAt(i);
            name = Character.isLetterOrDigit(c) || c == '-' || c == '_' || i == 0 && (c == '.' || c == '#')
                    || c == '*' && selector.length() == 1;
        }
        if (name) {
            boolean tag = Character.isLetter(selector.charAt(0));
            rules.computeIfAbsent(tag ? selector.toLowerCase(Locale.ROOT) : selector, k -> new HashMap<>())
                    .putAll(body);
        } else {
            unreadRule = true;
        }
    }

    private static Map<String, String> declarations(String css) {
        Map<String, String> declared = new HashMap<>();
        for (String declaration : List.of(css.split(";"))) {
            int colon = declaration.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String property = declaration.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            if (READ.contains(property)) {
                String value = declaration.substring(colon + 1);
                int important = value.indexOf('!');
                declared.put(property, clean(important < 0 ? value : value.substring(0, important)));
            }
        }
        return declared;
    }

    private static String clean(String value) {
        return value.trim();
    }

    private static String withoutComments(String css) {
        StringBuilder out = new StringBuilder(css.length());
        int at = 0;
        while (true) {
            int open = css.indexOf("/*", at);
            int close = open < 0 ? -1 : css.indexOf("*/", open + 2);
            if (close < 0) {
                return out.append(css, at, open < 0 ? css.length() : open).toString();
            }
            out.append(css, at, open);
            at = close + 2;
        }
    }
}

package com.stockflow.design.internal.domain;

import java.util.Map;
import java.util.TreeMap;

/** Why an SVG cannot be a library drawing: a stable code, and the values its message needs. */
public record DrawingProblem(Code code, Map<String, Object> args) {

    public enum Code {
        NOT_SVG, NO_SIZE, STROKE, GRADIENT, IMAGE, TEXT, MASK, CLIP, FILTER, PATTERN, USE, OPACITY, UNKNOWN_COLOUR,
        NO_COLOUR, TOO_MANY_COLOURS, BAD_PATH, TOO_COMPLEX
    }

    static DrawingProblem of(Code code) {
        return new DrawingProblem(code, Map.of());
    }

    static DrawingProblem of(Code code, String name, Object value, String other, Object otherValue) {
        return new DrawingProblem(code, new TreeMap<>(Map.of(name, value, other, otherValue)));
    }
}

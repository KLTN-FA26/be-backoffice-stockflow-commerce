package com.stockflow.design.internal.domain;

import java.awt.geom.Path2D;
import java.awt.geom.PathIterator;
import java.awt.geom.Rectangle2D;
import java.util.ArrayList;
import java.util.List;

/**
 * The outline grammar of a {@link LibraryDrawing}, and of the copy a design keeps of it: {@code M x y}, {@code L x y},
 * {@code C x1 y1 x2 y2 x y} and {@code Z}, absolute, every token one space apart, each subpath opened by its own
 * {@code M}. One spelling, so the studio's reader is a split and a hostile document has nowhere to hide.
 */
final class LibraryPath {

    private static final double MAX_COORDINATE = 10_000;
    private static final int MAX_NUMBER_LENGTH = 9;

    private LibraryPath() {
    }

    record Cmd(char c, double[] p) {
    }

    record Bounds(double minX, double minY, double maxX, double maxY) {
    }

    /** @throws IllegalArgumentException for text outside the grammar */
    static List<Cmd> parse(String d) {
        List<Cmd> commands = new ArrayList<>();
        int at = 0;
        boolean open = false;
        while (at <= d.length()) {
            int end = tokenEnd(d, at);
            if (end - at != 1) {
                throw new IllegalArgumentException("A command is one letter");
            }
            char c = d.charAt(at);
            at = end + 1;
            int count = switch (c) {
                case 'M', 'L' -> 2;
                case 'C' -> 6;
                case 'Z' -> 0;
                default -> throw new IllegalArgumentException("Only M, L, C and Z");
            };
            if (c != 'M' && !open) {
                throw new IllegalArgumentException("A subpath starts with M");
            }
            double[] p = new double[count];
            for (int i = 0; i < count; i++) {
                int stop = tokenEnd(d, at);
                p[i] = number(d, at, stop);
                at = stop + 1;
            }
            commands.add(new Cmd(c, p));
            open = c != 'Z';
        }
        return commands;
    }

    private static int tokenEnd(String d, int from) {
        int end = from < d.length() ? d.indexOf(' ', from) : -1;
        return end < 0 ? d.length() : end;
    }

    private static double number(String d, int from, int to) {
        int i = from < to && d.charAt(from) == '-' ? from + 1 : from;
        int digits = 0;
        int point = -1;
        for (int k = i; k < to; k++) {
            char ch = d.charAt(k);
            if (ch >= '0' && ch <= '9') {
                digits++;
            } else if (ch == '.' && point < 0 && digits > 0 && k + 1 < to) {
                point = k;
            } else {
                throw new IllegalArgumentException("Not a number");
            }
        }
        if (digits == 0 || to - i > MAX_NUMBER_LENGTH) {
            throw new IllegalArgumentException("Not a number");
        }
        double value = Double.parseDouble(d.substring(from, to));
        if (Math.abs(value) > MAX_COORDINATE) {
            throw new IllegalArgumentException("Out of range");
        }
        return value;
    }

    static Path2D path(String d, String rule) {
        Path2D path = new Path2D.Double("evenodd".equals(rule) ? Path2D.WIND_EVEN_ODD : Path2D.WIND_NON_ZERO);
        for (Cmd cmd : parse(d)) {
            double[] p = cmd.p();
            switch (cmd.c()) {
                case 'M' -> path.moveTo(p[0], p[1]);
                case 'L' -> path.lineTo(p[0], p[1]);
                case 'C' -> path.curveTo(p[0], p[1], p[2], p[3], p[4], p[5]);
                default -> path.closePath();
            }
        }
        return path;
    }

    /** The box round the outline itself: a curve's handles may lie outside it. */
    static Bounds bounds(String d) {
        Rectangle2D box = path(d, "nonzero").getBounds2D();
        return new Bounds(box.getMinX(), box.getMinY(), box.getMaxX(), box.getMaxY());
    }

    /**
     * {@code path} written in the grammar, to one decimal.
     *
     * @throws IllegalArgumentException when a coordinate is out of range
     */
    static String write(Path2D path) {
        StringBuilder d = new StringBuilder();
        double[] p = new double[6];
        double startX = 0;
        double startY = 0;
        boolean closed = false;
        for (PathIterator it = path.getPathIterator(null); !it.isDone(); it.next()) {
            int type = it.currentSegment(p);
            if (closed && type != PathIterator.SEG_MOVETO && type != PathIterator.SEG_CLOSE) {
                append(d, 'M', new double[] {startX, startY}, 2);
            }
            switch (type) {
                case PathIterator.SEG_MOVETO -> {
                    startX = p[0];
                    startY = p[1];
                    append(d, 'M', p, 2);
                }
                case PathIterator.SEG_LINETO -> append(d, 'L', p, 2);
                case PathIterator.SEG_CUBICTO -> append(d, 'C', p, 6);
                case PathIterator.SEG_CLOSE -> {
                    if (!closed) {
                        append(d, 'Z', p, 0);
                    }
                }
                // SvgPathReader and Java's own shapes give no quadratic once raised; anything else is a defect here.
                default -> throw new IllegalStateException("Unexpected segment " + type);
            }
            closed = type == PathIterator.SEG_CLOSE;
        }
        return d.toString();
    }

    private static void append(StringBuilder d, char c, double[] p, int count) {
        if (!d.isEmpty()) {
            d.append(' ');
        }
        d.append(c);
        for (int i = 0; i < count; i++) {
            if (!(Math.abs(p[i]) <= MAX_COORDINATE)) {
                throw new IllegalArgumentException("Out of range");
            }
            long tenths = Math.round(p[i] * 10);
            d.append(' ');
            if (tenths < 0) {
                d.append('-');
            }
            long abs = Math.abs(tenths);
            d.append(abs / 10);
            if (abs % 10 != 0) {
                d.append('.').append(abs % 10);
            }
        }
    }
}

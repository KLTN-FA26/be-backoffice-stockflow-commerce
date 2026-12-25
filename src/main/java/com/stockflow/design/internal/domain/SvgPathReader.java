package com.stockflow.design.internal.domain;

import java.awt.geom.AffineTransform;
import java.awt.geom.Path2D;
import java.awt.geom.Point2D;

/**
 * An SVG path's {@code d} as lines and cubic curves: every command of the SVG 1.1 grammar, relative or absolute, packed
 * as tightly as exporters write it ({@code M.5.5-1-1}, arc flags run together). Read character by character: the text
 * is an uploader's, up to the file's whole size, and a regular expression over it would be theirs to blow up.
 */
final class SvgPathReader {

    /** More commands than any drawing the library keeps could need. */
    private static final int MAX_COMMANDS = 200_000;
    private static final int MAX_NUMBER_LENGTH = 40;

    private final String d;
    private int at;
    private int commands;
    private final Path2D path = new Path2D.Double();
    private double x;
    private double y;
    private double startX;
    private double startY;
    /** The last curve's second handle, for {@code S} and {@code T}; NaN when the last command drew no such curve. */
    private double cubicX = Double.NaN;
    private double cubicY;
    private double quadX = Double.NaN;
    private double quadY;

    private SvgPathReader(String d) {
        this.d = d;
    }

    /** Thrown past {@value #MAX_COMMANDS} commands. */
    static final class TooLongException extends IllegalArgumentException {
        TooLongException() {
            super("Too many commands");
        }
    }

    /** @throws IllegalArgumentException for text that is no path */
    static Path2D read(String d) {
        SvgPathReader reader = new SvgPathReader(d);
        reader.readAll();
        return reader.path;
    }

    private void readAll() {
        skipSpace();
        if (at == d.length()) {
            return;
        }
        char command = d.charAt(at);
        if (command != 'M' && command != 'm') {
            throw new IllegalArgumentException("A path starts with M");
        }
        while (at < d.length()) {
            command = d.charAt(at);
            if ("MmLlHhVvCcSsQqTtAaZz".indexOf(command) < 0) {
                throw new IllegalArgumentException("Unknown command");
            }
            at++;
            if (command == 'Z' || command == 'z') {
                count();
                path.closePath();
                x = startX;
                y = startY;
                forgetHandles();
                skipSpace();
                continue;
            }
            boolean first = true;
            do {
                count();
                // Pairs after a move are lines (SVG 1.1 §8.3.2).
                draw(first ? command : command == 'M' ? 'L' : command == 'm' ? 'l' : command);
                first = false;
                skipSpace();
            } while (moreNumbers());
        }
    }

    private void count() {
        if (++commands > MAX_COMMANDS) {
            throw new TooLongException();
        }
    }

    private void draw(char command) {
        boolean relative = Character.isLowerCase(command);
        double ox = relative ? x : 0;
        double oy = relative ? y : 0;
        switch (Character.toUpperCase(command)) {
            case 'M' -> {
                x = startX = ox + number();
                y = startY = oy + number();
                path.moveTo(x, y);
                forgetHandles();
            }
            case 'L' -> line(ox + number(), oy + number());
            case 'H' -> line(ox + number(), y);
            case 'V' -> line(x, oy + number());
            case 'C' -> cubic(ox + number(), oy + number(), ox + number(), oy + number(), ox + number(), oy + number());
            case 'S' -> cubic(Double.isNaN(cubicX) ? x : 2 * x - cubicX, Double.isNaN(cubicX) ? y : 2 * y - cubicY,
                    ox + number(), oy + number(), ox + number(), oy + number());
            case 'Q' -> quadratic(ox + number(), oy + number(), ox + number(), oy + number());
            case 'T' -> quadratic(Double.isNaN(quadX) ? x : 2 * x - quadX, Double.isNaN(quadX) ? y : 2 * y - quadY,
                    ox + number(), oy + number());
            default -> arc(number(), number(), number(), flag(), flag(), ox + number(), oy + number());
        }
    }

    private void line(double toX, double toY) {
        path.lineTo(toX, toY);
        x = toX;
        y = toY;
        forgetHandles();
    }

    private void cubic(double x1, double y1, double x2, double y2, double toX, double toY) {
        path.curveTo(x1, y1, x2, y2, toX, toY);
        x = toX;
        y = toY;
        forgetHandles();
        cubicX = x2;
        cubicY = y2;
    }

    private void quadratic(double cx, double cy, double toX, double toY) {
        path.curveTo(x + 2 * (cx - x) / 3, y + 2 * (cy - y) / 3, toX + 2 * (cx - toX) / 3, toY + 2 * (cy - toY) / 3,
                toX, toY);
        x = toX;
        y = toY;
        forgetHandles();
        quadX = cx;
        quadY = cy;
    }

    /** SVG 1.1 appendix F.6: end points to centre, radii grown when too small, then one cubic per quarter turn. */
    private void arc(double rx, double ry, double degrees, boolean large, boolean sweep, double toX, double toY) {
        rx = Math.abs(rx);
        ry = Math.abs(ry);
        if (x == toX && y == toY) {
            forgetHandles();
            return;
        }
        if (rx == 0 || ry == 0) {
            line(toX, toY);
            return;
        }
        double phi = Math.toRadians(degrees % 360);
        double cos = Math.cos(phi);
        double sin = Math.sin(phi);
        double hx = (x - toX) / 2;
        double hy = (y - toY) / 2;
        double px = cos * hx + sin * hy;
        double py = -sin * hx + cos * hy;
        double grow = px * px / (rx * rx) + py * py / (ry * ry);
        if (grow > 1) {
            rx *= Math.sqrt(grow);
            ry *= Math.sqrt(grow);
        }
        double square = px * px / (rx * rx) + py * py / (ry * ry);
        double k = Math.sqrt(Math.max(0, 1 / square - 1)) * (large == sweep ? -1 : 1);
        double cxp = k * rx * py / ry;
        double cyp = -k * ry * px / rx;
        double from = Math.atan2((py - cyp) / ry, (px - cxp) / rx);
        double turn = Math.atan2((-py - cyp) / ry, (-px - cxp) / rx) - from;
        if (sweep && turn < 0) {
            turn += 2 * Math.PI;
        } else if (!sweep && turn > 0) {
            turn -= 2 * Math.PI;
        }
        AffineTransform place = new AffineTransform(cos * rx, sin * rx, -sin * ry, cos * ry,
                cos * cxp - sin * cyp + (x + toX) / 2, sin * cxp + cos * cyp + (y + toY) / 2);
        int parts = Math.max(1, (int) Math.ceil(Math.abs(turn) / (Math.PI / 2) - 1e-9));
        double step = turn / parts;
        double handle = 4.0 / 3 * Math.tan(step / 4);
        for (int i = 0; i < parts; i++) {
            double a = from + i * step;
            double b = a + step;
            Point2D c1 = place.transform(new Point2D.Double(Math.cos(a) - handle * Math.sin(a),
                    Math.sin(a) + handle * Math.cos(a)), null);
            Point2D c2 = place.transform(new Point2D.Double(Math.cos(b) + handle * Math.sin(b),
                    Math.sin(b) - handle * Math.cos(b)), null);
            Point2D end = i == parts - 1 ? new Point2D.Double(toX, toY)
                    : place.transform(new Point2D.Double(Math.cos(b), Math.sin(b)), null);
            path.curveTo(c1.getX(), c1.getY(), c2.getX(), c2.getY(), end.getX(), end.getY());
        }
        x = toX;
        y = toY;
        forgetHandles();
    }

    private void forgetHandles() {
        cubicX = Double.NaN;
        quadX = Double.NaN;
    }

    private void skipSpace() {
        while (at < d.length() && isSpace(d.charAt(at))) {
            at++;
        }
    }

    private static boolean isSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f';
    }

    /** At most one comma, with space either side. */
    private void separator() {
        skipSpace();
        if (at < d.length() && d.charAt(at) == ',') {
            at++;
            skipSpace();
        }
    }

    private boolean moreNumbers() {
        if (at < d.length() && d.charAt(at) == ',') {
            return true;
        }
        return at < d.length() && (isDigit(at) || "+-.".indexOf(d.charAt(at)) >= 0);
    }

    private boolean isDigit(int i) {
        return i < d.length() && d.charAt(i) >= '0' && d.charAt(i) <= '9';
    }

    private boolean flag() {
        separator();
        if (at < d.length() && (d.charAt(at) == '0' || d.charAt(at) == '1')) {
            return d.charAt(at++) == '1';
        }
        throw new IllegalArgumentException("An arc flag is 0 or 1");
    }

    private double number() {
        separator();
        int from = at;
        if (at < d.length() && (d.charAt(at) == '+' || d.charAt(at) == '-')) {
            at++;
        }
        int digits = digits();
        if (at < d.length() && d.charAt(at) == '.') {
            at++;
            digits += digits();
        }
        if (digits == 0) {
            throw new IllegalArgumentException("A number is missing");
        }
        if (at < d.length() && (d.charAt(at) == 'e' || d.charAt(at) == 'E')) {
            int exponent = at + 1;
            if (exponent < d.length() && (d.charAt(exponent) == '+' || d.charAt(exponent) == '-')) {
                exponent++;
            }
            if (isDigit(exponent)) {
                at = exponent;
                digits();
            }
        }
        if (at - from > MAX_NUMBER_LENGTH) {
            throw new IllegalArgumentException("A number is too long");
        }
        double value = Double.parseDouble(d.substring(from, at));
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException("A number is out of range");
        }
        return value;
    }

    private int digits() {
        int from = at;
        while (isDigit(at)) {
            at++;
        }
        return at - from;
    }
}

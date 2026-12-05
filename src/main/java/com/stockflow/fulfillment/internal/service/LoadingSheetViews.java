package com.stockflow.fulfillment.internal.service;

import com.stockflow.fulfillment.internal.domain.loadplanning.Layout;

import java.awt.Color;
import java.awt.geom.Path2D;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;

/**
 * The drawings of the loading sheet: the load seen from the door at either side (an orthographic 3D view, as the
 * loaders standing at the door see it) and seen from above, drawn to scale from the stored placements.
 *
 * <p>The frame is the planner's ({@link Layout}): {@code x} across from the left wall, {@code y} up, {@code z} along
 * the length from the front wall (the cab) to the door. Both 3D views look from the door end, so the cab is always
 * behind the load; the top view has the cab at the left and the door at the right, which puts the left wall at the
 * bottom - a true view from above, not a mirror.</p>
 *
 * <p>The words on a drawing are where such a sheet fails (owner, 05/12/2026: fields drawn over each other), so every
 * one is placed, never just put: a caption ("ĐẦU XE", "CỬA XE", a wall) goes where it covers no carton and no other
 * caption, moving away from its place until it does, into the margin kept free for it at the top and bottom of the
 * drawing; a carton's number goes on its top face, or the face toward the door, as near the middle as it fits, only when the whole number
 * lies on that carton's own outline and nothing drawn in front of the carton covers it - smaller if it must, down to
 * {@link #MIN_BADGE}, otherwise the carton is drawn without one, and the sheet says so. Only the cartons on top of a stack are numbered: a dense load would otherwise be numbers over
 * numbers. Each view hands back what it placed ({@link View}), so a test can check the same promises.</p>
 */
final class LoadingSheetViews {

    enum Kind { CARTON, GHOST, GUSSET }

    /** A block to draw: a carton (numbered {@code seq}), a carton of an earlier step (grey), or a reserved corner. */
    record Solid(int x, int y, int z, int w, int h, int d, Color fill, int seq, Kind kind) {

        static Solid of(Layout.Box box, Color fill, Kind kind) {
            return new Solid(box.xMm(), box.yMm(), box.zMm(), box.wMm(), box.hMm(), box.dMm(), fill,
                    box.loadSequence(), kind);
        }

        static Solid of(Layout.Block block) {
            return new Solid(block.xMm(), block.yMm(), block.zMm(), block.wMm(), block.hMm(), block.dMm(), GUSSET_GREY,
                    0, Kind.GUSSET);
        }
    }

    /** How large the words of a drawing are. */
    record Sizes(float caption, float badge) {
    }

    /**
     * What a drawing placed, for the tests: the outline of each solid in the order drawn (a later one covers an earlier
     * one), each number with the face it sits on and the index of its solid in that order, and each caption.
     */
    record View(int page, List<Path2D> outlines, List<Integer> cartons, List<Mark> marks, List<Rectangle2D> captions,
                int unnumbered) {
    }

    /**
     * A number on a carton: its box, the outline it must stay inside (the carton's own), the carton's place in the
     * drawing order, the size it is set in.
     */
    record Mark(String text, Rectangle2D box, Path2D face, int drawn, float size) {
    }

    /** Smaller than this a number on a carton is not read at arm's length: the carton goes without. */
    private static final float MIN_BADGE = 4.5f;

    static final Color GUSSET_GREY = new Color(0xB0B5BD);
    static final Color GHOST_GREY = new Color(0xE5E7EB);
    static final Color DOOR = new Color(0xE8833A);
    private static final Color CAB = new Color(0xC9CED6);
    private static final Color INK = new Color(0x1F2937);
    private static final Color LABEL = new Color(0x374151);
    private static final Color EDGE = new Color(0x4B5563);
    private static final Color FLOOR = new Color(0xEEF0F2);
    private static final Color WALL = new Color(0xF6F7F8);

    /** The words on the drawings, from the bundle; {@code layers} is a format taking the count. */
    record Captions(String cab, String door, String doorShort, String leftWall, String rightWall, String layers) {
    }

    private final LoadingSheetPen pen;
    private final Captions words;
    private final List<View> views = new ArrayList<>();

    LoadingSheetViews(LoadingSheetPen pen, Captions words) {
        this.pen = pen;
        this.words = words;
    }

    List<View> views() {
        return List.copyOf(views);
    }

    // ---- the 3D view ---------------------------------------------------------------------------------------------

    private record Box(double x, double y, double z, double w, double h, double d) {

        double[] lo() {
            return new double[] {x, y, z};
        }

        double[] hi() {
            return new double[] {x + w, y + h, z + d};
        }
    }

    private record Face(double[] normal, double[][] corners, float shade) {
    }

    /**
     * The load in {@code area}, seen from the door end at the vehicle's left ({@code left}) or right side.
     *
     * @param numbered whether the cartons get their numbers (a step drawing numbers only the step's own)
     */
    View iso(Rectangle2D area, Layout.Dims inner, List<Solid> solids, boolean left, Sizes sizes, String zone)
            throws IOException {
        double length = inner.l();
        double width = inner.w();
        double height = inner.h();
        double[] v = norm(new double[] {left ? -1 : 1, 0.95, 1.25});
        double[] r = norm(cross(new double[] {0, 1, 0}, v));
        double[] u = cross(v, r);
        double cabLength = Math.min(1400, Math.max(600, width * 0.6));
        Box cab = new Box(width * 0.06, 0, -cabLength - 80, width * 0.88, height * 0.78, cabLength);

        // Fit the vehicle and its cab into the area, keeping a strip at the top and the bottom for the captions.
        double minX = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE;
        double minY = Double.MAX_VALUE;
        double maxY = -Double.MAX_VALUE;
        for (double xx : new double[] {0, width}) {
            for (double yy : new double[] {0, height}) {
                for (double zz : new double[] {cab.z(), length}) {
                    double[] p = {dot(new double[] {xx, yy, zz}, r), dot(new double[] {xx, yy, zz}, u)};
                    minX = Math.min(minX, p[0]);
                    maxX = Math.max(maxX, p[0]);
                    minY = Math.min(minY, p[1]);
                    maxY = Math.max(maxY, p[1]);
                }
            }
        }
        double strip = sizes.caption() * 1.6;
        double innerW = area.getWidth() - 8;
        double innerH = area.getHeight() - 2 * strip;
        double scale = Math.min(innerW / (maxX - minX), innerH / (maxY - minY));
        double ox = area.getX() + (area.getWidth() - (maxX - minX) * scale) / 2 - minX * scale;
        double oy = area.getY() + (area.getHeight() - (maxY - minY) * scale) / 2 - minY * scale;
        Projection at = p -> new Point2D.Double(ox + dot(p, r) * scale, oy + dot(p, u) * scale);

        // The order to draw in: what is nearer the eye later. Two blocks that do not overlap on the page need no order.
        List<Box> all = new ArrayList<>();
        all.add(cab);
        for (Solid s : solids) {
            all.add(new Box(s.x(), s.y(), s.z(), s.w(), s.h(), s.d()));
        }
        List<Path2D> hulls = new ArrayList<>();
        for (Box b : all) {
            hulls.add(hull(b, at));
        }
        int[] order = paintOrder(all, hulls, v);

        // The floor, the walls seen from inside, a dashed line every metre on the floor.
        Box shell = new Box(0, 0, 0, width, height, length);
        List<Face> shellFaces = faces(shell);
        pen.shape(polygon(shellFaces.get(1).corners(), at), FLOOR, new Color(0x9AA3AD), 0.5f, null);
        for (Face f : shellFaces) {
            if (f.normal()[1] == 0 && dot(f.normal(), v) < 0) {
                pen.shape(polygon(f.corners(), at), WALL, new Color(0xC3C9CF), 0.4f, null);
            }
        }
        for (double zz = 1000; zz < length; zz += 1000) {
            Point2D a = at.apply(new double[] {0, 0, zz});
            Point2D b = at.apply(new double[] {width, 0, zz});
            Path2D grid = new Path2D.Double();
            grid.moveTo(a.getX(), a.getY());
            grid.lineTo(b.getX(), b.getY());
            pen.shape(grid, null, new Color(0xD7DBE0), 0.4f, new float[] {1.5f, 1.5f});
        }
        List<Integer> drawnCartons = new ArrayList<>();
        int[] drawnIndex = new int[all.size()];
        for (int k = 0; k < order.length; k++) {
            int i = order[k];
            drawnIndex[i] = k;
            Box b = all.get(i);
            Color fill = i == 0 ? CAB : solids.get(i - 1).fill();
            Color stroke = i == 0 ? new Color(0x6B7280)
                    : solids.get(i - 1).kind() == Kind.CARTON ? INK : new Color(0x9CA3AF);
            for (Face f : faces(b)) {
                if (dot(f.normal(), v) > 0) {
                    pen.shape(polygon(f.corners(), at), shade(fill, f.shade()), stroke, 0.35f, null);
                }
            }
            if (i > 0 && solids.get(i - 1).kind() == Kind.CARTON) {
                drawnCartons.add(k);
            }
        }
        // The near edges of the inside, dashed over the load, and the door in orange.
        double[][] e = {{0, 0, 0}, {width, 0, 0}, {width, height, 0}, {0, height, 0}, {0, 0, length},
                {width, 0, length}, {width, height, length}, {0, height, length}};
        int[][] edges = {{0, 1}, {1, 2}, {2, 3}, {3, 0}, {4, 5}, {5, 6}, {6, 7}, {7, 4}, {0, 4}, {1, 5}, {2, 6},
                {3, 7}};
        for (int[] edge : edges) {
            Path2D line = new Path2D.Double();
            Point2D a = at.apply(e[edge[0]]);
            Point2D b = at.apply(e[edge[1]]);
            line.moveTo(a.getX(), a.getY());
            line.lineTo(b.getX(), b.getY());
            pen.shape(line, null, EDGE, 0.45f, new float[] {2.5f, 1.5f});
        }
        pen.shape(polygon(new double[][] {e[4], e[5], e[6], e[7]}, at), null, DOOR, 1.4f, null);

        List<Path2D> paintedHulls = new ArrayList<>();
        for (int i : order) {
            paintedHulls.add(hulls.get(i));
        }

        // Captions first: they must always be there, and they keep off every carton (the cab's own on the cab).
        List<Path2D> cartonsHulls = new ArrayList<>(hulls.subList(1, hulls.size()));
        List<Path2D> withCab = new ArrayList<>(hulls);
        List<Rectangle2D> taken = new ArrayList<>();
        List<Rectangle2D> captions = new ArrayList<>();
        Point2D centre = new Point2D.Double(area.getCenterX(), area.getCenterY());
        Point2D cabTop = at.apply(new double[] {cab.x() + cab.w() / 2, cab.h(), cab.z() + cab.d() / 2});
        caption(captions, taken, words.cab(), sizes.caption(), cabTop, new double[] {0, 1}, cartonsHulls, area,
                Color.WHITE, new Color(0x9AA3AD), LABEL, zone);
        Point2D doorTop = at.apply(new double[] {width / 2, height, length});
        caption(captions, taken, words.door(), sizes.caption(), doorTop, new double[] {0, 1}, withCab, area, DOOR, DOOR,
                Color.WHITE, zone);
        Point2D leftWall = at.apply(new double[] {0, 0, length / 2});
        Point2D rightWall = at.apply(new double[] {width, 0, length / 2});
        caption(captions, taken, words.leftWall(), sizes.caption(), leftWall, away(leftWall, centre), withCab, area,
                Color.WHITE, null, LABEL, zone);
        caption(captions, taken, words.rightWall(), sizes.caption(), rightWall, away(rightWall, centre), withCab, area,
                Color.WHITE, null, LABEL, zone);

        // Then the numbers, front-most carton first: on its top face, else its face toward the door.
        List<Mark> marks = new ArrayList<>();
        int unnumbered = 0;
        boolean[] covered = coveredFromAbove(solids);
        for (int k = order.length - 1; k >= 0; k--) {
            int i = order[k];
            if (i == 0) {
                continue;
            }
            Solid s = solids.get(i - 1);
            if (s.kind() != Kind.CARTON || covered[i - 1]) {
                continue;
            }
            Mark mark = null;
            Path2D own = hulls.get(i);
            for (float size = sizes.badge(); mark == null && size >= MIN_BADGE; size -= 0.5f) {
                for (Face f : faces(all.get(i))) {
                    boolean topOrDoor = f.normal()[1] > 0 || f.normal()[2] > 0;
                    if (!topOrDoor || dot(f.normal(), v) <= 0) {
                        continue;
                    }
                    String text = String.valueOf(s.seq());
                    for (Point2D spot : spots(f.corners(), at)) {
                        Rectangle2D box = badge(spot, text, size);
                        if (own.contains(box) && free(box, paintedHulls, k + 1, taken)) {
                            mark = new Mark(text, box, own, k, size);
                            break;
                        }
                    }
                    if (mark != null) {
                        break;
                    }
                }
            }
            if (mark == null) {
                unnumbered++;
                continue;
            }
            taken.add(grow(mark.box(), 0.6));
            marks.add(mark);
            Rectangle2D b = mark.box();
            pen.roundRect((float) b.getX(), (float) b.getY(), (float) b.getWidth(), (float) b.getHeight(),
                    (float) b.getHeight() * 0.3f, Color.WHITE, INK, 0.4f);
            float w = pen.width(true, mark.size(), mark.text());
            pen.zone(zone + ".n" + mark.text(), b);
            pen.text(true, mark.size(), (float) (b.getCenterX() - w / 2),
                    (float) (b.getCenterY() - mark.size() * 0.36f), mark.text(), INK, zone + ".n" + mark.text());
        }
        View view = new View(pen.page(), paintedHulls, drawnCartons, marks, captions, unnumbered);
        views.add(view);
        return view;
    }

    /** Whether each solid has another resting on it: only the top of a stack is numbered. */
    private static boolean[] coveredFromAbove(List<Solid> solids) {
        boolean[] covered = new boolean[solids.size()];
        for (int i = 0; i < solids.size(); i++) {
            Solid a = solids.get(i);
            for (Solid b : solids) {
                if (b != a && b.y() == a.y() + a.h() && b.kind() != Kind.GUSSET
                        && Math.min(a.x() + a.w(), b.x() + b.w()) > Math.max(a.x(), b.x())
                        && Math.min(a.z() + a.d(), b.z() + b.d()) > Math.max(a.z(), b.z())) {
                    covered[i] = true;
                    break;
                }
            }
        }
        return covered;
    }

    /**
     * Where on a face a number may be centred, best first: the middle, then points further out on the face. A face seen
     * at a slant is a thin parallelogram, and the middle is not always where the whole number fits.
     */
    private static List<Point2D> spots(double[][] corners, Projection at) {
        double[] steps = {0.5, 0.4, 0.6, 0.3, 0.7, 0.2, 0.8};
        List<double[]> grid = new ArrayList<>();
        for (double a : steps) {
            for (double b : steps) {
                grid.add(new double[] {a, b, Math.abs(a - 0.5) + Math.abs(b - 0.5)});
            }
        }
        grid.sort(Comparator.comparingDouble(g -> g[2]));
        List<Point2D> out = new ArrayList<>();
        for (double[] g : grid) {
            double[] p = new double[3];
            for (int c = 0; c < 3; c++) {
                double bottom = corners[0][c] + (corners[1][c] - corners[0][c]) * g[0];
                double top = corners[3][c] + (corners[2][c] - corners[3][c]) * g[0];
                p[c] = bottom + (top - bottom) * g[1];
            }
            out.add(at.apply(p));
        }
        return out;
    }

    /** The pill of a number centred at {@code centre}. */
    private Rectangle2D badge(Point2D centre, String text, float size) throws IOException {
        double h = size * 1.45;
        double w = Math.max(h, pen.width(true, size, text) + size * 0.8);
        return new Rectangle2D.Double(centre.getX() - w / 2, centre.getY() - h / 2, w, h);
    }

    /** Nothing drawn after the carton (from {@code from} on) covers the box, nor anything already placed. */
    private static boolean free(Rectangle2D outer, List<Path2D> painted, int from, List<Rectangle2D> taken) {
        // A hair inside: two cartons side by side share an edge, and rounding must not make that an overlap.
        Rectangle2D box = grow(outer, -0.05);
        for (Rectangle2D t : taken) {
            if (t.intersects(box)) {
                return false;
            }
        }
        for (int j = from; j < painted.size(); j++) {
            Path2D p = painted.get(j);
            if (p.getBounds2D().intersects(box) && p.intersects(box)) {
                return false;
            }
        }
        return true;
    }

    /**
     * A caption in a pill near {@code anchor}: there if that is free, else moved along {@code out} a step at a time,
     * else anywhere in the area's free strips, nearest the anchor first. Skipped only if nowhere is free.
     */
    private void caption(List<Rectangle2D> captions, List<Rectangle2D> taken, String text, float size, Point2D anchor,
                         double[] out, List<Path2D> avoid, Rectangle2D area, Color fill, Color stroke, Color colour,
                         String zone) throws IOException {
        double w = pen.width(true, size, text) + size * 0.9;
        double h = size * 1.5;
        Rectangle2D inside = new Rectangle2D.Double(area.getX() + 1, area.getY() + 1, area.getWidth() - 2,
                area.getHeight() - 2);
        Rectangle2D spot = null;
        for (int k = 0; k < 400 && spot == null; k++) {
            Rectangle2D r = new Rectangle2D.Double(anchor.getX() + out[0] * k * 1.5 - w / 2,
                    anchor.getY() + out[1] * k * 1.5 - h / 2, w, h);
            if (!inside.contains(r)) {
                if (k > 0) {
                    break;
                }
                continue;
            }
            if (clear(r, avoid, taken)) {
                spot = r;
            }
        }
        if (spot == null) {
            List<Rectangle2D> tries = new ArrayList<>();
            for (double y = inside.getY(); y + h <= inside.getMaxY(); y += 2) {
                for (double x = inside.getX(); x + w <= inside.getMaxX(); x += 3) {
                    tries.add(new Rectangle2D.Double(x, y, w, h));
                }
            }
            tries.sort(Comparator.comparingDouble(r -> anchor.distance(r.getCenterX(), r.getCenterY())));
            for (Rectangle2D r : tries) {
                if (clear(r, avoid, taken)) {
                    spot = r;
                    break;
                }
            }
        }
        if (spot == null) {
            return;
        }
        captions.add(spot);
        taken.add(grow(spot, 1));
        pen.roundRect((float) spot.getX(), (float) spot.getY(), (float) spot.getWidth(), (float) spot.getHeight(),
                (float) (h * 0.3), fill, stroke, 0.4f);
        float tw = pen.width(true, size, text);
        pen.zone(zone + "." + text, spot);
        pen.text(true, size, (float) (spot.getCenterX() - tw / 2), (float) (spot.getCenterY() - size * 0.36f), text,
                colour, zone + "." + text);
    }

    private static boolean clear(Rectangle2D r, List<Path2D> avoid, List<Rectangle2D> taken) {
        for (Rectangle2D t : taken) {
            if (t.intersects(r)) {
                return false;
            }
        }
        for (Path2D p : avoid) {
            if (p.getBounds2D().intersects(r) && p.intersects(r)) {
                return false;
            }
        }
        return true;
    }

    private static double[] away(Point2D from, Point2D centre) {
        double dx = from.getX() - centre.getX();
        double dy = from.getY() - centre.getY();
        double l = Math.hypot(dx, dy);
        return l < 1e-6 ? new double[] {0, -1} : new double[] {dx / l, dy / l};
    }

    /**
     * Back to front: for two blocks that overlap on the page, the one beyond the other along an axis they are apart on
     * is drawn first. Blocks that never overlap on the page are left in their given order.
     */
    private static int[] paintOrder(List<Box> all, List<Path2D> hulls, double[] v) {
        int n = all.size();
        List<List<Integer>> after = new ArrayList<>();
        int[] before = new int[n];
        Rectangle2D[] bounds = new Rectangle2D[n];
        for (int i = 0; i < n; i++) {
            after.add(new ArrayList<>());
            bounds[i] = hulls.get(i).getBounds2D();
        }
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                if (!bounds[i].intersects(bounds[j])) {
                    continue;
                }
                Box a = all.get(i);
                Box b = all.get(j);
                for (int ax = 0; ax < 3; ax++) {
                    int front = -1;
                    if (a.hi()[ax] <= b.lo()[ax] + 0.5) {
                        front = v[ax] > 0 ? j : i;
                    } else if (b.hi()[ax] <= a.lo()[ax] + 0.5) {
                        front = v[ax] > 0 ? i : j;
                    }
                    if (front >= 0) {
                        int back = front == i ? j : i;
                        after.get(back).add(front);
                        before[front]++;
                        break;
                    }
                }
            }
        }
        int[] order = new int[n];
        int next = 0;
        boolean[] done = new boolean[n];
        Deque<Integer> ready = new ArrayDeque<>();
        for (int i = 0; i < n; i++) {
            if (before[i] == 0) {
                ready.add(i);
            }
        }
        while (!ready.isEmpty()) {
            int i = ready.poll();
            order[next++] = i;
            done[i] = true;
            for (int j : after.get(i)) {
                if (--before[j] == 0) {
                    ready.add(j);
                }
            }
        }
        for (int i = 0; i < n; i++) {
            if (!done[i]) {
                order[next++] = i;
            }
        }
        return order;
    }

    // ---- the top view --------------------------------------------------------------------------------------------

    /** The height the top view takes at {@code width}, at most {@code most}. */
    float topHeight(Layout.Dims inner, float width, float most, float size) throws IOException {
        return (float) (topScale(inner, width, most, size) * inner.w()) + 2 * size * 1.7f;
    }

    private double topScale(Layout.Dims inner, float width, float most, float size) throws IOException {
        double cab = Math.max(450, inner.w() * 0.45);
        double doorRoom = pen.width(true, size, words.doorShort()) + size * 1.2;
        return Math.min((width - doorRoom - 2) / (cab + inner.l()), (most - 2 * size * 1.7) / inner.w());
    }

    /**
     * The load from above in {@code area}: each place's top carton with its number, and how many cartons are stacked
     * there ("5 tầng") when that fits too.
     */
    View top(Rectangle2D area, Layout.Dims inner, List<Solid> solids, float most, float size, String zone)
            throws IOException {
        double s = topScale(inner, (float) area.getWidth(), most, size);
        double strip = size * 1.7;
        double cab = Math.max(450, inner.w() * 0.45);
        double x0 = area.getX() + 1;
        double bodyX = x0 + cab * s;
        double bottom = area.getY() + strip;
        double bodyW = inner.l() * s;
        double bodyH = inner.w() * s;
        // The cab: rounded, a little in from the walls, a gap before the front wall.
        double cabW = (cab - 60) * s;
        pen.roundRect((float) x0, (float) (bottom + bodyH * 0.06), (float) cabW, (float) (bodyH * 0.88),
                (float) (cabW * 0.18), new Color(0xD1D5DB), new Color(0x6B7280), 0.6f);
        float cabSize = pen.fit(true, words.cab(), size, 3.5f, (float) (cabW * 0.86));
        if (pen.width(true, cabSize, words.cab()) <= cabW * 0.86) {
            float w = pen.width(true, cabSize, words.cab());
            Rectangle2D z = new Rectangle2D.Double(x0 + (cabW - w) / 2, bottom + bodyH / 2 - cabSize * 0.7, w,
                    cabSize * 1.4);
            pen.zone(zone + ".cab", z);
            pen.text(true, cabSize, (float) z.getX(), (float) (bottom + bodyH / 2 - cabSize * 0.36), words.cab(), LABEL,
                    zone + ".cab");
        }
        pen.fill((float) bodyX, (float) bottom, (float) bodyW, (float) bodyH, WALL);
        List<Solid> sorted = new ArrayList<>(solids);
        sorted.sort(Comparator.comparingInt((Solid b) -> b.y() + b.h()).thenComparingInt(Solid::seq));
        List<Path2D> rects = new ArrayList<>();
        List<Integer> cartons = new ArrayList<>();
        for (Solid b : sorted) {
            Rectangle2D r = new Rectangle2D.Double(bodyX + b.z() * s, bottom + b.x() * s, b.d() * s, b.w() * s);
            pen.fill((float) r.getX(), (float) r.getY(), (float) r.getWidth(), (float) r.getHeight(), b.fill());
            pen.frame((float) r.getX(), (float) r.getY(), (float) r.getWidth(), (float) r.getHeight(), INK, 0.3f);
            if (b.kind() == Kind.CARTON) {
                cartons.add(rects.size());
            }
            rects.add(new Path2D.Double(r));
        }
        pen.frame((float) bodyX, (float) bottom, (float) bodyW, (float) bodyH, LABEL, 0.8f);
        pen.line((float) (bodyX + bodyW), (float) bottom, (float) (bodyX + bodyW), (float) (bottom + bodyH), DOOR,
                2.2f);

        List<Mark> marks = new ArrayList<>();
        int unnumbered = 0;
        for (int k = 0; k < sorted.size(); k++) {
            Solid b = sorted.get(k);
            if (b.kind() != Kind.CARTON) {
                continue;
            }
            Rectangle2D r = rects.get(k).getBounds2D();
            if (!free(r, rects, k + 1, List.of())) {
                continue;
            }
            int stacked = 0;
            double cx = b.x() + b.w() / 2.0;
            double cz = b.z() + b.d() / 2.0;
            for (Solid o : solids) {
                if (o.kind() == Kind.CARTON && o.x() <= cx && cx <= o.x() + o.w() && o.z() <= cz
                        && cz <= o.z() + o.d()) {
                    stacked++;
                }
            }
            if (!number(rects.get(k), String.valueOf(b.seq()), stacked, size, k, zone, marks)) {
                unnumbered++;
            }
        }
        float door = pen.width(true, size, words.doorShort());
        Rectangle2D doorBox = new Rectangle2D.Double(bodyX + bodyW + size * 0.6, bottom + bodyH / 2 - size * 0.7,
                door, size * 1.4);
        pen.zone(zone + ".door", doorBox);
        pen.text(true, size, (float) doorBox.getX(), (float) (bottom + bodyH / 2 - size * 0.36), words.doorShort(), DOOR,
                zone + ".door");
        float small = size * 0.85f;
        wall(zone + ".right", words.rightWall(), small, bodyX + bodyW / 2, bottom + bodyH + strip / 2);
        wall(zone + ".left", words.leftWall(), small, bodyX + bodyW / 2, bottom - strip / 2);
        View view = new View(pen.page(), rects, cartons, marks, List.of(), unnumbered);
        views.add(view);
        return view;
    }

    private void wall(String zone, String text, float size, double cx, double cy) throws IOException {
        float w = pen.width(false, size, text);
        Rectangle2D z = new Rectangle2D.Double(cx - w / 2, cy - size * 0.7, w, size * 1.4);
        pen.zone(zone, z);
        pen.text(false, size, (float) z.getX(), (float) (cy - size * 0.36), text, LABEL, zone);
    }

    /**
     * The number, and "n tầng" under it, inside the carton's square: as large as fits up to {@code size}; the number
     * alone when both do not; nothing when not even that fits at a readable size.
     */
    private boolean number(Path2D outline, String seq, int stacked, float size, int drawn, String zone,
                           List<Mark> marks) throws IOException {
        Rectangle2D r = outline.getBounds2D();
        double room = r.getWidth() - 2;
        double tall = r.getHeight() - 2;
        String layers = stacked > 1 ? words.layers().formatted(stacked) : null;
        for (float s = size; s >= 3.5f; s -= 0.25f) {
            float small = s * 0.62f;
            boolean two = layers != null && small >= 3f && pen.width(false, small, layers) <= room;
            double need = two ? s * 1.25 + small * 1.25 : s * 1.3;
            if (pen.width(true, s, seq) > room || need > tall) {
                continue;
            }
            Rectangle2D box = new Rectangle2D.Double(r.getCenterX() - room / 2, r.getCenterY() - need / 2, room,
                    need);
            String name = zone + ".n" + seq;
            pen.zone(name, box);
            double top = box.getMaxY();
            float w = pen.width(true, s, seq);
            pen.text(true, s, (float) (r.getCenterX() - w / 2), (float) (top - s * LoadingSheetPen.ASCENT), seq, INK,
                    name);
            if (two) {
                float lw = pen.width(false, small, layers);
                pen.text(false, small, (float) (r.getCenterX() - lw / 2),
                        (float) (top - s * 1.25 - small * LoadingSheetPen.ASCENT), layers, LABEL, name);
            }
            marks.add(new Mark(seq, box, outline, drawn, s));
            return true;
        }
        return false;
    }

    // ---- geometry ------------------------------------------------------------------------------------------------

    @FunctionalInterface
    private interface Projection {
        Point2D apply(double[] point);
    }

    private static List<Face> faces(Box b) {
        double x0 = b.x();
        double x1 = b.x() + b.w();
        double y0 = b.y();
        double y1 = b.y() + b.h();
        double z0 = b.z();
        double z1 = b.z() + b.d();
        return List.of(
                new Face(new double[] {0, 1, 0}, new double[][] {{x0, y1, z0}, {x1, y1, z0}, {x1, y1, z1}, {x0, y1, z1}},
                        1f),
                new Face(new double[] {0, -1, 0},
                        new double[][] {{x0, y0, z0}, {x1, y0, z0}, {x1, y0, z1}, {x0, y0, z1}}, 0.6f),
                new Face(new double[] {-1, 0, 0},
                        new double[][] {{x0, y0, z0}, {x0, y1, z0}, {x0, y1, z1}, {x0, y0, z1}}, 0.86f),
                new Face(new double[] {1, 0, 0}, new double[][] {{x1, y0, z0}, {x1, y1, z0}, {x1, y1, z1}, {x1, y0, z1}},
                        0.86f),
                new Face(new double[] {0, 0, -1},
                        new double[][] {{x0, y0, z0}, {x1, y0, z0}, {x1, y1, z0}, {x0, y1, z0}}, 0.74f),
                new Face(new double[] {0, 0, 1}, new double[][] {{x0, y0, z1}, {x1, y0, z1}, {x1, y1, z1}, {x0, y1, z1}},
                        0.74f));
    }

    private static Path2D polygon(double[][] corners, Projection at) {
        Path2D p = new Path2D.Double();
        for (int i = 0; i < corners.length; i++) {
            Point2D q = at.apply(corners[i]);
            if (i == 0) {
                p.moveTo(q.getX(), q.getY());
            } else {
                p.lineTo(q.getX(), q.getY());
            }
        }
        p.closePath();
        return p;
    }

    /** The outline of a block on the page: the convex hull of its eight corners. */
    private static Path2D hull(Box b, Projection at) {
        List<Point2D> pts = new ArrayList<>();
        for (double xx : new double[] {b.x(), b.x() + b.w()}) {
            for (double yy : new double[] {b.y(), b.y() + b.h()}) {
                for (double zz : new double[] {b.z(), b.z() + b.d()}) {
                    pts.add(at.apply(new double[] {xx, yy, zz}));
                }
            }
        }
        pts.sort(Comparator.comparingDouble(Point2D::getX).thenComparingDouble(Point2D::getY));
        List<Point2D> h = new ArrayList<>();
        for (int pass = 0; pass < 2; pass++) {
            int start = h.size();
            for (Point2D p : pts) {
                while (h.size() >= start + 2 && turn(h.get(h.size() - 2), h.getLast(), p) <= 0) {
                    h.removeLast();
                }
                h.add(p);
            }
            h.removeLast();
            pts = pts.reversed();
        }
        Path2D path = new Path2D.Double();
        for (int i = 0; i < h.size(); i++) {
            if (i == 0) {
                path.moveTo(h.get(i).getX(), h.get(i).getY());
            } else {
                path.lineTo(h.get(i).getX(), h.get(i).getY());
            }
        }
        path.closePath();
        return path;
    }

    private static double turn(Point2D a, Point2D b, Point2D c) {
        return (b.getX() - a.getX()) * (c.getY() - a.getY()) - (b.getY() - a.getY()) * (c.getX() - a.getX());
    }

    private static Rectangle2D grow(Rectangle2D r, double by) {
        return new Rectangle2D.Double(r.getX() - by, r.getY() - by, r.getWidth() + 2 * by, r.getHeight() + 2 * by);
    }

    private static Color shade(Color c, float f) {
        return new Color(Math.min(255, Math.round(c.getRed() * f)), Math.min(255, Math.round(c.getGreen() * f)),
                Math.min(255, Math.round(c.getBlue() * f)));
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static double[] cross(double[] a, double[] b) {
        return new double[] {a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
    }

    private static double[] norm(double[] a) {
        double l = Math.sqrt(dot(a, a));
        return new double[] {a[0] / l, a[1] / l, a[2] / l};
    }
}

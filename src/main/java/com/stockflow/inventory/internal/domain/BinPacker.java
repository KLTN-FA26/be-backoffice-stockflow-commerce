package com.stockflow.inventory.internal.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Whether cartons can actually stand in a bin, and where (owner decision 2026-12-04, kltn-docs 05 BR-03 / 06 BR-19 as
 * changed): a bin takes a carton only when a trial packing places every carton - those standing in it, those a
 * putaway trip holds a place for, and the new ones - not when their summed volume is below the bin's. Ten cartons of
 * 0.1 m³ "fit" a 1 m³ bin by volume even when six stand in it; the clerk would walk to a bin the goods do not go into.
 * The same packing is what the 3D view of a bin draws, so the picture and the refusal can never disagree.
 *
 * <p>The rules, as the owner decided them: a carton stands upright, turned on the horizontal only when its item is
 * {@code rotatable} ({@link CartonFit}); it keeps {@code clearanceMm} from the bin's walls and from its neighbours
 * (none vertically: a carton rests on what is under it); it stands on the floor or wholly on the top faces of cartons
 * below whose tops are all at its base - a carton overhanging an edge is crushed; any SKU may stand on any other.</p>
 *
 * <p>What is not known is not judged, as in {@link CartonFit}: a carton without a full size is not placed and does
 * not make the bin refuse ({@link LeftReason#UNMEASURED}); a bin on a level without a clear height has no height
 * limit; a bin without a width or a length cannot be packed at all and takes anything ({@link Packing#UNDRAWABLE}).</p>
 *
 * <p>The packing is a heuristic - extreme points, largest footprint first - so it may refuse a bin a clever hand
 * would still fill: it is safe, not optimal. It is deterministic (the order is footprint, height, then the reference)
 * so the same cartons always give the same picture. Positions are never stored: they prove one arrangement exists,
 * the worker may arrange the shelf otherwise.</p>
 *
 * <p>The database states the size rule ({@code tg_stock_package_fits_bin}) but cannot state this one - an accepted
 * exception to "every invariant twice": the rule lives here, and every room check calls it.</p>
 *
 * @param clearanceMm the gap kept between cartons and to the bin's walls, in millimetres
 */
public record BinPacker(int clearanceMm) {

    public BinPacker {
        if (clearanceMm < 0) {
            throw new IllegalArgumentException("clearance cannot be negative");
        }
    }

    /** One carton to place; {@code ref} names it in the answer (an LPN). */
    public record Item(String ref, CartonFit.Carton carton) {
    }

    /**
     * Where a carton stands, in millimetres from the bin's front-left corner on the floor: x across the bin's width,
     * y along its length, z up. {@code widthMm} and {@code lengthMm} are its extent along x and y as placed;
     * {@code turned} when its length runs across the bin's width.
     */
    public record Placed(String ref, int xMm, int yMm, int zMm, int widthMm, int lengthMm, int heightMm,
                         boolean turned) {
    }

    /** Why a carton was not placed. */
    public enum LeftReason { UNMEASURED, NO_SPACE }

    public record Left(String ref, LeftReason reason) {
    }

    /**
     * @param drawable false for a bin without a width or a length, which cannot be packed and limits nothing
     * @param fits     every measured carton was placed
     */
    public record Packing(boolean drawable, boolean fits, List<Placed> placed, List<Left> left) {
        public static final Packing UNDRAWABLE = new Packing(false, true, List.of(), List.of());
    }

    /**
     * {@link #pack}'s verdict alone. It stops at the first carton it cannot place - the verdict is then known - so a
     * question about a large lot does not pay for placing the rest of it (the ranking asks it of every empty bin).
     */
    public boolean fits(CartonFit.Space bin, List<Item> cartons) {
        return pack(bin, cartons, true).fits();
    }

    public Packing pack(CartonFit.Space bin, List<Item> cartons) {
        return pack(bin, cartons, false);
    }

    /** @param verdictOnly stop at the first carton with no space; the answer then lists what was placed so far */
    private Packing pack(CartonFit.Space bin, List<Item> cartons, boolean verdictOnly) {
        if (bin == null || bin.widthM() == null || bin.lengthM() == null) {
            return Packing.UNDRAWABLE;
        }
        int width = metresToMm(bin.widthM());
        int length = metresToMm(bin.lengthM());
        Integer height = bin.usableHeightM() == null ? null : metresToMm(bin.usableHeightM());

        List<Left> left = new ArrayList<>();
        List<Box> boxes = new ArrayList<>();
        for (Item item : cartons) {
            CartonFit.Carton c = item.carton();
            if (!c.measured()) {
                left.add(new Left(item.ref(), LeftReason.UNMEASURED));
            } else {
                boxes.add(new Box(item.ref(), cmToMm(c.widthCm()), cmToMm(c.lengthCm()), cmToMm(c.heightCm()),
                        c.rotatable()));
            }
        }
        boxes.sort(Comparator.comparingLong((Box b) -> -(long) b.width * b.length)
                .thenComparing(b -> -b.height)
                .thenComparing(Box::ref));

        List<Placed> placed = new ArrayList<>();
        Set<Point> points = new LinkedHashSet<>();
        points.add(new Point(clearanceMm, clearanceMm, 0));
        for (Box box : boxes) {
            Placed spot = firstSpot(box, points, placed, width, length, height);
            if (spot == null) {
                left.add(new Left(box.ref(), LeftReason.NO_SPACE));
                if (verdictOnly) {
                    break;
                }
                continue;
            }
            placed.add(spot);
            points.add(new Point(spot.xMm() + spot.widthMm() + clearanceMm, spot.yMm(), spot.zMm()));
            points.add(new Point(spot.xMm(), spot.yMm() + spot.lengthMm() + clearanceMm, spot.zMm()));
            points.add(new Point(spot.xMm(), spot.yMm(), spot.zMm() + spot.heightMm()));
        }
        boolean fits = left.stream().noneMatch(l -> l.reason() == LeftReason.NO_SPACE);
        left.sort(Comparator.comparing(Left::ref));
        return new Packing(true, fits, List.copyOf(placed), List.copyOf(left));
    }

    private Placed firstSpot(Box box, Set<Point> points, List<Placed> placed, int width, int length, Integer height) {
        List<Point> ordered = points.stream()
                .sorted(Comparator.comparingInt(Point::z).thenComparingInt(Point::y).thenComparingInt(Point::x))
                .toList();
        for (Point p : ordered) {
            for (boolean turned : box.rotatable() && box.width() != box.length()
                    ? new boolean[] {false, true} : new boolean[] {false}) {
                int w = turned ? box.length() : box.width();
                int l = turned ? box.width() : box.length();
                Placed candidate = new Placed(box.ref(), p.x(), p.y(), p.z(), w, l, box.height(), turned);
                if (inside(candidate, width, length, height) && clear(candidate, placed)
                        && supported(candidate, placed)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private boolean inside(Placed c, int width, int length, Integer height) {
        return c.xMm() >= clearanceMm && c.yMm() >= clearanceMm
                && c.xMm() + c.widthMm() + clearanceMm <= width
                && c.yMm() + c.lengthMm() + clearanceMm <= length
                && (height == null || c.zMm() + c.heightMm() <= height);
    }

    /** No placed carton within the clearance on the floor plan while the two share any height. */
    private boolean clear(Placed c, List<Placed> placed) {
        for (Placed o : placed) {
            boolean apartX = c.xMm() + c.widthMm() + clearanceMm <= o.xMm()
                    || o.xMm() + o.widthMm() + clearanceMm <= c.xMm();
            boolean apartY = c.yMm() + c.lengthMm() + clearanceMm <= o.yMm()
                    || o.yMm() + o.lengthMm() + clearanceMm <= c.yMm();
            boolean apartZ = c.zMm() + c.heightMm() <= o.zMm() || o.zMm() + o.heightMm() <= c.zMm();
            if (!(apartX || apartY || apartZ)) {
                return false;
            }
        }
        return true;
    }

    /** On the floor, or its whole base on the tops (which never overlap) of cartons ending exactly at its base. */
    private static boolean supported(Placed c, List<Placed> placed) {
        if (c.zMm() == 0) {
            return true;
        }
        long covered = 0;
        for (Placed o : placed) {
            if (o.zMm() + o.heightMm() != c.zMm()) {
                continue;
            }
            long dx = Math.min(c.xMm() + c.widthMm(), o.xMm() + o.widthMm()) - Math.max(c.xMm(), o.xMm());
            long dy = Math.min(c.yMm() + c.lengthMm(), o.yMm() + o.lengthMm()) - Math.max(c.yMm(), o.yMm());
            if (dx > 0 && dy > 0) {
                covered += dx * dy;
            }
        }
        return covered == (long) c.widthMm() * c.lengthMm();
    }

    /** A carton is measured up: a fraction of a millimetre still takes the millimetre. */
    private static int cmToMm(BigDecimal centimetres) {
        return centimetres.movePointRight(1).setScale(0, RoundingMode.CEILING).intValueExact();
    }

    /** A bin is measured down, for the same reason. */
    private static int metresToMm(BigDecimal metres) {
        return metres.movePointRight(3).setScale(0, RoundingMode.FLOOR).intValueExact();
    }

    /** As given, a carton's width runs across the bin's width and its length along the bin's length (CartonFit). */
    private record Box(String ref, int width, int length, int height, boolean rotatable) {
        Box {
            Objects.requireNonNull(ref, "ref");
        }
    }

    private record Point(int x, int y, int z) {
    }
}

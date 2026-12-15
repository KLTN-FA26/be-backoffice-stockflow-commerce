package com.stockflow.design.internal.domain;

import com.stockflow.design.internal.domain.ImageAnalysis.Format;
import com.stockflow.design.internal.domain.ImageAnalysis.UnsureReason;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;

/**
 * The coarse measurement of a PNG or JPEG: how many flat inks it has, and whether it is flat at all.
 *
 * <h2>Bounded cost</h2>
 * <p>The header is read first: an image of more than {@value #MAX_SOURCE_PIXELS} pixels is not decoded, whatever its
 * file size (a few kilobytes of PNG can claim gigapixels). The rest is decoded subsampled - every n-th pixel of every
 * n-th row - straight to at most {@value #MAX_SIDE} pixels a side, so the decoded raster never exceeds
 * {@value #MAX_SIDE}² pixels. Subsampling rather than smoothing on purpose: it picks real pixels, so a flat ink stays
 * exactly its colour instead of growing a fringe of blends. Everything after that is a few passes over that raster and
 * a fixed 32,768-bucket histogram; the colour clusters are capped at {@value #MAX_CLUSTERS}.</p>
 *
 * <h2>How inks are told from edges and from tone</h2>
 * <ol>
 *   <li>Pixels with alpha below half are transparent, not white and not an ink (§4.2).</li>
 *   <li>The rest go into a 5-bit-per-channel histogram; buckets are clustered greedily, most-used first, into the
 *       nearest cluster within {@value #TOLERANCE} (RGB distance), so JPEG noise and near shades merge.</li>
 *   <li>A cluster under {@value #MIN_SHARE_PERCENT}% of the painted pixels is no ink. A larger one is an ink when at
 *       least half its pixels are interior (all four neighbours in the same cluster): a flat area is. A thin one is an
 *       ink too - a stroke, a small type - unless its colour lies between two larger inks: that is an anti-aliased
 *       edge, a blend of the two.</li>
 *   <li>Pixels that are no ink but lie within two pixels of an ink are edges and explain themselves; the rest are
 *       unexplained.</li>
 *   <li>Where two clusters meet, a flat image steps sharply (or through a thin edge); a gradient or a photo steps
 *       softly, the neighbouring pixels nearly the same colour. The share of soft steps among the steps between
 *       clusters, the unexplained share, the colour overflow and the number of clusters decide the tone.</li>
 * </ol>
 * <p>Every threshold here is a judgement, tuned on generated logos, type, gradients and noise; they are named so the
 * tests pin them. Nothing in it is random: the same bytes give the same answer.</p>
 */
final class RasterAnalysis {

    /** The longest side analysed: enough for a logo's inks, small enough to cost nothing. */
    static final int MAX_SIDE = 400;
    /** The most source pixels decoded: an 8000 × 5000 photo. */
    static final long MAX_SOURCE_PIXELS = 40_000_000L;
    /** The fewest source pixels judged: below 16 × 16, an ink and its edge are the same pixel. */
    static final long MIN_SOURCE_PIXELS = 256;
    /** Two colours closer than this (RGB distance) are one ink. */
    static final int TOLERANCE = 32;
    static final int MIN_SHARE_PERCENT = 1;
    static final double MIN_SHARE = MIN_SHARE_PERCENT / 100.0;
    static final int MAX_CLUSTERS = 64;
    /** A painting with more inks than this is not a flat design: no spot method prints it. */
    static final int MAX_FLAT_INKS = 24;
    /** Neighbouring pixels of two clusters closer than this are a soft step: one tone running into the next. */
    static final int SOFT_STEP = 16;
    /** How far (in pixels) an edge may be from the ink it borders. */
    static final int EDGE_RADIUS = 2;

    private static final int ALPHA_PAINTED = 128;
    private static final int TRANSPARENT = -1;
    private static final int BUCKETS = 1 << 15;
    private static final int MIN_PAINTED_PIXELS = 16;

    private RasterAnalysis() {
    }

    static ImageAnalysis analyse(byte[] content, Format format) {
        BufferedImage image;
        int width;
        int height;
        try (ImageInputStream in = new MemoryCacheImageInputStream(new ByteArrayInputStream(content))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                return ImageAnalysis.unsure(format, UnsureReason.UNREADABLE);
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                width = reader.getWidth(0);
                height = reader.getHeight(0);
                if (width <= 0 || height <= 0) {
                    return ImageAnalysis.unsure(format, UnsureReason.UNREADABLE);
                }
                long pixels = (long) width * height;
                if (pixels > MAX_SOURCE_PIXELS) {
                    return ImageAnalysis.unsure(format, UnsureReason.TOO_MANY_PIXELS, width, height);
                }
                if (pixels < MIN_SOURCE_PIXELS) {
                    return ImageAnalysis.unsure(format, UnsureReason.TOO_SMALL, width, height);
                }
                int step = (Math.max(width, height) + MAX_SIDE - 1) / MAX_SIDE;
                ImageReadParam param = reader.getDefaultReadParam();
                param.setSourceSubsampling(step, step, 0, 0);
                image = reader.read(0, param);
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException unreadable) {
            // The uploader controls the bytes: a damaged or exotic file ends as "unsure", never as a 500.
            return ImageAnalysis.unsure(format, UnsureReason.UNREADABLE);
        }
        if (image == null) {
            return ImageAnalysis.unsure(format, UnsureReason.UNREADABLE);
        }
        int w = image.getWidth();
        int h = image.getHeight();
        int[] argb = image.getRGB(0, 0, w, h, null, 0, w);
        return new Measure(argb, w, h).result(format, width, height);
    }

    /** The passes over one decoded raster. */
    private static final class Measure {
        private final int[] argb;
        private final int w;
        private final int h;
        private final int[] labels;

        private int painted;
        private int transparentPixels;
        private int nearWhitePixels;
        private final long[] bucketCount = new long[BUCKETS];
        private final long[][] bucketSum = new long[3][BUCKETS];
        private final int[] bucketLabel = new int[BUCKETS];

        private final List<Cluster> clusters = new ArrayList<>();
        private long overflow;

        Measure(int[] argb, int w, int h) {
            this.argb = argb;
            this.w = w;
            this.h = h;
            this.labels = new int[argb.length];
        }

        ImageAnalysis result(Format format, int sourceWidth, int sourceHeight) {
            histogram();
            boolean transparent = transparentPixels > 0 && transparentPixels * 1000L >= argb.length;
            if (painted < MIN_PAINTED_PIXELS) {
                return ImageAnalysis.unsure(format, UnsureReason.NOTHING_PAINTED, sourceWidth, sourceHeight);
            }
            cluster();
            label();
            interiors();
            List<Cluster> inks = inks();
            long unexplained = unexplained();
            double softShare = softShare();
            double overflowShare = (double) overflow / painted;
            double unexplainedShare = (double) unexplained / painted;
            long significant = clusters.stream().filter(c -> c.count >= MIN_SHARE * painted).count();

            ImageTone tone;
            if (overflowShare > 0.02 || significant > MAX_FLAT_INKS || softShare >= 0.5 || unexplainedShare >= 0.25) {
                tone = ImageTone.CONTINUOUS;
            } else if (softShare <= 0.2 && unexplainedShare <= 0.05 && overflowShare <= 0.005) {
                tone = ImageTone.FLAT;
            } else {
                tone = ImageTone.UNSURE;
            }
            List<String> colours = inks.stream().limit(ImageAnalysis.MAX_COLOURS_LISTED)
                    .map(c -> c.mode.hex()).toList();
            boolean nearWhite = nearWhitePixels >= MIN_SHARE * painted;
            return new ImageAnalysis(format, ImageAnalysis.Outcome.ANALYSED, UnsureReason.NONE, sourceWidth,
                    sourceHeight, inks.size(), colours, tone, transparent, nearWhite);
        }

        private void histogram() {
            for (int p : argb) {
                if ((p >>> 24) < ALPHA_PAINTED) {
                    transparentPixels++;
                    continue;
                }
                painted++;
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                int bucket = bucketOf(p);
                bucketCount[bucket]++;
                bucketSum[0][bucket] += r;
                bucketSum[1][bucket] += g;
                bucketSum[2][bucket] += b;
                if (HexColour.nearWhite(r, g, b)) {
                    nearWhitePixels++;
                }
            }
        }

        /** Greedy, most-used bucket first (ties by bucket index): deterministic, and seeds clusters at the modes. */
        private void cluster() {
            Arrays.fill(bucketLabel, TRANSPARENT);
            List<Integer> used = new ArrayList<>();
            for (int i = 0; i < BUCKETS; i++) {
                if (bucketCount[i] > 0) {
                    used.add(i);
                }
            }
            used.sort(Comparator.<Integer>comparingLong(i -> -bucketCount[i]).thenComparingInt(i -> i));
            for (int bucket : used) {
                long count = bucketCount[bucket];
                double r = (double) bucketSum[0][bucket] / count;
                double g = (double) bucketSum[1][bucket] / count;
                double b = (double) bucketSum[2][bucket] / count;
                Cluster nearest = null;
                double best = Double.MAX_VALUE;
                for (Cluster c : clusters) {
                    double d = HexColour.distance(r, g, b, c.r(), c.g(), c.b());
                    if (d < best) {
                        best = d;
                        nearest = c;
                    }
                }
                if (nearest != null && best <= TOLERANCE) {
                    nearest.add(bucketSum[0][bucket], bucketSum[1][bucket], bucketSum[2][bucket], count);
                    bucketLabel[bucket] = nearest.index;
                } else if (clusters.size() < MAX_CLUSTERS) {
                    Cluster c = new Cluster(clusters.size(),
                            new HexColour((int) Math.round(r), (int) Math.round(g), (int) Math.round(b)));
                    c.add(bucketSum[0][bucket], bucketSum[1][bucket], bucketSum[2][bucket], count);
                    clusters.add(c);
                    bucketLabel[bucket] = c.index;
                } else {
                    // Past the cap a colour belongs to no cluster: its bucket stands alone, so it still forms edges.
                    overflow += count;
                    bucketLabel[bucket] = MAX_CLUSTERS + bucket;
                }
            }
        }

        private void label() {
            for (int i = 0; i < argb.length; i++) {
                labels[i] = (argb[i] >>> 24) < ALPHA_PAINTED ? TRANSPARENT : bucketLabel[bucketOf(argb[i])];
            }
        }

        private void interiors() {
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int label = labels[y * w + x];
                    if (label < 0 || label >= MAX_CLUSTERS) {
                        continue;
                    }
                    if (same(x - 1, y, label) && same(x + 1, y, label) && same(x, y - 1, label)
                            && same(x, y + 1, label)) {
                        clusters.get(label).interior++;
                    }
                }
            }
        }

        /** Outside the raster counts as the same: an area running off the image's edge is still an area. */
        private boolean same(int x, int y, int label) {
            return x < 0 || y < 0 || x >= w || y >= h || labels[y * w + x] == label;
        }

        /** The clusters that are inks, largest first; marks them. */
        private List<Cluster> inks() {
            List<Cluster> bySize = new ArrayList<>(clusters);
            bySize.sort(Comparator.<Cluster>comparingLong(c -> -c.count).thenComparingInt(c -> c.index));
            List<Cluster> inks = new ArrayList<>();
            for (Cluster c : bySize) {
                if (c.count < MIN_SHARE * painted) {
                    continue;
                }
                if (c.interior * 2 >= c.count || !blendOf(c, inks)) {
                    c.ink = true;
                    inks.add(c);
                }
            }
            return inks;
        }

        /** Whether the colour lies between two inks already found: what anti-aliasing paints along their border. */
        private static boolean blendOf(Cluster c, List<Cluster> inks) {
            for (int i = 0; i < inks.size(); i++) {
                for (int j = i + 1; j < inks.size(); j++) {
                    Cluster a = inks.get(i);
                    Cluster b = inks.get(j);
                    double abR = b.r() - a.r();
                    double abG = b.g() - a.g();
                    double abB = b.b() - a.b();
                    double length2 = abR * abR + abG * abG + abB * abB;
                    if (length2 == 0) {
                        continue;
                    }
                    double t = ((c.r() - a.r()) * abR + (c.g() - a.g()) * abG + (c.b() - a.b()) * abB) / length2;
                    if (t < 0.05 || t > 0.95) {
                        continue;
                    }
                    double d = HexColour.distance(c.r(), c.g(), c.b(),
                            a.r() + t * abR, a.g() + t * abG, a.b() + t * abB);
                    if (d <= TOLERANCE) {
                        return true;
                    }
                }
            }
            return false;
        }

        /** Painted pixels that are no ink and not within {@value #EDGE_RADIUS} pixels of one. */
        private long unexplained() {
            long count = 0;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int label = labels[y * w + x];
                    if (label == TRANSPARENT || isInk(label)) {
                        continue;
                    }
                    if (!nearInk(x, y)) {
                        count++;
                    }
                }
            }
            return count;
        }

        private boolean nearInk(int x, int y) {
            for (int dy = -EDGE_RADIUS; dy <= EDGE_RADIUS; dy++) {
                int yy = y + dy;
                if (yy < 0 || yy >= h) {
                    continue;
                }
                for (int dx = -EDGE_RADIUS; dx <= EDGE_RADIUS; dx++) {
                    int xx = x + dx;
                    if (xx >= 0 && xx < w && isInk(labels[yy * w + xx])) {
                        return true;
                    }
                }
            }
            return false;
        }

        private boolean isInk(int label) {
            return label >= 0 && label < MAX_CLUSTERS && clusters.get(label).ink;
        }

        /** Among neighbouring painted pixels of two different clusters, the share that are nearly the same colour. */
        private double softShare() {
            long steps = 0;
            long soft = 0;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int i = y * w + x;
                    if (labels[i] == TRANSPARENT) {
                        continue;
                    }
                    if (x + 1 < w && labels[i + 1] != TRANSPARENT && labels[i + 1] != labels[i]) {
                        steps++;
                        if (close(argb[i], argb[i + 1])) {
                            soft++;
                        }
                    }
                    if (y + 1 < h && labels[i + w] != TRANSPARENT && labels[i + w] != labels[i]) {
                        steps++;
                        if (close(argb[i], argb[i + w])) {
                            soft++;
                        }
                    }
                }
            }
            return steps == 0 ? 0 : (double) soft / steps;
        }

        private static boolean close(int p, int q) {
            return HexColour.distance((p >> 16) & 0xFF, (p >> 8) & 0xFF, p & 0xFF,
                    (q >> 16) & 0xFF, (q >> 8) & 0xFF, q & 0xFF) <= SOFT_STEP;
        }

        private static int bucketOf(int p) {
            return (((p >> 19) & 0x1F) << 10) | (((p >> 11) & 0x1F) << 5) | ((p >> 3) & 0x1F);
        }
    }

    /** A group of near colours: its running mean, and its mode - the most used bucket, which names the ink. */
    private static final class Cluster {
        final int index;
        final HexColour mode;
        long count;
        long sumR;
        long sumG;
        long sumB;
        long interior;
        boolean ink;

        Cluster(int index, HexColour mode) {
            this.index = index;
            this.mode = mode;
        }

        void add(long r, long g, long b, long n) {
            sumR += r;
            sumG += g;
            sumB += b;
            count += n;
        }

        double r() {
            return (double) sumR / count;
        }

        double g() {
            return (double) sumG / count;
        }

        double b() {
            return (double) sumB / count;
        }
    }
}

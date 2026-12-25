package com.stockflow.design.internal.domain;

import com.stockflow.design.internal.domain.ImageAnalysis.Format;
import com.stockflow.design.internal.domain.ImageAnalysis.UnsureReason;
import java.awt.Rectangle;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.Raster;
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
 * The coarse measurement of a PNG, JPEG or WebP: how many flat inks it has, and whether it is flat at all.
 *
 * <h2>Bounded cost</h2>
 * <p>The header is read first: an image of more than {@value #MAX_SOURCE_PIXELS} pixels is not decoded, whatever its
 * file size (a few kilobytes of PNG can claim gigapixels). The rest is decoded subsampled - every n-th pixel of every
 * n-th row - straight to at most {@value #MAX_SIDE} pixels a side, so the decoded raster never exceeds
 * {@value #MAX_SIDE}² pixels. A subject that fills little of the image is decoded once more the same way, that part only,
 * so a small logo is read as well as a large one. Subsampling rather than smoothing on purpose: it picks real pixels, so a flat ink stays
 * exactly its colour instead of growing a fringe of blends. Everything after that is a few passes over that raster and
 * a fixed 32,768-bucket histogram; the colour clusters are capped at {@value #MAX_CLUSTERS}.</p>
 *
 * <h2>How inks are told from edges and from tone</h2>
 * <ol>
 *   <li>Pixels with alpha below half are transparent, not white and not an ink (§4.2).</li>
 *   <li>The rest go into a 5-bit-per-channel histogram; buckets are clustered greedily, most-used first, into the
 *       nearest cluster within {@value #TOLERANCE} (RGB distance), so JPEG noise and near shades merge.</li>
 *   <li>The colour most of the border is, as far as it reaches inwards, is the ground (white paper, usually). It is
 *       one of the inks, but shares are of the rest, the subject: on a large white sheet every colour of a small logo
 *       would be a speck.</li>
 *   <li>A cluster is an ink when at least half its pixels are interior (all four neighbours in the same cluster) - a
 *       flat area - and it is no speck ({@value #MIN_SOLID_SHARE} of the subject). A thin one needs
 *       {@value #MIN_SHARE_PERCENT}%: it is an ink too - a stroke, a small type - unless its colour lies between two
 *       larger inks or next to one: that is an anti-aliased edge, or the halo JPEG leaves round a letter.</li>
 *   <li>Pixels that are no ink but lie within two pixels of an ink are edges and explain themselves; the rest are
 *       unexplained.</li>
 *   <li>Where two clusters meet, a flat image steps sharply (or through a thin edge); a gradient or a photo steps
 *       softly, the neighbouring pixels nearly the same colour. The share of soft steps among the steps between
 *       clusters, the shading inside them, the unexplained share, the colour overflow and the number of inks decide the
 *       tone.</li>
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
    /** A flat area this small a share of the subject is still an ink: a dot in a logo is a plate like any other. */
    static final double MIN_SOLID_SHARE = 0.002;
    /** Fewer pixels than this are noise, whatever their share. */
    static final int MIN_INK_PIXELS = 12;
    /** A thin edge this close (RGB distance) to a larger ink is that ink blurred: JPEG's halo round a letter. */
    static final int FRINGE_TOLERANCE = 48;
    static final int MAX_CLUSTERS = 64;
    /** An image with more inks than this is not a flat design: no method prints it but as a picture. */
    static final int MAX_FLAT_INKS = PrintColours.MOST_COLOURS;
    /** A subject whose longer side is under this share of the image's is read again from close up. */
    static final double CLOSE_UP_SHARE = 0.75;
    /** Neighbouring pixels of two clusters closer than this are a soft step: one tone running into the next. */
    static final int SOFT_STEP = 16;
    /** From this share of soft steps on, an image is a gradient or a photo. */
    static final double SOFT_SHARE = 0.5;
    /** From this share it is one too when as many pixels inside its inks are off them: a gradient with sharp type. */
    static final double HALF_SOFT_SHARE = 0.25;
    /** A pixel this far (RGB distance) from the ink it is in is shading, not noise. */
    static final int SHADED_STEP = 12;
    /** Fewer steps than this say nothing about tone. */
    static final int MIN_STEPS = 20;
    /** How far (in pixels) an edge may be from the ink it borders. */
    static final int EDGE_RADIUS = 2;

    private static final int ALPHA_PAINTED = 128;
    private static final int TRANSPARENT = -1;
    private static final int BUCKETS = 1 << 15;
    private static final int MIN_PAINTED_PIXELS = 16;

    private RasterAnalysis() {
    }

    static ImageAnalysis analyse(byte[] content, Format format) {
        try (ImageInputStream in = new MemoryCacheImageInputStream(new ByteArrayInputStream(content))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                return ImageAnalysis.unsure(format, UnsureReason.UNREADABLE);
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, false, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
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
                Rectangle all = new Rectangle(width, height);
                Measure whole = measure(reader, all);
                Rectangle subject = whole.smallSubject(all, stepOf(all));
                Measure close = subject == null ? whole : measure(reader, subject);
                return close.result(format, whole, width, height);
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException unreadable) {
            // The uploader controls the bytes: a damaged or exotic file ends as "unsure", never as a 500.
            return ImageAnalysis.unsure(format, UnsureReason.UNREADABLE);
        }
    }

    private static int stepOf(Rectangle region) {
        return (Math.max(region.width, region.height) + MAX_SIDE - 1) / MAX_SIDE;
    }

    /** Decodes {@code region} to at most {@value #MAX_SIDE} pixels a side and measures it. */
    private static Measure measure(ImageReader reader, Rectangle region) throws IOException {
        ImageReadParam param = reader.getDefaultReadParam();
        param.setSourceRegion(region);
        param.setSourceSubsampling(stepOf(region), stepOf(region), 0, 0);
        BufferedImage image = reader.read(0, param);
        return new Measure(argb(image), image.getWidth(), image.getHeight());
    }

    /**
     * The image's pixels as a browser shows them. The JDK's own conversion reads grey as linear light and CMYK through
     * a press profile, and both come out paler than what the customer sees; so those two are read by plain arithmetic.
     */
    private static int[] argb(BufferedImage image) {
        int w = image.getWidth();
        int h = image.getHeight();
        int[] argb = image.getRGB(0, 0, w, h, null, 0, w);
        int space = image.getColorModel().getColorSpace().getType();
        Raster raster = image.getRaster();
        int bands = raster.getNumBands();
        if (space == ColorSpace.TYPE_GRAY || space == ColorSpace.TYPE_CMYK && bands == 4) {
            int[] samples = raster.getPixels(0, 0, w, h, (int[]) null);
            int max = (1 << raster.getSampleModel().getSampleSize(0)) - 1;
            for (int i = 0; i < argb.length; i++) {
                int at = i * bands;
                argb[i] = argb[i] & 0xFF000000 | (bands < 4 ? 0x010101 * (samples[at] * 255 / max)
                        : light(samples[at], samples[at + 3]) << 16 | light(samples[at + 1], samples[at + 3]) << 8
                                | light(samples[at + 2], samples[at + 3]));
            }
        }
        return argb;
    }

    /** What is left of a channel's light under an ink and the black over it. */
    private static int light(int ink, int black) {
        return (255 - ink) * (255 - black) / 255;
    }

    /** The passes over one decoded raster. */
    private static final class Measure {
        private final int[] argb;
        private final int w;
        private final int h;
        private final int[] labels;

        private int painted;
        private int transparentPixels;
        private final long[] bucketCount = new long[BUCKETS];
        private final long[][] bucketSum = new long[3][BUCKETS];
        private final int[] bucketLabel = new int[BUCKETS];

        private final List<Cluster> clusters = new ArrayList<>();
        private long overflow;

        /** Which pixels are the plain ground, what it is (null: none), and how many painted pixels are not. */
        private final boolean[] ground;
        private Cluster groundInk;
        private int subject;

        Measure(int[] argb, int w, int h) {
            this.argb = argb;
            this.w = w;
            this.h = h;
            this.labels = new int[argb.length];
            this.ground = new boolean[argb.length];
            histogram();
            cluster();
            label();
            interiors();
            ground();
        }

        /**
         * Where the subject is in the source, when it fills little enough of {@code all} for a closer look to show more
         * than this one did; else null. {@code step} is the subsampling this raster was read with.
         */
        Rectangle smallSubject(Rectangle all, int step) {
            if (step == 1) {
                return null;
            }
            int left = w;
            int top = h;
            int right = -1;
            int bottom = -1;
            for (int i = 0; i < labels.length; i++) {
                if (labels[i] != TRANSPARENT && !ground[i]) {
                    left = Math.min(left, i % w);
                    right = Math.max(right, i % w);
                    top = Math.min(top, i / w);
                    bottom = Math.max(bottom, i / w);
                }
            }
            int side = Math.max(right - left, bottom - top) + 1;
            if (right < 0 || side > CLOSE_UP_SHARE * Math.max(w, h)) {
                return null;
            }
            int margin = Math.max(2, side / 20);
            return new Rectangle((left - margin) * step, (top - margin) * step,
                    (right - left + 1 + 2 * margin) * step, (bottom - top + 1 + 2 * margin) * step).intersection(all);
        }

        /** This raster's reading of the image; {@code whole} is the reading of all of it (this one, or a wider one). */
        ImageAnalysis result(Format format, Measure whole, int sourceWidth, int sourceHeight) {
            if (painted < MIN_PAINTED_PIXELS) {
                return ImageAnalysis.unsure(format, UnsureReason.NOTHING_PAINTED, sourceWidth, sourceHeight);
            }
            List<Cluster> inks = inks();
            ImageTone tone = tone(inks);
            if (whole != this && whole.softShare() >= SOFT_SHARE) {
                // Close up, a gradient's steps are finer and fall inside one cluster more often: either look will do.
                tone = ImageTone.CONTINUOUS;
            }
            boolean transparent = whole.transparentPixels > 0
                    && whole.transparentPixels * 1000L >= whole.argb.length;
            // A photo has bright spots; only an area of white is one the press must print (or leave bare).
            long leastWhite = Math.round((tone == ImageTone.CONTINUOUS ? MIN_SHARE : 0) * subject);
            boolean nearWhite = inks.stream().anyMatch(c -> c.mode.nearWhite() && c.count >= leastWhite);
            List<String> colours = inks.stream().limit(ImageAnalysis.MAX_COLOURS_LISTED).map(c -> c.mode.hex()).toList();
            boolean whiteBackground = whole.groundInk != null && whole.groundInk.mode.nearWhite();
            return new ImageAnalysis(format, ImageAnalysis.Outcome.ANALYSED, UnsureReason.NONE, sourceWidth,
                    sourceHeight, inks.size(), colours, tone, transparent, nearWhite, whiteBackground);
        }

        private ImageTone tone(List<Cluster> inks) {
            double softShare = softShare();
            double overflowShare = (double) overflow / subject;
            double unexplainedShare = (double) unexplained() / subject;
            if (overflowShare > 0.02 || inks.size() > MAX_FLAT_INKS || softShare >= SOFT_SHARE
                    || softShare >= HALF_SOFT_SHARE && shadedShare() >= HALF_SOFT_SHARE || unexplainedShare >= 0.25) {
                return ImageTone.CONTINUOUS;
            }
            return softShare <= 0.2 && unexplainedShare <= 0.05 && overflowShare <= 0.005 ? ImageTone.FLAT
                    : ImageTone.UNSURE;
        }

        /**
         * The plain ground the subject lies on: the ink most of the image's border is, as far as it reaches from the
         * border. It is still one of the image's inks (a white one on a clear cup is a plate), but shares are counted
         * without it, or a small logo on a large white sheet would drown.
         */
        private void ground() {
            int[] queue = new int[argb.length];
            int tail = 0;
            int[] onBorder = new int[MAX_CLUSTERS];
            int border = 0;
            int most = 0;
            for (int i = 0; i < labels.length; i++) {
                if (onBorder(i)) {
                    border++;
                    if (labels[i] >= 0 && labels[i] < MAX_CLUSTERS && ++onBorder[labels[i]] > onBorder[most]) {
                        most = labels[i];
                    }
                }
            }
            subject = painted;
            if (onBorder[most] * 2 < border) {
                return;
            }
            for (int i = 0; i < labels.length; i++) {
                if (onBorder(i) && labels[i] == most) {
                    ground[i] = true;
                    queue[tail++] = i;
                }
            }
            for (int head = 0; head < tail; head++) {
                int i = queue[head];
                int x = i % w;
                for (int next : new int[] {x > 0 ? i - 1 : i, x < w - 1 ? i + 1 : i, i - w, i + w}) {
                    if (next >= 0 && next < labels.length && !ground[next] && labels[next] == most) {
                        ground[next] = true;
                        queue[tail++] = next;
                    }
                }
            }
            groundInk = clusters.get(most);
            if (painted - tail >= MIN_PAINTED_PIXELS) {
                subject = painted - tail;
            }
        }

        private boolean onBorder(int i) {
            return i < w || i >= labels.length - w || i % w == 0 || i % w == w - 1;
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
                    if (isInterior(x, y)) {
                        clusters.get(labels[y * w + x]).interior++;
                    }
                }
            }
        }

        /** Whether the pixel is in a cluster, and so are all four of its neighbours. */
        private boolean isInterior(int x, int y) {
            int label = labels[y * w + x];
            return label >= 0 && label < MAX_CLUSTERS && same(x - 1, y, label) && same(x + 1, y, label)
                    && same(x, y - 1, label) && same(x, y + 1, label);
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
                boolean solid = c.interior * 2 >= c.count;
                if (c.count < MIN_INK_PIXELS || c.count < (solid ? MIN_SOLID_SHARE : MIN_SHARE) * subject) {
                    continue;
                }
                if (solid || !fringeOf(c, inks) && !blendOf(c, inks)) {
                    c.ink = true;
                    inks.add(c);
                }
            }
            return inks;
        }

        /** Whether the colour is a larger ink's own, blurred by the compression. */
        private static boolean fringeOf(Cluster c, List<Cluster> inks) {
            return inks.stream().anyMatch(ink -> HexColour.distance(c.r(), c.g(), c.b(), ink.r(), ink.g(), ink.b())
                    <= FRINGE_TOLERANCE);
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
                    if (d <= FRINGE_TOLERANCE) {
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
                    for (int next : new int[] {x + 1 < w ? i + 1 : i, y + 1 < h ? i + w : i}) {
                        if (labels[next] == TRANSPARENT || labels[next] == labels[i]) {
                            continue;
                        }
                        if (close(argb[i], argb[next], SOFT_STEP)) {
                            steps++;
                            soft++;
                        } else if (!ground[i] && !ground[next]) {
                            // Every outline steps sharply off the ground, a gradient's too: that tells nothing.
                            steps++;
                        }
                    }
                }
            }
            return steps < MIN_STEPS ? 0 : (double) soft / steps;
        }

        /** The share of the subject's flat-looking pixels that are visibly off their ink: a gradient inside one ink. */
        private double shadedShare() {
            long inside = 0;
            long shaded = 0;
            for (int i = 0; i < labels.length; i++) {
                if (!ground[i] && isInterior(i % w, i / w)) {
                    inside++;
                    HexColour ink = clusters.get(labels[i]).mode;
                    if (!close(argb[i], 0xFF000000 | ink.r() << 16 | ink.g() << 8 | ink.b(), SHADED_STEP)) {
                        shaded++;
                    }
                }
            }
            return inside == 0 ? 0 : (double) shaded / inside;
        }

        private static boolean close(int p, int q, int step) {
            return HexColour.distance((p >> 16) & 0xFF, (p >> 8) & 0xFF, p & 0xFF,
                    (q >> 16) & 0xFF, (q >> 8) & 0xFF, q & 0xFF) <= step;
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

package com.stockflow.inventory.internal.domain;

import com.stockflow.inventory.internal.domain.BinPacker.Item;
import com.stockflow.inventory.internal.domain.BinPacker.LeftReason;
import com.stockflow.inventory.internal.domain.BinPacker.Packing;
import com.stockflow.inventory.internal.domain.BinPacker.Placed;
import com.stockflow.inventory.internal.domain.CartonFit.Carton;
import com.stockflow.inventory.internal.domain.CartonFit.Space;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The trial packing of a bin (owner decision 2026-12-04): cartons stand upright, 10 mm apart and from the walls, each
 * wholly on the floor or on tops at one height, any SKU on any other. Cartons in centimetres, bins in metres.
 */
class BinPackerTest {

    private static final BinPacker PACKER = new BinPacker(10);

    private static Space bin(String width, String length, String height) {
        return new Space(width == null ? null : new BigDecimal(width), length == null ? null : new BigDecimal(length),
                height == null ? null : new BigDecimal(height));
    }

    private static Item item(String ref, String length, String width, String height, boolean rotatable) {
        return new Item(ref, new Carton(new BigDecimal(length), new BigDecimal(width), new BigDecimal(height),
                rotatable));
    }

    private static Item item(String ref, String length, String width, String height) {
        return item(ref, length, width, height, true);
    }

    @Test
    void emptyBinTakesOneCarton() {
        Packing packing = PACKER.pack(bin("1.0", "1.0", "1.0"), List.of(item("A", "50", "50", "50")));

        assertThat(packing.drawable()).isTrue();
        assertThat(packing.fits()).isTrue();
        assertThat(packing.placed()).singleElement().satisfies(p -> {
            assertThat(p.xMm()).isEqualTo(10);
            assertThat(p.yMm()).isEqualTo(10);
            assertThat(p.zMm()).isZero();
            assertThat(p.widthMm()).isEqualTo(500);
            assertThat(p.heightMm()).isEqualTo(500);
        });
        assertThat(packing.left()).isEmpty();
    }

    @Test
    void volumeFitsButArrangementDoesNot() {
        // 3 x 0.144 m3 = 0.432 m3 against 0.5625 m3: enough by volume, but only two stand side by side and 40 cm
        // cartons do not stack under 45 cm.
        Packing packing = PACKER.pack(bin("1.0", "1.25", "0.45"),
                List.of(item("A", "60", "60", "40"), item("B", "60", "60", "40"), item("C", "60", "60", "40")));

        assertThat(packing.fits()).isFalse();
        assertThat(packing.placed()).hasSize(2);
        assertThat(packing.left()).singleElement().satisfies(l -> assertThat(l.reason()).isEqualTo(LeftReason.NO_SPACE));
    }

    @Test
    void clearanceIsOnBothWalls() {
        assertThat(PACKER.fits(bin("1.0", "2.0", "1.0"), List.of(item("A", "50", "98", "50", false)))).isTrue();
        assertThat(PACKER.fits(bin("1.0", "2.0", "1.0"), List.of(item("A", "50", "98.1", "50", false)))).isFalse();
    }

    @Test
    void clearanceIsBetweenCartons() {
        // Two 49 cm cartons need 10 + 490 + 10 + 490 + 10 = 1010 mm across a 1 m bin, and 49 cm length each way.
        assertThat(PACKER.fits(bin("1.0", "0.5", "0.6"),
                List.of(item("A", "48", "49", "50", false), item("B", "48", "49", "50", false)))).isFalse();
        assertThat(PACKER.fits(bin("1.0", "0.5", "0.6"),
                List.of(item("A", "48", "48.5", "50", false), item("B", "48", "48.5", "50", false)))).isTrue();
    }

    @Test
    void noClearanceVertically() {
        Packing packing = PACKER.pack(bin("0.52", "0.52", "0.80"),
                List.of(item("A", "50", "50", "40"), item("B", "50", "50", "40")));

        assertThat(packing.fits()).isTrue();
        assertThat(packing.placed()).extracting(Placed::zMm).containsExactlyInAnyOrder(0, 400);
    }

    @Test
    void stacksOnlyOnFullSupportAtOneHeight() {
        // A and B fill the floor side by side at different heights; C spans both, so it cannot rest on them.
        Packing packing = PACKER.pack(bin("0.93", "0.42", "1.0"),
                List.of(item("A", "40", "45", "30", false), item("B", "40", "45", "20", false),
                        item("C", "20", "85", "10", false)));

        assertThat(packing.placed()).extracting(Placed::ref).containsExactlyInAnyOrder("A", "B");
        assertThat(packing.left()).singleElement().satisfies(l -> assertThat(l.ref()).isEqualTo("C"));
    }

    @Test
    void smallerCartonStacksOnALargerTop() {
        Packing packing = PACKER.pack(bin("0.62", "0.62", "1.0"),
                List.of(item("BIG", "60", "60", "30"), item("SMALL", "30", "30", "30")));

        assertThat(packing.fits()).isTrue();
        assertThat(packing.placed()).filteredOn(p -> p.ref().equals("SMALL"))
                .singleElement().satisfies(p -> assertThat(p.zMm()).isEqualTo(300));
    }

    @Test
    void turnsOnlyRotatable() {
        Space narrow = bin("0.5", "1.0", "1.0");
        assertThat(PACKER.pack(narrow, List.of(item("A", "90", "40", "40", false))).placed())
                .singleElement().satisfies(p -> assertThat(p.turned()).isFalse());
        assertThat(PACKER.fits(narrow, List.of(item("A", "40", "90", "40", false)))).isFalse();
        assertThat(PACKER.pack(narrow, List.of(item("A", "40", "90", "40", true))).placed())
                .singleElement().satisfies(p -> {
                    assertThat(p.turned()).isTrue();
                    assertThat(p.widthMm()).isEqualTo(400);
                    assertThat(p.lengthMm()).isEqualTo(900);
                });
    }

    @Test
    void neverOnItsSide() {
        assertThat(PACKER.fits(bin("1.0", "1.0", "0.5"), List.of(item("A", "40", "40", "60")))).isFalse();
    }

    @Test
    void unmeasuredIsLeftButDoesNotFail() {
        Packing packing = PACKER.pack(bin("1.0", "1.0", "1.0"),
                List.of(item("A", "50", "50", "50"), new Item("U", Carton.UNMEASURED)));

        assertThat(packing.fits()).isTrue();
        assertThat(packing.left()).singleElement().satisfies(l -> {
            assertThat(l.ref()).isEqualTo("U");
            assertThat(l.reason()).isEqualTo(LeftReason.UNMEASURED);
        });
    }

    @Test
    void legacyBinHasNoHeightLimit() {
        List<Item> tower = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tower.add(item("T" + i, "50", "50", "50"));
        }
        assertThat(PACKER.fits(bin("0.52", "0.52", null), tower)).isTrue();
    }

    @Test
    void binWithoutFootprintIsUndrawable() {
        assertThat(PACKER.pack(bin(null, "1.0", "1.0"), List.of(item("A", "50", "50", "50"))))
                .isEqualTo(Packing.UNDRAWABLE);
        assertThat(Packing.UNDRAWABLE.fits()).isTrue();
        assertThat(Packing.UNDRAWABLE.drawable()).isFalse();
    }

    @Test
    void deterministic() {
        List<Item> items = new ArrayList<>(List.of(item("A", "50", "40", "30"), item("B", "30", "30", "30"),
                item("C", "50", "40", "30"), item("D", "20", "60", "25"), item("E", "35", "35", "35")));
        Packing first = PACKER.pack(bin("1.0", "1.0", "1.0"), items);
        Collections.shuffle(items, new Random(7));
        assertThat(PACKER.pack(bin("1.0", "1.0", "1.0"), items)).isEqualTo(first);
    }

    @Test
    void placementsNeverOverlapAndStayInside() {
        Random random = new Random(42);
        for (int round = 0; round < 200; round++) {
            Space space = bin("1.2", "1.0", "1.1");
            List<Item> items = new ArrayList<>();
            int count = 1 + random.nextInt(20);
            for (int i = 0; i < count; i++) {
                items.add(item("C" + i, String.valueOf(15 + random.nextInt(50)), String.valueOf(15 + random.nextInt(50)),
                        String.valueOf(10 + random.nextInt(50)), random.nextBoolean()));
            }
            List<Placed> placed = PACKER.pack(space, items).placed();
            for (Placed p : placed) {
                assertThat(p.xMm()).isGreaterThanOrEqualTo(10);
                assertThat(p.yMm()).isGreaterThanOrEqualTo(10);
                assertThat(p.xMm() + p.widthMm() + 10).isLessThanOrEqualTo(1200);
                assertThat(p.yMm() + p.lengthMm() + 10).isLessThanOrEqualTo(1000);
                assertThat(p.zMm() + p.heightMm()).isLessThanOrEqualTo(1100);
            }
            for (int i = 0; i < placed.size(); i++) {
                for (int j = i + 1; j < placed.size(); j++) {
                    assertThat(apartEnough(placed.get(i), placed.get(j)))
                            .as("round %d: %s and %s", round, placed.get(i), placed.get(j)).isTrue();
                }
            }
        }
    }

    private static boolean apartEnough(Placed a, Placed b) {
        boolean apartX = a.xMm() + a.widthMm() + 10 <= b.xMm() || b.xMm() + b.widthMm() + 10 <= a.xMm();
        boolean apartY = a.yMm() + a.lengthMm() + 10 <= b.yMm() || b.yMm() + b.lengthMm() + 10 <= a.yMm();
        boolean apartZ = a.zMm() + a.heightMm() <= b.zMm() || b.zMm() + b.heightMm() <= a.zMm();
        return apartX || apartY || apartZ;
    }

    @Test
    void fastEnough() {
        Random random = new Random(1);
        List<Item> items = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            items.add(item("C" + i, String.valueOf(20 + random.nextInt(30)), String.valueOf(20 + random.nextInt(30)),
                    String.valueOf(15 + random.nextInt(30))));
        }
        long start = System.nanoTime();
        for (int i = 0; i < 300; i++) {
            PACKER.pack(bin("1.2", "1.0", "1.5"), items);
        }
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(1000);
    }

    @Test
    void fitsStopsAtTheFirstMissButGivesPacksVerdict() {
        // Mixed sizes, some too many for the bin: the early stop must never change the answer.
        Random random = new Random(42);
        Space space = bin("1", "1", "1");
        for (int round = 0; round < 50; round++) {
            List<Item> cartons = new ArrayList<>();
            int n = 1 + random.nextInt(20);
            for (int i = 0; i < n; i++) {
                cartons.add(item("C" + i, String.valueOf(20 + random.nextInt(60)), String.valueOf(20 + random.nextInt(60)),
                        String.valueOf(10 + random.nextInt(50)), random.nextBoolean()));
            }
            assertThat(PACKER.fits(space, cartons)).as("round %d", round).isEqualTo(PACKER.pack(space, cartons).fits());
        }
    }
}

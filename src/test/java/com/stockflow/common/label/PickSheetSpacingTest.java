package com.stockflow.common.label;

import com.stockflow.common.label.PickSheet.Box;
import com.google.zxing.oned.Code128Writer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A worker scans the pick sheet with a phone camera held over one symbol; the symbols next to it are in the frame too,
 * so each must stand in clear white room. The drawing and this test read the same boxes ({@link PickSheet#symbols}), so
 * the gaps asserted here are the gaps on the paper.
 */
class PickSheetSpacingTest {

    private static final String[] LPNS = {"LPN-20261201-000001", "LPN-20261201-000002", "LPN-20261201-000003"};
    /** The cell's right edge: 14 mm margin, 7 mm number column and 48 mm of bin. */
    private static final double BIN_CELL_LEFT = 21;
    private static final double BIN_CELL_RIGHT = 69;

    /** The white room is the least a scanner's specification asks for, at the sizes the sheet really draws. */
    @Test
    void theClearRoomCoversTheQuietZoneOfBothSymbologiesAtTheDrawnSize() {
        double widestBarModule = LabelDrawing.BAR_MODULE_WIDTHS_MM[0];
        // A version-1 QR is the smallest, so the largest module: side / (21 modules + 2 quiet zones of 4).
        double qrModule = 22.0 / (21 + 2 * LabelDrawing.QR_QUIET_MODULES);
        assertThat(PickSheet.CLEAR).isGreaterThanOrEqualTo(LabelDrawing.BARCODE_QUIET_MODULES * widestBarModule);
        assertThat(PickSheet.CLEAR).isGreaterThanOrEqualTo(LabelDrawing.QR_QUIET_MODULES * qrModule);
    }

    @Test
    void rowsOfOneCartonBinsStackWithClearRoomBetweenEverySymbol() {
        List<Box> all = new ArrayList<>();
        for (int k = 0; k < 3; k++) {
            double top = k * PickSheet.ROW;
            all.addAll(PickSheet.symbols("HCM-A01-" + k + "-A", LPNS[k], top, top, PickSheet.ROW));
        }
        assertEveryPairIsClear(all);
    }

    @Test
    void aBinOfSeveralCartonsKeepsItsSymbolsClearOfEveryCartonBesideIt() {
        List<Box> all = new ArrayList<>(PickSheet.symbols("HCM-A01-1-A", LPNS[0], 0, 0, 3 * PickSheet.ROW));
        for (int k = 1; k < 3; k++) {
            // The bin's cell is one for all three rows: only the carton's symbols repeat.
            List<Box> row = PickSheet.symbols(null, LPNS[k], k * PickSheet.ROW, 0, 3 * PickSheet.ROW);
            all.addAll(row);
        }
        assertEveryPairIsClear(all);
    }

    @Test
    void aBinCodeAsLongAsTheCellAllowsStillLeavesRoomAndEveryCodeFits() {
        List<Box> all = new ArrayList<>();
        for (int k = 0; k < 2; k++) {
            double top = k * PickSheet.ROW;
            all.addAll(PickSheet.symbols("HCM-A01-12-C-04", "LPN-20261201-99999" + k, top, top, PickSheet.ROW));
        }
        assertEveryPairIsClear(all);
    }

    @Test
    void theBinsSymbolsKeepClearOfTheEdgesOfItsCell() {
        List<Box> boxes = PickSheet.symbols("HCM-A01-1-A", LPNS[0], 0, 0, PickSheet.ROW);
        Box binQr = boxes.get(0);
        Box binBar = boxes.get(1);
        assertThat(binQr.top()).isGreaterThanOrEqualTo(PickSheet.CLEAR / 2);
        assertThat(PickSheet.ROW - binBar.bottom()).isGreaterThanOrEqualTo(PickSheet.CLEAR / 2);
        assertThat(binBar.left()).isGreaterThanOrEqualTo(BIN_CELL_LEFT + PickSheet.CLEAR / 2);
        assertThat(binBar.right()).isLessThanOrEqualTo(BIN_CELL_RIGHT - PickSheet.CLEAR / 2);
    }

    @Test
    void theSymbolsKeepTheSizesTheyHadSoNothingWasShrunkToMakeRoom() {
        List<Box> boxes = PickSheet.symbols("HCM-A01-1-A", LPNS[0], 0, 0, PickSheet.ROW);
        assertThat(boxes.get(0).width()).isEqualTo(15);
        assertThat(boxes.get(1).height()).isEqualTo(7);
        assertThat(boxes.get(2).width()).isEqualTo(22);
        assertThat(boxes.get(3).height()).isEqualTo(11);
        // Bars drawn at 0.19 mm or wider - the narrowest module the sheet ever printed - for both barcodes.
        assertThat(module("HCM-A01-1-A", boxes.get(1))).isGreaterThanOrEqualTo(0.19 - 1e-9);
        assertThat(module(LPNS[0], boxes.get(3))).isGreaterThanOrEqualTo(0.19 - 1e-9);
    }

    private static double module(String code, Box box) {
        int total = new Code128Writer().encode(code).length + 2 * LabelDrawing.BARCODE_QUIET_MODULES;
        return box.width() / total;
    }

    private static void assertEveryPairIsClear(List<Box> boxes) {
        for (int a = 0; a < boxes.size(); a++) {
            for (int b = a + 1; b < boxes.size(); b++) {
                assertThat(boxes.get(a).clearance(boxes.get(b)))
                        .as("%s and %s", boxes.get(a), boxes.get(b))
                        .isGreaterThanOrEqualTo(PickSheet.CLEAR);
            }
        }
    }
}

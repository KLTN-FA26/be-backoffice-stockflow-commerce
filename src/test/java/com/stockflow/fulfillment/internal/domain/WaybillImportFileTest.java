package com.stockflow.fulfillment.internal.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The vehicle import template (kltn-docs 09 §4.4; QD-17: CSV UTF-8 with a byte-order mark): what Excel saves in a
 * Vietnamese or another locale is read, a file that is not such a table is refused whole, and a line's content is left
 * to the row check.
 */
class WaybillImportFileTest {

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] withBom(String text) {
        byte[] body = utf8(text);
        byte[] out = new byte[body.length + 3];
        out[0] = (byte) 0xEF;
        out[1] = (byte) 0xBB;
        out[2] = (byte) 0xBF;
        System.arraycopy(body, 0, out, 3, body.length);
        return out;
    }

    @Test
    @DisplayName("the template is the byte-order mark and the five headings, a heading with a comma quoted")
    void template() {
        byte[] bytes = WaybillImportFile.template(List.of("Mã chuyến", "Biển số", "Tên, tài xế", "Điện thoại",
                "Giá"));

        assertThat(bytes[0]).isEqualTo((byte) 0xEF);
        assertThat(new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8))
                .isEqualTo("Mã chuyến,Biển số,\"Tên, tài xế\",Điện thoại,Giá\r\n");
        assertThatThrownBy(() -> WaybillImportFile.template(List.of("a"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("lines are read by position after the heading, trimmed; blank cells are null and blank lines skipped")
    void readsByPosition() {
        List<WaybillImportFile.Row> rows = WaybillImportFile.parse(withBom("""
                Mã chuyến,Biển số,Tên tài xế,Điện thoại tài xế,Giá\r
                 LD-1 , 51C-1 ,Tài,0900,1500000\r
                \r
                LD-2,51C-2\r
                ,,,,\r
                LD-3,51C-3,,  ,\r
                """));

        assertThat(rows).containsExactly(
                new WaybillImportFile.Row(2, "LD-1", "51C-1", "Tài", "0900", "1500000"),
                new WaybillImportFile.Row(4, "LD-2", "51C-2", null, null, null),
                new WaybillImportFile.Row(6, "LD-3", "51C-3", null, null, null));
    }

    @Test
    @DisplayName("a semicolon or tab file - a spreadsheet in another locale - is read with its own delimiter")
    void otherDelimiters() {
        assertThat(WaybillImportFile.parse(utf8("a;b;c;d;e\nLD-1;51C-1;An;09;1500000\n")))
                .containsExactly(new WaybillImportFile.Row(2, "LD-1", "51C-1", "An", "09", "1500000"));
        assertThat(WaybillImportFile.parse(utf8("a\tb\tc\nLD-1\t51C,1\n")))
                .containsExactly(new WaybillImportFile.Row(2, "LD-1", "51C,1", null, null, null));
    }

    @Test
    @DisplayName("Excel set to the Vietnamese region: the comma heading kept in one cell, the lines with semicolons")
    void vietnameseRegionExcel() {
        List<WaybillImportFile.Row> rows = WaybillImportFile.parse(withBom(
                "Mã chuyến,Biển số,Tên tài xế,Điện thoại tài xế,Giá;;;;\r\nLD-1;51C-1;Tài;0900;1500000\r\n"
                        + "LD-2;51C-2;;;\r\n"));

        assertThat(rows).containsExactly(new WaybillImportFile.Row(2, "LD-1", "51C-1", "Tài", "0900", "1500000"),
                new WaybillImportFile.Row(3, "LD-2", "51C-2", null, null, null));
    }

    @Test
    @DisplayName("old Mac line breaks (CR alone) count lines as Excel does")
    void carriageReturnsOnly() {
        assertThat(WaybillImportFile.parse(utf8("h1,h2\rLD-1,WB-1\r\rLD-2,WB-2\r")))
                .extracting(WaybillImportFile.Row::line).containsExactly(2, 4);
    }

    @Test
    @DisplayName("the extract keeps the heading and only the lines asked for, each where the parse finds it again")
    void extract() {
        byte[] file = withBom("Mã chuyến,Biển số\r\nLD-1,51C-1\r\nLD-2,\"51C,2\"\r\nLD-3,51C-3\r\n");

        byte[] extract = WaybillImportFile.extract(file, java.util.Set.of(3));

        assertThat(new String(extract, StandardCharsets.UTF_8)).startsWith("\uFEFFMã chuyến,Biển số\r\n")
                .doesNotContain("LD-1").doesNotContain("LD-3");
        assertThat(WaybillImportFile.parse(extract)).singleElement()
                .satisfies(r -> assertThat(r.vehiclePlate()).isEqualTo("51C,2"));
    }

    @Test
    @DisplayName("quoted cells keep the delimiter, doubled quotes and line breaks")
    void quoting() {
        List<WaybillImportFile.Row> rows = WaybillImportFile.parse(utf8("h1,h2,h3,h4\n"
                + "\"LD-1\",\"51C \"\"X\"\"\",\"Nguyễn\nVăn\",\"09,00\"\n"));

        assertThat(rows).singleElement().satisfies(r -> {
            assertThat(r.vehiclePlate()).isEqualTo("51C \"X\"");
            assertThat(r.driverName()).isEqualTo("Nguyễn\nVăn");
            assertThat(r.driverPhone()).isEqualTo("09,00");
        });
    }

    @Test
    @DisplayName("not UTF-8, a NUL, empty, no data line, a quote left open, over 1,000 lines, 10,000 lines of any kind or "
            + "1 MB: refused whole")
    void malformed() {
        assertThatThrownBy(() -> WaybillImportFile.parse(utf8("h1,h2\nLD-1,WB\u00001\n")))
                .isInstanceOf(ImportCsv.Malformed.class).hasMessageContaining("NUL");
        assertThatThrownBy(() -> WaybillImportFile.parse(utf8("h1,h2\nLD-1,WB-1\n" + "\n".repeat(20_000))))
                .isInstanceOf(ImportCsv.Malformed.class).hasMessageContaining("10000");
        assertThatThrownBy(() -> WaybillImportFile.parse(new byte[] {'a', ',', (byte) 0xC3, (byte) 0x28, '\n'}))
                .isInstanceOf(ImportCsv.Malformed.class).hasMessageContaining("UTF-8");
        assertThatThrownBy(() -> WaybillImportFile.parse(new byte[0])).isInstanceOf(ImportCsv.Malformed.class);
        assertThatThrownBy(() -> WaybillImportFile.parse(utf8("only,a,heading\n\n")))
                .isInstanceOf(ImportCsv.Malformed.class).hasMessageContaining("no line");
        assertThatThrownBy(() -> WaybillImportFile.parse(utf8("h\n\"LD-1,WB-1\n")))
                .isInstanceOf(ImportCsv.Malformed.class).hasMessageContaining("quote");
        StringBuilder many = new StringBuilder("h1,h2\n");
        for (int i = 0; i <= WaybillImportFile.MAX_ROWS; i++) {
            many.append("LD-").append(i).append(",WB-").append(i).append('\n');
        }
        assertThatThrownBy(() -> WaybillImportFile.parse(utf8(many.toString())))
                .isInstanceOf(ImportCsv.Malformed.class).hasMessageContaining("1000");
        assertThatThrownBy(() -> WaybillImportFile.parse(new byte[WaybillImportFile.MAX_BYTES + 1]))
                .isInstanceOf(ImportCsv.Malformed.class);
    }
}

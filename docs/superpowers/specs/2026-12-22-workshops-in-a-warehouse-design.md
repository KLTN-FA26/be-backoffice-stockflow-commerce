# Xưởng trong kho — bản thiết kế

Ngày 2026-12-22, viết trên nhánh `claude/great-dirac-cnf9wm` tại `1fb55ee4` (đã bỏ đơn vị sản xuất, đã có bàn giao; chưa vào
`develop`). Trạng thái: **chờ duyệt**. Thay §5.1, §5.2, một phần §5.3–§5.7 và §12 của
`2026-12-22-warehouse-prints-and-handover-design.md`; phần còn lại của bản đó, gồm bàn giao (§7), giữ nguyên.

Ký hiệu: **[Bạn chốt]** là điều đã chốt trong trao đổi. **[Đề xuất]** là lựa chọn của người viết; duyệt tài liệu là duyệt luôn.

## 1. Mục đích

Hàng được in ở xưởng, và xưởng nằm trong kho thành phẩm. Hệ thống phải nói được: kho nào có những xưởng nào, mỗi xưởng in được gì,
và lô hàng này do xưởng nào in. Hiện nay chỉ biết kho nào in.

- **[Bạn chốt]** Có lại "xưởng", gắn với kho. Một kho có thể có **nhiều** xưởng để mở rộng về sau.
- **[Bạn chốt]** Dữ liệu mẫu chỉ có **một** xưởng cho mỗi kho.
- **[Bạn chốt]** Ưu tiên đúng đắn hơn ít thay đổi.
- **[Đã chốt trước, giữ nguyên]** Điều phối chọn một kho cho đơn, kho đó in phần thiếu và xuất hàng. Không chuyển hàng giữa kho.
  Điều phối ghi bàn giao thay xưởng, xưởng không có tài khoản. Không gửi email hay link ra ngoài.

**Xưởng không phải đơn vị sản xuất cũ.** Xưởng là bộ phận nội bộ: luôn thuộc đúng một kho, không có địa chỉ, kênh gửi hay email.

## 2. Mục tiêu và ngoài phạm vi

**Mục tiêu**
1. Mỗi đơn sản xuất ghi rõ một xưởng, và xưởng đó luôn thuộc kho của đơn.
2. Một lô cần hai cách in ở hai xưởng thì chia được thành hai đơn sản xuất trong cùng kho.
3. Kho chỉ có một xưởng thì điều phối **không phải làm thêm bước nào** so với hiện nay.
4. Tra được xưởng đã in một lô hàng, kể cả khi xưởng đã đổi tên hoặc ngừng.

**Ngoài phạm vi:** máy, ca, tổ, công suất xưởng; tài khoản cho xưởng; giá vốn theo xưởng; tự chia đơn theo tải của xưởng; sơ đồ vị trí
xưởng trên bản đồ kho.

**Không được để xảy ra**
- Đơn sản xuất ghi xưởng của kho này nhưng nhập hàng vào kho khác.
- Hai xưởng cùng nhận trọn phần thiếu của một lô, thành in gấp đôi.
- Đổi tên hay ngừng xưởng làm sai hồ sơ đơn đã gửi.

## 3. Các cách đã cân nhắc

| Cách | Vì sao |
|---|---|
| A. Thêm tên xưởng vào bản khai in của kho | Ít sửa nhất, nhưng xưởng không phải một đối tượng; không ghi được xưởng nào đã in |
| B. Xưởng có hồ sơ riêng, mỗi kho một xưởng | Đúng cho hôm nay, nhưng mở rộng phải sửa lại cách chia việc |
| **C. Xưởng có hồ sơ riêng, mỗi kho nhiều xưởng — [Bạn chốt]** | Mở rộng chỉ là thêm một dòng dữ liệu |

Không đảo ngược các commit cũ: đảo ngược sẽ đưa đơn vị sản xuất bên ngoài, email và link công khai trở lại.

## 4. Dữ liệu (module `order`)

**`ordering.workshop`** thay `warehouse_print_profile`:

| Cột | Ghi chú |
|---|---|
| `id` | UUIDv7 |
| `warehouse_id` | khoá ngoại tới `warehouse.warehouse`; **không bao giờ đổi** sau khi tạo |
| `code` | duy nhất toàn hệ thống, không phân biệt hoa thường; không đổi sau khi tạo |
| `name` | duy nhất trong một kho, không phân biệt hoa thường |
| `manager_name`, `manager_phone` | chữ tự do, không bắt buộc |
| `standard_lead_days` | 1–365, mặc định 14 |
| `status` | `ACTIVE` / `INACTIVE` |
| `version`, cột kiểm toán | như mọi bảng |

**`ordering.workshop_print_method`** thay `warehouse_print_method`: xưởng, cách in, MOQ và số ngày riêng (chỉ để xem). Xưởng chưa khai
gì thì không in được gì.

**`ordering.production_order`** thêm:
- `workshop_id`, bắt buộc. Khoá ngoại **kép** `(workshop_id, receiving_warehouse_id)` tới `workshop (id, warehouse_id)`: database tự
  bảo đảm xưởng luôn thuộc kho nhận hàng.
- `workshop_name`: tên xưởng chép lại lúc gửi, có đúng khi đơn đã từng được gửi (`sent_at`), không đổi nữa. Hồ sơ đã gửi đọc cột này.

Tạo nhầm kho thì ngừng xưởng đó và tạo xưởng khác. Không có xoá xưởng.

## 5. Quy tắc

### 5.1 Kho in được gì
Một dòng in được ở kho khi **ít nhất một xưởng đang hoạt động** của kho khai cách in của dòng đó. Kho in được cả đơn khi mọi dòng đều
vậy; mỗi dòng có thể ở một xưởng khác nhau. Dòng của mẫu cũ không ghi cách in thì xưởng đang hoạt động nào cũng in được.

Các chỗ đang hỏi "kho in được không" (kiểm khả thi, chọn kho, dữ kiện giá vốn) giữ nguyên, chỉ đổi cách tính. Trong SQL chỉ
viết lại `ordering.warehouse_prints(warehouse, method)`. Đơn trộn hai cách in vì vậy dễ nhận hơn: hai xưởng khác nhau trong một kho là đủ.

**[Đề xuất]** Mẫu cũ không ghi cách in vẫn cần kho có xưởng đang hoạt động, vì phải có xưởng nhận đơn sản xuất.

### 5.2 Chia việc cho xưởng
- Lập đơn sản xuất cho một lô nhận thêm `workshopId`. Đơn lấy các dòng **còn thiếu mà xưởng đó in được**.
- Các dòng còn lại vẫn là "thiếu". Lập đơn thứ hai cho xưởng khác sẽ lấy tiếp phần đó. Phép tính thiếu hiện nay đã trừ
  những gì đơn sản xuất khác đang làm, và mọi lần lập đều khoá đơn hàng, nên không in gấp đôi.
- **Chọn dòng và số thùng:** yêu cầu lập nhận thêm `lines` (dòng, số thùng) không bắt buộc. Có `lines` thì đơn chỉ lấy đúng các dòng đó,
  không vượt phần thiếu và xưởng phải in được. Cần có vì hai xưởng có thể cùng in được một dòng: không chọn dòng thì xưởng nào
  lập trước sẽ lấy hết. Cách này cũng dùng để chia một dòng cho hai xưởng.
- **Bỏ trống `workshopId`:** hệ thống lấy xưởng **đề xuất** nếu một xưởng làm được mọi dòng đang thiếu. Nếu phải chia thì trả 409
  `WORKSHOP_CHOICE_REQUIRED`, kèm cách chia đề xuất (xưởng, dòng, số thùng) để gửi lại từng phần. Kho một xưởng luôn rơi vào trường
  hợp đầu. Có dòng không xưởng nào in được thì vẫn là `WAREHOUSE_CANNOT_PRINT` như hiện nay.
- Xưởng được chọn không in được dòng thiếu nào: 409 `WORKSHOP_CANNOT_PRINT`.

**Cách đề xuất [Đề xuất]**, một hàm thuần dùng chung cho mọi chỗ:
1. Có xưởng làm được mọi dòng thì giao trọn cho một xưởng. Nhiều xưởng làm được thì ưu tiên xưởng vừa in gần đây nhất (ngày bắt đầu in) một SKU trong số đó, rồi
   số ngày chuẩn ngắn hơn, rồi theo mã.
2. Không có thì chia từng dòng theo cùng thứ tự ưu tiên đó.

### 5.3 Sửa, gửi và đổi xưởng
- Đơn nháp đổi được xưởng khi sửa. Xưởng mới phải đang hoạt động, cùng kho, và in được **mọi dòng** của đơn đó.
- Lúc gửi kiểm lại: kho đang hoạt động, xưởng đang hoạt động và in được mọi dòng. Nói hai nơi: Java và
  `tg_production_order_printable`. Phiếu lệnh PDF ghi tên xưởng và người phụ trách.
- Sau khi gửi không đổi xưởng. Xưởng hỏng máy trước khi in thì huỷ đơn rồi lập lại; đang in dở thì đóng đơn, phần còn thiếu lập cho
  xưởng khác. Hai thao tác này đã có, trừ đơn làm bù (§5.5).

### 5.4 Đổi kho của đơn
Chỉ đổi được khi chưa giữ hàng và chưa gửi đơn sản xuất nào (như hiện nay). Các đơn **nháp** đi theo sang kho mới:
- có một xưởng ở kho mới in được mọi dòng của đơn nháp: chuyển sang xưởng đó, theo thứ tự ưu tiên ở §5.2;
- không có: **huỷ đơn nháp** với lý do rõ ràng, điều phối lập lại theo cách chia mới. Nháp chỉ là bản tính, lập lại không mất gì. Đơn
  thay thế bị huỷ thì trả lại phần thùng hỏng cho lần lập sau, như mọi đơn thay thế bị huỷ.

Đơn làm bù không gặp trường hợp này: khi có giao thiếu thì hàng đã rời kho, trạng thái đơn không cho đổi kho nữa.

### 5.5 Đơn sản xuất hệ thống tự lập và đơn thay thế
- **Làm bù giao thiếu** (`MAKE_UP`): hệ thống chia theo đề xuất, mỗi xưởng một đơn. Dòng nào không xưởng nào in được thì để lại, các
  dòng khác vẫn lập.
  - **Không in gấp đôi nhờ số thùng, không nhờ "mỗi thẻ một đơn".** Bỏ chỉ mục duy nhất theo thẻ. Phần được lập là số thùng thẻ thiếu,
    trừ phần đã giữ được và phần các đơn làm bù khác của thẻ còn mang về, theo đúng cách tính thiếu của lô. Trigger số thùng cộng mọi đơn
    của thẻ: đơn đang mở tính đủ số đặt, đơn đã đóng chỉ tính số **đã nhập**, đơn đã huỷ không tính; tổng không vượt số thiếu.
    Sửa và gửi đơn dùng cùng giới hạn đó.
  - **Thêm đường lập lại bằng tay:** `POST /api/v1/production-orders/make-ups` (thẻ, `workshopId` và `lines` không bắt buộc). Hiện nay đơn
    làm bù bị huỷ hoặc đóng dở thì không có cách nào lập lại; có nhiều xưởng thì chuyện này dễ gặp hơn nên phải sửa cùng lúc.
- **Thay thùng hỏng** (`REPLACEMENT`): nhận `workshopId`; bỏ trống thì ưu tiên xưởng đã in đơn gốc nếu còn in được, rồi mới theo §5.2.
  Một đơn thay thế thuộc một xưởng; xưởng không in hết các thùng đã chọn thì từ chối, điều phối tách phần hỏng ra hai lần lập.

### 5.6 Ngừng xưởng
- Xưởng ngừng thì không nhận đơn sản xuất mới và không gửi được đơn nháp. Đơn **đã gửi** vẫn làm và bàn giao tới xong.
- Không chặn việc ngừng, kể cả xưởng cuối cùng của kho. Kết quả trả về số đơn nháp và số đơn đã gửi còn mở, để điều phối xử lý. Kho vẫn
  nhập và xuất hàng.
- Bỏ khai một cách in có cùng hệ quả cho riêng cách in đó.

### 5.7 Khuôn in: kho giữ, như hiện nay
Một SKU có tối đa một bộ khuôn đang dùng ở mỗi kho, và các xưởng trong kho dùng chung. Chuyển khuôn giữa hai xưởng cùng kho không ghi vào hệ
thống. Hệ quả: một SKU cần khuôn thì không in cùng lúc ở hai xưởng được; điều phối tự sắp, hệ thống không chặn.

### 5.8 Cảnh báo trễ
Cảnh báo "cần lập đơn sản xuất" tính theo xưởng: với mỗi dòng còn thiếu lấy xưởng in được có số ngày chuẩn **ngắn nhất**, rồi lấy
dòng **lâu nhất**. Đơn chưa chọn kho, hoặc kho không còn xưởng nào in được, thì dùng số mặc định trong cấu hình. Tính riêng từng lô.

## 6. API và quyền

| API | Ý nghĩa |
|---|---|
| `GET /api/v1/workshops?warehouseId=&status=` | danh sách |
| `GET /api/v1/workshops/{id}` | chi tiết |
| `POST /api/v1/workshops` | tạo |
| `PUT /api/v1/workshops/{id}` | sửa tên, người phụ trách, cách in, số ngày |
| `POST /api/v1/workshops/{id}/deactivation`, `/activation` | ngừng, mở lại |
| `GET /api/v1/production-orders/workshop-options?salesOrderId=&batchSeq=` | xưởng của kho, dòng thiếu mỗi xưởng in được, cách chia đề xuất |
| `POST /api/v1/production-orders/make-ups` | lập phần làm bù còn thiếu của một thẻ giao thiếu (§5.5) |

- `/warehouse-print-profiles` và quyền `warehouse-print-profiles:*` bị bỏ. Quyền mới `workshops:READ` giữ đúng các vai trò đang đọc;
  `workshops:CREATE` và `workshops:UPDATE` cho Điều phối và Admin. Tăng `app_role.version` trong cùng migration.
- Lập, sửa và lập thay thế đơn sản xuất nhận `workshopId` không bắt buộc; lập đơn nhận thêm `lines` không bắt buộc.
- Đơn sản xuất, lịch, hàng đợi mẫu in và phiếu nhập trả thêm `workshopId`, `workshopCode`, `workshopName`. Danh sách đơn sản xuất và lịch lọc được theo xưởng.
- Truy vết lô hàng (lot trace) hiện xưởng đã in. Màn này thuộc `inventory`, không được phụ thuộc `order`, nên cần một interface mới ở
  `inventory :: spi` do `order` hiện thực, như cách phiếu hàng trả đang làm.
- Màn cách in: số kho in được một cách in vẫn đếm theo **kho**, không theo xưởng.
- Màn chọn kho: mỗi kho thêm danh sách xưởng đang hoạt động. Các trường `unprintableLines`, `printsEveryLine`, `plateSkus` giữ nguyên tên.
- Mã lỗi mới: `WORKSHOP_NOT_FOUND` (404), `WORKSHOP_CODE_TAKEN`, `WORKSHOP_NAME_TAKEN`, `WORKSHOP_INACTIVE`, `WORKSHOP_CANNOT_PRINT`,
  `WORKSHOP_CHOICE_REQUIRED` (409).

```
Lập đơn sản xuất — Lô 1, kho HCM
  Xưởng in lụa    in được: C-1001 (40 thùng), C-1002 (20 thùng)     [Lập đơn]
  Xưởng offset    in được: C-2001 (30 thùng)                        [Lập đơn]
```
Kho một xưởng: màn này không cần hiện, bấm "Lập đơn sản xuất" là xong như trước.

## 7. Khoá và đồng thời

Thứ tự khoá không đổi: đơn hàng → đơn sản xuất → khuôn hoặc sức chứa kho → SKU. Đọc xưởng không khoá: ngừng xưởng đúng lúc đơn đang gửi thì
đơn coi như gửi ngay trước đó, và đơn đã gửi vẫn được làm tiếp. Sửa xưởng dùng `version`.

## 8. Migration và dữ liệu mẫu

- **Sửa thẳng `V20270422000400`**, không thêm migration nối tiếp: file chưa vào `develop`, chưa database chung nào chạy. Bảng
  `warehouse_print_*` vì vậy không bao giờ tồn tại trên `develop`. Ai đã chạy nhánh này ở máy mình thì phải dựng lại database.
- Migration tạo cho mỗi kho đang có **một** xưởng, khai mọi cách in đang dùng (như bản khai của kho hiện nay). Mã `XI-<mã kho>`, tên
  "Xưởng in <tên kho>", chưa có người phụ trách.
- Chỉ mục `ux_production_order_make_up_live` và trigger số thùng làm bù (`V20270401001200`, đã vào `develop`) được thay trong
  `V20270422000400`, không sửa file cũ.
- Mọi đơn sản xuất cũ nhận xưởng duy nhất của kho nó, kể cả đơn trước đây ở hai đơn vị sản xuất khác nhau.
- Dữ liệu demo và `gen_seed_test_data.py`: một xưởng mỗi kho. Test tự tạo xưởng thứ hai khi cần.
- `tools/db/qa`: xưởng khác kho, xưởng ngừng, xưởng không in được, đổi kho của xưởng, đổi tên chép sau khi gửi, hai đơn làm bù vượt số thiếu.
- `schema.dbml` sinh lại.
- `tools/db/seed/showcase.sql` đã hỏng từ trước nhánh này và **không nằm trong việc này**.

## 9. Kiểm thử

- Domain: hàm đề xuất chia việc (một xưởng, hai xưởng, dòng không ai in được, dòng không có cách in, xưởng ngừng).
- Tích hợp: kho một xưởng lập đơn không gửi `workshopId`; kho hai xưởng chia lô trộn hai cách in rồi bàn giao và nhập đủ từ cả hai đơn;
  hai lần lập cùng lúc không vượt phần thiếu; hai xưởng cùng in được một dòng mà giao đúng xưởng đã chọn; đổi kho làm nháp chuyển xưởng hoặc bị huỷ; ngừng xưởng giữa chừng; làm bù chia hai xưởng, huỷ một
  đơn hoặc đóng dở rồi lập lại phần còn thiếu;
  đổi tên xưởng không đổi đơn đã gửi.
- `WarehousePrintsMigrationUpgradeTest`, `RepositorySqlQaTest`, `SeedTestDataLoadTest`, `PermissionMatrixTest`, `MessageBundleTest`,
  `ModularityTest`, `ArchitectureTest`, và các nhóm đơn sản xuất, chọn kho, bàn giao, yêu cầu báo giá đã chạy ở lần trước.

## 10. Hệ quả nên biết

- Một lô có thể có nhiều đơn sản xuất cùng lúc, mỗi đơn có mẫu in, ngày hẹn và bàn giao riêng. Lô chỉ đủ hàng khi mọi đơn đều nhập xong.
- Mẫu in của SKU mới vẫn chỉ bắt buộc ở lần in đầu tiên trong hệ thống, không phải lần đầu ở từng xưởng (như hiện nay).
- Frontend: màn "kho khai cách in" thành màn Xưởng; màn lập đơn sản xuất thêm bước chọn xưởng khi kho có nhiều xưởng.
- ADR-0023 mục 1–3, `CLAUDE.md` và chú thích trong code sửa cùng lúc với code. kltn-docs 03, 14, 17 cần cập nhật; phiên này không có repo đó.

## 11. Để người làm tự quyết

Tên class, cách chia commit, câu chữ thông báo và lỗi, vị trí xưởng trong câu trả lời của trợ lý AI.

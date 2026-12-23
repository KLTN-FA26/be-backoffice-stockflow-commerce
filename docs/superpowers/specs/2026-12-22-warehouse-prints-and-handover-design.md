# Kho tự in: bỏ đơn vị sản xuất, và bàn giao thành phẩm — bản thiết kế

Ngày 2026-12-22, viết trên `develop` tại `3dc271b2`. Trạng thái: **đã duyệt trong trao đổi
ngày 22/12**. **[Bạn chốt]** Không có khái niệm "xưởng" riêng: chỉ còn kho, và kho khai mình in được phương pháp nào. Việc bỏ đơn vị
sản xuất làm trước, bàn giao làm sau (§10). Thiết kế này thay quyết định 20/12 (§2).

**Được thay một phần cùng ngày.** Quyết định "không có xưởng" đã đổi: mỗi kho có một hay nhiều xưởng, xưởng khai cách in và giữ
khuôn. Mọi chỗ dưới đây nói kho khai cách in, kho giữ khuôn hay `warehouse_print_profile` thì đọc theo
[thiết kế xưởng trong kho](2026-12-22-workshops-in-a-warehouse-design.md). Phần bàn giao và tiến độ (§7) giữ nguyên.

Ký hiệu: **[Bạn chốt]** là điều đã chốt trong trao đổi. **[Đề xuất]** là lựa chọn của người viết, chưa được chốt riêng;
duyệt tài liệu này là duyệt luôn các mục đó.

## 1. Mục đích

Hàng được in ngay tại kho thành phẩm, nên quản lý "đơn vị sản xuất" như một đối tác bên ngoài là thừa và sai thực tế.
Đồng thời hệ thống phải trả lời được: lệnh sản xuất này đã làm xong bao nhiêu, đã nhập kho bao nhiêu, còn bao nhiêu.

- **[Bạn chốt]** Bỏ đơn vị sản xuất, không thay bằng "xưởng". Kho là nơi in.
- **[Bạn chốt]** Điều phối sản xuất chọn một kho cho đơn. Kho đó vừa in phần còn thiếu vừa xuất hàng. Sales không chọn kho.
- **[Bạn chốt]** Không làm chuyển hàng giữa các kho.
- **[Bạn chốt]** Lệnh sản xuất có tiến độ; tạo được lệnh nhập kho cho các thùng đã làm xong. Điều phối ghi bàn giao thay
  người in; người in không có tài khoản.

## 2. Hiện trạng trên `develop`

**Đã xong, không làm lại:** quyền chọn kho đã chuyển từ Sales sang Điều phối (`V20270421003000`), nhắc việc chọn kho cũng đã
gửi cho Điều phối (`SalesFollowUpService`).

**Đơn vị sản xuất (`ordering.producer`) hiện đang giữ:**

| Dữ liệu | Ai dùng | Sau thay đổi |
|---|---|---|
| Phương pháp in làm được | lập lệnh, kiểm khả thi yêu cầu báo giá | chuyển sang kho |
| MOQ và số ngày riêng từng phương pháp | chỉ hiển thị, không bao giờ chặn | chuyển sang kho, vẫn chỉ hiển thị |
| Số ngày sản xuất chuẩn | cảnh báo PO_NEEDED | chuyển sang kho |
| Nơi giữ bộ khuôn (`plate_set.holder_producer_id`) | chọn khuôn, chuyển khuôn, làm lại khuôn | kho giữ khuôn |
| Địa chỉ, toạ độ | dữ kiện tính giá vốn của Kế toán | bỏ, dùng địa chỉ kho |
| Kênh EMAIL/PDF, email, người liên hệ | gửi lệnh ra ngoài | bỏ |
| Trạng thái ACTIVE/INACTIVE | chặn lập lệnh | bỏ, dùng trạng thái của kho |

**Lệnh sản xuất** đã có vòng đời `DRAFT → SENT → ACCEPTED → (SAMPLE_PENDING) → IN_PRODUCTION → PARTIALLY_RECEIVED → RECEIVED`,
hoặc `CANCELLED` / `CLOSED`. Mỗi dòng có `cartons` (đặt) và `receivedCartons` (đã nhập). Một lệnh nhập được nhiều lần. Thiếu:
con số "đã in xong, kho chưa nhận", và chứng từ bàn giao.

**Xung đột phải biết trước khi duyệt.** Quyết định 20/12 (ADR-0022 mục 5) nói Điều phối chọn **đơn vị sản xuất cho từng lệnh**
một cách tự do. Thiết kế này thay thế câu đó. ADR-0010 ("in ở đơn vị bên ngoài") và ADR-0020 mục 9 cũng bị thay thế một phần.

## 3. Mục tiêu và ngoài phạm vi

**Mục tiêu**
1. Không còn khái niệm đơn vị sản xuất trong database, API, thông báo và trợ lý AI.
2. Kho của đơn phải in được mọi dòng của đơn; chọn sai bị từ chối ngay lúc chọn kho.
3. Mỗi dòng lệnh cho biết: đặt, chờ kho nhận, đã nhập, còn phải làm.
4. Phiếu nhập hàng sản xuất bắt đầu từ một lần bàn giao; số kho đếm là số chính thức.

**Ngoài phạm vi:** chuyển kho; mỗi lô giao một kho riêng; công suất máy, ca, tổ; báo sản lượng theo ngày; tài khoản cho người in;
QC tại kho; giá vốn sản xuất nội bộ. Tồn kho, lấy hàng, xếp xe, thanh toán, hoá đơn và trả hàng không đổi.

**Không được để xảy ra**
- Hai nguồn cho cùng một con số "đã nhập". Số đã nhập chỉ do xác nhận phiếu nhập ghi.
- Số bàn giao làm tăng tồn kho, giữ hàng hay đổi trạng thái đơn. Bàn giao chỉ là lời khai.
- Đơn được xác nhận khả thi nhưng không kho nào in được trọn vẹn.

## 4. Các cách làm đã cân nhắc

**Nơi in**
- **A. Khả năng in là thông tin của kho — đã chọn.** Lệnh sản xuất không cần thêm cột nào vì đã có `receiving_warehouse_id`. Không
  thể có lệnh mà nơi in và kho nhận lệch nhau.
- B. Giữ bảng `producer`, thêm `warehouse_id`. Ít sửa nhất, nhưng khái niệm cũ còn nguyên và vẫn có hai cột có thể lệch nhau.
- C. Đưa phương pháp in vào module `warehouse`. Khi đó `warehouse` phải biết `product` và quy tắc in của `order`; ranh giới
  module xấu đi mà không được gì.

**Tiến độ**
- A. Chỉ tính theo số đã nhập (như hiện nay). Không thấy hàng làm xong đang chờ.
- **B. Bàn giao tạo phiếu nhập nháp — [Bạn chốt].** Đúng chứng từ thực tế: phiếu đề nghị nhập kho, rồi phiếu nhập kho.
- C. Báo sản lượng theo ngày hoặc ca. Số không ai kiểm được, tốn công hơn nhiều.

## 5. Kho in được gì (module `order`)

### 5.1 Dữ liệu
- `ordering.warehouse_print_profile`: `warehouse_id` (khoá chính, khoá ngoại tới `warehouse.warehouse`), `standard_lead_days` 1–365
  mặc định 14, `version`, cột kiểm toán.
- `ordering.warehouse_print_method`: `warehouse_id`, `print_method_id`, `min_order_quantity`, `lead_time_days`; giữ nguyên các
  CHECK của `producer_print_method`.
- Dữ liệu nằm ở `order` chỉ vì ranh giới module; với người dùng đây là thông tin của kho.
- **[Bạn chốt]** Kho chỉ in được những phương pháp đã khai. Chưa khai gì, kể cả kho mới, nghĩa là **chưa in được
  gì**. Đây là đổi quy tắc: hiện nay không khai nghĩa là làm được tất cả, nên kho mới tạo sẽ lọt qua mọi kiểm tra. Kho tạm
  ngừng in thì bỏ khai phương pháp, không cần thêm cờ trạng thái. Dòng của mẫu cũ không ghi phương pháp in thì kho nào cũng in được,
  như hiện nay.
- Tạo kho mới không phải đồng bộ gì sang `order`: dòng cấu hình được ghi khi Điều phối khai lần đầu.
- Bỏ `ordering.producer`, `ordering.producer_print_method`, `production_order.producer_id`.

### 5.2 API và quyền
- `GET /api/v1/warehouse-print-profiles`, `GET` và `PUT /api/v1/warehouse-print-profiles/{warehouseId}` thay `/api/v1/producers`. Không có tạo, không có xoá:
  danh sách chính là các kho.
- `sales-producers:*` thành `warehouse-print-profiles:READ` và `:UPDATE`, giữ nguyên các vai trò đang có quyền READ và UPDATE tương
  ứng. `sales-producers:CREATE` bỏ. Mỗi vai trò đổi quyền phải tăng `app_role.version` trong cùng migration.
- `address-suggestions:READ` của Điều phối, được cấp chỉ để nhập địa chỉ đơn vị (`V20270421009500`), được thu hồi nếu vai trò
  đó không có quyền nào khác cần tới.
- `production-dispatch:READ` **giữ lại** cho phiếu lệnh và hồ sơ in. Chỉ bỏ phần che tên đơn vị.

### 5.3 Chọn kho cho đơn
- `ShippingWarehouseService.options` thêm cho mỗi kho: các dòng mà kho đó không in được, và các SKU có khuôn đang giữ ở kho
  đó. Kho không in được mọi dòng xếp cuối và không chọn được.
- **[Bạn chốt]** `choose` từ chối (409 `WAREHOUSE_CANNOT_PRINT`, nêu từng SKU và phương pháp) khi kho đó không in được **bất kỳ
  dòng nào** của đơn, kể cả dòng đang đủ hàng sẵn. Thùng giữ sẵn có thể hỏng hoặc thiếu và phải in bù; khi đó kho đã khoá và không
  còn nơi nào khác để in.
- Kiểm này chạy trước khi giữ hàng.
- Đổi kho kéo theo các lệnh chưa gửi (`ProductionOrder.receiveAt`), nay là đổi cả nơi in. Vì vậy phải chọn lại bộ khuôn cho từng dòng
  của chúng, như khi đổi đơn vị hiện nay. Việc này làm **trước** khi giữ hàng để đúng thứ tự khoá: đơn → lệnh sản xuất → khuôn → SKU.
- Chọn kho tự động từ báo giá cũ (`QuotedShippingWarehouse`) gặp từ chối này thì để Điều phối chọn tay, như mọi từ chối khác.

### 5.4 Lập và gửi lệnh
- Bỏ `producerId` khỏi yêu cầu lập, sửa, lập thay thế và bộ lọc danh sách. Nơi in luôn là `receiving_warehouse_id`.
- Trước đây một lô có hai phương pháp in thì tách ra hai đơn vị. Nay **một lệnh lấy trọn phần thiếu của lô**; kho không in được
  một dòng thì từ chối cả lệnh. Kiểm lại khi gửi, vì kho có thể vừa đổi phương pháp in.
- Lệnh làm bù (`drawUpMakeUp`) không cần suy ra đơn vị từ lệnh trước nữa.
- "Gửi" vẫn khoá kho, kiểm file in, vẽ phiếu lệnh PDF, cảnh báo sức chứa và báo Sales Manager. Chỉ không gửi gì ra ngoài. Phiếu
  in tên và địa chỉ kho thay cho thông tin đơn vị.
- **[Đề xuất]** Giữ bước ACCEPTED: Điều phối ghi ngày hẹn in xong. Quy tắc mẫu in và cảnh báo trễ đều dựa vào bước này.

### 5.5 Kiểm khả thi yêu cầu báo giá
- **[Bạn chốt]** Hiện nay: mỗi dòng có ít nhất một đơn vị in được. Nay: có **ít nhất một kho đang hoạt động in được mọi dòng** của yêu cầu, vì cả
  đơn sẽ in ở một kho. Nói ở hai nơi như hiện nay: `PricingRequest.confirmFeasibility` và `tg_pricing_request_producible`.
- Không đạt thì `PRICING_REQUEST_NO_WAREHOUSE` (thay `PRICING_REQUEST_NO_PRODUCER`); Điều phối trả về Sales để tách yêu cầu.
- Dữ kiện giá vốn của Kế toán: thay danh sách đơn vị bằng danh sách kho đang hoạt động, mỗi kho ghi in được dòng nào. Cước vẫn là
  quãng từ kho tới khách; không còn chặng từ nơi in về kho.

### 5.6 Khuôn in
- `holder_producer_id` thành `holder_warehouse_id`; `holder_before` và `holder_after` cũng vậy. Quy tắc giữ nguyên: một SKU không có
  hai bộ khuôn đang dùng ở cùng một kho, chuyển khuôn sang kho khác, hoặc làm khuôn mới ở kho khác do công ty chịu.
- "Chuyển khuôn" là chuyển bộ khuôn, không phải chuyển hàng. Không mâu thuẫn với quyết định không chuyển kho.
- **[Đề xuất]** Giữ giá trị lưu `REMAKE_PRODUCER` và `NEW_AT_PRODUCER`, chỉ đổi nhãn thành "làm khuôn mới ở kho khác". Đổi giá trị
  phải viết lại nhiều trigger khuôn mà không thêm ý nghĩa nào.

### 5.7 Cảnh báo trễ
- PO_NEEDED dùng `standard_lead_days` của kho đã chọn. Đơn chưa có kho thì dùng số mặc định trong cấu hình. (Hiện nay số mặc
  định áp dụng khi đơn chưa có lệnh sản xuất nào.)
- Lý do `PRODUCER_OVERDUE` thành `PRINTING_OVERDUE`: quá ngày hẹn in xong.

## 6. Bỏ đường gửi ra ngoài — [Bạn chốt]

- Bỏ email lệnh, email báo dừng, email báo duyệt mẫu, gửi lại, và `GET /production-orders/{id}/dispatch`.
- Bỏ `ProductionOrderFileController`, `SignedLinks`, và các route mở công khai `/api/v1/production-order-files/**`. Đây là file thiết
  kế của khách, nên đóng lại cũng là một điểm cộng về an toàn. Trước khi xoá phải chắc rằng mọi file từng tải được qua link đều
  tải được khi đăng nhập (`/slip`, `/lines/{lineId}/dossier`); file nào thiếu thì bổ sung vào route có đăng nhập.
- Nhật ký gửi cũ trong `notification.delivery_log` giữ nguyên.
- Trợ lý AI: bỏ chức năng soạn tin nhắc đơn vị; danh sách việc cần theo dõi vẫn còn. Lời mô tả công cụ thôi nói "đơn vị bên ngoài".

## 7. Bàn giao thành phẩm

### 7.1 Luồng
```
Điều phối: "Bàn giao" trên lệnh        → phiếu nhập DRAFT, mang số thùng khai theo từng dòng; báo người của kho
Thủ kho:  đếm, dán LPN (như hiện nay)  → phiếu vẫn DRAFT
Thủ kho:  xác nhận                     → tồn kho tăng, lệnh PARTIALLY_RECEIVED hoặc RECEIVED
                                          đếm thiếu so với số khai: ghi chênh lệch, báo Điều phối
Thủ kho:  huỷ phiếu nháp               → số khai trở lại phần còn phải làm
```

### 7.2 Con số trên mỗi dòng lệnh (đơn vị: thùng)

| Số | Định nghĩa |
|---|---|
| Đặt | `cartons` |
| Chờ kho nhận | tổng số khai trên các phiếu còn DRAFT |
| Đã nhập | `receivedCartons` |
| Còn phải làm | đặt − chờ kho nhận − đã nhập, không nhỏ hơn 0 |

Ví dụ: đặt 100, bàn giao 40 thì được 100 / 40 / 0 / 60. Kho đếm 38 và xác nhận thì được 100 / 0 / 38 / 62: hai thùng thiếu quay lại
phần còn phải làm.

"Đã làm xong" hiển thị là chờ kho nhận cộng đã nhập. Tất cả đều tính khi đọc, không lưu thêm cột tổng.

### 7.3 Quy tắc
1. Bàn giao được khi lệnh nhận được hàng, theo đúng `ProductionOrder.receivable` hiện nay.
2. Mỗi dòng khai từ 1 thùng; không khai quá số "còn phải làm" (409 `HANDOVER_EXCEEDS_PRODUCTION_ORDER`, nêu mọi dòng vượt). Kiểm
   dưới khoá của lệnh để hai lần bàn giao cùng lúc không vượt.
3. Số khai không sửa được. Khai sai thì huỷ phiếu nháp rồi bàn giao lại.
4. **[Bạn chốt]** Kho đếm được ít hơn số khai, **không được nhiều hơn**, và không đếm dòng không có trong bàn giao (409
   `RECEIPT_EXCEEDS_HANDOVER`). Thùng dư thì Điều phối bàn giao thêm một phiếu. Nhờ vậy số khai luôn là giới hạn trên, và bốn con số
   ở §7.2 luôn khớp mà không cần biết kho đang đếm dở tới đâu. Nói lại quy tắc này bằng trigger.
5. Dòng khai mà kho không đếm được thùng nào: không có dòng đếm, chênh lệch là toàn bộ số khai. Kho không nhận được gì thì huỷ phiếu.
6. **[Đề xuất]** Cửa duy nhất để mở phiếu nhập hàng sản xuất là bàn giao. `POST /goods-receipts/production` của thủ kho được giữ
   tạm cho tới khi app kho chuyển sang luồng mới, rồi bỏ ở PR 4. Phiếu mở bằng đường cũ không có số khai: nó không hiện ở "chờ kho
   nhận", và chỉ vào "đã nhập" khi xác nhận. Trong thời gian này, giới hạn của mỗi bên phải trừ cả phiếu nháp của bên kia.
7. Thủ kho huỷ được mọi phiếu nháp (như nay). Điều phối rút được bàn giao khi kho chưa đếm dòng nào.
8. Lệnh còn phiếu nháp thì không huỷ hay đóng được (đã có).

### 7.4 Đặt ở đâu
- `procurement` được gọi `order`, không có chiều ngược lại. Vì vậy endpoint nằm ở `procurement`:
  `POST /api/v1/goods-receipts/production/handovers` và `POST /api/v1/goods-receipts/{id}/handover-withdrawal`, quyền mới
  `production-handovers:CREATE` cho Điều phối và Admin. Điều phối không được cấp quyền đếm hay xác nhận phiếu nhập, nên người khai và
  người nhận là hai người khác nhau (trừ Admin, có mọi quyền).
- Số khai lưu cạnh sổ phiếu mà `order` đã giữ: bảng mới `ordering.production_order_receipt_line` (phiếu, dòng lệnh, số thùng khai),
  chỉ thêm, không sửa. `ProductionOrderReceiving.openReceipt` nhận thêm số khai. Nhờ vậy `order` tự tính được tiến độ, còn
  `procurement` đọc số khai qua cùng interface để hiện trên phiếu.
- Thứ tự khoá không đổi: đơn → lệnh sản xuất → phiếu nhập → SKU → thùng.
- `goods_receipts.received_by` là người mở phiếu, nay là Điều phối. Người nhận hàng thật là `confirmed_by`. Màn hình và bản in phải
  dùng đúng cột.
- Màn tiến độ lô giao: `atProducer` thành `inPrinting`. Nghĩa giữ nguyên: đã gửi, chưa có phiếu nháp.

## 8. Migration và dữ liệu cũ

Mọi file mới, số phiên bản lớn hơn migration mới nhất đã merge; không sửa file cũ. Database chỉ có dữ liệu demo và được dựng lại khi
deploy (QD-1), nhưng migration vẫn phải chạy qua dữ liệu demo hiện có.

- Nơi giữ khuôn đổi từ đơn vị sang kho, đọc từ lịch sử khuôn (`plate_set_change`): kho nhận của lệnh sản xuất ghi ở lần MADE hoặc
  chuyển gần nhất. Không đọc từ dòng lệnh, vì khuôn demo không được dòng lệnh nào nhắc tới. Không tìm được thì lấy kho hoạt động
  đầu tiên theo mã.
- Mỗi kho đang có được khai sẵn mọi phương pháp in đang hoạt động, để đơn đang chạy không bị chặn sau khi đổi quy tắc ở §5.1.
- Dữ liệu demo có một SKU với hai bộ khuôn ở hai đơn vị (`V20270420002890`). Nếu cả hai rơi vào cùng một kho thì giữ bộ làm sau, bộ kia
  chuyển RETIRED kèm lý do, trước khi bật lại ràng buộc.
- Lệnh sản xuất nháp có kho không in được: để nguyên, lúc gửi sẽ bị từ chối.
- Phiếu nhập nháp đang mở lúc migrate không có số khai, xử lý như phiếu mở bằng đường cũ (§7.3 quy tắc 6).
- Mọi function SQL nhắc `producer` phải viết lại trong cùng file, vì Postgres không tự phát hiện. Ít nhất:
  `check_production_order`, `check_pricing_request_producible`, các trigger của `plate_set`.
- Migration demo mới: khai phương pháp in cho các kho demo, và một lệnh đang có bàn giao chờ kho nhận.
- `tools/db/qa`: đổi các file đang chèn `ordering.producer`; thêm kịch bản tấn công cho khả năng in của kho và bàn giao. `schema.dbml` sinh lại.

## 9. Ảnh hưởng tới frontend và app kho

PR 1 và PR 2 phá API, nên frontend phải phát hành cùng lúc; PR 3 chỉ thêm mới:
- Bỏ `producerId`, `producerName`, `producerCode` và thông tin liên hệ ở lệnh sản xuất, phiếu nhập, lịch, hàng đợi mẫu in; thay bằng
  tên kho.
- Bỏ màn Đơn vị sản xuất; phương pháp in và số ngày in khai trên màn của kho.
- Màn lập lệnh bỏ ô chọn đơn vị. Màn chọn kho hiện "không in được" và "đang giữ khuôn".
- Lệnh sản xuất thêm bốn con số ở §7.2 và nút Bàn giao.
- App kho: bỏ nút mở phiếu nhập từ lệnh; chọn từ danh sách phiếu đang chờ đếm, có cột số khai.

## 10. Chia PR

| PR | Nội dung | Phụ thuộc |
|---|---|---|
| 1 | Bỏ email, link công khai và chức năng soạn tin của trợ lý (§6) | không |
| 2 | Bỏ đơn vị sản xuất, kho khai cách in (§5, §8) | sau PR 1 |
| 3 | Bàn giao thành phẩm (§7) | không; làm sau PR 2 |
| 4 | Bỏ đường mở phiếu cũ của thủ kho (§7.3 quy tắc 6) | app kho đã chuyển |

PR 2 là phần lớn: "producer" có trong 198 file code và 92 file test, nhiều chỗ chỉ là chú thích. PR 2 phải gọn trong một lần merge, vì
giữa chừng hai khái niệm cùng tồn tại sẽ khó đúng.

## 11. Kiểm thử

- Domain: tính bốn con số, giới hạn bàn giao, kho in được mọi dòng của đơn, một kho in được mọi dòng.
- Tích hợp: bàn giao → đếm thiếu → xác nhận → bàn giao tiếp → RECEIVED; hai lần bàn giao đồng thời không vượt số đặt; huỷ phiếu trả lại
  số; chọn kho không in được thì không giữ hàng nào; đi trọn `QuoteToDeliveryHappyPathIntegrationTest`.
- `*MigrationUpgradeTest` cho PR 2: khuôn đổi nơi giữ, hai bộ khuôn trùng kho, đổi nơi giữ theo lịch sử khuôn.
- `ModularityTest`, `ArchitectureTest`, `PermissionMatrixTest`, `MessageBundleTest`, `RepositorySqlQaTest`.

## 12. Hệ quả nên biết

- **Đơn trộn hai phương pháp in** chỉ nhận được khi có một kho làm được cả hai. Trước đây tách cho hai đơn vị được.
- **Kho có sẵn hàng nhưng không in được một dòng của đơn** sẽ không chọn được. Hàng sẵn ở đó không dùng được cho đơn này.
- **Kho ngừng một phương pháp in giữa chừng**, khi đơn đã giữ hàng ở đó, thì phần cần in bị kẹt cho tới khi kho khai lại. Không
  còn đơn vị khác để chuyển sang.
- **Kho mới** phải được Điều phối khai phương pháp in trước khi nhận đơn.

## 13. Tài liệu phải cập nhật cùng code

- ADR mới "Kho tự in, không còn đơn vị sản xuất", ghi rõ phần nó thay của ADR-0010, ADR-0020 mục 9, ADR-0021 (nơi giữ khuôn) và ADR-0022 mục 5.
- `CLAUDE.md`: phần mở đầu, bảng module, "Production orders and receiving", "Print methods".
- kltn-docs: 17 §4.2–4.3, 03 §4.1 và BR-01, BR-02, 14 (kiểm khả thi), glossary. Tài liệu này được viết khi **chưa đọc được** kltn-docs, vì
  repo đó không có trong phiên làm việc; phải đối chiếu trước khi code.

## 14. Để người làm tự quyết

Tên class, cách chia bước nhỏ trong mỗi PR, câu chữ thông báo, đường dẫn endpoint chính xác, và việc đổi tên class kiểu
`ProducerPrintCapability`.

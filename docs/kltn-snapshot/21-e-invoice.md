# 21 — Hoá đơn điện tử (E-invoice)

> ✅ Đã chốt 2026-11-06: hệ thống **tự phát hành hoá đơn VAT điện tử** cho khách bằng cách **tích hợp API của nhà cung cấp hoá đơn điện tử** — thay quyết định ngày 2026-11-05 "hoá đơn điện tử xuất ở phần mềm hoá đơn ngoài hệ thống, hệ thống chỉ cung cấp số liệu" ([open-questions G6](../../open-questions/README.md)). Hoá đơn gom **theo lần giao thành công** (mỗi shipment `Delivered` một hoá đơn), không theo đợt thanh toán. **Kế toán bấm phát hành**; hệ thống không tự phát hành khi giao xong.
>
> **Nhà cung cấp dịch vụ hoá đơn điện tử** nằm **ngoài hệ thống**: ký số hoá đơn, nộp cơ quan thuế, cấp số hoá đơn. Hệ thống gọi API của nhà cung cấp và lưu kết quả.
>
> ✅ Chốt lại 2026-11-29 (thay ghi chú "backend chưa cấp quyền `einvoices` cho Sales Staff — hiện chỉ Sales Manager xem được" của 2026-11-14): **Nhân viên Sale xem hoá đơn của khách mình phụ trách, đang lo thay, hoặc khách chưa có người phụ trách** — danh sách, chi tiết, tải XML / PDF, gửi thẻ hoá đơn; không xem nhật ký gọi nhà cung cấp, không phát hành / điều chỉnh / thay thế (BR-13). **Kế toán chỉ đọc thông tin pháp lý** của khách: thiếu hay sai thì nhờ Sale bổ sung trên hồ sơ, rồi làm mới thông tin bên mua trên nháp ([18](../18-customer-information/README.md) BR-28). **Gửi lại email hoá đơn** có quyền riêng, Kế toán vẫn giữ (BR-14).
>
> ✅ Đã chốt 2026-12-01 (hàng hoàn không do lỗi hãng — [open-questions D58](../../open-questions/README.md)): hàng hoàn không do lỗi hãng được **giao lại trên chính đơn** bằng **shipment mới** (giao lại riêng, hoặc đi kèm chuyến của đợt sau); shipment hoàn về **không có hoá đơn** như cũ; shipment chở hàng hoàn `Delivered` thì có hoá đơn gốc riêng, mang thêm dòng **phí giao lại** (nếu > 0, có thuế GTGT) — BR-16. *(✅ 2026-12-01 theo backend)* Phí giao lại bị bỏ (chuyến thất lạc, hư hỏng, đơn đã chấm dứt, nguyên nhân không phải của khách, hoặc lần giao bị sửa thành thất bại không do khách) thì không lên hoá đơn; chuyến chở hàng hoàn lại hoàn về thì phí lên **hoá đơn hàng kế tiếp** của đơn, không còn lần giao nào thì **hoá đơn phần phí còn lại** — đúng một lần, thuế suất ngày lập hoá đơn. Chấm dứt thì phần chưa giao không có hoá đơn, phí huỷ không xuất hoá đơn (BR-12). *Trạng thái triển khai: backend đã làm (PR #540, #541 của repo backend, đã merge vào develop ngày 01/12/2026).*

## 1. Mục đích (Purpose)

Phát hành **hoá đơn giá trị gia tăng điện tử (VAT e-invoice)** cho khách sỉ khi hàng đã giao, qua API của nhà cung cấp hoá đơn điện tử, và giao hoá đơn cho khách. Cụ thể:

- **tạo hoá đơn nháp** cho mỗi lần giao thành công (shipment `Delivered` — [09](../../warehouse/09-shipping/README.md)), gồm các thùng của lần giao đó theo dòng đơn, kèm thuế suất và tiền thuế;
- để **Kế toán** kiểm tra và **phát hành** qua nhà cung cấp hoá đơn điện tử; theo dõi kết quả phát hành (nhà cung cấp xử lý bất đồng bộ);
- lập **hoá đơn điều chỉnh** hoặc **hoá đơn thay thế** khi trả hàng hoặc có sai sót — hoá đơn đã phát hành **không sửa, không xoá**;
- lưu **file XML** (bản có giá trị pháp lý) và **file PDF** (bản để xem, in), cho khách xem / tải trên cổng.

Hoá đơn **không quyết định thanh toán**: các đợt thanh toán, công nợ và các cổng chặn theo tiền vẫn ở [15](../15-payment/README.md). Thời điểm lập hoá đơn bán hàng hoá là lúc chuyển giao hàng, không phụ thuộc đã thu tiền hay chưa — nên số và ngày hoá đơn không trùng với các đợt tiền.

---

## 2. Actor liên quan

| Actor | Vai trò |
|-------|---------|
| **Kế toán (Accountant)** | Xem hoá đơn nháp, **phát hành** (hoặc phát hành lại khi lỗi), **tra lại** kết quả khi nhà cung cấp chưa xác nhận được; lập **hoá đơn điều chỉnh / thay thế**; xem lịch sử gửi email của nhà cung cấp và lượt phát hành còn lại |
| **Quản trị hệ thống (System Admin)** | Cấu hình **kết nối nhà cung cấp hoá đơn điện tử**: môi trường (thử nghiệm / production), thông tin xác thực (client id, client secret — không hiển thị lại sau khi lưu), tài khoản nhà cung cấp, **mẫu số** và **ký hiệu hoá đơn**, ngưỡng cảnh báo lượt phát hành |
| **Nhân viên Sale (Sales Staff)** | Xem hoá đơn của **khách mình phụ trách, đang lo thay, hoặc khách chưa có người phụ trách** — danh sách, chi tiết, file XML / PDF (BR-13) *(✅ Chốt lại 2026-11-29 — thay ghi chú "backend chưa cấp quyền `einvoices` cho Sales Staff — hiện chỉ **Sales Manager** xem được" của 2026-11-14)*; không xem nhật ký gọi nhà cung cấp; gửi **thẻ hoá đơn** cho khách qua [chat](../16-sales-chat/README.md); bổ sung mã số thuế / email nhận hoá đơn của khách khi hoá đơn bị chặn vì thiếu ([18](../18-customer-information/README.md)) |
| **Khách hàng sỉ** | Xem và tải **XML / PDF** các hoá đơn đã phát hành trên trang đơn ở cổng ([17](../17-order-management/README.md) §5.2); nhận thông báo hoá đơn đã phát hành; nhận thẻ hoá đơn trong chat |
| **Hệ thống** | Tạo hoá đơn nháp khi shipment `Delivered`; huỷ nháp khi kết quả giao bị sửa trước khi phát hành; gọi nhà cung cấp khi Kế toán phát hành; **hỏi lại kết quả** theo mã theo dõi; lưu số hoá đơn, ký hiệu, file XML / PDF; kiểm lượt phát hành còn lại; nhắc Kế toán nháp tồn đọng |
| **Nhà cung cấp hoá đơn điện tử (ngoài hệ thống)** | Nhận dữ liệu hoá đơn, **ký số**, nộp cơ quan thuế, cấp số hoá đơn, trả kết quả và file; tự thử lại khi lỗi hạ tầng. Không gửi kết quả về qua webhook — hệ thống phải tự hỏi lại |

---

## 3. Input / Output

### Input

| Trường | Mô tả | Bắt buộc |
|--------|-------|----------|
| **Shipment `Delivered`** | Từ [09](../../warehouse/09-shipping/README.md): mã shipment (thuộc đúng một đơn — [08](../../warehouse/08-packing/README.md) BR-03), các thùng LPN đã giao theo dòng đơn, **ngày giao thành công** (thời điểm hãng báo giao thành công — từ webhook, hoặc Quản lý kho ghi theo hãng báo lại) | Có |
| **Dòng đơn & dòng phí** | Từ [14](../14-cart-and-order/README.md): SKU, tên hàng, số cái / thùng, **đơn giá / cái**, **thuế suất VAT** đã chốt của dòng (thuế suất của hợp đồng — dùng để đối chiếu); dòng phí khuôn / bản in, dòng phí vận chuyển (nếu có) kèm thuế suất; *(✅ 2026-11-29)* **phụ phí vận chuyển** của các phụ lục đổi địa chỉ giao ([17](../17-order-management/README.md) BR-34): số tiền chưa thuế và thuế suất ghi trên phụ lục; *(✅ 2026-12-01)* **phí giao lại** của ca giao thất bại ([17](../17-order-management/README.md) §4.15): số tiền chưa thuế Sale nhập, gắn shipment chở hàng hoàn | Có |
| **Thông tin bên mua** | Từ hồ sơ khách ([18](../18-customer-information/README.md)), chụp lại lúc tạo nháp: tên công ty, **mã số thuế**, địa chỉ trên hoá đơn, **email nhận hoá đơn** | Có (mã số thuế, email: bắt buộc trước khi phát hành — BR-06) |
| **Cấu hình kết nối nhà cung cấp hoá đơn điện tử** | Môi trường, thông tin xác thực, tài khoản nhà cung cấp, mẫu số, ký hiệu hoá đơn | Có (cấu hình) |
| Yêu cầu điều chỉnh / thay thế | Hoá đơn gốc, loại (điều chỉnh tăng / giảm / thông tin, thay thế), các dòng và số tiền chênh lệch (điều chỉnh) hoặc toàn bộ nội dung mới (thay thế), lý do | Khi điều chỉnh / thay thế |
| **Kết quả từ nhà cung cấp** | **Mã theo dõi**; kết quả đang xử lý / thành công / thất bại kèm thông điệp; khi thành công: số hoá đơn, ký hiệu, ngày lập, file XML / PDF | Có (khi phát hành) |

### Output

| Kết quả | Dùng bởi |
|---------|----------|
| **Hoá đơn** (mã hoá đơn nội bộ, loại, trạng thái, shipment & đơn tham chiếu, bên mua, các dòng, thuế suất, tiền thuế, tổng chưa thuế, tổng tiền thuế, tổng có thuế, ngày lập; khi đã phát hành: số hoá đơn, ký hiệu, mẫu số, file XML / PDF) | Kế toán, Quản lý kinh doanh (mọi khách); Sale (khách mình phụ trách / đang lo thay / chưa có người phụ trách — BR-13); khách |
| **Danh sách hoá đơn của đơn** (gốc, điều chỉnh, thay thế) | Trang đơn ở cổng khách ([17](../17-order-management/README.md)), [15](../15-payment/README.md) (tham chiếu khi xem công nợ) |
| **Thẻ hoá đơn** (số, ký hiệu, ngày, tổng có thuế, link tải XML / PDF) | [16 Sales Chat](../16-sales-chat/README.md) |
| **Thông báo**: hoá đơn nháp chờ phát hành, phát hành lỗi / chưa xác nhận, sắp hết lượt (cho Kế toán); hoá đơn đã phát hành (cho khách) | Hộp thông báo ([00 §6](../../00-system-overview/README.md)) |
| **Nhật ký gọi nhà cung cấp** (yêu cầu, mã theo dõi, kết quả, thời điểm) và **lịch sử gửi email** do nhà cung cấp trả về | Kế toán |

### Dữ liệu tối thiểu cần lưu

| Thực thể | Trường chính |
|----------|--------------|
| `EInvoice` | `id`, `code` (mã hoá đơn nội bộ — gửi nhà cung cấp làm mã tham chiếu), `type` (`ORIGINAL` / `ADJUSTMENT` / `REPLACEMENT`), `correction_basis?` (`ERROR` sai sót / `RETURN` trả hàng / `TRADE_DISCOUNT` chiết khấu — tăng / giảm theo dấu số lượng), `adjusted` (cờ đã có điều chỉnh), `original_invoice_id?`, `order_id`, `shipment_id?`, `status`, `buyer_snapshot`, `issue_date`, `subtotal`, `tax_total`, `grand_total`, `reason?`, `tracking_code?`, `invoice_series?`, `template_code?`, `invoice_number?`, `xml_file?`, `pdf_file?`, `issued_by?`, `issued_at?` |
| `EInvoiceLine` | `einvoice_id`, `line_no`, `order_line_id?` / `fee_type?`, `item_name`, `unit`, `quantity` (số cái), `cartons?` (số thùng — ghi chú), `unit_price`, `amount`, `tax_rate`, `tax_amount` |
| `EInvoiceProviderCall` (nhật ký) | `einvoice_id`, `action` (`CREATE` / `CHECK` / `ADJUST` / `REPLACE` / `GET`), `requested_at`, `tracking_code?`, `result` (`PENDING` / `SUCCESS` / `FAILED` / `UNKNOWN`), `message?` |
| `EInvoiceConfig` | `environment`, `client_id`, `client_secret` (mã hoá), `provider_account_id`, `template_code`, `invoice_series`, `quota_warning_threshold` |

---

## 4. Luồng nghiệp vụ từng bước (Step-by-step)

### 4.1. Tạo hoá đơn nháp khi giao thành công

1. Shipment chuyển `Delivered` ([09](../../warehouse/09-shipping/README.md) §4.3 — từ webhook của hãng hoặc Quản lý kho ghi tay) → hệ thống tạo **một hoá đơn gốc `Draft`** cho shipment đó, nếu shipment chưa có hoá đơn gốc còn hiệu lực (BR-01).
2. Hệ thống điền sẵn:
   - **bên mua**: chụp từ hồ sơ khách ([18](../18-customer-information/README.md)) — tên công ty, mã số thuế, địa chỉ trên hoá đơn, email nhận hoá đơn;
   - **dòng hàng**: gom các thùng của shipment theo dòng đơn — tên hàng (tên SKU), đơn vị tính **cái**, số lượng = số thùng × số cái / thùng, đơn giá / cái của dòng đơn và **thuế suất có hiệu lực tại ngày lập hoá đơn**; thuế suất này khác thuế suất đã chốt của dòng đơn ([14](../14-cart-and-order/README.md) BR-21) thì hoá đơn nháp gắn cờ `TAX_RATE_DIFFERS_FROM_CONTRACT` để Kế toán xem; tiền thuế = thành tiền dòng × thuế suất, làm tròn tới đồng; ghi chú số thùng;
   - **dòng phí** khuôn / bản in và phí vận chuyển của đơn (nếu có): đưa vào **hoá đơn gốc đầu tiên** của đơn;
   - *(✅ 2026-11-29)* **phụ phí vận chuyển** của phụ lục đổi địa chỉ giao (nếu có): một **dòng phí** "Phụ phí vận chuyển do đổi địa điểm giao hàng", thuế như dòng phí vận chuyển, cũng trên **hoá đơn gốc đầu tiên** của đơn (BR-15);
   - *(✅ 2026-12-01)* **phí giao lại** (nếu > 0, đã đến hạn, chưa lên hoá đơn nào): khi shipment là **shipment chở hàng hoàn** của một ca giao thất bại, thêm một **dòng phí** "Phí giao lại" trên **chính hoá đơn của shipment đó**, có thuế GTGT; phí của một chuyến chở hàng hoàn **đã hoàn về lần nữa** thì lên hoá đơn của shipment giao thành công **kế tiếp** của đơn (BR-16);
   - **ngày lập** = ngày giao thành công của shipment, theo **thời điểm hãng báo giao thành công** (không phải thời điểm hệ thống nhận sự kiện).

   > ✅ Đã chốt 2026-11-06: thời điểm chuyển giao hàng — và là **ngày lập hoá đơn** — là khi **hãng vận chuyển báo giao thành công cho khách**: lấy thời điểm hãng báo trong sự kiện webhook; hãng không có webhook thì lấy ngày giao do Quản lý kho ghi theo thông tin hãng báo lại ([09](../../warehouse/09-shipping/README.md) §4.3, §4.5). Webhook về trễ không làm đổi ngày lập. Xem [open-questions G8](../../open-questions/README.md).

   > ⚠️ Giả định: **dòng phí khuôn / bản in và dòng phí vận chuyển** nằm trên **hoá đơn gốc đầu tiên** của đơn, theo thuế suất có hiệu lực tại ngày lập hoá đơn; tổng các hoá đơn của đơn có thể lệch vài đồng so với tổng hợp đồng do làm tròn tiền thuế từng hoá đơn và không điều chỉnh phần lệch này. Xem [open-questions G9](../../open-questions/README.md).

   > ✅ Đã chốt 2026-11-25: báo giá, đơn, hợp đồng và các đợt thanh toán dùng thuế suất **chốt ngày lập báo giá**; hoá đơn dùng thuế suất **có hiệu lực tại ngày lập hoá đơn** (theo luật). Hai thuế suất khác nhau → hoá đơn nháp gắn cờ `TAX_RATE_DIFFERS_FROM_CONTRACT` cho Kế toán; hệ thống **không tính lại** các đợt thanh toán, Kế toán xử lý phần chênh lệch ngoài hệ thống. PDF hợp đồng ghi phần chênh lệch tiền thuế được thanh toán thêm hoặc hoàn lại theo hoá đơn ([14](../14-cart-and-order/README.md) §4.3 bước 13). Xem [open-questions D34](../../open-questions/README.md).
3. Hệ thống gửi thông báo **"hoá đơn nháp chờ phát hành"** cho Kế toán. Nháp chưa phát hành **sau 1 ngày** kể từ ngày lập → nhắc lại. Hoá đơn phát hành muộn vẫn mang **ngày lập = ngày giao thành công**, nên Kế toán cần phát hành sớm, tốt nhất trong ngày giao.

   > ⚠️ Giả định: mốc nhắc nháp tồn đọng là **1 ngày**; có thể cần nhắc ngay **trong ngày giao** để tránh lập hoá đơn lùi ngày, và cần xác nhận nhà cung cấp chấp nhận ngày lập trước ngày phát hành. Xem [open-questions G8](../../open-questions/README.md).

### 4.2. Phát hành qua nhà cung cấp hoá đơn điện tử

4. Kế toán mở nháp, kiểm tra, bấm **Phát hành**. Hệ thống kiểm trước khi gọi nhà cung cấp:
   - bên mua có **mã số thuế** và **email nhận hoá đơn** (BR-06) — thiếu thì chặn, báo Sale bổ sung ở [18](../18-customer-information/README.md), Kế toán **làm mới thông tin bên mua** trên nháp rồi phát hành — Kế toán chỉ đọc hồ sơ pháp lý, không tự sửa ([18](../18-customer-information/README.md) BR-28, *✅ 2026-11-29*);
   - còn **lượt phát hành** ở nhà cung cấp (BR-09);
   - cấu hình kết nối nhà cung cấp hoá đơn điện tử đầy đủ.
5. Hệ thống gửi hoá đơn sang nhà cung cấp (tạo và phát hành, không qua bước nháp ở nhà cung cấp), dùng **mã hoá đơn nội bộ** làm mã tham chiếu (BR-04) → nhận **mã theo dõi** → hoá đơn `Submitting`.
6. **Hỏi lại kết quả** theo mã theo dõi — dày lúc đầu (vài giây một lần), thưa dần; nhà cung cấp tự thử lại lỗi hạ tầng tối đa khoảng 2 giờ. Kết quả:

   | Nhà cung cấp trả | Hệ thống |
   |-----------|----------|
   | `Pending` | Giữ `Submitting`, hỏi lại tiếp |
   | `Success` | → `Issued`: lưu số hoá đơn, ký hiệu, mẫu số, ngày lập; tải và lưu **XML / PDF** |
   | Từ chối (thông điệp nêu lý do, ví dụ sai thông tin bên mua, sai ký hiệu) | → `Rejected`: báo Kế toán kèm thông điệp |
   | Nhà cung cấp báo **không nhận được giao dịch** và đã quá thời gian lưu mã giao dịch | Giữ `Submitting`, gắn cờ **"nhà cung cấp không biết giao dịch"**: **không tự gửi lại** (BR-05), báo Kế toán liên hệ nhà cung cấp *(✅ Cập nhật 2026-11-14 — đồng bộ code backend, WF-05)* |

7. **`Rejected`** → Kế toán **mở lại thành nháp** (`Draft`), sửa nguyên nhân (thông tin bên mua ở [18](../18-customer-information/README.md) rồi làm mới trên nháp; cấu hình ký hiệu…) → Kế toán **phát hành lại**. Trước khi gửi lại, hệ thống tra nhà cung cấp theo mã hoá đơn nội bộ: chưa có hoá đơn → gửi lại cùng mã; đã có → lấy kết quả đó, không gửi trùng (BR-04).
8. **Cờ "nhà cung cấp không biết giao dịch"** → Kế toán bấm **Tra lại** bất cứ lúc nào (hệ thống hỏi theo mã giao dịch → `Issued` / `Rejected` nếu nhà cung cấp đã có kết quả); chỉ khi nhà cung cấp **xác nhận không giữ hoá đơn** mới bấm **Gửi lại như giao dịch mới** — hệ thống hỏi lại nhà cung cấp trước, còn giữ thì từ chối (BR-04, BR-05).

### 4.3. Giao hoá đơn cho khách

9. Hoá đơn `Issued` → hệ thống:
   - hiển thị trên **trang đơn** ở cổng khách: số, ký hiệu, ngày lập, tổng có thuế, tải **XML** và **PDF** ([17](../17-order-management/README.md) §5.2);
   - gửi **thông báo "hoá đơn đã phát hành"** vào hộp thông báo của tài khoản khách;
   - cho Sale gửi **thẻ hoá đơn** vào hội thoại của đơn ([16](../16-sales-chat/README.md)) — Sale phụ trách / đang lo thay khách, hoặc bất kỳ Sale khi khách chưa có người phụ trách (BR-13, *✅ 2026-11-29*).
10. **Email hoá đơn** cho khách: email nhận hoá đơn được gửi kèm dữ liệu sang nhà cung cấp; Kế toán xem **lịch sử gửi email** (đã gửi / lỗi) do nhà cung cấp trả về.

    > ⚠️ Giả định: **Nhà cung cấp hoá đơn điện tử gửi email hoá đơn** tới email nhận hoá đơn của bên mua sau khi phát hành; hệ thống không tự gửi email. Tài liệu API của nhà cung cấp chưa nói rõ khi nào email được gửi. Xem [open-questions G11](../../open-questions/README.md).

### 4.4. Điều chỉnh & thay thế

11. Hoá đơn `Issued` **không sửa, không xoá** (BR-03). Khi có thay đổi, Kế toán lập chứng từ mới tham chiếu hoá đơn gốc, mỗi chứng từ đi cùng vòng đời §5 (nháp → phát hành → kết quả):

    | Tình huống | Chứng từ |
    |------------|----------|
    | **Trả hàng được duyệt hoàn tiền** ([17](../17-order-management/README.md) §4.10) | **Điều chỉnh giảm** trên hoá đơn của shipment chứa các thùng bị trả: dòng hàng, số lượng, tiền hàng, tiền thuế giảm. Hệ thống tạo sẵn nháp khi trả hàng được duyệt hoàn tiền |
    | Kết quả giao bị **sửa tay `Delivered` → `Delivery Failed`** sau khi hoá đơn đã phát hành ([09](../../warehouse/09-shipping/README.md) §4.3 bước 5) | **Điều chỉnh giảm toàn bộ** hoá đơn của shipment; hệ thống tạo sẵn nháp và báo Kế toán |
    | Sai **tên / địa chỉ bên mua**, mã số thuế đúng | **Thông báo sai sót** mẫu 04/SS-HDDT gửi cơ quan thuế — **không lập hoá đơn mới**, hoá đơn giữ nguyên (TT 91/2026/TT-BTC Điều 10 khoản 1 điểm a) *(✅ Cập nhật 2026-11-14 — đồng bộ code backend, WF-05)* |
    | Sai **số tiền / thuế suất / số lượng** | **Điều chỉnh tăng / giảm**, hoặc **thay thế** — Kế toán chọn; cần **văn bản thoả thuận** với bên mua (tệp PDF đã ký, số, ngày) trước khi phát hành |
    | Sai nghiêm trọng cần lập lại toàn bộ (ví dụ sai mã số thuế) | **Thay thế** — hoá đơn mới ghi lại toàn bộ nội dung |

    > ⚠️ Giả định: trả hàng xử lý bằng **hoá đơn điều chỉnh giảm do bên bán lập**; kết quả giao sửa từ thành công sang thất bại sau khi đã phát hành xử lý bằng **điều chỉnh giảm toàn bộ**. Cách xử lý theo quy định hiện hành cần Kế toán xác nhận. Xem [open-questions G12, G13](../../open-questions/README.md).
12. **Quy tắc của nhà cung cấp** (BR-08): điều chỉnh làm được **nhiều lần**; thay thế chỉ **một lần** cho mỗi hoá đơn gốc; hoá đơn đã điều chỉnh **không thay thế** được; hoá đơn đã bị thay thế **không điều chỉnh** được.
13. Khi hoá đơn điều chỉnh / thay thế được phát hành: hoá đơn gốc **giữ `Issued` và gắn cờ "có điều chỉnh"** (vẫn hiệu lực, có thể điều chỉnh tiếp) hoặc → `Replaced` (hết hiệu lực, hoá đơn thay thế là hoá đơn hiệu lực của shipment). Khách thấy cả hoá đơn gốc và các hoá đơn điều chỉnh / thay thế trên trang đơn.

### 4.5. Huỷ nháp

14. Hoá đơn **chưa gửi nhà cung cấp** (`Draft`; hoá đơn `Rejected` mở lại thành `Draft`) bị **huỷ** (`Voided Draft`) khi:
    - kết quả giao của shipment bị sửa từ `Delivered` sang `Delivery Failed` ([09](../../warehouse/09-shipping/README.md)) — hệ thống tự huỷ, ghi lý do;
    - Kế toán huỷ nháp lập sai (nháp điều chỉnh / thay thế), bắt buộc lý do.

    Shipment sau đó giao lại thành công (`Delivered`) → hệ thống tạo nháp hoá đơn gốc mới (BR-01).

---

## 5. Trạng thái / Vòng đời (Lifecycle)

### 5.1. Hoá đơn (E-invoice)

Áp dụng cho mọi loại: hoá đơn gốc, hoá đơn điều chỉnh, hoá đơn thay thế. Cờ "có điều chỉnh" và trạng thái `Replaced` chỉ có ở hoá đơn đã `Issued` bị điều chỉnh / thay thế.

| Trạng thái | Ý nghĩa | Chuyển tiếp cho phép | Ai thực hiện |
|------------|---------|----------------------|--------------|
| `Draft` | Nháp trong hệ thống, chưa gửi nhà cung cấp | → `Submitting`, → `Voided Draft` | Hệ thống tạo; Kế toán phát hành / huỷ |
| `Submitting` | Đã gửi nhà cung cấp, có mã giao dịch; đang chờ kết quả. Có thể kèm **cờ "nhà cung cấp không biết giao dịch"** — không tự gửi lại (BR-05) | → `Issued`, → `Rejected` | Hệ thống (hỏi lại kết quả); Kế toán tra lại / gửi như giao dịch mới |
| `Rejected` | Nhà cung cấp hoặc cơ quan thuế từ chối, kèm lý do; chưa có hoá đơn ở nhà cung cấp | → `Draft` (mở lại để sửa) | Kế toán |
| `Issued` | Đã phát hành: có số hoá đơn, ký hiệu, XML / PDF; **bất biến**. Có thể kèm **cờ "có điều chỉnh"** khi đã có hoá đơn điều chỉnh phát hành (vẫn hiệu lực, điều chỉnh tiếp được) | → `Replaced` | Hệ thống |
| `Replaced` | Đã bị thay thế bởi hoá đơn thay thế đã phát hành; hết hiệu lực | *(cuối)* | Hệ thống |
| `Voided Draft` | Nháp bị huỷ, chưa từng phát hành | *(cuối)* | Hệ thống / Kế toán |

> Tên trạng thái theo code backend (`EInvoiceStatus`): `DRAFT`, `SUBMITTING`, `ISSUED`, `REJECTED`, `VOIDED_DRAFT`, `REPLACED`; "nhà cung cấp không biết giao dịch" và "có điều chỉnh" là **cờ**, không phải trạng thái. *(✅ Cập nhật 2026-11-14 — đồng bộ code backend, WF-05)*

```mermaid
stateDiagram-v2
    state "Voided Draft" as VoidedDraft
    [*] --> Draft: Shipment Delivered / lập điều chỉnh, thay thế
    Draft --> Submitting: Kế toán phát hành
    Draft --> VoidedDraft: Giao bị sửa thành thất bại / huỷ nháp
    Submitting --> Issued: Phát hành thành công
    Submitting --> Rejected: Nhà cung cấp / cơ quan thuế từ chối
    Rejected --> Draft: Mở lại, sửa nguyên nhân
    Issued --> Replaced: Hoá đơn thay thế được phát hành
    Issued --> [*]
    Replaced --> [*]
    VoidedDraft --> [*]
```

### 5.2. Trạng thái hoá đơn khách thấy

| Trạng thái nội bộ | Khách thấy |
|-------------------|-----------|
| `Draft`, `Submitting`, `Rejected`, `Voided Draft` | Không hiển thị |
| `Issued` | "Đã phát hành" — tải XML / PDF |
| `Issued` có cờ điều chỉnh | "Đã phát hành — có điều chỉnh" — kèm các hoá đơn điều chỉnh |
| `Replaced` | "Đã bị thay thế" — kèm hoá đơn thay thế |

---

## 6. Ràng buộc nghiệp vụ (Business Rules) & Edge case

### Business rules

- **BR-01:** **Mỗi shipment `Delivered` có đúng một hoá đơn gốc còn hiệu lực** (không `Voided Draft`, không `Replaced` mà chưa có hoá đơn thay thế). Hoá đơn gom theo **lần giao**, không theo đợt thanh toán; một đơn giao nhiều lần có nhiều hoá đơn. Shipment chưa từng `Delivered` (thất bại, hoàn hàng) không có hoá đơn. *(✅ 2026-12-01)* Hàng hoàn không do lỗi hãng được giao lại bằng **shipment mới** của cùng đơn: shipment đó có hoá đơn gốc riêng khi `Delivered`.
- **BR-02:** **Kế toán phát hành**; hệ thống chỉ tạo nháp, không tự phát hành *(✅ Đã chốt 2026-11-06)*. Quyền phát hành, tra lại, lập điều chỉnh / thay thế gán mặc định cho Kế toán ([00 §2.3](../../00-system-overview/README.md)).
- **BR-03:** Hoá đơn `Issued` **bất biến** — không sửa, không xoá. Mọi thay đổi bằng **hoá đơn điều chỉnh** hoặc **hoá đơn thay thế** tham chiếu hoá đơn gốc (§4.4).
- **BR-04:** **Chống phát hành trùng:** mỗi hoá đơn có **mã hoá đơn nội bộ** duy nhất, gửi nhà cung cấp làm **mã tham chiếu**; nhà cung cấp từ chối mã đã tồn tại. Trước khi phát hành lại, hệ thống **tra nhà cung cấp theo mã** — đã có hoá đơn thì lấy kết quả, không gửi lại.
- **BR-05:** Hoá đơn gắn cờ **"nhà cung cấp không biết giao dịch"** **không được tự gửi lại**: chỉ gửi như giao dịch mới khi nhà cung cấp xác nhận không giữ hoá đơn, hệ thống hỏi lại trước khi gửi (theo hướng dẫn của nhà cung cấp) *(✅ Cập nhật 2026-11-14 — đồng bộ code backend, WF-05)*.
- **BR-06:** **Thông tin bên mua bắt buộc trước khi phát hành:** tên công ty, **mã số thuế** (10 số, 10-3, hoặc 12 số với hộ kinh doanh — [18](../18-customer-information/README.md) BR-01), địa chỉ trên hoá đơn, **email nhận hoá đơn**. Thiếu thì chặn phát hành. Thông tin bên mua **chụp lại** vào hoá đơn; đổi hồ sơ khách sau đó không đổi hoá đơn đã phát hành.

  > ⚠️ Giả định: mọi khách đều nhận hoá đơn có mã số thuế (khách là doanh nghiệp / hộ kinh doanh có mã số thuế hoặc CCCD 12 số); **địa chỉ trên hoá đơn** lấy **địa chỉ xuất hoá đơn mặc định**, không có thì lấy **địa chỉ đăng ký kinh doanh**. Xem [open-questions G14](../../open-questions/README.md).
- **BR-07:** **Thuế suất** trên hoá đơn gửi nhà cung cấp theo mã của nhà cung cấp cho các mức: 10%, 8%, 5%, 0%, **không chịu thuế (KCT)**, **không kê khai, tính nộp thuế (KKKNT)**; ánh xạ từ thuế suất có hiệu lực tại ngày lập hoá đơn; khác thuế suất đã chốt của dòng ([14](../14-cart-and-order/README.md) BR-21) thì gắn cờ `TAX_RATE_DIFFERS_FROM_CONTRACT` (§4.1). Hoá đơn dùng **mẫu hoá đơn GTGT** và ký hiệu theo cấu hình.

  > ⚠️ Giả định: ánh xạ nhóm thuế của sản phẩm sang mã thuế suất của nhà cung cấp phụ thuộc việc làm rõ `EXEMPT` (KCT hay 0%) và mức 0% cho khách khu chế xuất. Xem [open-questions D35](../../open-questions/README.md).
- **BR-08:** **Điều chỉnh / thay thế theo quy tắc nhà cung cấp:** điều chỉnh được nhiều lần; thay thế một lần cho mỗi hoá đơn gốc; hoá đơn đã điều chỉnh không thay thế được; hoá đơn đã bị thay thế không điều chỉnh được.
- **BR-09:** **Lượt phát hành:** hệ thống kiểm lượt còn lại ở nhà cung cấp trước khi phát hành; dưới ngưỡng cấu hình → cảnh báo Kế toán; hết lượt → chặn phát hành. Nháp chưa gửi nhà cung cấp không tốn lượt.
- **BR-10:** **Bảo mật kết nối:** thông tin xác thực nhà cung cấp chỉ lưu và dùng **phía server**, không hiển thị lại sau khi lưu; mọi lần gọi nhà cung cấp ghi nhật ký (§3 Output). Thử nghiệm dùng **môi trường thử nghiệm (sandbox)** của nhà cung cấp (tách biệt hoàn toàn với production, không nộp cơ quan thuế thật).
- **BR-11:** **Hoá đơn không ảnh hưởng thanh toán:** phát hành, điều chỉnh, thay thế hoá đơn không đổi đợt thanh toán, công nợ hay trạng thái đơn ([15](../15-payment/README.md)) — **trừ một điều kiện**: đơn chỉ tự chuyển `Completed` khi mọi lần giao đã có hoá đơn phát hành ([17](../17-order-management/README.md) §4.6 bước 21) *(✅ Cập nhật 2026-11-14 — đồng bộ code backend, WF-05)*. Hoàn tiền khi trả hàng vẫn đi theo [15](../15-payment/README.md) §4.5.
- **BR-12:** **Phí huỷ** ([15](../15-payment/README.md) §4.6) **không xuất hoá đơn GTGT** trong module này.

  > ⚠️ Giả định: phí huỷ là tiền bồi thường / phạt vi phạm hợp đồng, thuộc diện **không phải kê khai, tính nộp thuế (KKKNT)**, nên không lập hoá đơn GTGT. Xem [open-questions G10](../../open-questions/README.md).

- **BR-13:** **Ai xem hoá đơn** *(✅ Đã chốt 2026-11-29)*. **Nhân viên Sale** chỉ xem hoá đơn của khách **mình phụ trách**, **đang lo thay** trong lịch người thay ([18](../18-customer-information/README.md) §4.5), hoặc khách **chưa có người phụ trách** (cùng quy tắc với báo giá) — ở mọi lối: danh sách, chi tiết, tải file, thẻ hoá đơn trong chat, bảng kê; không xem **nhật ký gọi nhà cung cấp**, không phát hành, điều chỉnh, thay thế, huỷ nháp. Kế toán và Quản lý kinh doanh xem hoá đơn của mọi khách; nhật ký gọi nhà cung cấp chỉ Kế toán (và System Admin) xem. Khách được chuyển cho Sale khác thì Sale cũ thôi xem hoá đơn của khách đó.
- **BR-14:** **Gửi lại email hoá đơn là quyền riêng** *(✅ Đã chốt 2026-11-29)*. Gửi lại email hoá đơn đã phát hành không đi theo quyền sửa thông tin pháp lý của khách; quyền này cấp cho các vai trò gửi lại được trước khi tách quyền, gồm **Kế toán** — nên thu quyền sửa thông tin pháp lý của Kế toán ([18](../18-customer-information/README.md) BR-28) không làm mất nút gửi lại. Thông báo **"hoá đơn chưa gửi được email"** gửi cho người giữ quyền gửi lại; thông báo **"thiếu thông tin bên mua"** vẫn gửi cho người sửa được thông tin pháp lý (Sale).
- **BR-15:** **Phụ phí vận chuyển khi đổi địa chỉ sau khi ký** ([15](../15-payment/README.md) BR-24, [17](../17-order-management/README.md) BR-34) *(✅ Đã chốt 2026-11-29 — thay "như phí huỷ")*: là tiền **dịch vụ vận chuyển**, không phải tiền bồi thường (khác BR-12), nên **chịu thuế GTGT và được xuất hoá đơn như dòng phí vận chuyển** của đơn:
  - **thuế**: nhóm `STANDARD` như dòng phí vận chuyển (⚠️ [open-questions D31](../../open-questions/README.md)); số Sale nhập là **chưa gồm thuế**; trên hoá đơn dùng thuế suất có hiệu lực **ngày lập hoá đơn**, khác thuế suất ghi trên phụ lục thì gắn cờ `TAX_RATE_DIFFERS_FROM_CONTRACT`, khoản thu ở [15](../15-payment/README.md) không tính lại (như D34);
  - **hoá đơn nào**: phụ phí nằm **trọn** (không chia theo lần giao) trên **hoá đơn gốc đầu tiên** của đơn lập sau khi phụ lục có hiệu lực — phụ lục chỉ lập được trước khi thùng đầu tiên dán nhãn, nên đó luôn là hoá đơn gốc đầu tiên của đơn, giống dòng phí khuôn / bản in. Một đơn có nhiều phụ lục có phụ phí thì một dòng phí mang tổng các phụ phí;
  - hoá đơn đã mang phụ phí bị huỷ nháp hoặc **điều chỉnh giảm toàn bộ** (kết quả giao sửa thành thất bại — §4.4, §4.5) thì **hoá đơn gốc lập sau** của đơn mang lại phụ phí;
  - phụ phí bằng 0 → không có dòng; đơn bị huỷ → không có hoá đơn (phần chưa trả của phụ phí được huỷ — [15](../15-payment/README.md) §4.9 bước 28).

  > ⚠️ Giả định: đơn **đã hết giao** (không còn gì để giao) mà chưa hoá đơn gốc còn hiệu lực nào mang phụ phí — ví dụ mọi chuyến hoàn về — thì phụ phí nằm trên **một hoá đơn gốc riêng không gắn lần giao**, chỉ gồm khoản phí còn lại của đơn, ngày lập và thuế suất là ngày đơn hết giao (cùng cách hệ thống đưa phí khuôn / bản in và phần phí vận chuyển chưa lên hoá đơn nào khi đơn hết giao). Xem [open-questions D54](../../open-questions/README.md).
- **BR-16:** **Phí giao lại khi hàng hoàn không do lỗi hãng** ([15](../15-payment/README.md) BR-25, [17](../17-order-management/README.md) §4.15) *(✅ Đã chốt 2026-12-01 — [open-questions D58](../../open-questions/README.md))*: là tiền **dịch vụ vận chuyển** Bên B chịu theo điều khoản giao thất bại ([14](../14-cart-and-order/README.md) BR-37), không phải tiền bồi thường (khác BR-12), nên **chịu thuế GTGT và được xuất hoá đơn**:
  - **hoá đơn nào**: một **dòng phí** trên **hoá đơn gốc của shipment chở hàng hoàn** — shipment mới khi **giao lại riêng**, hoặc shipment của đợt có hàng hoàn đi **kèm chuyến của đợt sau** (mỗi đợt vẫn hoá đơn riêng, không gộp vào hoá đơn của đợt sau) — lập khi shipment đó `Delivered`. *(✅ 2026-12-01 theo backend)* Chuyến đó **không tới tay khách** — hoàn về lần nữa và Sale ghi nguyên nhân của khách trên ca mới, nên phí đã đến hạn ([15](../15-payment/README.md) §4.10 bước 30) — thì phí lên **hoá đơn gốc kế tiếp** của đơn (hoá đơn hàng lập sau khi phí đến hạn, ví dụ của chuyến giao lại sau); không còn lần giao nào thì lên **hoá đơn phần phí còn lại** của đơn (hoá đơn gốc riêng không gắn lần giao — như giả định của BR-15). Phí **bị bỏ** (chuyến thất lạc, hư hỏng, đơn đã chấm dứt, nguyên nhân không phải của khách) → không có dòng; kết quả `Delivered` của chuyến mang phí bị **sửa thành thất bại không do khách** → phí **không lên hoá đơn nào nữa** (hoá đơn của chuyến đó xử lý như §4.4, §4.5; phần khách đã trả Kế toán hoàn tay — *(chốt lại 2026-12-01, vòng 2 theo backend)*);
  - số Sale nhập là phí **chưa gồm thuế**; khoản phí tính thuế theo thuế suất nhóm `STANDARD` **ngày Sale quyết định**, cố định trên ca; hoá đơn dùng thuế suất ngày lập hoá đơn (BR-07), khác thì gắn cờ cho Kế toán, khoản phí **không tính lại** (như BR-15, D34); phí bằng 0 → không có dòng; dòng phí lên **đúng một lần, theo từng ca** — hoá đơn mang phí bị huỷ nháp / điều chỉnh giảm toàn bộ thì hoá đơn lập lại của shipment đó mang lại phí;
  - shipment hoàn về **không** có hoá đơn (BR-01); chấm dứt → phần chưa giao không có hoá đơn, phí huỷ không xuất hoá đơn (BR-12).

### Edge case

| Tình huống | Hướng xử lý |
|------------|-------------|
| Khách thiếu mã số thuế hoặc email nhận hoá đơn khi phát hành | Chặn phát hành (BR-06); Sale bổ sung ở [18](../18-customer-information/README.md); Kế toán làm mới thông tin bên mua trên nháp rồi phát hành (Kế toán không tự sửa hồ sơ pháp lý — [18](../18-customer-information/README.md) BR-28) |
| Sale mở hoá đơn của khách không do mình phụ trách / lo thay, khách đã có người phụ trách *(✅ 2026-11-29)* | Không xem được (BR-13); nhờ người phụ trách hoặc Kế toán |
| Nhà cung cấp từ chối vì sai thông tin bên mua / ký hiệu | `Rejected` kèm thông điệp; mở lại thành nháp, sửa nguồn (hồ sơ khách / cấu hình), làm mới nháp, phát hành lại cùng mã (BR-04) |
| Nhà cung cấp không phản hồi / lỗi mạng khi gửi | Giữ `Draft`; Kế toán phát hành lại — hệ thống tra theo mã trước, không gửi trùng (BR-04) |
| Nhà cung cấp báo không nhận được giao dịch, quá thời gian lưu mã | Giữ `Submitting` kèm cờ, không tự gửi lại (BR-05); Kế toán liên hệ nhà cung cấp, tra lại hoặc gửi như giao dịch mới khi được xác nhận |
| Hết lượt phát hành | Chặn phát hành, báo Kế toán (BR-09); nháp giữ nguyên, phát hành sau khi mua thêm lượt |
| Một xe chở nhiều đơn | Mỗi shipment thuộc một đơn ([08](../../warehouse/08-packing/README.md) BR-03), mỗi shipment `Delivered` một hoá đơn |
| Đơn giao nhiều lần (theo **lịch giao nhiều đợt** — [14](../14-cart-and-order/README.md) BR-23 — hoặc giao một phần) | Mỗi lần giao thành công (mỗi shipment) một hoá đơn; một đợt giao đi nhiều xe thì có nhiều hoá đơn; dòng phí nằm ở hoá đơn đầu tiên (⚠️ §4.1) |
| Đóng phần còn lại ([17](../17-order-management/README.md) §4.8) | Phần không giao chưa có hoá đơn, không phải điều chỉnh |
| Đơn có phụ lục đổi địa chỉ kèm phụ phí vận chuyển *(✅ 2026-11-29)* | Phụ phí (chưa thuế) là một dòng phí trên hoá đơn gốc đầu tiên của đơn, thuế suất nhóm `STANDARD` ngày lập hoá đơn như dòng phí vận chuyển (BR-15); không như phí huỷ (BR-12) |
| Hoá đơn gốc đầu tiên mang phụ phí bị điều chỉnh giảm toàn bộ vì kết quả giao sửa thành thất bại | Hoá đơn gốc lập sau của đơn mang lại phụ phí (BR-15) |
| Kết quả giao sửa từ thành công sang thất bại, hoá đơn còn `Draft` | Hệ thống tự huỷ nháp (§4.5) |
| Kết quả giao sửa từ thành công sang thất bại, hoá đơn đã `Issued` | Hệ thống tạo nháp **điều chỉnh giảm toàn bộ**, báo Kế toán (⚠️ §4.4) |
| Shipment giao thất bại rồi giao lại thành công | Hoá đơn tạo khi lần đầu `Delivered`; trước đó không có hoá đơn |
| Sự kiện giao thành công của hãng về trễ (sang ngày hôm sau) | Ngày lập vẫn là **thời điểm hãng báo giao thành công**, không phải ngày hệ thống nhận (§4.1) |
| Hàng hoàn về kho (RTO) | Shipment chưa từng `Delivered` thì không có hoá đơn; không phải điều chỉnh |
| Hàng hoàn không do lỗi hãng, Sale quyết giao lại riêng có phí giao lại *(✅ 2026-12-01)* | Shipment mới chở hàng hoàn `Delivered` → hoá đơn gốc riêng: các dòng hàng của shipment + dòng **phí giao lại** có thuế GTGT (BR-16) |
| Hàng hoàn đi kèm chuyến của đợt sau *(✅ 2026-12-01)* | Hai shipment trên cùng chuyến, mỗi shipment một hoá đơn theo đợt của nó; phí giao lại (nếu > 0) nằm trên hoá đơn của shipment chở hàng hoàn, không trên hoá đơn của đợt sau (BR-16) |
| Chuyến giao lại lại hoàn về, Sale ghi nguyên nhân của khách trên ca mới, rồi được giao lại lần nữa *(✅ 2026-12-01)* | Phí của lần giao lại trước lên hoá đơn của shipment giao thành công kế tiếp của đơn (chuyến giao lại sau), cạnh phí của chính chuyến đó nếu có — mỗi ca một lần; không còn lần giao nào thì lên hoá đơn phần phí còn lại (BR-16) |
| Chuyến giao lại bị hãng làm thất lạc / hư hỏng, hoặc hoàn về không do khách, hoặc đơn đã chấm dứt *(✅ 2026-12-01)* | Phí giao lại bị bỏ, không có dòng trên hoá đơn nào (BR-16) |
| Chuyến giao lại `Delivered` (phí đã đến hạn) bị sửa thành thất bại không do khách *(chốt lại 2026-12-01, vòng 2 theo backend)* | Hoá đơn của chuyến xử lý như §4.4, §4.5; phí giao lại không lên hoá đơn nào nữa; phần khách đã trả Kế toán hoàn tay (BR-16) |
| Sale chấm dứt sau hàng hoàn không do lỗi hãng *(✅ 2026-12-01)* | Phần chưa giao không có hoá đơn; đợt đã giao giữ hoá đơn; phí huỷ không xuất hoá đơn (BR-12) |
| Khách trả một phần số thùng của một lần giao | Điều chỉnh giảm đúng số thùng trả trên hoá đơn của shipment đó (⚠️ §4.4) |
| Khách đổi tên công ty / địa chỉ sau khi hoá đơn đã phát hành | Hoá đơn cũ giữ nguyên (BR-06); hoá đơn sau dùng thông tin mới |
| Thuế suất luật định đổi giữa ngày lập đơn và ngày giao | Hoá đơn dùng thuế suất tại ngày lập hoá đơn, gắn cờ `TAX_RATE_DIFFERS_FROM_CONTRACT`; các đợt thanh toán không tính lại, Kế toán xử lý phần chênh lệch ngoài hệ thống (§4.1; D34 ✅ 2026-11-25) |
| Kế toán muốn gộp nhiều lần giao vào một hoá đơn | Không hỗ trợ: mỗi shipment một hoá đơn (BR-01) |

---

## 7. Liên kết với các module khác

| Module | Quan hệ |
|--------|---------|
| [09 · Shipping](../../warehouse/09-shipping/README.md) | Shipment `Delivered` (kèm ngày giao thành công) sinh hoá đơn nháp; kết quả giao bị sửa tay → huỷ nháp hoặc điều chỉnh giảm |
| [14 · Quote, Order & Contract](../14-cart-and-order/README.md) | Dòng đơn (SKU, số cái / thùng, đơn giá / cái), dòng phí khuôn / bản in và phí vận chuyển, **thuế suất đã chốt** từng dòng (BR-21) — dùng để đối chiếu với thuế suất tại ngày lập hoá đơn |
| [15 · Payment](../15-payment/README.md) | Hoá đơn không ảnh hưởng đợt thanh toán, công nợ (BR-11); phí huỷ không xuất hoá đơn GTGT (BR-12); phụ phí vận chuyển của phụ lục đổi địa chỉ thì có, như dòng phí vận chuyển (BR-15, *✅ 2026-11-29*); phí giao lại cũng có (BR-16, *✅ 2026-12-01*); 15 xem danh sách hoá đơn của đơn để tham chiếu |
| [17 · Order Management](../17-order-management/README.md) | Trả hàng được duyệt hoàn tiền → nháp điều chỉnh giảm; trang đơn ở cổng khách hiển thị hoá đơn và cho tải XML / PDF; phụ lục đổi địa chỉ cho phụ phí vận chuyển (số chưa thuế, thuế suất) lên hoá đơn (BR-15); ca giao thất bại cho phí giao lại của shipment chở hàng hoàn — đã đến hạn hay bị bỏ (BR-16, *✅ 2026-12-01*) |
| [18 · Customer Information](../18-customer-information/README.md) | Thông tin bên mua: tên công ty, mã số thuế, địa chỉ xuất hoá đơn / đăng ký kinh doanh, **email nhận hoá đơn** |
| [16 · Sales Chat](../16-sales-chat/README.md) | Thẻ hoá đơn Sale gửi khách |
| [08 · Kiểm thùng & Dán nhãn](../../warehouse/08-packing/README.md) | Mỗi shipment thuộc đúng một đơn (BR-03) — cơ sở để mỗi shipment một hoá đơn |
| [01 · Product Creation](../../warehouse/01-product-creation/README.md) | Nhóm thuế của sản phẩm — nguồn thuế suất của dòng đơn |
| [00 · System Overview](../../00-system-overview/README.md) | Quyền phát hành hoá đơn (§2.3), nhà cung cấp là đối tác ngoài (§2.4), thông báo trong ứng dụng (§6) |
| Nhà cung cấp hoá đơn điện tử (ngoài hệ thống) | Nhận dữ liệu hoá đơn, ký số, nộp cơ quan thuế, cấp số, trả XML / PDF; gửi email hoá đơn (⚠️ G11) |

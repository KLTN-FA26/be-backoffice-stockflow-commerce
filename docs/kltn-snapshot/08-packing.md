# 08 — Kiểm thùng & Dán nhãn giao hàng (Outbound Check & Labeling)

## 1. Mục đích (Purpose)

Kiểm lần cuối các **thùng thành phẩm (LPN)** đã [lấy](../07-picking/README.md) cho đơn — thùng lấy thẳng về khu xuất hàng (`DISPATCH`) hoặc chuyển từ **khu chờ xuất (`STAGING`)** sang. Sau đó **dán nhãn giao hàng** lên từng thùng và **gom các thùng thành shipment** để bàn giao [Shipping](../09-shipping/README.md).

Module đảm bảo: **đúng đơn – đúng SKU – đủ số thùng – mỗi thùng có kích thước, khối lượng và nhãn giao hợp lệ**. Đây là **chốt kiểm soát cuối** trước khi hàng rời kho.

> Đã chốt 2026-11-04: thành phẩm về kho đã được đơn vị sản xuất **đóng thùng sẵn** và chỉ xuất **nguyên thùng** ([07](../07-picking/README.md)). **Thùng LPN chính là kiện giao**: kho **không đóng lại hàng** — không chọn loại kiện, không cân đo, không niêm phong, không mở bộ kiện. Kích thước và khối lượng của thùng lấy từ **quy cách thùng** khai báo cho SKU ([01](../01-product-creation/README.md)). SKU in theo mẫu của khách đã mang thiết kế ([12](../../ecommerce/12-product-design/README.md)), nên chỉ kiểm **đúng SKU / đủ số thùng**. Thư mục giữ tên `08-packing`.

> **Đã chốt 2026-11-05:** không có khu kiểm thùng riêng (bỏ loại khu `PACKING`). Kiểm thùng & dán nhãn làm **tại khu xuất hàng (`DISPATCH`)**: thùng lấy xong đưa thẳng về đây, quét kiểm và dán nhãn tại chỗ, gom shipment, chờ xe ([09](../09-shipping/README.md)). Quy trình, trạng thái phiên kiểm thùng và thùng giao giữ nguyên. Khác với **khu chờ xuất (`STAGING`)** — nơi giữ thùng của đơn chưa được phép xuất, chưa trừ tồn ([07](../07-picking/README.md) §1).

> **Đã chốt 2026-11-05:** mọi thùng của một SKU đúng **số cái chuẩn / thùng** ([03](../03-receipt/README.md) BR-13), nên mọi thùng có **cùng kích thước và cùng khối lượng thùng đầy** theo quy cách thùng; không có thùng nhỏ hơn chuẩn, không tính khối lượng riêng cho từng thùng. Xem [open-questions B24, E14](../../open-questions/README.md).

---

## 2. Actor liên quan

| Actor | Vai trò |
|-------|---------|
| **Nhân viên kho (kiểm thùng)** | Bắt đầu phiên kiểm thùng, quét LPN từng thùng, loại thùng hư hỏng, in & dán nhãn giao hàng, in lại nhãn hỏng, hoàn tất phiên. **Chỉ người bắt đầu phiên** được thao tác tiếp. |
| **Quản lý kho (Warehouse Manager)** — của kho xuất | **Cho chuyển cả tác vụ** của đơn từ khu chờ xuất sang khu xuất hàng ([07](../07-picking/README.md) §4.3); xử lý khi thiếu thùng (phân bổ lại — [07](../07-picking/README.md) §4.4); thao tác thay nhân viên trên mọi phiên; cách ly thùng hư hỏng ([20](../20-inventory-control/README.md) §4.8); nhận cảnh báo đợt thanh toán `BEFORE_DELIVERY` chưa thu, kèm **thông báo trong ứng dụng** khi hoàn tất kiểm thùng (§4.4 bước 9). |
| **Nhân viên Sale (Sales Staff)** | Cho phép giao một phần; quyết định với khách khi thiếu thùng mà không phân bổ lại được — gửi thẻ "Đơn thiếu N thùng", khách chọn, Sale thực hiện ([17](../../ecommerce/17-order-management/README.md) §4.14); treo đơn lý do `ADDRESS` khi địa chỉ giao không hợp lệ; nhắc khách thanh toán đợt `BEFORE_DELIVERY` ([17](../../ecommerce/17-order-management/README.md)); nhận **thông báo trong ứng dụng** khi đơn hoàn tất kiểm thùng mà còn đợt `BEFORE_DELIVERY` chưa thu (§4.4 bước 9). |
| **Hệ thống** | Chỉ mở phiên khi đã lấy hàng xong. Lấy kích thước, khối lượng, cờ cho phép xoay của thùng từ quy cách thùng của SKU. Tính khối lượng quy đổi. Gom thùng thành shipment. **Khoá huỷ đơn, đổi địa chỉ giao** khi thùng đầu tiên của đơn được dán nhãn ([17](../../ecommerce/17-order-management/README.md)). Cảnh báo đợt `BEFORE_DELIVERY` chưa thu; gửi **thông báo trong ứng dụng** cho Quản lý kho của kho xuất và Sale phụ trách đơn (§4.4 bước 9). |

---

## 3. Input / Output

### Input

| Trường | Mô tả | Bắt buộc |
|--------|-------|----------|
| Thùng đã lấy của đơn | Phần lấy hàng của task đã `Picked` ([07](../07-picking/README.md)); các thùng LPN nằm ở khu xuất hàng — lấy thẳng, hoặc đã chuyển từ khu chờ xuất | Có |
| Số liệu quét | **Mã LPN** của từng thùng | Có |
| **Quy cách thùng của SKU** | Số cái chuẩn / thùng, kích thước D × R × C (cm), khối lượng thùng đầy (kg), cờ cho phép xoay (của Inventory Item) — khai báo ở [01](../01-product-creation/README.md) | Có |
| Thông tin giao hàng của đơn | Người nhận, điện thoại, địa chỉ giao ([17](../../ecommerce/17-order-management/README.md)); địa chỉ kho gửi / hoàn hàng ([06](../06-warehouse-map-slotting/README.md)) | Có |

### Output

| Kết quả | Dùng bởi |
|---------|----------|
| **Thùng giao (outbound carton)** — định danh bằng mã LPN; SKU, lô, số lượng, kích thước, khối lượng thực & quy đổi, cờ cho phép xoay | 09 Shipping (kế hoạch chuyến xe) |
| **Nhãn giao hàng** — in cho từng thùng đã kiểm, dán lên thùng cạnh nhãn LPN | Quét khi xếp xe, bàn giao |
| **Shipment** `Ready to Dispatch` — các thùng đã dán nhãn của lần hoàn tất, mã `<mã đơn>-S<n>` | 09 Shipping |
| **Cảnh báo đợt `BEFORE_DELIVERY` chưa thu** khi hoàn tất | Nhân viên kho, Quản lý kho, Sale |
| **Thông báo trong ứng dụng** (hộp thông báo — [00 §6](../../00-system-overview/README.md)) về đợt `BEFORE_DELIVERY` chưa thu, gửi khi hoàn tất | Mọi Quản lý kho của kho xuất; Sale phụ trách khách của đơn (quy tắc chung — [18](../../ecommerce/18-customer-information/README.md) BR-20, *2026-11-28*) |
| Cập nhật đơn: `Packed` (đã kiểm đủ thùng & dán nhãn) / `Partially Fulfilled` | 17 Order Management |

---

## 4. Luồng nghiệp vụ từng bước (Step-by-step)

### 4.1. Bắt đầu

1. **Hàng chờ kiểm** — đơn có phần lấy hàng `Picked`, thùng đã ở khu xuất hàng:
   - đơn lấy thẳng về `DISPATCH`; hoặc
   - đơn có thùng giữ ở khu chờ xuất, đã được Quản lý kho cho chuyển cả tác vụ sang khu xuất hàng ([07](../07-picking/README.md) §4.3).

   Đơn còn `Awaiting Stock` chỉ hiện khi Sale đã **cho phép giao một phần** (giao trước phần đã có).
2. **Bắt đầu** — nhân viên kho bấm bắt đầu → phiên `In Progress`, ghi người bắt đầu. Từ đây **chỉ người đó** (hoặc Quản lý kho) thao tác.

### 4.2. Quét kiểm thùng

3. **Quét LPN từng thùng** — hệ thống kiểm thùng **đã được lấy cho chính task này** (dòng lấy hàng `Picked`), đúng SKU của dòng đơn và chưa được kiểm. Hợp lệ → thùng `Checked`.
   - Thùng không thuộc đơn này, hoặc LPN không đọc được → từ chối, báo Quản lý kho.
   - Quét lại thùng đã kiểm không ghi thêm.
   - Số cái trong thùng là số cái chuẩn / thùng của SKU; **không mở thùng để đếm**.
4. **Thùng hư hỏng bên ngoài** (móp, rách, ướt) → nhân viên **loại thùng** khỏi đơn → thùng `Removed`. Thùng vào hàng chờ cất lại của [07](../07-picking/README.md) §4.5 và được cất nguyên thùng vào khu `QUARANTINE` ([20](../20-inventory-control/README.md) §4.8). Phần thiếu của dòng đơn xử lý như thiếu hàng ([07](../07-picking/README.md) §4.4) hoặc giao một phần; không phân bổ lại được thì khách chọn hướng trên thẻ "Đơn thiếu N thùng" ([17](../../ecommerce/17-order-management/README.md) §4.14) *(✅ 2026-11-28)*.
   - **Lịch sử đơn:** mỗi lần kho loại thùng, lịch sử đơn có thêm một dòng *"Kho loại thùng LPN… (hư hỏng) – giao một phần"* (đơn đã cho giao một phần) hoặc *"… – đơn treo, chờ Sale quyết"* (đơn bị treo), kèm ghi chú của kho; nhân viên thấy, khách không thấy *(Quyết định 28/11/2026, WF4-F2C)*.
   - **Đơn chưa cho giao một phần:** loại thùng **treo đơn lý do `INVENTORY`** ngay lúc loại ([07](../07-picking/README.md) §4.4 bước 9); quản lý kho phân bổ lại thùng thay thế thì đơn tự gỡ treo. Khi Sale **cho phép giao một phần** mà đơn đang treo **chỉ vì thùng bị loại** (không còn dòng lấy hàng thiếu / báo thiếu, không treo vì lý do nào khác), hệ thống **tự gỡ treo** — ghi vào lịch sử đơn, đơn về đúng trạng thái trước khi treo — để dán nhãn và hoàn tất một phần tiếp được *(Quyết định 28/11/2026, WF4-F2)*. Đơn treo vì lý do khác, hoặc còn dòng thiếu, thì giữ nguyên treo.
   - **Đơn đã cho giao một phần:** loại thùng **không treo đơn** — chỉ ghi lại việc loại (người loại, lúc nào, ghi chú — trên thùng, trong nhật ký thao tác và thành một dòng của lịch sử đơn); kho dán nhãn và hoàn tất một phần ngay, phần thiếu giao sau *(Quyết định 28/11/2026, WF4-F2B)*.

### 4.3. Dán nhãn giao hàng

5. **Kích thước & khối lượng** — khi in nhãn, hệ thống ghi cho thùng `Checked` theo **quy cách thùng của SKU** ([01](../01-product-creation/README.md)): kích thước D × R × C, khối lượng thùng đầy, cờ cho phép xoay — giống nhau cho mọi thùng của SKU (§1). Tính **khối lượng quy đổi** = D × R × C / 6.000 (BR-09). SKU thiếu quy cách thùng → không in được nhãn (BR-07).
6. **In nhãn giao hàng** — cho từng thùng hoặc cả loạt thùng `Checked`. Nhãn gồm: mã đơn, mã LPN (mã vạch), SKU, số cái trong thùng, khối lượng, người nhận, điện thoại, địa chỉ giao, kho gửi / địa chỉ hoàn hàng, ký hiệu dễ vỡ / không xoay. Nhân viên **dán nhãn lên thùng** → thùng `Labeled`. Nhãn LPN giữ nguyên; mã kiện ở các bước sau chính là mã LPN.
   - Các **chú thích cố định** trên nhãn giao hàng (tên từng trường) ghi **song ngữ: tiếng Việt trước, tiếng Anh sau** *(✅ Đã chốt 2026-11-19)*.
7. **Khoá đơn khi dán nhãn** — khi **thùng đầu tiên** của đơn được dán nhãn giao hàng, đơn **không huỷ được, không đổi địa chỉ giao** nữa ([17](../../ecommerce/17-order-management/README.md)); thông tin trên nhãn vì thế không thay đổi. Nhãn rách, mất → **in lại** theo mã LPN; nhãn cũ vô hiệu.

### 4.4. Hoàn tất

8. **Hoàn tất kiểm thùng** — hệ thống kiểm theo thứ tự:
   1. mọi thùng của phần lấy hàng đã `Labeled` hoặc `Removed`;
   2. có ít nhất một thùng `Labeled`;
   3. thiếu thùng so với dòng đơn **trong đợt giao của task** (thùng bị loại, dòng lấy hàng bị thiếu) thì phải chọn **giao một phần** kèm **ghi chú**, và đơn phải được Sale cho phép giao một phần. Các thùng thuộc đợt giao sau không tính là thiếu ([17](../../ecommerce/17-order-management/README.md) BR-29).

   Các thùng `Labeled` của lần hoàn tất gom thành **một shipment** `Ready to Dispatch`:
   - đủ thùng → phiên `Completed`, đơn `Packed`;
   - một phần → phiên vẫn `In Progress`, đơn `Partially Fulfilled`. Phần còn lại kiểm tiếp khi thùng được lấy bổ sung ([07](../07-picking/README.md) §4.3).
9. **Cảnh báo thanh toán** — nếu hợp đồng của đơn còn **đợt `BEFORE_DELIVERY` chưa thu đủ** ([15](../../ecommerce/15-payment/README.md)), kết quả hoàn tất kèm **cảnh báo số tiền** (không chặn). Đồng thời hệ thống gửi **thông báo trong ứng dụng** (hộp thông báo — [00 §6](../../00-system-overview/README.md)) cho **Quản lý kho của kho xuất** và **Sale phụ trách khách** của đơn *(✅ Đã chốt 2026-11-19; người nhận phía Sale theo quy tắc chung từ 2026-11-28 — [00 §6](../../00-system-overview/README.md))*. Bàn giao vẫn được, [09](../09-shipping/README.md) chỉ cảnh báo lại tới khi đợt đó đã thu *(Quyết định 02/12/2026)*.
10. Shipment nằm tại khu xuất hàng (`DISPATCH`), chờ bàn giao → [Shipping](../09-shipping/README.md). **Mọi đơn giao nguyên chuyến**, nên shipment đi tiếp vào kế hoạch xếp hàng lên xe (Load Planning) ở [09](../09-shipping/README.md) *(✅ Đã chốt 2026-11-05: bỏ gửi kiện qua hãng)*.

---

## 5. Trạng thái / Vòng đời (Lifecycle)

### 5.1. Phiên kiểm thùng (theo đơn)

| Trạng thái | Ý nghĩa | Chuyển tiếp cho phép | Ai thực hiện |
|------------|---------|----------------------|--------------|
| `Pending` | Chờ lấy hàng xong / chờ bắt đầu | → `In Progress`, → `Cancelled` | Nhân viên kho |
| `In Progress` | Đang quét kiểm & dán nhãn; chỉ người bắt đầu (hoặc Quản lý kho) thao tác | → `Completed` (hoàn tất đủ), → `In Progress` (hoàn tất một phần), → `Cancelled` | Nhân viên kho |
| `Completed` | Đã kiểm đủ thùng & dán nhãn; mọi thùng đã có shipment | *(cuối)*; → `In Progress` **chỉ khi** một shipment `Ready to Dispatch` của đơn bị huỷ ([09](../09-shipping/README.md) §5.1), để kiểm các thùng thay thế *(✅ Đã chốt 2026-11-19)* | Nhân viên kho |
| `Cancelled` | Đơn bị huỷ khi **chưa có thùng nào được dán nhãn**; thùng vào hàng chờ cất lại | *(cuối)* | Hệ thống |

```mermaid
stateDiagram-v2
    state "In Progress" as InProgress
    [*] --> Pending
    Pending --> InProgress: Bắt đầu (lấy hàng đã xong)
    InProgress --> InProgress: Hoàn tất một phần
    InProgress --> Completed: Hoàn tất đủ
    Pending --> Cancelled: Đơn huỷ
    InProgress --> Cancelled: Đơn huỷ (chưa thùng nào dán nhãn)
    Completed --> InProgress: Huỷ shipment Ready to Dispatch (kiểm thùng thay thế)
    Completed --> [*]
    Cancelled --> [*]
```

### 5.2. Thùng giao (Outbound carton)

| Trạng thái | Ý nghĩa | Chuyển tiếp cho phép | Ai thực hiện |
|------------|---------|----------------------|--------------|
| `To Check` | Thùng đã lấy cho đơn, đang ở khu xuất hàng, chưa quét kiểm | → `Checked`, → `Removed` | Nhân viên kho |
| `Checked` | Đã quét đúng LPN; chưa ghi kích thước & khối lượng | → `Labeled`, → `Removed` | Nhân viên kho |
| `Labeled` | Đã in & dán nhãn giao hàng; **kích thước & khối lượng được ghi cho thùng ở bước này** theo quy cách thùng; gom vào shipment khi hoàn tất | → `Removed` (thùng hư hỏng, khi chưa thuộc shipment) | Nhân viên kho |
| `Removed` | Bị loại khỏi đơn (hư hỏng; hoặc đơn huỷ khi chưa thùng nào dán nhãn); nhãn giao (nếu có) bị huỷ; thùng vào hàng chờ cất lại | *(cuối)* | Nhân viên kho / Hệ thống |

```mermaid
stateDiagram-v2
    [*] --> ToCheck: Thùng đã lấy về khu xuất hàng
    ToCheck --> Checked: Quét đúng LPN
    Checked --> Labeled: In và dán nhãn giao hàng
    ToCheck --> Removed: Loại thùng / đơn huỷ
    Checked --> Removed: Loại thùng / đơn huỷ
    Labeled --> Removed: Loại thùng hư hỏng (chưa thuộc shipment)
    Labeled --> [*]: Gom vào shipment (09)
    Removed --> [*]
```

> Sau khi vào shipment, vòng đời của thùng theo shipment ở [09](../09-shipping/README.md).

---

## 6. Ràng buộc nghiệp vụ (Business Rules) & Edge case

### Business rules

- **BR-01:** Chỉ kiểm thùng khi phần lấy hàng của task đã `Picked` và thùng đã ở khu xuất hàng (thùng ở khu chờ xuất phải được chuyển sang trước — [07](../07-picking/README.md) BR-11). Hoàn tất khi thiếu thùng chỉ được nếu đơn **cho phép giao một phần**, kèm ghi chú.
- **BR-02:** **Thùng LPN là kiện giao.** Kho không mở thùng, không đóng lại hàng, không gộp nhiều thùng thành một kiện. Không chọn loại kiện, không cân đo, không niêm phong tại kho.
- **BR-03:** Mỗi thùng và mỗi shipment chỉ thuộc **một đơn**.
- **BR-04:** **Khoá đơn từ thùng đầu tiên dán nhãn.** Từ khi thùng đầu tiên của đơn được dán nhãn giao hàng, đơn không huỷ được, không đổi địa chỉ giao ([17](../../ecommerce/17-order-management/README.md)). Đơn bị huỷ trước mốc đó → phiên `Cancelled`, thùng → `Removed`, thùng vào hàng chờ cất lại ([07](../07-picking/README.md) §4.5).
- **BR-05:** Chỉ thùng **đã lấy cho chính task đó** mới được kiểm; mỗi thùng kiểm một lần; quét lại không ghi thêm.
- **BR-06:** Chỉ **người bắt đầu phiên** thao tác trên phiên đó; Quản lý kho được thao tác thay.
- **BR-07:** **Kích thước & khối lượng thùng lấy từ quy cách thùng của SKU** ([01](../01-product-creation/README.md)); không nhập tay tại kho. SKU thiếu quy cách thùng thì không in được nhãn và không hoàn tất được tới khi quy cách được bổ sung. Đây là đầu vào của nhãn, bàn giao và kế hoạch xếp hàng ([09](../09-shipping/README.md)).
- **BR-08:** Nhãn giao hàng chỉ in cho thùng đã `Checked`. Nhãn rách / mất được in lại theo mã LPN, nhãn cũ vô hiệu; thùng không quét được nhãn bị chặn khi xếp xe / bàn giao ([09](../09-shipping/README.md)).
- **BR-09:** Khối lượng quy đổi = D × R × C (cm) / 6.000 (hệ số cấu hình được).
- **BR-10:** Kiểm thùng **không trừ tồn**: tồn đã trừ khi lấy thùng sang khu xuất hàng, hoặc khi chuyển cả tác vụ từ khu chờ xuất sang khu xuất hàng ([07](../07-picking/README.md)).
- **BR-11:** Đợt thanh toán `BEFORE_DELIVERY` chưa thu **không chặn kiểm thùng**, chỉ sinh cảnh báo khi hoàn tất; bàn giao ([09](../09-shipping/README.md)) cũng chỉ cảnh báo, không chặn *(Quyết định 02/12/2026)*.

### Edge case

| Tình huống | Hướng xử lý |
|------------|-------------|
| Thiếu thùng so với dòng đơn (lấy sót, dòng lấy hàng `Short`) | Không hoàn tất đủ được. Đơn cho phép giao một phần → hoàn tất một phần kèm ghi chú; nếu không → xử lý thiếu ở [07](../07-picking/README.md) |
| Thùng hư hỏng bên ngoài khi kiểm | Loại thùng (`Removed`); cất nguyên thùng vào khu `QUARANTINE` ([20](../20-inventory-control/README.md)); xử lý như thiếu hàng. Đơn chưa cho giao một phần: đơn treo `INVENTORY`, Sale cho phép giao một phần thì tự gỡ treo; đơn đã cho giao một phần: không treo, chỉ ghi việc loại (§4.2 bước 4) |
| Quét thùng không thuộc đơn / LPN lạ | Hệ thống từ chối; báo Quản lý kho kiểm lại phần lấy hàng ([07](../07-picking/README.md)) và tồn ([20](../20-inventory-control/README.md)) |
| Nhãn LPN rách, không quét được | Quản lý kho in lại nhãn LPN theo mã ([03](../03-receipt/README.md)), rồi quét kiểm |
| Nhân viên khác muốn làm tiếp phiên của người đã bắt đầu | Bị chặn; Quản lý kho làm thay hoặc phân công lại |
| Khách muốn huỷ đơn hoặc đổi địa chỉ sau khi thùng đầu tiên đã dán nhãn | Bị chặn (BR-04); Sale xử lý với khách theo [17](../../ecommerce/17-order-management/README.md) |
| SKU chưa khai báo quy cách thùng | Không in được nhãn; Quản lý kho bổ sung quy cách thùng ở [01](../01-product-creation/README.md) rồi in |
| Kích thước thực của thùng khác quy cách khai báo | Quản lý kho sửa quy cách thùng ở [01](../01-product-creation/README.md); thùng đã kiểm dùng quy cách mới khi in lại nhãn / lập kế hoạch xe |
| Đơn còn chờ hàng từ Đơn sản xuất (`Awaiting Stock`) | Chỉ kiểm & giao trước phần đã có khi Sale cho phép giao một phần; nếu không, Quản lý kho giữ thùng ở khu chờ xuất hoặc chờ đủ hàng ([07](../07-picking/README.md)) |
| Địa chỉ giao không hợp lệ | Phát hiện trước khi dán nhãn: Sale treo đơn lý do `ADDRESS` ([17](../../ecommerce/17-order-management/README.md)), liên hệ khách sửa rồi gỡ treo. Đã dán nhãn: không đổi được; xử lý theo kết quả giao ([09](../09-shipping/README.md)) |
| Đơn đang treo (On Hold, mọi lý do) khi kiểm thùng | Vẫn **bắt đầu phiên và quét kiểm** được; chỉ **chặn dán nhãn giao hàng và hoàn tất kiểm thùng** cho tới khi Sale gỡ treo ([17](../../ecommerce/17-order-management/README.md) §4.9). Hàng chờ kiểm thùng vẫn hiện đơn treo, kèm **lý do treo** và người gỡ treo (Sale) — không ẩn đơn *(Quyết định 25/11/2026, WF4-K2)* |
| Hợp đồng còn đợt `BEFORE_DELIVERY` chưa thu | Hoàn tất vẫn được, kèm cảnh báo; bàn giao vẫn được, chỉ cảnh báo tới khi đợt đó đã thu |

---

## 7. Liên kết với các module khác

| Module | Quan hệ |
|--------|---------|
| [07 · Picking](../07-picking/README.md) | Task `Picked` mở phiên kiểm thùng; thùng lấy thẳng về `DISPATCH` hoặc chuyển từ khu chờ xuất; lấy bổ sung cho đơn giao một phần; thùng bị loại / đơn huỷ (trước khi dán nhãn) → hàng chờ cất lại |
| [09 · Shipping](../09-shipping/README.md) | Nhận shipment `Ready to Dispatch` (thùng LPN, kích thước, khối lượng, cờ xoay, nhãn giao) để lập kế hoạch xếp hàng lên xe — mọi đơn giao nguyên chuyến |
| [01 · Product Creation](../01-product-creation/README.md) | Quy cách thùng của SKU: số cái chuẩn / thùng, kích thước, khối lượng thùng đầy, cờ cho phép xoay |
| [17 · Order Management](../../ecommerce/17-order-management/README.md) | Đơn `Packed` / `Partially Fulfilled`; giao một phần do Sale quyết; thông tin giao hàng in trên nhãn; thùng đầu tiên dán nhãn là mốc hết huỷ và khoá địa chỉ giao |
| [15 · Payment](../../ecommerce/15-payment/README.md) | Cảnh báo đợt `BEFORE_DELIVERY` của hợp đồng chưa thu khi hoàn tất |
| [20 · Inventory Control](../20-inventory-control/README.md) | Thùng LPN; thùng hư hỏng cách ly ở khu `QUARANTINE` |
| [03 · Receipt](../03-receipt/README.md) | Nhãn LPN cấp khi nhập kho; in lại nhãn LPN |
| [06 · Warehouse Map & Slotting](../06-warehouse-map-slotting/README.md) | Khu xuất hàng `DISPATCH` (kiểm & dán nhãn, gom shipment, chờ xe), khu chờ xuất `STAGING`; địa chỉ kho in trên nhãn |
| [00 · System Overview §5](../../00-system-overview/README.md) | Bước 2 của luồng Fulfillment |

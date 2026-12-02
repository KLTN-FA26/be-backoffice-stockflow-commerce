# 09 — Giao hàng cho đơn vị vận chuyển (Shipping)

## 1. Mục đích (Purpose)

Bàn giao các **shipment** đã [kiểm thùng & dán nhãn giao hàng](../08-packing/README.md) cho **đơn vị vận chuyển ngoài (external carrier / 3PL)** bằng **giao nguyên chuyến (Full Truckload – FTL)**: thuê nguyên xe tải hoặc container của hãng. Mọi đơn đều đi qua **kế hoạch xếp hàng 3D (Load Planning)** để biết cần loại xe nào, bao nhiêu chiếc, mỗi kiện đặt ở đâu; mỗi xe là một **chuyến bàn giao (Load)** có **mã chuyến nội bộ**, **mã vận đơn** của hãng, quét kiện và ký biên bản. Sau đó **Quản lý kho** ghi **mốc hành trình** và **kết quả giao** (thành công / thất bại / hoàn về kho) khi hãng báo lại *(Quyết định 02/12/2026)*.

**Kiện (package)** trong module này là **thùng thành phẩm LPN** do đơn vị sản xuất đóng sẵn ([08](../08-packing/README.md) BR-02): mã kiện là mã LPN; kích thước, khối lượng, cờ cho phép xoay lấy từ **quy cách thùng** của SKU ([01](../01-product-creation/README.md)). Kho không đóng lại hàng.

**Đơn vị vận chuyển là bên thứ ba và nằm ngoài hệ thống.** Kho **đặt xe với hãng ngoài hệ thống**, rồi **khai báo tay** trong hệ thống: hãng, **giá đã thoả thuận**, biển số, tài xế (tên, điện thoại), **mã vận đơn**. Hệ thống **không gọi API của hãng** và **không nhận webhook** của hãng; mốc hành trình và kết quả giao do Quản lý kho ghi khi hãng báo lại (điện thoại, tin nhắn… ngoài hệ thống) *(Quyết định 02/12/2026)*. Từ lúc bàn giao tới lúc có kết quả giao, kiện do hãng chịu trách nhiệm.

> ✅ Đã chốt 2026-11-05: chỉ còn **giao nguyên chuyến** (bỏ hình thức gửi kiện qua hãng); thêm **cấu hình kết nối hãng**, **mã chuyến nội bộ**, **mã vận đơn theo chuyến**, **nhận trạng thái giao qua webhook** và **mốc hành trình**. Thay quyết định cũ "không tích hợp API hãng, không lấy mã vận đơn, không theo dõi hành trình" ([open-questions](../../open-questions/README.md) E1, E4). *(Phần cấu hình kết nối hãng và webhook bỏ — Quyết định 02/12/2026, xem mốc cuối.)*
>
> ✅ Đã chốt 2026-11-06: thêm kiểu kết nối **tích hợp API đặt xe** cho hãng thuê xe theo chuyến có API (ví dụ đơn vị vận chuyển xe tải / van nội thành, một xe chạy nhiều điểm giao). **Mỗi chuyến = một đơn đặt xe ở hãng**: điểm lấy hàng là kho xuất, mỗi **điểm giao là một shipment**; mã đơn ở hãng là **mã vận đơn của chuyến**; kết quả giao về **theo từng điểm giao**. Hệ thống tạo đơn ở hãng khi **ghi nhận đặt xe**, huỷ đơn khi huỷ đặt xe. Các hãng khác (nguyên chuyến liên tỉnh, container) giữ cách kết nối cũ, chạy song song ([open-questions](../../open-questions/README.md) E1, E24–E26). *(Bỏ cả kiểu kết nối này — Quyết định 02/12/2026, xem mốc cuối.)*
>
> ✅ Chốt lại 2026-11-29 (ước tính tải thuộc kho — thay "Sale / Quản lý kho ước tính tải" của §4.0): **ước tính tải theo đơn** do **Quản lý kho của kho xuất** làm, cho **cả đơn** hoặc **từng đợt giao**; Sale **không còn** ước tính, ước tính thử hay xem ước tính — Sale vẫn **chọn kho xuất** ở [17](../../ecommerce/17-order-management/README.md). Sale đổi kho xuất thì ước tính hiện hành **hết hiệu lực**, phải ước tính lại (§4.0, BR-30). Báo giá có ô **"Ước lượng vận chuyển"** nội bộ cho Sale dùng chung **lõi xếp xe** của module này, nhưng không tạo ước tính tải hay kế hoạch xe ~~và không tính phí~~ ([14](../../ecommerce/14-cart-and-order/README.md) BR-34). ~~Phí vận chuyển vẫn do Sale nhập (BR-07).~~ *(✅ Chốt lại 2026-12-01: ô này thành **ước tính ngân sách vận chuyển**, gợi ý phụ phí theo thùng — xem mốc 2026-12-01 bên dưới.)*
>
> ✅ Chốt lại 2026-12-01 (chủ dự án — hàng hoàn không do lỗi hãng, [open-questions D58](../../open-questions/README.md)) — thay "Sau hoàn hàng" của 2026-11-19 (§4.3 bước 4) **cho mọi hàng hoàn không do lỗi hãng** (mọi lý do trừ `LOST`, `DAMAGED` — kể cả `OTHER` và không có lý do): hãng báo hoàn hàng thì đợt sau của đơn không release; hàng hoàn nhập lại qua phiếu Hàng hoàn như cũ nhưng **phiếu chỉ nhập hàng** — không động tới tiền, không đóng số lượng trên đơn; xác nhận phiếu → **đơn treo `DELIVERY_FAILED`**; Sale quyết định **giao lại riêng** (shipment mới cùng đơn, cùng đợt), **giao kèm đợt sau** (đợt sau release được ngay, xuất từ kho đang giữ hàng hoàn; release cùng lúc; hàng hoàn đi trong kế hoạch xếp xe của đợt đó, trên **một xe chở đợt đó** — đợt dùng được nhiều xe; đi riêng chỉ khi Sale cho giao một phần) — cả hai chỉ sau khi kho nhận hàng, bắt buộc nhập **phí giao lại** (0 được) — hoặc **chấm dứt** ([17](../../ecommerce/17-order-management/README.md) §4.15). Lỗi do hãng (`LOST`, `DAMAGED`) giữ luật cũ (BR-31). *Trạng thái triển khai: backend đã làm (PR #540, #541 của repo backend, đã merge vào develop ngày 01/12/2026).*
>
> ✅ Đã chốt 2026-12-01 (chủ dự án — phí vận chuyển theo ngân sách xe, [open-questions D59–D63](../../open-questions/README.md)): **ước tính ngân sách vận chuyển** của báo giá chạy lõi xếp xe của module này theo từng đợt và lấy giá thuê xe trong danh mục loại xe ([14](../../ecommerce/14-cart-and-order/README.md) BR-34; *Quyết định 02/12/2026: bỏ giá Ahamove*); ngân sách / thùng theo thể tích chỉ lưu trên dòng báo giá. Khi đặt xe, hệ thống **lưu giá đặt** (hãng tích hợp API: giá hãng ước tính lúc đặt; hãng khác: Dispatch Staff nhập giá đã thoả thuận, chưa VAT) và so với **ngân sách chuyến** — phần ngân sách của số hàng trên xe, chia theo thể tích (BR-32); giá vượt ngân sách chuyến **từ ngưỡng trở lên** (mặc định 10%) thì **chặn đặt xe** tới khi **Quản lý kinh doanh** duyệt (BR-33). **Công tắc "cho ghép đơn trên xe"** do Admin bật tắt, **mặc định tắt**: khi tắt, một kế hoạch chỉ gồm hàng của **một khách tới một địa chỉ** (BR-34). Có **báo cáo lãi lỗ vận chuyển**: phí thu khách so với cước đã đặt (BR-07). *(Quyết định 02/12/2026: bỏ ngân sách chuyến, duyệt vượt ngân sách và báo cáo lãi lỗ vận chuyển; giữ ước tính ngân sách vận chuyển trên báo giá, giá đặt xe do kho nhập và công tắc ghép đơn — xem mốc cuối.)*
>
> **Quyết định 02/12/2026 (chủ dự án — giao hàng khai báo tay):** hệ thống **không tích hợp hãng vận chuyển** — không gọi API hãng (đặt xe, huỷ đơn, ước tính giá, hỏi trạng thái), không nhận webhook, không nhập kết quả giao từ file. Kho đặt xe ngoài hệ thống rồi ghi nhận tay: hãng, **giá đã thoả thuận chưa VAT (bắt buộc)**, biển số, tài xế, mã vận đơn (nhập tay hoặc từ file mẫu; **vẫn bắt buộc trước khi ký bàn giao**). Danh mục hãng chỉ còn mã, tên, người liên hệ, điện thoại, trạng thái; hãng Ahamove trở thành một hãng như mọi hãng. **Mốc hành trình** giữ, do **Quản lý kho** ghi tay (§4.5); **kết quả giao** do Quản lý kho ghi tay từng shipment (§4.3). Bỏ ngân sách chuyến và duyệt vượt ngân sách (kể cả ngưỡng), bỏ màn **báo cáo lãi lỗ vận chuyển** — giá đặt xe vẫn lưu theo chuyến, xem ở trang chuyến và trang đơn. Bỏ gợi ý phí giao lại từ giá thuê: giao lại là đặt một xe mới, giá là giá đặt xe đó. Ước tính tải, ước tính thử và danh mục loại xe **giữ** để kho biết cần thuê xe gì; **ước tính ngân sách vận chuyển trên báo giá** (lõi xếp xe + giá thuê xe + % dự phòng) cũng **giữ**, chỉ bỏ giá hãng ước tính làm nguồn giá ([open-questions E28, E29](../../open-questions/README.md)).

Đây là **bước cuối của luồng Fulfillment trong phạm vi kho**. Sau khi giao thành công, [Order Management](../../ecommerce/17-order-management/README.md) tự hoàn tất đơn.

**Ai giao, giao thế nào** *(Đã chốt 2026-11-04; vai trò cập nhật 2026-11-05 — chỉ giao nguyên chuyến; cập nhật 02/12/2026 — kết quả giao do Quản lý kho ghi tay)*:

| Bước | Ai làm | Làm thế nào |
|------|--------|-------------|
| Lập kế hoạch xếp xe | **Dispatch Staff** / Quản lý kho | Lập kế hoạch xếp hàng 3D từ các shipment ở khu xuất hàng, chốt kế hoạch; mỗi xe sinh một chuyến bàn giao có **mã chuyến nội bộ** (§4.2); *(✅ 2026-12-01)* công tắc ghép đơn tắt thì một kế hoạch chỉ gồm hàng của một khách tới một địa chỉ (BR-34) |
| Chọn hãng & đặt xe | **Dispatch Staff** / Quản lý kho | Đặt xe với hãng (`Active`) theo kế hoạch đã chốt (**ngoài hệ thống**), **gửi hãng mã chuyến nội bộ** (in trên phiếu đặt xe), ghi nhận đặt xe trong hệ thống kèm **giá đã thoả thuận** (§4.1, §4.2) *(Quyết định 02/12/2026)* |
| Có mã vận đơn | Dispatch Staff, Quản lý kho | Nhân viên **nhập tay** từng chuyến hoặc **nhập hàng loạt từ file** (§4.4), kèm biển số, tài xế *(Quyết định 02/12/2026)* |
| Bàn giao tại kho | **Dispatch Staff** ↔ tài xế / đại diện hãng | Quét từng kiện lên xe, ký biên bản bàn giao. **Bị chặn nếu chuyến chưa có mã vận đơn** (BR-23); đợt thanh toán `BEFORE_DELIVERY` chưa thu chỉ **cảnh báo**, không chặn (BR-04) |
| Vận chuyển & giao cho khách | **Đơn vị vận chuyển** (ngoài hệ thống) | Chở tới địa chỉ giao trên đơn, giao cho người nhận của khách; không thu tiền của khách. Hãng báo lại mốc hành trình & kết quả giao cho kho (ngoài hệ thống) |
| Ghi nhận kết quả | **Quản lý kho** (của kho xuất) | Ghi **mốc hành trình** (§4.5) và ghi tay giao thành công / thất bại / hoàn hàng khi hãng báo lại, sửa tay kèm lý do khi hãng báo sai (§4.3) *(Quyết định 02/12/2026)*; hàng hoàn nhập lại kho qua [03](../03-receipt/README.md) (phiếu loại **Hàng hoàn**) |

Doanh nghiệp **không có đội xe riêng**: mọi lần giao đều do đơn vị vận chuyển thuê ngoài thực hiện. Khách thanh toán theo các **đợt của hợp đồng mua bán** bằng chuyển khoản ([15](../../ecommerce/15-payment/README.md)); không có thu hộ khi giao.

> ✅ Đã chốt 2026-11-05: **Module 09 không tính phí vận chuyển thu của khách**: phí này là **dòng phí vận chuyển** trên báo giá / đơn / hợp đồng mua bán (*chốt lại 2026-12-01:* tổng phụ phí theo thùng Sale đặt — [14](../../ecommerce/14-cart-and-order/README.md) BR-20; gợi ý từ ngân sách xe bỏ cùng ước tính trên báo giá — Quyết định 02/12/2026), cộng vào tổng tiền và thu theo các đợt thanh toán ([14](../../ecommerce/14-cart-and-order/README.md) BR-20, [15](../../ecommerce/15-payment/README.md)). Ước tính tải và kế hoạch xếp xe ở đây không sinh ra phí cho khách.

---

## 2. Actor liên quan

| Actor | Vai trò |
|-------|---------|
| **Nhân viên kho / Dispatch Staff** | Lập kế hoạch chuyến xe, xem / chỉnh tay 3D, xác nhận để lại kiện không xếp được, chốt kế hoạch. **Ghi nhận đặt xe** (chọn hãng, gửi hãng mã chuyến nội bộ, in phiếu đặt xe, nhập **giá đã thoả thuận chưa VAT** — bắt buộc, BR-32). **Nhập mã vận đơn** (từ file hoặc nhập tay), biển số, tài xế; đính kèm **file vận đơn**. Bắt đầu xếp xe, quét kiện lên xe, ký bàn giao, dỡ kiện khỏi xe khi cần. *(Quyết định 02/12/2026)* Không còn đặt xe qua API hãng hay gửi yêu cầu duyệt vượt ngân sách. |
| **Quản lý kho (Warehouse Manager)** — của kho xuất | Tất cả việc của Dispatch Staff. Thêm: khai báo **danh mục hãng vận chuyển** (mã, tên, người liên hệ, điện thoại, trạng thái — §4.1) và **danh mục loại xe**; **ước tính tải** cho đơn hoặc từng đợt giao của đơn có kho xuất là kho mình (kể cả ước tính thử từ file Excel — §4.0 bước 6; *✅ Chốt lại 2026-11-29: chỉ Quản lý kho, BR-30*); **huỷ có kiểm soát** kế hoạch / xe đã bắt đầu xếp và **bỏ xe khỏi kế hoạch** (quyền riêng, mặc định gán Quản lý kho và System Admin — BR-14); **sửa mã vận đơn sau khi chuyến rời kho** (kèm lý do); **ghi mốc hành trình** (§4.5) và **ghi tay** giao thành công / giao thất bại / hàng hoàn về (`Returned`) khi hãng báo lại; **sửa tay kết quả giao** kèm lý do khi hãng báo sai *(Quyết định 02/12/2026)*; quyết định hàng hoàn trong khu cách ly ([20](../20-inventory-control/README.md) §4.8). |
| **Hệ thống (Load Planner)** | Tính phương án xếp kiện lên xe / container: số xe từng loại, vị trí & hướng đặt từng kiện, % lấp đầy; dựng mô hình 3D. Ước tính tải và đối chiếu kế hoạch với ước tính. |
| **Đơn vị vận chuyển (Carrier / 3PL)** | Cung cấp xe tải / container theo kế hoạch đã chốt; nhận kiện, vận chuyển, giao cho khách, hoàn hàng về kho — **hoạt động ngoài hệ thống**; không thu tiền của khách. Nhận đặt xe và mã chuyến nội bộ từ kho; báo lại mã vận đơn, thông tin xe, mốc hành trình, kết quả giao cho kho (ngoài hệ thống), kho ghi vào hệ thống *(Quyết định 02/12/2026)*. |
| **Kế toán (Accountant)** | Ghi nhận tiền khách chuyển khoản vào đợt `BEFORE_DELIVERY` của hợp đồng — đợt chưa thu chỉ cảnh báo khi bàn giao, Kế toán thu sau ([15](../../ecommerce/15-payment/README.md)) |
| **Quản trị hệ thống (System Admin)** *(✅ 2026-12-01)* | Bật / tắt **công tắc ghép đơn trên xe** (BR-34) |
| **Nhân viên Sale (Sales Staff)** | ~~Xem **ước tính tải** để tham khảo số xe dự kiến~~ *(✅ Chốt lại 2026-11-29: Sale không ước tính, không xem ước tính tải — BR-30; Sale chọn kho xuất ở [17](../../ecommerce/17-order-management/README.md))*; treo / gỡ treo đơn (ví dụ lý do `ADDRESS`); xử lý khiếu nại giao hàng (CSKH), liên hệ khách khi giao thất bại; *(✅ 2026-12-01)* hàng hoàn không do lỗi hãng: **ghi quyết định cho ca giao thất bại** — giao lại riêng / giao kèm đợt sau (kèm phí giao lại) / chấm dứt ([17](../../ecommerce/17-order-management/README.md) §4.15); gửi khách file vận đơn / POD khi khách xin qua chat ([16](../../ecommerce/16-sales-chat/README.md)) |
| **Khách hàng** | Nhận hàng (hoặc từ chối nhận). Xem trên trang đơn: tên hãng, mã vận đơn, biển số và các mốc hành trình của từng xe ([17](../../ecommerce/17-order-management/README.md)); không xem file vận đơn / POD |

---

## 3. Input / Output

### Input

| Trường | Mô tả | Bắt buộc |
|--------|-------|----------|
| Shipment `Ready to Dispatch` | Sinh khi hoàn tất kiểm thùng ([08](../08-packing/README.md)); gồm các thùng LPN đã kiểm & dán nhãn giao (mã LPN, khối lượng, kích thước, cờ xoay theo quy cách thùng) | Có |
| Tình trạng đợt `BEFORE_DELIVERY` | Các đợt thanh toán mốc `BEFORE_DELIVERY` trong hợp đồng mua bán của đơn và trạng thái thu (`Paid` hay chưa) ([15](../../ecommerce/15-payment/README.md)) | Có (khi bàn giao) |
| **Đơn vị vận chuyển** | Chọn từ **danh mục hãng** (mã, tên, người liên hệ, điện thoại, trạng thái `Active` / `Inactive`) khi ghi nhận đặt xe. Hãng `Inactive` không nhận chuyến mới. | Có (khi đặt xe) |
| **Giá đặt xe** *(✅ 2026-12-01; cập nhật 02/12/2026)* | Theo từng chuyến: **giá đã thoả thuận với hãng, chưa VAT** — Dispatch Staff / Quản lý kho nhập khi ghi nhận đặt xe (BR-32) | Có (khi đặt xe) |
| **Công tắc ghép đơn trên xe** *(✅ 2026-12-01)* | Cấu hình chung, System Admin bật / tắt, **mặc định tắt**; mỗi kế hoạch chụp giá trị lúc lập (BR-34) | Có (cấu hình) |
| Địa chỉ giao & người nhận | Từ đơn hàng | Có |
| Địa chỉ gửi & địa chỉ hoàn hàng | Địa chỉ kho xuất, cũng dùng làm địa chỉ hoàn hàng trên nhãn. ⚠️ Địa chỉ hoàn hàng riêng khai báo ở [06](../06-warehouse-map-slotting/README.md) chưa được dùng | Có |
| **Mã vận đơn & thông tin xe** | Theo từng chuyến: **mã vận đơn** của hãng; biển số, tên tài xế, điện thoại tài xế. Nhập tay hoặc từ **file nhập theo mẫu** (§4.4) | Mã vận đơn: Có (trước khi ký bàn giao) |
| File nhập mã vận đơn | File theo **mẫu của hệ thống** (§4.4) | Không |
| **File vận đơn** | PDF / ảnh / Excel của hãng, đính kèm chuyến | Không |
| Thông tin bàn giao | Người đại diện hãng, **tên tài xế**, biển số xe, điện thoại tài xế (tuỳ chọn), xác nhận đã ký | Có (khi bàn giao) |
| **Mốc hành trình** *(Quyết định 02/12/2026)* | Quản lý kho ghi khi hãng báo lại, **theo chuyến**: **đã lấy hàng** (`PICKED_UP`) hoặc **đang giao** (`IN_TRANSIT`), kèm thời điểm hãng báo (§4.5) | Không |
| **Biên bản giao nhận (Proof of Delivery – POD)** | Ảnh / file biên bản giao nhận khi giao thành công — thường là bản chụp / scan **biên bản giao nhận** hệ thống in cho shipment (§4.2 bước 8), có chữ ký bên nhận; Quản lý kho tải lên khi ghi kết quả | Không |

**Input cho kế hoạch xếp hàng (Load Planning):**

| Trường | Mô tả | Bắt buộc |
|--------|-------|----------|
| **Danh sách kiện cần xếp** | Các shipment `Ready to Dispatch`, **nguyên shipment** (không lấy một phần), cùng một kho. Danh sách kiện trong **file Excel theo mẫu** chỉ dùng để **ước tính thử** ([§4.0](#40-ước-tính-tải-trước-khi-kiểm-thùng), bước 6), **không** dùng để tạo kế hoạch *(Quyết định 02/11/2026, LP2-9)*. | Có |
| **Danh mục loại xe (Vehicle Type)** | Mã, tên, loại (container / xe tải / bán tải), kích thước lòng thùng (mm), phần gia cố góc, kích thước cửa, tải trọng tối đa, **số chiếc sẵn có**, giá thuê (*chốt lại 2026-12-01:* **chưa VAT**; là giá của ước tính ngân sách vận chuyển trên báo giá — [14](../../ecommerce/14-cart-and-order/README.md) BR-34 — và để kho tham khảo khi đặt xe), trạng thái. Cài sẵn container **20DC, 40DC, 40HC, 45HC**. | Có (cấu hình) |
| **Chế độ chọn xe** | Một trong các chế độ ở [§4.2](#42-giao-nguyên-chuyến--lập-kế-hoạch-xếp-hàng-3d-load-planning) | Có (mặc định: *Một loại*) |
| Phân nhóm kiện chính / phụ | Chỉ dùng với chế độ *Ưu tiên + hàng chèn*; đánh dấu hàng chèn **theo từng dòng hàng của đơn** khi tạo kế hoạch (Dispatch Staff hoặc Quản lý kho), mặc định là hàng chính *(✅ Đã chốt 2026-11-19)* | Không |

### Output

| Kết quả | Dùng bởi |
|---------|----------|
| **Chuyến bàn giao (Load)** — một xe của kế hoạch; **mã chuyến nội bộ**; một hãng; danh sách shipment; mã vận đơn, biển số, tài xế; trạng thái (§5.2) | Dispatch Staff, Quản lý kho |
| **Phiếu đặt xe** — mã chuyến nội bộ, hãng, loại xe, kho xuất, sơ đồ xếp (PDF) của xe | Gửi hãng khi đặt xe |
| **Biên bản bàn giao (Manifest)** — danh sách kiện của chuyến; mã chuyến, mã vận đơn; người đại diện hãng, biển số, tài xế; xác nhận đã ký | Đối soát với hãng vận chuyển |
| **Biên bản giao nhận (Delivery note)** *(✅ 2026-11-15)* — in theo **từng shipment** (PDF): mã shipment (kèm mã vạch và QR), mã đơn, số hợp đồng & đợt giao; kho xuất là **bên giao**; khách, địa chỉ giao, người nhận; xe (mã chuyến, hãng, biển số, tài xế, mã vận đơn); từng **SKU kèm tên sản phẩm** với số thùng, số cái, mã LPN; tổng cộng; ô ký **BÊN GIAO (KHO) / TÀI XẾ / BÊN NHẬN** (§4.2 bước 8). Bản đã ký tải lên làm **POD** | Dispatch Staff, Quản lý kho (in, đi theo hàng); tài xế; khách (bên nhận ký) |
| **Cập nhật trạng thái đơn**: `Shipped` → `Delivered` / `Delivery Failed` / `Returned` (hàng hoàn do hãng) / `On Hold` lý do `DELIVERY_FAILED` (hàng hoàn không do lỗi hãng — *✅ 2026-12-01*) | 17 Order Management, 15 Payment (mốc giao hàng của đợt `AFTER_DELIVERY`), [21 E-invoice](../../ecommerce/21-e-invoice/README.md) (shipment `Delivered` sinh hoá đơn nháp; **ngày giao Quản lý kho ghi** theo hãng báo lại là ngày lập hoá đơn — cập nhật 02/12/2026) |
| **Thông tin vận chuyển cho khách** — tên hãng, mã vận đơn, biển số, **mốc hành trình** (đã lấy hàng, đang giao) kèm thời điểm, theo từng xe; kết quả giao của từng shipment | 17 Order Management (trang đơn ở cổng khách), thông báo "đã bàn giao vận chuyển" |
| **Mốc hành trình** — theo chuyến: đã lấy hàng / đang giao, thời điểm hãng báo, người ghi, thời điểm ghi; Quản lý kho ghi (§4.5) | 17 Order Management, Quản lý kho |
| **Kết quả nhập file mã vận đơn** — từng dòng hợp lệ / lỗi kèm lý do / "sẽ ghi đè"; file lưu làm file vận đơn của các chuyến được áp dụng | Dispatch Staff, Quản lý kho |
| **Sự kiện hoàn hàng (RTO – Return To Origin)** kèm lý do thất bại của shipment | 17 Order Management (không do lỗi hãng: treo đơn, mở **ca giao thất bại** — §4.15 của 17, *✅ 2026-12-01*); nhập lại kho qua [03](../03-receipt/README.md) phiếu loại **Hàng hoàn**, vào khu `QUARANTINE` ([20](../20-inventory-control/README.md)) |
| **Ước tính tải** — của cả đơn hoặc một đợt giao: số thùng, thể tích, khối lượng, số xe dự kiến; dòng thiếu quy cách thùng; người và thời điểm ước tính; cờ **hết hiệu lực** khi kho xuất đã đổi | Quản lý kho của kho xuất (tham khảo trước khi kiểm thùng / release) *(✅ Chốt lại 2026-11-29: bỏ Sale)* |
| **Kế hoạch chuyến xe (Load Plan)** — số xe từng loại; toạ độ (x, y, z) & hướng đặt từng kiện; % lấp đầy thể tích & tải trọng từng xe; kiện không xếp được kèm lý do | Dispatch Staff, Quản lý kho |
| **Giá đặt xe** *(✅ 2026-12-01; cập nhật 02/12/2026)* — theo chuyến: giá đã thoả thuận chưa VAT, người nhập, thời điểm (BR-32) | Dispatch Staff, Quản lý kho (trang chuyến); nhân viên xem đơn (trang đơn, theo từng xe chở đơn) |
| **Đối chiếu kế hoạch với ước tính** (số kiện, thể tích, khối lượng, số xe) | Dispatch Staff, Quản lý kho |
| **Mô hình 3D** của từng xe (xem & chỉnh tay được) và **sơ đồ xếp xuất PDF** | Dispatch Staff, tài xế / bốc xếp |

### Dữ liệu tối thiểu cần lưu

| Thực thể | Trường chính |
|----------|--------------|
| `Carrier` | `id`, `code`, `name`, `contact_name`, `phone`, `status` *(Quyết định 02/12/2026)* |
| `VehicleType` | `id`, `code`, `name`, `kind`, `inner_length`, `inner_width`, `inner_height`, `gusset`, `door_width?`, `door_height?`, `max_payload`, `available_count`, `rental_price?`, `status` |
| `LoadPlan` | `id`, `code`, `warehouse_id`, `selection_mode`, `status`, `confirmed_at?`, `dispatched_at?`, `consolidation_allowed` (chụp công tắc ghép đơn lúc lập — BR-34) |
| `LoadPlanVehicle` | `id`, `load_plan_id`, `vehicle_type_id`, `seq`, `volume_fill_pct`, `weight_fill_pct`, `needs_recalculation` |
| `LoadPlacement` | `load_plan_vehicle_id`, `lpn_id` (kiện = thùng LPN), `x`, `y`, `z`, `orientation` |
| `LoadPlanUnplaced` | `load_plan_id`, `lpn_id`, `reason`, `acknowledged` |
| `Load` | `id`, `code` (mã chuyến nội bộ), `warehouse_id`, `load_plan_vehicle_id`, `carrier_id?` (khi đặt xe), `status`, `waybill_no?`, `vehicle_plate?`, `driver_name?`, `driver_phone?`, `carrier_representative?`, `waybill_files[]`, `dispatched_at?`; *(✅ 2026-12-01; cập nhật 02/12/2026)* `booked_price?` (giá đã thoả thuận chưa VAT), `booked_price_at?` (BR-32) |
| `ConsolidationSetting` *(✅ 2026-12-01)* | `consolidation_allowed`, `updated_by`, `updated_at`; nhật ký thay đổi (trước, sau, người, thời điểm, ghi chú) (BR-34) |
| `WaybillChange` | `load_id`, `old_waybill_no?`, `new_waybill_no`, `source` (`FILE` / `MANUAL`), `changed_by?`, `changed_at`, `reason?` |
| `WaybillImport` | `id`, `warehouse_id`, `file`, `uploaded_by`, `uploaded_at`, `rows_total`, `rows_applied`, `rows_rejected` |
| `ShipmentDelivery` | `shipment_id`, `status`, `failure_reason?`, `failure_note?`, `pod_files[]`, `updated_by`, `updated_at`, `correction_reason?` |
| `TrackingMilestone` | `load_id`, `milestone` (`PICKED_UP` / `IN_TRANSIT`), `reported_at` (thời điểm hãng báo), `recorded_by`, `recorded_at`; mỗi loại mốc tối đa một lần mỗi chuyến *(Quyết định 02/12/2026)* |

---

## 4. Luồng nghiệp vụ từng bước (Step-by-step)

### 4.0. Ước tính tải (trước khi kiểm thùng)

1. ~~Sale / Quản lý kho~~ **Quản lý kho của kho xuất** *(✅ Chốt lại 2026-11-29)* **ước tính tải** cho **một đơn** hoặc **một đợt giao** của đơn, từ `Confirmed` tới khi kiểm thùng xong; đơn phải đã có **kho xuất** (Sale chọn khi `Confirmed` — [17](../../ecommerce/17-order-management/README.md)). Quản lý kho của kho khác không ước tính được đơn đó; Sale không ước tính (BR-30).
2. Hệ thống quy từng dòng thành **thùng**:
   - dòng **đã phân bổ**: dùng đúng các thùng LPN đã phân bổ ([07](../07-picking/README.md) BR-03);
   - dòng **chưa phân bổ**: lấy đúng **số thùng** của dòng (dòng đơn ghi số lượng theo số thùng — [01](../01-product-creation/README.md) BR-11);
   - ước tính **theo đợt giao** *(✅ 2026-11-29)*: chỉ lấy các thùng của đợt đó theo lịch giao ([14](../../ecommerce/14-cart-and-order/README.md) BR-23) — thùng đã phân bổ cho đợt, phần còn lại theo số thùng của đợt.

   Kích thước & khối lượng mỗi thùng theo quy cách thùng, giống nhau cho mọi thùng của SKU ([08](../08-packing/README.md) BR-07). Rồi chạy thử xếp xe để ra **số xe dự kiến**.
3. Dòng có SKU thiếu quy cách thùng được **liệt kê** và ước tính bị đánh dấu **chưa đủ**. Không dòng nào quy được thì báo lỗi.
4. Ước tính mới **thay thế** ước tính cũ của cùng chứng từ (cùng đơn; với ước tính theo đợt — cùng đợt giao). Tối đa 3.000 thùng mỗi lần ước tính. Màn hiện **người và thời điểm** ước tính để biết ước tính còn hợp với đơn hay không.
   - *(✅ 2026-11-29)* Sale **đổi kho xuất** (khi còn được đổi — [17](../../ecommerce/17-order-management/README.md) §4.2) thì mọi ước tính hiện hành của đơn **hết hiệu lực**: không còn hiện như ước tính của đơn, màn đơn ghi "ước tính cũ theo kho X, cần ước tính lại"; Quản lý kho của kho mới ước tính lại. Ước tính có kho khác kho xuất hiện tại luôn coi là hết hiệu lực — chuyển sang "đã bị thay", không thêm trạng thái mới; đổi kho đúng lúc đang ước tính thì bản đó không thành ước tính hiện hành; bước **đối chiếu kế hoạch với ước tính** (§4.2 bước 4) không dùng ước tính đã hết hiệu lực; Quản lý kho của kho mới không bị từ chối vì ước tính của kho cũ (BR-30).
5. Ước tính **chỉ để tham khảo** (dự kiến loại xe, số xe); không bao giờ chốt kế hoạch.
6. **Ước tính thử từ file Excel** *(Quyết định 02/11/2026, LP2-9)*: màn hình "Ước tính thử" đọc danh sách kiện từ **file Excel theo mẫu** (đọc ngay trên trình duyệt), gồm cả **cột khối lượng** của kiện (cùng kích thước) để tính tải trọng; chọn loại xe và **một trong 6 chế độ chọn xe** ở §4.2, rồi chạy thử xếp xe để xem số xe dự kiến và sơ đồ 3D (ghi rõ "Chạy thử — không lưu").
   - **Không lưu gì**: không tạo ước tính, không gắn với đơn nào, không tạo kế hoạch chuyến xe.
   - Dùng quyền tạo ước tính tải hiện có; cùng giới hạn tối đa 3.000 thùng. *(✅ Chốt lại 2026-11-29)* Chỉ Quản lý kho dùng; Sale không còn màn này.
7. **Ước tính ngân sách vận chuyển trên báo giá** *(✅ 2026-11-29; chốt lại 2026-12-01 — thay "ô ước lượng vận chuyển"; giữ lại 02/12/2026)* — Sale bấm trên báo giá ([14](../../ecommerce/14-cart-and-order/README.md) BR-34): hệ thống chạy **cùng lõi xếp xe** với số thùng **từng đợt** của báo giá và quy cách thùng của SKU, trước khi có đơn và kho xuất (kho dự kiến xuất của báo giá chỉ để tính tuyến), rồi lấy giá một xe từ **bảng giá thuê xe** (không hỏi hãng nào). Đây **không phải** ước tính tải: không lưu ở module này, không gắn đơn, không tạo kế hoạch xe, không cần quyền ước tính tải hay danh mục loại xe.

### 4.1. Danh mục hãng vận chuyển & mã chuyến nội bộ

1. **Khai báo hãng** — Quản lý kho khai báo hãng trong **danh mục hãng**: mã, tên, người liên hệ, điện thoại, trạng thái `Active` / `Inactive`.
2. **Không có cấu hình kết nối** *(Quyết định 02/12/2026)* — mọi hãng đặt xe **ngoài hệ thống** và được khai báo tay như nhau; danh mục hãng không còn kiểu kết nối, khoá bí mật / khoá API, mã dịch vụ theo loại xe, điểm lấy hàng theo kho hay bảng ánh xạ lý do thất bại. Hãng trước đây kết nối API (Ahamove) nay là một hãng khai báo tay như mọi hãng.
3. **Mã chuyến nội bộ** — khi chốt kế hoạch, hệ thống sinh cho mỗi chuyến (mỗi xe) một **mã chuyến nội bộ** duy nhất. Khi đặt xe (§4.2 bước 6), Dispatch Staff **gửi hãng mã chuyến** (in trên **phiếu đặt xe**) để hai bên nói cùng một chuyến.
   - Chuyến bị huỷ (huỷ có kiểm soát, mở lại kế hoạch) giữ nguyên mã cũ; chuyến mới sinh ra có **mã mới**, phải gửi lại hãng khi đặt xe.
4. **Không tích hợp hãng** *(Quyết định 02/12/2026 — thay "phạm vi sau: gọi API hỏi trạng thái, đặt xe qua API với các hãng khác")*: hệ thống không gọi API của hãng, không nhận webhook; file của hãng chỉ nhập được theo **mẫu của hệ thống** (§4.4).

### 4.2. Giao nguyên chuyến — Lập kế hoạch xếp hàng 3D (Load Planning)

Mục đích: từ danh sách kiện cần giao, hệ thống tính **cần loại xe nào, bao nhiêu chiếc**, và **mỗi kiện đặt ở vị trí nào trong thùng xe**. Kết quả hiển thị 3D để kiểm tra trước khi thuê xe. **Mọi shipment đều đi qua kế hoạch xếp xe**; một kế hoạch / một xe chở được **nhiều đơn** của cùng một kho — *(✅ Chốt lại 2026-12-01)* khi **công tắc ghép đơn tắt** (mặc định), các đơn đó phải **cùng khách, cùng địa chỉ giao**; đơn của khách hoặc địa chỉ khác chỉ đi chung xe khi Admin bật công tắc (BR-34).

1. **Tạo kế hoạch chuyến xe (`Draft`)** — Dispatch Staff chọn **nguyên shipment** ở khu `DISPATCH` (kế hoạch luôn lập từ shipment trong hệ thống; file Excel không tạo được kế hoạch — chỉ dùng để ước tính thử ở §4.0 bước 6), chọn các loại xe được dùng và **chế độ chọn xe**.
   - Kế hoạch chỉ chứa shipment đã kiểm thùng, thuộc **một kho** (kho xuất của các đơn).
   - *(✅ 2026-12-01)* Kế hoạch **chụp công tắc ghép đơn** lúc lập. Công tắc tắt: kế hoạch chỉ gồm shipment của **một khách tới một địa chỉ giao** — đã chọn một shipment thì màn chỉ còn shipment cùng khách, cùng địa chỉ; hệ thống từ chối kế hoạch lẫn khách hoặc địa chỉ, kể cả khi sửa danh sách kiện (BR-34).
2. **Tính phương án xếp** — Load Planner xếp kiện theo **quy tắc xếp** (BR-10) và chế độ đã chọn → kế hoạch `Planned`. Hệ thống trả về:
   - số xe từng loại;
   - toạ độ & hướng đặt từng kiện;
   - % lấp đầy thể tích & tải trọng từng xe;
   - **kiện không xếp được kèm lý do**: quá khổ, quá nặng, hết xe sẵn có, hết chỗ, hết thời gian tìm, hoặc để ra ngoài bằng tay.
3. **Kiểm tra trên mô hình 3D & chỉnh tay** — Dispatch Staff xem từng xe; có thể **kéo thả kiện** rồi **tính lại riêng xe đó**. Còn kiện không xếp được thì:
   - thêm xe / đổi loại xe / đổi chế độ rồi tính lại (quay về `Draft` nếu đổi danh sách kiện, loại xe hoặc chế độ); hoặc
   - **xác nhận để lại** các kiện đó. Không được để lại phần của đơn **không cho giao một phần**.
4. **Đối chiếu với ước tính** — xem số kiện (đưa vào = đã xếp + không xếp), thể tích, khối lượng, số xe so với ước tính của đơn. Hệ thống gắn cờ:
   - chưa có ước tính / ước tính chưa đủ / ước tính có thùng không xếp được;
   - nhiều / ít xe hơn, nhiều / ít kiện hơn;
   - thể tích hoặc khối lượng **vượt ước tính trên 10%**.
   - Kế hoạch gồm **nhiều đơn**: không so trực tiếp số xe (mỗi ước tính chỉ tính cho một đơn) và không gắn cờ nhiều / ít xe; màn đối chiếu hiện **số xe ước tính của từng đơn** và dòng tổng "chở riêng N xe — kế hoạch gộp M xe" *(Quyết định 25/11/2026, WF4-K3)*.
5. **Chốt kế hoạch (`Confirmed`)** — cần:
   - ít nhất một kiện đã xếp;
   - không xe nào đang chờ tính lại;
   - sơ đồ hợp lệ (BR-10);
   - kiện không xếp được đã được xác nhận để lại.

   Khi chốt, hệ thống:
   - khoá danh sách kiện & sơ đồ xếp; xuất **PDF sơ đồ xếp** cho từng xe;
   - tạo **một chuyến bàn giao `Planned` cho mỗi xe**, mỗi chuyến một **mã chuyến nội bộ** (§4.1 bước 3);
   - trả các kiện để lại về khu `DISPATCH`.
6. **Đặt xe** *(cập nhật 02/12/2026 — chỉ còn khai báo tay)* — Dispatch Staff đặt xe với hãng (**ngoài hệ thống**), **gửi hãng mã chuyến nội bộ** (phiếu đặt xe), rồi **ghi nhận đặt xe** cho từng chuyến: chọn hãng (`Active`), nhập **giá đã thoả thuận chưa VAT** (bắt buộc — BR-32), biển số / tài xế (tên, điện thoại) / mã vận đơn nếu đã có → `Vehicle Booked`. Loại xe là loại theo kế hoạch xếp xe của chuyến.
   - Đặt lại trước khi xếp thì thay thông tin cũ, kể cả giá.
   - **Huỷ đặt xe** (bắt buộc lý do) → chuyến về `Planned`, chỉ khi chưa bắt đầu xếp; thông tin đặt xe (hãng, giá, mã vận đơn, biển số, tài xế) bị xoá khỏi chuyến, vẫn lưu trong lịch sử.
   - **Mã vận đơn** & thông tin xe có thể nhập sau đó: nhập tay hoặc từ file (§4.4).
   - **Giá đặt xe** lưu theo chuyến, xem ở trang chuyến và trang đơn (theo từng xe chở đơn); không so với ngân sách nào, không cần duyệt *(Quyết định 02/12/2026 — bỏ ngân sách chuyến, duyệt vượt ngân sách và nhánh đặt xe qua API hãng)*.

7. **Bắt đầu xếp xe** → chuyến `Loading`. Từ đây kế hoạch **bị khoá** (BR-14); muốn dừng xe hoặc kế hoạch chỉ có **huỷ có kiểm soát** (BR-14).
   - **Huỷ có kiểm soát** cả kế hoạch hoặc một xe, và **bỏ xe khỏi kế hoạch** (xe còn `Planned` khi mọi xe khác đã rời kho): Quản lý kho / System Admin, bắt buộc mã lý do + ghi chú (BR-14) *(Quyết định 02/11/2026)*.
   - Đơn không cho giao một phần phải có đủ phần còn lại trong kế hoạch.
   - Đơn còn đợt `BEFORE_DELIVERY` chưa thu, hoặc shipment thuộc đợt giao **chưa tới ngày bắt đầu cửa sổ giao**, được **cảnh báo** khi bắt đầu xếp (không chặn); cảnh báo này nhắc lại khi ký bàn giao, cũng không chặn (BR-04).
   - Kiện bị để lại được **tách sang shipment mới** `Ready to Dispatch` để đi chuyến sau (nhãn giao hàng không ghi mã shipment nên không phải in lại).
8. **Quét & bàn giao từng xe** — quét mã LPN trên nhãn giao hàng của từng kiện. Hệ thống chặn kiện:
   - không thuộc shipment nào (chưa kiểm & dán nhãn ở [08](../08-packing/README.md)), hoặc shipment không còn `Ready to Dispatch`;
   - không thuộc xe này (thuộc xe / chuyến khác, kho khác) — hệ thống chỉ ra xe đúng;
   - nhãn rách, không quét được (phải in lại — [08](../08-packing/README.md) BR-08).

   Khi tài xế hãng đến, **ký bàn giao**. Điều kiện (BR-18):
   - **đã quét đủ mọi kiện** của xe (thiếu thì hệ thống liệt kê từng kiện chưa quét);
   - chuyến **đã có mã vận đơn** (BR-23);
   - nhập người đại diện hãng, **tên tài xế**, biển số (nếu chưa có), xác nhận **đã ký**; mã chữ ký / ảnh biên bản tuỳ chọn cho tới khi có chức năng tải ảnh *(Quyết định 21/10/2026)*;
   - mọi shipment trên xe được phép đi: đơn không đang treo (kể cả treo do huỷ phiếu thu `ON_SIGNING` — [15](../../ecommerce/15-payment/README.md) BR-13), đơn không cho giao một phần thì không thiếu kiện. **Đợt `BEFORE_DELIVERY` chưa thu** áp cho shipment đó và shipment thuộc đợt giao **chưa tới ngày bắt đầu cửa sổ giao** chỉ được **cảnh báo** (hiện số tiền đợt còn thiếu), không chặn ký (BR-04).

   **Tên tài xế là bắt buộc** để ký *(✅ Đã chốt 2026-11-12)*: do nhân viên **nhập tay** (khi ghi nhận đặt xe, khi nhập mã vận đơn hoặc lúc ký) *(Quyết định 02/12/2026)*. Hệ thống **không tự điền** tên tài xế — kể cả từ tên người đại diện hãng. Thiếu tên tài xế thì không ký được.

   **Hộp kiểm "Người ký là tài xế"** *(Quyết định 26/11/2026)*: hộp thoại ký bàn giao có hộp kiểm **"Người ký là tài xế"**. **Chỉ khi hộp kiểm được tick** thì tên tài xế được **sao chép vào ô người đại diện hãng ký bàn giao**; tên đó vẫn **sửa được**. Không tick thì ô này **không được tự điền**. Quy tắc "không tự điền từ tên người đại diện hãng" ở trên **giữ nguyên** — hộp kiểm là thao tác chủ động của nhân viên, không phải hệ thống tự điền.

   Bàn giao là **tất cả hoặc không**: chỉ một shipment không được phép đi thì **cả xe bị từ chối**, kèm danh sách đơn và lý do (đơn đang treo, thiếu kiện). Muốn cho xe đi mà không có shipment đó thì dỡ kiện qua **huỷ có kiểm soát** xe đó (bước 9, BR-14).

   Ký xong → chuyến `Dispatched`.
   - Shipment chuyển `Handed Over` ở **xe cuối cùng chở nó**. Đơn chuyển `Shipped` (hoặc `Partially Fulfilled` nếu còn phần chưa giao).
   - Gửi khách thông báo **"đã bàn giao vận chuyển"** kèm **tên hãng, mã vận đơn, biển số** của xe ([17](../../ecommerce/17-order-management/README.md) BR-27); đơn đi nhiều xe thì báo theo từng xe.

     > ⚠️ Giả định: thông báo này chỉ gửi vào **hộp thông báo** của khách, **không gửi email** ([00 §6](../../00-system-overview/README.md)). Xem [open-questions E23](../../open-questions/README.md).
   - Mọi xe đã bàn giao → kế hoạch `Dispatched`.

   **Biên bản giao nhận** *(✅ Đã chốt 2026-11-15)* — Dispatch Staff / Quản lý kho của kho xuất in cho **mỗi shipment** một biên bản giao nhận (PDF), đi theo hàng tới khách:
   - **mã shipment** (in cả mã vạch Code 128 và QR), mã đơn, số hợp đồng và **đợt giao**;
   - **bên giao** là kho xuất (tên, địa chỉ); **bên nhận** là khách (tên công ty theo thông tin pháp lý), địa chỉ giao và người nhận của đơn;
   - mỗi **xe** chở shipment: mã chuyến, hãng, biển số, tài xế, điện thoại, mã vận đơn; thời điểm bàn giao;
   - hàng giao theo **từng SKU kèm tên sản phẩm**: số thùng, số cái, danh sách mã LPN; dòng **tổng cộng**; dòng ghi tình trạng hàng khi nhận;
   - ô ký **BÊN GIAO (KHO)**, **TÀI XẾ**, **BÊN NHẬN**.

   In được trước hoặc sau khi đặt xe / ký bàn giao: thông tin chưa có (chưa đặt xe, chưa có tài xế, chưa bàn giao) in thành **dòng chấm để ghi tay**. Shipment `Cancelled` không in được. Khi giao, bên nhận ký; bản đã ký được chụp / scan và **tải lên làm POD** của shipment (§4.3 bước 2).
9. **Đơn không huỷ được** khi đã có thùng dán nhãn giao hàng ([08](../08-packing/README.md) BR-04), nên kiện trong kế hoạch không bị gỡ vì huỷ đơn. Khi cần bỏ kiện khỏi kế hoạch (thùng hư hỏng, đơn đang treo):
   - chưa có xe nào bắt đầu xếp → mở lại kế hoạch về `Planned` (BR-14), gỡ kiện, các xe bị ảnh hưởng **chờ tính lại**;
   - kiện đã nằm trên xe đang xếp → Quản lý kho **huỷ có kiểm soát** xe đó (BR-14), **quét dỡ kiện** *(✅ Đã chốt 2026-11-05)*:
     - kiện bị gỡ **bị loại khỏi kế hoạch** (lý do `REMOVED_FROM_VEHICLE`), trả về khu `DISPATCH` chờ kế hoạch khác;
     - chuyến `Planned` mới của xe (mã chuyến mới) dùng **sơ đồ tính lại cho các kiện còn lại** của xe (hệ thống tính lại riêng xe đó, xuất lại PDF sơ đồ xếp); không còn kiện nào thì xe bị huỷ, không sinh chuyến mới.
10. **Theo dõi & kết quả giao** — sau khi xe rời kho, **Quản lý kho** ghi mốc hành trình (§4.5) và kết quả giao (§4.3) khi hãng báo lại *(Quyết định 02/12/2026)*.

**Chế độ chọn xe:**

| Chế độ | Cách chọn xe & xếp kiện |
|--------|-------------------------|
| **Một loại** | Chọn loại xe xếp tốt nhất, rồi dùng nhiều chiếc cùng loại đó |
| **Ít xe nhất** | Trộn nhiều loại xe để tổng số xe ít nhất |
| **Giữ nguyên dòng** | Các kiện cùng một dòng hàng đi chung một xe |
| **Ưu tiên + hàng chèn** | Hàng chính quyết định cần bao nhiêu xe; hàng phụ chỉ chèn vào chỗ trống còn lại. Hàng chèn đánh dấu **theo từng dòng hàng của đơn** khi tạo kế hoạch (Dispatch Staff hoặc Quản lý kho); mặc định là hàng chính |
| **Vượt sức chứa** | Xếp tối đa những kiện vừa với số xe sẵn có và báo phần phải bỏ lại |
| **Chỉnh tay** | Kéo thả kiện trên mô hình 3D, rồi tính lại một xe |

**Cách tính phương án (tóm tắt):** đặt kiện vào **góc trống sâu nhất** (gần vách đầu thùng xe nhất) mà còn có kiện vừa và được đỡ chắc; nếu nhiều chỗ cùng độ sâu thì chọn chỗ **thấp nhất**, rồi chỗ **bên trái nhất**. Hàng được xếp thành từng lớp từ vách đầu thùng ra phía cửa *(Quyết định 02/11/2026)*. Hệ thống thử nhiều thứ tự xếp ngẫu nhiên trong một khoảng thời gian giới hạn và giữ phương án tốt nhất. Thời gian tìm có **hai giới hạn** *(Quyết định 02/11/2026)*: ngân sách tìm kiếm mặc định **5 giây**, và một **giới hạn cứng theo thời gian thực khoảng 12 giây**; hết giới hạn cứng thì trả về **phương án tốt nhất tìm được tới lúc đó** (kiện chưa kịp xếp báo lý do hết thời gian tìm). Phương án được đánh giá theo thứ tự:

1. Ít kiện bị bỏ lại nhất;
2. Ít xe nhất;
3. Ít khoảng trống thừa nhất.

**Giới hạn phạm vi hiện tại** (chưa hỗ trợ — xem [open-questions](../../open-questions/README.md)):

- Chưa tính **chi phí thuê xe** khi chọn xe: xe được chọn theo số xe và độ lấp đầy, không theo giá. *(✅ Chốt lại 2026-12-01)* Giá thuê trong danh mục loại xe (coi là **chưa VAT**) là giá của ước tính ngân sách vận chuyển trên báo giá ([14](../../ecommerce/14-cart-and-order/README.md) BR-34); giá thật của chuyến là **giá đã thoả thuận** kho nhập khi đặt xe (BR-32).
- Chưa tính **phân bố trọng tâm**, **hàng dễ vỡ** hay **giới hạn chồng tầng**.
- Chưa sắp xếp theo **thứ tự điểm giao**: hàng giao trước chưa được đặt ở phía cửa xe.
- Chỉ đặt kiện **vuông góc với các cạnh thùng** (không đặt nghiêng).

### 4.3. Ghi nhận kết quả giao & sau giao

1. **Nguồn kết quả giao** *(Quyết định 02/12/2026 — thay "webhook / ghi tay / file CSV")*: **Quản lý kho** của kho xuất ghi tay **từng shipment** khi hãng báo lại (điện thoại, email, tin nhắn… ngoài hệ thống). Hệ thống không nhận webhook của hãng và **không nhập kết quả giao từ file**.

2. **Giao thành công** — shipment → `Delivered` ("đã giao" là kết quả giao của shipment, không phải mốc hành trình — *Quyết định 02/12/2026*); đơn cập nhật theo các shipment. **Biên bản giao nhận (POD)** đính kèm shipment: Quản lý kho tải lên khi ghi kết quả — thường là bản chụp / scan biên bản giao nhận in ở §4.2 bước 8 có chữ ký bên nhận. Hệ thống tạo **hoá đơn nháp** cho shipment để Kế toán phát hành; **ngày lập hoá đơn = ngày giao Quản lý kho ghi** theo hãng báo lại ([21](../../ecommerce/21-e-invoice/README.md) §4.1) *(Quyết định 02/12/2026)*.

   > ⚠️ Giả định: POD là **tuỳ chọn** — thiếu POD vẫn ghi nhận được giao thành công. Xem [open-questions E16](../../open-questions/README.md).
3. **Giao thất bại** — shipment → `Delivery Failed`, **bắt buộc lý do**: Quản lý kho chọn một mã nội bộ dưới đây *(Quyết định 02/12/2026)*.

   | Lý do | Ý nghĩa | Sau khi hàng hoàn về *(✅ 2026-12-01 — bước 4)* |
   |-------|---------|------------------|
   | `CUSTOMER_ABSENT` | Khách vắng / đóng cửa | Chờ Sale quyết định |
   | `REFUSED` | Khách từ chối nhận | Chờ Sale quyết định |
   | `WRONG_ADDRESS` | Sai địa chỉ | Chờ Sale quyết định |
   | `LOST` | Thất lạc | Lỗi do hãng — luật cũ, tất toán ngay |
   | `DAMAGED` | Hư hỏng | Lỗi do hãng — luật cũ, tất toán ngay |
   | `OTHER` | Lý do khác — **bắt buộc ghi chú** | Chờ Sale quyết định |

   CSKH liên hệ khách. Hãng có thể giao lại (ngoài hệ thống); giao lại thành công thì Quản lý kho ghi `Delivered`. *(✅ 2026-12-01)* Hàng hoàn **không có lý do** cũng chờ Sale quyết định. Khi quyết định, **Sale ghi nguyên nhân thực tế** ([17](../../ecommerce/17-order-management/README.md) §4.15 bước 64).
4. **Hoàn hàng về kho (RTO / Return)** — từ `Delivery Failed`, hãng trả kiện về kho xuất; hãng báo hoàn hàng, Quản lý kho ghi → shipment `Returned`. Đơn đi theo **lý do thất bại** (bước 3): lỗi do hãng (`LOST`, `DAMAGED`) → đơn `Returned` (luật cũ dưới đây); **không do lỗi hãng** (mọi lý do khác, kể cả không có lý do) → mở **ca giao thất bại** chờ Sale quyết định, **đợt sau của đơn không release**; kho xác nhận phiếu hàng hoàn thì đơn **treo `DELIVERY_FAILED`** ([17](../../ecommerce/17-order-management/README.md) §4.15 — *✅ Chốt lại 2026-12-01*). Kho nhập lại hàng qua [03](../03-receipt/README.md) bằng **phiếu nhập loại Hàng hoàn** tham chiếu shipment:
   - quét LPN từng thùng; chỉ nhận thùng thuộc shipment đó;
   - mọi thùng nhập **thẳng vào khu `QUARANTINE`** (tồn `Quarantine` — [20](../20-inventory-control/README.md) §4.4, §4.8), không cộng thẳng vào tồn khả dụng;
   - **Quản lý kho** quyết định từng thùng: **gỡ cách ly** đưa lại tồn khả dụng (cất về bin qua [05](../05-putaway/README.md)), hoặc **ghi giảm** bằng điều chỉnh tồn có duyệt ([20](../20-inventory-control/README.md) §4.3).

   Thùng hoàn về là **SKU riêng của khách**; sau khi gỡ cách ly, thùng dùng được cho đơn sau của chính khách đó. *(✅ 2026-12-01)* Không do lỗi hãng: trong lúc ca còn mở, thùng được **giữ (theo SKU) cho chuyến giao lại** của đơn — ca chỉ giữ tồn khác của SKU sau khi chính thùng hoàn về của nó đã gỡ cách ly và cất xong, đúng số đã về; Sale chấm dứt thì thùng là tồn tự do của SKU như trên ([17](../../ecommerce/17-order-management/README.md) §4.15 bước 63, 65).

   Sau hoàn hàng — **lỗi do hãng** (`LOST`, `DAMAGED`) *(✅ Đã chốt 2026-11-19; từ 2026-12-01 chỉ còn cho lỗi do hãng — BR-31)*:
   - Hàng của đơn đã hoàn về kho → đơn `Returned` và đi tới hoàn tiền ([15](../../ecommerce/15-payment/README.md) §4.5). Muốn gửi lại, Sale tạo **đơn mới**. **Giao lại** chỉ làm được khi đơn còn `Delivery Failed`.
   - Đơn có **nhiều shipment** mà **chỉ một** shipment hoàn về: đơn vẫn `Partially Fulfilled`; shipment đó `Returned` và **phần của nó được hoàn tiền**; xong thì đơn → `Partially Refunded`.

   Sau hoàn hàng — **không do lỗi hãng** (mọi lý do trừ `LOST`, `DAMAGED` — kể cả `OTHER` và không có lý do) *(✅ Chốt lại 2026-12-01 — thay khối trên cho trường hợp này; [open-questions D58](../../open-questions/README.md))*:
   - Từ khi hãng báo hoàn hàng (ca mở, Sale thấy ca khi hàng đang trên đường về): **đợt sau của đơn không release**. Phiếu nhập hàng hoàn **chỉ nhập hàng**: không đóng số lượng của shipment trên đơn, không giảm đợt thanh toán, không tính tiền hoàn; xác nhận phiếu → **cả đơn treo** `DELIVERY_FAILED` tới khi Sale quyết ca đang mở cuối cùng. Sale đã **chấm dứt** trước khi hàng về → phiếu chỉ nhập hàng, không treo đơn, không mở ca mới.
   - Sale ghi nguyên nhân thực tế và một quyết định ([17](../../ecommerce/17-order-management/README.md) §4.15 bước 64) — giao lại chỉ **sau khi kho xác nhận phiếu**: **giao lại riêng** — một **shipment mới** của cùng đơn, cùng đợt giao, đi lại đủ các bước release → lấy hàng ([07](../07-picking/README.md)) → kiểm thùng ([08](../08-packing/README.md)) → kế hoạch xếp xe, đặt xe, bàn giao (§4.2); đợt sau của đơn không release tới khi chuyến này được bàn giao, và chuyến này không release khi một đợt của đơn đã release mà chưa bàn giao (hai chuyến không chung xe); **giao kèm đợt sau** — chỉ khi đợt sau đó **release được ngay** và **xuất từ kho đang giữ hàng hoàn** *(chốt lại 2026-12-01 theo backend — thay "đợt sau sớm nhất chưa release")*; shipment của đợt đó và **mọi** shipment hàng hoàn đi kèm (nhiều shipment hoàn về được đi kèm cùng một đợt) được **release cùng lúc, một lần**; mỗi shipment hàng hoàn phải đi trong **kế hoạch xếp xe của đợt đó**, trên **một xe chở đợt đó** — đợt **dùng được nhiều xe**; kế hoạch đặt hàng hoàn lên xe không chở đợt của nó **bị từ chối**, bàn giao kiểm lại; hàng hoàn chỉ đi khi không còn gì của đợt trong kế hoạch nếu Sale **cho phép giao một phần** *(chốt lại 2026-12-01, vòng 2 theo backend)*; mỗi shipment vẫn thuộc đợt của nó; quyết định rút lại được **trước khi release** (nhả phần hàng giữ vượt nhu cầu của ca mở lại; N ngày vẫn tính từ ngày hàng về); với cả hai, Sale **bắt buộc nhập phí giao lại** (chưa thuế, 0 được) — **09 không tính phí thu của khách** (BR-07); hệ thống **không gợi ý số** *(Quyết định 02/12/2026 — bỏ gợi ý từ giá thuê tham khảo của loại xe)*; chuyến giao lại **đặt một xe mới** như mọi chuyến, cước là giá đã thoả thuận của xe đó (BR-32); hoặc **chấm dứt** — ghi được từ lúc hãng báo hoàn hàng; phần chưa giao của đơn bị đóng; chuyến giao lại **đã lấy hàng mà chưa bàn giao** thì hàng được cất lại (put-back), như huỷ đơn. Chấm dứt chỉ huỷ việc mà hàng **chưa rời kho**: shipment đã bàn giao hoặc đã giao giữ nguyên, thùng đã rời kho **không bao giờ** vào hàng chờ cất lại *(chốt lại 2026-12-01, vòng 2 theo backend)*.
   - **Không giao lại một phần**: thiếu thùng (thùng đã mở không nhập lại tồn, thùng ghi giảm) thì chuyến giao lại chờ tới khi tồn của SKU tại kho xuất đủ, không thì Sale chấm dứt.
   - Shipment chở hàng hoàn chịu các điều kiện bàn giao như mọi shipment (BR-04, BR-18); khoản phí giao lại **không chặn bàn giao** và **đến hạn khi shipment này `Delivered`** (hoàn về lần nữa thì theo nguyên nhân Sale ghi trên ca mới); bị **bỏ** khi hãng làm thất lạc / hư hỏng, đơn đã chấm dứt, nguyên nhân không phải của khách, hoặc kết quả `Delivered` bị Quản lý kho sửa thành thất bại không do khách *(chốt lại 2026-12-01 theo backend — thay "mở khi shipment này được bàn giao")*; giao thành công thì có hoá đơn riêng, kèm dòng phí giao lại nếu > 0, đúng một lần ([21](../../ecommerce/21-e-invoice/README.md) BR-16). Đợt của hàng hoàn chỉ tính **đã giao** khi shipment này `Delivered`, không phải lúc bàn giao. Shipment cũ giữ `Returned`.
5. **Sửa tay kết quả giao** — khi hãng báo sai, **Quản lý kho** sửa kết quả của shipment, **bắt buộc lý do**; ghi người, thời điểm, kết quả cũ → mới. Sửa `Delivered` → `Delivery Failed`: hoá đơn nháp của shipment bị huỷ; hoá đơn đã phát hành thì hệ thống tạo nháp **điều chỉnh giảm toàn bộ** cho Kế toán ([21](../../ecommerce/21-e-invoice/README.md) §4.4, §4.5).

   > ⚠️ Giả định: sửa tay được `Delivered` → `Delivery Failed` (và ngược lại) khi đơn **chưa hoàn tất**; mốc giao hàng của đợt `AFTER_DELIVERY` ([15](../../ecommerce/15-payment/README.md)) tính lại theo kết quả mới. Xem [open-questions E17](../../open-questions/README.md).
6. **Thanh toán sau giao & cước** ([15 Payment](../../ecommerce/15-payment/README.md)):
   - Hợp đồng có đợt `AFTER_DELIVERY`: ngày giao thành công là mốc tính hạn (+ N ngày) của đợt; đợt đó là **công nợ phải thu** có kỳ hạn của khách. *(✅ 2026-12-01)* Shipment hoàn về không do lỗi hãng không phải lần giao thành công: phần đó chỉ tính là đã giao khi shipment chở hàng hoàn `Delivered`.
   - Đối soát bảng cước thực tế với hãng (ngoài hệ thống, theo mã vận đơn và giá đã thoả thuận lưu ở từng chuyến).
7. **Đóng đơn** — [Order Management](../../ecommerce/17-order-management/README.md) tự hoàn tất đơn sau thời hạn đổi / trả khi không còn nợ.

### 4.4. Mã vận đơn theo chuyến

Mỗi chuyến (một xe) có **một mã vận đơn** của hãng, kèm biển số, tên tài xế, điện thoại tài xế. Mã vận đơn chỉ điền được cho chuyến **đã ghi nhận đặt xe** (đã có hãng), chưa `Cancelled`. Hai cách điền *(Quyết định 02/12/2026 — bỏ điền từ webhook và từ API đặt xe)*:

| Cách | Ai làm | Ghi chú |
|------|--------|---------|
| **(1) Nhập hàng loạt từ file** | Dispatch Staff / Quản lý kho | File theo **mẫu của hệ thống**, nhiều chuyến một lần |
| **(2) Nhập tay** | Dispatch Staff / Quản lý kho | Từng chuyến, trên màn hình chuyến |

**Nhập hàng loạt từ file:**

1. Tải **file mẫu** của hệ thống. Cột:

   | Cột | Bắt buộc |
   |-----|----------|
   | Mã chuyến (mã chuyến nội bộ) | Có |
   | Mã vận đơn | Có |
   | Biển số | Không |
   | Tên tài xế | Không |
   | Điện thoại tài xế | Không |

   File là **.csv hoặc .xlsx** với **cùng các cột** trên; file .xlsx chỉ đọc **sheet đầu tiên** *(✅ Đã chốt 2026-11-18)*.

2. Người nhập **chọn kho** rồi tải file lên *(✅ Đã chốt 2026-11-19)* → hệ thống hiện **xem trước**, **kiểm từng dòng**:

   | Kiểm tra | Kết quả nếu không đạt |
   |----------|-----------------------|
   | Mã chuyến tồn tại | Dòng lỗi |
   | Chuyến thuộc **kho đã chọn** (và kho người nhập được gán); chuyến của kho khác không nhận | Dòng lỗi |
   | Chuyến đã ghi nhận đặt xe (đã có hãng), **chưa rời kho**, chưa `Cancelled` | Dòng lỗi |
   | Mã vận đơn **không trùng** với chuyến khác của cùng hãng, **kể cả giữa các dòng trong file** | Dòng lỗi |
   | Chuyến đã có mã vận đơn | Dòng hợp lệ, báo **"sẽ ghi đè"** |

3. Xác nhận → hệ thống **áp dụng các dòng hợp lệ**; dòng lỗi giữ trong kết quả nhập kèm lý do, sửa file rồi nhập lại.

   > ⚠️ Giả định: file có dòng lỗi vẫn **áp dụng một phần** (các dòng hợp lệ), không bắt buộc cả file hợp lệ. Xem [open-questions E18](../../open-questions/README.md).
4. File đã nhập được **lưu làm file vận đơn** của các chuyến được áp dụng.
5. **Phạm vi sau:** đọc file theo **định dạng riêng của từng hãng**.

**Quy tắc mã vận đơn** (BR-23, BR-24):

- **Bắt buộc có mã vận đơn trước khi ký bàn giao.**
- Mã vận đơn **không trùng trong cùng hãng** (chuyến `Cancelled` không tính).

  > ⚠️ Giả định: mã vận đơn là duy nhất **trong phạm vi một hãng** (hai hãng khác nhau có thể trùng mã). Xem [open-questions E19](../../open-questions/README.md).
- **Sửa:** trước khi chuyến rời kho, Dispatch Staff / Quản lý kho sửa được (nhập tay hoặc file). Sau khi rời kho, **chỉ Quản lý kho** sửa, **bắt buộc lý do**. Mọi lần đổi lưu lịch sử (mã cũ → mới, nguồn, người, thời điểm, lý do).

- **File vận đơn** (PDF / ảnh / Excel của hãng) đính kèm chuyến: **tuỳ chọn**. Khách không xem file vận đơn (xin Sale qua chat). Chỉ đính kèm được cho chuyến **đã ghi nhận đặt xe** (từ `Vehicle Booked` trở đi); chuyến chưa đặt xe (`Planned`) hoặc đã `Cancelled` thì hệ thống **từ chối** *(✅ Đã chốt 2026-11-19)*.

### 4.5. Mốc hành trình (Quản lý kho ghi tay)

*(Quyết định 02/12/2026 — thay "Nhận trạng thái giao qua webhook".)* Hệ thống **không nhận trạng thái từ hãng** (không webhook, không gọi API). Mốc hành trình vẫn giữ, do **Quản lý kho** của kho xuất ghi khi hãng báo lại:

1. **Ghi mốc** — Quản lý kho ghi mốc **theo chuyến** (áp cho mọi shipment trên xe), chỉ hai loại: **đã lấy hàng** (`PICKED_UP`) và **đang giao** (`IN_TRANSIT`), kèm **thời điểm hãng báo**. "Đã giao" **không phải mốc** — đó là kết quả giao của từng shipment (§4.3 bước 2).
2. Chỉ ghi cho chuyến đã `Dispatched`; thời điểm hãng báo **không trước lúc chuyến rời kho** và **không ở tương lai**; mỗi loại mốc **tối đa một lần** mỗi chuyến. Mốc **chỉ ghi thêm**, không sửa, không xoá. Mỗi mốc lưu **người ghi** và **thời điểm ghi**. Quyền `fulfillment-tracking-milestones:UPDATE` (mặc định Quản lý kho, System Admin), trong phạm vi kho của chuyến.
3. Mốc **không đổi trạng thái** shipment / đơn / chuyến.
4. Khách thấy các mốc này cùng tên hãng, mã vận đơn, biển số trên trang đơn, theo từng xe ([17](../../ecommerce/17-order-management/README.md) BR-27). Hãng không báo mốc thì không có mốc; khách vẫn thấy hãng, mã vận đơn, biển số và trạng thái giao.

---

## 5. Trạng thái / Vòng đời (Lifecycle)

### 5.1. Shipment

| Trạng thái | Ý nghĩa | Chuyển tiếp cho phép | Ai thực hiện |
|------------|---------|----------------------|--------------|
| `Ready to Dispatch` | Sinh khi hoàn tất kiểm thùng ([08](../08-packing/README.md)); ở khu xuất hàng `DISPATCH` (có thể đã nằm trong kế hoạch chuyến xe) | → `Handed Over`, → `Cancelled` | Hệ thống / Dispatch Staff |
| `Handed Over` | Đã quét lên xe & ký bàn giao (chuyến có mã vận đơn); nhận mốc hành trình (không đổi trạng thái) | → `Delivered`, → `Delivery Failed` | Dispatch Staff |
| `Delivered` | Hãng báo giao thành công, Quản lý kho ghi (kèm POD nếu có) | *(cuối)*; → `Delivery Failed` chỉ khi **Quản lý kho sửa tay** kèm lý do vì hãng báo sai, đơn chưa hoàn tất (⚠️ §4.3 bước 5) | Quản lý kho |
| `Delivery Failed` | Hãng báo giao không thành công, Quản lý kho ghi kèm lý do | → `Delivered` (giao lại thành công, hoặc sửa tay), → `Returned` | Quản lý kho |
| `Returned` | Kiện đã hoàn về kho; thùng nhập lại qua phiếu Hàng hoàn ([03](../03-receipt/README.md)) vào khu `QUARANTINE`. *(✅ 2026-12-01)* Không do lỗi hãng mà Sale quyết **giao lại**: hàng đi bằng **shipment mới** của cùng đơn, cùng đợt; shipment này giữ `Returned` ([17](../../ecommerce/17-order-management/README.md) §4.15) | *(cuối)* | Quản lý kho |
| `Cancelled` | Huỷ trước khi bàn giao, có lý do (ví dụ mọi thùng của shipment hư hỏng phải loại); thùng vào hàng chờ cất lại ([07](../07-picking/README.md) §4.5); thùng hư hỏng được cất vào khu `QUARANTINE` như ở [08](../08-packing/README.md). Không phát sinh do huỷ đơn: đơn đã có thùng dán nhãn thì không huỷ được ([08](../08-packing/README.md) BR-04). Quản lý kho huỷ shipment thì đơn đi theo đường **thiếu hàng** *(✅ Đã chốt 2026-11-19)*: (1) đơn → `On Hold`, lý do `INVENTORY` (thiếu hàng); (2) Quản lý kho phân bổ lại thùng khác ([07](../07-picking/README.md) §4.4); (3) task có thêm dòng lấy bổ sung ([07](../07-picking/README.md) §4.3 bước 7); (4) phần kiểm thùng được **mở lại** cho các thùng thay thế của đơn (dù phiên đang `Completed` hay `In Progress` — ngoại lệ của [07](../07-picking/README.md) §4.3 bước 7), thùng mới được kiểm ([08](../08-packing/README.md)); (5) gỡ treo, đơn về `Packed`. Quản lý kho **đánh dấu thùng hư hỏng** → khu `QUARANTINE`, thùng tốt → hàng chờ cất lại | *(cuối)* | Quản lý kho |

```mermaid
stateDiagram-v2
    [*] --> ReadyToDispatch: Hoàn tất kiểm thùng
    ReadyToDispatch --> HandedOver: Quét đủ + có mã vận đơn + ký bàn giao
    ReadyToDispatch --> Cancelled: Huỷ trước bàn giao
    HandedOver --> Delivered: Quản lý kho ghi giao thành công
    HandedOver --> DeliveryFailed: Quản lý kho ghi giao thất bại
    DeliveryFailed --> Delivered: Giao lại thành công / sửa tay
    Delivered --> DeliveryFailed: Quản lý kho sửa tay (hãng báo sai, có lý do)
    DeliveryFailed --> Returned: Hàng hoàn về kho
    Delivered --> [*]
    Returned --> [*]
    Cancelled --> [*]
    note right of Returned
        Hàng hoàn không do lỗi hãng, Sale quyết giao lại
        thì hàng đi bằng shipment mới của cùng đơn, cùng đợt
    end note
```

### 5.2. Chuyến bàn giao (Load)

| Trạng thái | Ý nghĩa | Chuyển tiếp cho phép | Ai thực hiện |
|------------|---------|----------------------|--------------|
| `Planned` | Một xe của kế hoạch đã chốt; đã có **mã chuyến nội bộ**; chưa đặt xe | → `Vehicle Booked`, → `Cancelled` (theo kế hoạch; hoặc **bỏ xe khỏi kế hoạch** khi mọi xe khác đã rời kho — BR-14) | Hệ thống (khi chốt kế hoạch, hoặc khi một xe bị huỷ có kiểm soát) |
| `Vehicle Booked` | Đã đặt xe với một hãng (`Active`), đã gửi hãng mã chuyến; giá đã thoả thuận; mã vận đơn, biển số, tài xế điền dần (tay / file — §4.4) | → `Loading`, → `Planned` (huỷ đặt xe, có lý do), → `Cancelled` (theo kế hoạch) | Dispatch Staff |
| `Loading` | Đang quét kiện lên xe | → `Dispatched` (quét đủ, có mã vận đơn, ký bàn giao), → `Cancelled` (chỉ **huỷ có kiểm soát**, sinh chuyến `Planned` mới — mã chuyến mới — cùng sơ đồ, hoặc sơ đồ tính lại nếu có kiện bị gỡ — BR-14) | Dispatch Staff |
| `Dispatched` | Đã ký bàn giao, xe rời kho; sau đó nhận mốc hành trình & kết quả giao của các shipment (không đổi trạng thái chuyến) | *(cuối)* | Dispatch Staff |
| `Cancelled` | Huỷ, có lý do; shipment & kiện trở lại khu `DISPATCH`. Xe đã xếp bị huỷ có kiểm soát: kiện còn trên xe bị **khoá tới khi quét dỡ** *(Quyết định 02/11/2026)* | *(cuối)* | Theo kế hoạch (Dispatch Staff / Quản lý kho); Quản lý kho / System Admin (huỷ có kiểm soát; bỏ xe `Planned` khỏi kế hoạch) |

```mermaid
stateDiagram-v2
    state "Vehicle Booked" as VehicleBooked

    [*] --> Planned: Chốt kế hoạch (mỗi xe một chuyến, sinh mã chuyến)
    Planned --> VehicleBooked: Ghi nhận đặt xe (hãng, giá, gửi mã chuyến)
    VehicleBooked --> Planned: Huỷ đặt xe
    VehicleBooked --> Loading: Bắt đầu xếp xe
    Loading --> Dispatched: Quét đủ + có mã vận đơn + ký bàn giao
    Planned --> Cancelled: Theo kế hoạch / bỏ xe khỏi kế hoạch
    VehicleBooked --> Cancelled: Theo kế hoạch
    Loading --> Cancelled: Huỷ có kiểm soát
    Dispatched --> [*]
    Cancelled --> [*]
```

Xe của kế hoạch đang `Loading` bị **huỷ có kiểm soát** → chuyến `Cancelled` và hệ thống sinh chuyến `Planned` mới (mã chuyến mới) cho xe đó: cùng sơ đồ nếu không gỡ kiện nào; nếu có kiện bị gỡ khỏi xe thì các kiện đó bị loại khỏi kế hoạch (`REMOVED_FROM_VEHICLE`) và chuyến mới dùng **sơ đồ tính lại cho các kiện còn lại** (BR-14) *(✅ Đã chốt 2026-11-05)*. **Bỏ xe khỏi kế hoạch** áp dụng cho xe còn `Planned` (chưa đặt xe) khi mọi xe khác đã rời kho: chuyến `Cancelled`, kế hoạch `Dispatched`, kiện chờ kế hoạch mới (BR-14) *(Quyết định 02/11/2026)*.

*(Quyết định 02/12/2026)* `Planned` → `Vehicle Booked` (và đặt lại khi đã `Vehicle Booked`) cần hãng `Active` và **giá đã thoả thuận** (BR-32); không còn kiểm ngân sách chuyến hay duyệt vượt ngân sách, không còn chuyển `Loading` → `Planned` do hãng huỷ đơn qua API.

### 5.3. Kế hoạch chuyến xe (Load Plan)

| Trạng thái | Ý nghĩa | Chuyển tiếp cho phép | Ai thực hiện |
|------------|---------|----------------------|--------------|
| `Draft` | Đang chọn kiện, loại xe, chế độ chọn xe | → `Planned`, → `Cancelled` | Dispatch Staff |
| `Planned` | Đã có phương án xếp; xem 3D, chỉnh tay & tính lại từng xe; xác nhận để lại kiện không xếp được | → `Planned` (chỉnh tay, tính lại), → `Draft` (đổi kiện / loại xe / chế độ), → `Confirmed`, → `Cancelled` | Dispatch Staff / Load Planner |
| `Confirmed` | Đã chốt; khoá danh sách kiện & sơ đồ; mỗi xe một chuyến bàn giao | → `Dispatched` (mọi xe bàn giao & rời kho, hoặc **bỏ xe** `Planned` còn lại khỏi kế hoạch), → `Planned` (mở lại, có lý do, khi chưa xe nào bắt đầu xếp), → `Cancelled` (có lý do, khi chưa xe nào bắt đầu xếp), → `Cancelled` (**huỷ có kiểm soát** khi đã có xe xếp, chưa xe nào `Dispatched`; không mở lại — BR-14) | Dispatch Staff; huỷ có kiểm soát / bỏ xe: Quản lý kho, System Admin |
| `Dispatched` | Mọi xe đã ký bàn giao & rời kho (xe `Planned` không có xe thay thì đã bị bỏ khỏi kế hoạch) | *(cuối)* | Hệ thống |
| `Cancelled` | Huỷ; kiện trở lại khu `DISPATCH` chờ kế hoạch khác (kiện còn trên xe đã xếp: khoá tới khi quét dỡ, BR-14) | *(cuối)* | Dispatch Staff / Quản lý kho / System Admin |

**Kiện được trả khỏi kế hoạch vì:**

| Lý do | Ý nghĩa |
|-------|---------|
| `INPUTS_CHANGED` | Đổi danh sách kiện / loại xe / chế độ |
| `LEFT_BEHIND` | Kiện không xếp được, đã xác nhận để lại |
| `PLAN_CANCELLED` | Kế hoạch bị huỷ |
| `VEHICLE_DROPPED` | Xe `Planned` bị bỏ khỏi kế hoạch khi các xe khác đã rời kho *(Quyết định 02/11/2026)* |
| `REMOVED_FROM_VEHICLE` | Kiện bị gỡ khỏi xe đang xếp qua huỷ có kiểm soát (thùng hư hỏng, đơn đang treo…); trả về khu `DISPATCH` chờ kế hoạch khác *(✅ Đã chốt 2026-11-05)* |

```mermaid
stateDiagram-v2
    [*] --> Draft
    Draft --> Planned: Tính phương án xếp
    Planned --> Planned: Chỉnh tay + tính lại xe
    Planned --> Draft: Đổi kiện / loại xe / chế độ
    Planned --> Confirmed: Chốt kế hoạch
    Confirmed --> Planned: Mở lại (chưa xếp lên xe)
    Confirmed --> Dispatched: Mọi xe bàn giao và rời kho / bỏ xe còn lại
    Draft --> Cancelled
    Planned --> Cancelled
    Confirmed --> Cancelled: Huỷ / huỷ có kiểm soát (đã có xe xếp, chưa xe nào rời kho)
    Dispatched --> [*]
    Cancelled --> [*]
```

*(✅ 2026-12-01)* Kế hoạch chụp **công tắc ghép đơn** lúc tạo; giá trị đó giữ suốt đời kế hoạch, kể cả khi mở lại hay sửa danh sách kiện (BR-34).

### 5.4. ~~Yêu cầu duyệt vượt ngân sách chuyến~~

*(Bỏ — Quyết định 02/12/2026: không còn ngân sách chuyến, ngưỡng và yêu cầu duyệt vượt ngân sách; giá đặt xe chỉ lưu theo chuyến — BR-32.)*


---

## 6. Ràng buộc nghiệp vụ (Business Rules) & Edge case

### Business rules

- **BR-01:** Chỉ bàn giao / đưa vào kế hoạch chuyến xe các thùng **đã kiểm & dán nhãn giao hàng** ([08](../08-packing/README.md)) thuộc shipment `Ready to Dispatch`, có khối lượng và kích thước theo quy cách thùng, nhãn **quét được**.
- **BR-02:** **Nguồn kết quả giao** *(cập nhật 02/12/2026 — bỏ webhook, gọi API hãng và nhập file)*.
  - `Delivered` / `Delivery Failed` / `Returned` do **Quản lý kho** của kho xuất **ghi tay** từng shipment khi hãng báo lại, và **sửa tay kèm lý do** khi hãng báo sai (§4.3).
  - Mỗi lần ghi lưu người, thời điểm; ghi lại cùng trạng thái không đổi gì.
  - Hệ thống **không gọi API** của hãng (đặt xe, huỷ đơn, ước tính giá, hỏi trạng thái) và **không nhận webhook**; không nhập kết quả giao từ file.
- **BR-03:** Đơn chỉ chuyển `Shipped` khi **tất cả kiện** của đơn (mọi đợt giao) đã `Handed Over`. Còn phần chưa giao thì đơn ở `Partially Fulfilled`; điều này xảy ra khi đơn có **lịch giao nhiều đợt** ([14](../../ecommerce/14-cart-and-order/README.md) BR-23), hoặc khi đơn được Sale cho phép giao một phần.
- **BR-04:** **Cảnh báo khi bàn giao theo hợp đồng** *(Quyết định 02/12/2026; trước đây chặn bàn giao)*. Hợp đồng của đơn không còn chặn bàn giao; hệ thống chỉ **cảnh báo** nhân viên khi bắt đầu xếp và khi ký bàn giao:
  - **đợt thanh toán mốc `BEFORE_DELIVERY`** áp cho shipment chưa `Paid` ([15](../../ecommerce/15-payment/README.md)): đợt **không gắn đợt giao** áp cho mọi shipment của đơn; đợt **gắn đợt giao *k*** chỉ áp cho shipment của đợt *k*. Đợt `Partially Paid` cũng cảnh báo. Cảnh báo hiện số tiền đợt còn thiếu; shipment **vẫn bàn giao được**, Kế toán thu sau. Đợt vẫn phải thu: trạng thái, hạn, quá hạn, công nợ giữ nguyên theo [15](../../ecommerce/15-payment/README.md). Đợt `AFTER_DELIVERY` không cảnh báo. Hệ thống **không thu tiền khi giao** (không có thu hộ). *(Đã chốt 2026-11-04.)*

  Đợt giao **chưa tới ngày bắt đầu cửa sổ giao** ([17](../../ecommerce/17-order-management/README.md) BR-29) **không chặn** bàn giao *(Quyết định 02/12/2026; trước đây chặn ở bước ký bàn giao)*: hệ thống chỉ **cảnh báo** khi bắt đầu xếp và khi ký bàn giao để nhân viên biết đang giao trước cửa sổ giao. Khách đồng ý nhận sớm thì Sale dời cửa sổ giao ([17](../../ecommerce/17-order-management/README.md) BR-28).

  > ✅ Đã chốt 2026-11-05, cập nhật 2026-11-07: với đơn giao nhiều lần, đợt `BEFORE_DELIVERY` **không gắn đợt giao** phải thu trước **lần bàn giao đầu tiên**; từ 2026-11-07 đợt **gắn được với một đợt giao** và chỉ áp cho đợt đó (trước đây là phạm vi sau). *Cập nhật 02/12/2026: đợt chưa thu chỉ cảnh báo, không chặn bàn giao.* Xem [open-questions D23, D37](../../open-questions/README.md).
- **BR-05:** Trạng thái đơn phía khách hàng phản ánh trạng thái shipment. Nhiều kiện → hiển thị trạng thái tổng hợp (ví dụ "giao một phần"). Khách xem tên hãng, mã vận đơn, biển số và mốc hành trình (Quản lý kho ghi — §4.5) theo từng xe; không xem file vận đơn / POD.
- **BR-06:** Hàng hoàn (RTO) nhập lại kho **chỉ qua [03](../03-receipt/README.md) phiếu loại Hàng hoàn** (không cộng thẳng tồn): chỉ nhận thùng thuộc shipment, nhập thẳng vào khu `QUARANTINE`; Quản lý kho quyết định gỡ cách ly hoặc ghi giảm có duyệt ([20](../20-inventory-control/README.md)). Hàng hoàn không do lỗi hãng thì phiếu **chỉ nhập hàng**, không động tới tiền (BR-31).
- **BR-07:** **Phí thu khách và cước trả hãng là hai khoản riêng, đối soát riêng** *(✅ Đã chốt 2026-11-05; chốt lại 2026-12-01; cập nhật 02/12/2026)*. **09 không tính phí thu của khách**: phí đó là **dòng phí vận chuyển** trên báo giá / đơn / hợp đồng ([14](../../ecommerce/14-cart-and-order/README.md) BR-20), thu theo các đợt thanh toán ([15](../../ecommerce/15-payment/README.md)). Cước trả hãng là **giá đã thoả thuận** kho nhập khi đặt xe (BR-32), đối soát với hãng ngoài hệ thống; khách không trả thêm khi cước cao hơn (phí trọn gói — [14](../../ecommerce/14-cart-and-order/README.md) BR-36). ~~Báo cáo lãi lỗ vận chuyển~~ *(bỏ — Quyết định 02/12/2026; giá đặt xe vẫn xem ở trang chuyến và trang đơn)*. **Không làm** báo cáo lợi nhuận đơn hàng (hệ thống không có giá vốn: đơn giá gia công đã bỏ, tồn kho không định giá) và **không có** bước kiểm giá trước ngày giao.

**Giao nguyên chuyến & Load Planning:**

- **BR-08:** **Mọi đơn giao bằng giao nguyên chuyến** ([17](../../ecommerce/17-order-management/README.md) BR-16); mọi shipment rời kho phải đi qua **kế hoạch chuyến xe** và một chuyến bàn giao sinh từ kế hoạch. Không có hình thức gửi kiện qua hãng *(✅ Đã chốt 2026-11-05)*.
- **BR-09:** Chỉ đưa vào kế hoạch **nguyên shipment** có đủ kích thước & khối lượng. Một kiện chỉ thuộc **tối đa một** kế hoạch chuyến xe chưa `Cancelled`. Một kế hoạch chỉ chứa shipment thuộc một kho; một kế hoạch / một xe chở được nhiều đơn — *(✅ Chốt lại 2026-12-01)* khi **công tắc ghép đơn tắt** (mặc định) thì chỉ nhiều đơn của **cùng một khách tới cùng một địa chỉ giao**; đơn của khách hoặc địa chỉ khác chỉ chung kế hoạch khi công tắc bật (BR-34).
- **BR-10:** Quy tắc xếp bắt buộc (ràng buộc cứng):
  - Kiện phải được đỡ **ít nhất 98% mặt đáy**; không lơ lửng, không chìa ra ngoài lòng thùng.
  - Tổng khối lượng các kiện trên một xe **không vượt tải trọng** của xe.
  - Kiện có cờ cho phép xoay được xoay theo **6 hướng**; kiện không cho phép xoay giữ nguyên hướng đặt.
  - **Chừa các góc gia cố** trên trần thùng.
  - Kiện chỉ đặt **vuông góc với các cạnh thùng**.
- **BR-11:** Chỉnh tay trên mô hình 3D vẫn phải thoả BR-10; vị trí vi phạm bị từ chối. Sau khi chỉnh, hệ thống tính lại xe bị chỉnh.
- **BR-12:** Số xe của một loại trong phương án **không vượt số chiếc sẵn có** của loại đó. Loại xe `Inactive` không được đề xuất cho kế hoạch mới.
- **BR-13:** Kế hoạch chỉ được `Confirmed` khi:
  - mọi kiện đã có vị trí, hoặc kiện không xếp được đã được xác nhận để lại;
  - không xe nào đang chờ tính lại.

  Không được để lại phần của đơn không cho giao một phần.
- **BR-14:** Sau `Confirmed`, danh sách kiện và sơ đồ xếp bị khoá. Muốn sửa phải mở lại về `Planned` (kèm lý do) khi **chưa xe nào bắt đầu xếp**. Mở lại huỷ các chuyến của kế hoạch, kể cả chuyến đã đặt xe. Đã bắt đầu xếp thì **không mở lại** và **không huỷ thường** được; chỉ có **huỷ có kiểm soát** *(Quyết định 29/10/2026 và 02/11/2026)*:
  - Chỉ **huỷ, không bao giờ mở lại**. Huỷ **cả kế hoạch** hoặc **một xe**. Xe bị huỷ được dỡ hàng; xe đó quay về `Planned` (chuyến mới, mã chuyến mới) để thuê xe khác, các xe còn lại vẫn chạy tiếp. Chuyến mới dùng cùng sơ đồ xếp, **trừ khi có kiện bị gỡ khỏi xe**: kiện bị gỡ bị loại khỏi kế hoạch (lý do `REMOVED_FROM_VEHICLE`, trả về khu `DISPATCH` chờ kế hoạch khác) và chuyến mới dùng **sơ đồ tính lại cho các kiện còn lại**; xe không còn kiện nào thì bị huỷ, không sinh chuyến mới *(✅ Đã chốt 2026-11-05)*.
  - Có **bất kỳ xe nào đã `Dispatched`** (đã rời kho) thì **không huỷ cả kế hoạch** được; huỷ từng xe còn lại.
  - Lý do là mã (`XE_HONG`, `SAI_XE`, `KIEN_KHONG_VUA`, `KHAC`) **kèm ghi chú bắt buộc với mọi mã**. Quyền riêng, mặc định gán **Quản lý kho** và **System Admin** (cấp theo mã quyền — [00 §2.3](../../00-system-overview/README.md)).
  - Kế hoạch / xe bị huỷ chuyển `Cancelled` ngay, nhưng kiện còn trên xe bị **khoá tới khi quét dỡ từng kiện** (Quản lý kho có thể xác nhận không quét khi nhãn hỏng, ghi người + thời điểm + ghi chú). Kiện đã tách "để lại" giữ nguyên.
  - Đã có **một lần huỷ có kiểm soát** thì kế hoạch **coi như đã bắt đầu xếp**: không mở lại về `Planned`, không huỷ thường.
  - **"Bỏ xe khỏi kế hoạch"** *(Quyết định 02/11/2026)* — dùng khi các xe khác đã rời kho và không có xe thay cho xe này:
    - Quyền riêng như huỷ có kiểm soát; bắt buộc **mã lý do và ghi chú**.
    - Chỉ cho xe `Planned` của kế hoạch `Confirmed`, khi **mọi xe còn lại đã `Dispatched`** (ít nhất một xe). Xe đã đặt (`Vehicle Booked`) phải **huỷ đặt xe trước**.
    - Kết quả: chuyến của xe đó `Cancelled` kèm mã + ghi chú, xe bị gỡ khỏi kế hoạch, kế hoạch chuyển `Dispatched`; kiện của xe đó được trả khỏi kế hoạch với lý do `VEHICLE_DROPPED` và chờ lập kế hoạch mới.
    - Bị từ chối nếu một kiện khác của cùng shipment đã rời kho trên xe đã `Dispatched`; với đơn không cho giao một phần, bị từ chối nếu shipment khác của đơn đó đã rời kho.
- **BR-15:** Mỗi xe của kế hoạch là **một chuyến bàn giao** có biên bản riêng. Kế hoạch chỉ `Dispatched` khi **mọi xe** đã ký bàn giao & rời kho.

**Chuyến bàn giao:**

- **BR-16:** Một chuyến chỉ một hãng (`Active`, chọn khi ghi nhận đặt xe) và một kho. Kiện của xe / kho khác bị chặn khi quét. Đổi hãng chỉ bằng huỷ đặt xe rồi đặt lại, khi chuyến chưa bắt đầu xếp.
- **BR-17:** **Kiện là thùng LPN.** Quét kiện bằng mã LPN (trên nhãn LPN hoặc nhãn giao hàng). Kích thước, khối lượng và cờ cho phép xoay dùng cho bàn giao và Load Planning lấy từ quy cách thùng của SKU ([01](../01-product-creation/README.md), [08](../08-packing/README.md) BR-07); kho không đo lại.
- **BR-18:** Bàn giao là **tất cả hoặc không**:
  - phải quét đủ mọi kiện của chuyến;
  - chuyến phải **có mã vận đơn** (BR-23);
  - phải xác nhận đã ký, có người đại diện hãng, **tên tài xế** (nhập tay, không tự điền — §4.2 bước 8; ngoại lệ do nhân viên chủ động tick "Người ký là tài xế" thì tên tài xế được chép sang ô người đại diện hãng ký bàn giao, sửa được) và biển số;
  - mọi shipment phải được đơn cho phép đi: không đang treo, không thiếu phần khi đơn không cho giao một phần. Đợt `BEFORE_DELIVERY` chưa thu và đợt giao chưa tới ngày bắt đầu cửa sổ giao chỉ cảnh báo, không chặn (BR-04).
- **BR-19:** Chuyến chỉ thay đổi qua kế hoạch (chốt, mở lại, huỷ), ghi nhận / huỷ đặt xe, hoặc qua huỷ có kiểm soát / bỏ xe khỏi kế hoạch (BR-14). Không có huỷ chuyến riêng lẻ ngoài các đường này.
- **BR-20:** Ước tính tải **chỉ để tham khảo**; không chốt kế hoạch, không chặn kiểm thùng. *(✅ 2026-11-29)* Không bước nào của đơn chờ hay kiểm ước tính (BR-30).

**Hãng, mã vận đơn & mốc hành trình** *(✅ Đã chốt 2026-11-05; cập nhật 02/12/2026 — bỏ kết nối hãng và webhook)*:

- **BR-21:** *(Bỏ — Quyết định 02/12/2026: không còn cấu hình kết nối hãng; danh mục hãng chỉ còn mã, tên, người liên hệ, điện thoại, trạng thái — §4.1.)*
- **BR-22:** Mỗi chuyến có **mã chuyến nội bộ** duy nhất, sinh khi tạo chuyến, in trên phiếu đặt xe và gửi hãng khi đặt xe. *(Bỏ phần ghép sự kiện webhook theo mã chuyến — Quyết định 02/12/2026.)*
- **BR-23:** **Bắt buộc có mã vận đơn trước khi ký bàn giao.** Mỗi chuyến một mã vận đơn; mã vận đơn **không trùng với chuyến khác của cùng hãng** (chuyến `Cancelled` không tính), kể cả giữa các dòng trong cùng file nhập (⚠️ giả định — §4.4).
- **BR-24:** **Sửa mã vận đơn:** trước khi chuyến rời kho — Dispatch Staff / Quản lý kho (tay, file); sau khi rời kho — **chỉ Quản lý kho, bắt buộc lý do**. Mọi thay đổi lưu lịch sử.
- **BR-25:** **Nhập mã vận đơn từ file** chỉ theo file mẫu của hệ thống; kiểm từng dòng trước khi áp dụng (§4.4); chỉ **áp dụng các dòng hợp lệ** (⚠️ giả định); dòng ghi đè mã đã có phải được báo trước ở bước xem trước. File đã nhập lưu làm file vận đơn của các chuyến được áp dụng.
- **BR-26:** *(Bỏ — Quyết định 02/12/2026: không còn áp sự kiện webhook; kết quả giao do Quản lý kho ghi từng shipment — BR-02.)*
- **BR-27:** *(Bỏ — Quyết định 02/12/2026: không còn sự kiện hãng, nhật ký sự kiện và danh sách lỗi.)*
- **BR-28:** **File vận đơn** và **POD** là tuỳ chọn (⚠️ giả định với POD — §4.3); thiếu không chặn bàn giao / ghi nhận giao thành công. Khách không xem file vận đơn / POD.
- **BR-29:** *(Bỏ — Quyết định 02/12/2026: không còn đặt xe qua API hãng, kể cả gửi toạ độ cho hãng.)*
- **BR-35:** *(Bỏ — Quyết định 02/12/2026: không còn giá tham khảo của hãng khi đặt xe.)*

**Ước tính tải** *(✅ Đã chốt 2026-11-29)*:

- **BR-30:** **Ai ước tính, ước tính cho gì, hết hiệu lực khi nào.** Ước tính tải theo đơn chỉ do **Quản lý kho của kho xuất** của đơn lập (theo phạm vi kho được gán — [00 §2.5.3](../../00-system-overview/README.md)), cho **cả đơn** hoặc **một đợt giao**; "ước tính thử" từ file Excel cũng chỉ Quản lý kho dùng. Sale không ước tính và không xem ước tính tải (Sale vẫn chọn kho xuất — [17](../../ecommerce/17-order-management/README.md) BR-22). Ước tính gắn với **kho xuất lúc ước tính**: Sale đổi kho xuất thì ước tính đó **hết hiệu lực** và phải ước tính lại ([17](../../ecommerce/17-order-management/README.md) BR-35). Ước tính ngân sách vận chuyển trên báo giá không phải ước tính tải (§4.0 bước 7).

  > Ghi chú tài liệu (2026-12-02): khi đưa `main` vào `develop`, quy tắc giá tham khảo khi đặt xe qua API (PR #72) đổi số thành **BR-35** (nay bỏ); BR-30 giữ nghĩa "ai ước tính tải" ([open-questions E27](../../open-questions/README.md)).

**Hàng hoàn theo lỗi** *(✅ Chốt lại 2026-12-01 — [open-questions D58](../../open-questions/README.md))*:

- **BR-31:** **Luật sau khi hàng hoàn về theo lý do thất bại** (§4.3 bước 3–4). **Lỗi do hãng** (`LOST`, `DAMAGED`): luật cũ (đơn `Returned`, hoàn tiền; gửi lại bằng đơn mới). **Mọi lý do khác** — `CUSTOMER_ABSENT`, `REFUSED`, `WRONG_ADDRESS`, `OTHER` và không có lý do: hãng báo hoàn hàng → **đợt sau của đơn không release**; phiếu nhập hàng hoàn chỉ nhập hàng, xác nhận phiếu → đơn treo `DELIVERY_FAILED`; Sale ghi nguyên nhân thực tế và quyết định giao lại riêng / giao kèm đợt sau (bắt buộc nhập phí giao lại, 0 được) hoặc chấm dứt ([17](../../ecommerce/17-order-management/README.md) §4.15, BR-38). Hàng giao lại đi bằng **shipment mới** của cùng đơn, cùng đợt, qua đủ các bước và điều kiện bàn giao như mọi shipment, chỉ sau khi kho xác nhận phiếu nhập hàng hoàn; **giao kèm đợt sau** (chỉ khi đợt đó release được ngay và xuất từ kho đang giữ hàng hoàn) thì đợt đó và mọi shipment hàng hoàn đi kèm **release cùng lúc**; hàng hoàn đi trong kế hoạch xếp xe của đợt, trên **một xe chở đợt đó** (đợt dùng được nhiều xe) — kế hoạch sai bị từ chối, bàn giao kiểm lại; đi riêng chỉ khi Sale cho giao một phần *(chốt lại 2026-12-01, vòng 2 theo backend)*; **giao lại riêng** thì đợt sau không release tới khi chuyến giao lại bàn giao, và chuyến giao lại không release khi một đợt đang release chưa bàn giao; không giao lại một phần. Đợt chỉ tính đã giao khi shipment chở hàng hoàn `Delivered`. Chấm dứt chỉ huỷ việc mà hàng chưa rời kho; thùng đã rời kho trong một shipment không được cất lại. Shipment cũ giữ `Returned`. 09 **không tính** phí giao lại (BR-07); hệ thống không gợi ý phí giao lại, chuyến giao lại đặt một xe mới với giá đã thoả thuận (BR-32) *(Quyết định 02/12/2026)*. *Trạng thái triển khai: backend đã làm (PR #540, #541 của repo backend, đã merge vào develop ngày 01/12/2026).*

**Giá đặt xe & ghép đơn** *(✅ Đã chốt 2026-12-01 — [open-questions D61, D62](../../open-questions/README.md); cập nhật 02/12/2026 — bỏ ngân sách chuyến và duyệt vượt)*:

- **BR-32:** **Lưu giá đặt xe** *(cập nhật 02/12/2026 — thay "lưu giá đặt xe và ngân sách chuyến")*. Mỗi lần ghi nhận đặt xe (kể cả đặt lại khi chuyến đã `Vehicle Booked` — thay giá cũ), Dispatch Staff / Quản lý kho **bắt buộc nhập giá đã thoả thuận với hãng, chưa VAT**; hệ thống lưu giá, người nhập và thời điểm theo chuyến. Giá hiện ở **trang chuyến** và **trang đơn** (theo từng xe chở đơn, chỉ nhân viên xem). Không so với ngân sách nào, không cần duyệt; hệ thống không lấy giá từ hãng. Huỷ đặt xe thì giá bị xoá khỏi chuyến, vẫn lưu trong lịch sử.
- **BR-33:** *(Bỏ — Quyết định 02/12/2026: không còn duyệt giá đặt xe vượt ngân sách chuyến, không còn ngưỡng duyệt.)*
- **BR-34:** **Công tắc "cho ghép đơn trên xe".** Cấu hình chung, **System Admin** bật / tắt (có nhật ký: trước, sau, người, thời điểm, ghi chú), **mặc định tắt**; người lập kế hoạch và Quản lý kinh doanh xem được giá trị. **Tắt**: một kế hoạch chuyến xe chỉ gồm hàng của **một khách tới một địa chỉ giao** — "cùng địa chỉ" là cùng khách, cùng phường / xã, tỉnh / thành và cùng dòng địa chỉ (bỏ qua khác biệt khoảng trắng, chữ hoa / thường; không xét người nhận, điện thoại, toạ độ — ⚠️ [open-questions D71](../../open-questions/README.md)); nhiều đơn của cùng khách tới cùng địa chỉ vẫn đi chung được. **Bật**: chạy như trước (nhiều khách, nhiều điểm giao trên một xe). Mỗi kế hoạch **chụp giá trị công tắc lúc lập** và giữ suốt đời kế hoạch; đổi công tắc chỉ áp cho **kế hoạch lập mới** (kế hoạch có trước khi có công tắc coi như bật). Quy tắc được **chặn ở hệ thống** khi tạo kế hoạch và khi sửa danh sách kiện, không chỉ ở màn hình; danh sách shipment chọn được cho một kế hoạch đã có shipment chỉ còn shipment cùng khách, cùng địa chỉ. Lý do: chủ dự án muốn chạy "một chuyến, một khách, một địa chỉ" nhưng giữ khả năng ghép để đổi nhanh nếu cần.

**Mốc hành trình** *(Quyết định 02/12/2026)*:

- **BR-36:** **Mốc hành trình do Quản lý kho ghi tay.** Chỉ người giữ quyền `fulfillment-tracking-milestones:UPDATE` (mặc định Quản lý kho, System Admin), trong phạm vi kho của chuyến, ghi mốc **đã lấy hàng** / **đang giao** **theo chuyến** cho chuyến đã `Dispatched`, kèm thời điểm hãng báo — không trước lúc rời kho, không ở tương lai; mỗi loại mốc tối đa một lần mỗi chuyến; chỉ ghi thêm, không sửa / xoá; lưu người ghi, thời điểm ghi (§4.5). Mốc không đổi trạng thái shipment / đơn. "Đã giao" là kết quả giao của shipment, không phải mốc. Khách thấy mốc trên trang đơn theo từng xe (BR-05).

### Edge case

| Tình huống | Hướng xử lý |
|------------|-------------|
| Địa chỉ giao sai / vùng hãng không phục vụ | Phát hiện trước bàn giao: Sale treo đơn lý do `ADDRESS`, liên hệ khách đổi địa chỉ (chỉ trước khi thùng đầu tiên dán nhãn — [08](../08-packing/README.md) BR-04; sau khi ký thì bằng **phụ lục đổi địa chỉ** có bằng chứng khách đồng ý — [17](../../ecommerce/17-order-management/README.md) BR-34, *✅ 2026-11-29*) hoặc Dispatch Staff đổi hãng (huỷ đặt xe rồi đặt lại, khi chưa bắt đầu xếp). Hãng báo sau bàn giao → `Delivery Failed` lý do `WRONG_ADDRESS`. |
| Kiện thất lạc khi hãng vận chuyển | `Delivery Failed` lý do `LOST`; khiếu nại / bồi thường với hãng ngoài hệ thống; giao lại hàng mới theo chính sách (lỗi do hãng — luật cũ, BR-31) |
| Kiện hư hỏng khi giao | `Delivery Failed` lý do `DAMAGED`; hàng hoàn về → `Returned` (lỗi do hãng — luật cũ, BR-31) |
| Hãng báo đã giao nhưng khách báo chưa nhận | Giữ đơn ở trạng thái tranh chấp; CSKH xác minh với hãng (ngoài hệ thống), đối chiếu POD nếu có; đơn không tự hoàn tất khi còn yêu cầu trả hàng mở. Hãng xác nhận báo sai → Quản lý kho sửa tay kết quả kèm lý do |
| Khách từ chối nhận / khách vắng, đóng cửa / sai địa chỉ / lý do khác / không có lý do *(✅ Chốt lại 2026-12-01 — D58)* | `Delivery Failed` lý do `REFUSED` / `CUSTOMER_ABSENT` / `WRONG_ADDRESS` / `OTHER` (hoặc không có) → hàng hoàn về → shipment `Returned`, đợt sau không release; nhập lại qua phiếu Hàng hoàn vào `QUARANTINE` — **chỉ nhập hàng**; xác nhận phiếu → đơn treo `DELIVERY_FAILED`; Sale ghi nguyên nhân thực tế (phí giao lại > 0 chỉ khi lỗi của khách); Sale quyết định giao lại riêng / giao kèm đợt sau (phí giao lại theo điều khoản hợp đồng, bắt buộc nhập, 0 được) hoặc chấm dứt (phí huỷ) ([17](../../ecommerce/17-order-management/README.md) §4.15) |
| Sale quyết giao lại sau hàng hoàn không do lỗi hãng | Shipment **mới** của cùng đơn, cùng đợt; release, lấy hàng, kiểm thùng, xếp xe, bàn giao như thường; giao kèm đợt sau thì đợt đó (release được ngay, cùng kho) và mọi shipment hàng hoàn đi kèm được release cùng lúc, hàng hoàn đi trên **một xe chở đợt đó**, mỗi shipment vẫn thuộc đợt của nó (BR-31) |
| Kế hoạch xếp xe không xếp được shipment hàng hoàn lên xe nào chở đợt sau của nó | Kế hoạch bị từ chối: hàng hoàn phải đi trên một xe chở đợt đó (đợt dùng được nhiều xe); hàng hoàn chỉ đi khi không còn gì của đợt trong kế hoạch nếu Sale cho phép giao một phần (BR-31, *chốt lại 2026-12-01, vòng 2 theo backend — thay "các shipment đi cùng phải cùng một xe"*) — Dispatch Staff đổi loại xe / chế độ rồi tính lại; phí giao lại Sale đã nhập không tự đổi |
| Chuyến giao lại đã lấy hàng, chưa bàn giao, Sale chấm dứt *(✅ 2026-12-01)* | Chuyến bị rút, thùng đã lấy cất lại (put-back) như huỷ đơn; không thu phí giao lại (BR-31) |
| Chuyến giao lại bị hãng làm thất lạc / hư hỏng *(✅ 2026-12-01)* | Phí giao lại bị bỏ; xử lý theo luật lỗi do hãng (BR-31) |
| Sale chấm dứt khi một đợt của đơn đã bàn giao / đã giao *(chốt lại 2026-12-01, vòng 2 theo backend)* | Shipment đó giữ nguyên trạng thái; thùng đã rời kho không vào hàng chờ cất lại, không cất lại tồn; chỉ phần còn chờ (shipment ở khu xuất hàng chưa bàn giao, thùng chưa xuất) bị dừng (BR-31) |
| Hàng hoàn về nguyên vẹn | Quản lý kho gỡ cách ly → cất về bin ([05](../05-putaway/README.md)); tồn khả dụng của SKU riêng, dùng được cho đơn sau của chính khách; không do lỗi hãng: trong lúc ca còn mở, **giữ (theo SKU) cho chuyến giao lại** của đơn — chỉ sau khi thùng của chính ca cất xong, đúng số đã về (*✅ 2026-12-01*) |
| Hàng hoàn thiếu thùng (thùng đã mở không nhập lại tồn, thùng ghi giảm) khi Sale quyết giao lại | Không giao lại một phần; chuyến chờ tới khi tồn của SKU tại kho xuất đủ, không thì Sale chấm dứt (*✅ 2026-12-01*) |
| Hàng hoàn về hư hỏng | Giữ ở `QUARANTINE`; ghi giảm cả thùng bằng điều chỉnh `DAMAGED` có duyệt ([20](../20-inventory-control/README.md)); khiếu nại hãng ngoài hệ thống |
| Hãng hoàn về thùng không thuộc shipment | Phiếu Hàng hoàn không nhận thùng đó ([03](../03-receipt/README.md)); Quản lý kho xử lý với hãng ngoài hệ thống |
| Khách chưa thu đủ / mới chuyển một phần đợt `BEFORE_DELIVERY` (`Partially Paid`) | Chỉ cảnh báo, vẫn bàn giao được; Sale nhắc khách qua chat ([16](../../ecommerce/16-sales-chat/README.md)); Kế toán thu sau |
| Xe đã xếp nhưng một đơn trên xe đang treo (ví dụ phiếu thu `ON_SIGNING` bị huỷ) | Ký bàn giao xe đó bị chặn; chờ gỡ treo, hoặc dỡ kiện của đơn đó (Quản lý kho huỷ có kiểm soát xe đó — BR-14; kiện bị khoá tới khi quét dỡ). Kiện của đơn đó bị loại khỏi kế hoạch, chờ ở khu `DISPATCH`; chuyến `Planned` mới của xe dùng sơ đồ tính lại cho các kiện còn lại |
| Tài xế đã đến, xếp xong nhưng chuyến chưa có mã vận đơn | Chặn ký bàn giao; Dispatch Staff nhập tay mã vận đơn (lấy từ tài xế / hãng) rồi ký |
| Nhãn giao rách, không quét được | Hệ thống không nhận kiện; in lại nhãn theo mã LPN ở [08](../08-packing/README.md) rồi quét lại |
| Một đơn đi nhiều xe / nhiều hãng | Mỗi xe một chuyến, một hãng, một mã vận đơn; đơn `Shipped` khi mọi kiện đã bàn giao. Khách thấy thông tin và mốc hành trình theo từng xe |
| Load Planning: còn kiện không xếp được | Hệ thống trả danh sách kèm lý do; Dispatch Staff thêm xe / đổi loại xe / đổi chế độ rồi tính lại, hoặc xác nhận để lại. Khi bắt đầu xếp xe, kiện để lại tách thành shipment mới cho chuyến sau. |
| Load Planning: kiện thiếu kích thước / khối lượng | Chặn tính phương án; Quản lý kho bổ sung quy cách thùng của SKU ở [01](../01-product-creation/README.md) |
| Chế độ *Giữ nguyên dòng*: các kiện của một dòng hàng không vừa một xe | Phần vượt được báo là không xếp được; Dispatch Staff chọn loại xe lớn hơn hoặc đổi chế độ |
| Xe thực tế đến khác loại / kích thước so với kế hoạch | Mở lại kế hoạch về `Planned` (chưa xếp lên xe), đổi loại xe & tính lại, chốt lại trước khi xếp; kiện không lên được ở lại khu `DISPATCH` |
| Quét nhầm kiện của xe / chuyến khác khi xếp xe | Hệ thống chặn, báo kiện thuộc xe nào |
| Thùng thực tế không vừa vị trí trên sơ đồ khi xếp lên xe | Dừng xếp xe đó; kiểm quy cách thùng của SKU ([01](../01-product-creation/README.md)), sửa nếu sai. Kế hoạch đã khoá thì xử lý với Quản lý kho (huỷ có kiểm soát xe đó nếu cần, mã `KIEN_KHONG_VUA` — BR-14) |
| Xe hỏng / xe đến sai sau khi đã bắt đầu xếp | Quản lý kho **huỷ có kiểm soát** xe đó (mã `XE_HONG` / `SAI_XE` + ghi chú), quét dỡ kiện; xe quay về `Planned` (mã chuyến mới) cùng sơ đồ để thuê xe khác, gửi hãng mã chuyến mới; các xe còn lại chạy tiếp (BR-14) |
| Các xe khác đã rời kho, còn một xe `Planned` không có xe thay | Quản lý kho **bỏ xe khỏi kế hoạch** (mã lý do + ghi chú; xe đã đặt thì huỷ đặt xe trước); kế hoạch `Dispatched`, kiện trả về với lý do `VEHICLE_DROPPED`, chờ kế hoạch mới (BR-14) |
| Sale đổi kho xuất sau khi Quản lý kho của kho cũ đã ước tính tải *(✅ 2026-11-29)* | Ước tính cũ hết hiệu lực, màn đơn ghi "ước tính cũ theo kho X, cần ước tính lại"; Quản lý kho của kho mới ước tính lại (BR-30) |
| Quản lý kho muốn biết riêng đợt giao 2 cần mấy xe | Ước tính theo đợt giao 2 (§4.0 bước 2) thay vì cả đơn |
| Ước tính tải lệch nhiều so với kế hoạch (vượt > 10%) | Cờ cảnh báo trên đối chiếu; Dispatch Staff kiểm lại quy cách thùng của SKU |
| File nhập mã vận đơn có dòng lỗi (mã chuyến sai, chuyến kho khác, đã rời kho, mã vận đơn trùng trong hãng / trong file) | Xem trước báo lỗi từng dòng; chỉ áp dụng các dòng hợp lệ; sửa file và nhập lại các dòng lỗi |
| Mã vận đơn nhập tay trùng với chuyến khác của cùng hãng | Từ chối, báo lỗi |
| Hãng báo kết quả giao cho một xe chở nhiều đơn (điện thoại, tin nhắn) *(Quyết định 02/12/2026)* | Quản lý kho ghi kết quả cho **từng shipment** (§4.3); shipment chưa có tin thì chưa ghi |
| Quản lý kho sửa `Delivered` → `Delivery Failed` khi hoá đơn của shipment đã phát hành | Hoá đơn đã phát hành không sửa được; hệ thống tạo nháp điều chỉnh giảm toàn bộ, Kế toán phát hành ([21](../../ecommerce/21-e-invoice/README.md) §4.4 — ⚠️ giả định) |
| Công tắc ghép đơn tắt, Dispatch Staff chọn shipment của hai khách (hoặc hai địa chỉ) cho một kế hoạch | Hệ thống từ chối: "Đang tắt ghép đơn: một kế hoạch chỉ gồm hàng của một khách tới một địa chỉ"; lập kế hoạch riêng cho từng khách / địa chỉ (BR-34) |
| Admin đổi công tắc ghép đơn khi có kế hoạch đang lập dở | Kế hoạch đã lập giữ giá trị đã chụp; chỉ kế hoạch lập mới theo giá trị mới (BR-34) |

---

## 7. Liên kết với các module khác

| Module | Quan hệ |
|--------|---------|
| [08 · Kiểm thùng & Dán nhãn giao hàng](../08-packing/README.md) | Nhận shipment `Ready to Dispatch` (thùng LPN, kích thước, khối lượng, cờ xoay, nhãn giao); nhãn hỏng phải in lại; đơn đã có thùng dán nhãn không huỷ được |
| [07 · Picking](../07-picking/README.md) | Các thùng đã phân bổ dùng cho ước tính tải; shipment huỷ → thùng cất lại |
| [01 · Product Creation](../01-product-creation/README.md) | Quy cách thùng của SKU (số cái chuẩn / thùng, kích thước, khối lượng thùng đầy, cờ cho phép xoay) cho ước tính tải, Load Planning và nhãn |
| [06 · Warehouse Map & Slotting](../06-warehouse-map-slotting/README.md) | Khu xuất hàng (`DISPATCH`) — nơi kiểm thùng & dán nhãn, gom shipment, chờ xe; địa chỉ kho in trên nhãn kiện và biên bản |
| [17 · Order Management](../../ecommerce/17-order-management/README.md) | Mọi đơn giao nguyên chuyến (17 BR-16); kết quả giao và mốc hành trình do Quản lý kho ghi, thông tin vận chuyển khách xem (17 BR-27); kho xuất do Sale chọn ở đơn; giao theo **lịch giao** (đợt giao, cửa sổ giao — bàn giao trước ngày bắt đầu chỉ cảnh báo, không chặn, 17 BR-29) và giao một phần do Sale quyết; trạng thái `Shipped` / `Partially Fulfilled` / `Delivered` / `Delivery Failed` / `Returned`; hàng hoàn không do lỗi hãng → đơn treo `DELIVERY_FAILED`, Sale quyết định giao lại / chấm dứt, chuyến chở hàng hoàn là shipment mới của cùng đơn (17 §4.15, *✅ 2026-12-01*); đơn không huỷ được từ khi thùng đầu tiên dán nhãn; trang đơn & thông báo "đã bàn giao vận chuyển" hiển thị tên hãng, mã vận đơn, biển số, mốc hành trình theo từng xe |
| [13 · Catalog](../../ecommerce/13-catalog/README.md) | Cổng khách hàng: khách xem thông tin vận chuyển của đơn (tên hãng, mã vận đơn, biển số, mốc hành trình) |
| [15 · Payment](../../ecommerce/15-payment/README.md) | Đợt `BEFORE_DELIVERY` của hợp đồng chưa thu chỉ cảnh báo khi bàn giao, không chặn; ngày giao thành công (Quản lý kho ghi) là mốc đến hạn của đợt `AFTER_DELIVERY` |
| [14 · Quote, Order & Contract](../../ecommerce/14-cart-and-order/README.md) | Hợp đồng mua bán của đơn: điều khoản giao hàng, lịch các đợt thanh toán; **dòng phí vận chuyển** thu của khách là tổng phụ phí theo thùng ở 14 (09 không tính phí — 14 BR-20); **ước tính ngân sách vận chuyển** của báo giá dùng lõi xếp xe của 09, không tạo ước tính tải (14 BR-34). *(Quyết định 02/12/2026)* Bỏ ngân sách chuyến và ngưỡng duyệt vượt ngân sách |
| [03 · Receipt](../03-receipt/README.md) | Hàng hoàn (RTO) nhập lại kho qua phiếu nhập loại **Hàng hoàn** (quét LPN, chỉ nhận thùng thuộc shipment), vào khu `QUARANTINE` |
| [20 · Inventory Control](../20-inventory-control/README.md) | Hàng hoàn ở `Quarantine`; Quản lý kho gỡ cách ly hoặc ghi giảm bằng điều chỉnh có duyệt |
| [05 · Putaway](../05-putaway/README.md) | Hàng hoàn đã gỡ cách ly được cất lại về bin |
| [16 · Sales Chat](../../ecommerce/16-sales-chat/README.md) | Kênh CSKH xử lý đơn trễ / khiếu nại giao hàng; khách xin file vận đơn / POD qua Sale |
| [21 · E-invoice](../../ecommerce/21-e-invoice/README.md) | Shipment `Delivered` (kèm ngày giao thành công) sinh hoá đơn nháp; sửa tay kết quả giao → huỷ nháp hoặc điều chỉnh giảm hoá đơn đã phát hành; shipment chở hàng hoàn mang thêm dòng **phí giao lại** (21 BR-16, *✅ 2026-12-01*) |
| [00 · System Overview §5](../../00-system-overview/README.md) | Bước 3 (cuối) của luồng Fulfillment |
| [00 · System Overview §2.3](../../00-system-overview/README.md) | Quyền công tắc ghép đơn (*✅ 2026-12-01*); quyền ghi mốc hành trình (*Quyết định 02/12/2026*) |

# 17 — Quản lý đơn hàng (Order Management)

> Đã chốt 2026-11-04: **sản xuất nằm ngoài hệ thống** (đơn vị sản xuất). Khi thiếu thành phẩm, Sale lập *(nay: Điều phối sản xuất — 2026-11-07)* **Đơn sản xuất (Production Order)** — chứng từ thuộc module này — và đơn chờ ở `Awaiting Stock` cho tới khi hàng nhập kho. Đơn chỉ được giữ hàng và xử lý xuất kho sau khi **Hợp đồng mua bán** đã ký và đủ điều kiện thanh toán theo hợp đồng ([14](../14-cart-and-order/README.md), [15](../15-payment/README.md)).
>
> Đã chốt 2026-11-04 (bổ sung): **không còn hàng trơn** — mọi dòng đơn là **SKU thành phẩm riêng của khách**. **Đơn sản xuất chỉ phát sinh từ đơn bán** (lập cho phần thiếu). Thành phẩm về kho đã được đơn vị sản xuất **đóng thùng sẵn (LPN)** và **chỉ xuất nguyên thùng**: không mở thùng, không lấy lẻ; thùng thành phẩm chính là kiện giao ([08 · Kiểm thùng & Dán nhãn giao hàng](../../warehouse/08-packing/README.md)).
>
> Đã chốt 2026-11-05: dòng đơn và dòng Đơn sản xuất tính bằng **số thùng** ([14](../14-cart-and-order/README.md) BR-08). **Mọi thùng đúng số cái chuẩn** của SKU — thùng lệch số chuẩn không được nhận vào kho ([03](../../warehouse/03-receipt/README.md)). Giữ hàng / phân bổ cho một dòng = **chọn đủ N thùng** của SKU (ưu tiên **FIFO** theo ngày nhập); thiếu thùng thì phần thiếu (tính theo thùng) đi Đơn sản xuất ([open-questions C32](../../open-questions/README.md)).
>
> Đã chốt 2026-11-05 (bổ sung):
> - "Yêu cầu sản xuất" đổi tên thành **Đơn sản xuất (Production Order)** — **một chứng từ chung** cho xưởng của công ty và đối tác ngoài, gửi theo **kênh kết nối** của đơn vị sản xuất; **Sale lập** *(nay: Điều phối sản xuất — 2026-11-07)*, **Quản lý kinh doanh (Sales Manager) duyệt và gửi** *(✅ Chốt lại 2026-11-20: bỏ bước duyệt — Điều phối sản xuất gửi, BR-23)*; có bước **khách duyệt mẫu in** (§4.3).
> - Bỏ hai role Điều phối đơn hàng và Inventory Planner: việc phía khách / sản xuất chuyển cho **Sale**, việc trong kho (release, task lấy hàng, khu chờ xuất, kết quả giao) chuyển cho **Quản lý kho** của kho xuất (§2). *(Cập nhật 2026-11-07: việc Đơn sản xuất chuyển sang role mới Điều phối sản xuất.)*
> - **Mỗi đơn bán có đúng một kho xuất**; mọi Đơn sản xuất của đơn giao về kho đó; không tách giao từ hai kho, không chuyển kho (module chuyển kho đã bỏ).
> - Ly / bao bì **không có hạn dùng**: phân bổ thùng theo **FIFO**; lô = lô sản xuất (gắn Đơn sản xuất) để truy vết.
> - Hàng trả / hàng hoàn nhập lại qua [03](../../warehouse/03-receipt/README.md) bằng **phiếu nhập loại Hàng hoàn** vào khu `QUARANTINE`.
>
> ✅ Đã chốt 2026-11-05 (khách tự thiết kế): **khách tự thiết kế trên app**, Quản lý kinh doanh duyệt *(✅ Chốt lại 2026-11-20: nay Điều phối sản xuất duyệt — [12](../12-product-design/README.md) §1 bước 3, §4.4)*; khi duyệt, **hệ thống tự xuất file in PDF/X** *(✅ Chốt lại 2026-12-01: nay chốt **file mô tả thiết kế**; đơn vị sản xuất tự dựng bản in)* và chốt design snapshot ([12](../12-product-design/README.md)). Đơn sản xuất đính kèm **file in PDF/X của snapshot** *(nay file mô tả thiết kế)* — luồng Đơn sản xuất không đổi. Khách muốn sửa thiết kế sau khi chốt đơn thì **tự tạo bản sửa** trên app; bản sửa được duyệt sinh SKU riêng mới, Sale đổi SKU dòng đơn (§4.7).
>
> ✅ Đã chốt 2026-11-05 (giao hàng): **bỏ hình thức gửi kiện qua hãng** — **mọi đơn giao nguyên chuyến** (thuê nguyên xe tải / container của hãng vận chuyển, đi qua kế hoạch xếp xe 3D — [09](../../warehouse/09-shipping/README.md)); **bỏ bước Sale chọn cách giao**. Mỗi xe / chuyến có **mã vận đơn** của hãng (kho nhập tay / nhập từ file). ~~Hãng có webhook thì **mốc hành trình** và kết quả giao (`Delivered` / `Delivery Failed` / `Returned`) **tự cập nhật**;~~ *(Quyết định 02/12/2026: không còn webhook — mốc hành trình và kết quả giao do)* Quản lý kho ghi / sửa tay kèm lý do. Khách xem **tên hãng, mã vận đơn, biển số và các mốc hành trình** trên trang đơn (§5.2).
>
> ✅ Đã chốt 2026-11-07 (góp ý hội đồng — giao theo lịch, sản xuất theo đợt): đơn giao theo **lịch giao** của hợp đồng ([14](../14-cart-and-order/README.md) BR-23) — mỗi **đợt giao** có **cửa sổ giao** (từ ngày – đến ngày). Hàng giữ cho đơn được tính cho **đợt sớm nhất trước**; **Đơn sản xuất gắn đúng một đợt giao**, ngày cần hàng = ngày bắt đầu cửa sổ giao. Xuất kho theo đợt; bàn giao trước **ngày bắt đầu** cửa sổ giao chỉ **cảnh báo**, không chặn (BR-29, *cập nhật 02/12/2026*). Sau khi ký, Sale **dời được cửa sổ giao** kèm mã lý do và bằng chứng khách đồng ý (BR-28). Thêm **lịch sản xuất** và **cảnh báo trễ** (§4.12, BR-30). Xem [open-questions D37, B44](../../open-questions/README.md).
>
> ✅ Đã chốt 2026-11-07 (role Điều phối sản xuất): thêm role **Điều phối sản xuất (Production Coordinator)** ([00 §2.1](../../00-system-overview/README.md)). Điều phối sản xuất **lập & gửi duyệt Đơn sản xuất**, ghi nhận nhận đơn / tiến độ / **vòng mẫu in**, **đóng thiếu / huỷ** Đơn sản xuất, khai báo **danh mục đơn vị sản xuất** và **thời gian sản xuất chuẩn**, lập **Đơn sản xuất bù** khi hàng lỗi phát hiện sau nhập kho (§4.13). **Sale** giữ việc với khách: chọn kho xuất, treo đơn, giao một phần, đổi SKU dòng đơn, dời cửa sổ giao, gửi thẻ duyệt mẫu in và báo tiến độ cho khách. **Sales Manager** vẫn duyệt và gửi Đơn sản xuất *(chốt lại 2026-11-20: bỏ bước duyệt, Điều phối sản xuất gửi — xem BR-23)*.
>
> ✅ Chốt lại 2026-11-20 (Điều phối sản xuất làm chủ khâu sản xuất): **bỏ bước duyệt Đơn sản xuất** — Điều phối sản xuất **gửi thẳng** Đơn sản xuất `Draft` → `Sent` (kể cả đơn mình lập); **Sales Manager không duyệt nữa** mà **được báo mỗi lần một Đơn sản xuất được gửi** và xem mọi Đơn sản xuất. Ghi nhận đơn vị sản xuất nhận đơn có **ghi chú tuỳ chọn**. Lý do ở BR-23. Điều phối sản xuất cũng **duyệt bản thiết kế của khách** thay Quản lý kinh doanh ([12](../12-product-design/README.md) §1 bước 3, §4.4). Xem [open-questions B46](../../open-questions/README.md).
>
> ✅ Đã chốt 2026-11-28 (Sale phụ trách khách): việc vận hành sau khi ký — **chọn kho xuất, treo / gỡ treo, duyệt / từ chối yêu cầu huỷ, cho phép giao một phần, quyết định khi giao thất bại, đổi địa chỉ giao** — **không bị chặn** theo người phụ trách: mọi Sale vẫn làm được, để vận hành không tắc khi người phụ trách vắng. Nhưng mỗi lần một người **khác người phụ trách / người thay** làm, đơn ghi **"làm hộ"** trong lịch sử và **người phụ trách được báo** (BR-32). Thông báo của module dành cho Sale (cảnh báo trễ, yêu cầu huỷ, yêu cầu trả hàng, đơn chưa chọn kho…) đi tới **Sale phụ trách khách** theo quy tắc chung, không còn báo mọi Sale ([18](../18-customer-information/README.md) BR-20, [00 §6](../../00-system-overview/README.md)).
>
> ✅ Đã chốt 2026-11-28 (thiếu thùng — khách chọn hướng trên thẻ chat): khi đơn treo `INVENTORY` vì thiếu thùng mà Quản lý kho **không phân bổ lại được** từ kho xuất ([07](../../warehouse/07-picking/README.md) §4.4 bước 11, [08](../../warehouse/08-packing/README.md) §4.2 bước 4), Sale gửi **thẻ "Đơn thiếu N thùng"** trong [chat](../16-sales-chat/README.md); khách **bấm chọn một trong ~~bốn~~ ba hướng** — chờ sản xuất phần thiếu, giảm số thùng, giao một phần rồi đóng phần còn lại ~~, huỷ đơn~~ *(✅ Chốt lại 2026-11-29: bỏ hướng huỷ đơn khỏi thẻ — §4.14)*. **Lựa chọn của khách trên thẻ là bằng chứng**; **Sale bấm Thực hiện**, hệ thống chạy đúng thao tác hiện có của hướng đó. Giữ nguyên: mỗi đơn một kho xuất, không chuyển kho (BR-22); Sale vẫn là người thực hiện; Sale vẫn xử lý được không qua thẻ (§4.14, BR-33).
>
> ✅ Đã chốt 2026-11-29 (kho xuất, ước tính xe, địa chỉ, theo dõi theo vai trò):
> - **Sale vẫn chọn kho xuất** (không đổi luồng, không đổi điều kiện đổi kho), bằng **hộp chọn kho gọn**: mỗi kho một dòng theo thứ tự gợi ý, chỉ cảnh báo khi kho có thể không đủ chỗ, không còn bảng m³ (§4.2 bước 2). Sale **không còn** ước tính tải, "ước tính thử" hay bảng sức chứa kho.
> - **Ước tính tải theo đơn** (tham khảo) do **Quản lý kho của kho xuất** làm, ước tính được cho cả đơn hoặc **từng đợt giao**; Sale đổi kho xuất thì ước tính hiện hành **hết hiệu lực**, phải ước tính lại (§4.2 bước 4, BR-35; [09](../../warehouse/09-shipping/README.md) §4.0).
> - **Đổi địa chỉ giao sau khi ký** phải qua **phụ lục** ghi địa chỉ mới và phụ phí vận chuyển tuỳ chọn, có hiệu lực khi có bằng chứng khách đồng ý (như dời cửa sổ giao — BR-28); phụ phí thu riêng; vẫn không đổi được sau khi thùng đầu tiên dán nhãn (§4.7 bước 25a, BR-34).
> - Sale theo dõi sản xuất trên màn **"Tiến độ đơn của khách"** (chỉ đọc), không dùng màn lịch sản xuất của Điều phối sản xuất (§4.12 bước 47a, BR-36).
> - **Đợt giao và đợt thanh toán** hiện theo việc của từng người: khách thấy trạng thái từng đợt giao kèm đợt thanh toán gắn đợt đó; Sale thấy đợt thanh toán nào chặn bàn giao; Kế toán thấy đợt giao gắn kèm đã giao chưa (§5.5, BR-37; [15](../15-payment/README.md) §4.8).
>
> ✅ Chốt lại 2026-12-01 (chủ dự án — hàng hoàn không do lỗi hãng, [open-questions D58](../../open-questions/README.md)) — thay, **cho mọi hàng hoàn không do lỗi hãng** (mọi lý do trừ `LOST`, `DAMAGED` — kể cả `OTHER` và không có lý do), quyết định 2026-11-19 "hàng hoàn về kho → đơn `Returned`, đi tới hoàn tiền; muốn gửi lại thì Sale tạo đơn mới" và các quyết định 2026-11-23 "phiếu nhập hàng hoàn tất toán chuyến hàng; không thu phí chuyến hỏng":
> - hãng báo hoàn hàng → **ca giao thất bại** chờ **Sale quyết định** (Sale thấy ca trong lúc hàng đang trên đường về), đợt sau không release; phiếu nhập hàng hoàn **chỉ nhập hàng** (không động tới tiền, không đóng số lượng) và đưa **cả đơn treo** `DELIVERY_FAILED` (treo khác tạm dừng, không bị gỡ);
> - Sale ghi nguyên nhân thực tế và một quyết định: **giao lại riêng** (shipment mới cùng đơn, cùng đợt), **giao kèm đợt sau** (đợt sau release được ngay, xuất từ kho đang giữ hàng hoàn; release cùng lúc, hàng hoàn đi trên một xe chở đợt đó; vẫn tính cho đợt của mình) — cả hai chỉ sau khi kho nhận hàng, **bắt buộc nhập phí giao lại** (chưa thuế, 0 được; ~~hệ thống gợi ý số~~ — bỏ, Quyết định 02/12/2026; > 0 chỉ khi lỗi của khách và hợp đồng có điều khoản; theo nguyên nhân Sale ghi trên ca, đến hạn khi chuyến `Delivered`), hoặc **chấm dứt** — ghi được từ lúc hãng báo hoàn hàng, căn cứ thoả thuận hoặc thông báo (đóng phần chưa giao, phí huỷ theo điều khoản huỷ); nhắc Sale sau N ngày kể từ khi hàng về kho (mặc định 7), không tự huỷ (§4.15, §5.7, BR-38);
> - lỗi do hãng (`LOST`, `DAMAGED`) **giữ luật cũ**; đơn và ca đã tất toán theo luật cũ giữ nguyên; đơn có yêu cầu trả hàng còn mở vẫn tất toán hàng hoàn khi kho nhận hàng (ngoại lệ).
>
> *Trạng thái triển khai: backend đã làm (PR #540, #541 của repo backend, đã merge vào develop ngày 01/12/2026). Các chi tiết chốt theo backend (chủ dự án, 2026-12-01) ghi trong §4.15, §5.7, BR-38.*

## 1. Mục đích (Purpose)

Trung tâm **theo dõi và điều hành vòng đời đơn hàng**, từ lúc Sale tạo đơn ([14](../14-cart-and-order/README.md)) đến khi hoàn tất / đóng. Module này:

- giám sát trạng thái đơn;
- **chọn kho xuất** (một kho cho mỗi đơn), **kiểm tồn SKU riêng tại kho xuất** (hàng dư từ đơn trước, hàng trả) và giữ hàng **theo số thùng** (nguyên thùng) khi đơn `Confirmed`;
- lập, gửi và theo dõi **Đơn sản xuất** cho phần thiếu của **từng đợt giao**, gồm **duyệt mẫu in** với khách; **lịch sản xuất** và **cảnh báo trễ** (§4.12); **Đơn sản xuất bù** khi hàng lỗi phát hiện sau nhập kho (§4.13);
- giao theo **lịch giao** của hợp đồng: xuất kho theo đợt, cảnh báo (không chặn) khi bàn giao trước cửa sổ giao, **dời cửa sổ giao** khi hai bên đồng ý (§4.5);
- cảnh báo **sức chứa kho** khi lập Đơn sản xuất / chọn kho xuất ([06](../../warehouse/06-warehouse-map-slotting/README.md));
- quyết định dùng **khu chờ xuất (`STAGING`)** cho đơn chưa xuất ngay;
- chuyển đơn cho kho thực hiện [Fulfillment](../../warehouse/07-picking/README.md);
- **treo / gỡ treo đơn**;
- xử lý **huỷ đơn** (yêu cầu huỷ, phí huỷ), **giao một phần** (thiếu hàng trong một đợt giao; mọi đợt từ cùng kho xuất), **đổi / trả hàng**;
- xử lý **hàng hoàn không do lỗi hãng** — **ca giao thất bại**: treo đơn, Sale quyết định giao lại (kèm phí giao lại) hoặc chấm dứt (kèm phí huỷ) (§4.15, *✅ 2026-12-01*);
- là nguồn thông tin đơn cho khách, Sale, kho, kế toán.

Order Management là **lớp điều hành** (orchestration): nó không tự lấy hàng, kiểm thùng, giao hàng hay sản xuất mà **ra lệnh** cho các module thực thi (và gửi Đơn sản xuất cho đơn vị sản xuất), rồi **hợp nhất trạng thái** từ chúng.

---

## 2. Actor liên quan

| Actor | Vai trò |
|-------|---------|
| **Nhân viên Sale (Sales Staff)** | *(✅ 2026-11-28)* Mọi Sale làm được các việc dưới đây cho mọi đơn; làm cho khách **không do mình phụ trách / lo thay** thì ghi "làm hộ" và người phụ trách được báo (BR-32). Tra cứu đơn, CSKH. **Chọn kho xuất** khi đơn `Confirmed` (hệ thống gợi ý; hộp chọn gọn — *✅ 2026-11-29: không ước tính tải, không xem bảng sức chứa kho*). Xem **tóm tắt tiến độ** Đơn sản xuất của đơn (chỉ đọc, không có thông tin gửi xưởng — BR-36), gửi **thẻ duyệt mẫu in** cho khách trong chat, nhắc khách duyệt, **báo tiến độ sản xuất** cho khách. Theo dõi tiến độ trên màn **"Tiến độ đơn của khách"** (§4.12 bước 47a, *✅ Chốt lại 2026-11-29 — thay "theo dõi lịch sản xuất"*), nhận **cảnh báo trễ**; báo khách và **dời cửa sổ giao** (kèm bằng chứng khách đồng ý). **Đổi SKU dòng đơn** khi khách sửa thiết kế (§4.7). **Lập phụ lục đổi địa chỉ giao** kèm phụ phí vận chuyển (§4.7 bước 25a, *✅ 2026-11-29*). **Treo / gỡ treo đơn** (trừ treo tín dụng). **Duyệt / từ chối yêu cầu huỷ** của khách; huỷ đơn thay khách. **Quyết định cho phép giao một phần**; **đóng phần còn lại**. Duyệt / từ chối yêu cầu trả hàng. *(✅ 2026-11-28)* Khi đơn thiếu thùng mà không phân bổ lại được: **gửi thẻ "Đơn thiếu N thùng"** cho khách trong chat (người đang được giao hội thoại — [16](../16-sales-chat/README.md) BR-12), nhắc khách chọn, **Thực hiện** hướng khách đã chọn (§4.14). *(✅ 2026-12-01)* **Hàng hoàn không do lỗi hãng**: liên hệ khách và **ghi quyết định cho ca giao thất bại** — giao lại riêng / giao kèm đợt sau (nhập **phí giao lại**, chưa thuế, 0 được) hoặc chấm dứt (nhập **phí huỷ** theo điều khoản huỷ, chọn bên chịu phí) (§4.15). |
| **Điều phối sản xuất (Production Coordinator)** *(thêm 2026-11-07)* | Phạm vi mọi kho. **Lập, gửi và theo dõi Đơn sản xuất** cho phần thiếu của từng đợt giao — gửi thẳng cho đơn vị sản xuất, không qua duyệt, kể cả đơn mình lập *(✅ Chốt lại 2026-11-20, BR-23)*: chọn đơn vị sản xuất, ngày cần hàng, bật / tắt cờ duyệt mẫu in; ghi nhận đơn vị sản xuất `Accepted` và ngày hoàn thành dự kiến (kèm ghi chú tuỳ chọn), tiến độ, chuyển `In Production`; các **vòng mẫu in** (tải ảnh / video, ngày gửi mẫu vật, mở vòng in lại, phân loại lý do in lại); **đóng thiếu / huỷ** Đơn sản xuất. Theo dõi **lịch sản xuất**, nhận và xử lý **cảnh báo trễ** với đơn vị sản xuất (§4.12). Khai báo **danh mục đơn vị sản xuất** và **thời gian sản xuất chuẩn**. Lập **Đơn sản xuất bù** khi hàng lỗi phát hiện sau nhập kho (§4.13). **Được báo** khi Sale thực hiện hướng **chờ sản xuất** khách chọn trên thẻ thiếu thùng, để lập Đơn sản xuất cho đợt (§4.14) *(✅ 2026-11-28)*. Không chat với khách. |
| **Quản lý kinh doanh (Sales Manager)** | **Nhận thông báo** mỗi khi một Đơn sản xuất được gửi và **xem** mọi Đơn sản xuất (chỉ đọc) — **không duyệt** Đơn sản xuất *(✅ Chốt lại 2026-11-20: bỏ quyền "Duyệt Đơn sản xuất" và bước trả lại, BR-23)*. Xem dashboard bán hàng (§4.11), **lịch sản xuất** và nhận **cảnh báo trễ** (§4.12). |
| **Quản lý kho (Warehouse Manager)** *(của kho xuất)* | **Release đơn** cho kho **theo từng đợt giao**, tạo tác vụ lấy hàng & giao người; **ước tính tải** (tham khảo) cho đơn hoặc từng đợt giao của đơn có kho xuất là kho mình (§4.2 bước 4, BR-35 — *✅ 2026-11-29*); xem **lịch sản xuất** của kho mình, nhận cảnh báo **đợt giao trễ**; **quyết định giữ hàng ở khu chờ xuất**; **chuyển tác vụ sang khu xuất hàng**. **Ghi nhận kết quả giao** (`Delivered` / `Delivery Failed` / hàng hoàn) và **mốc hành trình** khi hãng báo lại *(Quyết định 02/12/2026)*, và **sửa tay kết quả giao kèm lý do** khi hãng báo sai ([09](../../warehouse/09-shipping/README.md)). Quyết định hàng hoàn / hàng trả trong khu `QUARANTINE` ([03](../../warehouse/03-receipt/README.md), [20](../../warehouse/20-inventory-control/README.md)). *(✅ 2026-12-01)* Release **chuyến chở hàng hoàn** sau khi Sale quyết giao lại (§4.15). Theo dõi bảng sức chứa kho và **nhận thông báo** khi Đơn sản xuất được gửi về kho mình ([06](../../warehouse/06-warehouse-map-slotting/README.md) §4.6). Cách ly và ghi giảm thùng lỗi của Đơn sản xuất — hệ thống báo Điều phối sản xuất để lập Đơn sản xuất bù (§4.13). Báo Sale khi thiếu thùng mà không phân bổ lại được; **được báo** khi Sale thực hiện hướng khách chọn trên thẻ thiếu thùng (§4.14) *(✅ 2026-11-28)*. Xem dashboard bán hàng. |
| **Kế toán (Accountant)** | **Duyệt / từ chối đơn treo vì tín dụng** ([15](../15-payment/README.md) §4.3); hoàn tiền; đối soát; **xem chi tiết & lịch sử đơn (chỉ đọc)** *(Quyết định 21/10/2026)*; xem đợt giao gắn đợt thanh toán **đã giao ngày nào / chưa giao** (§5.5, *✅ 2026-11-29*) |
| **Nhân viên kho (Warehouse Staff)** | Nhận lệnh xuất; lấy nguyên thùng theo LPN; kiểm đủ thùng & dán nhãn giao hàng; bàn giao; nhập kho thành phẩm (theo thùng) theo Đơn sản xuất và nhập hàng hoàn ([03](../../warehouse/03-receipt/README.md)) |
| **Đơn vị sản xuất** *(ngoài hệ thống — xưởng của công ty hoặc đối tác ngoài)* | Nhận phiếu Đơn sản xuất kèm **file mô tả thiết kế** và bộ file của design snapshot qua kênh kết nối; **tự dựng bản in** từ file mô tả (lề tràn, đường bế, mép dán, tách màu — [12](../12-product-design/README.md) §3, *✅ Chốt lại 2026-12-01*); xác nhận nhận đơn và ngày hoàn thành dự kiến; in **mẫu thử** khi đơn cần duyệt mẫu in; sản xuất, đóng thùng đúng số chuẩn, giao về **đúng kho nhận** |
| **Khách hàng sỉ** | Xem đơn, hợp đồng, các đợt thanh toán, **lịch giao và tình trạng từng đợt giao** — kèm các đợt thanh toán gắn đợt đó (*✅ 2026-11-29*) — trên cổng (trạng thái rút gọn, §5.2); **theo dõi giao hàng** theo từng xe: tên hãng, mã vận đơn, biển số, các mốc hành trình. **Duyệt mẫu in** hoặc **yêu cầu in lại** kèm ghi chú (trên sàn — mục mẫu thiết kế của tôi, [13](../13-catalog/README.md) — hoặc thẻ hành động trong [chat](../16-sales-chat/README.md)). **Gửi yêu cầu huỷ**, gửi yêu cầu trả hàng (trên cổng hoặc qua chat). **Chọn hướng xử lý khi đơn thiếu thùng** trên thẻ "Đơn thiếu N thùng" (trong chat hoặc trên trang đơn — §4.14) *(✅ 2026-11-28)*. |
| **Hệ thống** | Hợp nhất trạng thái từ Payment / Đơn sản xuất / Receipt / Picking / Kiểm thùng & Dán nhãn / Shipping — kể cả kết quả giao và mốc hành trình **Quản lý kho ghi** ở [09](../../warehouse/09-shipping/README.md) *(Quyết định 02/12/2026)*. **Gợi ý kho xuất** và hiện **còn trống dự kiến** của các kho; **cảnh báo sức chứa** (với Sale chỉ là cảnh báo trong hộp chọn kho — *✅ 2026-11-29*); đổi kho xuất thì cho **ước tính tải** hiện hành **hết hiệu lực** (BR-35). Kiểm tồn và giữ đủ số thùng của dòng tại kho xuất; **tính thùng đã giữ cho từng đợt giao** (đợt sớm nhất trước) và trạng thái hiển thị của đợt (§5.5). Cảnh báo (không chặn) khi bàn giao đợt giao chưa tới cửa sổ giao. **Sinh cảnh báo trễ** (§4.12). Khi Điều phối sản xuất gửi Đơn sản xuất: **kiểm lại file in, xuất phiếu và gửi qua kênh** của đơn vị sản xuất, báo Quản lý kho của kho nhận và Sales Manager. **Cảnh báo vượt số lần in mẫu miễn phí**. Giữ hàng nhập theo Đơn sản xuất cho đơn liên quan khi cất hàng xong. Đóng yêu cầu huỷ không còn quyết được. **Lập nội dung thẻ "Đơn thiếu N thùng"** từ đơn (số thùng thiếu, hệ quả tiền / ngày của từng hướng) và cho thẻ **hết hiệu lực** khi tình huống không còn (§4.14). *(✅ 2026-12-01)* Hàng hoàn không do lỗi hãng: **mở ca giao thất bại** khi hãng báo hoàn hàng (chặn release đợt sau), **treo đơn** `DELIVERY_FAILED` khi kho xác nhận phiếu nhập hàng hoàn, giữ hàng hoàn cho chuyến giao lại, **gợi ý phí giao lại**, mở khoản phí giao lại khi chuyến chở hàng hoàn bàn giao, **nhắc Sale** khi ca chờ quá N ngày kể từ khi hàng về kho (mặc định 7) — không tự chấm dứt, không tự nhắn khách (§4.15). Tự hoàn tất và tự đóng đơn mỗi đêm. Thông báo Điều phối sản xuất / Sale / Sales Manager / Quản lý kho. |

---

## 3. Input / Output

### Input

| Nguồn | Dữ liệu |
|-------|---------|
| [14 Quote, Order & Contract](../14-cart-and-order/README.md) | Đơn và hợp đồng (dòng hàng kèm **ngày giao khách yêu cầu** của từng dòng, dòng phí khuôn / bản in, dòng phí vận chuyển, thuế VAT từng dòng, địa chỉ, tổng tiền có thuế, lịch thanh toán (kèm đợt giao gắn kèm, nếu có), **lịch giao** (các đợt, cửa sổ giao, số thùng từng SKU), **số lần in mẫu miễn phí**); đơn chuyển `Confirmed` |
| [15 Payment](../15-payment/README.md) | Trạng thái các đợt thanh toán, huỷ phiếu thu, vị thế tín dụng, số tiền phải hoàn / đã hoàn |
| [20 Inventory Control](../../warehouse/20-inventory-control/README.md) | Tồn khả dụng theo SKU riêng / kho, theo **số thùng** (từng thùng LPN, mỗi thùng đúng số cái chuẩn); kết quả giữ hàng |
| [06 Warehouse Map & Slotting](../../warehouse/06-warehouse-map-slotting/README.md) | **Bảng sức chứa kho** từng kho (m³): sức chứa, đang chiếm, sắp về, **còn trống dự kiến** |
| [01 Product Creation](../../warehouse/01-product-creation/README.md) | Quy cách thùng của SKU (số cái / thùng, kích thước D × R × C → thể tích thùng) |
| Danh mục **Đơn vị sản xuất** (Điều phối sản xuất khai báo) | Tên, mã, liên hệ nhận đơn, **kênh kết nối** (phiếu PDF / email; API là phạm vi sau), **thời gian sản xuất chuẩn** (số ngày — dùng cho cảnh báo, §4.12) |
| [03 Receipt](../../warehouse/03-receipt/README.md) | Số thùng thành phẩm đã nhập theo từng Đơn sản xuất (thùng lệch số chuẩn không nhận); phiếu nhập Hàng hoàn |
| [12 Design Management](../12-product-design/README.md) | Design snapshot của SKU riêng và bộ file chốt khi bản thiết kế được duyệt — **file mô tả thiết kế**, ảnh xem trước, đặc tả — đính kèm Đơn sản xuất |
| [07](../../warehouse/07-picking/README.md)/[08](../../warehouse/08-packing/README.md)/[09](../../warehouse/09-shipping/README.md) | Cập nhật picked / short, packed (đã kiểm đủ thùng & dán nhãn giao hàng), đã bàn giao; theo từng xe / chuyến: **tên hãng, mã vận đơn, biển số, các mốc hành trình** (kèm thời điểm); kết quả giao và mốc hành trình — Quản lý kho ghi tay *(Quyết định 02/12/2026)* |
| Khách / Sale | Yêu cầu huỷ (kèm mã lý do), yêu cầu trả hàng, đổi địa chỉ, **duyệt mẫu in / yêu cầu in lại**, **hướng xử lý thiếu thùng khách chọn trên thẻ** và lệnh **Thực hiện** của Sale (§4.14) |
| [20 Inventory Control](../../warehouse/20-inventory-control/README.md) — điều chỉnh tồn | Điều chỉnh ghi giảm `DAMAGED` đã duyệt của thùng thuộc lô một Đơn sản xuất — căn cứ lập **Đơn sản xuất bù** (§4.13) |

### Output

| Kết quả | Dùng bởi |
|---------|----------|
| **Trạng thái đơn hợp nhất** + dòng thời gian sự kiện | Khách, Sale, kho, kế toán |
| **Thông tin theo dõi giao hàng cho khách** — theo từng xe: tên hãng, mã vận đơn, biển số, các mốc hành trình kèm thời điểm (§5.2) | Khách (trang đơn trên cổng, thông báo "đã bàn giao vận chuyển") |
| **Kho xuất** của đơn | 20, 07, 03 (kho nhận của Đơn sản xuất), 06 (sắp xuất) |
| **Giữ hàng** theo SKU riêng, theo số thùng (nguyên thùng), tại kho xuất, cho đơn `Confirmed` | [20 Inventory Control](../../warehouse/20-inventory-control/README.md) |
| **Đơn sản xuất** (kèm **đợt giao**, ngày cần hàng; loại thường / **bù** — §4.13) + phiếu Đơn sản xuất (PDF) kèm file mô tả thiết kế của snapshot, gửi qua kênh của đơn vị sản xuất | Đơn vị sản xuất; [03 Receipt](../../warehouse/03-receipt/README.md) (nhập kho theo Đơn sản xuất); [06](../../warehouse/06-warehouse-map-slotting/README.md) (phần "sắp về" của bảng sức chứa) |
| **Mẫu in chờ duyệt** (ảnh / video từng vòng) | Khách ([13](../13-catalog/README.md) mẫu thiết kế của tôi, [16](../16-sales-chat/README.md) thẻ hành động) |
| **Lệnh xuất kho (release)** — danh sách thùng (LPN) đã phân bổ, kèm chỉ định lấy về **khu chờ xuất** (`STAGING`) hay thẳng **khu xuất hàng** (`DISPATCH`) | [07 Picking](../../warehouse/07-picking/README.md) |
| **Yêu cầu huỷ** và quyết định | Khách, Sale |
| **Tiền hoàn / phí huỷ** khi huỷ, đóng phần còn lại hoặc trả hàng | [15 Payment](../15-payment/README.md) |
| **Ca giao thất bại** (hàng hoàn không do lỗi hãng — §4.15, §5.7) *(✅ 2026-12-01)*: shipment hoàn về, lý do của hãng, **nguyên nhân thực tế** Sale ghi, quyết định của Sale (giao lại riêng / giao kèm đợt sau / chấm dứt), **phí giao lại** — số đã nhập (chưa thuế; ~~số gợi ý~~ — bỏ, Quyết định 02/12/2026), thuế suất ngày quyết định, lúc phí đến hạn hoặc bị bỏ — hoặc **phí huỷ** kèm bên chịu phí và **căn cứ chấm dứt** (thoả thuận / thông báo — *✅ 2026-12-01*), ngày hàng về kho, người, thời điểm, ghi chú | [15 Payment](../15-payment/README.md) (khoản phí giao lại, tất toán khi chấm dứt); [07](../../warehouse/07-picking/README.md) / [09](../../warehouse/09-shipping/README.md) (chuyến chở hàng hoàn); [21 E-invoice](../21-e-invoice/README.md) (dòng phí giao lại); Sale, Kế toán |
| **Trả hàng được duyệt hoàn tiền** (thùng bị trả, shipment chứa các thùng đó) — để lập hoá đơn điều chỉnh giảm | [21 E-invoice](../21-e-invoice/README.md) |
| **Dashboard bán hàng** — đơn & **doanh số (đơn đã ký)** theo ngày, SKU bán chạy, đơn theo trạng thái (§4.11) | Sales Manager, Kế toán, Quản lý kho, System Admin |
| **Lịch sản xuất** — mọi Đơn sản xuất đang mở theo ngày cần hàng, kèm đơn / đợt giao, ngày hoàn thành dự kiến, cờ trễ (§4.12) | Điều phối sản xuất, Sale, Sales Manager, Quản lý kho (kho của mình) |
| **Cảnh báo trễ** — `AT_RISK`, `PRODUCTION_LATE`, `PO_NEEDED`, `DELIVERY_LATE` (§4.12) | Điều phối sản xuất (trừ `DELIVERY_LATE`), Sale, Sales Manager; Quản lý kho (đợt giao trễ) |
| **Lịch sử dời cửa sổ giao** — đợt, cửa sổ cũ / mới, mã lý do, bằng chứng khách đồng ý, người, thời điểm (BR-28) | Sale, Sales Manager, Kế toán; khách thấy lịch giao hiệu lực |
| **Thẻ "Đơn thiếu N thùng"** — đợt giao, SKU và số thùng thiếu, ba hướng (*✅ Chốt lại 2026-11-29*, bỏ huỷ đơn) kèm hệ quả tiền / ngày; **lựa chọn của khách** (ai, lúc nào, hướng — bằng chứng), người và thời điểm **Thực hiện**, trạng thái thẻ (§4.14, §5.6) | Khách ([16](../16-sales-chat/README.md) thẻ hành động, trang đơn §5.2); Sale, Sales Manager (trang đơn, lịch sử đơn); Quản lý kho của kho xuất, Điều phối sản xuất (được báo khi Sale thực hiện) |

---

## 4. Luồng nghiệp vụ từng bước (Step-by-step)

### 4.1. Tiếp nhận đơn đã xác nhận

1. Đơn từ [14](../14-cart-and-order/README.md) vào xử lý khi `Confirmed`: hợp đồng `Signed`, mọi đợt `ON_SIGNING` đã thu đủ ([15](../15-payment/README.md)), không bị treo tín dụng. Trước đó (`Draft`, `Pending Contract`, `Pending Payment`) đơn chỉ được theo dõi, chưa chọn kho xuất, chưa giữ hàng.

### 4.2. Chọn kho xuất, kiểm tồn & release

2. **Chọn kho xuất** — mỗi đơn có **đúng một kho xuất** (BR-22). Khi đơn `Confirmed`, hệ thống ~~hiện cho Sale, theo từng kho: **tồn khả dụng** (số thùng) của từng SKU riêng trong đơn và **còn trống dự kiến** (m³) theo bảng sức chứa kho~~ tính, theo từng kho, **tồn khả dụng** (số thùng) của từng SKU riêng trong đơn và **còn trống dự kiến** (m³) theo bảng sức chứa kho ([06](../../warehouse/06-warehouse-map-slotting/README.md)) — Sale chỉ thấy kết quả qua **hộp chọn kho** dưới đây *(✅ Chốt lại 2026-11-29)*; hệ thống **gợi ý** theo thứ tự ưu tiên *(✅ Đã chốt 2026-11-05 — [open-questions C3](../../open-questions/README.md))*:
   1. kho **đang có đủ hàng** (tồn khả dụng đủ số thùng) cho mọi dòng của đơn;
   2. rồi tới kho **còn chỗ** (còn trống dự kiến) cho phần phải sản xuất — còn trống dự kiến không nhỏ hơn thể tích phần phải sản xuất; kho **còn trống dự kiến lớn hơn** trước. Kho chưa tính được thể tích phần phải sản xuất (thiếu kích thước thùng) hoặc chưa tính được bảng sức chứa coi như không còn chỗ;
   3. rồi tới các kho còn lại. Trong mỗi nhóm, sau các tiêu chí trên: kho có **nhiều thùng khả dụng hơn** trước, rồi theo **mã kho**.

   *(✅ Đã chốt 2026-11-15: thứ tự chi tiết của gợi ý.)*

   **Sale chọn kho xuất.** Chỉ báo còn hàng trên sàn tính theo **mọi kho** ([13](../13-catalog/README.md) BR-07), nên có thể khác hàng có sẵn ở kho xuất được chọn.

   **Hộp chọn kho** *(✅ Chốt lại 2026-11-29 — thay "hiện cho Sale tồn khả dụng và còn trống dự kiến (m³) theo bảng sức chứa kho")* — Sale vẫn là người chọn, theo cùng thứ tự gợi ý ở trên, nhưng hộp chọn chỉ nêu điều Sale cần để quyết:
   - mỗi kho **một dòng**, đúng thứ tự gợi ý: "Kho A — có sẵn 40/60 thùng; thiếu 20 thùng phải sản xuất"; kho đứng đầu gắn nhãn **"Gợi ý"**;
   - **không hiện bảng m³** — hệ thống **không gửi** các số m³ sức chứa cho người không có quyền xem sức chứa, không chỉ ẩn trên màn; Sale không xem bảng sức chứa kho ([06](../../warehouse/06-warehouse-map-slotting/README.md) §4.6);
   - nhắc **điều kiện đổi kho** (dưới đây), và cho biết kho đã bị **khoá** vì đã gửi Đơn sản xuất để Sale biết trước khi bấm;
   - chọn kho khác kho gợi ý trong khi kho gợi ý đang có hàng của khách → hệ thống **hỏi xác nhận**, vì số thùng đó sẽ không dùng cho đơn này.
   - Thể tích phần phải sản xuất (số thùng thiếu × thể tích thùng) lớn hơn còn trống dự kiến của kho được chọn → **cảnh báo** Sale "Kho có thể không đủ chỗ — hỏi Điều phối sản xuất trước khi chọn", không chặn (BR-25).
   - Hàng dư của SKU nằm ở kho khác kho xuất **không dùng cho đơn này**; không có chuyển kho.
   - **Đổi kho xuất** chỉ được khi đơn chưa có hàng giữ và chưa có Đơn sản xuất nào từ `Sent` trở đi; đổi kho thì đổi kho nhận của các Đơn sản xuất chưa gửi (`Draft`). *(✅ 2026-11-29)* Đổi kho thì **ước tính tải** hiện hành của đơn (do Quản lý kho của kho cũ lập — bước 4) **hết hiệu lực** (chuyển sang "đã bị thay", không thêm trạng thái mới); màn đơn ghi "ước tính cũ theo kho X, cần ước tính lại" và Quản lý kho của kho mới ước tính lại (BR-35).

   > ✅ Đã chốt 2026-11-05: kho xuất chỉ đổi được trước khi có hàng giữ / Đơn sản xuất đã gửi. Xem [open-questions](../../open-questions/README.md).
3. **Kiểm tồn & giữ hàng** — hệ thống kiểm **tồn khả dụng của SKU riêng tại kho xuất** cho từng dòng — có thể còn **hàng dư** từ đơn trước hoặc **hàng trả** đã đưa lại tồn khả dụng — và **giữ phần có sẵn** cho đơn ([20](../../warehouse/20-inventory-control/README.md)). Luôn kiểm tồn trước khi lập Đơn sản xuất.
   - **Giữ theo số thùng** — dòng đơn tính bằng số thùng và mọi thùng đúng số cái chuẩn của SKU, nên giữ hàng cho dòng cần N thùng = **chọn đủ N thùng (LPN)** của SKU tại kho xuất, ưu tiên **FIFO** theo ngày nhập (BR-21). Có sẵn ít hơn N thùng thì giữ hết số thùng có sẵn; phần còn lại (tính theo thùng) là phần thiếu.
   - **Theo đợt giao** *(✅ Đã chốt 2026-11-07)* — thùng đã giữ cho dòng được **tính cho đợt giao sớm nhất trước** (theo thứ tự đợt của lịch giao — [14](../14-cart-and-order/README.md) BR-23); phần thiếu được tính **riêng cho từng đợt**. Hàng nhập về sau (theo Đơn sản xuất, hàng trả) cũng bù vào đợt sớm nhất còn thiếu. Đơn một đợt thì như cũ.
4. **Hình thức giao** — **mọi đơn giao nguyên chuyến**: kho thuê nguyên xe tải / container của hãng vận chuyển và lập **kế hoạch xếp hàng 3D** theo kích thước / khối lượng thùng ([09](../../warehouse/09-shipping/README.md)); một xe có thể chở nhiều đơn của cùng kho (*chốt lại 2026-12-01:* khi công tắc ghép đơn tắt — mặc định — chỉ nhiều đơn của cùng khách tới cùng địa chỉ — [09](../../warehouse/09-shipping/README.md) BR-34). **Không có bước chọn cách giao** (BR-16).
   > ✅ Đã chốt 2026-11-05: bỏ hình thức gửi kiện qua hãng; khách không chọn hình thức giao hay hãng trên cổng khách hàng. Phí vận chuyển là **dòng phí vận chuyển** trên báo giá / đơn / hợp đồng ([14](../14-cart-and-order/README.md) BR-20); ~~do Sale nhập, hệ thống không tự tính~~ *(chốt lại 2026-12-01: tổng phụ phí theo thùng Sale đặt, hệ thống gợi ý từ ngân sách xe)*.

   - **Ước tính tải** *(✅ Chốt lại 2026-11-29 — thay "Sale / Quản lý kho ước tính tải")* — **Quản lý kho của kho xuất** ước tính số thùng, m³, kg và số xe dự kiến cho **cả đơn** hoặc cho **một đợt giao** của đơn, từ khi đơn `Confirmed` và đã có kho xuất ([09](../../warehouse/09-shipping/README.md) §4.0). Ước tính **chỉ để tham khảo**: không bước nào của đơn chờ hay kiểm ước tính. Quản lý kho của kho khác không ước tính được đơn này. Sale không ước tính và không xem ước tính: điều Sale cần để trả lời khách là **kho xuất** và **ngày giao dự kiến**, không phải số xe (BR-35).
5. **Kết quả kiểm tồn:**
   - **Đủ hàng** → đơn `Ready to Fulfill`; **Quản lý kho của kho xuất release** đơn: hàng giữ được phân bổ vào **các thùng (LPN) cụ thể** (bin, lô) ([20](../../warehouse/20-inventory-control/README.md)), tạo tác vụ lấy hàng và giao người → [Picking](../../warehouse/07-picking/README.md).
   - **Thiếu hàng** → đợt giao thiếu hiện trong danh sách **đợt giao còn thiếu** của lịch sản xuất (§4.12); **Điều phối sản xuất** lập **Đơn sản xuất** cho phần thiếu (§4.3); khi Đơn sản xuất được gửi (`Sent`) → đơn `Awaiting Stock`. Khách không muốn chờ sản xuất thì Sale giảm số thùng với khách (theo quy tắc sửa đơn §4.7). Sale báo khách và **dời cửa sổ giao** (§4.5) nếu trễ so với lịch giao.
   - **Đơn nhiều đợt giao** — "đủ hàng / thiếu hàng" ở trên xét cho **đợt giao kế tiếp** (đợt sớm nhất chưa bàn giao): đợt 1 đủ thì đơn `Ready to Fulfill` dù đợt sau còn thiếu. Phần thiếu của các đợt sau được Điều phối sản xuất lập Đơn sản xuất **dần theo từng đợt**; hệ thống nhắc bằng cảnh báo `PO_NEEDED` (§4.12).

### 4.3. Đơn sản xuất (Production Order)

Đơn sản xuất là **một chứng từ chung** cho mọi đơn vị sản xuất (xưởng của công ty hoặc đối tác ngoài); quy trình không phân nhánh theo loại đơn vị, chỉ khác **kênh kết nối** khai báo trong danh mục **Đơn vị sản xuất** (tên, mã, liên hệ nhận đơn, kênh kết nối: phiếu PDF / email ở giai đoạn này; API là phạm vi sau; **thời gian sản xuất chuẩn** — số ngày từ khi gửi đơn tới khi hàng về kho, dùng cho cảnh báo §4.12).

> ⚠️ Giả định: thời gian sản xuất chuẩn mặc định **14 ngày** (cấu hình chung), Điều phối sản xuất chỉnh theo từng đơn vị sản xuất. Xem [open-questions B44](../../open-questions/README.md).

> ✅ Đã chốt 2026-11-05, cập nhật 2026-11-07: danh mục Đơn vị sản xuất do **Điều phối sản xuất** khai báo và duy trì (trước đây Sales Manager). Xem [open-questions](../../open-questions/README.md).

6. **Lập Đơn sản xuất** (`Draft`) — **Điều phối sản xuất lập, chỉ từ đơn bán**, cho phần thiếu của **một đợt giao**: đơn `Confirmed` thiếu thành phẩm sau khi đã kiểm tồn SKU riêng tại kho xuất (bước 3); Điều phối sản xuất chọn đợt giao (từ danh sách đợt giao còn thiếu — §4.12), hệ thống điền sẵn các dòng thiếu của đợt đó. Đơn nhiều đợt thì lập dần cho từng đợt, không cần lập hết khi đơn vừa `Confirmed`. Không có Đơn sản xuất bổ sung tồn; **Đơn sản xuất bù** cho hàng lỗi vẫn gắn đơn bán (§4.13).

   | Phần | Nội dung |
   |------|----------|
   | **Đầu đơn** | Mã; **loại** — thường / **bù** (§4.13; Đơn sản xuất bù kèm tham chiếu Đơn sản xuất gốc và phiếu điều chỉnh ghi giảm); **đơn bán liên quan**; **đợt giao** (đúng một đợt của lịch giao); khách; **đơn vị sản xuất** (chọn từ danh mục); **kho nhận = kho xuất của đơn bán** (không sửa riêng); **ngày cần hàng** — mặc định = **ngày bắt đầu cửa sổ giao** của đợt giao (BR-26); người lập; **người gửi** *(✅ Chốt lại 2026-11-20; Đơn sản xuất gửi trước ngày này còn ghi người duyệt)* |
   | **Dòng** | **SKU riêng của khách**; **số thùng** = phần thiếu của dòng đơn trong đợt giao đó; số cái / thùng; **tổng số cái** = số thùng × số cái / thùng (để đơn vị sản xuất đóng đúng số chuẩn mỗi thùng); quy cách thùng; **file mô tả thiết kế** và bộ file của design snapshot (chốt khi bản thiết kế được duyệt), kèm **tệp gốc của khách** (ảnh, logo bố cục đã duyệt dùng) — link tải có kiểm checksum ([12 §3](../12-product-design/README.md)); yêu cầu đóng thùng / dán nhãn |
   | **Tuỳ chọn** | Ghi chú |
   | **Cờ "cần duyệt mẫu in"** | Điều phối sản xuất bật / tắt theo từng đơn khi lập. **Mặc định bật** khi Đơn sản xuất có SKU **sản xuất lần đầu** (SKU chưa có Đơn sản xuất nào tới `In Production`); tắt khi mặc định bật thì **bắt buộc lý do** |
   | **Vòng mẫu in** | Danh sách các vòng mẫu (bước 9) |

   > ⚠️ Giả định: giữ quy tắc hiện hành ở bảng trên (mặc định bật chỉ khi có SKU sản xuất lần đầu). **Còn mở** (chờ chủ dự án chốt): với sản phẩm thiết kế riêng, có bật **mặc định** cờ "cần duyệt mẫu in" cho **mọi** Đơn sản xuất không — đơn vị sản xuất tự chế bản từ file in vector và file mô tả thiết kế ([12 §3](../12-product-design/README.md)), nên bản in thử là chốt chặn cuối. Xem [open-questions B47](../../open-questions/README.md).

   **Cảnh báo sức chứa** — khi lập, hệ thống hiện **còn trống dự kiến**, **chờ duyệt** và **còn trống nếu duyệt hết** của kho nhận ([06](../../warehouse/06-warehouse-map-slotting/README.md) §4.6); thể tích Đơn sản xuất (Σ số thùng × thể tích thùng D × R × C — [01](../../warehouse/01-product-creation/README.md)) lớn hơn còn trống dự kiến, hoặc lớn hơn còn trống nếu duyệt hết (các Đơn sản xuất khác **chưa gửi** — `Draft` — về cùng kho; tên cột giữ từ khi còn bước duyệt, ✅ Chốt lại 2026-11-20) → **cảnh báo**, không chặn (BR-25).

   > ✅ Đã chốt 2026-11-05, cập nhật 2026-11-07: **ngày cần hàng** của Đơn sản xuất lấy mặc định từ **ngày bắt đầu cửa sổ giao** của đợt giao (trước đây: ngày giao khách yêu cầu của dòng đơn); Điều phối sản xuất chỉnh được khi Đơn sản xuất còn `Draft` (kể cả sau khi bị trả lại — *✅ Chốt lại 2026-11-20: không còn trả lại*), lịch giao không đổi theo. Xem [open-questions B33](../../open-questions/README.md).
7. **Gửi** — Điều phối sản xuất thoả thuận trước với đơn vị sản xuất ngoài hệ thống (điện thoại / Zalo / email), xem lại **bảng sức chứa tính tại thời điểm gửi** cùng cảnh báo nếu vượt (BR-25, không chặn), rồi **gửi** → `Sent` — không qua duyệt, người lập tự gửi được (BR-23):
   - hệ thống **kiểm lại file mô tả thiết kế** của từng design snapshot (file không còn khớp bản khách đã chốt → **chặn**, không gửi gì) và kiểm đơn vị sản xuất còn dùng;
   - hệ thống xuất **phiếu Đơn sản xuất (PDF)** kèm file mô tả thiết kế, bộ file của snapshot và **tệp gốc của khách**, rồi **gửi qua kênh kết nối** của đơn vị sản xuất; ghi **người gửi** và thời điểm gửi;
   - đơn bán → `Awaiting Stock`; **thông báo cho Quản lý kho của kho nhận** (số thùng, thể tích, ngày cần hàng), kèm `WARN` nếu lần gửi này làm còn trống dự kiến của kho chuyển sang âm ([06](../../warehouse/06-warehouse-map-slotting/README.md) §4.6); **thông báo cho Sales Manager** (mã Đơn sản xuất, số thùng, ngày cần hàng — trong app).
   - Gửi rồi không rút lại: đơn vị sản xuất rút lui thì Điều phối sản xuất **huỷ** (bước 13) và lập Đơn sản xuất mới cho đơn vị khác.

   > ✅ Chốt lại 2026-11-20 *(thay "Gửi duyệt & duyệt": Điều phối sản xuất gửi duyệt → `Pending Approval`, Sales Manager — người duyệt ≠ người lập — duyệt → `Sent` hoặc trả lại → `Draft`)*: bỏ bước duyệt; mọi việc bước duyệt làm lúc gửi vẫn làm lúc gửi. Lý do ở BR-23. Xem [open-questions B46](../../open-questions/README.md).
8. **Đơn vị sản xuất nhận đơn** → `Accepted` — đơn vị sản xuất xác nhận nhận đơn và **ngày hoàn thành dự kiến**; Điều phối sản xuất ghi nhận tay, kèm **ghi chú tuỳ chọn** (ví dụ ai xác nhận, qua kênh nào; tối đa 500 ký tự, ghi một lần) *(✅ Chốt lại 2026-11-20)*. Không bắt buộc bằng chứng: điều cần chứng minh khi tranh chấp với đơn vị sản xuất — đã gửi gì, lúc nào, ai gửi, cho ai — hệ thống đã giữ (phiếu đúng như đã gửi, file in có checksum, nhật ký, lịch sử trạng thái). Chưa ghi nhận nhận đơn mà hàng đã về vẫn nhập được khi Đơn sản xuất không cần duyệt mẫu in (bước 11). Ngày hoàn thành dự kiến muộn hơn ngày cần hàng → cảnh báo `AT_RISK` (§4.12).
9. **Duyệt mẫu in** *(chỉ khi bật cờ)* — đơn vị sản xuất in vài **mẫu thử** theo file mô tả thiết kế đã chốt. Điều phối sản xuất tải **ảnh / video** mẫu của vòng 1 lên → `Sample Pending`; Sale gửi **thẻ duyệt mẫu in** cho khách trong chat. Mỗi **vòng mẫu**:
   - Điều phối sản xuất tải ảnh / video mẫu; **mẫu vật tuỳ chọn** — Điều phối sản xuất ghi ngày gửi mẫu vật cho khách.
   - Khách xem trên sàn (mục **mẫu thiết kế của tôi** — [13](../13-catalog/README.md)) hoặc **thẻ hành động trong chat** do Sale gửi ([16](../16-sales-chat/README.md)) và chọn:
     - **Duyệt** → Đơn sản xuất `In Production`; hệ thống gửi **thông báo mẫu đã duyệt** tới đơn vị sản xuất qua kênh kết nối để bắt đầu in hàng loạt, Điều phối sản xuất theo dõi xác nhận (✅ đã chốt 2026-11-05 — xem [open-questions B31](../../open-questions/README.md));
     - **Yêu cầu in lại** kèm ghi chú → Điều phối sản xuất ghi **lý do in lại** và mở **vòng mới** (Đơn sản xuất vẫn `Sample Pending`).
   - Mỗi vòng ghi: **số vòng**, ảnh / video, ngày gửi mẫu vật, kết quả (duyệt / yêu cầu in lại), ghi chú của khách, **lý do in lại**:

     | Mã lý do in lại | Nghĩa | Tính vào số lần in mẫu miễn phí |
     |-----------------|-------|--------------------------------|
     | `PRINT_DEFECT` | Lỗi in của đơn vị sản xuất | Không |
     | `CUSTOMER_CHANGE` | Khách đổi ý (màu, vị trí, chi tiết in…) với cùng file in | Có |

   - **Số lần in mẫu miễn phí** lấy từ điều khoản hợp đồng của đơn bán ([14](../14-cart-and-order/README.md)). Mở vòng mới làm số lần in mẫu tính phí vượt số lần miễn phí → hệ thống **cảnh báo** Điều phối sản xuất và Sale, **không chặn**; phí phát sinh xử lý bằng phụ lục ngoài hệ thống (phạm vi sau).
   - Khách cần **sửa thiết kế** (không phải lỗi in) → khách tự **tạo bản sửa** trên app và gửi duyệt ([12](../12-product-design/README.md)); bản sửa được duyệt sinh SKU mới; Sale đổi SKU của dòng đơn (§4.7 bước 25); Điều phối sản xuất huỷ Đơn sản xuất hiện tại và lập Đơn sản xuất mới với SKU mới.

   > ✅ Đã chốt 2026-11-05: số lần in mẫu tính trên từng Đơn sản xuất, gồm cả vòng đầu; vòng in lại `PRINT_DEFECT` không tính. Khách chỉ ghi chú khi yêu cầu in lại; **Điều phối sản xuất phân loại** lý do `PRINT_DEFECT` / `CUSTOMER_CHANGE` *(cập nhật 2026-11-07; trước đây Sale)*. Xem [open-questions](../../open-questions/README.md).
10. **Sản xuất hàng loạt** → `In Production`:
    - có cờ duyệt mẫu in: hệ thống chuyển khi khách **duyệt mẫu** (bước 9);
    - không có cờ: Điều phối sản xuất chuyển từ `Accepted` khi đơn vị sản xuất báo bắt đầu (có thể cập nhật ngày hoàn thành dự kiến).

    Tiến độ do Điều phối sản xuất ghi nhận tay, Sale xem trên đơn để báo khách; hệ thống không tích hợp hệ thống sản xuất (kênh API là phạm vi sau).
11. **Nhập kho thành phẩm** — đơn vị sản xuất giao hàng **đã đóng thùng sẵn** về **kho nhận** (= kho xuất của đơn bán); kho nhập **theo Đơn sản xuất** ([03](../../warehouse/03-receipt/README.md)) theo **số thùng**: quét / dán nhãn LPN, hệ thống tự gán lô = mã Đơn sản xuất, cất nguyên thùng vào bin. Thùng có số cái khác số chuẩn **không được nhận** (trả lại đơn vị sản xuất; phần đó của Đơn sản xuất vẫn mở). Kho đầy → nhận vào khu tạm `OVERFLOW` ([06](../../warehouse/06-warehouse-map-slotting/README.md)), cất lên bin khi có chỗ. Hệ thống cập nhật số thùng đã nhận từng dòng:
    - nhận một phần → `Partially Received`; nhận đủ mọi dòng → `Received`;
    - Đơn sản xuất **không có cờ duyệt mẫu in** còn ở `Sent` / `Accepted` mà hàng đã về → hệ thống chuyển `In Production` trước rồi mới ghi nhận. Đơn sản xuất **có cờ** mà mẫu chưa được duyệt (`Sent` / `Accepted` / `Sample Pending`) → **không nhập theo đơn này** được;
    - các thùng nhận được **giữ cho đơn liên quan ngay khi cất hàng xong** ([05](../../warehouse/05-putaway/README.md)) — tồn chỉ khả dụng sau Putaway.
12. **Đóng thiếu** — Điều phối sản xuất **đóng** → `Closed` (bắt buộc lý do) khi: Đơn sản xuất `Partially Received` mà đơn vị sản xuất không giao nốt; hoặc `In Production` mà đơn vị sản xuất dừng hẳn khi chưa giao gì. Phần thiếu của đơn được xử lý theo §4.4 bước 16.
13. **Huỷ** — Đơn sản xuất **chưa in hàng loạt** (`Draft` / `Sent` / `Accepted` / `Sample Pending`) huỷ được → `Cancelled` (bắt buộc lý do), ví dụ đơn bán bị huỷ, khách sửa file thiết kế, hàng đã có (hàng trả về kho xuất), hoặc đơn vị sản xuất rút lui sau khi đã gửi. Đơn đã gửi thì Điều phối sản xuất báo đơn vị sản xuất dừng qua kênh kết nối.

> Đã chốt 2026-11-05: phiếu Đơn sản xuất (PDF) gửi qua kênh kết nối của đơn vị sản xuất (email ở giai đoạn này); phản hồi `Accepted`, tiến độ và mẫu in do Điều phối sản xuất ghi nhận tay *(cập nhật 2026-11-07)*; không tích hợp hệ thống sản xuất. Đơn sản xuất `In Production` mà đơn vị sản xuất dừng hẳn khi chưa giao gì thì **đóng** (`Closed`), không huỷ.

### 4.4. Chờ hàng & khu chờ xuất (Staging)

14. **Đích lấy hàng** — mỗi tác vụ lấy hàng (pick task) Quản lý kho release gồm các thùng (LPN) đã phân bổ, lấy nguyên thùng, có **đích** là `DISPATCH` (khu xuất hàng — mặc định) hoặc `STAGING` (khu chờ xuất) ([07](../../warehouse/07-picking/README.md)). **Quản lý kho quyết định** có giữ hàng ở khu chờ xuất hay không. Lấy về `STAGING` chỉ **chuyển vị trí**: khoản phân bổ vẫn `Held`, **chưa trừ tồn**; tác vụ / dòng ở trạng thái `Staged`; hàng được **gom và giữ riêng cho đơn**.

    > ✅ Đã chốt 2026-11-05: tồn ở `STAGING` đã gắn đơn, không khả dụng cho đơn khác. Xem [open-questions](../../open-questions/README.md).
15. **Đơn `Awaiting Stock`** — phần có sẵn tại kho xuất đã được giữ. Chỉ tạo được tác vụ lấy hàng khi **đích là `STAGING`**, hoặc khi Sale **cho phép giao một phần** (§4.5):
    - **Dùng khu chờ xuất** → lấy trước phần có sẵn về `STAGING`.
    - **Không dùng** → phần có sẵn nằm tại bin (đã giữ cho đơn) tới khi đủ hàng.
16. **Đủ hàng** — khi hệ thống đã giữ đủ thùng cho **đợt giao kế tiếp** (đơn một đợt: mọi Đơn sản xuất của đơn đã `Received`) → đơn `Ready to Fulfill` (hoặc, với đợt thứ hai trở đi, đơn vẫn ở `Partially Fulfilled` và đợt chuyển "Sẵn sàng" — §5.5):
    - Đơn đã có tác vụ về `STAGING` → các thùng còn lại được **lấy bổ sung vào cùng tác vụ** về `STAGING`. Khi đủ, Quản lý kho **chuyển cả tác vụ sang khu xuất hàng** một lần: lúc đó mới **trừ tồn**, khoản phân bổ thành `Consumed`, thùng sang khu xuất hàng.
    - Đơn chưa có tác vụ → Quản lý kho release tác vụ đích `DISPATCH` (hoặc `STAGING` nếu chưa xuất ngay).

    Đơn sản xuất bị đóng thiếu (`Closed`) mà đơn vẫn thiếu → Điều phối sản xuất lập Đơn sản xuất mới cho phần còn thiếu, hoặc Sale (nếu cho phép giao một phần) giao phần đã có rồi đóng phần còn lại (§4.8).
17. **Chờ đợt `BEFORE_DELIVERY`** — đơn đủ hàng nhưng khách chưa trả đợt thu trước giao: Quản lý kho có thể cho lấy hàng về `STAGING` chờ rồi mới chuyển sang khu xuất hàng, hoặc vẫn kiểm thùng & dán nhãn — bàn giao vận chuyển **không bị chặn**, chỉ cảnh báo tới khi đợt `Paid` *(Quyết định 02/12/2026)* ([15](../15-payment/README.md) BR-08). Đơn đủ hàng, xuất ngay → lấy thẳng sang khu xuất hàng, không qua `STAGING`.

### 4.5. Giao theo lịch giao & giao một phần

**Giao theo lịch giao** *(✅ Đã chốt 2026-11-07 — góp ý hội đồng)* — lịch giao lấy từ hợp đồng ([14](../14-cart-and-order/README.md) BR-23); đơn một đợt chạy như đơn giao một lần.

- **Xuất kho theo đợt** — Quản lý kho release tác vụ lấy hàng cho **các thùng của đợt giao kế tiếp** khi đợt đó đủ hàng (hoặc về `STAGING` như §4.4). Release, lấy hàng, kiểm thùng làm được **trước** ngày bắt đầu cửa sổ giao để kịp xếp xe.
- **Bàn giao trước cửa sổ giao chỉ cảnh báo** *(Quyết định 02/12/2026)* — shipment của một đợt chưa tới **ngày bắt đầu** cửa sổ giao vẫn ký bàn giao vận chuyển được; 09 hiện **cảnh báo** khi bắt đầu xếp và khi ký bàn giao, không chặn ([09](../../warehouse/09-shipping/README.md) BR-04). Khách đồng ý nhận sớm → Sale **dời cửa sổ giao** (dưới đây). Hàng xong sớm mà khách chưa muốn nhận thì giữ tại kho (bin hoặc `STAGING`) (BR-29).
- **Đợt thanh toán gắn đợt giao** — `BEFORE_DELIVERY` gắn đợt *k* chỉ cảnh báo (không chặn) khi bàn giao của đợt *k*; `AFTER_DELIVERY` gắn đợt *k* đến hạn khi đợt *k* giao xong ([15](../15-payment/README.md) §4.1).
- **Trạng thái đơn không thêm mới** — trước khi đợt 1 bàn giao, đơn đi như hiện nay theo đợt 1 (`Confirmed` → `Awaiting Stock` / `Ready to Fulfill` → `Picking` → `Packed`; đợt 1 **hoàn tất kiểm thùng một phần** (giao một phần, bước 18) → `Partially Fulfilled` **ngay lúc hoàn tất** — [08](../../warehouse/08-packing/README.md) §4.4); đợt 1 bàn giao mà còn đợt chưa giao → `Partially Fulfilled`; các đợt sau được lấy hàng, kiểm thùng (kể cả kiểm đủ), bàn giao trong lúc đơn **vẫn ở** `Partially Fulfilled` — không quay về `Packed` *(✅ Đã chốt 2026-11-13)*; đợt cuối bàn giao → `Shipped`; mọi đợt giao thành công → `Delivered`. Tình trạng từng đợt là **trạng thái hiển thị** do hệ thống tính (§5.5).
- **Dời cửa sổ giao** *(BR-28)* — Sale dời cửa sổ giao của một đợt **chưa có thùng nào bàn giao**, khi hai bên đồng ý (khách xin dời, khách đồng ý nhận sớm, hoặc bên bán giao trễ):
  - nhập cửa sổ mới (không ở quá khứ; vẫn giữ thứ tự với các đợt khác — cần thì dời cả các đợt sau);
  - chọn **mã lý do**: `CUSTOMER_REQUEST` (khách xin dời / đồng ý nhận sớm) hoặc `SELLER_DELAY` (bên bán chậm, ví dụ sản xuất trễ); ghi chú bắt buộc;
  - đính **bằng chứng khách đồng ý**: file (email, văn bản xác nhận) hoặc tin nhắn trong [chat](../16-sales-chat/README.md);
  - không đổi SKU, số thùng, số đợt (cần phụ lục — phạm vi sau);
  - hệ thống ghi **lịch sử** (cửa sổ cũ / mới, lý do, bằng chứng, người, thời điểm), cập nhật **lịch giao hiệu lực** hiện cho khách; bản hợp đồng đã ký giữ nguyên ([14](../14-cart-and-order/README.md) BR-14). Đơn sản xuất còn `Draft` của đợt lấy lại ngày cần hàng mặc định; Đơn sản xuất đã gửi không tự đổi — Điều phối sản xuất báo đơn vị sản xuất nếu cần.

  > ⚠️ Giả định: phạt chậm giao (khi `SELLER_DELAY`) xử lý **ngoài hệ thống**; hệ thống chỉ lưu dấu vết qua mã lý do. Xem [open-questions D37](../../open-questions/README.md).

18. **Giao một phần** — áp cho phần **thiếu hàng trong một đợt giao** (giao trước phần có sẵn của đợt, phần còn lại của đợt đi sau); giao nhiều đợt theo lịch giao **không cần** bật quyết định này. Sale quyết định **cho phép giao một phần** theo từng đơn (mặc định tắt; bật / tắt, ghi chú ≤ 500 ký tự; mọi lần quyết định được ghi lại); kho chỉ làm theo *(Quyết định 19/10 và 21/10/2026)*. Mọi đợt giao đều **từ cùng kho xuất** của đơn — **không tách giao từ hai kho** (BR-22).
    - Có cho phép: các thùng có sẵn được kiểm, dán nhãn giao hàng và **bàn giao trước** trong lúc chờ phần thiếu từ Đơn sản xuất; đơn → `Partially Fulfilled` **ngay khi hoàn tất kiểm thùng một phần** ([08](../../warehouse/08-packing/README.md) §4.4), không đợi tới lúc bàn giao. Phần còn lại kiểm đủ: **chưa có thùng nào bàn giao** → `Packed`; đã bàn giao phần trước → đơn **vẫn `Partially Fulfilled`**; bàn giao hết → `Shipped` *(✅ Đã chốt 2026-11-13 — §4.5: đơn ở `Partially Fulfilled` suốt các phần / đợt giao sau)*.

      > ✅ Đã chốt 2026-11-12: theo 08 §4.4 — hoàn tất kiểm thùng một phần thì đơn chuyển `Partially Fulfilled` ngay lúc hoàn tất (trước đây §5.1 chỉ ghi `Partially Fulfilled` khi đã bàn giao một phần).
    - Không cho phép: không được để lại hàng khi bàn giao.
    - Quyết định **khoá** từ khi đơn `Shipped` trở đi, hoặc khi đã có hàng rời kho trên một chuyến xe.
    - Nhiều đơn đi chung một xe: xử lý ở lập kế hoạch chuyến xe ([09](../../warehouse/09-shipping/README.md)); mỗi thùng vẫn thuộc một đơn.

### 4.6. Theo dõi fulfillment & hoàn tất

19. **Theo dõi Fulfillment** — hợp nhất cập nhật: `Picking` → `Packed` → `Shipped` → `Delivered`. Còn đợt `BEFORE_DELIVERY` chưa thu đủ chỉ cảnh báo khi bàn giao, không chặn; xe chỉ được ký bàn giao khi đã có **mã vận đơn** ([09](../../warehouse/09-shipping/README.md)). Khi đơn `Shipped`, khách nhận thông báo **"đã bàn giao vận chuyển"** kèm tên hãng, mã vận đơn, biển số của từng xe chở hàng của đơn. Sau `Shipped`:
    - **mốc hành trình** (đã lấy hàng, đang giao) do **Quản lý kho** ghi **theo chuyến** khi hãng báo lại, kèm thời điểm, mỗi mốc một lần, **không đổi trạng thái đơn** *(Quyết định 02/12/2026 — bỏ webhook)*;
    - kết quả giao (`Delivered` / `Delivery Failed` / `Returned`) do **Quản lý kho** ghi khi hãng báo lại;
    - hãng báo sai → Quản lý kho **sửa tay** kết quả giao, bắt buộc lý do (BR-27).
20. **`Delivered`** — khi hãng báo giao thành công, Quản lý kho ghi tay *(Quyết định 02/12/2026)*. Đơn đã có shipment thì kết quả giao ghi **theo từng shipment** *(Quyết định 19/10/2026)*. Giao xong làm đợt `AFTER_DELIVERY` đến hạn — đợt gắn một đợt giao thì đến hạn khi **đợt giao đó** giao xong ([15](../15-payment/README.md) §4.1). Hãng hoàn hàng về (RTO) — Quản lý kho ghi nhận khi hãng báo; hàng nhập lại kho xuất qua [03](../../warehouse/03-receipt/README.md) bằng **phiếu nhập Hàng hoàn** vào `QUARANTINE` (BR-18). Đơn đi theo **lý do thất bại** *(✅ Chốt lại 2026-12-01 — D58)*: lỗi do hãng (`LOST`, `DAMAGED`) → đơn `Returned` như cũ (luật cũ dưới đây); **không do lỗi hãng** (mọi lý do trừ `LOST`, `DAMAGED` — kể cả `OTHER` và không có lý do) → ca giao thất bại chờ Sale quyết định, kho xác nhận phiếu hàng hoàn thì đơn **treo `DELIVERY_FAILED`** (§4.15).

    > *Luật cũ, nay chỉ còn cho lỗi do hãng* (✅ Đã chốt 2026-11-19, 2026-11-23): kho xác nhận phiếu nhập hàng hoàn là **kết thúc lần giao** — số lượng của chuyến đóng trên đơn, đợt chưa trả được giảm, tiền đã trả hoàn lại trừ phí khuôn / bản in, không phí huỷ, không thu phí vận chuyển của chuyến hỏng; đơn `Returned` → `Refunded` (một shipment trong đơn nhiều shipment: đơn giữ `Partially Fulfilled` → `Partially Refunded`); muốn gửi lại thì Sale tạo **đơn mới**.
21. **Tự hoàn tất** *(Quyết định 21/10/2026)* — mỗi đêm (00:30) hệ thống chuyển `Delivered` → `Completed` khi đủ bốn điều kiện:
    - hết **thời hạn đổi / trả** ghi trên hợp đồng (mặc định theo cấu hình, 7 ngày — BR-20) kể từ khi giao;
    - mọi đợt thanh toán của hợp đồng đã `Paid` (không còn tiền phải thu);
    - không có yêu cầu trả hàng đang mở.
    - **mọi lần giao thành công (shipment `Delivered`) đã có hoá đơn điện tử phát hành**, kể cả hoá đơn phần phí vận chuyển còn lại ([21](../21-e-invoice/README.md)) *(✅ Cập nhật 2026-11-14 — đồng bộ code backend, WF-05)*.

22. **Tự đóng** — `Completed`, `Refunded` hoặc `Partially Refunded` → `Closed` sau **30 ngày**.

### 4.7. Sửa đơn (Order amendment)

23. Yêu cầu từ khách / Sale: đổi số thùng, thêm / bớt dòng, đổi địa chỉ.
24. **Quy tắc theo trạng thái:**

    | Đơn đang ở | Cho phép sửa gì |
    |-----------|-----------------|
    | `Draft` | Sửa tự do ([14](../14-cart-and-order/README.md)) |
    | `Pending Contract` | Sale huỷ hợp đồng đã gửi → đơn về `Draft` để sửa, rồi lập hợp đồng thay thế |
    | `Pending Payment` → `Picking` | Đổi địa chỉ giao (khi chưa dán nhãn giao hàng) — *✅ Chốt lại 2026-11-29:* bằng **phụ lục đổi địa chỉ** (bước 25a); **đổi SKU của dòng** khi khách sửa thiết kế (bước 25); đổi dòng / số thùng / giá cần phụ lục hợp đồng — phạm vi sau (trừ **bỏ số thùng thiếu** của đợt đang xuất theo thẻ thiếu thùng — không cần phụ lục, §4.14, D45); hoặc huỷ (§4.8) |
    | `Packed` trở đi | Không sửa, không huỷ; xử lý sau giao qua trả hàng (§4.10) |

25. **Đổi SKU của dòng đã chốt** — khách tự tạo bản sửa của bản thiết kế đã duyệt trên app và bản sửa được Điều phối sản xuất duyệt *(✅ Chốt lại 2026-11-20; trước đây Quản lý kinh doanh)* ([12](../12-product-design/README.md)) — kể cả khi đang duyệt mẫu in mà cần sửa thiết kế — sinh SKU theo mẫu mới; Sale đổi SKU của dòng đơn sang SKU mới, **giữ số thùng, số cái / thùng và đơn giá / cái** (thành tiền không đổi). Chỉ cho phép khi SKU mới có **cùng số cái / thùng**, **Đơn sản xuất liên quan chưa `In Production`** (Đơn sản xuất `Draft` / `Sent` / `Accepted` / `Sample Pending` được Điều phối sản xuất huỷ và lập lại với SKU mới) và hàng của dòng chưa được lấy. Mỗi lần đổi ghi lịch sử.

    > ⚠️ Giả định: đổi SKU theo mẫu mới (cùng số thùng, cùng số cái / thùng, cùng giá) không cần phụ lục hợp đồng; hợp đồng đã ký giữ nguyên. SKU mới khác số cái / thùng làm đổi thành tiền → cần phụ lục (phạm vi sau). Xem [open-questions](../../open-questions/README.md).

    25a. **Đổi địa chỉ giao bằng phụ lục** *(✅ Chốt lại 2026-11-29 — thay "Sale đổi thẳng địa chỉ giao tới trước khi dán nhãn thùng đầu tiên, phí vận chuyển không tính lại")* — khách xin đổi địa chỉ sau khi hợp đồng `Signed`:
    - Sale lập **phụ lục đổi địa chỉ giao**: **địa chỉ mới** (từ sổ địa chỉ của khách — [18](../18-customer-information/README.md)), **phụ phí vận chuyển** do Sale nhập theo thoả thuận (VND ≥ 0, có thể bằng 0, **chưa gồm thuế GTGT** — *chốt lại 2026-11-29*), ghi chú; đính **bằng chứng khách đồng ý** — file (email, văn bản xác nhận) hoặc tin nhắn trong [chat](../16-sales-chat/README.md), như khi dời cửa sổ giao (BR-28).
    - Thiếu bằng chứng thì phụ lục không có hiệu lực, **địa chỉ không đổi**. Có bằng chứng thì địa chỉ giao của đơn đổi cho **mọi đợt chưa bàn giao** (một đơn một địa chỉ — [14](../14-cart-and-order/README.md) BR-23).
    - Phụ phí > 0 → hệ thống mở **khoản thu riêng** ([15](../15-payment/README.md) §4.9, BR-24); **hợp đồng đã ký không sửa**, dòng phí vận chuyển và các đợt thanh toán giữ nguyên; phụ lục lưu kèm hợp đồng; khách thấy địa chỉ mới trên trang đơn (§5.2).
    - *(✅ Chốt lại 2026-11-29 — thay "thuế và hoá đơn như khoản phí huỷ")* Phụ phí **chịu thuế GTGT như dòng phí vận chuyển**: thuế suất nhóm `STANDARD` có hiệu lực ngày phụ lục có hiệu lực, tiền thuế làm tròn tới đồng; khoản thu = phụ phí + thuế; phụ lục ghi phụ phí (chưa thuế), thuế suất, tiền thuế và tổng. Phụ phí được xuất **hoá đơn GTGT** trên **hoá đơn gốc đầu tiên** của đơn ([21](../21-e-invoice/README.md) BR-15) — phụ lục chỉ lập được trước khi thùng đầu tiên dán nhãn, nên khi đó đơn chưa có hoá đơn nào.
    - Chỉ làm được **trước khi thùng đầu tiên dán nhãn giao hàng** ([08](../../warehouse/08-packing/README.md) BR-04). Đơn trước `Signed` (`Draft`, `Pending Contract`) vẫn sửa địa chỉ theo [14](../14-cart-and-order/README.md) (sửa đơn / hợp đồng thay thế).
    - Người làm khác người phụ trách / người thay thì ghi "làm hộ" và báo người phụ trách (BR-32). Mỗi phụ lục ghi lịch sử: địa chỉ cũ / mới, phụ phí, bằng chứng, người, thời điểm (BR-34).
26. Sửa có ảnh hưởng tiền → tạo khoản thu thêm / hoàn tiền tương ứng ([15](../15-payment/README.md)).

    **Đổi địa chỉ giao** chọn một địa chỉ **có sẵn trong sổ địa chỉ** của khách — bước này không gõ địa chỉ mới nên không có ô gợi ý địa chỉ; đơn nhận địa chỉ cùng toạ độ của mục đã chọn, nếu mục đó có (BR-39). Địa chỉ chưa có trong sổ thì thêm vào sổ địa chỉ trước ([18](../18-customer-information/README.md) §4.2 bước 8, BR-29).

### 4.8. Huỷ đơn (Cancellation)

27. **Trước khi ký hợp đồng** (`Draft`, `Pending Contract`) — Sale huỷ đơn (kèm mã lý do); hợp đồng chưa ký bị huỷ theo.
28. **Khách gửi yêu cầu huỷ** — từ `Pending Contract` tới **trước khi thùng đầu tiên của đơn được dán nhãn giao hàng** ([08](../../warehouse/08-packing/README.md) BR-04), khách gửi **yêu cầu huỷ** trên cổng hoặc qua chat:
    - Mỗi đơn chỉ có **một yêu cầu đang chờ**.
    - Hệ thống báo **Sale phụ trách khách (quy tắc chung)** ([00 §6](../../00-system-overview/README.md)).
    - Sale:
      - **Duyệt** → huỷ đơn ngay, kèm phí nếu có (bước 30);
      - **Từ chối**, bắt buộc ghi lý do.
    - Đơn tiến tới mức không huỷ được nữa (đã có thùng dán nhãn giao hàng, hoặc đã huỷ) trong lúc yêu cầu còn chờ → yêu cầu tự **hết hiệu lực** (`Expired`), kèm ghi chú hướng khách sang trả hàng.

    > ✅ Đã chốt 2026-11-05: khách **không tự huỷ ngay** trên cổng (đơn do Sale chốt và gắn hợp đồng); mọi huỷ từ phía khách đi qua yêu cầu huỷ. Xem [open-questions](../../open-questions/README.md).
29. **Mã lý do huỷ** (BR-13) — khách chỉ chọn 3 lý do đầu *(Quyết định 21/10/2026)*:

    | Mã | Nghĩa | Khách được chọn |
    |----|-------|-----------------|
    | `CUSTOMER_REQUEST` | Khách yêu cầu | ✓ (mặc định) |
    | `DUPLICATE_ORDER` | Đặt trùng | ✓ |
    | `OTHER` | Lý do khác — **bắt buộc ghi chú** | ✓ |
    | `PAYMENT_NOT_RECEIVED` | Không nhận được tiền theo hợp đồng | |
    | `OUT_OF_STOCK` | Không đủ hàng | |
    | `SUSPECTED_FRAUD` | Nghi gian lận | |
    | `CREDIT_REJECTED` | Kế toán từ chối tín dụng | |
    | `PRODUCTION_ISSUE` | Đơn vị sản xuất không đáp ứng được | |

30. **Nhân viên huỷ & phí huỷ** — Sale huỷ đơn (kèm mã lý do) hoặc duyệt yêu cầu huỷ.

    **Chưa có Đơn sản xuất nào của đơn tới `In Production`:** **hoàn toàn bộ**, không được tính phí (BR-11); Đơn sản xuất `Draft` / `Sent` / `Accepted` / `Sample Pending` bị huỷ.

    > ✅ Đã chốt 2026-11-05: huỷ đơn trước khi có Đơn sản xuất tới `In Production` thì hoàn toàn bộ, **kể cả dòng phí khuôn / bản in** ([14](../14-cart-and-order/README.md)) dù mẫu in thử đã làm; giữ lại phí khuôn khi huỷ là phạm vi sau. Xem [open-questions](../../open-questions/README.md).

    **Đơn vị sản xuất đã in hàng loạt** (Đơn sản xuất `In Production` trở đi): chỉ nhân viên huỷ, được tính phí.
    - Phí theo **% số tiền đã thu**, hoặc theo **số tiền thoả thuận** (số nguyên dương, ≤ tổng đơn, kèm lý do ≤ 500 ký tự và chi tiết ≤ 2.000 ký tự).
    - *(✅ 2026-11-28, D46 · D50)* **Bên chịu phí** — mọi lần huỷ đơn **có phí** (Sale huỷ, duyệt yêu cầu huỷ ~~, hay huỷ theo **thẻ thiếu thùng** — §4.14~~ — *✅ 2026-11-29: thẻ không còn hướng huỷ; khách thiếu thùng muốn huỷ thì gửi yêu cầu huỷ như thường*) và phí khi **đóng phần còn lại** (bước 33) đều có trường **Bên chịu phí**, **do Sale chọn** (ý chủ dự án: *"cho nó chọn bên nào chịu phí, bên sales chọn"*): **Khách** (như dưới đây) hoặc **Công ty** (khách không bị tính phí: tiền đã thu hoàn như không phí, không có khoản phí huỷ, không vào công nợ phải thu; số phí kèm lý do, chi tiết ghi nhận là chi phí của công ty — [15](../15-payment/README.md) §4.6 bước 18). Trường **bắt buộc, không chọn sẵn** mỗi khi nhập phí. Kế toán thấy nhãn **"Phí do công ty chịu"** ở phần tiền của đơn và **lọc được danh sách đơn** theo trường này.
    - Tiền đã thu **trả phí trước**. Phần thừa thành **số tiền phải hoàn** (Kế toán chuyển ngoài hệ thống rồi ghi nhận đã hoàn — [15](../15-payment/README.md) §4.5). Phần phí còn thiếu thành **khoản phí huỷ** ([15](../15-payment/README.md) §4.6).
    - Đơn sản xuất `In Production` không huỷ được trong hệ thống: Điều phối sản xuất báo đơn vị sản xuất dừng qua kênh kết nối; hàng đã làm nếu giao về vẫn nhập kho theo Đơn sản xuất (BR-07); không giao gì thì Điều phối sản xuất đóng Đơn sản xuất (`Closed`).
31. **Mốc khoá huỷ** *(Quyết định 21/10/2026: đơn `Packed` không huỷ được; 2026-11-04: mốc dời về thùng đầu tiên dán nhãn)* — Khi **một thùng của đơn đã được kiểm và dán nhãn giao hàng** (hoặc đã bàn giao), đơn **không huỷ được nữa**; mọi thay đổi đi qua **trả hàng** (§4.10).
32. **Dừng tác vụ kho khi huỷ** — huỷ pick task, put-back nguyên thùng đã lấy (kể cả thùng ở khu `STAGING`), huỷ nhãn giao hàng / gỡ thùng khỏi kế hoạch xếp hàng, huỷ Đơn sản xuất chưa in hàng loạt, nhả giữ hàng ([20](../../warehouse/20-inventory-control/README.md)).
33. **Đóng phần còn lại** — Đơn `Partially Fulfilled` mà phần còn lại sẽ không giao nữa → Sale **đóng phần còn lại** (kèm mã lý do nội bộ; đơn đang treo thì phải gỡ treo trước; đóng được cả khi phần đã kiểm thùng & dán nhãn **chưa bàn giao** — phần đó không bị đóng, vẫn được xếp xe và bàn giao như thường; chỉ đóng các thùng chưa kiểm thùng — *✅ Đã chốt 2026-11-13*):
    - Mọi thùng chưa giao **và chưa kiểm thùng** bị đóng (thùng đã kiểm & dán nhãn vẫn giao); đơn đi theo trạng thái các chuyến đã giao, không chuyển thẳng `Completed` *(Quyết định 21/10/2026)*.
    - Đơn sản xuất liên quan: chưa in hàng loạt → huỷ; `In Production` / `Partially Received` → đóng (`Closed`).
    - Phí chỉ tính khi phần bị đóng có hàng đơn vị sản xuất đã làm, ≤ giá trị các thùng bị đóng (số thùng × số cái / thùng × đơn giá / cái), kèm lý do và chi tiết. Có phí thì Sale chọn **Bên chịu phí** (Khách / Công ty) như bước 30 *(✅ 2026-11-28, D50)*.
    - Số phải thu của các đợt được giảm tương ứng; tiền thừa trả phí trước, phần còn lại hoàn; thiếu thì thành khoản phí huỷ ([15](../15-payment/README.md) §4.6).

### 4.9. Treo đơn (On Hold)

34. **Lý do treo:**

    | Lý do | Ai đặt | Ai gỡ |
    |-------|--------|-------|
    | `CREDIT` — tín dụng (vượt hạn mức / quá hạn) | Hệ thống, lúc hợp đồng `Signed` | Kế toán duyệt / từ chối ([15](../15-payment/README.md) §4.3) |
    | `PAYMENT` — thiếu đợt `ON_SIGNING` sau khi huỷ phiếu thu | Kế toán (khi huỷ phiếu thu) hoặc Sale | Sale, **chỉ khi tiền đã đủ lại** |
    | `ADDRESS`, `INVENTORY`, `CUSTOMER`, `FRAUD`, `OTHER` (bắt buộc ghi chú) | Sale | Sale |
    | `DELIVERY_FAILED` — hàng hoàn không do lỗi hãng, chờ Sale quyết định *(✅ 2026-12-01)* | Hệ thống, khi kho **xác nhận phiếu nhập hàng hoàn** của shipment hoàn về không do lỗi hãng (§4.15 bước 63); treo khác đang có — hoặc phát sinh trong lúc treo — **bị tạm dừng**, không bị gỡ (*chốt lại 2026-12-01 theo backend — thay "bị thay"*). Trước đó, từ lúc hãng báo hoàn hàng, đợt sau đã không release được | Hệ thống, khi Sale **ghi quyết định** cho **ca đang mở cuối cùng** của đơn (§4.15 bước 64–65); **không gỡ tay**. Quyết giao lại → các treo bị tạm dừng **khôi phục lần lượt từng cái** (đơn treo lại theo treo mới nhất; gỡ treo đó thì treo kế tiếp khôi phục); chấm dứt → mọi treo bị tạm dừng **được gỡ** cùng ca, ghi người là Sale quyết định |

35. Sale treo tay được đơn ở `Confirmed`, `Awaiting Stock`, `Ready to Fulfill`, `Picking`, `Partially Fulfilled`, `Packed`. Đơn đang treo thì không treo thêm lần nữa.
36. **Gỡ treo** (bắt buộc ghi chú) → đơn **quay về trạng thái trước khi treo**, rồi cập nhật theo các chuyến hàng đã có *(Quyết định 19/10/2026)*. Khách chỉ thấy lý do công khai ("đang được xem xét"), không thấy mã lý do nội bộ hay ghi chú.

### 4.10. Đổi / Trả hàng & Hoàn tiền (Returns & Refunds)

37. Khách tạo **yêu cầu trả hàng** (trong thời hạn khiếu nại / đổi trả ghi trên hợp đồng — BR-20) qua cổng khách hàng / chat, nêu lý do → đơn `Return Requested`; hệ thống báo **Sale phụ trách khách (quy tắc chung)** *(✅ 2026-11-28)*.
38. Sale duyệt → phát hành **RMA**; hướng dẫn khách gửi hàng về **kho xuất của đơn** (hoặc hẹn lấy). Từ chối → đơn quay về `Delivered`.
39. Kho **nhận hàng trả** qua [03 Receipt](../../warehouse/03-receipt/README.md) bằng **phiếu nhập loại Hàng hoàn**: phiếu tham chiếu yêu cầu trả của đơn; quét LPN từng thùng (chỉ nhận thùng thuộc đơn đó); nhập thẳng vào khu `QUARANTINE`. **Quản lý kho** quyết định ([20](../../warehouse/20-inventory-control/README.md)):
    - **gỡ cách ly**, đưa lại tồn khả dụng (cất về bin qua [05](../../warehouse/05-putaway/README.md)) — hàng này là SKU riêng, chỉ dùng cho đơn sau của chính khách;
    - hoặc **ghi giảm** bằng điều chỉnh tồn có duyệt; lỗi sản xuất thì đổi trả với đơn vị sản xuất (ngoài hệ thống).
40. **Hoàn tiền** ([15](../15-payment/README.md) §4.5) toàn phần / một phần: hệ thống tính số tiền phải hoàn, Kế toán chuyển khoản ngoài hệ thống rồi **ghi nhận đã hoàn**; hoàn đủ → đơn `Returned` → `Refunded` / `Partially Refunded`. Thùng bị trả đã có hoá đơn → hệ thống tạo nháp **hoá đơn điều chỉnh giảm** trên hoá đơn của shipment chứa các thùng đó, Kế toán phát hành ([21](../21-e-invoice/README.md) §4.4 — ⚠️ giả định, [open-questions G13](../../open-questions/README.md)).
41. **Đổi hàng (exchange):** = trả + Sale tạo báo giá / đơn mới (hoặc bù trừ giá trị), tuỳ thoả thuận.
> ✅ Đã chốt 2026-10-06: ly và bao bì in theo thiết kế **chỉ đổi / trả khi lỗi sản xuất**, không đổi / trả vì đổi ý.

### 4.11. Dashboard bán hàng

42. **Ai xem** — Quản lý kinh doanh (Sales Manager), Kế toán, System Admin, Quản lý kho; phạm vi **toàn hệ thống**. Sale **không** xem dashboard. *(✅ 2026-11-28)* Danh sách khách, báo giá, đơn và chat có bộ lọc **"Khách của tôi"** theo Sale phụ trách khách ([18](../18-customer-information/README.md) BR-21); **báo cáo doanh số và số khách theo Sale** (theo Sale phụ trách lúc lập — [14](../14-cart-and-order/README.md) BR-26) chưa làm, để sau. *(✅ 2026-11-29)* Nhân viên Sale, Quản lý kinh doanh, Kế toán mở back office vào trang **"Việc của bạn"** của vai trò mình ([00 §2.6](../../00-system-overview/README.md)); dashboard này là phần báo cáo, không phải trang đầu của ba vai trò đó.
43. **Kỳ báo cáo** — tính theo **lịch Việt Nam** (Asia/Ho_Chi_Minh); mặc định **30 ngày** tính đến hôm nay, tối đa **366 ngày**.
44. **Chỉ số:**

    | Chỉ số | Cách tính |
    |--------|-----------|
    | **Đơn & doanh số (đơn đã ký) theo ngày** | Mỗi ngày (kể cả ngày không có đơn): số đơn, doanh số. **Doanh số (đơn đã ký) = tổng chưa thuế của các đơn đã ký hợp đồng − đơn đã huỷ** (dòng hàng + dòng phí, không gồm tiền thuế VAT — [14](../14-cart-and-order/README.md) BR-09, BR-21), ghi vào **ngày ký hợp đồng**; đơn bị huỷ sau đó được trừ ở chính ngày ký. Đơn treo (kể cả treo tín dụng khi ký) vẫn tính; đơn chưa ký hợp đồng (`Draft`, `Pending Contract`) không tính |
    | **Tổng kỳ** | Số đơn, doanh số, **giá trị đơn trung bình**, so sánh % với kỳ liền trước cùng độ dài |
    | **SKU bán chạy** | Xếp theo doanh số (thành tiền dòng, chưa thuế) rồi số thùng; mặc định 10, tối đa 100 |
    | **Đơn theo trạng thái** | Số đơn hiện tại ở từng trạng thái (§5.1), không theo kỳ |

    > ✅ Đã chốt 2026-11-15 ([open-questions D33](../../open-questions/README.md)): chỉ số trên dashboard là **doanh số (đơn đã ký)**, không gọi là doanh thu — một đơn được tính từ khi **hợp đồng được ký**, **trước thuế**, gồm dòng phí khuôn / bản in và vận chuyển; SKU bán chạy xếp theo thành tiền dòng chưa thuế. **Doanh thu** (theo hoá đơn đã phát hành cho từng lần giao) xem ở **sổ hoá đơn** của Kế toán ([21](../21-e-invoice/README.md)), không ở dashboard này.

45. Chỉ tính đơn **VND**; chỉ nhóm **theo ngày** (theo tuần / tháng, khách hàng mua nhiều nhất, xuất file: phạm vi sau — [open-questions D18](../../open-questions/README.md)).
46. Người có quyền xuất báo cáo có thể yêu cầu **tính lại** số liệu tổng hợp.

Báo cáo khác: bảng sức chứa kho ([06](../../warehouse/06-warehouse-map-slotting/README.md)), **báo cáo công nợ theo khách & tuổi nợ** ([15](../15-payment/README.md) §4.7), **báo cáo xuất – nhập – tồn** ([20](../../warehouse/20-inventory-control/README.md) §4.10), sổ hoá đơn ([21](../21-e-invoice/README.md)), danh sách Đơn sản xuất theo trạng thái (§5.3), **lịch sản xuất** (§4.12).

### 4.12. Lịch sản xuất & cảnh báo trễ

*(✅ Đã chốt 2026-11-07 — góp ý hội đồng.)* Sản xuất nằm ngoài hệ thống, nên lịch sản xuất là **màn hình theo dõi** các Đơn sản xuất, không lập kế hoạch năng lực của xưởng.

47. **Lịch sản xuất** — danh sách / dòng thời gian mọi Đơn sản xuất **đang mở** (`Draft` → `Partially Received`), xếp theo **ngày cần hàng**: đơn vị sản xuất, đơn bán và **đợt giao** (cửa sổ giao), khách, kho nhận, số thùng, trạng thái, **ngày hoàn thành dự kiến**, cờ trễ. Lọc theo đơn vị sản xuất, kho nhận, khoảng ngày, chỉ hiện dòng có cảnh báo. Kèm danh sách **đợt giao còn thiếu mà chưa có Đơn sản xuất đủ** — nơi Điều phối sản xuất bắt đầu lập Đơn sản xuất (§4.3 bước 6). Ai xem: Điều phối sản xuất, Sales Manager; Quản lý kho chỉ thấy kho mình. *(✅ Chốt lại 2026-11-29)* Sale không dùng màn này mà xem màn **"Tiến độ đơn của khách"** (bước 47a).

    47a. **Tiến độ đơn của khách** *(✅ Đã chốt 2026-11-29)* — màn **chỉ đọc** dành cho Sale, cùng dữ liệu với lịch sản xuất nhưng bày theo việc chăm sóc khách (BR-36):
    - mặc định **khách của tôi** — khách mình **đang** phụ trách hoặc đang lo thay hôm nay, không theo Sale phụ trách lúc lập chứng từ; các nhóm **Đang chờ hàng**, **Chờ khách duyệt mẫu**, **Có nguy cơ trễ**;
    - mỗi dòng: khách, đơn bán, đợt giao, SKU, số thùng cần / đã nhận, ngày cần hàng, ngày hoàn thành dự kiến, vòng mẫu (ảnh mẫu, ghi chú khách, số vòng miễn phí, cảnh báo vượt số vòng), cảnh báo trễ;
    - **không hiện**: **tên đơn vị sản xuất**, giá và ghi chú nội bộ của xưởng, chọn đơn vị sản xuất, kênh / email gửi xưởng, phiếu gửi nội bộ, bảng sức chứa kho — các thông tin của xưởng chỉ cho người có quyền xem việc gửi Đơn sản xuất (Điều phối sản xuất, Quản lý kho…); **không có** thao tác lập / gửi / huỷ / cập nhật tiến độ Đơn sản xuất — đó là việc của Điều phối sản xuất;
    - thao tác duy nhất của Sale: **mở chat** đúng khách để gửi thẻ duyệt mẫu / báo trễ, **mở đơn** để thoả thuận dời cửa sổ giao (§4.5). Sale không duyệt mẫu thay khách ([16](../16-sales-chat/README.md) BR-10).
48. **Cảnh báo trễ** — hệ thống tính lại khi dữ liệu liên quan đổi (lập / gửi / nhận Đơn sản xuất, ghi ngày hoàn thành dự kiến, dời cửa sổ giao, bàn giao) và **quét mỗi đêm**:

    | Mã | Khi nào | Báo cho |
    |----|---------|---------|
    | `AT_RISK` — nguy cơ trễ | Đơn sản xuất `Accepted` trở đi có **ngày hoàn thành dự kiến muộn hơn ngày cần hàng** | Điều phối sản xuất, Sale phụ trách khách (quy tắc chung), Sales Manager |
    | `PRODUCTION_LATE` — sản xuất trễ | Đã qua **ngày cần hàng** mà Đơn sản xuất chưa `Received` (còn `Sent` → `Partially Received`) | Điều phối sản xuất, Sale phụ trách khách (quy tắc chung), Sales Manager |
    | `PO_NEEDED` — cần lập Đơn sản xuất | Đợt giao còn thiếu thùng chưa được Đơn sản xuất đang mở nào phủ, và số ngày tới **ngày bắt đầu cửa sổ giao** ≤ **thời gian sản xuất chuẩn** (⚠️ mặc định 14 ngày — B44) | Điều phối sản xuất, Sale phụ trách khách (quy tắc chung), Sales Manager |
    | `DELIVERY_LATE` — đợt giao trễ | Đã qua **ngày kết thúc cửa sổ giao** mà đợt chưa bàn giao hết | Sale phụ trách khách (quy tắc chung), Sales Manager, Quản lý kho của kho xuất |

49. Cảnh báo hiện trong **hộp thông báo**, trên **lịch sản xuất**, màn **Tiến độ đơn của khách** của Sale (bước 47a) và **trang đơn** (nội bộ); **không chặn** thao tác nào. Cảnh báo **tự đóng** khi điều kiện không còn (Đơn sản xuất đã nhận đủ, ngày dự kiến được cập nhật sớm hơn, Đơn sản xuất đã lập, cửa sổ giao được dời, đợt đã bàn giao).
50. **Xử lý** — Điều phối sản xuất liên hệ đơn vị sản xuất, cập nhật ngày hoàn thành dự kiến, lập Đơn sản xuất khi có `PO_NEEDED`; Sale báo khách qua chat và — nếu khách đồng ý — **dời cửa sổ giao** (§4.5, mã `SELLER_DELAY` khi do bên bán). Khách không thấy cảnh báo nội bộ; khách thấy lịch giao hiệu lực và tình trạng từng đợt (§5.2).

### 4.13. Đơn sản xuất bù (hàng lỗi sau nhập kho)

*(✅ Đã chốt 2026-11-07.)* Thùng nhập theo Đơn sản xuất mà phát hiện lỗi sau khi nhận (khi cất, lấy, kiểm thùng, kiểm kê) được cách ly và ghi giảm ở [20](../../warehouse/20-inventory-control/README.md) §4.8. Phần đơn bán bị thiếu vì thùng lỗi được sản xuất lại bằng **Đơn sản xuất bù** — một Đơn sản xuất loại **bù**, đi cùng vòng đời §5.3.

51. **Báo hàng lỗi** — Quản lý kho cách ly thùng lỗi rồi ghi giảm bằng điều chỉnh `DAMAGED` có duyệt ([20](../../warehouse/20-inventory-control/README.md) §4.3, §4.8). Thùng đang giữ cho đơn phải được nhả trước khi cách ly, nên đợt giao của đơn quay lại thiếu (§5.5). Khi điều chỉnh được duyệt, hệ thống **báo Điều phối sản xuất**: thùng, SKU, lô (= mã Đơn sản xuất gốc), đơn bán đang thiếu (nếu có).

    > ⚠️ Giả định: hệ thống tự gửi thông báo (`WARN`) cho Điều phối sản xuất khi một điều chỉnh `DAMAGED` của thùng có lô là một Đơn sản xuất được duyệt; Quản lý kho không phải nhập thêm gì. Xem [open-questions B45](../../open-questions/README.md).
52. **Lập Đơn sản xuất bù** (`Draft`) — Điều phối sản xuất lập từ Đơn sản xuất gốc; hệ thống điền sẵn đơn bán, đơn vị sản xuất, kho nhận (= kho xuất), SKU và file in của snapshot:
    - đầu đơn ghi **loại = bù**, bắt buộc tham chiếu **Đơn sản xuất gốc** và **phiếu điều chỉnh ghi giảm**;
    - **đợt giao** = đợt sớm nhất còn thiếu của đơn bán; **số thùng** ≤ số thùng đã ghi giảm và ≤ phần thiếu của đợt đó; ngày cần hàng mặc định như bước 6;
    - cờ duyệt mẫu in **mặc định tắt** (SKU đã sản xuất), Điều phối sản xuất vẫn bật được;
    - cảnh báo sức chứa như Đơn sản xuất thường (BR-25).

    > ✅ Chốt lại 2026-11-19: Đơn sản xuất **không ghi tiền** (bỏ đơn giá gia công, kể cả giả định "đơn giá bù mặc định 0"); chi phí và đổi trả với đơn vị sản xuất thoả thuận ngoài hệ thống. Xem [open-questions B45](../../open-questions/README.md).
53. **Gửi, nhập kho** — như Đơn sản xuất thường (bước 7–13): Điều phối sản xuất gửi, không qua duyệt *(✅ Chốt lại 2026-11-20, BR-23)*, hệ thống gửi qua kênh kết nối; hàng về nhập theo Đơn sản xuất bù (lô = mã Đơn sản xuất bù) và giữ cho đơn bán liên quan. Truy xuất lô hiện liên kết tới Đơn sản xuất gốc ([20](../../warehouse/20-inventory-control/README.md) §4.7).
54. **Không lập bù** khi thùng lỗi là **hàng dư** (không đơn nào đang cần) hoặc đơn bán đã huỷ / đóng phần còn lại — chỉ ghi giảm. Lịch giao bị ảnh hưởng thì Sale báo khách và dời cửa sổ giao nếu khách đồng ý (§4.5, mã `SELLER_DELAY`).

### 4.14. Thiếu thùng sau khi release — khách chọn hướng trên thẻ chat

*(✅ Đã chốt 2026-11-28.)* Áp dụng khi đơn đang **treo `INVENTORY`** vì một số thùng của **đợt giao đang xuất** không còn — báo thiếu khi lấy hàng, thùng bị loại ở trạm kiểm thùng, kiểm kê thấy thiếu thùng đang giữ cho đơn, shipment `Ready to Dispatch` bị huỷ ([07](../../warehouse/07-picking/README.md) §4.4, [08](../../warehouse/08-packing/README.md) §4.2 bước 4, [09](../../warehouse/09-shipping/README.md) §5.1) — và **Quản lý kho không phân bổ lại được** đủ số thùng thiếu từ kho xuất ([07](../../warehouse/07-picking/README.md) §4.4 bước 11). Thùng của cùng SKU ở kho khác không dùng được và không chuyển kho (BR-22), nên **không có hướng "lấy từ kho khác"**.

> ✅ Đã chốt 2026-11-28 (D49): thẻ **chỉ** dùng cho thiếu thùng **sau khi release** như trên. Thiếu hàng lúc đơn vừa `Confirmed` (§4.2 bước 5) vẫn đi Đơn sản xuất như cũ, và Đơn sản xuất bị **đóng thiếu** (§4.4 bước 16) vẫn do Điều phối sản xuất / Sale xử lý như cũ, không qua thẻ. Khi Sale thực hiện hướng khách chọn, **dòng lấy hàng `Short` bị huỷ** và **khoản giữ trên thùng thiếu được nhả**; thùng đó vẫn bị chặn tới khi chênh lệch kiểm kê được duyệt ([07](../../warehouse/07-picking/README.md) §4.4 bước 10, BR-09). Xem [open-questions D49](../../open-questions/README.md).

> ✅ Chốt lại 2026-11-29 (thay "bốn hướng" của 2026-11-28 — D46): thẻ chỉ còn **ba hướng** — **chờ sản xuất phần thiếu**, **giảm số thùng**, **giao một phần rồi đóng phần còn lại**. **Bỏ hướng "Huỷ đơn"** khỏi thẻ. Khách vẫn muốn huỷ thì gửi **yêu cầu huỷ** theo luồng thường (§4.8 — khách yêu cầu, Sale duyệt), hoặc Sale huỷ theo §4.8 bước 30 với căn cứ khách đồng ý; luồng huỷ và trường **Bên chịu phí** của mọi lần huỷ có phí **giữ nguyên** (D50). Xem [open-questions D46](../../open-questions/README.md).

55. **Gửi thẻ** — Sale đang được giao hội thoại của khách (người phụ trách / người thay — [16](../16-sales-chat/README.md) BR-12) bấm **"Gửi thẻ thiếu thùng"** trên trang đơn hoặc trong hội thoại. Hệ thống **lập thẻ từ dữ liệu đơn** — Sale không gõ số liệu ([16](../16-sales-chat/README.md) BR-15) — và gửi vào hội thoại của khách gắn ngữ cảnh đơn:

    | Phần | Nội dung |
    |------|----------|
    | **Đầu thẻ** | Tiêu đề **"Đơn thiếu N thùng"** (N = tổng số thùng thiếu của đợt); mã đơn; **đợt giao** (số đợt, cửa sổ giao hiệu lực) |
    | **Dòng thiếu** | Mỗi SKU thiếu: SKU riêng của khách (mã, tên), số thùng của đợt, số thùng đã có cho đợt, **số thùng thiếu**, số cái / thùng |
    | **Các hướng** | Mỗi hướng một nút, kèm **hệ quả tiền và ngày giao** (bước 56); hướng không làm được lúc gửi thì không hiện |
    | **Lời nhắn của Sale** | Tuỳ chọn, ≤ 500 ký tự; khách thấy |

    Thẻ **không** hiện: mã lý do treo, lý do báo thiếu, mã LPN, vị trí, phiếu kiểm kê, ghi chú nội bộ (§4.9 bước 36; [16](../16-sales-chat/README.md) BR-07).
56. **~~Bốn~~ Ba hướng & hệ quả cho khách** *(✅ Chốt lại 2026-11-29)* — số tiền trên thẻ do hệ thống tính lúc gửi, theo đúng quy tắc tiền của thao tác tương ứng ([15](../15-payment/README.md) §4.6):

    | Hướng | Nghĩa | Tiền | Ngày giao | Hiện khi |
    |-------|-------|------|-----------|----------|
    | **Chờ sản xuất phần thiếu** | Điều phối sản xuất lập Đơn sản xuất cho số thùng thiếu của đợt, kho nhận = kho xuất (§4.3); đợt giao chờ đủ hàng rồi giao | Không đổi | Thẻ ghi **ngày giao dự kiến**: ngày hoàn thành dự kiến của Đơn sản xuất đang mở phủ phần thiếu của đợt (nếu có); không có thì ngày gửi thẻ + **thời gian sản xuất chuẩn** (của đơn vị sản xuất đã làm cho đơn — dài nhất; chưa có thì mặc định cấu hình — như `PO_NEEDED`, §4.12, B44). Ngày đó sau cửa sổ giao hiện tại → chọn hướng này là **bằng chứng khách đồng ý dời cửa sổ giao** tới ngày đó (BR-28, bước 58) | Luôn hiện |
    | **Giảm số thùng** | Bỏ đúng **số thùng thiếu** của các dòng thiếu trong **đợt đang xuất**; phần còn lại của đợt và các đợt sau giữ nguyên; **không cần phụ lục hợp đồng** | **Số phải thu giảm** theo giá trị số thùng bỏ (số thùng × số cái / thùng × đơn giá / cái, kèm thuế VAT — [15](../15-payment/README.md) §4.6 bước 19); không phí | Đợt giao đi trong cửa sổ hiện tại với số thùng còn lại | **Luôn hiện** (✅ 2026-11-28, D51 — tên nút "Giảm số thùng"; khách tự chọn) |
    | **Giao một phần rồi đóng phần còn lại** | Giao trước các thùng đã có của đợt (§4.5 bước 18), rồi **đóng phần còn lại của đơn** (§4.8 bước 33) | Giảm theo giá trị các thùng bị đóng; phí chỉ khi phần bị đóng có hàng đơn vị sản xuất đã làm (§4.8 bước 33) | Phần có sẵn đi trong cửa sổ hiện tại. **Mọi đợt sau chưa giao cũng bị đóng** (§5.5) — thẻ ghi rõ khi đơn còn đợt sau | Quyết định giao một phần chưa bị khoá (BR-15) |

    > ✅ Đã chốt 2026-11-28 (D45): **"giảm số thùng"** chỉ bỏ đúng **số thùng thiếu của đợt đang xuất**, **không cần phụ lục hợp đồng** (như đổi SKU — §4.7 bước 25; hợp đồng đã ký giữ nguyên), **số phải thu giảm** như bước 19 của [15](../15-payment/README.md) §4.6 cho riêng số thùng bỏ. Hướng này **luôn bật** (không có cấu hình tắt). Xem [open-questions D45](../../open-questions/README.md).

    > ✅ Đã chốt 2026-11-28 (D51): hướng **"Giảm số thùng"** **luôn hiện** trên thẻ và khách tự chọn — kể cả khi đợt không còn thùng nào đã có hoặc đã có Đơn sản xuất đang mở phủ phần thiếu. ✅ Đã chốt 2026-11-28 (D52): chọn mà **đợt thành rỗng** (không còn thùng nào đã có) thì **đóng đợt đó** như "đóng phần còn lại" riêng cho đợt — giảm số phải thu tương ứng, các đợt khác giữ nguyên; là đợt cuối và không còn gì phải giao thì đơn kết thúc theo luật đóng phần còn lại (bước 33); Đơn sản xuất đang mở cho phần đó bị huỷ theo luật hiện tại. Xem [open-questions D52](../../open-questions/README.md).

    > ✅ Đã chốt 2026-11-28 (D46) *(✅ Chốt lại 2026-11-29: hướng huỷ đơn đã bỏ khỏi thẻ; phần "Bên chịu phí" dưới đây giữ nguyên, áp cho mọi lần huỷ có phí — D50)*: khách chọn **huỷ đơn** vì bên bán thiếu hàng thì **giữ quy tắc phí hiện hành** của §4.8 bước 30 (sau khi đã có Đơn sản xuất `In Production` nhân viên có thể tính phí theo thoả thuận), và phí có thêm trường **"Bên chịu phí"** — **Khách** hoặc **Công ty**. Ý chủ dự án: *"Tôi nghĩ có tính phí nhưng bên nào sẽ chịu phí chứ nhỉ? ý là phải có trường đó ví dụ bên mình chịu phí thì kế toán sẽ xử lý vì khi production thì có nhiều cái liên quan đâu chỉ vấn đề đúng sai"*. Khách chịu → như hiện nay; Công ty chịu → khách không bị tính phí, số phí ghi nhận là **chi phí của công ty** để Kế toán xử lý (bước 58, [15](../15-payment/README.md) §4.6 bước 18). ✅ Đã chốt 2026-11-28 (D50): trường **Bên chịu phí** áp cho **mọi** lần huỷ có phí và cả phí đóng phần còn lại (bước 30, 33), do Sale chọn, bắt buộc, không chọn sẵn; Kế toán thấy nhãn **"Phí do công ty chịu"** ở phần tiền của đơn và lọc được đơn theo trường này — xem [open-questions D50](../../open-questions/README.md).

    > ✅ Đã chốt 2026-11-28 (D48): hướng **"chờ sản xuất"** mang **ngày giao dự kiến** (từ Đơn sản xuất hoặc thời gian sản xuất chuẩn, như bảng trên); khách chọn hướng này là **bằng chứng hợp lệ của BR-28** để dời cửa sổ giao **tới đúng ngày đó** — Sale xác nhận khi thực hiện (bước 58), lịch sử dời cửa sổ ghi **thẻ** làm bằng chứng. Dời tới ngày khác (ví dụ Đơn sản xuất báo trễ hơn sau đó) vẫn cần bằng chứng như BR-28. Xem [open-questions D48](../../open-questions/README.md).
57. **Khách chọn** — khách (chủ sở hữu đơn) bấm một hướng trên thẻ — trong chat, hoặc trên trang đơn ở cổng (§5.2) — xem lại hệ quả tiền / ngày, xác nhận, kèm lời nhắn tuỳ chọn (≤ 500 ký tự). Thẻ → **Khách đã chọn** (`Answered`). Mỗi thẻ chọn **một lần**; muốn đổi thì nhắn Sale, Sale gửi thẻ mới (thẻ cũ → `Superseded`). Sale **không chọn thay khách** dựa trên tin nhắn chữ ([16](../16-sales-chat/README.md) BR-15). Hệ thống báo **Sale phụ trách khách** (quy tắc chung — [00 §6](../../00-system-overview/README.md)).

    **Lựa chọn trên thẻ là bằng chứng khách đồng ý** cho hướng đó: hệ thống lưu ai bấm, lúc nào, hướng nào và nội dung thẻ lúc đó (số thùng, số tiền); Sale không phải đính thêm file hay tin nhắn.
58. **Sale thực hiện** — Sale bấm **Thực hiện** trên thẻ hoặc trên trang đơn (mọi Sale có quyền tương ứng; người khác người phụ trách / người thay thì ghi "làm hộ" — BR-32). Hệ thống chạy **đúng thao tác hiện có** của hướng, với đúng điều kiện của thao tác đó; ghi chú của thao tác tự điền "Theo lựa chọn của khách trên thẻ thiếu thùng" kèm mã thẻ:

    | Hướng | Hệ thống làm khi Sale bấm Thực hiện | Bước tiếp theo |
    |-------|-------------------------------------|----------------|
    | Chờ sản xuất phần thiếu | Huỷ các dòng lấy hàng thiếu của đợt (khoản giữ trên thùng thiếu được nhả; thùng đó vẫn chờ kiểm kê — [07](../../warehouse/07-picking/README.md) BR-09) → số thùng thiếu thành **phần thiếu của đợt giao**; **gỡ treo** `INVENTORY` (§4.9 bước 36); báo **Điều phối sản xuất** lập Đơn sản xuất cho đợt (§4.3 bước 6) và **Quản lý kho** của kho xuất. Ngày giao dự kiến trên thẻ sau cửa sổ giao hiện tại → hộp xác nhận có thêm **dời cửa sổ giao** tới ngày đó (mã `SELLER_DELAY`, bằng chứng = thẻ, đúng điều kiện BR-28); Sale xác nhận thì dời cùng lúc, lịch sử dời cửa sổ ghi mã thẻ. Dời bị từ chối theo BR-28 → không đổi gì | Thùng đã lấy / đã giữ của đợt chờ tại kho (khu xuất hàng hoặc khu chờ xuất). Hàng về → Quản lý kho phân bổ bổ sung vào cùng task ([07](../../warehouse/07-picking/README.md) §4.3 bước 7) |
    | Giảm số thùng | Huỷ các dòng lấy hàng thiếu của đợt như trên; **bỏ số thùng thiếu** khỏi các dòng đơn và đợt giao (hợp đồng đã ký giữ nguyên, không phụ lục); **giảm số phải thu** của các đợt thanh toán theo giá trị số thùng bỏ như [15](../15-payment/README.md) §4.6 bước 19, không phí — tiền đã thu vượt thành số tiền phải hoàn; **gỡ treo** `INVENTORY`; báo Quản lý kho của kho xuất | Đợt giao đi với số thùng còn lại trong cửa sổ hiện tại; task đi tiếp với các thùng đã có. Thẻ → `Executed` ngay |
    | Giao một phần rồi đóng phần còn lại | Huỷ các dòng lấy hàng thiếu như trên; **bật cho phép giao một phần** (§4.5 bước 18 — không đổi nếu đã bật); **gỡ treo** `INVENTORY`; báo Quản lý kho của kho xuất | Kho hoàn tất kiểm thùng **một phần** → đơn `Partially Fulfilled` ([08](../../warehouse/08-packing/README.md) §4.4); hệ thống báo Sale; Sale bấm **Đóng phần còn lại** trên thẻ / trang đơn (§4.8 bước 33) |

    Thao tác bị từ chối (đơn đã đổi trạng thái, hướng không còn làm được) thì không đổi gì, thẻ giữ `Answered` và Sale thấy lý do. Thẻ → **Đã thực hiện** (`Executed`) khi thao tác cuối của hướng xong (hướng giao một phần: khi đã đóng phần còn lại); khách thấy "Sale đã thực hiện: …".
59. **Khách không trả lời** — thẻ **không tự hết hạn theo thời gian**; Sale nhắc khách trong hội thoại (như nhắc duyệt mẫu in), cảnh báo `DELIVERY_LATE` vẫn chạy khi đợt quá cửa sổ giao (§4.12). Sale vẫn xử lý được **không qua thẻ** bằng các thao tác hiện có (gỡ treo, giao một phần, đóng phần còn lại, huỷ đơn theo §4.8 — nay là đường duy nhất để huỷ khi thiếu thùng; Điều phối sản xuất lập Đơn sản xuất), với ghi chú của thao tác nêu căn cứ khách đồng ý (gọi điện, email…); khi đó thẻ đang mở → `Expired`.

    > ✅ Đã chốt 2026-11-28 (D47): **không có thời hạn** trả lời, không nhắc tự động, không có hướng mặc định khi khách im lặng; **Sale nhắc trong chat**; Sale được xử lý **không qua thẻ** kèm ghi chú căn cứ → thẻ `Expired`. Xem [open-questions D47](../../open-questions/README.md).
60. **Thẻ hết hiệu lực / bị thay** — hệ thống chuyển thẻ `Sent` / `Answered` sang **`Expired`** khi tình huống không còn: Quản lý kho phân bổ lại được đủ thùng (tìm thấy thùng, hàng nhập về) và đơn tự gỡ treo; đơn bị huỷ hoặc đóng phần còn lại bằng đường khác; Sale đã xử lý không qua thẻ (bước 59). Sale gửi **thẻ mới** cho cùng đợt (số thùng thiếu đổi, hoặc khách muốn chọn lại trước khi Sale thực hiện) → thẻ cũ **`Superseded`**. Mỗi đợt giao của đơn chỉ có **một thẻ đang hiệu lực** (`Sent` / `Answered`); một thẻ gồm **mọi SKU thiếu** của đợt.

### 4.15. Hàng hoàn không do lỗi hãng — Sale quyết định (ca giao thất bại)

> ✅ Chốt lại 2026-12-01 (chủ dự án — [open-questions D58](../../open-questions/README.md); các điểm chi tiết trả lời cùng ngày) — thay, **cho mọi hàng hoàn không do lỗi hãng**: quyết định 2026-11-19 (RTM-RETURNED — "hàng của đơn đã hoàn về kho → đơn `Returned`, đi tới hoàn tiền; muốn gửi lại, Sale tạo đơn mới") và các quyết định 2026-11-23 (phiếu nhập hàng hoàn **tất toán** chuyến hàng — Q-2, Q-7; không thu phí chuyến hỏng vì hợp đồng chưa có điều khoản — Q-19). Lỗi do hãng (`LOST`, `DAMAGED`) giữ luật cũ (§4.6 bước 20). Đơn và ca **đã tất toán theo luật cũ giữ nguyên** — không mở lại, không tính lại tiền. *Trạng thái triển khai: backend đã làm (PR #540, #541 của repo backend, đã merge vào develop ngày 01/12/2026).*
>
> ✅ Chốt chi tiết 2026-12-01 theo backend (chủ dự án, sau vòng rà soát PR backend): ca mở **ngay khi hãng báo hoàn hàng**; chấm dứt ghi được từ lúc đó, có **căn cứ** (thoả thuận / thông báo); giao lại chỉ **sau khi kho nhận hàng**, rút lại được **trước release**; giao kèm đợt sau chỉ khi đợt đó **release được ngay** và **cùng kho**, nhiều shipment hoàn về đi kèm cùng một đợt, đi trong **kế hoạch xếp xe của đợt đó, trên một xe chở đợt đó** (đợt dùng được nhiều xe; đi riêng chỉ khi cho giao một phần); đợt chỉ "Đã giao" khi **chuyến giao lại `Delivered`**; phí giao lại **theo nguyên nhân Sale ghi trên ca** (đến hạn khi `Delivered`; chuyến hoàn về lần nữa thì theo ca mới), bỏ khi hãng làm mất / hỏng, đơn đã chấm dứt hoặc lần giao bị sửa thành thất bại không do khách; chấm dứt chỉ huỷ việc hàng **chưa rời kho**; rút giao lại thì nhả hàng giữ thừa; treo khác **tạm dừng** rồi khôi phục; ca chỉ giữ tồn khác **sau khi thùng của chính nó cất xong**, đúng số đã về. **Ngoại lệ:** đơn đang có **yêu cầu trả hàng (RMA) còn mở** thì hàng hãng hoàn về vẫn **tất toán khi kho nhận hàng** (luật cũ, §4.6 bước 20) — yêu cầu trả hàng đang quyết trạng thái của đơn.

61. **Luật theo lý do thất bại** — **lý do thất bại** của shipment ([09](../../warehouse/09-shipping/README.md) §4.3 bước 3) quyết định luật sau khi hàng hoàn về:

    | Lý do | Sau khi hàng hoàn về |
    |-------|----------------------|
    | `LOST` (thất lạc), `DAMAGED` (hư hỏng) — lỗi do hãng | Luật cũ — tất toán ngay (§4.6 bước 20) |
    | **Mọi lý do khác**: `CUSTOMER_ABSENT` (khách vắng / đóng cửa), `REFUSED` (từ chối nhận), `WRONG_ADDRESS` (sai địa chỉ), `OTHER` — kể cả `OTHER` hệ thống tự ghi khi hãng xe tải báo hoàn hàng lúc shipment còn `Handed Over` ([09](../../warehouse/09-shipping/README.md) §4.5) — và **không có lý do** | **Chờ Sale quyết định**, không động tới tiền (bước 62–67) |

62. **Hãng báo hoàn hàng** — shipment `Returned` ([09](../../warehouse/09-shipping/README.md) §4.3 bước 4): đơn **không** chuyển `Returned`; hệ thống mở **ca giao thất bại** ở trạng thái **"Chờ Sale quyết định"** (§5.7) và báo **Sale phụ trách khách** (quy tắc chung — [00 §6](../../00-system-overview/README.md)) — Sale thấy ca **trong lúc hàng đang trên đường về**. Từ lúc này, **đợt sau của đơn không release được** (đang chờ quyết định — BR-03). Trong lúc hàng chưa về, Sale chỉ **chấm dứt** được (bước 64); giao lại phải chờ kho nhận hàng.
63. **Kho nhận hàng hoàn chỉ nhập hàng** — phiếu nhập hàng hoàn ([03](../../warehouse/03-receipt/README.md) §4.2): thùng nguyên vào khu `QUARANTINE`; thùng đã mở không nhập lại tồn, thùng hư hỏng Quản lý kho ghi giảm có duyệt — như cũ. Phiếu **không động tới tiền**: **không đóng số lượng** của chuyến trên đơn, không giảm đợt thanh toán, không tính số tiền phải hoàn. Kho xác nhận phiếu → đơn **`On Hold` lý do `DELIVERY_FAILED`** (§4.9) tới khi **ca đang mở cuối cùng** của đơn được quyết; treo khác đang có trên đơn — và treo phát sinh trong lúc này — **bị tạm dừng**, không bị gỡ (§4.9; *chốt lại 2026-12-01 theo backend — thay "bị thay bằng treo này"*). Ngày kho xác nhận phiếu là **ngày hàng về**, mốc tính N ngày (bước 66). Thùng gỡ cách ly, cất xong được **giữ (theo SKU) cho chuyến giao lại** của đơn trong lúc ca còn mở ([20](../../warehouse/20-inventory-control/README.md) §4.4): ca chỉ giữ tồn khác của SKU **sau khi chính các thùng hoàn về của ca đã gỡ cách ly và cất xong**, và chỉ giữ **số thực đã về** (thùng nguyên; không tính hàng còn trên đường hay thùng không nhập lại tồn). Hàng hoàn của ca **đã chấm dứt** trước khi về (bước 64): phiếu **chỉ nhập hàng** — không treo đơn, không mở ca mới, không thu phí lần hai.
64. **Sale liên hệ khách và ghi một quyết định** cho ca — mọi Sale có quyền tương ứng làm được; người khác người phụ trách / người thay làm thì ghi "làm hộ" (BR-32). Hệ thống **không tự gửi tin** cho khách: cổng khách hiện tình trạng giao của đơn (§5.2), Sale liên hệ khách. Quyết định **không cần file bằng chứng**; Sale ghi **ghi chú** và **nguyên nhân thực tế** của lần giao thất bại (khách vắng / đóng cửa, từ chối nhận, sai địa chỉ, hay nguyên nhân khác):

    | Quyết định | Chọn được khi | Hàng | Hợp đồng, đợt giao, đợt thanh toán | Phí | Hoá đơn |
    |------------|---------------|------|------------------------------------|-----|---------|
    | **Giao lại riêng** | Khi **kho đã xác nhận phiếu nhập hàng hoàn** (bước 63) | **Shipment mới** của **cùng đơn, cùng đợt giao**, cho số thùng hoàn về; release → lấy hàng → kiểm thùng → xếp xe → bàn giao như thường ([07](../../warehouse/07-picking/README.md), [08](../../warehouse/08-packing/README.md), [09](../../warehouse/09-shipping/README.md)). **Đợt sau của đơn không release** tới khi chuyến giao lại được bàn giao; chuyến giao lại cũng **không release** trong lúc một đợt của đơn đã release mà chưa bàn giao — hai chuyến không chung xe | **Giữ nguyên** — không phụ lục, không đơn mới | **Phí giao lại** — **bắt buộc nhập** (bước 64a) | Hàng của chuyến lên hoá đơn khi chuyến `Delivered`; phí giao lại là **một dòng phí**, đúng một lần — trên hoá đơn của **shipment chở hàng hoàn** (bước 64a; [21](../21-e-invoice/README.md) BR-16) |
    | **Giao kèm đợt sau** | Khi kho đã xác nhận phiếu, **và** đơn còn một **đợt giao sau** **release được ngay** (đủ điều kiện release — BR-03, BR-29) **và xuất từ kho đang giữ hàng hoàn** *(chốt lại 2026-12-01 theo backend — thay "đợt sau sớm nhất chưa release")* | Hàng hoàn đi cùng đợt sau đó: đợt và **mọi** hàng hoàn đi kèm (nhiều shipment hoàn về được đi kèm cùng một đợt) được **release cùng lúc, một lần**; hàng hoàn đi trong **kế hoạch xếp xe của đợt đó**, trên **một xe chở đợt đó** (đợt có thể dùng nhiều xe) — kiểm khi lập kế hoạch xếp xe và khi bàn giao; hàng hoàn chỉ đi mà không kèm đợt khi Sale **cho phép giao một phần** *(chốt lại 2026-12-01, vòng 2 theo backend)* (BR-15); hàng hoàn vẫn **tính cho đợt của chính nó** (shipment của đợt đó); **không chuyển số lượng** giữa các đợt | **Giữ nguyên**; mỗi đợt giữ **đợt thanh toán và hoá đơn của mình** | **Phí giao lại — bắt buộc nhập** (bước 64a); **không mặc định 0** | Như trên — dòng phí giao lại trên hoá đơn của **shipment chở hàng hoàn** |
    | **Chấm dứt (huỷ)** | **Từ lúc hãng báo hoàn hàng** — kể cả khi hàng chưa về, hoặc khi chuyến giao lại đã lấy hàng mà chưa bàn giao. Sale ghi **căn cứ**: **thoả thuận** (`AGREED` — khách đồng ý phí; lúc nào cũng được) hoặc **thông báo** (`NOTICE` — công ty chấm dứt sau thông báo khi khách không trả lời; chỉ khi **hàng đã về kho** và **đã qua N ngày** từ ngày hàng về — bước 66). Căn cứ chỉ được ghi lại, không đổi mức phí | Toàn bộ **phần chưa giao** của đơn bị đóng (mọi đợt chưa giao xong → Đã đóng, §5.5) — kể cả **hàng hoàn còn trên đường về** (khi về chỉ nhập hàng, bước 63) và chuyến giao lại đã lấy hàng (hàng **cất lại**); chỉ huỷ việc mà hàng **chưa rời kho** — hàng đã bàn giao hoặc đã giao vẫn là đã giao, không bao giờ cất lại tồn *(chốt lại 2026-12-01, vòng 2 theo backend)*; đợt đã giao giữ nguyên | Đợt thanh toán **giảm như đóng phần còn lại** ([15](../15-payment/README.md) §4.6 bước 19a) | **Phí huỷ** theo **điều khoản huỷ** của hợp đồng ([14](../14-cart-and-order/README.md) §4.3 bước 13), Sale nhập, **0 được**, kèm **Bên chịu phí** (D50); trừ vào tiền đã trả, **thừa thì hoàn**, **thiếu thành khoản phí huỷ** Kế toán thu. **Không** thu thêm phí chuyến hỏng; khoản phí giao lại chưa đến hạn thì không thu. ⚠️ Dòng phí vận chuyển và phí khuôn / bản in có còn phải trả thêm không: **chờ chủ dự án** (D58 điểm A); hệ thống tạm làm **theo từng ca**: nguyên nhân Sale ghi là của khách → không miễn gì; nguyên nhân khác → miễn **phần phí vận chuyển của shipment hoàn về** (như Q-19, [15](../15-payment/README.md) §4.6 bước 19a); phí khuôn / bản in không miễn | Phần chưa giao không có hoá đơn; đợt đã giao giữ hoá đơn; phí huỷ không xuất hoá đơn ([21](../21-e-invoice/README.md) BR-12) |

    Hàng hoàn về ở **đợt giao cuối** của đơn → chỉ có **giao lại riêng** hoặc **chấm dứt**. Quyết định giao lại riêng / giao kèm đợt sau **rút lại được trước khi release** → ca về **Chờ Sale quyết định**, đơn treo lại `DELIVERY_FAILED`, không thu gì; nhả phần hàng giữ vượt nhu cầu của ca mở lại; N ngày vẫn tính từ ngày hàng về *(chốt lại 2026-12-01, vòng 2 theo backend)* (§5.7). Giao lại tới **địa chỉ mới**: chưa hỗ trợ ở vòng này — địa chỉ khoá từ khi thùng đầu tiên dán nhãn (BR-34; ⚠️ [open-questions D58](../../open-questions/README.md) điểm B).

    64a. **Phí giao lại** — Sale **bắt buộc nhập** cho cả giao lại riêng và giao kèm đợt sau: VND, **chưa gồm thuế GTGT**, ≥ 0 (**0** khi không thu thêm), không có giá trị mặc định.
    - ~~**Gợi ý** — hệ thống hiện một con số gợi ý: **ước lượng vận chuyển** của các thùng hoàn về (số xe × **giá thuê tham khảo** của loại xe — cùng lõi xếp xe với ước tính ngân sách vận chuyển của báo giá, [14](../14-cart-and-order/README.md) BR-34); với **giao kèm đợt sau** là **chênh lệch** giữa đợt sau một mình và đợt sau cộng hàng hoàn. Sale **sửa được** (cộng cước chiều về nếu hãng đã tính, hoặc giảm); hệ thống **lưu cả số gợi ý lẫn số đã nhập**. Gợi ý bằng **báo giá trực tiếp của Ahamove**: dự kiến, chưa chốt (⚠️ D58 điểm C).~~ *(Bỏ — Quyết định 02/12/2026: hệ thống không gợi ý phí giao lại; chuyến giao lại đặt một xe mới, cước là giá đã thoả thuận của xe đó — [09](../../warehouse/09-shipping/README.md) BR-32. Phí giao lại thu khách vẫn do Sale nhập.)*

      > ✅ Đã chốt 02/12/2026 (E30): chỉ bỏ gợi ý; Sale **vẫn tự nhập** phí giao lại theo thoả thuận / điều khoản hợp đồng như trước. Cước chuyến giao lại (giá đặt xe kho nhập) không tự chép sang phí thu khách.

    - **Phí > 0 chỉ được** khi nguyên nhân Sale ghi là **của khách** (vắng / đóng cửa, từ chối nhận, sai địa chỉ) **và** hợp đồng có **điều khoản giao thất bại** ([14](../14-cart-and-order/README.md) BR-37). Hợp đồng ký **trước** khi có điều khoản: vẫn theo luồng này nhưng phí phải bằng **0**; muốn thu thì lập **phụ lục ký ngoài hệ thống**.
    - **Thuế GTGT** theo thuế suất nhóm `STANDARD` **ngày quyết định**, cố định trên ca.
    - **Khoản phí giao lại** ([15](../15-payment/README.md) §4.10) **theo nguyên nhân Sale ghi trên ca**: **đến hạn khi chuyến giao lại `Delivered`** *(chốt lại 2026-12-01 theo backend — thay "mở khi chuyến chở hàng hoàn được bàn giao")*; chuyến **hoàn về lần nữa** thì tính theo **nguyên nhân Sale ghi trên ca mới** của chuyến đó — của khách (vắng / đóng cửa, từ chối nhận, sai địa chỉ) thì đến hạn lúc Sale ghi — không theo lý do hãng báo khi kho nhận hàng *(chốt lại 2026-12-01, vòng 2 theo backend)*. **bỏ** — không thu, không lên hoá đơn — khi chuyến giao lại bị hãng làm **thất lạc / hư hỏng** (`LOST`, `DAMAGED`), khi đơn **đã chấm dứt**, khi nguyên nhân Sale ghi **không phải của khách**, hoặc khi lần giao bị **sửa thành thất bại không do khách** (khoản chưa trả bị huỷ, không lên hoá đơn; phần đã trả Kế toán hoàn tay). Quyết định rút lại hoặc chấm dứt trước khi phí đến hạn thì không thu gì; **không chặn bàn giao**.
    - **Hoá đơn** — dòng phí giao lại lên **đúng một lần** ([21](../21-e-invoice/README.md) BR-16): trên hoá đơn của **shipment chở hàng hoàn**; chuyến đó không tới tay khách (hoàn về lần nữa, Sale ghi nguyên nhân của khách trên ca mới) thì trên **hoá đơn hàng kế tiếp** của đơn (ví dụ chuyến giao lại lại hoàn về rồi được giao lại lần nữa); không còn lần giao nào thì trên **hoá đơn phần phí còn lại** của đơn. Hoá đơn dùng **thuế suất ngày lập hoá đơn**, lệch với thuế suất cố định trên ca thì gắn cờ cho Kế toán (như phụ phí đổi địa chỉ — D34).
65. **Sau quyết định** — đơn gỡ treo `DELIVERY_FAILED` khi **ca đang mở cuối cùng** của đơn đã được quyết:
    - **giao lại riêng / giao kèm đợt sau** → ca **Đang giao lại**; đơn tiếp tục giao phần còn lại (⚠️ `Partially Fulfilled` — D58 điểm D); các treo bị tạm dừng (§4.9) **khôi phục lần lượt từng cái** — còn treo nào thì đơn vẫn `On Hold` theo treo đó. Quản lý kho release chuyến chở hàng hoàn (BR-03, BR-29); mọi lần release đều bị chặn trong lúc hàng giao lại **đã release mà chưa bàn giao**, hoặc trong lúc còn hàng hoàn **chờ Sale quyết định**. **Không giao lại một phần**: tồn của SKU tại kho xuất (thùng hoàn về đã gỡ cách ly và cất, cùng thùng khác của SKU) chưa đủ số thùng hoàn về — vì thùng đã mở không nhập lại tồn, hoặc thùng bị ghi giảm — thì chuyến giao lại **chờ tới khi đủ**; không đủ được thì Sale **chấm dứt**. Đợt giao của hàng hoàn chỉ **Đã giao** khi chuyến chở hàng hoàn **`Delivered`** — không phải lúc bàn giao, không khi chuyến đó lại hoàn về (§5.5) — nên đợt `AFTER_DELIVERY` gắn đợt đó đến hạn từ lúc đó ([15](../15-payment/README.md) §4.1). Chuyến chở hàng hoàn bàn giao → ca **Đã giao lại**; chuyến đó lại thất bại → **ca mới** theo lý do mới. Quyết định giao lại **rút lại** trước khi release (ca về **Chờ Sale quyết định**), hoặc Sale **chấm dứt** trước khi bàn giao — kể cả khi chuyến đã lấy hàng, hàng được cất lại (§5.7) — thì **không có khoản phí giao lại** nào; rút lại thì nhả phần hàng giữ vượt nhu cầu của ca mở lại, N ngày vẫn tính từ ngày hàng về;
    - **chấm dứt** → ca **Đã chấm dứt**; mọi treo bị tạm dừng **được gỡ** cùng ca; hàng hoàn còn trên đường về được đóng cùng (bước 63); đơn đi như **đóng phần còn lại** (§4.8 bước 33 — đóng phần còn lại thông thường **bị chặn** trong lúc đơn còn hàng hoàn chờ Sale hoặc ca đang giao lại: phải chấm dứt ca): đã giao được một phần thì đơn đi theo các chuyến đã giao; **chưa giao được gì** thì ⚠️ đơn `Returned` → `Refunded` khi đã hoàn đủ (D58 điểm D); hợp đồng `Completed` / `Liquidated` khi tiền đã xử lý xong ([14](../14-cart-and-order/README.md) §5.2). Thùng hoàn về, khi gỡ cách ly, là **tồn tự do của SKU riêng của khách**, phục vụ **đơn sau của chính khách** (như hiện nay — BR-07).
66. **Khách không trả lời** — **N ngày** tính từ ngày **kho xác nhận phiếu nhập hàng hoàn**; N là **cấu hình chung** (mặc định **7**), **chép vào từng hợp đồng mới khi lập** và in trong điều khoản giao thất bại ([14](../14-cart-and-order/README.md) BR-37). Quá N ngày ca còn chờ thì hệ thống **nhắc Sale phụ trách khách** (quy tắc chung) — hệ thống **chỉ nhắc**, **không bao giờ tự chấm dứt** ca hay huỷ đơn. Muốn chấm dứt khi khách im lặng: công ty gửi **thông báo chấm dứt** cho khách **ngoài hệ thống** theo điều khoản, rồi Sale ghi **chấm dứt** (bước 64) với căn cứ **thông báo** — hệ thống chỉ cho chọn căn cứ này khi **mọi ca đang chờ của đơn** đã có hàng về kho và đã qua N ngày; trước đó chỉ chấm dứt theo **thoả thuận** với khách. Trong lúc chờ, các đợt chưa trả **vẫn là khoản khách nợ** và tính vào **dư nợ** khi kiểm tín dụng; khoản phí giao lại cũng vậy khi đã đến hạn ([15](../15-payment/README.md) BR-10).
67. **Đơn / ca đã tất toán theo luật cũ** (trước khi luật này chạy) giữ nguyên. *(✅ 2026-12-01 theo backend — ngoại lệ)* Đơn đang có **yêu cầu trả hàng (RMA) còn mở** (§4.10) khi kho nhận hàng hãng hoàn về: hàng hoàn **vẫn tất toán khi nhận hàng** như luật cũ (§4.6 bước 20), không chờ Sale quyết định, đơn không treo `DELIVERY_FAILED` — yêu cầu trả hàng đang quyết trạng thái của đơn.

---

## 5. Trạng thái / Vòng đời (Lifecycle)

### 5.1. Trạng thái đơn (nội bộ)

| Trạng thái | Ý nghĩa | Chuyển tiếp cho phép | Ai thực hiện |
|------------|---------|----------------------|--------------|
| `Draft` | Sale vừa tạo đơn từ báo giá, đang lập hợp đồng | → `Pending Contract`, → `Cancelled` | Sale |
| `Pending Contract` | Hợp đồng đã gửi, chờ khách / công ty ký; khách ký → `Customer Signed` vẫn giữ đơn ở đây. Khách yêu cầu chỉnh sửa từ `Sent` đưa hợp đồng về nháp bản sửa mới, đơn vẫn ở đây ([14](../14-cart-and-order/README.md) §4.3; ✅ Đã chốt 2026-11-28) | → `Pending Payment`, → `Confirmed`, → `On Hold` (tín dụng), → `Draft` (huỷ hợp đồng để lập lại), → `Cancelled` | Người ký công ty / Sale (ghi nhận file hai bên đã ký, huỷ) / Hệ thống |
| `Pending Payment` | Hợp đồng đã ký, chờ đợt `ON_SIGNING` | → `Confirmed`, → `Cancelled` | Hệ thống ([15](../15-payment/README.md)) / Sale |
| `Confirmed` | Hợp đồng đã ký, đủ điều kiện theo hợp đồng; Sale chọn kho xuất, hệ thống kiểm tồn & giữ hàng tại kho xuất; Đơn sản xuất (nếu thiếu) đang lập (chưa gửi) | → `Ready to Fulfill`, → `Awaiting Stock`, → `On Hold`, → `Cancelled` | Sale / Hệ thống |
| `Awaiting Stock` | Thiếu thành phẩm; có Đơn sản xuất đang mở (đã gửi) | → `Ready to Fulfill`, → `Partially Fulfilled` (giao trước phần có sẵn), → `On Hold`, → `Cancelled` | Hệ thống (nhận đủ hàng) / Sale |
| `Ready to Fulfill` | Đủ hàng tại kho xuất, chờ / đã được Quản lý kho release | → `Picking`, → `On Hold`, → `Cancelled` | Hệ thống / Quản lý kho → 07 |
| `Picking` | Kho đang lấy nguyên thùng (về khu chờ xuất hoặc khu xuất hàng) | → `Packed` (hoàn tất kiểm thùng đủ), → `Partially Fulfilled` (hoàn tất kiểm thùng một phần — 08 §4.4), → `On Hold`, → `Cancelled` | 07 / 08 |
| `Packed` | Đã kiểm đủ thùng & dán nhãn giao hàng; **không huỷ được nữa**; đợt `BEFORE_DELIVERY` chưa thu đủ chỉ cảnh báo khi bàn giao, không chặn | → `Shipped`, → `Partially Fulfilled`, → `On Hold` | 08 / 09 |
| `Partially Fulfilled` | Giao một phần: đã **hoàn tất kiểm thùng một phần** (08 §4.4 — kể cả khi phần đã kiểm chưa bàn giao) hoặc đã bàn giao một phần (từ kho xuất); phần còn lại chờ hoặc bị đóng *(✅ Đã chốt 2026-11-12)* | → `Packed` (phần còn lại kiểm đủ khi **chưa có thùng nào bàn giao**), → `Shipped`, → `Delivery Failed`, → `Delivered`, → `Returned`, → `Partially Refunded` (hoàn tiền của shipment hoàn về được ghi nhận khi các shipment khác đã giao — không qua `Returned`) *(✅ Đã chốt 2026-11-19; từ 2026-12-01 chỉ còn cho lỗi do hãng)*, → `On Hold` (kể cả hệ thống treo `DELIVERY_FAILED` khi một shipment hoàn về không do lỗi hãng — §4.15) | 07 / 08 / 09 / 15 |
| `On Hold` | Tạm giữ (§4.9) | → trạng thái trước khi treo; → `Pending Payment` / `Confirmed` (kế toán duyệt tín dụng); → `Cancelled`. Treo `DELIVERY_FAILED` *(✅ 2026-12-01, §4.15)*: Sale quyết giao lại → `Partially Fulfilled`; chấm dứt → đi như đóng phần còn lại — đã giao một phần thì theo các chuyến đã giao (`Partially Fulfilled` / `Delivered`), chưa giao được gì thì `Returned` (⚠️ trạng thái — D58 điểm D) | Hệ thống / Sale / Kế toán |
| `Shipped` | Đã bàn giao đơn vị vận chuyển (xe đã có mã vận đơn); mốc hành trình Quản lý kho ghi kèm thời điểm, không đổi trạng thái | → `Delivered`, → `Delivery Failed`, → `Partially Fulfilled` | 09 (Quản lý kho) |
| `Delivery Failed` | Hãng báo giao không thành công (kèm lý do) | → `Delivered`, → `Returned` (hàng hoàn **do hãng** nhập lại qua 03), → `On Hold` (hàng hoàn **không do lỗi hãng** — hệ thống treo `DELIVERY_FAILED` khi kho xác nhận phiếu nhập hàng hoàn, §4.15, *✅ 2026-12-01*), → `Partially Fulfilled` | 09 (Quản lý kho) / Hệ thống |
| `Delivered` | Hãng báo giao thành công | → `Completed` (tự động, §4.6), → `Return Requested`, → `Delivery Failed` (chỉ khi **Quản lý kho sửa tay** kèm lý do vì hãng báo sai, đơn chưa hoàn tất — BR-27, ⚠️ dưới bảng) | 09 (Quản lý kho) / khách |
| `Return Requested` | Khách yêu cầu trả | → `Returned`, → `Delivered` (từ chối) | Sale |
| `Returned` | Hàng trả đã về kho (phiếu nhập Hàng hoàn, khu `QUARANTINE`), hoặc hãng báo hoàn hàng (RTO) **do lỗi của hãng** — kho nhập lại qua phiếu Hàng hoàn; hoặc *(✅ 2026-12-01)* Sale **chấm dứt** ca giao thất bại khi chưa giao được gì (⚠️ D58 điểm D). Hàng hoàn **không do lỗi hãng** không đưa đơn tới đây khi nhận hàng (§4.15) | → `Refunded`, → `Partially Refunded` | 03 / 09 (Quản lý kho) / 15 / Sale (chấm dứt) |
| `Refunded` / `Partially Refunded` | Đã hoàn tiền | → `Closed` (tự động sau 30 ngày) | 15 |
| `Completed` | Hoàn tất, hết hạn đổi / trả, mọi đợt đã thu, mọi lần giao đã có hoá đơn phát hành | → `Closed` (tự động sau 30 ngày) | Hệ thống |
| `Cancelled` | Huỷ trước khi thùng đầu tiên của đơn được dán nhãn giao hàng | *(cuối)* | Sale / Kế toán (từ chối tín dụng) |
| `Closed` | Đóng hoàn toàn | *(cuối)* | Hệ thống |

```mermaid
stateDiagram-v2
    state "Pending Contract" as PendingContract
    state "Pending Payment" as PendingPayment
    state "Awaiting Stock" as AwaitingStock
    state "Ready to Fulfill" as ReadyToFulfill
    state "Partially Fulfilled" as PartiallyFulfilled
    state "On Hold" as OnHold
    state "Delivery Failed" as DeliveryFailed
    state "Return Requested" as ReturnRequested
    state "Partially Refunded" as PartiallyRefunded

    [*] --> Draft: Sale tạo từ báo giá
    Draft --> PendingContract: Gửi hợp đồng
    PendingContract --> Draft: Huỷ hợp đồng để lập lại
    PendingContract --> PendingPayment: Ký, còn đợt ON_SIGNING
    PendingContract --> Confirmed: Ký, đủ điều kiện
    PendingContract --> OnHold: Ký, tín dụng vượt / quá hạn
    OnHold --> PendingPayment: Kế toán duyệt, còn đợt ON_SIGNING
    OnHold --> Confirmed: Kế toán duyệt / gỡ treo
    PendingPayment --> Confirmed: Thu đủ đợt ON_SIGNING
    Confirmed --> ReadyToFulfill: Chọn kho xuất, đủ hàng
    Confirmed --> AwaitingStock: Thiếu, Đơn sản xuất đã gửi
    AwaitingStock --> ReadyToFulfill: Nhận đủ hàng
    AwaitingStock --> PartiallyFulfilled: Giao trước phần có sẵn
    ReadyToFulfill --> Picking: Quản lý kho release, tạo task
    Picking --> Packed: Kiểm đủ thùng
    Picking --> PartiallyFulfilled: Hoàn tất kiểm thùng một phần
    Packed --> PartiallyFulfilled: Bàn giao một phần
    PartiallyFulfilled --> Packed: Phần còn lại kiểm đủ, chưa bàn giao gì
    Packed --> Shipped: Bàn giao (đợt BEFORE_DELIVERY chưa thu chỉ cảnh báo)
    PartiallyFulfilled --> Shipped
    Shipped --> PartiallyFulfilled
    Shipped --> Delivered
    Shipped --> DeliveryFailed
    PartiallyFulfilled --> Delivered
    PartiallyFulfilled --> DeliveryFailed
    DeliveryFailed --> Delivered: Giao lại thành công / sửa tay
    Delivered --> DeliveryFailed: Quản lý kho sửa tay (hãng báo sai, có lý do)
    DeliveryFailed --> PartiallyFulfilled
    DeliveryFailed --> Returned: Hàng hoàn do hãng nhập lại qua 03
    PartiallyFulfilled --> Returned
    PartiallyFulfilled --> PartiallyRefunded: Hoàn tiền shipment hoàn về do hãng, các shipment khác đã giao
    DeliveryFailed --> OnHold: Kho nhận hàng hoàn không do lỗi hãng, treo DELIVERY_FAILED
    PartiallyFulfilled --> OnHold: Kho nhận hàng hoàn của một shipment, không do lỗi hãng
    OnHold --> PartiallyFulfilled: Sale quyết giao lại / chấm dứt khi đã giao một phần
    OnHold --> Returned: Sale chấm dứt, chưa giao được gì
    Delivered --> Completed: Tự động hết hạn đổi trả, mọi đợt đã thu, đủ hoá đơn
    Delivered --> ReturnRequested
    ReturnRequested --> Delivered: Từ chối
    ReturnRequested --> Returned
    Returned --> Refunded
    Returned --> PartiallyRefunded
    Completed --> Closed: Sau 30 ngày
    Refunded --> Closed: Sau 30 ngày
    PartiallyRefunded --> Closed: Sau 30 ngày
    Draft --> Cancelled
    PendingContract --> Cancelled
    PendingPayment --> Cancelled
    Confirmed --> Cancelled
    AwaitingStock --> Cancelled
    ReadyToFulfill --> Cancelled
    Picking --> Cancelled
    OnHold --> Cancelled
    Closed --> [*]
    Cancelled --> [*]
```

> Treo tay được từ `Confirmed`, `Awaiting Stock`, `Ready to Fulfill`, `Picking`, `Partially Fulfilled`, `Packed`. Gỡ treo quay về đúng trạng thái trước đó. Sơ đồ chỉ vẽ nhánh treo tín dụng và *(✅ 2026-12-01)* nhánh treo `DELIVERY_FAILED` của hàng hoàn không do lỗi hãng (§4.15) để dễ đọc; treo `DELIVERY_FAILED` đặt khi kho xác nhận phiếu nhập hàng hoàn, không gỡ tay mà gỡ khi Sale quyết định ca đang mở cuối cùng, và trạng thái sau đó theo quyết định (⚠️ D58 điểm D).

> ⚠️ Giả định: Quản lý kho sửa tay được `Delivered` → `Delivery Failed` (và ngược lại) khi hãng báo sai và đơn **chưa hoàn tất**, bắt buộc lý do; mốc giao hàng của đợt `AFTER_DELIVERY` ([15](../15-payment/README.md)) tính lại theo kết quả mới ([09](../../warehouse/09-shipping/README.md) §4.3 bước 5, §5.1). Xem [open-questions E17](../../open-questions/README.md).

### 5.2. Trạng thái đơn khách thấy trên cổng

| Khách thấy | Gồm trạng thái nội bộ |
|------------|------------------------|
| Chờ ký hợp đồng | `Pending Contract` |
| Chờ thanh toán | `Pending Payment` |
| Đang xem xét | `On Hold` (hiện "chờ duyệt tín dụng" nếu treo vì tín dụng chưa quyết) |
| Đã xác nhận | `Confirmed` |
| Đang chờ hàng | `Awaiting Stock` |
| Đang chuẩn bị | `Ready to Fulfill`, `Picking`, `Partially Fulfilled`, `Packed` |
| Đang giao | `Shipped`, `Delivery Failed` |
| Đã giao | `Delivered`, `Completed`; `Closed` nếu từng hoàn tất |
| Đã huỷ | `Cancelled` |
| Trả hàng | `Return Requested`, `Returned`, `Refunded`, `Partially Refunded`; `Closed` nếu chưa từng hoàn tất |

Đơn `Draft` không hiện cho khách. Ngoài trạng thái, cổng hiển thị cho khách:

- **hợp đồng** của đơn (bản gửi ký / bản đã ký — [14](../14-cart-and-order/README.md));
- **lịch giao** *(✅ Đã chốt 2026-11-07)* — các đợt giao với **cửa sổ giao hiệu lực** (đánh dấu đợt đã dời kèm cửa sổ ban đầu), số thùng từng SKU, **tình trạng từng đợt** (chờ hàng / sẵn sàng / đang giao / đã giao / đã đóng — §5.5); *(✅ 2026-11-29)* **ngày giao xong** của đợt đã giao, và dưới mỗi đợt là **các đợt thanh toán gắn đợt đó** — "trả trước khi nhận đợt này: đã trả / chưa trả đủ", "trả sau khi nhận: hạn ngày …" (BR-37; [15](../15-payment/README.md) §4.8); khách **không** thấy số thùng đang giữ cho đợt hay số tiền còn phải thu trước bàn giao tính theo đợt (chỉ nhân viên);
- **địa chỉ giao** hiện hành — sau phụ lục đổi địa chỉ là địa chỉ mới (§4.7 bước 25a, *✅ 2026-11-29*);
- **các đợt thanh toán** và thông tin chuyển khoản từng đợt ([15](../15-payment/README.md));
- **tình trạng giao** của đơn: chưa giao / đang giao / giao một phần / giao thất bại / đã giao / đã trả; *(✅ 2026-12-01)* khi có hàng hoàn chờ Sale quyết định, đơn hiện **giao thất bại** — hệ thống không tự nhắn khách, Sale liên hệ khách (§4.15 bước 64);
- **theo dõi giao hàng** *(✅ Đã chốt 2026-11-05)* — từ khi đơn `Shipped`, **theo từng xe** chở hàng của đơn (đơn đi nhiều xe thì hiện từng xe): **tên hãng vận chuyển**, **mã vận đơn**, **biển số xe**, và **các mốc hành trình** (đã lấy hàng, đang giao) kèm thời điểm, cùng kết quả giao của đơn. Mốc hành trình do Quản lý kho ghi theo chuyến khi hãng báo lại ("đã giao" là kết quả giao, không phải mốc); hãng không báo thì không có mốc *(Quyết định 02/12/2026)*. Khách **không xem file vận đơn / biên bản giao nhận (POD)** — cần thì xin Sale qua [chat](../16-sales-chat/README.md) (BR-27);
- **hoá đơn** *(✅ Đã chốt 2026-11-06)* — các hoá đơn đã phát hành của đơn, mỗi lần giao thành công một hoá đơn, kèm hoá đơn điều chỉnh / thay thế (nếu có): số, ký hiệu, ngày lập, tổng có thuế, tải **XML / PDF** ([21](../21-e-invoice/README.md) §5.2);
- **tình trạng hàng** từng dòng: có sẵn / đang chờ sản xuất / **chờ duyệt mẫu in** / đã nhập kho;
- **thiếu thùng** *(✅ Đã chốt 2026-11-28)* — khi có thẻ "Đơn thiếu N thùng" đang hiệu lực (§4.14): đợt giao, SKU và số thùng thiếu, ba hướng (*✅ Chốt lại 2026-11-29*, không có huỷ đơn) kèm hệ quả tiền / ngày, nút chọn (cùng thao tác như trên thẻ trong chat); sau khi chọn: hướng đã chọn và "Sale đã thực hiện" khi xong. Không hiện mã lý do treo hay ghi chú nội bộ;
- **các thao tác khách được làm lúc này**: duyệt mẫu in / yêu cầu in lại, **chọn hướng xử lý thiếu thùng**, gửi yêu cầu huỷ, gửi yêu cầu trả hàng, mở chat với Sale.

### 5.3. Đơn sản xuất (Production Order)

| Trạng thái | Ý nghĩa | Chuyển tiếp cho phép | Ai thực hiện |
|------------|---------|----------------------|--------------|
| `Draft` | Điều phối sản xuất đang lập cho phần thiếu của một đơn `Confirmed` — hoặc Đơn sản xuất bù (§4.13) | → `Sent` (gửi — hệ thống kiểm file in, xuất phiếu, gửi qua kênh kết nối), → `Cancelled` | Điều phối sản xuất |
| `Pending Approval` | *Chỉ còn trong lịch sử* (✅ Chốt lại 2026-11-20): chờ Sales Manager duyệt, khi còn bước duyệt. Không còn chuyển vào hay ra; các Đơn sản xuất đang chờ duyệt lúc bỏ bước duyệt được đưa về `Draft` | — | — |
| `Sent` | Đã gửi đơn vị sản xuất, chờ xác nhận nhận đơn | → `Accepted`, → `In Production` (hàng về khi không cần duyệt mẫu in), → `Cancelled` | Điều phối sản xuất / Hệ thống (nhập kho) |
| `Accepted` | Đơn vị sản xuất đã xác nhận nhận đơn và ngày hoàn thành dự kiến | → `Sample Pending` (cần duyệt mẫu in — Điều phối sản xuất tải mẫu vòng 1), → `In Production` (không cần duyệt mẫu in), → `Cancelled` | Điều phối sản xuất / Hệ thống (nhập kho) |
| `Sample Pending` | Đang duyệt mẫu in: các vòng mẫu, chờ khách duyệt; chưa in hàng loạt | → `In Production` (khách duyệt mẫu), → `Cancelled` (bắt buộc lý do) | Khách / Điều phối sản xuất (vòng mẫu, huỷ) |
| `In Production` | Đang sản xuất hàng loạt; không huỷ được | → `Partially Received`, → `Received`, → `Closed` (đơn vị sản xuất dừng hẳn khi chưa giao gì) | Điều phối sản xuất / Hệ thống (nhập kho) |
| `Partially Received` | Đã nhập kho một phần (một số thùng) | → `Received`, → `Closed` (đóng thiếu) | Hệ thống (nhập kho) / Điều phối sản xuất (đóng thiếu) |
| `Received` | Đã nhập đủ mọi dòng | *(cuối)* | Hệ thống |
| `Cancelled` | Huỷ trước khi in hàng loạt, bắt buộc lý do | *(cuối)* | Điều phối sản xuất (hệ thống khi huỷ đơn bán / đóng phần còn lại) |
| `Closed` | Đóng thiếu, hoặc dừng khi chưa nhận gì; bắt buộc lý do | *(cuối)* | Điều phối sản xuất (hệ thống khi đóng phần còn lại) |

```mermaid
stateDiagram-v2
    state "Sample Pending" as SamplePending
    state "In Production" as InProduction
    state "Partially Received" as PartiallyReceived

    [*] --> Draft: Điều phối sản xuất lập cho phần thiếu / bù hàng lỗi
    Draft --> Sent: Điều phối sản xuất gửi, hệ thống gửi phiếu
    Sent --> Accepted: Đơn vị sản xuất xác nhận, ngày dự kiến
    Accepted --> SamplePending: Cần duyệt mẫu in, tải mẫu vòng 1
    SamplePending --> SamplePending: Khách yêu cầu in lại, vòng mới
    SamplePending --> InProduction: Khách duyệt mẫu
    Accepted --> InProduction: Không cần duyệt mẫu, bắt đầu sản xuất
    Sent --> InProduction: Hàng về khi không cần duyệt mẫu
    InProduction --> PartiallyReceived: Nhập kho một phần
    InProduction --> Received: Nhập kho đủ
    PartiallyReceived --> Received: Nhập nốt
    PartiallyReceived --> Closed: Đóng thiếu (lý do)
    InProduction --> Closed: Dừng sản xuất, chưa nhận gì (lý do)
    Draft --> Cancelled
    Sent --> Cancelled: Chưa in hàng loạt (lý do)
    Accepted --> Cancelled: Chưa in hàng loạt (lý do)
    SamplePending --> Cancelled: Chưa in hàng loạt (lý do)
    Received --> [*]
    Closed --> [*]
    Cancelled --> [*]
```

### 5.4. Yêu cầu huỷ (Cancellation request)

| Trạng thái | Ý nghĩa | Chuyển tiếp cho phép | Ai thực hiện |
|------------|---------|----------------------|--------------|
| `Pending` | Khách đã gửi, chờ quyết | → `Approved`, → `Rejected`, → `Expired` | Khách tạo |
| `Approved` | Đã duyệt; đơn bị huỷ (kèm phí nếu có) | *(cuối)* | Sale |
| `Rejected` | Từ chối, có lý do | *(cuối)* | Sale |
| `Expired` | Đơn đã tới mức không huỷ được, hoặc đã bị huỷ theo đường khác | *(cuối)* | Hệ thống |

```mermaid
stateDiagram-v2
    [*] --> Pending: Khách gửi yêu cầu
    Pending --> Approved: Duyệt → huỷ đơn
    Pending --> Rejected: Từ chối + lý do
    Pending --> Expired: Đơn đã Packed / đã huỷ
    Approved --> [*]
    Rejected --> [*]
    Expired --> [*]
```

### 5.5. Đợt giao (Delivery batch) — trạng thái hiển thị

Đợt giao là một phần của **lịch giao** trong hợp đồng ([14](../14-cart-and-order/README.md) BR-23), **không phải chứng từ riêng**: trạng thái dưới đây do hệ thống **tính ra** từ hàng đã giữ, shipment và kết quả giao, không ai chuyển tay *(✅ Đã chốt 2026-11-07)*.

| Trạng thái | Ý nghĩa | Chuyển tiếp cho phép | Ai thực hiện |
|------------|---------|----------------------|--------------|
| Chờ hàng (`Awaiting Stock`) | Thùng giữ cho đợt chưa đủ (đợt sớm hơn được tính trước) | → Sẵn sàng; → Đã đóng | Hệ thống (giữ hàng, nhập kho theo Đơn sản xuất) |
| Sẵn sàng (`Ready`) | Đã giữ đủ thùng cho đợt, chưa bàn giao thùng nào | → Đang giao; → Chờ hàng (thùng bị loại / hàng giữ bị nhả) | Hệ thống |
| Đang giao (`In Delivery`) | Đã bàn giao ít nhất một thùng của đợt, chưa giao thành công hết | → Đã giao; → Đã đóng (đóng phần còn lại) | Hệ thống (09) |
| Đã giao (`Delivered`) | Mọi thùng của đợt đã giao thành công | *(cuối)* | Hệ thống (09) |
| Đã đóng (`Closed`) | Phần chưa giao của đợt bị đóng (đóng phần còn lại / huỷ đơn) | *(cuối)* | Hệ thống theo thao tác của Sale |

Cờ **Trễ** (`DELIVERY_LATE` — §4.12) gắn thêm cho đợt chưa bàn giao hết khi đã qua ngày kết thúc cửa sổ giao.

*(✅ 2026-12-01)* Đợt có chuyến **hoàn về không do lỗi hãng** vẫn **Đang giao** trong lúc chờ Sale quyết định và trong lúc giao lại (đợt sau của đơn không release trong lúc chờ, và với giao lại riêng — tới khi chuyến giao lại bàn giao; §4.15) (kể cả khi hàng hoàn đi kèm chuyến của đợt sau — hàng đó vẫn tính cho đợt của nó); đợt chỉ **Đã giao** khi chuyến chở hàng hoàn **`Delivered`** — **không** tính lúc bàn giao, không tính khi chuyến đó lại hoàn về *(✅ 2026-12-01 theo backend)* — hoặc **Đã đóng** khi Sale chấm dứt (§4.15). Chuyến hoàn về không do lỗi hãng **không** làm đợt được tính là xong. Hàng của chuyến hoàn về **không** đi cùng chuyến đang release thì không tính là thiếu của chuyến đó (không làm chuyến thành giao một phần).

**Ba cách xem đợt giao và đợt thanh toán gắn kèm** *(✅ Đã chốt 2026-11-29)* — cùng trạng thái trên, cùng các đợt thanh toán gắn đợt giao ([15](../15-payment/README.md) §4.8, BR-37):

| Người xem | Thấy gì |
|-----------|---------|
| **Khách** (trang đơn trên cổng — §5.2) | Nhãn trạng thái và ngày giao xong của từng đợt giao; dưới mỗi đợt: các đợt thanh toán gắn đợt đó, đã trả chưa, hạn trả. Không có số thùng đang giữ, không có số tiền còn phải thu trước bàn giao tính theo đợt |
| **Sale** (tab giao hàng của đơn) | Cột **"Thanh toán của đợt"**: đợt `BEFORE_DELIVERY` chưa thu đủ thì ghi **"đang chặn bàn giao"**, nêu đợt thanh toán và số còn thiếu ([15](../15-payment/README.md) BR-08) |
| **Kế toán** (danh sách đợt thanh toán) | Đợt thanh toán gắn đợt giao hiện **"Đợt giao N: đã giao ngày … / chưa giao"**; lọc được **"đã giao, chưa thu"** |

### 5.6. Thẻ "Đơn thiếu N thùng" (Shortage choice card) *(✅ Đã chốt 2026-11-28)*

Thẻ thuộc đơn bán (§4.14), hiện trong hội thoại của khách ([16](../16-sales-chat/README.md)) và trên trang đơn. Mỗi đợt giao của đơn chỉ có một thẻ `Sent` / `Answered`.

| Trạng thái | Ý nghĩa | Chuyển tiếp cho phép | Ai thực hiện |
|------------|---------|----------------------|--------------|
| `Sent` — Chờ khách chọn | Sale đã gửi; khách chưa chọn | → `Answered`, → `Superseded`, → `Expired` | Sale gửi |
| `Answered` — Khách đã chọn | Khách đã chọn một hướng (bằng chứng); chờ Sale thực hiện | → `Executed`, → `Superseded`, → `Expired` | Khách |
| `Executed` — Đã thực hiện | Thao tác cuối của hướng đã chạy (hướng giao một phần: đã đóng phần còn lại) | *(cuối)* | Sale |
| `Superseded` — Đã thay bằng thẻ mới | Sale gửi thẻ mới cho cùng đợt (số thùng thiếu đổi, hoặc khách chọn lại) | *(cuối)* | Hệ thống (khi Sale gửi thẻ mới) |
| `Expired` — Hết hiệu lực | Không còn thiếu (phân bổ lại được), đơn đã huỷ / đóng phần còn lại bằng đường khác, hoặc Sale đã xử lý không qua thẻ | *(cuối)* | Hệ thống |

```mermaid
stateDiagram-v2
    [*] --> Sent: Sale gửi thẻ
    Sent --> Answered: Khách chọn một hướng
    Answered --> Executed: Sale bấm Thực hiện, thao tác cuối xong
    Sent --> Superseded: Sale gửi thẻ mới cho cùng đợt
    Answered --> Superseded: Sale gửi thẻ mới cho cùng đợt
    Sent --> Expired: Hết thiếu / đơn huỷ, đóng / Sale xử lý không qua thẻ
    Answered --> Expired: Hết thiếu / đơn huỷ, đóng / Sale xử lý không qua thẻ
    Executed --> [*]
    Superseded --> [*]
    Expired --> [*]
```

### 5.7. Ca giao thất bại (Delivery failure case) *(✅ Đã chốt 2026-12-01 — [open-questions D58](../../open-questions/README.md))*

Ca thuộc đơn bán (§4.15), mở cho **một shipment hoàn về không do lỗi hãng** (mọi lý do trừ `LOST`, `DAMAGED` — kể cả `OTHER` và không có lý do) khi hãng báo hoàn hàng. Hàng hoàn do hãng không chờ Sale quyết định (luật cũ — §4.6 bước 20). Một đơn có thể có nhiều ca; đơn gỡ treo khi ca đang mở cuối cùng được quyết. Sale thấy ca trong mục "giao thất bại chưa quyết" của trang việc ([00 §2.6](../../00-system-overview/README.md)) và trên trang đơn.

| Trạng thái | Ý nghĩa | Chuyển tiếp cho phép | Ai thực hiện |
|------------|---------|----------------------|--------------|
| `Open` — Chờ Sale quyết định | Hãng đã báo hoàn hàng — Sale thấy ca trong lúc hàng đang trên đường về; đợt sau của đơn không release; kho xác nhận phiếu nhập hàng hoàn thì hàng vào `QUARANTINE` và đơn treo `DELIVERY_FAILED`; tiền chưa động. Quá N ngày kể từ khi kho xác nhận phiếu → nhắc Sale; không tự hết hạn | → `Redelivery` (chỉ sau khi kho xác nhận phiếu), → `Cancelled` (từ lúc mở) | Hệ thống mở (khi hãng báo hoàn hàng) |
| `Redelivery` — Đang giao lại | Sale ghi nguyên nhân thực tế và **giao lại riêng** hoặc **giao kèm đợt sau**, kèm **phí giao lại** (chưa thuế, 0 được; ~~số gợi ý và~~ số nhập được lưu — bỏ gợi ý, Quyết định 02/12/2026; thuế suất ngày quyết định cố định trên ca); chuyến chở hàng hoàn chờ đủ hàng, release, lấy hàng, kiểm thùng, bàn giao | → `Redelivered`; → `Open` (Sale **rút quyết định trước khi release** — đơn treo lại, không thu gì); → `Cancelled` (chấm dứt trước khi bàn giao, kể cả khi đã lấy hàng — hàng chưa rời kho thì cất lại; không có phí giao lại) | Sale |
| `Redelivered` — Đã giao lại | Chuyến chở hàng hoàn đã bàn giao cho hãng; kết quả giao của chuyến đi theo vòng đời shipment ([09](../../warehouse/09-shipping/README.md) §5.1). **Khoản phí giao lại** (nếu > 0) **đến hạn khi chuyến `Delivered`**; chuyến hoàn về lần nữa thì theo nguyên nhân Sale ghi trên ca mới; bị **bỏ** khi hãng làm thất lạc / hư hỏng, đơn đã chấm dứt, nguyên nhân không phải của khách, hoặc lần giao bị sửa thành thất bại không do khách *(chốt lại 2026-12-01 theo backend — thay "mở khi bàn giao")*; chuyến đó thất bại lần nữa → **ca mới** | *(cuối)* | Hệ thống (bàn giao) |
| `Cancelled` — Đã chấm dứt | Sale ghi **chấm dứt** kèm **căn cứ** (thoả thuận / thông báo): phần chưa giao của đơn bị đóng (kể cả hàng hoàn còn trên đường về), phí huỷ theo điều khoản huỷ (0 được) trừ vào tiền đã trả, thừa hoàn, thiếu thành khoản phí huỷ ([15](../15-payment/README.md) §4.6 bước 19a); mọi treo bị tạm dừng được gỡ; thùng hoàn về thành tồn tự do của SKU riêng của khách | *(cuối)* | Sale |

```mermaid
stateDiagram-v2
    [*] --> Open: Hãng báo hoàn hàng, không do lỗi hãng
    Open --> Open: Kho nhận hàng hoàn, đơn treo DELIVERY_FAILED
    Open --> Open: Quá N ngày từ khi hàng về kho, nhắc Sale
    Open --> Redelivery: Hàng đã về kho, Sale ghi giao lại riêng / giao kèm đợt sau, nhập phí giao lại
    Redelivery --> Open: Sale rút quyết định trước khi release, đơn treo lại
    Open --> Cancelled: Sale ghi chấm dứt, thoả thuận hoặc thông báo, nhập phí huỷ
    Redelivery --> Redelivered: Chuyến chở hàng hoàn bàn giao
    Redelivery --> Cancelled: Chấm dứt trước khi bàn giao, hàng đã lấy cất lại
    Redelivered --> [*]
    Cancelled --> [*]
```

Khoản phí giao lại của ca `Redelivered` đến hạn khi chuyến `Delivered`; chuyến hoàn về lần nữa thì theo nguyên nhân Sale ghi trên ca mới (của khách → đến hạn); bị bỏ khi chuyến thất lạc, hư hỏng, đơn đã chấm dứt, nguyên nhân không phải của khách, hoặc lần giao bị sửa thành thất bại không do khách (§4.15 bước 64a). Rút quyết định (`Redelivery` → `Open`) nhả phần hàng giữ vượt nhu cầu của ca; N ngày vẫn tính từ ngày hàng về.

---

## 6. Ràng buộc nghiệp vụ (Business Rules) & Edge case

### Business rules

- **BR-01:** Trạng thái đơn là **hợp nhất** từ các module thực thi. Chỉ chuyển theo bảng §5.1 (cả ứng dụng lẫn cơ sở dữ liệu cùng chặn).
- **BR-02:** Đơn chỉ được chọn kho xuất, giữ hàng và chuyển cho kho khi `Confirmed`: hợp đồng `Signed`, mọi đợt `ON_SIGNING` đã thu đủ, không bị treo tín dụng. *(✅ Đã chốt 2026-11-28)* `Customer Signed` mới là khách đã ký, chờ công ty ký; chưa xác nhận đơn, chưa sinh đợt thanh toán. Công ty ký sau hoặc Sale ghi nhận file hai bên đã ký mới đưa hợp đồng tới `Signed` ([14](../14-cart-and-order/README.md) BR-14, BR-15).
- **BR-03:** Không release cho kho khi đơn `On Hold` hoặc chưa giữ đủ thùng cho phần sẽ xuất. Release do Quản lý kho của kho xuất thực hiện. *(✅ 2026-12-01 — D58, theo backend)* Cũng không release khi đơn còn **hàng hoàn chờ Sale quyết định** (từ lúc hãng báo hoàn hàng), hoặc hàng giao lại **đã release mà chưa bàn giao**; chuyến giao lại riêng không release khi một đợt của đơn đã release mà chưa bàn giao (BR-38).
- **BR-04:** Đơn `Awaiting Stock` phải luôn có ít nhất một **Đơn sản xuất** đang mở đã gửi (`Sent` / `Accepted` / `Sample Pending` / `In Production` / `Partially Received`) cho phần thiếu **của đợt giao kế tiếp**.
- **BR-05:** **Đơn sản xuất chỉ phát sinh từ đơn bán**, do **Điều phối sản xuất lập** (quyền "Lập Đơn sản xuất" — [00 §2.3](../../00-system-overview/README.md)) cho phần thiếu sau khi đã kiểm tồn SKU riêng tại kho xuất (hàng dư, hàng trả). Đầu đơn có đơn bán liên quan, **đúng một đợt giao** của lịch giao (một đợt có thể có nhiều Đơn sản xuất), khách, đơn vị sản xuất (từ danh mục), **kho nhận = kho xuất của đơn bán**, ngày cần hàng, người lập, người gửi. Dòng là SKU riêng của khách của đơn, **số thùng** nguyên ≥ 1 (kèm số cái / thùng, tổng số cái, quy cách thùng), yêu cầu đóng thùng / dán nhãn, và bắt buộc đính kèm **design snapshot và file mô tả thiết kế** chốt khi bản thiết kế được duyệt ([12](../12-product-design/README.md)). Đơn sản xuất **bù** (BR-31) cũng gắn đơn bán và theo cùng quy tắc.
- **BR-06:** Đơn sản xuất chỉ **huỷ** khi chưa in hàng loạt (`Draft` / `Sent` / `Accepted` / `Sample Pending`); chỉ **đóng** từ `In Production` (dừng hẳn, chưa nhận gì) hoặc `Partially Received` (đóng thiếu); cả hai bắt buộc lý do, do Điều phối sản xuất thực hiện (hệ thống tự huỷ / đóng khi đơn bán bị huỷ / đóng phần còn lại). `Received` do hệ thống chuyển khi nhập đủ.
- **BR-07:** Hàng nhập theo Đơn sản xuất được **giữ cho đơn liên quan**. Đơn đó đã huỷ / đóng phần còn lại thì các thùng thành **hàng dư** — tồn khả dụng của SKU riêng tại kho đó, chỉ khách sở hữu được báo giá / đặt.
- **BR-08:** Quản lý kho quyết định dùng **khu chờ xuất** cho đơn; tồn tại `STAGING` đã gắn đơn, không khả dụng cho đơn khác. Lấy về `STAGING` chưa trừ tồn (phân bổ vẫn `Held`); chỉ khi **chuyển cả tác vụ sang khu xuất hàng** mới trừ tồn (`Consumed`). Đơn `Awaiting Stock` chỉ tạo tác vụ lấy hàng đích `STAGING`, hoặc khi được giao một phần.
- **BR-09:** Huỷ đơn sau khi đã có tác vụ kho phải **đảo ngược có kiểm soát** (put-back nguyên thùng kể cả ở `STAGING`, huỷ nhãn giao hàng, huỷ Đơn sản xuất chưa in hàng loạt, nhả giữ hàng), không để tồn / tiền "treo".
- **BR-10:** Mọi thay đổi đơn ảnh hưởng tiền phải sinh dòng tương ứng ở [Payment](../15-payment/README.md); tổng thu − tổng hoàn = giá trị thực nhận của đơn.
- **BR-11:** **Không tính phí huỷ khi đơn vị sản xuất chưa in hàng loạt** (chưa có Đơn sản xuất nào của đơn tới `In Production`): hoàn toàn bộ. Sau đó chỉ **nhân viên** huỷ được, có thể tính phí theo % tiền đã thu, hoặc số tiền thoả thuận ≤ tổng đơn kèm lý do và chi tiết. Tiền khách trả trước khi nhận hàng (kể cả đợt `ON_SIGNING`) là **khoản thanh toán trước**, không phải tiền đặt cọc; quy tắc này được in thành điều khoản huỷ trong hợp đồng — sau mốc in hàng loạt là thoả thuận chấm dứt khi bên bán đồng ý, không phải chế tài phạt ([14](../14-cart-and-order/README.md) §4.3 bước 13; *✅ Đã chốt 2026-11-25*).
- **BR-12:** **Mốc huỷ là thùng đầu tiên dán nhãn giao hàng.** Khách gửi yêu cầu huỷ tới trước mốc này; từ khi một thùng của đơn đã được kiểm & dán nhãn giao hàng (hoặc đã bàn giao) thì không huỷ, chỉ trả hàng — khớp [08](../../warehouse/08-packing/README.md) BR-04, không có ngoại lệ.
- **BR-13:** Huỷ luôn có **mã lý do**. Khách chỉ dùng `CUSTOMER_REQUEST` / `DUPLICATE_ORDER` / `OTHER`. `OTHER` bắt buộc ghi chú.
- **BR-14:** Mỗi đơn chỉ có **một yêu cầu huỷ đang chờ**. Yêu cầu không còn quyết được thì tự `Expired`, không treo vô thời hạn.
- **BR-15:** Đơn chỉ giao **thiếu trong một đợt giao** khi Sale **cho phép giao một phần** cho đơn đó; quyết định khoá từ khi `Shipped`. Giao nhiều đợt theo **lịch giao** của hợp đồng không cần quyết định này (BR-29).
- **BR-16:** **Mọi đơn giao nguyên chuyến** — thuê nguyên xe tải / container của hãng vận chuyển, đi qua kế hoạch xếp hàng 3D ([09](../../warehouse/09-shipping/README.md)); không có bước chọn cách giao, khách không chọn hình thức giao hay hãng. Địa chỉ giao chỉ đổi được tới khi dán nhãn giao hàng cho thùng đầu tiên của đơn ([08](../../warehouse/08-packing/README.md) BR-04) *(✅ Đã chốt 2026-11-05)*.
- **BR-17:** Treo tay bắt buộc mã lý do (`OTHER` kèm ghi chú). Gỡ treo bắt buộc ghi chú. Treo vì tín dụng chỉ gỡ qua kế toán. Treo vì thanh toán chỉ gỡ khi tiền đã đủ lại. *(✅ 2026-12-01)* Treo `DELIVERY_FAILED` do **hệ thống** đặt khi kho xác nhận phiếu nhập hàng hoàn không do lỗi hãng và chỉ gỡ khi Sale **ghi quyết định** cho ca đang mở cuối cùng (BR-38) — không gỡ tay. Treo khác đang có hoặc phát sinh trong lúc đó **bị tạm dừng**, không bị gỡ: quyết giao lại → khôi phục lần lượt từng cái; chấm dứt → gỡ hết cùng ca *(chốt lại 2026-12-01 theo backend — thay "thay treo khác đang có")*.
- **BR-18:** Hàng trả và hàng hãng hoàn về (RTO) **luôn** nhập lại kho xuất qua [Receipt](../../warehouse/03-receipt/README.md) bằng **phiếu nhập loại Hàng hoàn** (tham chiếu shipment / yêu cầu trả; chỉ nhận thùng thuộc đơn) vào khu `QUARANTINE` trước khi xử lý / hoàn tiền; Quản lý kho quyết định gỡ cách ly hoặc ghi giảm có duyệt ([20](../../warehouse/20-inventory-control/README.md)). Sản phẩm in theo thiết kế chỉ đổi / trả khi lỗi sản xuất. *(✅ Chốt lại 2026-12-01)* Hàng hãng hoàn về **không do lỗi hãng**: phiếu chỉ nhập hàng, không dẫn tới hoàn tiền — Sale quyết định theo BR-38.
- **BR-19:** Đơn `Completed` / `Closed` là bất biến về nội dung; khiếu nại sau đó xử lý bằng chứng từ mới.
- **BR-20:** Tự hoàn tất khi hết **thời hạn khiếu nại / đổi trả** kể từ giao, khi mọi đợt đã thu đủ và không có yêu cầu trả. Thời hạn ghi trên **từng hợp đồng**, mặc định theo cấu hình (**7 ngày**), không để trống; PDF hợp đồng in đúng số ngày này, đổi trả và tự hoàn tất dùng cùng số đó ([14](../14-cart-and-order/README.md) §4.3 bước 13; *✅ Đã chốt 2026-11-25*); tự đóng sau **30 ngày**. Chạy mỗi đêm.
- **BR-21:** **Chỉ xuất nguyên thùng, tính theo số thùng.** Giữ hàng, phân bổ, lấy hàng, put-back đều theo thùng (LPN); không mở thùng, không lấy lẻ. Mọi thùng đúng số cái chuẩn của SKU, nên phân bổ cho dòng đơn N thùng = **chọn đủ N thùng** của SKU tại kho xuất (ưu tiên **FIFO** theo ngày nhập); thiếu thùng thì phần thiếu đi Đơn sản xuất (§4.2).
- **BR-22:** **Mỗi đơn bán có đúng một kho xuất**, Sale chọn khi `Confirmed`; hệ thống gợi ý, **ưu tiên kho đang có đủ hàng** của các SKU trong đơn, rồi tới kho còn chỗ cho phần phải sản xuất *(✅ Đã chốt 2026-11-05)*. Chỉ giữ hàng có sẵn **tại kho xuất**; hàng dư của khách ở kho khác không dùng cho đơn đó. **Mọi Đơn sản xuất của đơn có kho nhận = kho xuất**; đơn vị sản xuất phải giao đúng kho nhận. **Không bao giờ tách giao từ hai kho**; đơn vẫn giao nhiều đợt (giao một phần) từ cùng kho xuất. Kho xuất chỉ đổi được khi đơn chưa có hàng giữ và chưa có Đơn sản xuất từ `Sent` trở đi (✅ đã chốt 2026-11-05, §4.2). *(✅ 2026-11-29)* Sale chọn qua **hộp chọn kho gọn** (không bảng m³); đổi kho thì ước tính tải hiện hành của đơn hết hiệu lực (BR-35).
- **BR-23:** **Điều phối sản xuất gửi Đơn sản xuất, không có bước duyệt** *(✅ Chốt lại 2026-11-20 — thay "chỉ gửi sau khi được duyệt; người duyệt ≠ người lập; quyền Duyệt Đơn sản xuất mặc định gán Sales Manager; trả lại bắt buộc lý do")*. Điều phối sản xuất gửi Đơn sản xuất `Draft` thẳng cho đơn vị sản xuất → `Sent`, kể cả đơn mình lập. Khi gửi, hệ thống làm đủ những gì bước duyệt cũ làm: kiểm lại file mô tả thiết kế (không khớp → chặn), xuất phiếu và gửi qua kênh kết nối, cảnh báo sức chứa (BR-25), đơn bán → `Awaiting Stock`, báo Quản lý kho của kho nhận; và **báo Sales Manager** mỗi lần gửi. Đơn vị sản xuất ở ngoài hệ thống, không duyệt / nhận / từ chối gì trong hệ thống: Điều phối sản xuất thoả thuận trước rồi gửi, ghi nhận nhận đơn bằng tay (§4.3 bước 8). Đơn vị sản xuất rút lui sau khi đã gửi → **huỷ** kèm lý do và lập Đơn sản xuất mới; không quay về `Draft` (phiếu đã gửi là duy nhất, mã Đơn sản xuất là mã lô in trên QR — một lô không thể mang hai đơn vị sản xuất).
  **Vì sao bỏ bước duyệt.** Kiểm tra "bốn mắt" để chặn các rủi ro dưới đây; nay mỗi rủi ro đã được **dữ liệu chặn**, chặt hơn một người đọc lại:
  - *Đặt sản xuất nhiều hơn cần* — số thùng không vượt phần đợt giao còn thiếu sau khi trừ hàng đã giữ và các Đơn sản xuất đang mở (§4.3 bước 6, §4.12).
  - *Sai thiết kế / sai file in* — dòng mang design snapshot khách đã chốt; mọi file in được kiểm lại checksum lúc gửi ([12](../12-product-design/README.md)).
  - *Không có nhu cầu thật* — chỉ lập từ đợt giao của đơn bán đã ký hợp đồng (BR-05).
  - *Cam kết tiền không đúng thẩm quyền* — Đơn sản xuất không ghi tiền (✅ chốt lại 2026-11-19, BR-31).
  - *Hàng về trễ* — cảnh báo `AT_RISK` so ngày hoàn thành dự kiến với ngày cần hàng (§4.12, BR-30).

  Người duyệt không còn gì để kiểm: chỉ là con dấu và thêm độ trễ (càng tệ mỗi lần đơn vị sản xuất đổi ý). Kiểm soát chuyển từ **trước** (cửa duyệt) sang **sau** (truy vết): ai gửi gì cho đơn vị sản xuất nào, lúc nào (nhật ký, lịch sử trạng thái, phiếu đúng như đã gửi); Sales Manager được báo mỗi lần gửi và xem được mọi Đơn sản xuất. `Pending Approval` và người duyệt chỉ còn trong lịch sử (§5.3). Xem [open-questions B46](../../open-questions/README.md).
- **BR-24:** **Duyệt mẫu in.** Cờ "cần duyệt mẫu in" do Điều phối sản xuất bật / tắt theo từng Đơn sản xuất; **mặc định bật** khi có SKU sản xuất lần đầu; tắt khi mặc định bật thì bắt buộc lý do. Có cờ thì Đơn sản xuất chỉ sang `In Production` khi **khách duyệt mẫu**, và chưa nhập kho theo đơn đó được trước khi mẫu được duyệt. Mỗi vòng mẫu ghi số vòng, ảnh / video, ngày gửi mẫu vật, kết quả, lý do in lại (`PRINT_DEFECT` / `CUSTOMER_CHANGE`). Vòng in lại `PRINT_DEFECT` không tính vào **số lần in mẫu miễn phí** của hợp đồng ([14](../14-cart-and-order/README.md)); vượt số lần miễn phí → **cảnh báo** Điều phối sản xuất và Sale, không chặn. Điều phối sản xuất tải mẫu, mở vòng và phân loại lý do; Sale gửi thẻ duyệt mẫu cho khách.
- **BR-25:** **Cảnh báo sức chứa.** Khi Sale chọn kho xuất hoặc Điều phối sản xuất lập Đơn sản xuất, **và khi Điều phối sản xuất gửi** (tính lại tại thời điểm gửi — *✅ Chốt lại 2026-11-20; trước đây khi Sales Manager duyệt*), hệ thống hiện **còn trống dự kiến**, **chờ duyệt** và **còn trống nếu duyệt hết** của kho ([06](../../warehouse/06-warehouse-map-slotting/README.md) §4.6); thể tích Đơn sản xuất (số thùng × thể tích thùng) vượt → **cảnh báo**, không chặn. *(✅ Chốt lại 2026-11-29)* Với **Sale**, hệ thống không hiện các con số m³ mà chỉ hiện cảnh báo "Kho có thể không đủ chỗ — hỏi Điều phối sản xuất trước khi chọn" trong hộp chọn kho (§4.2 bước 2); Sale không xem bảng sức chứa kho. Đơn sản xuất được gửi thì thông báo Quản lý kho của kho nhận. Hàng về mà kho đầy → nhận vào khu tạm `OVERFLOW`, cất lên bin khi có chỗ.
- **BR-26:** **Ngày giao khách yêu cầu** của dòng đơn cố định từ lúc đơn được tạo (chép từ báo giá — [14](../14-cart-and-order/README.md) BR-19); hệ thống không có thao tác đổi ngày này trên đơn đã tạo. Khi Điều phối sản xuất lập Đơn sản xuất, **ngày cần hàng** mặc định = **ngày bắt đầu cửa sổ giao** của đợt giao mà Đơn sản xuất gắn (*cập nhật 2026-11-07*). ✅ Đã chốt 2026-11-05: người lập (nay Điều phối sản xuất) chỉnh được ngày cần hàng khi Đơn sản xuất còn `Draft` — xem [open-questions B33](../../open-questions/README.md). Đơn vị sản xuất trễ so với ngày cần hàng → **cảnh báo trễ** (BR-30); Sale báo khách và dời cửa sổ giao nếu khách đồng ý (BR-28) *(Quyết định PROD-DUE 02/11/2026)*.
- **BR-27:** **Kết quả giao & theo dõi giao hàng** *(✅ Đã chốt 2026-11-05)*. `Delivered` / `Delivery Failed` / `Returned` (hoàn hàng) của đơn do **Quản lý kho** ghi tay khi hãng báo lại; Quản lý kho **sửa tay** được kết quả giao, bắt buộc lý do. Mốc hành trình (đã lấy hàng, đang giao) cũng do **Quản lý kho ghi tay**, chỉ ghi nhận, **không đổi trạng thái đơn** *(cập nhật Quyết định 02/12/2026 — bỏ webhook của hãng; [09](../../warehouse/09-shipping/README.md) §4.3, §4.5)*. Khách thấy, theo từng xe, **tên hãng, mã vận đơn, biển số, các mốc hành trình** kèm thời điểm (§5.2) — trên trang đơn và trong thông báo "đã bàn giao vận chuyển"; khách không xem file vận đơn / POD.
- **BR-28:** **Dời cửa sổ giao** *(✅ Đã chốt 2026-11-07)*. Chỉ **Sale**, chỉ cho đợt giao **chưa có thùng nào bàn giao**; cửa sổ mới không ở quá khứ và giữ thứ tự với các đợt khác. Bắt buộc **mã lý do** (`CUSTOMER_REQUEST` / `SELLER_DELAY`), ghi chú và **bằng chứng khách đồng ý** (file hoặc tin nhắn trong chat; *✅ 2026-11-28:* hoặc lựa chọn **chờ sản xuất** của khách trên thẻ thiếu thùng, khi dời tới đúng ngày giao dự kiến của thẻ — §4.14, D48). Không đổi SKU, số thùng, số đợt. Mỗi lần dời ghi lịch sử; khách thấy lịch giao hiệu lực. *(✅ 2026-11-29)* Cùng cơ chế bằng chứng dùng cho **phụ lục đổi địa chỉ giao** (BR-34). Bản hợp đồng đã ký không đổi ([14](../14-cart-and-order/README.md) BR-14, BR-23). Phạt chậm giao xử lý ngoài hệ thống (⚠️ [open-questions D37](../../open-questions/README.md)).
- **BR-29:** **Giao theo lịch giao.** Hàng giữ cho đơn được tính cho đợt giao sớm nhất trước; Quản lý kho release theo đợt; bàn giao shipment của một đợt trước **ngày bắt đầu cửa sổ giao** chỉ **cảnh báo**, không chặn ([09](../../warehouse/09-shipping/README.md) BR-04, *Quyết định 02/12/2026*) — release, lấy hàng, kiểm thùng làm trước được. Khách đồng ý nhận sớm thì dời cửa sổ giao (BR-28). Mọi đợt giao từ cùng kho xuất (BR-22), về cùng địa chỉ ([14](../14-cart-and-order/README.md) BR-23). Trạng thái đơn không thêm mới: giữa đợt đầu và đợt cuối đơn ở `Partially Fulfilled` (§4.5); tình trạng từng đợt là trạng thái hiển thị (§5.5).
- **BR-30:** **Lịch sản xuất & cảnh báo trễ** *(✅ Đã chốt 2026-11-07)*. Hệ thống sinh cảnh báo `AT_RISK`, `PRODUCTION_LATE`, `PO_NEEDED`, `DELIVERY_LATE` theo §4.12 (tính lại khi dữ liệu đổi và quét mỗi đêm), báo Điều phối sản xuất, Sale phụ trách khách của đơn (quy tắc chung — *cập nhật 2026-11-28*) và Sales Manager (`DELIVERY_LATE` báo Sale phụ trách khách, Sales Manager và Quản lý kho của kho xuất — không báo Điều phối sản xuất); cảnh báo **không chặn** thao tác và tự đóng khi điều kiện không còn. `PO_NEEDED` dùng **thời gian sản xuất chuẩn** của danh mục đơn vị sản xuất (⚠️ mặc định 14 ngày — [open-questions B44](../../open-questions/README.md)).
- **BR-31:** **Đơn sản xuất bù** *(✅ Đã chốt 2026-11-07)*. Thùng thuộc lô một Đơn sản xuất bị ghi giảm `DAMAGED` (đã duyệt) sau khi nhập kho → hệ thống báo Điều phối sản xuất. Điều phối sản xuất lập Đơn sản xuất **loại bù** cho **đơn bán còn thiếu do thùng lỗi**: bắt buộc tham chiếu **Đơn sản xuất gốc** và **phiếu điều chỉnh ghi giảm**; cùng đơn bán, SKU, kho nhận; số thùng ≤ số thùng đã ghi giảm và ≤ phần còn thiếu của đợt giao. Gửi, nhập kho như Đơn sản xuất thường (BR-23). Không lập bù khi thùng lỗi là hàng dư hoặc đơn bán đã huỷ / đóng phần còn lại (§4.13). Đơn sản xuất không ghi tiền (✅ chốt lại 2026-11-19); ⚠️ cách báo là giả định — [open-questions B45](../../open-questions/README.md).
- **BR-32:** **Việc vận hành làm hộ** *(✅ Đã chốt 2026-11-28 — chế độ chặt chỉ chặn báo giá, hợp đồng, chat)*. Chọn kho xuất, treo / gỡ treo đơn, duyệt / từ chối yêu cầu huỷ, cho phép giao một phần, quyết định khi giao thất bại, đổi địa chỉ giao (*✅ 2026-11-29:* bằng phụ lục — BR-34) **không bị chặn** theo Sale phụ trách khách: mọi Sale có quyền tương ứng vẫn làm được. Khi người làm **không phải** người phụ trách hay người đang lo thay của khách ([18](../18-customer-information/README.md) BR-20), đơn ghi một dòng **"làm hộ"** trong lịch sử (ai, việc gì, lúc nào) và **người phụ trách được báo** trong ứng dụng ([00 §6](../../00-system-overview/README.md)). Khách chưa có người phụ trách đang làm thì không có ai để báo; dòng lịch sử vẫn ghi người làm.
- **BR-33:** **Thiếu thùng sau khi release — khách chọn trên thẻ, Sale thực hiện** *(✅ Đã chốt 2026-11-28)*. Đơn treo `INVENTORY` vì thiếu thùng mà kho xuất không phân bổ lại được thì Sale gửi **thẻ "Đơn thiếu N thùng"** do hệ thống lập từ đơn (§4.14); thẻ chỉ nêu đợt giao, SKU, số thùng thiếu và ~~bốn~~ **ba** hướng — **chờ sản xuất phần thiếu**, **giảm số thùng** (chỉ bỏ số thùng thiếu của đợt, không phụ lục — D45), **giao một phần rồi đóng phần còn lại** ~~, **huỷ đơn**~~ *(✅ Chốt lại 2026-11-29: bỏ hướng huỷ đơn; khách muốn huỷ thì gửi yêu cầu huỷ theo §4.8)* — kèm hệ quả tiền / ngày, chỉ hiện hướng làm được lúc gửi (giao một phần: chưa khoá — BR-15). Không có hướng lấy từ kho khác (BR-22). **Chỉ khách** (chủ sở hữu đơn) chọn, một lần mỗi thẻ; lựa chọn là **bằng chứng khách đồng ý**. **Chỉ Sale thực hiện**, bằng đúng thao tác hiện có với đúng điều kiện của nó (gỡ treo, cho phép giao một phần, đóng phần còn lại; Điều phối sản xuất lập Đơn sản xuất); người khác người phụ trách / người thay thực hiện thì ghi "làm hộ" (BR-32). Mỗi đợt giao chỉ một thẻ đang hiệu lực; thẻ tự `Expired` khi hết thiếu, đơn huỷ / đóng phần còn lại bằng đường khác, hoặc Sale xử lý không qua thẻ. Thẻ không hết hạn theo thời gian; Sale nhắc trong chat và vẫn xử lý được không qua thẻ, kèm ghi chú (D47). Hướng chờ sản xuất mang ngày giao dự kiến và là bằng chứng dời cửa sổ giao tới ngày đó (D48). Huỷ đơn không qua thẻ mà theo §4.8; huỷ có phí thì phí có bên chịu phí — khách / công ty (D46, D50).
- **BR-34:** **Phụ lục đổi địa chỉ giao** *(✅ Đã chốt 2026-11-29 — thay "Sale đổi thẳng địa chỉ giao, phí vận chuyển không tính lại")*. Sau khi hợp đồng `Signed`, địa chỉ giao chỉ đổi bằng **phụ lục** ghi địa chỉ mới và **phụ phí vận chuyển** (VND ≥ 0) do Sale nhập theo thoả thuận (§4.7 bước 25a). Phụ lục **chỉ có hiệu lực khi có bằng chứng khách đồng ý** — cùng cơ chế như dời cửa sổ giao (BR-28). Phụ phí > 0 là **khoản thu riêng** ([15](../15-payment/README.md) BR-24); **hợp đồng đã ký không sửa**. Phụ phí Sale nhập là số **chưa gồm thuế GTGT**; phụ phí **chịu thuế GTGT và được xuất hoá đơn như dòng phí vận chuyển** của đơn (nhóm `STANDARD`; trên hoá đơn gốc đầu tiên — [21](../21-e-invoice/README.md) BR-15), không như phí huỷ *(✅ chốt lại 2026-11-29)*. Không lập được từ khi thùng đầu tiên dán nhãn ([08](../../warehouse/08-packing/README.md) BR-04). Mỗi phụ lục ghi lịch sử (địa chỉ cũ / mới, phụ phí, bằng chứng, người, thời điểm); người khác người phụ trách / người thay làm thì ghi "làm hộ" (BR-32). Xem [14](../14-cart-and-order/README.md) BR-35.
- **BR-35:** **Ước tính tải do Quản lý kho của kho xuất** *(✅ Đã chốt 2026-11-29 — thay "Sale / Quản lý kho ước tính tải")*. Ước tính tải theo đơn ([09](../../warehouse/09-shipping/README.md) §4.0) chỉ do **Quản lý kho của kho xuất** của đơn lập, cho **cả đơn** hoặc **một đợt giao**; chỉ để tham khảo, không chặn bước nào. Sale **không** ước tính tải, không dùng "ước tính thử" và không xem bảng sức chứa kho; Sale vẫn **chọn kho xuất** (BR-22). Sale **đổi kho xuất** (khi còn được đổi) thì ước tính hiện hành **hết hiệu lực** — màn đơn ghi "ước tính cũ theo kho X, cần ước tính lại" — và Quản lý kho của kho mới ước tính lại.
- **BR-36:** **"Tiến độ đơn của khách" cho Sale** *(✅ Đã chốt 2026-11-29)*. Sale theo dõi sản xuất trên một màn **chỉ đọc** (§4.12 bước 47a), mặc định khách mình phụ trách / đang lo thay; Sale thấy tóm tắt tiến độ, vòng mẫu, cảnh báo trễ, **không** thấy tên xưởng, giá, ghi chú nội bộ của xưởng, thông tin gửi xưởng (kênh, email, phiếu gửi), bảng sức chứa, và không có thao tác nào trên Đơn sản xuất. Điều phối sản xuất giữ màn lịch sản xuất của mình (§4.12 bước 47).
- **BR-37:** **Đợt giao & đợt thanh toán theo người xem** *(✅ Đã chốt 2026-11-29)*. Cùng trạng thái đợt giao (§5.5) và cùng các đợt thanh toán gắn đợt giao: **khách** thấy trạng thái, ngày giao xong của từng đợt kèm các đợt thanh toán gắn đợt đó; **Sale** thấy đợt thanh toán nào đang **chặn bàn giao** của đợt; **Kế toán** thấy đợt giao gắn kèm **đã giao ngày nào / chưa giao** và lọc **"đã giao, chưa thu"** ([15](../15-payment/README.md) BR-23). Không thêm trạng thái mới.
- **BR-38:** **Hàng hoàn không do lỗi hãng — Sale quyết định** *(✅ Chốt lại 2026-12-01 — [open-questions D58](../../open-questions/README.md); thay cho hàng hoàn không do lỗi hãng quyết định 2026-11-19 "hàng về → `Returned`, hoàn tiền, gửi lại bằng đơn mới" và 2026-11-23 "phiếu nhập hàng hoàn tất toán, không thu phí chuyến hỏng")*. Chỉ `LOST`, `DAMAGED` (lỗi do hãng) giữ luật cũ; **mọi lý do khác** — kể cả `OTHER` và không có lý do — chờ Sale, không động tới tiền. Hãng báo hoàn hàng → mở **ca giao thất bại** (Sale thấy ca khi hàng đang trên đường về), **đợt sau không release**; kho xác nhận phiếu nhập hàng hoàn (**chỉ nhập hàng** — không đóng số lượng, không giảm đợt, không hoàn tiền) → **cả đơn treo** `DELIVERY_FAILED` tới khi **ca đang mở cuối cùng** được quyết; treo khác **bị tạm dừng** (không bị gỡ), khôi phục lần lượt sau quyết định giao lại, gỡ hết khi chấm dứt. Sale ghi **nguyên nhân thực tế**, **ghi chú** (không cần file bằng chứng; hệ thống không tự nhắn khách) và **một** quyết định: **giao lại riêng** (shipment mới, cùng đơn, cùng đợt; đợt sau không release tới khi chuyến giao lại được bàn giao; chuyến giao lại không release khi một đợt đang release chưa bàn giao) hoặc **giao kèm đợt sau** (chỉ khi đợt sau **release được ngay** và **xuất từ kho đang giữ hàng hoàn**; nhiều shipment hoàn về đi kèm cùng một đợt; release cùng lúc; hàng hoàn đi trong kế hoạch xếp xe của đợt đó, trên **một xe chở đợt đó** (đợt dùng được nhiều xe) — kiểm khi xếp xe và khi bàn giao; đi riêng chỉ khi Sale cho giao một phần; vẫn tính cho đợt của mình) — cả hai **chỉ sau khi kho nhận hàng**, **rút lại được trước release** (ca về chờ, không thu gì, nhả hàng giữ thừa, N ngày vẫn tính từ ngày hàng về), **bắt buộc nhập phí giao lại** (chưa thuế, ≥ 0, không mặc định; ~~hệ thống gợi ý số, lưu cả số gợi ý và số nhập~~ — bỏ gợi ý, Quyết định 02/12/2026; > 0 chỉ khi nguyên nhân là của khách và hợp đồng có điều khoản giao thất bại; thuế GTGT `STANDARD` ngày quyết định; khoản phí **theo nguyên nhân Sale ghi trên ca** (đến hạn khi chuyến `Delivered`; chuyến hoàn về lần nữa thì theo ca mới), **bỏ** khi hãng làm thất lạc / hư hỏng, đơn đã chấm dứt, nguyên nhân không phải của khách, hoặc lần giao bị sửa thành thất bại không do khách (chưa trả thì huỷ, đã trả thì Kế toán hoàn tay), không chặn bàn giao, lên hoá đơn **đúng một lần**: hoá đơn của shipment chở hàng hoàn, không có thì hoá đơn hàng kế tiếp của đơn, không có nữa thì hoá đơn phần phí còn lại; thuế suất ngày lập hoá đơn, lệch thì gắn cờ); hoặc **chấm dứt** — từ lúc hãng báo hoàn hàng, căn cứ **thoả thuận** (lúc nào cũng được) hoặc **thông báo** (chỉ khi hàng đã về và đã qua N ngày) — khi khách muốn huỷ hẳn hoặc sau thông báo (đóng toàn bộ phần chưa giao, kể cả hàng hoàn còn trên đường về — khi về chỉ nhập hàng, không ca mới, không phí lần hai; chuyến giao lại đã lấy hàng chưa bàn giao vẫn chấm dứt được, hàng cất lại; chấm dứt chỉ huỷ việc mà hàng chưa rời kho, hàng đã bàn giao / đã giao vẫn là đã giao; phí huỷ theo điều khoản huỷ, 0 được, có bên chịu phí; không thu thêm phí chuyến hỏng; ⚠️ phí vận chuyển và phí khuôn / bản in: chờ chủ dự án — D58 điểm A; hệ thống tạm: lỗi của khách không miễn gì, nguyên nhân khác miễn phần phí vận chuyển của shipment hoàn về). Đợt có hàng hoàn chỉ **Đã giao** khi chuyến giao lại `Delivered`. Đợt cuối: chỉ giao lại riêng hoặc chấm dứt. **Không giao lại một phần**: thiếu hàng thì chờ tồn của SKU đủ, không thì chấm dứt. Hợp đồng, đợt giao, đợt thanh toán **không đổi** khi giao lại; không chuyển số lượng giữa các đợt. Ca chờ quá **N ngày** kể từ khi kho xác nhận phiếu (N cấu hình chung, mặc định 7, chép vào hợp đồng mới) → nhắc Sale; hệ thống **không tự chấm dứt**. Trong lúc ca mở, ca chỉ giữ tồn khác của SKU sau khi chính thùng hoàn về của nó đã cất xong, đúng số đã về. Sau chấm dứt, thùng hoàn về là tồn tự do của SKU riêng của khách (BR-07). Đơn / ca đã tất toán theo luật cũ giữ nguyên; đơn có yêu cầu trả hàng còn mở thì hàng hoàn vẫn tất toán khi nhận hàng (ngoại lệ). Chi tiết §4.15, §5.7. *Trạng thái triển khai: backend đã làm (PR #540, #541 của repo backend, đã merge vào develop ngày 01/12/2026).*
- **BR-39:** **Đổi địa chỉ giao thay cả toạ độ** *(✅ Đã chốt 2026-12-01; đổi số từ BR-32 khi đưa `main` vào `develop`, 2026-12-02)*. Đổi địa chỉ giao (§4.7, trong giới hạn của BR-16) chọn một địa chỉ có sẵn trong sổ địa chỉ của khách và ghi **địa chỉ đó cùng toạ độ của nó** (mục sổ địa chỉ có toạ độ khi được lưu từ một gợi ý — [18](../18-customer-information/README.md) BR-29); toạ độ của địa chỉ cũ **không được giữ lại**. Mục sổ địa chỉ không có toạ độ (gõ tay) thì đơn không còn toạ độ. Lịch sử đổi địa chỉ giữ địa chỉ cũ như trước.

### Edge case

| Tình huống | Hướng xử lý |
|------------|-------------|
| Người phụ trách khách nghỉ phép, đơn cần chọn kho / treo gấp | Người thay làm; không có người thay thì Sale khác hoặc Manager làm hộ — ghi "làm hộ", người phụ trách được báo (BR-32) *(✅ 2026-11-28)* |
| Khách được chuyển cho Sale khác khi đơn đang chạy | Cảnh báo trễ, yêu cầu huỷ, yêu cầu trả hàng về sau đi tới người phụ trách mới; doanh số đơn đã ký vẫn thuộc Sale phụ trách lúc lập ([14](../14-cart-and-order/README.md) BR-26) |
| Đơn `Confirmed` thiếu thành phẩm | Giữ phần có sẵn tại kho xuất (nguyên thùng); Điều phối sản xuất lập và gửi Đơn sản xuất cho phần thiếu → `Awaiting Stock`; Sale báo khách ngày giao mới nếu trễ hợp đồng |
| SKU riêng còn hàng dư từ đơn trước / hàng trả **tại kho xuất** | Giữ các thùng đó cho đơn trước; Đơn sản xuất chỉ cho phần còn thiếu |
| Hàng dư của SKU nằm ở **kho khác** kho xuất | Không dùng cho đơn này (không chuyển kho); Sale cân nhắc chọn kho đang có hàng dư làm kho xuất (hệ thống gợi ý) trước khi giữ hàng |
| Kho xuất được chọn không đủ chỗ cho hàng sắp về | Hệ thống cảnh báo (không chặn); Sale chọn kho khác (khi còn đổi được) hoặc Điều phối sản xuất vẫn lập; hàng về mà kho đầy thì nhận vào `OVERFLOW` |
| Cần đổi kho xuất sau khi đã giữ hàng / Đơn sản xuất đã gửi | Không đổi được (✅ đã chốt 2026-11-05, §4.2); đơn giao từ kho xuất đã chọn |
| Sale đổi kho xuất (còn được đổi) khi Quản lý kho của kho cũ đã ước tính tải *(✅ 2026-11-29)* | Ước tính cũ hết hiệu lực; màn đơn ghi "ước tính cũ theo kho X, cần ước tính lại"; Quản lý kho của kho mới ước tính lại nếu cần (BR-35) |
| Sale chọn kho khác kho gợi ý trong khi kho gợi ý đang có hàng của khách | Hệ thống hỏi xác nhận, vì các thùng đó không dùng cho đơn này (§4.2 bước 2) |
| Kho được chọn có thể không đủ chỗ cho phần phải sản xuất | Hộp chọn kho cảnh báo "Kho có thể không đủ chỗ — hỏi Điều phối sản xuất trước khi chọn"; không chặn (BR-25) |
| Quản lý kho của kho khác mở đơn để ước tính tải | Không làm được — chỉ Quản lý kho của kho xuất (BR-35) |
| Số thùng của đơn đổi sau khi đã ước tính (giao một phần, đổi SKU, giảm thùng thiếu) | Ước tính cũ không còn đúng; màn hiện người và thời điểm ước tính, Quản lý kho bấm ước tính lại — bản mới thay bản cũ ([09](../../warehouse/09-shipping/README.md) §4.0) |
| Đơn vị sản xuất rút lui sau khi đã gửi | Điều phối sản xuất **huỷ** Đơn sản xuất kèm lý do (bước 13) và lập Đơn sản xuất mới cho đơn vị sản xuất khác; không quay về `Draft` (BR-23, ✅ Chốt lại 2026-11-20) |
| Người lập Đơn sản xuất tự gửi | Được — không có bước duyệt; Sales Manager được báo và xem lại sau (BR-23, ✅ Chốt lại 2026-11-20) |
| Đơn vị sản xuất không xác nhận nhưng đã giao hàng (không cần duyệt mẫu) | Kho nhập theo Đơn sản xuất; hệ thống chuyển `In Production` trước rồi ghi nhận |
| Đơn sản xuất cần duyệt mẫu mà hàng đã về khi mẫu chưa duyệt | Không nhập theo đơn đó; Điều phối sản xuất liên hệ đơn vị sản xuất, Sale liên hệ khách để chốt mẫu trước |
| Khách yêu cầu in lại nhiều lần | Mỗi lần mở vòng mới; vượt số lần in mẫu miễn phí của hợp đồng (không tính vòng `PRINT_DEFECT`) → cảnh báo Điều phối sản xuất và Sale, không chặn; phí phát sinh xử lý bằng phụ lục ngoài hệ thống (phạm vi sau) |
| Mẫu in bị lỗi do đơn vị sản xuất | Điều phối sản xuất ghi lý do `PRINT_DEFECT`, mở vòng mới; vòng này không tính vào số lần miễn phí |
| Khách muốn sửa thiết kế khi đang duyệt mẫu | Khách tự tạo bản sửa trên app, gửi duyệt ([12](../12-product-design/README.md)); duyệt xong sinh SKU mới; Sale đổi SKU dòng đơn (bước 25); Điều phối sản xuất huỷ Đơn sản xuất `Sample Pending`, lập Đơn sản xuất mới (cờ duyệt mẫu mặc định bật) |
| SKU đặt lại (đã từng sản xuất) | Cờ duyệt mẫu in mặc định tắt; Điều phối sản xuất vẫn bật được nếu cần |
| Đơn vị sản xuất giao về sai kho (không phải kho nhận) | Kho đó không nhập theo Đơn sản xuất này; đơn vị sản xuất giao lại đúng kho nhận |
| Đơn vị sản xuất giao thùng có số cái khác số chuẩn | Kho không nhận thùng đó, trả lại đơn vị sản xuất ([03](../../warehouse/03-receipt/README.md)); phần tương ứng của Đơn sản xuất vẫn mở, đơn tiếp tục chờ hàng |
| Đơn vị sản xuất giao thiếu và không giao nốt | Điều phối sản xuất đóng thiếu Đơn sản xuất (`Closed`), lập Đơn sản xuất mới cho phần còn thiếu; hoặc Sale cho giao phần đã có (nếu được giao một phần) rồi đóng phần còn lại |
| Đơn vị sản xuất trễ so với ngày cần hàng | Hệ thống báo `AT_RISK` (ngày dự kiến muộn) hoặc `PRODUCTION_LATE` (đã qua ngày cần hàng) (BR-30); Điều phối sản xuất cập nhật ngày dự kiến; Sale báo khách qua chat, dời cửa sổ giao với mã `SELLER_DELAY` nếu khách đồng ý (BR-28) |
| Đợt giao sắp tới còn thiếu mà chưa lập Đơn sản xuất | Cảnh báo `PO_NEEDED` khi còn ≤ thời gian sản xuất chuẩn tới ngày bắt đầu cửa sổ giao (BR-30); Điều phối sản xuất lập Đơn sản xuất cho đợt đó |
| Hàng của đợt sau xong sớm, khách chưa muốn nhận | Giữ tại kho (bin hoặc `STAGING`); bàn giao trước ngày bắt đầu cửa sổ giao thì hệ thống chỉ cảnh báo, không chặn (BR-29) |
| Khách đồng ý nhận đợt giao sớm hơn cửa sổ | Sale dời cửa sổ giao, mã `CUSTOMER_REQUEST`, đính bằng chứng khách đồng ý (BR-28); sau đó bàn giao không còn cảnh báo giao trước cửa sổ |
| Khách xin lùi một đợt giao | Sale dời cửa sổ giao (`CUSTOMER_REQUEST`), giữ thứ tự với các đợt sau (dời cả đợt sau nếu cần); hàng đã có giữ tại kho |
| Khách xin dời đợt giao đã bàn giao một phần | Không dời được (BR-28); phần còn lại của đợt đi theo giao một phần nếu được cho phép |
| Đợt giao quá ngày kết thúc cửa sổ mà chưa bàn giao | Cảnh báo `DELIVERY_LATE` cho Sale, Sales Manager, Quản lý kho; Sale xử lý với khách (dời cửa sổ giao `SELLER_DELAY` kèm bằng chứng, phạt chậm giao nếu có xử lý ngoài hệ thống) |
| Khách muốn đổi số thùng giữa các đợt sau khi ký | Không sửa trong hệ thống (phụ lục — phạm vi sau); chỉ dời cửa sổ giao |
| Đóng phần còn lại khi còn nhiều đợt chưa giao | Mọi đợt chưa giao xong → Đã đóng (§5.5); đợt thanh toán gắn các đợt đó được giảm trước ([15](../15-payment/README.md) §4.6) |
| Hàng nhập theo Đơn sản xuất phát hiện lỗi sau khi nhận | Quản lý kho cách ly khu `QUARANTINE`, ghi giảm `DAMAGED` có duyệt ([20](../../warehouse/20-inventory-control/README.md) §4.8); hệ thống báo Điều phối sản xuất → lập **Đơn sản xuất bù** cho phần đơn còn thiếu (§4.13, BR-31); thoả thuận chi phí / đổi trả với đơn vị sản xuất ngoài hệ thống; Sale báo khách nếu lịch giao bị ảnh hưởng |
| Thùng lỗi là hàng dư (không đơn nào đang cần) hoặc đơn bán đã huỷ / đóng phần còn lại | Chỉ ghi giảm; không lập Đơn sản xuất bù (BR-31) |
| Hàng của Đơn sản xuất bù lại bị lỗi | Ghi giảm thùng lỗi; Điều phối sản xuất lập Đơn sản xuất bù mới, tham chiếu Đơn sản xuất bù vừa lỗi làm Đơn sản xuất gốc |
| Khách huỷ khi Đơn sản xuất chưa in hàng loạt (kể cả đang duyệt mẫu) | Huỷ Đơn sản xuất, nhả giữ hàng, **hoàn toàn bộ** (kể cả dòng phí khuôn / bản in — ✅ đã chốt 2026-11-05, §4.8) |
| Khách huỷ khi đơn vị sản xuất đã in hàng loạt | Sale từ chối, hoặc duyệt có phí; hàng làm xong nhập về xử lý theo BR-07 |
| Đơn đủ hàng nhưng đợt `BEFORE_DELIVERY` chưa trả | Lấy hàng về `STAGING` chờ, hoặc kiểm thùng & dán nhãn rồi chờ; bàn giao vẫn được, chỉ cảnh báo tới khi đợt `Paid` |
| Khách xin đổi địa chỉ sau khi ký, chưa thùng nào dán nhãn *(✅ 2026-11-29)* | Sale lập phụ lục đổi địa chỉ (phụ phí có thể 0), đính bằng chứng khách đồng ý → địa chỉ đổi; phụ phí > 0 cộng thuế GTGT thu riêng, lên hoá đơn gốc đầu tiên của đơn; hợp đồng giữ nguyên (§4.7 bước 25a, BR-34) |
| Sale lập phụ lục đổi địa chỉ nhưng chưa có bằng chứng khách đồng ý | Địa chỉ không đổi (BR-34); Sale xin khách xác nhận trong chat hoặc bằng văn bản |
| Khách xin đổi địa chỉ khi thùng đầu tiên đã dán nhãn, đơn chưa `Shipped` | Không đổi được ([08](../../warehouse/08-packing/README.md) BR-04, BR-34); Sale trao đổi với khách |
| Khách đổi địa chỉ khi đơn đã `Shipped` | CSKH liên hệ hãng (ngoài hệ thống) nhờ chuyển hướng nếu hãng hỗ trợ; nếu không → chờ giao thất bại / RTO (lý do `WRONG_ADDRESS` — không do lỗi hãng), Sale quyết định theo §4.15 *(✅ 2026-12-01)*; giao lại tới **địa chỉ mới** khi địa chỉ đã khoá: chưa hỗ trợ ở vòng này (⚠️ [open-questions D58](../../open-questions/README.md) điểm B) |
| Hãng hoàn hàng (RTO) **do lỗi của hãng** (`DAMAGED`) | *(Luật cũ — ✅ Đã chốt 2026-11-19, giữ cho lỗi do hãng từ 2026-12-01)* Đơn `Returned` khi Quản lý kho ghi nhận hãng hoàn hàng; nhập lại kho xuất bằng phiếu Hàng hoàn vào `QUARANTINE`; Quản lý kho gỡ cách ly hoặc ghi giảm có duyệt. Hàng đã về kho → đơn `Returned`, đi tới hoàn tiền; muốn gửi lại thì Sale tạo đơn mới; giao lại chỉ khi đơn còn `Delivery Failed`. Đơn nhiều shipment mà chỉ một shipment hoàn về → đơn giữ `Partially Fulfilled`, phần của shipment đó được hoàn tiền, xong thì đơn → `Partially Refunded` ([09](../../warehouse/09-shipping/README.md) §4.3 bước 4) |
| Hãng hoàn hàng (RTO) **không do lỗi hãng** (mọi lý do trừ thất lạc, hư hỏng) *(✅ Chốt lại 2026-12-01 — D58)* | Ca giao thất bại mở khi hãng báo hoàn hàng, đợt sau không release; kho xác nhận phiếu Hàng hoàn (chỉ nhập hàng — không hoàn tiền, không đóng số lượng) → đơn **treo `DELIVERY_FAILED`**. Sale ghi nguyên nhân thực tế và giao lại riêng / giao kèm đợt sau (nhập phí giao lại) hoặc chấm dứt (phí huỷ) (§4.15, BR-38) |
| Hãng báo hoàn hàng với lý do `OTHER` / không có lý do | Như dòng trên — chờ Sale; Sale ghi nguyên nhân thực tế; nguyên nhân không phải của khách thì phí giao lại phải là 0 (§4.15 bước 64a) |
| Chuyến giao lại thiếu hàng (thùng hoàn về đã mở không nhập lại tồn, hoặc bị ghi giảm) | Không giao lại một phần; chuyến chờ tới khi tồn của SKU tại kho xuất đủ, không đủ được thì Sale chấm dứt (§4.15 bước 65) |
| Hợp đồng ký trước khi có điều khoản giao thất bại | Vẫn theo luồng chờ — giao lại — chấm dứt; phí giao lại phải bằng 0, muốn thu thì lập phụ lục ký ngoài hệ thống (§4.15 bước 64a) |
| Đơn đang treo lý do khác khi kho nhận hàng hoàn | Treo `DELIVERY_FAILED` đặt lên trên; treo cũ **bị tạm dừng**, không bị gỡ — Sale quyết giao lại thì treo cũ khôi phục (đơn vẫn `On Hold` theo treo đó), chấm dứt thì treo cũ được gỡ cùng ca (§4.9; *chốt lại 2026-12-01 theo backend — thay "thay treo cũ"*) |
| Phát sinh treo mới (thiếu hàng, thanh toán…) trong lúc đơn treo `DELIVERY_FAILED` | Treo mới vẫn được ghi nhưng **tạm dừng** như trên; khôi phục lần lượt sau quyết định giao lại (*✅ 2026-12-01*) |
| Khách báo huỷ khi hàng hoàn còn trên đường về | Sale **chấm dứt** ngay, căn cứ **thoả thuận**; hàng hoàn được đóng cùng; khi về, phiếu nhập hàng hoàn chỉ nhập hàng — không treo đơn, không ca mới, không phí lần hai (§4.15 bước 63–64, *✅ 2026-12-01*) |
| Sale muốn chấm dứt theo **thông báo** khi hàng chưa về hoặc chưa đủ N ngày | Không được: căn cứ thông báo chỉ khi mọi ca đang chờ của đơn đã có hàng về và đã qua N ngày; trước đó chỉ chấm dứt theo thoả thuận với khách (§4.15 bước 66, *✅ 2026-12-01*) |
| Sale muốn ghi giao lại khi hàng chưa về kho | Không được: giao lại chỉ sau khi kho xác nhận phiếu nhập hàng hoàn (§4.15 bước 64, *✅ 2026-12-01*) |
| Đơn đang có yêu cầu trả hàng (RMA) còn mở khi kho nhận hàng hãng hoàn về | Hàng hoàn vẫn **tất toán khi nhận hàng** như luật cũ (§4.6 bước 20), không chờ Sale — yêu cầu trả hàng đang quyết trạng thái của đơn (ngoại lệ của D58, §4.15 bước 67, *✅ 2026-12-01*) |
| Đơn có hai shipment hoàn về | Mỗi shipment một ca; đơn chỉ gỡ treo khi ca đang mở cuối cùng được quyết (§4.15 bước 65) |
| Khách vẫn muốn hàng sau khi hàng hoàn về không do lỗi hãng | **Giao lại trên chính đơn đó** — không lập đơn mới, không ký hợp đồng mới; hợp đồng, đợt giao, đợt thanh toán giữ nguyên; Sale nhập phí giao lại theo điều khoản hợp đồng (hệ thống không gợi ý — Quyết định 02/12/2026), 0 nếu không thu thêm (§4.15 bước 64a) |
| Khách muốn giao hàng hoàn cùng đợt sau | Chỉ khi còn một đợt sau **release được ngay** và **xuất từ kho đang giữ hàng hoàn** *(chốt lại 2026-12-01 theo backend — thay "đợt sau sớm nhất chưa release")*: Sale ghi **giao kèm đợt sau** — đợt đó và hàng hoàn release cùng lúc, hàng hoàn đi trên một xe chở đợt đó; vẫn **bắt buộc nhập phí giao lại** (gợi ý = chênh lệch giữa đợt sau một mình và đợt sau cộng hàng hoàn; có thể 0 — không mặc định); hàng hoàn vẫn tính cho đợt của nó, mỗi đợt giữ đợt thanh toán và hoá đơn riêng. Không có đợt như vậy, hoặc hàng hoàn ở đợt cuối → chỉ giao lại riêng hoặc chấm dứt |
| Hai shipment hoàn về cùng chọn giao kèm một đợt sau | Được: đợt và cả hai phần hàng hoàn release **cùng một lần**; hàng hoàn đi trong kế hoạch xếp xe của đợt, trên xe chở đợt đó (§4.15 bước 64, *✅ 2026-12-01*) |
| Kế hoạch xếp xe đặt hàng hoàn đi kèm lên xe không chở đợt của nó, hoặc để hàng hoàn đi khi không còn gì của đợt trong kế hoạch | Bị từ chối — hàng hoàn phải đi trên một xe chở đợt đó (đợt dùng được nhiều xe); đi riêng chỉ khi Sale cho phép giao một phần; kiểm khi lập kế hoạch xếp xe và khi bàn giao ([09](../../warehouse/09-shipping/README.md) BR-31, *chốt lại 2026-12-01, vòng 2 theo backend*) |
| Sale quyết giao lại riêng khi đơn còn đợt sau | Đợt sau không release tới khi chuyến giao lại được bàn giao; chuyến giao lại cũng không release khi một đợt đang release chưa bàn giao (§4.15 bước 64) |
| Sale quyết giao lại rồi khách đổi ý trước khi release | Sale **rút quyết định**: ca về Chờ Sale quyết định, đơn treo lại, không thu gì; hàng giữ vượt nhu cầu của ca được nhả; N ngày vẫn tính từ ngày hàng về; rồi ghi quyết định khác (§5.7, *✅ 2026-12-01*) |
| Sale quyết giao lại rồi khách đổi ý muốn huỷ trước khi chuyến được bàn giao | Sale chấm dứt — kể cả khi chuyến đã lấy hàng (hàng cất lại); khoản phí giao lại chưa đến hạn nên không thu gì (§5.7) |
| Chuyến giao lại bị hãng làm thất lạc / hư hỏng, hoặc hoàn về và Sale ghi nguyên nhân không phải của khách trên ca mới | Khoản phí giao lại **bị bỏ** — không thu, không lên hoá đơn; chuyến hoàn về theo luật của lý do mới (§4.15 bước 61, 64a, *✅ 2026-12-01*) |
| Chuyến giao lại đã `Delivered` (phí đã đến hạn), sau đó Quản lý kho sửa thành thất bại không do khách | Phần chưa trả của khoản phí giao lại **bị huỷ**, không lên hoá đơn; phần khách đã trả Kế toán **hoàn tay** (§4.15 bước 64a, *chốt lại 2026-12-01, vòng 2 theo backend*) |
| Sale chấm dứt khi đơn đã có đợt bàn giao / đã giao | Đợt đó vẫn là đã giao, thùng không bao giờ cất lại tồn; chỉ việc mà hàng chưa rời kho bị huỷ (§4.15 bước 64, *chốt lại 2026-12-01, vòng 2 theo backend*) |
| Chuyến giao lại lại hoàn về, Sale ghi nguyên nhân của khách trên ca mới, rồi được giao lại lần nữa | Phí của lần giao lại trước đến hạn khi Sale ghi nguyên nhân đó (không theo lý do hãng báo); lên hoá đơn hàng kế tiếp của đơn (hoá đơn của chuyến giao lại sau), đúng một lần; lần giao lại sau là **ca mới** với phí riêng (§4.15 bước 64a, *✅ 2026-12-01*) |
| Khách muốn huỷ sau khi hàng hoàn về | Sale ghi **chấm dứt**: đóng toàn bộ phần chưa giao; phí huỷ theo điều khoản huỷ (0 được, có bên chịu phí) trừ vào tiền đã trả, thừa hoàn, thiếu thành khoản phí huỷ; đợt đã giao giữ nguyên; không thu thêm phí chuyến hỏng (§4.15, [15](../15-payment/README.md) §4.6 bước 19a) |
| Khách không trả lời sau khi hàng hoàn về | Ca chờ; hệ thống nhắc Sale sau N ngày kể từ khi kho xác nhận phiếu nhập hàng hoàn (N in trên hợp đồng, mặc định 7); hệ thống không tự nhắn khách, **không tự huỷ**; đơn vẫn treo, đợt chưa trả vẫn tính vào dư nợ. Muốn chấm dứt: công ty gửi thông báo chấm dứt cho khách ngoài hệ thống, rồi Sale ghi chấm dứt với căn cứ **thông báo** (§4.15 bước 66) |
| Đơn đã `Returned` / đã hoàn tiền theo luật cũ trước 2026-12-01 | Giữ nguyên — không mở lại ca, không tính lại tiền (§4.15 bước 67) |
| Hãng báo sai kết quả giao (ví dụ báo giao thành công nhưng khách chưa nhận) | Quản lý kho sửa tay kết quả giao, bắt buộc lý do (BR-27); CSKH xác minh với hãng |
| Hãng không báo mốc hành trình *(Quyết định 02/12/2026)* | Trang đơn chỉ hiện hãng, mã vận đơn, biển số (nhập tay hoặc từ file ở [09](../../warehouse/09-shipping/README.md)); Quản lý kho ghi kết quả giao khi hãng báo lại |
| Đơn đi nhiều xe (giao một phần, hoặc một đợt chia nhiều xe) | Trang đơn hiện riêng từng xe: hãng, mã vận đơn, biển số, mốc hành trình; kết quả giao ghi theo từng shipment |
| Short pick → chỉ giao được một phần | Theo [07](../../warehouse/07-picking/README.md); không phân bổ lại được thì khách chọn hướng trên thẻ "Đơn thiếu N thùng" (§4.14); nếu phần còn lại không giao nữa → **đóng phần còn lại** (§4.8) |
| Khách gửi yêu cầu huỷ rồi đơn kịp `Packed` | Yêu cầu tự `Expired`; khách đi luồng trả hàng |
| Giao `Delivered` nhưng khách khiếu nại không nhận | CSKH xác minh với hãng (ngoài hệ thống); đơn không tự hoàn tất khi còn yêu cầu trả hàng mở |
| Hàng trả về không nguyên vẹn | Nhập `QUARANTINE` qua phiếu Hàng hoàn; hoàn một phần / từ chối hoàn theo chính sách; ghi hồ sơ khách |
| Trùng đơn | Huỷ một đơn với lý do `DUPLICATE_ORDER` + hoàn tiền nếu đã thu |
| Nghi gian lận sau khi đã ship | Không thu hồi giữa đường; đánh dấu rủi ro; phối hợp [Payment](../15-payment/README.md) & hãng vận chuyển |
| Đơn đã giao nhưng khách chưa trả đợt `AFTER_DELIVERY` | Đơn `Delivered`, chưa tự hoàn tất; theo dõi công nợ ([15](../15-payment/README.md)); quá hạn → đơn mới có đợt trả sau bị treo tín dụng khi ký |

| Khách bấm chọn hướng trên thẻ "Đơn thiếu N thùng" rồi đổi ý | Chưa thực hiện: khách nhắn Sale, Sale gửi thẻ mới cho cùng đợt, thẻ cũ `Superseded` (§4.14 bước 60). Đã thực hiện: theo thao tác đã chạy (đơn đã đóng phần còn lại thì không mở lại). Khách muốn huỷ đơn → gửi yêu cầu huỷ theo §4.8 *(✅ 2026-11-29)* |
| Trong lúc thẻ thiếu thùng còn mở, Quản lý kho phân bổ lại được (tìm thấy thùng, hàng trả / hàng sản xuất nhập về kho xuất) | Đơn tự gỡ treo `INVENTORY`; thẻ → `Expired`, khách thấy "Không cần chọn nữa — đơn đã đủ hàng" (§4.14 bước 60) |
| Đơn bị huỷ (yêu cầu huỷ được duyệt) hoặc treo được gỡ bằng tay trong lúc thẻ còn mở | Thẻ → `Expired`; lựa chọn (nếu có) giữ lại trong lịch sử |
| Sau khi gửi thẻ, thiếu thêm thùng của cùng đợt | Sale gửi thẻ mới với số thùng thiếu mới (thẻ cũ `Superseded`); khách chọn lại |
| Thiếu phát hiện ở trạm kiểm thùng khi đơn đã có thùng dán nhãn | Ba hướng như thường *(✅ Chốt lại 2026-11-29: thẻ không còn hướng huỷ đơn ở mọi trường hợp; đơn có thùng dán nhãn cũng không huỷ được theo §4.8 — BR-12)* |
| Đơn đã được cho phép giao một phần từ trước | Hướng **giao một phần rồi đóng phần còn lại** vẫn hiện; khi thực hiện không phải bật lại |
| Đơn nhiều đợt, khách chọn **giao một phần rồi đóng phần còn lại** | Đóng phần còn lại đóng **mọi đợt chưa giao** (§4.8 bước 33, §5.5); thẻ ghi rõ trước khi khách chọn. Khách chỉ muốn bỏ số thùng thiếu của đợt này → hướng **giảm số thùng** (D45) |
| Khách nhắn "chờ sản xuất" bằng chữ, không bấm thẻ | Sale nhắc khách bấm trên thẻ; Sale không chọn thay ([16](../16-sales-chat/README.md) BR-15). Cần xử lý ngay thì Sale làm không qua thẻ, ghi căn cứ vào ghi chú (§4.14 bước 59) |
| Khách nhận thẻ thiếu thùng nhưng muốn huỷ đơn *(✅ 2026-11-29)* | Thẻ không có hướng huỷ. Khách gửi **yêu cầu huỷ** (trên cổng hoặc qua chat), Sale duyệt theo §4.8 — có phí thì chọn **bên chịu phí** (D50); đơn huỷ thì thẻ → `Expired` (§4.14 bước 60) |
| Khách không trả lời thẻ | Thẻ không tự hết hạn; Sale nhắc trong chat; quá cửa sổ giao thì `DELIVERY_LATE`; Sale có thể xử lý không qua thẻ kèm ghi chú, thẻ → `Expired` (§4.14 bước 59 — D47) |
| Khách chọn **chờ sản xuất**, ngày giao dự kiến trên thẻ sau cửa sổ giao | Sale thực hiện và xác nhận dời cửa sổ giao tới ngày đó, `SELLER_DELAY`, bằng chứng = thẻ (§4.14 bước 58, BR-28 — D48). Sau đó Đơn sản xuất báo ngày muộn hơn → dời tiếp cần bằng chứng như BR-28 |
| Khách thiếu thùng muốn **huỷ đơn** khi đã có Đơn sản xuất `In Production`, lỗi thiếu do bên bán | *(✅ Chốt lại 2026-11-29: không còn chọn trên thẻ — khách gửi yêu cầu huỷ, Sale duyệt theo §4.8)* Sale nhập phí và chọn **bên chịu phí**: Công ty → khách được hoàn như không phí, phí ghi là chi phí công ty cho Kế toán (§4.8 bước 30 — D46, D50) |
| Khách chọn **giảm số thùng** mà đã trả trước nhiều hơn số còn phải thu | Phần vượt thành số tiền phải hoàn ([15](../15-payment/README.md) §4.6 bước 19) — D45 |
| Sale thực hiện nhưng thao tác bị từ chối (đơn vừa đổi trạng thái) | Không đổi gì; thẻ giữ `Answered`, Sale thấy lý do và xử lý lại |
---

## 7. Liên kết với các module khác

| Module | Quan hệ |
|--------|---------|
| [14 · Quote, Order & Contract](../14-cart-and-order/README.md) | Nguồn đơn và hợp đồng; đơn `Confirmed` khi hợp đồng ký và đủ đợt `ON_SIGNING`; dòng phí khuôn / bản in và **số lần in mẫu miễn phí** của hợp đồng dùng cho duyệt mẫu in; **lịch giao** (đợt giao, cửa sổ giao) điều khiển giữ hàng, Đơn sản xuất (ngày cần hàng = ngày bắt đầu cửa sổ giao) và xuất kho theo đợt; dời cửa sổ giao không đổi bản hợp đồng đã ký; *(✅ 2026-12-01)* **điều khoản giao thất bại** (14 BR-37) là căn cứ phí giao lại và chấm dứt khi hàng hoàn không do lỗi hãng, điều khoản huỷ là căn cứ phí huỷ khi chấm dứt (§4.15) |
| [15 · Payment](../15-payment/README.md) | Trạng thái các đợt; đợt `BEFORE_DELIVERY` chưa thu chỉ cảnh báo khi bàn giao, không chặn (theo đợt giao gắn kèm, nếu có); đợt `AFTER_DELIVERY` gắn đợt giao đến hạn khi đợt đó giao xong; duyệt tín dụng; treo vì thanh toán; tiền hoàn và phí huỷ; *(✅ 2026-12-01)* hàng hoàn không do lỗi hãng: khoản **phí giao lại** và tất toán khi Sale **chấm dứt** ca giao thất bại; đợt chưa trả trong lúc ca chờ vẫn vào dư nợ (§4.15) |
| [20 · Inventory Control](../../warehouse/20-inventory-control/README.md) | Kiểm tồn & giữ hàng tại kho xuất theo số thùng (chọn đủ N thùng, FIFO) khi `Confirmed`; phân bổ thùng (LPN) khi release; nhả giữ khi huỷ; khu `QUARANTINE`, gỡ cách ly / ghi giảm có duyệt; ghi giảm `DAMAGED` thùng của Đơn sản xuất → **Đơn sản xuất bù** (§4.13) |
| [03 · Receipt](../../warehouse/03-receipt/README.md) | Nhập kho thành phẩm theo Đơn sản xuất tại kho nhận (LPN; thùng lệch số chuẩn không nhận); **phiếu nhập Hàng hoàn** cho hàng trả / RTO vào `QUARANTINE` (RTO không do lỗi hãng: chỉ nhập hàng, không động tiền — §4.15, *✅ 2026-12-01*) |
| [05 · Putaway](../../warehouse/05-putaway/README.md) | Thùng nhập theo Đơn sản xuất được giữ cho đơn liên quan khi cất xong; hàng hoàn gỡ cách ly cất về bin (hàng hoàn không do lỗi hãng: giữ theo SKU cho chuyến giao lại trong lúc ca còn mở, chỉ sau khi thùng của chính ca cất xong, đúng số đã về — §4.15, *✅ 2026-12-01*) |
| [06 · Warehouse Map & Slotting](../../warehouse/06-warehouse-map-slotting/README.md) | **Bảng sức chứa kho** (còn trống dự kiến — gồm phần sắp về của Đơn sản xuất) dùng khi chọn kho xuất / lập Đơn sản xuất (với Sale chỉ còn cảnh báo trong hộp chọn kho — *✅ 2026-11-29*); khu `STAGING`, `DISPATCH`, `QUARANTINE`, `OVERFLOW` |
| [01 · Product Creation](../../warehouse/01-product-creation/README.md) | Quy cách thùng (số cái / thùng, thể tích thùng) để lập dòng Đơn sản xuất và tính thể tích |
| [12 · Design Management](../12-product-design/README.md) | Design snapshot và **file mô tả thiết kế** (chốt khi bản thiết kế được duyệt) đính kèm Đơn sản xuất; khách tự tạo bản sửa khi cần sửa thiết kế (kể cả lúc duyệt mẫu) → bản sửa được duyệt sinh SKU mới |
| [13 · Catalog](../13-catalog/README.md) | Mục **mẫu thiết kế của tôi** hiện mẫu in chờ duyệt để khách Duyệt / Yêu cầu in lại; đơn cũ để khách mở chat "đặt lại" (trang đơn và theo dõi giao hàng của khách thuộc module này — §5.2) |
| [07 Picking](../../warehouse/07-picking/README.md) / [08 Kiểm thùng & Dán nhãn giao hàng](../../warehouse/08-packing/README.md) / [09 Shipping](../../warehouse/09-shipping/README.md) | Quản lý kho release lệnh xuất nguyên thùng **theo đợt giao** (về khu chờ xuất hoặc khu xuất hàng); 09 cảnh báo (không chặn) khi bàn giao đợt giao chưa tới ngày bắt đầu cửa sổ giao; đẩy cập nhật fulfillment về; `Packed` (đã kiểm đủ thùng & dán nhãn) là mốc hết huỷ và khoá địa chỉ giao; thiếu thùng không phân bổ lại được (07 §4.4 bước 11, 08 §4.2 bước 4) → thẻ "Đơn thiếu N thùng" (§4.14), hướng chờ sản xuất huỷ dòng lấy hàng thiếu và cho phân bổ bổ sung vào cùng task khi hàng về; mọi đơn giao nguyên chuyến; 09 cung cấp tên hãng, mã vận đơn, biển số, mốc hành trình theo từng xe và kết quả giao (Quản lý kho ghi / sửa tay); Quản lý kho của kho xuất **ước tính tải** cho đơn / đợt giao ở 09 §4.0, hết hiệu lực khi đổi kho xuất (BR-35, *✅ 2026-11-29*) |
| [16 · Sales Chat](../16-sales-chat/README.md) | Kênh tiếp nhận yêu cầu huỷ / trả hàng, báo trễ và thoả thuận **dời cửa sổ giao** (tin nhắn khách đồng ý dùng làm bằng chứng); **thẻ hành động duyệt mẫu in** (Sale gửi); **thẻ "Đơn thiếu N thùng"** — khách chọn hướng xử lý thiếu thùng, lựa chọn là bằng chứng (§4.14) |
| [18 · Customer Information](../18-customer-information/README.md) | Lịch sử đơn gắn hồ sơ khách; **Sale phụ trách khách** nhận thông báo của đơn và được báo khi người khác làm hộ việc vận hành (BR-32) |
| [21 · E-invoice](../21-e-invoice/README.md) | Hoá đơn theo từng lần giao thành công hiển thị trên trang đơn của khách (§5.2); trả hàng được duyệt hoàn tiền → nháp hoá đơn điều chỉnh giảm; *(✅ 2026-12-01)* phí giao lại là dòng phí trên hoá đơn của shipment chở hàng hoàn — không có thì hoá đơn hàng kế tiếp, rồi hoá đơn phần phí còn lại — đúng một lần (§4.15) |
| [00 · System Overview](../../00-system-overview/README.md) | Order Management điều hành luồng Fulfillment; vai trò Sale, Điều phối sản xuất, Sales Manager, Quản lý kho |

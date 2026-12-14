# Thiết kế dữ liệu luồng giao hàng: phân xe → kết thúc đơn

> Duyệt 11/12/2026 (chủ dự án). Mỗi phần P1…P9 đưa migration của mình theo thiết kế này; đổi thiết kế thì sửa file này trong cùng PR.

> Nguồn nghiệp vụ: kltn-docs PR #111 (nhánh `docs/giao-nhan-dot1`) — 09 §3 "Dữ liệu tối thiểu", §4.2–§4.5, §5.1–§5.2;
> 17 §4.6, §4.15, §4.16, §5.7, §5.8; 15 BR-34…BR-39; 21 §4.1, §4.4.
> Lược đồ gốc: [schema.dbml](schema.dbml) đối chiếu với migration tới `V20270327000400`.
> Quyết định đã chốt (bảng "Cần bạn chốt", 11/12/2026): **thiết kế một lần, migration vào code ở phần dùng tới nó** (q2).

## 0. Quy ước chung

| Quy ước | Cách làm (theo code hiện có) |
|---|---|
| Kiểu trạng thái | `varchar` + `CHECK (... = ANY (ARRAY[...]))`, không dùng enum Postgres |
| Cột audit | `version`, `created_at`, `created_by`, `last_modified_at`, `last_modified_by` như mọi bảng |
| "Chỉ ghi thêm" | trigger `BEFORE UPDATE OR DELETE` từ chối (mẫu các bảng `*_change` / `dispatch_load_document_confirmation`) |
| "Bắt buộc 1–5 file" | constraint trigger `DEFERRABLE INITIALLY DEFERRED` kiểm khi commit (mẫu `V20270311000100__fulfillment_delivery_proof_required`) |
| Dữ liệu cũ "chỉ đọc" | giữ cột / giá trị cũ trong CHECK; trigger chặn **ghi mới** giá trị cũ (so `NEW` với `OLD`) |
| Tham chiếu khác schema | **FK thật** (ADR-0007); service kiểm trước, trả mã lỗi riêng; code Java chỉ đọc module khác qua `<module> :: api` |
| Version Flyway | đặt lúc viết migration ở từng phần (sau `V20270327000400`) |

Ký hiệu: **[Pn]** = migration vào ở Phần n. **(mới)** bảng mới, **(+)** thêm cột / giá trị, **(cũ)** giữ chỉ đọc.

---

## A. Xe, tài xế, chuyến

### A1. `fulfillment.driver_profile` (mới) — [P1]

| Cột | Kiểu | Ghi chú |
|---|---|---|
| `id` | uuid pk | |
| `user_id` | uuid not null **unique**, FK `identity.app_user` | user có role `DRIVER` (System Admin tạo — q3); kiểm role ở service qua `identity :: api` |
| `warehouse_id` | uuid not null, FK `warehouse.warehouse` | kho trực thuộc (BR-48); phải thuộc phạm vi kho của user |
| `license_class` | varchar(4) not null | CHECK hạng bằng theo Luật TTATGT 2024: `B`, `C1`, `C`, `D1`, `D2`, `D`, `BE`, `C1E`, `CE`, `D1E`, `D2E`, `DE` |
| `phone` | varchar(32) not null | |
| `status` | varchar(16) not null | `ACTIVE` (Đang làm) / `INACTIVE` (Ngưng) |
| `note` | varchar(500) | |
| audit | | |

`fulfillment.driver_profile_change` (mới) — nhật ký sửa giống `vehicle_change`: `driver_profile_id`, `change_key`, `field`/`before`/`after` (jsonb), `changed_by`, `changed_at`, `note`; chỉ ghi thêm.

`driver_profile_change.kind`: `CREATED` / `UPDATED` / `STATUS` / `TRANSFERRED` (chuyển kho có `from_warehouse_id`, lý do bắt buộc — như `vehicle_change`).

Ràng buộc:
- *(q5, 11/12/2026)* `warehouse_id` của hồ sơ phải nằm trong `identity.user_warehouse` của user (kiểm ở service qua `identity :: api`). Hồ sơ lệch kho (Admin gỡ kho khỏi user) thì không phân vào chuyến được (P2).
- Tài xế `INACTIVE` hoặc chuyển kho **không được** khi đang ở chuyến `ASSIGNED` / `DISPATCHED` (kiểm ở P2, khi chuyến có `driver_user_id`; P1 chưa có chuyến nào trỏ tới tài xế).

### A2. `fulfillment.dispatch_load` — [P2] phân xe, [P4] về kho

| Thay đổi | Chi tiết |
|---|---|
| (+) `status` | thêm `ASSIGNED`, `COMPLETED`; `VEHICLE_BOOKED`, `LOADING` (cũ) — trigger chặn chuyển **vào** hai giá trị này |
| (+) `vehicle_id` uuid | FK `fulfillment.vehicle(id)` (cùng schema) |
| (+) `driver_user_id` uuid | FK `fulfillment.driver_profile(user_id)` |
| (+) `assigned_at`, `assigned_by`, `assignment_note` varchar(500) | |
| (+) `completed_at`, `completed_by`, `completed_on_behalf` boolean | "Về kho" (BR-55); `on_behalf` = Quản lý kho nhập thay (GT-16) |
| CHECK mới | `ASSIGNED` ⇒ `vehicle_id`, `driver_user_id`, `assigned_at` not null; `COMPLETED` ⇒ `completed_at`, `completed_by` not null, không trước `dispatched_at`, và đã có tài xế **hoặc** `completed_on_behalf` *(P4, V20270330000200 — lệch bản đầu "đã có xe + tài xế": q3 P4 cho Quản lý kho "Về kho" nhập thay chuyến cũ không có tài xế; `ck_dispatch_load_vehicle` cũng nhận `COMPLETED` cho chuyến không có xe kế hoạch)*; `DISPATCHED` ⇒ (xe + tài xế) **hoặc** `vehicle_plate` (chuyến cũ) |
| **Chặn trùng (BR-49)** | unique index một phần `(vehicle_id) WHERE status IN ('ASSIGNED','DISPATCHED')` và `(driver_user_id) WHERE status IN ('ASSIGNED','DISPATCHED')` |
| Trigger | xe và tài xế cùng `warehouse_id` với chuyến; xe `AVAILABLE`, đúng loại xe của `load_plan_vehicle`; tài xế `ACTIVE` (lúc phân) |
| Chụp lại lúc phân *(q2 P2, 11/12/2026)* | `vehicle_plate`, `driver_name`, `driver_phone` **ghi lại** từ danh mục xe / hồ sơ tài xế mỗi lần phân (chứng từ, thông báo, cổng khách đọc từ đây; dấu nội dung bộ chứng từ đổi khi phân lại — BR-37) |
| (cũ) | `booked_*`, `booking_*`, `waybill_no`, `booked_price*`, `loading_started_*`, `carrier_representative`, `signature_ref` — không ghi mới |
| Cần xem lại ở P2 *(P3 gộp vào P2 — q1 P2)* | `ck_dispatch_load_dispatched` đang bắt `carrier_representative` và `vehicle_plate` not null → nới cho chuyến có `vehicle_id` |

**Mã chuyến (BR-24):** `dispatch_load.code` giữ làm mã chuyến. P2 kiểm: nếu `code` hiện chưa theo định dạng `<cty>-<kho>-<YYMMDD>-<NNN>-<Luhn>` (định dạng đang dùng cho `waybill_no`) thì đổi bộ sinh mã của chuyến mới sang định dạng đó; chuyến cũ giữ mã.

### A3. `fulfillment.load_assignment` (mới) — [P2]

Lịch sử phân / bỏ phân xe: `id`, `load_id`, `action` (`ASSIGN` / `UNASSIGN`), `vehicle_id`, `driver_user_id`, `note` / `reason` (bắt buộc với `UNASSIGN`), `acted_by`, `acted_at`; chỉ ghi thêm.

### A4. ~~Lịch hẹn nhận hàng~~ — bỏ (11/12/2026)

Chủ dự án quyết 11/12/2026: **lịch hẹn giao do người làm ngoài app** (gọi điện, Zalo…), cả phía công ty lẫn phía khách. Không có bảng lịch hẹn, không chặn phân xe theo lịch hẹn, không in lịch hẹn trên biên bản giao nhận, khách không xác nhận lịch hẹn trên cổng. **Bỏ luôn lý do giao thất bại `LATE`** (C1). Nhóm lỗi "vắng / từ chối dù đã hẹn" giữ — căn cứ là cuộc hẹn ngoài app, Sale ghi chú trên ca.

### A5. Chứng từ bàn giao — [P2] *(gộp từ P3 — q1 P2)*

`dispatch_load_document_print.load_status`: thêm `ASSIGNED` (`VEHICLE_BOOKED`, `LOADING` cũ). Nội dung băm (`content_hash`) thêm `vehicle_id`, `driver_user_id` (đổi xe / tài xế ⇒ phải in lại — BR-37).

### A6. Mỗi xe một shipment — [P2] *(BR-56, XR-7 — chủ dự án chốt 11/12/2026)*

Khi **chốt kế hoạch xếp xe**, shipment có thùng xếp trên nhiều xe được **tách**: giữ phần thùng trên xe đầu tiên (`seq` nhỏ nhất), phần thùng trên mỗi xe khác thành **shipment mới** — cùng đơn, cùng `pack_id` (nên cùng đợt giao), cùng kho, `READY_TO_DISPATCH`, mã `<số đơn>-S<n>` kế tiếp còn trống, `partial` + ghi chú nêu shipment gốc, một dòng `shipment_event` `READY_TO_DISPATCH`. Nhãn thùng không ghi mã shipment ⇒ không in lại. Mỗi chuyến chỉ liệt kê shipment của riêng nó; shipment `HANDED_OVER` cùng xe của nó. Mở lại / huỷ kế hoạch: shipment đã tách giữ nguyên. Kiện để lại (không xếp) vẫn tách ở lần bàn giao đầu tiên như cũ. Code: `ShipmentsPerVehicle` (trong `LoadPlanService.confirm`, cùng giao dịch, thứ tự khoá: kế hoạch → shipment theo id → ghi shipment mới → ghi kế hoạch → ghi thùng → chuyến).

| Thay đổi | Chi tiết |
|---|---|
| (+) `load_plan.shipments_span_vehicles` boolean not null default false | `true` chỉ cho kế hoạch `CONFIRMED` đã có chuyến `LOADING` / `DISPATCHED` / `COMPLETED` lúc chạy migration và còn shipment trên nhiều xe — giữ cách cũ "LP-3" (`HANDED_OVER` ở xe cuối). Không bao giờ đổi (trigger `tg_load_plan_shipments_span`; trừ `fulfillment.replay_history = 'on'`) |
| Trigger `tg_dispatch_load_shipment_check` (+) | một shipment **active** trên tối đa **một** chuyến chưa `CANCELLED`; ngoại lệ: hai chuyến cùng một kế hoạch có `shipments_span_vehicles`, hoặc `replay_history`. Kiểm cả khi đổi `shipment_id` của dòng (trigger thêm `UPDATE OF shipment_id`) |
| Trigger `tg_package_in_load_plan` (+) | thùng đang trong kế hoạch chỉ đổi shipment sang đúng shipment mà dòng `load_plan_package` của nó đã ghi (tách: ghi dòng kế hoạch trước, thùng sau) |
| Trigger `tg_load_plan_package_check` (+) | dòng kế hoạch đang active chỉ đổi sang shipment `READY_TO_DISPATCH` **cùng đơn**, cùng kho với kế hoạch; ràng buộc trễ `tg_load_plan_package_shipment_agrees` (DEFERRABLE INITIALLY DEFERRED): lúc commit, dòng active và thùng của nó cùng một shipment |
| Bất biến hai lần | aggregate `LoadPlan.moveToShipment` / `shipmentsSpanningVehicles`, `DispatchLoad.addShipment` (`SHIPMENT_ON_ANOTHER_LOAD`) + các trigger trên |

Hệ quả chấp nhận: nhiều mã shipment hơn; mỗi lần xe giao một hoá đơn nháp. Đơn không cho giao một phần: các shipment còn lại của đơn trong cùng kế hoạch được tính là "đi cùng" (`ShipmentHandover.leavingWith`), nên shipment của xe đầu được bàn giao ngay.

---

## B. Mốc hành trình — [P4]

`fulfillment.tracking_milestone`:

| Thay đổi | Chi tiết |
|---|---|
| (+) `milestone` | thêm `DEPARTED`, `ARRIVED`, `RETURNED`; `PICKED_UP`, `IN_TRANSIT` (cũ) |
| (+) `shipment_id` uuid | bắt buộc với `ARRIVED`, null với `DEPARTED` / `RETURNED` *(bỏ `attempt_no` — q2 P5, 11/12/2026: không giao lại tại chỗ)* |
| (+) `entered_on_behalf` boolean not null default false | |
| `carrier_reported_at` | nullable cho mốc mới (chỉ chuyến cũ có) |
| Unique | bỏ unique `(load_id, milestone)`; thay bằng: `(load_id, milestone) WHERE milestone IN ('DEPARTED','RETURNED','PICKED_UP','IN_TRANSIT')` và `(shipment_id) WHERE milestone = 'ARRIVED'` |
| Chỉ ghi thêm | trigger chặn UPDATE / DELETE |
| (+) `note` varchar(500) *(P4)* | bắt buộc khi `entered_on_behalf` (lý do nhập thay, GT-16) |
| Trigger *(P4, V20270330000100)* | `tg_tracking_milestone_journey`: không ghi mới mốc cũ (trừ `fulfillment.replay_history`); mốc mới chỉ khi chuyến `DISPATCHED`; `ARRIVED` / `RETURNED` sau `DEPARTED`; `ARRIVED` cho shipment trên chuyến chưa có kết quả; `RETURNED` khi không còn shipment chờ kết quả. `tg_tracking_milestone_returned` (deferred): `RETURNED` ⇔ chuyến `COMPLETED` lúc commit |

`RETURNED` ghi cùng transaction với `dispatch_load.status = COMPLETED`.

*(P4 — diễn giải "còn `HANDED_OVER`")*: shipment "chờ kết quả" = `HANDED_OVER`, **hoặc** `READY_TO_DISPATCH` khi nó trải trên nhiều xe (LP-3) và xe này rời kho trước xe cuối — shipment chỉ thành `HANDED_OVER` khi xe cuối chở nó rời kho. Với một chuyến thường hai cách hiểu trùng nhau.

---

## C. Kết quả giao — [P5] (tài xế ghi), [P6] (Quản lý kho sửa)

### C1. `fulfillment.shipment` (+)

- `status`: thêm `DELIVERED_WITH_EXCEPTIONS`.
- ~~`current_attempt_no`~~ (bỏ — q2 P5); `delivered_on` date (ngày giao = ngày tài xế ghi = ngày lập hoá đơn — 21 §4.1).
- `failure_reason`: tập mới `CUSTOMER_ABSENT`, `REFUSED`, `WRONG_ADDRESS`, `VEHICLE_ISSUE`, `OTHER`; `LOST`, `DAMAGED` (cũ). *(11/12/2026: bỏ `LATE` — tới trễ ghi `OTHER` kèm ghi chú.)* `OTHER` ⇒ `failure_note` not blank (giữ).

### C2. `fulfillment.delivery_record` (mới) — *đổi từ `delivery_attempt` (q2 P5, 11/12/2026): bỏ giao lại tại chỗ ⇒ mỗi shipment **một** bản ghi giao, unique `shipment_id`; bảng dưới giữ để đối chiếu, bỏ `attempt_no`*

| Cột | Ghi chú |
|---|---|
| `id`, `shipment_id` | unique `(shipment_id)` |
| `load_id` | chuyến chở lần giao này |
| `arrived_milestone_id` | mốc `ARRIVED` của lần giao |
| `result` | `DELIVERED` / `DELIVERED_WITH_EXCEPTIONS` / `FAILED` |
| `failure_reason`, `failure_note` | bắt buộc khi `FAILED` |
| `receipt_reservation` varchar(1000) | nội dung bảo lưu khách ghi |
| `recorded_by`, `recorded_at`, `entered_on_behalf` | |

Chỉ ghi thêm. Ràng buộc trigger: chuyến chưa `COMPLETED` (BR-55); chỉ ghi khi shipment còn `HANDED_OVER` (một lần mỗi shipment — q2 P5).

### C3. `fulfillment.shipment_carton_outcome` (mới)

`id`, `shipment_id`, `package_id` (thùng — `fulfillment.package`), `outcome` (`RECEIVED` / `REFUSED` / `MISSING`), `refusal_reason` (`WET` / `TORN` / `CRUSHED` / `WRONG_ITEM` *(bỏ `CUSTOMER_OTHER` — q1 P7)*), `note`, `recorded_by`, `recorded_at`, `correction_id` (null = do tài xế ghi), `superseded_at`.
- CHECK `outcome = 'REFUSED'` ⇔ `refusal_reason IS NOT NULL`.
- Unique một phần `(shipment_id, package_id) WHERE superseded_at IS NULL`.
- Sửa kết quả từng thùng (P6) = bộ dòng mới có `correction_id`, bộ cũ `superseded_at`.
- Deferred trigger: lần giao `DELIVERED_WITH_EXCEPTIONS` có ≥ 1 `RECEIVED` và ≥ 1 `REFUSED`/`MISSING`, phủ **đủ mọi thùng** của shipment; `DELIVERED` không cần dòng thùng.

### C4. File và ảnh

| Loại | Chỗ lưu |
|---|---|
| POD (1–5, ảnh / PDF) | `fulfillment.shipment_pod_file` (+) `delivery_record_id` — dòng mới có đúng một trong `delivery_record_id` / `correction_id` |
| Ảnh giao thất bại (1–5), ảnh thùng từ chối (≥ 1 / thùng), ảnh sự cố | `fulfillment.delivery_photo` (mới): `id`, `kind` (`FAILURE_EVIDENCE` / `REFUSAL` / `INCIDENT`), `delivery_record_id?`, `carton_outcome_id?`, `incident_id?`, storage (`storage_key`, `file_name`, `content_type`, `size_bytes`), `uploaded_by`, `uploaded_at`; CHECK đúng một khoá theo `kind` |
| File chứng cứ khi sửa (1–5) | giữ `delivery_outcome_correction_file` |

Deferred trigger kiểm số file như `V20270311000100`.

### C5. `fulfillment.transport_incident` (mới) — BR-53

`id`, `load_id`, `vehicle_id`, `driver_user_id`, `shipment_id?`, `type` (`LOST` / `DAMAGED` / `OTHER`), `cause` varchar(1000) not null, `recorded_by`, `recorded_at`, `entered_by_manager` boolean, `cancelled_at`, `cancelled_by`, `cancel_reason`.
`fulfillment.transport_incident_package` (mới): `(incident_id, package_id)` pk.
Ràng buộc (deferred, P5): thùng `MISSING` hoặc `REFUSED` vì `WET` / `TORN` / `CRUSHED` phải nằm trong một sự cố chưa huỷ.

### C6. `fulfillment.delivery_outcome_correction` (+) — [P6]

`from_status` / `to_status` thêm `DELIVERED_WITH_EXCEPTIONS`; (+) `carton_outcomes_changed` boolean; lý do giao thất bại dùng tập mới (C1).

### C7. `ordering.order_shipment` (+) — [P5]

`status` thêm `DELIVERED_WITH_EXCEPTIONS`; (+) `received_package_count` int, `delivered_on` date.
`ordering.order_shipment_line` (+) `received_cartons` int — số thùng khách nhận theo dòng đơn (hoá đơn, thẻ giao thiếu). *P5 kiểm: `quantity` hiện là số cái hay số thùng.*

---

## D. Phía đơn — [P7]

### D1. `ordering.delivery_failure_case` (+) — viết lại theo GT

| Thay đổi | Chi tiết |
|---|---|
| (+) `status` | thêm `AWAITING_CUSTOMER` (Chờ khách hẹn lại) |
| ~~(+) `origin`~~ | bỏ (q1 P7, 11/12/2026): không còn `CUSTOMER_OTHER`, ca chỉ cho shipment `Delivery Failed` |
| (+) `fault_group` | `CUSTOMER` / `SELLER` (Sale ghi — GT-1); `decided_cause` (cũ) |
| (+) `first_failed_on` date, `reply_due_on` date | hạn N ngày từ lần thất bại đầu, không reset (GT-4) |
| (+) `closed_reason` | `REDELIVERED_ON_SITE` / `REDELIVERED` / `TERMINATED` / … |
| (cũ) | `carrier_claim`, `failed_trip_fee`, `fee_installment_id`, `straight_to_check`, `redelivery_fee_*` (chuyển sang D2) |

`ordering.delivery_failure_decision` (mới): mỗi lần Sale quyết một dòng (ca quay lại "Chờ Sale quyết định" thì quyết lại — GT-30): `case_id`, `seq`, `decision` (`REDELIVER_SEPARATE` / `REDELIVER_WITH_NEXT_BATCH` / `REDELIVER_NEW_ADDRESS` / `HOLD_FOR_CUSTOMER` / `TERMINATE`), `termination_basis` (`AGREED` / `NOTICE`), `travels_with_batch_id`, `address_amendment_id`, `fee_net`, `fee_tax_rate`, `fee_tax`, `fee_installment_id`, `redelivery_shipment_id`, `decided_by`, `decided_at`, `on_behalf`, `note`, `withdrawn_at`, `withdrawn_reason`.

Cờ "Giao thất bại — chờ xử lý" của đợt giao: **suy ra** từ ca chưa đóng (không lưu cột).

### D2. Thẻ "Giao thiếu N thùng" (mới)

`ordering.delivery_shortfall_card`: `id`, `order_id`, `shipment_id`, `delivery_batch_id`, `missing_cartons`, `threshold_cartons`, `above_threshold`, `status` (`SENT` / `ANSWERED` / `EXECUTED` / `SUPERSEDED` / `EXPIRED`), `choice` (`MAKE_UP_WITH_NEXT_BATCH` / `REDUCE`), `choice_source` (`CUSTOMER` / `UNDER_THRESHOLD` / `EXPIRED` / `NO_NEXT_BATCH`), `chosen_by`, `chosen_at`, `choice_snapshot` jsonb (bằng chứng), `choose_due_on`, `target_batch_id`, `make_up_shipment_id`, `payable_choice` (`REFUND` / `CREDIT`), `executed_by`, `executed_at`, `on_behalf`, `superseded_by_id`, `chat_message_id`.
`ordering.delivery_shortfall_card_line`: `card_id`, `order_line_id`, `sku`, `shipment_cartons`, `received_cartons`, `missing_cartons`, `reason`.

### D3. Bớt — "giảm do bớt" (mới)

`ordering.order_reduction`: `id`, `order_id`, `source` (`SHORTFALL_CARD` / `CLAIM`), `source_id`, `executed_by`, `executed_at`, `reverted_at`, `reverted_by`, `revert_reason` (huỷ bớt — TT-9).
`ordering.order_reduction_line`: `reduction_id`, `order_line_id`, `delivery_batch_id`, `cartons`, `unit_price_gross`, `amount`.
Số thùng của `delivery_batch_line` / dòng đơn giảm trực tiếp, bản ghi bớt để hoàn nguyên.

### D4. Điều khoản hợp đồng (14 BR-50) — điều kiện trước của P7

`ordering.sales_contract` đã có `failed_delivery_reply_days`, `return_window_days`. Ngưỡng thiếu nhỏ = **`quantity_tolerance_percent` "Dung sai số lượng (%)"** có sẵn (Sale nhập khi lập hợp đồng; hợp đồng trước 10/12/2026 không áp — GT-27; q2/q3 P7, 11/12/2026); cần (+) `shortfall_choice_days` (Sale nhập, mặc định 7), `failed_delivery_fee_clause` boolean; hợp đồng ký trước 10/12/2026 để null (⚠️ GT-27, GT-28). *(`quantity_tolerance_percent` trước đây coi là cũ theo GN-4 — nay dùng lại làm ngưỡng, 11/12/2026.)*

### D5. Hàng hoàn (03) — `procurement.goods_receipt_return_cartons` (+)

(+) `source` (`FAILED_SHIPMENT` / `REFUSED_CARTON`): nhận cả thùng bị từ chối của shipment `DELIVERED_WITH_EXCEPTIONS`. Mọi thùng vào `QUARANTINE` (bỏ "chờ ở khu xuất hàng" của D117). Shipment → `RETURNED` chỉ khi là shipment `DELIVERY_FAILED`.

---

## E. Tiền — [P8]

| Bảng | Thay đổi |
|---|---|
| `payment.installment` (+) | `parent_installment_id` (đợt con "phần còn lại" — BR-38), `split_role` (`ORIGINAL` / `REMAINDER`); đợt con `reached_at` null tới khi giao bù `Delivered` |
| `payment.installment_reduction` (+) | `reduction_id` (bớt — BR-37); `settlement_id` nullable; CHECK đúng một trong hai |
| `payment.customer_credit` (mới) | khoản trừ (BR-36): `code`, `customer_id`, `source_order_id`, `source_kind`, `source_id`, `amount`, `used_amount`, `refunded_amount`, `status` (`OPEN` / `USED` / `REFUNDED`) |
| `payment.customer_payable` (mới) | số tiền phải trả khách của đơn: `order_id`, `source_kind`, `source_id`, `amount`, `choice` (`REFUND` / `CREDIT` / null = hoàn), `credit_id`, `refunded_amount`; tổng hợp "phải hoàn / đã hoàn / thành khoản trừ / còn phải hoàn" (BR-39) |
| `payment.payment_receipt` (+) | `kind` (`BANK` / `OFFSET`), `customer_credit_id`; `OFFSET` ⇒ không có tham chiếu sao kê (nới `reference not null`) |
| Phí giao lại | giữ khoản `FAILED_TRIP_FEE`; liên kết từ `delivery_failure_decision.fee_installment_id` |

## F. Hoá đơn — [P6]

`invoicing.einvoice`: hoá đơn nháp theo **số thùng nhận**; sửa giảm ⇒ `ADJUSTMENT` giảm (có sẵn); sửa tăng sau phát hành ⇒ `ADJUSTMENT` tăng (TT-9). *P6 kiểm: `ADJUSTMENT` hiện có phân biệt tăng / giảm chưa; nếu chưa (+) `adjustment_direction`.*

## G. Đơn — [P9]

Không thêm trạng thái. Không ghi mới `DELIVERY_FAILED`, `REFUNDED`, `PARTIALLY_REFUNDED` (cũ). Điều kiện `COMPLETED` và `RETURNED → CLOSED` đổi ở code (`Order.complete()`, `OrderSettlementJob`), không đổi lược đồ — trừ điều kiện "không còn hồ sơ khiếu nại chưa đóng" (bảng khiếu nại thuộc đợt 3, ngoài luồng này).

---

## H. Chuyển đổi dữ liệu cũ

| Dữ liệu | Khi nào | Cách |
|---|---|---|
| Chuyến `VEHICLE_BOOKED` | P2 | → `PLANNED`; giữ `waybill_no`, biển số, tài xế, giá, file vận đơn chỉ đọc (09 §5.2 ⚠️) |
| Chuyến `LOADING` | P2 | để nguyên; in chứng từ + xác nhận bàn giao như `ASSIGNED` (09 §4.2 bước 8) |
| Chuyến `DISPATCHED` không có tài xế trên app | P4 | Quản lý kho nhập thay kết quả và "Về kho" (GT-16) |
| Mốc `PICKED_UP` / `IN_TRANSIT` | P4 | giữ, chỉ đọc |
| Lý do `LOST` / `DAMAGED` | P5 | giữ trên shipment / ca cũ, chỉ đọc |
| Ca giao thất bại cũ (D58) | P7 | giữ, không mở lại (17 §4.6 bước 20) |
| Đơn `DELIVERY_FAILED` / `REFUNDED` / `PARTIALLY_REFUNDED` | P9 | giữ; `REFUNDED`/`PARTIALLY_REFUNDED` tự đóng sau 30 ngày như cũ |
| `vehicle_type.available_count`, `rental_price` | — | đã chỉ đọc (#668); gỡ khi làm GT-23 |
| Kế hoạch `CONFIRMED` chưa xe nào `LOADING` / `DISPATCHED` / `COMPLETED` có shipment trên nhiều xe | P2 | migration tách như lúc chốt (A6): shipment mới, dòng kế hoạch, thùng, chuyến của xe đó; chuyến đổi `version` ⇒ bộ chứng từ đã in phải in lại |
| Kế hoạch `CONFIRMED` đã có xe đi / đang xếp, shipment trên nhiều xe | P2 | giữ cách cũ "LP-3" (`shipments_span_vehicles = true`), chỉ tới khi xe cuối rời kho |

## I. Migration theo phần

*(11/12/2026 — q3 P2, q2 P4, q1 P5: **P2 → P8 merge một đợt**, nhánh nối tiếp nhau.)*

| Phần | Migration |
|---|---|
| P1 | A1 (role `DRIVER` + quyền, `driver_profile`, `driver_profile_change`) |
| P2 | A2 (phân xe, chặn trùng `ASSIGNED` + `DISPATCHED`), A3, A5, nới `ck_dispatch_load_dispatched`, chuyển `VEHICLE_BOOKED`; A6 mỗi xe một shipment (`V20270329000500`) |
| P3 | *(gộp vào P2 — 11/12/2026)* |
| P4 | B, A2 phần `COMPLETED` |
| P5 | C1–C5, C7 |
| P6 | C6, F |
| P7 | D1–D5 |
| P8 | E |
| P9 | (không có, hoặc dọn trạng thái cũ) |

Mỗi migration đổi / bỏ dữ liệu có dòng kèm một `*MigrationUpgradeTest` và ca SQL đối kháng trong `tools/db/qa/` (BE CLAUDE.md §1).

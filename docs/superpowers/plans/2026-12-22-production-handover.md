# Bàn giao thành phẩm (PR 3) — kế hoạch thực hiện

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Điều phối bàn giao số thùng đã in xong; hệ thống mở phiếu nhập nháp cho kho đếm, và mỗi dòng lệnh sản xuất cho biết đặt / chờ kho nhận / đã nhập / còn phải làm.

**Architecture:** Bàn giao là một phiếu nhập DRAFT kèm số thùng khai. `procurement` giữ endpoint và phiếu; `order` giữ số khai cạnh sổ phiếu `production_order_receipt`, nên tự tính được tiến độ mà không phụ thuộc `procurement`. Phiếu nháp có số khai chiếm chỗ bằng số khai, không phải bằng số đang đếm dở.

**Tech Stack:** Java 21, Spring Boot 3.5, Spring Modulith 1.4, PostgreSQL 16, Flyway, JUnit 5, Testcontainers.

**Spec:** `docs/superpowers/specs/2026-12-22-warehouse-prints-and-handover-design.md`, mục 7. Làm sau khi đã bỏ đơn vị sản xuất (mục 5 và 6, PR 1 và 2).

## Global Constraints

- PR này không phá API nào: chỉ thêm endpoint, trường và quyền. `POST /goods-receipts/production` vẫn chạy.
- `procurement → order`, không bao giờ ngược lại. Không JOIN chéo schema trong code ứng dụng (trigger thì được, như hiện nay).
- Thứ tự khoá: đơn → lệnh sản xuất → khuôn → phiếu nhập → SKU → thùng.
- Migration chỉ thêm; phiên bản lớn hơn mọi migration đã merge. Lúc viết, mới nhất là `V20270422000202`; kiểm lại trước khi tạo file.
- Bất biến nói hai lần: ở service và ở database.
- Code và javadoc tiếng Anh; tiếng Việt chỉ ở `messages_vi.properties`, dữ liệu demo và tài liệu nghiệp vụ.
- Mã lỗi mới, đều 409: `HANDOVER_EXCEEDS_PRODUCTION_ORDER`, `RECEIPT_EXCEEDS_HANDOVER`, `HANDOVER_COUNTING_STARTED`.
- Quyền mới: `production-handovers:CREATE` cho PRODUCTION_COORDINATOR và SYSTEM_ADMIN.
- Các bước Commit chỉ chạy khi chủ repo đã đồng ý. Commit message không ghi tên công cụ.
- Test tích hợp cần Docker chạy (`docker info`). Lệnh chạy test: `mvn test -Dtest='…' -Dsurefire.failIfNoSpecifiedTests=false`.

## Review Focus

1. Hai lần bàn giao cùng lúc cho phần còn lại của một dòng: đúng một lần thành công (Task 3).
2. Bàn giao khi thủ kho đang có phiếu nháp mở bằng đường cũ, và ngược lại: hai bên không cộng vượt số đặt (Task 3).
3. Thủ kho huỷ phiếu bàn giao đã đếm dở: toàn bộ số khai trở lại "còn phải làm" (Task 3).
4. Đơn hàng bị huỷ khi bàn giao còn mở: rút bàn giao thì lệnh sản xuất dừng, như khi huỷ phiếu nháp thường (Task 3).
5. Một dòng khai nhưng kho không đếm thùng nào rồi xác nhận: tính là thiếu toàn bộ dòng đó và báo Điều phối (Task 4).

## File Structure

| File | Trách nhiệm |
|---|---|
| `db/migration/V20270422000300__ordering_production_handover.sql` | bảng số khai, trigger, hàm tính số thùng đã chiếm chỗ |
| `db/migration/V20270422000310__identity_production_handover_permissions.sql` | quyền |
| `order/internal/domain/ProductionOrderReceiptRepository.java` + adapter | đọc, ghi số khai |
| `order/api/ProductionOrderReceiving.java`, `ReceivableProductionOrder.java` | cửa cho `procurement` |
| `procurement/internal/service/GoodsReceipts.java`, `GoodsReceiptServiceImpl.java` | bàn giao, rút, giới hạn khi đếm và xác nhận |
| `procurement/internal/controller/ProductionHandoverController.java` | hai endpoint |
| `order/internal/service/ProductionOrderLabels.java`, `controller/ProductionOrderController.java` | bốn con số, danh sách bàn giao đang chờ |
| `contracts/ProductionHandedOver.java`, `ProductionHandoverCountedShort.java`, `notification/…/ProductionHandoverNotificationListener.java` | hai thông báo |

---

### Task 1: Số khai trong database

**Files:**
- Create: `src/main/resources/db/migration/V20270422000300__ordering_production_handover.sql`
- Create: `tools/db/qa/99_production_handover.sql`
- Regenerate: `docs/business-design/db-design/schema.dbml` (`tools/db/gen_dbml.py`)

**Interfaces:**
- Produces: bảng `ordering.production_order_receipt_line(goods_receipt_id UUID, production_order_line_id UUID, cartons INTEGER)`; hàm `ordering.production_line_committed_cartons(UUID) RETURNS INTEGER`.

- [ ] **Step 1: Viết kịch bản QA.** Theo khuôn của `22_production_receipts.sql` (fixture, ROLLBACK ở cuối, thay `demo.editor` bằng cùng người dùng). Lệnh mẫu có một dòng 12 thùng. Mỗi ý là một kiểm tra, "bị từ chối" nghĩa là SQLSTATE `23514`:
  - khai 8 rồi khai 4 trên phiếu nháp khác: được; khai thêm 1: bị từ chối;
  - phiếu cũ (không khai) đang đếm 5, khai 8: bị từ chối; khai 7: được;
  - đã khai 8, phiếu cũ đếm 5: bị từ chối lúc `SET CONSTRAINTS ALL IMMEDIATE`; đếm 4: được;
  - phiếu khai 8 mà đếm 9: bị từ chối; đếm 6: được;
  - phiếu có khai, đếm một dòng lệnh không nằm trong số khai: bị từ chối;
  - khai `cartons = 0`: bị từ chối; UPDATE hoặc DELETE số khai: bị từ chối;
  - khai dòng của một lệnh sản xuất khác: bị từ chối; khai trên phiếu đã có dòng đếm: bị từ chối;
  - huỷ phiếu khai 8: khai lại 12 trên phiếu mới: được;
  - xác nhận phiếu khai 8 với 6 thùng: `production_line_committed_cartons` trả 6.

- [ ] **Step 2: Chạy để thấy hỏng.** `mvn test -Dtest=RepositorySqlQaTest`. Mong đợi: FAIL, `relation "ordering.production_order_receipt_line" does not exist`.

- [ ] **Step 3: Viết migration.**
  - Bảng: khoá chính `(goods_receipt_id, production_order_line_id)`; `goods_receipt_id` tham chiếu `ordering.production_order_receipt(goods_receipt_id)`; `production_order_line_id` tham chiếu `ordering.production_order_line(id)` và có index; CHECK `cartons > 0`; COMMENT nêu nghĩa.
  - Hàm dùng chung cho cả hai trigger. Phiếu nháp có khai tính bằng số khai; mọi phiếu khác chưa huỷ tính bằng số đếm:

```sql
CREATE FUNCTION ordering.production_line_committed_cartons(p_line UUID) RETURNS INTEGER LANGUAGE sql STABLE AS $$
    SELECT (COALESCE((SELECT SUM(g.received_qty)
                        FROM procurement.goods_receipt_lines g
                        JOIN procurement.goods_receipts r ON r.id = g.receipt_id
                       WHERE g.production_order_line_id = l.id AND r.status <> 'CANCELLED'
                         AND NOT (r.status = 'DRAFT' AND EXISTS (
                                  SELECT 1 FROM ordering.production_order_receipt_line h
                                   WHERE h.goods_receipt_id = r.id))), 0) / l.units_per_carton
          + COALESCE((SELECT SUM(h.cartons)
                        FROM ordering.production_order_receipt_line h
                        JOIN procurement.goods_receipts r ON r.id = h.goods_receipt_id
                       WHERE h.production_order_line_id = l.id AND r.status = 'DRAFT'), 0))::INTEGER
      FROM ordering.production_order_line l WHERE l.id = p_line
$$;
```

  - `ordering.check_production_order_receipt_line()`, trigger AFTER INSERT OR UPDATE OR DELETE từng dòng: UPDATE/DELETE bị từ chối; INSERT khoá dòng lệnh `FOR UPDATE`, đòi sổ phiếu còn DRAFT, dòng thuộc đúng lệnh của phiếu, phiếu chưa có dòng đếm, và `production_line_committed_cartons(line) <= cartons` của dòng lệnh.
  - `CREATE OR REPLACE FUNCTION procurement.check_production_receipt_cartons()`: thay phép cộng bằng hàm trên, giữ nguyên câu báo lỗi; thêm: phiếu có số khai thì dòng đếm phải nằm trong số khai và số thùng không vượt số khai.

- [ ] **Step 4: Chạy lại.** `mvn test -Dtest='RepositorySqlQaTest,ProductionReceiptIntegrationTest'` và `python3 tools/verify.py`. Mong đợi: PASS, `verify.py` không báo lỗi. Sinh lại `schema.dbml`.

- [ ] **Step 5: Commit** `feat(order): keep the cartons handed over with the draft receipt`

---

### Task 2: `order` giữ số khai và cho biết phần đang chờ

**Files:**
- Modify: `order/internal/domain/ProductionOrderReceiptRepository.java`, `order/internal/repository/ProductionOrderReceiptRepositoryAdapter.java`
- Modify: `order/api/ProductionOrderReceiving.java`, `order/api/ReceivableProductionOrder.java`, `order/internal/service/ProductionOrderReceivingService.java`
- Modify: `order/internal/service/ProductionOrderLabels.java`, `order/internal/controller/ProductionOrderController.java`
- Test: `src/test/java/com/stockflow/order/ProductionHandoverProgressIntegrationTest.java`

**Interfaces:**
- Consumes: bảng của Task 1.
- Produces, trong repository:
  - `record OpenHandover(UUID productionOrderId, UUID receiptId, String receiptNumber, Instant openedAt, Map<UUID, Integer> cartonsByLine)`
  - `void handOver(UUID receiptId, Map<UUID, Integer> cartonsByLine)`
  - `List<OpenHandover> openHandovers(Collection<UUID> productionOrderIds)`: chỉ phiếu DRAFT có số khai, theo số phiếu
  - `Map<UUID, Integer> handedOver(UUID receiptId)`: rỗng với phiếu mở bằng đường cũ
- Produces, trong `ProductionOrderReceiving`:
  - `void openHandover(UUID productionOrderId, UUID receiptId, String receiptNumber, Map<UUID, Integer> cartonsByLine)`
  - `Map<UUID, Integer> handedOver(UUID receiptId)`
- Produces: `ReceivableProductionOrder` thêm thành phần cuối `Map<UUID, Map<UUID, Integer>> openHandovers` (phiếu → dòng lệnh → số thùng khai). Constructor 9 tham số hiện có truyền `Map.of()`.
- Produces, JSON của `ProductionOrder`: mỗi dòng thêm `awaitingReceiptCartons`, `remainingCartons`; lệnh thêm `openHandovers: [{receiptId, receiptNumber, openedAt, lines: [{productionOrderLineId, cartons}]}]`. `cartons` và `receivedCartons` giữ nguyên.

- [ ] **Step 1: Viết test hỏng.** Dùng `ProductionReceivables` để có lệnh SENT với dòng 12 thùng. Trong cùng transaction, tạo phiếu nháp bằng `GoodsReceipts`, vì `openHandover` cần phiếu có thật; các test này chuyển sang gọi `handOver` ở Task 3.
  - `aHandoverIsAwaitedUntilItIsSettled`: khai 8 → dòng 12 / 8 / 0 / 4, `openHandovers` có đúng một phần tử; huỷ phiếu → 12 / 0 / 0 / 12 và `openHandovers` rỗng.
  - `aDraftOfTheOldRouteIsNotAwaited`: phiếu cũ đang đếm 5 → `awaitingReceiptCartons` 0, `remainingCartons` 12.
  - `aHandoverIsRefusedWhereGoodsCannotBeReceived`: lệnh DRAFT → `PRODUCTION_ORDER_NOT_RECEIVABLE`.

- [ ] **Step 2: Chạy để thấy hỏng.** `mvn test -Dtest=ProductionHandoverProgressIntegrationTest`. Mong đợi: không biên dịch được vì thiếu `openHandover`.

- [ ] **Step 3: Viết code.** `openHandover` gọi `openReceipt` rồi `receipts.handOver`; phiếu đã đăng ký thì không ghi lần hai. `remainingCartons = max(cartons − awaiting − received, 0)`. Danh sách lệnh đọc `openHandovers` một lần cho cả trang, qua `ProductionOrderLabels`; `findAll` của `ProductionOrderReceivingService` cũng vậy.

- [ ] **Step 4: Chạy lại.** `mvn test -Dtest='ProductionHandoverProgressIntegrationTest,ProductionOrderIntegrationTest,ProductionProgressIntegrationTest,ModularityTest,ArchitectureTest'`. Mong đợi: PASS.

- [ ] **Step 5: Commit** `feat(order): show what a production order has handed over and still has to make`

---

### Task 3: Bàn giao, rút bàn giao và giới hạn khi đếm

**Files:**
- Modify: `procurement/internal/service/GoodsReceipts.java`, `GoodsReceiptServiceImpl.java`
- Modify: `procurement/internal/domain/GoodsReceiptRepository.java`, `procurement/internal/repository/GoodsReceiptRepositoryAdapter.java` và query JPA của nó
- Modify: `common/error/ErrorCode.java`, `src/main/resources/i18n/messages.properties`, `messages_vi.properties`
- Test: `src/test/java/com/stockflow/procurement/ProductionHandoverIntegrationTest.java`

**Interfaces:**
- Consumes: mọi thứ Task 2 sinh ra.
- Produces, trong `GoodsReceipts`:
  - `record HandOver(UUID productionOrderId, List<HandedOver> lines, String note)`
  - `record HandedOver(UUID productionOrderLineId, int cartons)`
  - `ReceiptView handOver(HandOver command, UUID userId)`
  - `ReceiptView withdrawHandover(UUID receiptId, UUID userId)`
  - `record HandoverLineView(UUID productionOrderLineId, String sku, int handedOverCartons, int countedCartons)`; `ReceiptView` thêm thành phần cuối `List<HandoverLineView> handover`, rỗng với phiếu cũ. Kho cần danh sách này vì phiếu vừa bàn giao chưa có dòng đếm nào.
- Changes: `unitsOnOtherProductionReceipts(Iterable<UUID>, UUID)` thành `unitsOnProductionReceipts(Iterable<UUID> productionOrderLineIds, Set<UUID> excludingReceiptIds)`.

- [ ] **Step 1: Viết test hỏng.** Dòng 12 thùng, mỗi thùng 50 cái, trừ khi ghi khác:

| Test | Khẳng định |
|---|---|
| `handedOverOpensADraftForTheWarehouse` | bàn giao 8 → phiếu DRAFT ở kho nhận, `receivedBy` là Điều phối, `handover` = [8, đếm 0], `lines` rỗng |
| `countedShortIsStillToBeMade` | bàn giao 8, đếm 6, xác nhận → 12 / 0 / 6 / 6, lệnh PARTIALLY_RECEIVED; bàn giao tiếp 6, đếm 6 → RECEIVED |
| `neverMoreThanRemains` | bàn giao 8 rồi 5 → `HANDOVER_EXCEEDS_PRODUCTION_ORDER`, trường `lines[0].cartons`; lệnh hai dòng vượt cả hai → lỗi nêu cả hai dòng |
| `neverCountedAboveTheHandover` | bàn giao 8, đếm 9 → `RECEIPT_EXCEEDS_HANDOVER` ở `lines[0].packages`; đếm một dòng không khai → cùng mã ở `lines[0].productionOrderLineId` |
| `sharesTheRoomWithTheOldRoute` | phiếu cũ đếm 5: bàn giao 8 bị từ chối, bàn giao 7 được; sau đó phiếu cũ đếm 6 → `RECEIPT_EXCEEDS_PRODUCTION_ORDER` |
| `twoHandoversAtOnce` | hai luồng cùng bàn giao 12 → đúng một phiếu, bên kia `HANDOVER_EXCEEDS_PRODUCTION_ORDER` |
| `badLinesAreRefused` | danh sách rỗng hoặc 0 thùng → `VALIDATION_FAILED`; dòng lặp → `DUPLICATE_RECEIPT_LINE`; dòng của lệnh khác → `RECEIPT_LINE_NOT_ON_PRODUCTION_ORDER` |
| `withdrawnBeforeCounting` | rút → CANCELLED, còn phải làm 12; đã đếm → `HANDOVER_COUNTING_STARTED`; đã xác nhận → `INVALID_RECEIPT_TRANSITION`; phiếu cũ → `GOODS_RECEIPT_NOT_FOUND` |
| `cancelledByTheWarehouseWhileCounting` | bàn giao 8, đếm 3, thủ kho huỷ → còn phải làm 12, thùng đã dán VOID |
| `withdrawnAfterItsOrderWasCancelled` | bàn giao, huỷ đơn, rút → lệnh sản xuất CANCELLED |

- [ ] **Step 2: Chạy để thấy hỏng.** `mvn test -Dtest=ProductionHandoverIntegrationTest`. Mong đợi: không biên dịch được vì thiếu `handOver`.

- [ ] **Step 3: Viết code.**
  - Một hàm riêng `cartonsElsewhere(ReceivableProductionOrder production, Collection<UUID> lineIds, UUID receiptId)` trả số thùng theo dòng lệnh: số đếm của các phiếu khác, **bỏ** mọi phiếu có trong `openHandovers`, **cộng** số khai của các bàn giao đó trừ `receiptId`. Dùng ở bốn nơi: `handOver`, `replaceLines`, `requireWithinProductionOrder`, `view`.
  - `handOver` theo đúng trình tự của `createForProductionOrder`: `find`, kiểm kho, `lock`, `requireReceivable`, kiểm mọi dòng rồi mới ném lỗi, lưu phiếu, `openHandover`. Phần tạo phiếu dùng chung thì tách ra một hàm.
  - `replaceLines` và xác nhận: phiếu có `handedOver` khác rỗng thì kiểm thêm giới hạn số khai.
  - `withdrawHandover` khoá như `cancelProduction`, kiểm ba điều kiện dưới khoá, rồi dùng chung phần huỷ với nó.
  - Câu lỗi tiếng Việt: "Số thùng bàn giao vượt phần còn phải làm của Đơn sản xuất", "Số thùng đếm vượt số đã bàn giao; phần dư cần một phiếu bàn giao khác", "Kho đã bắt đầu đếm phiếu này nên không rút bàn giao được".

- [ ] **Step 4: Chạy lại.** `mvn test -Dtest='ProductionHandover*Test,ProductionReceiptIntegrationTest,GoodsReceipt*Test,MessageBundleTest'`. Mong đợi: PASS; `overReceiptRefusedCountingAnotherDraft` không phải sửa.

- [ ] **Step 5: Commit** `feat(procurement): receive production goods from a handover`

---

### Task 4: Endpoint, quyền và thông báo

**Files:**
- Create: `procurement/internal/controller/ProductionHandoverController.java`, `procurement/internal/controller/dto/ProductionHandoverRequest.java`
- Modify: `GoodsReceiptResources.java`, `GoodsReceiptWebMapper.java`, `dto/GoodsReceiptResponse.java` (thêm `handover`)
- Create: `src/main/resources/db/migration/V20270422000310__identity_production_handover_permissions.sql`
- Create: `contracts/ProductionHandedOver.java`, `contracts/ProductionHandoverCountedShort.java`, `notification/internal/service/ProductionHandoverNotificationListener.java`
- Modify: `src/test/java/com/stockflow/support/PermissionMatrixTest.java`, hai file i18n
- Test: `src/test/java/com/stockflow/procurement/ProductionHandoverHttpTest.java`, `src/test/java/com/stockflow/notification/ProductionHandoverNoticeIntegrationTest.java`

**Interfaces:**
- Consumes: `GoodsReceipts.handOver`, `withdrawHandover`.
- Produces: `GoodsReceiptResources.PRODUCTION_HANDOVERS = "production-handovers"`, actions `{CREATE}`.
- Produces: `POST /api/v1/goods-receipts/production/handovers` với `{productionOrderId, lines: [{productionOrderLineId, cartons}], note}` → 201; `POST /api/v1/goods-receipts/{receiptId}/handover-withdrawal` → 200. Cả hai trả `GoodsReceiptResponse`.
- Produces:
  - `ProductionHandedOver(UUID eventId, UUID receiptId, String receiptNumber, UUID productionOrderId, String productionOrderCode, UUID warehouseId, int cartons, Instant at)`
  - `ProductionHandoverCountedShort(UUID eventId, UUID receiptId, String receiptNumber, UUID productionOrderId, String productionOrderCode, int handedOverCartons, int countedCartons, Instant at)`

- [ ] **Step 1: Viết test hỏng.**
  - HTTP: Điều phối bàn giao → 201; Điều phối gọi `PUT /{id}/lines` và `/confirmation` → 403; thủ kho gọi bàn giao và rút → 403; `cartons: 0` và `lines: []` → 400 `VALIDATION_FAILED`.
  - `PermissionMatrixTest`: `production-handovers:CREATE` = {PRODUCTION_COORDINATOR, SYSTEM_ADMIN}.
  - Thông báo: bàn giao → người giữ `procurement-goods-receipts:CREATE` ở kho nhận có một tin INFO, người kho khác không có. Xác nhận thiếu → người giữ `production-handovers:CREATE` có một tin WARN nêu số khai và số đếm. Hai dòng khai mà chỉ đếm một dòng → tin nêu tổng thiếu gồm cả dòng kia. Đếm đủ → không có tin WARN. Phát lại sự kiện → không có tin thứ hai.

- [ ] **Step 2: Chạy để thấy hỏng.** `mvn test -Dtest='ProductionHandoverHttpTest,ProductionHandoverNoticeIntegrationTest,PermissionMatrixTest'`. Mong đợi: FAIL (404, thiếu quyền, thiếu lớp sự kiện).

- [ ] **Step 3: Viết code.**
  - Migration quyền theo khuôn `V20270421000700`, có tăng `app_role.version` của các vai trò được cấp.
  - `handOver` phát sự kiện đầu; xác nhận phát sự kiện sau khi tổng đếm nhỏ hơn tổng khai.
  - Listener theo khuôn `ProductionOrderArrivalNotificationListener`: khoá chống trùng `production-handed-over:<receiptId>` và `production-handover-short:<receiptId>`; link của kho `/procurement/goods-receipts/<receiptId>`, link của Điều phối `/production/orders/<productionOrderId>`.

- [ ] **Step 4: Chạy lại.** Lệnh ở Step 2 thêm `,MessageBundleTest,ModularityTest,ArchitectureTest`. Mong đợi: PASS.

- [ ] **Step 5: Commit** `feat(procurement): let the coordinator hand finished cartons over to the warehouse`

---

### Task 5: Dữ liệu demo, tài liệu và kiểm tra cuối

**Files:**
- Create: `src/main/resources/db/demo/V20270422000320__demo_production_handover.sql`
- Modify: `CLAUDE.md` (mục "Production orders and receiving"), tài liệu API của `GoodsReceiptController.createForProductionOrder`

- [ ] **Step 1: Demo.** Chọn lệnh IN_PRODUCTION hoặc PARTIALLY_RECEIVED đầu tiên theo mã còn ít nhất 1 thùng trống theo `production_line_committed_cartons`. Mở cho nó một phiếu bàn giao DRAFT, người mở là tài khoản Điều phối demo, khai một nửa phần trống của mỗi dòng, làm tròn lên. Không có lệnh phù hợp thì không ghi gì. Số phiếu lấy theo cách các demo cũ (`V20261222000500`).
- [ ] **Step 2: Tài liệu.** `CLAUDE.md` nêu: bàn giao là gì, bốn con số, phiếu nháp chiếm chỗ bằng số khai, hai bên trừ nhau trong thời gian còn đường cũ. Mô tả của `POST /goods-receipts/production` ghi rằng nó sẽ bỏ khi app kho chuyển sang bàn giao.
- [ ] **Step 3: Kiểm tra.** `python3 tools/verify.py`, rồi `mvn test -Dtest='RepositorySqlQaTest,Production*Test,GoodsReceipt*Test,Procurement*Test,PermissionMatrixTest,MessageBundleTest,ModularityTest,ArchitectureTest'`. Mong đợi: PASS. Phần còn lại của bộ test để CI chạy.
- [ ] **Step 4: Commit** `docs: describe the production handover`

## Không làm ở PR này

- Bỏ `POST /goods-receipts/production`: PR 4, sau khi app kho chuyển.
- Quy tắc mới phải ghi vào kltn-docs 03 và 17; repo đó không có trong phiên này.

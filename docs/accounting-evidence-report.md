# Accounting evidence: K2, K3, K5 and K10

Working tree only, branch `feat/accounting-evidence`. No commit, push or stash.

## Endpoints and fields

| Endpoint | Additions |
| --- | --- |
| `GET /api/v1/bank-transactions`, `GET /api/v1/bank-transactions/{id}` | Existing SePay id (`providerTransactionId`), reference, account, time and source retained. Added `matchedInstallments[]` (`installmentId`, `installmentSeq`, `installmentName`, `contractNumber`, `orderId`, `orderNumber`, `customerId`), `receiptNumber`, and singular `installmentSeq`, `installmentName`, `contractNumber`, `orderId`, `orderNumber` when exactly one installment matched. Customer labels resolve from the successful match, falling back to the original hint. Existing fields retained. |
| `GET /api/v1/bank-transactions/summary` | Same `status`, `from`, `to`, `amount` filters as list; returns `count`, `totalAmount`, `currency` over all matching rows. Both list and summary accept ISO dates: inclusive Vietnam business days; existing ISO instant syntax retains an exclusive upper bound. Existing list order retained. |
| `GET /api/v1/bank-transactions/{id}/raw` | Original SePay JSON; existing bank transaction READ permission plus back-office guard. |
| Existing payment receipt responses | Added `bankTransactionId`, `providerTransactionId`, `bankReference`; null for a manual receipt. |
| `GET /api/v1/reports/receivables` | Rows add `signingUnpaid`, `totalOwed = receivable + signingUnpaid`, `creditUsed = exposure`, `overdueForCreditCheck = overdue + signingOverdue`. Totals add `signingUnpaid`, `totalOwed`, `overdueForCreditCheck`. Existing `creditLimit`, exposure, buckets, available credit and signing-overdue meanings remain unchanged; `committedNotReached` remains separate from `totalOwed`. |
| `POST /api/v1/orders/{orderId}/delivery-batches/{batchId}/handover-grants` | Body `{ "reason": "..." }`, 1–500 nonblank characters. Reuses `sales-contracts:UPDATE`, the Sales permission already used to change batch windows. |
| `POST /api/v1/orders/{orderId}/delivery-batches/{batchId}/handover-grants/revocation` | Revokes the live grant before any handover of that batch. |
| `GET /api/v1/orders/{orderId}/handover-grants`, `GET /api/v1/handover-grants` | Accounting history, `page`/`size`, newest grant first; installment READ permission and back-office guard. Array entries: `id`, `orderId`, `batchId`, `reason`, `grantedBy`, `grantedAt`, `revokedBy`, `revokedAt`. |
| `GET /api/v1/installments/me/bank-transactions` | Customer installment READ permission. Paged newest bank time first, optional `orderId`/`installmentId`. Fields: `id`, `transactionAt`, `amount`, `content`, `bankReference`, `status` (`RECORDED`/`UNDER_REVIEW`), `installmentSeq`, `installmentName`, `contractNumber`, `orderNumber`, `receiptNumber`, `matchedInstallments`. No raw payload or internal review/ignore metadata. Customer id always resolves from the token. |

The schema has no separate receipt-number column: `receiptNumber` is the recorded receipt's `reference`, its existing display identifier. For bank-created receipts this equals the bank reference or `SEPAY-<provider id>` by existing BR-03. No new receipt numbering scheme was introduced.

Page enrichment uses bulk payment reads and the existing customer/identity API bulk lookups, without cross-schema joins. Successful receipt matches resolve through all receipt lines, including manual assignments to several installments. Singular fields stay null for multiple matches rather than choosing a misleading first installment. Customer matches are additionally filtered to the customer's own installments.

## The 1,009,000 difference

The screen carrying `overdueAmount` and `submittedAt` reads a **stored review snapshot**:

1. `SalesContractService.creditCheck` calls `PaymentServiceImpl.creditPosition`.
2. `InstallmentBookAdapter.overdue` sums `amount - reduced_amount - paid_amount` for **every milestone**, excluding PAID/CANCELLED, with `due_date < today`. The business day comes from `InstallmentService.today` in Asia/Ho_Chi_Minh. Due today is not overdue. BEFORE_DELIVERY has no financial due date and never enters this sum.
3. `ContractCreditReviewsAdapter.open` stores that sum in `ordering.contract_credit_review.overdue_amount` with `submitted_at`; the review response reads the stored figures. It does not recompute them when the screen is opened or the review is decided.

`ReceivablesAdapter` instead computes **current** unpaid amounts aged on today's business date. Its overdue buckets count reached AFTER_DELIVERY and CANCELLATION_FEE / FAILED_TRIP_FEE / ADDRESS_CHANGE_FEE. ON_SIGNING is excluded from those buckets and counted separately in `signingOverdue`. Therefore its `overdue + signingOverdue` equals the live credit overdue computation for the same rows and the same business date. Fee items are already included on both sides; unreached after-delivery commitments are exposure but not overdue. Neither computation has a 1,009,000 adjustment or rounding term.

The reported arithmetic is `113,689,450 - (90,162,450 + 22,518,000) = 1,009,000`. Code proves that the review number is historical and the receivables number is live. **The exact production installments/receipts responsible for that historical delta cannot be proved from this checkout**: it contains no database snapshot from the audit, and the literal amounts are absent from the seed. No financial computation was changed on an unverified assumption. The new `overdueForCreditCheck` exposes the same live definition explicitly, while retaining the review snapshot and its timestamp. `tools/db/accounting-evidence-diagnostic.sql` lists today's debt by milestone/item and stored reviews for a real customer id; it is read-only.

## K5: handover / payment assumptions checked

| Area checked | Result |
| --- | --- |
| `PaymentServiceImpl.dueBeforeHandover` → `InstallmentService`; `OrderServiceImpl` handover / goods-left / refusal-reasons paths | A live grant returns zero only for its non-null batch. Null-batch legacy/whole-order checks retain the debt gate. Order lock serializes grant/revoke with the actual handover. |
| `HandoverBlocksService` and delivery schedule | Reads all live grants once per order, shows the same zero gate for a granted batch; unpaid installment evidence remains visible. Other batches retain their original checks. |
| `InstallmentStanding`, payment amounts, `CreditPosition`, receivables | All still use actual outstanding amounts. A grant is neither a receipt nor credit approval. ON_SIGNING still counts in overdue; BEFORE_DELIVERY retains its null due date and separate reminder anchor. |
| Confirmation, `InstallmentReconciliation`, `CreditHoldService`, hold resolution | Existing confirmation and credit/inventory/payment hold gates remain. A grant alone cannot make a PENDING_PAYMENT or ON_HOLD order pickable. Changing this would exceed the requested handover gate, so it was not changed. |
| `Order.complete`, `Order.close`, `SettlementReadiness` | Already check actual debt before completion/closure. A granted unpaid batch can be delivered; the order correctly waits for collection before financial completion/closure. No assumption that shipment equals payment was removed. |
| `OrderSettlementService`, `OrderSettlement` cancellation/closure/return arithmetic and handed-over batch prioritization | Still settle actual paid/outstanding/reduced amounts. Grant does not enter any settlement or waive debt. |
| Receipt void checks | Existing restriction on voiding a receipt that paid signing/before-delivery goods already handed over remains. Relaxing voidability would be a separate financial rule and was not changed. |
| Invoicing drafts/issuance and delivery invoice readiness | Driven by delivery/fee facts, without requiring that the goods were paid. Grant changes no invoice amount or lifecycle. Existing Viettel provider `payment-status-paid` defaults to true as a deployment setting rather than a per-order balance; changing provider semantics is outside the gate scope and was not done. |
| Overdue scan and `InstallmentReminderService` | Read outstanding amounts and original due/reminder dates, without consulting grants. Still see signing debt and before-delivery reminder candidates after a grant. |
| `CartonCheckService.paymentDue`, `PackingCustomerPaymentListener`, staff packing listener | Packing already warns rather than blocks and reads real debt. Customer PACKING reminders remain. EN/VI copy now says payment is still owed and no longer promises every handover is blocked until payment. |

`payment.handover_grant` stores actors, times, reason and batch; revocations preserve history. Domain validation and SQL CHECKs cover mandatory reason and complete chronological revocation. Service check plus partial unique index prevent a second live grant. Both writes are audited. The service javadoc states order-row-first locking. Existing Sales permission is reused, so the role matrix is unchanged and no role-version bump is necessary.

## Evidence metadata correction

Previously both automatic and manual application called `BankTransaction.applied` without recording the successful customer/installment. APPLIED rows could retain null or stale review hints, which would make `customer_id = me` omit real customer payments. Successful application now records these evidence links; migration `V20270318000200` repairs existing APPLIED rows from their receipt customer and receipt lines (one installment only when unambiguous). It also adds `payment.bank_receipt_origin`, an append-only receipt-to-bank link, so a later void/reassignment does not erase the receipt's provenance. Existing APPLIED origins are backfilled; historical voided receipts whose link was already cleared before the migration cannot be linked with certainty and are not guessed from matching text. Amounts, receipts, installments and order states are untouched. Upgrade coverage is `BankMatchedEvidenceMigrationUpgradeTest`.

## Changed files and validation

Main changes are in payment controllers/response records, `BankEvidenceService` and its two payment-only queries, `HandoverGrantService`/repository/domain/controller, installment gate/schedule services, `ReceivablesAdapter`, `CustomerReceivable`, reporting rows/totals/response mapping, and the order implementation of the existing payment named interface. EN/VI bundles include the new conflict error and corrected packing wording. Two new migrations are above the previous newest `V20270317000200`. Adversarial SQL is `tools/db/qa/99_payment_handover_grant.sql`.

Tests added/updated: `AccountingEvidenceIntegrationTest`, `BankMatchedEvidenceMigrationUpgradeTest`, `BankFeedIntegrationTest`, `FullTruckloadOnCreditIntegrationTest`, `OrderEventListenersTest`, `HandoverBlocksServiceTest`, `HandoverGrantServiceTest`, `BankEvidenceServiceTest`, `BankEvidenceControllerTest`, `HandoverGrantTest`, `BankTransactionTest`, `AccountingReceivableTest`, and the permission matrix's own-data endpoint catalogue.

Validation:

- `PYTHONUTF8=1 python -X utf8 tools/verify.py`: passed, 4,584 Java files / 288 tables. The default Python launcher could not resolve its Windows Store runtime; the same script ran with the installed Android NDK Python interpreter.
- Maven 3.9.12 `-q -o test-compile`: passed. The user's Maven settings point at the pre-move cache path, so execution used `-Dmaven.repo.local=D:/01_Study/FPT/KLTN/_dev_caches/maven/repository`.
- Final targeted non-Docker run: **62 tests passed**, including the new/changed unit tests, `OrderEventListenersTest`, `ModularityTest`, `ArchitectureTest`, `MessageBundleTest` and `BaseLayerRegressionTest`.
- Targeted Testcontainers run was attempted: `AccountingEvidenceIntegrationTest`, `BankMatchedEvidenceMigrationUpgradeTest`, `BankFeedIntegrationTest`, `FullTruckloadOnCreditIntegrationTest`, `PermissionMatrixTest`, `RepositorySqlQaTest`. All **41 test errors** were Docker/container initialization failures, with no assertion failures; Docker's Windows named pipes return Access denied in this sandbox. Their application/SQL assertions remain unverified. The final provenance additions compile, but still require the targeted Docker run in an environment with daemon access.
- `git diff --check`: passed.

No frontend work, financial formula changes, status/hold bypasses, or full-suite run were included. The exact historical production rows behind the 1,009,000 delta remain unverified, as explained above.

## File manifest

- `docs/accounting-evidence-report.md`
- `src/main/java/com/stockflow/common/error/ErrorCode.java`
- `src/main/java/com/stockflow/order/internal/service/InstallmentOrdersAdapter.java`
- `src/main/java/com/stockflow/payment/api/CustomerReceivable.java`
- `src/main/java/com/stockflow/payment/api/HandoverBlocks.java`
- `src/main/java/com/stockflow/payment/api/InstallmentOrders.java`
- `src/main/java/com/stockflow/payment/api/PaymentService.java`
- `src/main/java/com/stockflow/payment/internal/controller/BankTransactionController.java`
- `src/main/java/com/stockflow/payment/internal/controller/dto/BankTransactionResponse.java`
- `src/main/java/com/stockflow/payment/internal/controller/dto/PaymentReceiptResponse.java`
- `src/main/java/com/stockflow/payment/internal/controller/HandoverGrantController.java`
- `src/main/java/com/stockflow/payment/internal/controller/MyBankTransferController.java`
- `src/main/java/com/stockflow/payment/internal/controller/PaymentReceiptController.java`
- `src/main/java/com/stockflow/payment/internal/controller/PaymentWebMapper.java`
- `src/main/java/com/stockflow/payment/internal/domain/BankEvidence.java`
- `src/main/java/com/stockflow/payment/internal/domain/BankTransaction.java`
- `src/main/java/com/stockflow/payment/internal/domain/HandoverGrant.java`
- `src/main/java/com/stockflow/payment/internal/repository/BankEvidenceQuery.java`
- `src/main/java/com/stockflow/payment/internal/repository/BankTransactionLogAdapter.java`
- `src/main/java/com/stockflow/payment/internal/repository/BankTransferReadQuery.java`
- `src/main/java/com/stockflow/payment/internal/repository/HandoverGrantRepository.java`
- `src/main/java/com/stockflow/payment/internal/repository/ReceivablesAdapter.java`
- `src/main/java/com/stockflow/payment/internal/service/BankEvidenceService.java`
- `src/main/java/com/stockflow/payment/internal/service/BankTransactionService.java`
- `src/main/java/com/stockflow/payment/internal/service/HandoverBlocksService.java`
- `src/main/java/com/stockflow/payment/internal/service/HandoverGrantService.java`
- `src/main/java/com/stockflow/payment/internal/service/InstallmentService.java`
- `src/main/java/com/stockflow/reporting/internal/controller/dto/ReceivablesReportResponse.java`
- `src/main/java/com/stockflow/reporting/internal/controller/ReceivablesReportController.java`
- `src/main/java/com/stockflow/reporting/internal/domain/ReceivableLine.java`
- `src/main/java/com/stockflow/reporting/internal/domain/ReceivableTotals.java`
- `src/main/java/com/stockflow/reporting/internal/service/ReceivablesReportService.java`
- `src/main/resources/db/migration/V20270318000100__payment_handover_grants.sql`
- `src/main/resources/db/migration/V20270318000200__payment_bank_matched_evidence.sql`
- `src/main/resources/i18n/messages.properties`
- `src/main/resources/i18n/messages_vi.properties`
- `src/test/java/com/stockflow/BankMatchedEvidenceMigrationUpgradeTest.java`
- `src/test/java/com/stockflow/order/FullTruckloadOnCreditIntegrationTest.java`
- `src/test/java/com/stockflow/order/internal/service/OrderEventListenersTest.java`
- `src/test/java/com/stockflow/payment/AccountingEvidenceIntegrationTest.java`
- `src/test/java/com/stockflow/payment/BankFeedIntegrationTest.java`
- `src/test/java/com/stockflow/payment/internal/controller/BankEvidenceControllerTest.java`
- `src/test/java/com/stockflow/payment/internal/domain/BankTransactionTest.java`
- `src/test/java/com/stockflow/payment/internal/domain/HandoverGrantTest.java`
- `src/test/java/com/stockflow/payment/internal/service/BankEvidenceServiceTest.java`
- `src/test/java/com/stockflow/payment/internal/service/HandoverBlocksServiceTest.java`
- `src/test/java/com/stockflow/payment/internal/service/HandoverGrantServiceTest.java`
- `src/test/java/com/stockflow/reporting/internal/domain/AccountingReceivableTest.java`
- `src/test/java/com/stockflow/support/PermissionMatrixTest.java`
- `tools/db/accounting-evidence-diagnostic.sql`
- `tools/db/qa/99_payment_handover_grant.sql`

## K6/K7: báo cáo kế toán chỉ đọc

Không ghi gì mới, không đổi cách tính số tiền nào hiện có. Quyền: `reporting-accounting` VIEW_PAGE (mở màn) / READ
(JSON) / EXPORT (xlsx), scope ALL — chỉ Kế toán, Sales Manager (và System Admin giữ mọi quyền); Sales staff không có
(quyết định chủ dự án 2026-12-05; `V20270318000400`, `tools/db/qa/99_reporting_accounting_permissions.sql`,
`PermissionMatrixTest.accountingReportsNeedTheirOwnPermissionNotSalesStaffs`). Màn công nợ `/reports/receivables` giữ
nguyên `reporting-receivables` (Sales staff vẫn đọc). `@PermissionResource` route gợi ý: `/reports/accounting`.
Kỳ: `from`/`to` là ngày nghiệp vụ (Asia/Ho_Chi_Minh), tính cả hai đầu, mặc định từ ngày 1 tháng này đến hôm nay, tối đa
366 ngày, không sau hôm nay.

| Endpoint | Trường chính |
| --- | --- |
| `GET /api/v1/reports/accounting/home?from&to` | `from`, `to`, `asOf`; `cashFlow[]` theo tiền tệ: `collected`, `collectedCount` (phiếu RECORDED theo `received_on`), `expectedNext7Days` / `expectedNext30Days` (còn nợ của đợt đã đến mốc, hạn trong [hôm nay, +6] / [hôm nay, +29]), `beforeDeliveryWaiting` (đợt trước giao, chưa có hạn), `dueCounts.dueIncludingOverdue` / `dueCounts.overdueSubset` ("65 (38 quá hạn)"), `periodEndTotalOwed`, `reachedInPeriod`, `dso`; `overdueBuckets[]` = đúng `totals` của `/reports/receivables` (cùng code) |
| `GET /api/v1/reports/accounting/receipts-book?from&to&customerId&status&page&size` + `/export` | `rows[]`: `receivedOn`, `reference`, `customerCode`, `customerName`, `amount`, `currency`, `source` (SEPAY / UNSPECIFIED), `sepayId`, `bankReference` (từ `bank_receipt_origin` của K2), `lines[]` (`seq`, `name`, `contractNumber`, `orderNumber`, `amount`), `recordedByName`, `status`, `voidedAt`; `totals[]` theo tiền tệ chỉ tính RECORDED |
| `GET /api/v1/reports/accounting/customer-ledger?customerId&from&to&page&size` + `/export` | `rows[]` (`evidence` = ngày, loại, chứng từ, hợp đồng, đơn, đợt, số tiền, ghi chú; `debit`, `credit`, `runningBalance`), `balances[]` (`opening`, `debits`, `credits`, `closing` theo tiền tệ), `undatedEvidence[]`, `notes[]` |
| `GET /api/v1/reports/accounting/ageing?customerId&page&size` + `/export` | `rows[]`: 5 nhóm tuổi như báo cáo công nợ, `signingUnpaid`, `signingOverdue`, `totalOwed` (K3); `totals[]` |

Cột Excel (cùng bộ lọc, cùng thứ tự với JSON; tiền là ô số, ngày là ô ngày):
- Sổ thu tiền: Ngày thu, Số phiếu thu, Mã khách, Khách hàng, Số tiền, Tiền tệ, Nguồn, SePay ID, Tham chiếu ngân hàng,
  Đợt, Tên đợt, Hợp đồng, Đơn hàng (nhiều dòng trả thì xuống dòng trong ô), Người ghi nhận, Trạng thái, Ngày hủy; cuối
  bảng một dòng TOTAL mỗi tiền tệ (chỉ phiếu RECORDED).
- Sổ chi tiết công nợ: Ngày, Loại, Tên đợt, Tham chiếu, Hợp đồng, Đơn hàng, Đợt, Tiền tệ, Số tiền chứng từ, Phát sinh
  nợ, Phát sinh có, Dư nợ, Ghi chú; dòng OPENING đầu, CLOSING cuối, chứng từ không có ngày liệt kê riêng (không số dư).
- Tuổi nợ: Mã khách, Khách hàng, Tiền tệ, Chưa quá hạn, Quá hạn 1-30 / 31-60 / 61-90 / trên 90 ngày, Nợ đợt ký, Quá
  hạn đợt ký, Tổng khách đang nợ; dòng TOTAL mỗi tiền tệ.

Công thức:
- **DSO** = nợ phải thu cuối kỳ / số tiền các đợt đến mốc trong kỳ × số ngày của kỳ (tính cả hai đầu). Nợ cuối kỳ =
  `totalOwed` K3 khi kỳ kết thúc hôm nay, nếu không thì số dư cuối kỳ của sổ công nợ. Mẫu số = tổng `amount` của đợt
  ký / sau giao / phí có `reached_at` trong kỳ (cùng phạm vi K3, đợt trước giao không tính). Mẫu số 0 → `dso = null`.
- **Sổ công nợ**: mỗi đợt trong phạm vi K3 chỉ tạo nợ từ ngày đến mốc; nợ của đợt = max(số tiền − đã trả − đã giảm, 0),
  bằng 0 khi đợt bị hủy. Mỗi chứng từ (đến mốc, phiếu thu, hủy phiếu, giảm trừ, hủy đợt) ghi đúng phần nợ nó làm đổi:
  nợ = tăng, có = giảm. Đầu kỳ + Σ(nợ − có) = cuối kỳ; khi kỳ kết thúc hôm nay, cuối kỳ = `totalOwed` của K3 (test trên
  khách demo CPS). Quyết toán và hoàn tiền hiện ra với nợ/có = 0 (tiền hoàn trả không phải nợ đợt; phần làm đổi nợ là
  giảm trừ và đợt phí).
- **Tuổi nợ** đọc lại đúng `ReceivablesReportService` (cùng hàm, cùng thứ tự), không có công thức thứ hai.

Bỏ qua / cần chủ dự án xem:
- Ngày lịch sử: đợt bị rút mốc (`withdrawMilestone`) hoặc dời mốc (`redate`) chỉ còn `reached_at` hiện tại, nên số dư
  của một kỳ đã qua dùng ngày hiện tại; báo cáo ghi rõ trong `notes`, không tự bịa ngày.
- Phiếu thu nhập tay không lưu phương thức thanh toán: `source = UNSPECIFIED`.
- Sổ công nợ K7 (phạm vi K3, khớp `totalOwed`) khác phạm vi biên bản đối chiếu công nợ PDF hiện có
  (`PaymentPaperService.debtReconciliation`, gồm cả đợt trước giao, quyết toán và hoàn tiền như phát sinh): hai số dư
  cuối kỳ có thể khác nhau. Chưa hợp nhất — cần chủ dự án quyết.
- `dueCounts` đếm cả đợt ký quá hạn (như kiểm tra tín dụng), còn `overdueBuckets` không gồm đợt ký (như báo cáo công nợ).

## Handover grants: readable list and the lifted gate (follow-up)

Read-only additions, no amount changed.

- `GET /api/v1/handover-grants` and `GET /api/v1/orders/{orderId}/handover-grants` now answer the standard page
  envelope (`PageResponse`: `items`, `page`, `size`, `totalElements`, `totalPages`), same `page`/`size` params; a size
  above 200 is refused (400) like every other list instead of being clamped. Each item (also the answer of the grant and
  revocation POSTs): `id`, `orderId`, `orderNumber`, `batchId`, `batchSeq`, `batchWindowStart`, `batchWindowEnd`,
  `reason`, `grantedBy`, `grantedByName`, `grantedAt`, `revokedBy`, `revokedByName`, `revokedAt`, `live`. Names come
  from one `IdentityService.displayNames` call per page; order number and batch from one
  `InstallmentOrders.deliveryBatchLabels` call (order module, `DeliveryBatchLabelsQuery`, one SQL over `ordering`).
- Gate lifted by a live grant, where the flag is computed:
  - `HandoverBlocks.HandoverBlock.handoverGrantId` (+ `handoverGranted()`), and on the back-office schedule
    `GET /orders/{id}/delivery-batches` → `batches[].payment.handoverGranted` / `handoverGrantId` (`blocksHandover` is
    already false, `installments` still lists what is owed).
  - Installment rows (`GET /installments`, `/installments/{id}`, `/installments/orders/{orderId}`): `handoverGrantId`
    = the live grant of the batch the installment is tied to; null when none, when tied to no batch, and on the
    customer's own views. The BO's "Đang chặn bàn giao" badge (computed client-side from milestone + status) should
    also require `handoverGrantId == null`.
  - Order-level `dueBeforeHandover` (batch = null) is unchanged: a grant opens one batch, never the whole order.

## PR #646 review round

- **Packing reminder texts.** `inbox.installment.packing.body`, `.unbatched` and `inbox.packing.payment-due.body`
  (en, vi) are back to their `develop` wording. A batch with a live grant whose remaining debt the grant lifts is worded
  by the new keys `inbox.installment.packing.body.granted` and `inbox.packing.payment-due.body.granted`. The events
  `InstallmentReminderDue` and `PaymentDueAtPacking` carry a new last field `handoverGranted` (Boolean; null from older
  publications = not granted).
- **K10 is RECORDED only.** `GET /installments/me/bank-transactions` lists APPLIED transactions whose receipt is RECORDED
  and belongs to the caller. `status` is always `RECORDED`; a review hint is never shown, and a transfer assigned to the
  wrong customer and then voided disappears (`AccountingEvidenceIntegrationTest.customerSeesOnly…`).
- **What a grant lifts.** Only the batch's own BEFORE_DELIVERY installments (`InstallmentService.liftedByGrant`).
  ON_SIGNING and order-wide BEFORE_DELIVERY (no batch) installments still hold the batch back. A grant is refused
  (`HANDOVER_GRANT_CONFLICT`, now in the 409 section) unless the batch is *grantable*: something is owed, and all of it
  is the batch's own money before delivery. It is also refused once the order has ended (DELIVERED, RETURN_REQUESTED,
  RETURNED, REFUNDED, PARTIALLY_REFUNDED, COMPLETED, CANCELLED, CLOSED).
  - If a signing receipt is voided after a grant, the batch is held again by the signing money. The grant stays live,
    and the batch is no longer grantable (`aVoidedSigningReceiptHoldsTheGrantedBatchBackAgain`).
  - Fields:
    - `HandoverBlock.grantable`.
    - On the schedule: `batches[].payment.handoverGrantable`, which is false once granted or once the batch is
      DELIVERED/CLOSED.
    - Unchanged: `handoverGranted`, `handoverGrantId`.
- **Whole-order handover.** `markShipped` and `installmentStanding().dueBeforeHandover()` know no batch, so no grant
  applies there (javadoc on `OrderServiceImpl.installmentsDue` and `HandoverGrantService`). The batch paths
  (`recordHandover` and the goods-left checks) honour it.
- **Batch belongs to the order.** `V20270318000300` adds the trigger `tg_handover_grant_batch_of_order`, which raises
  `ck_handover_grant_batch_of_order`. A trigger is used rather than a composite FK because `ordering.delivery_batch` has
  no `order_id`: the order is reached through its contract. The QA SQL covers insert and update.
- **Receivables count.** `ReceivableTotals.customers` counts every row, including a customer whose only debt is unpaid
  signing money (`receivable` 0, `signingUnpaid` > 0). `overdueOnly` keeps such a row only while that installment is
  late.

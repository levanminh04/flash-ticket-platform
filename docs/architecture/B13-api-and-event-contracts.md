# B13 — Hợp đồng API và thông điệp cho luồng chính

- Phiên bản: `B13-v0.6`, ngày 2026-11-03.
- Trạng thái: `REVIEW_READY`; người duyệt/ngày duyệt phiên bản này: chưa có. `B13-v0.1` được Lê Văn Minh duyệt ngày 2026-09-14 (GOV-144), sau B12-v0.2; không chuyển phê duyệt đó sang hợp đồng sửa. Chưa nghiệm thu API chạy thật.
- Phân lớp: `FORMATION`; riêng §8 là `COMPARISON` về adapter, không sinh ranh giới service.
- Đầu vào: B11-C-v0.3; B6-v0.15/B7-v0.13/B8-v0.13; B12-v0.2 — APPROVED. GOV-156 và ảnh ClickUp 61 bước cho hướng phối hợp hiện hành; Review-v0.6, GOV-122–144, GOV-149/150, PRJ-024 chỉ theo phần còn hiệu lực.
- Phạm vi cập nhật 03/10: bản đồ trong [đối chiếu ảnh](../evidence/use-case-diagrams/2026-10-03-image-docs-comparison.md) §4; baseline trước theo B12-B16-completion-impact-map.md. Năm service, một Saga do Payment điều phối; hủy sự kiện là phản ứng một chiều có retry.

## 1. Cách đọc và mức quyết định

VND nguyên đồng, giảm giá HALF_UP một lần trên tổng đơn, phí HALF_UP một lần trên doanh thu hợp lệ event, freeze từ lần bắt đầu thanh toán đầu tiên, mốc hết hạn tại Booking, email sửa trước tạo đơn và S-01–S-05 là `USER_CONFIRMED`. Tên endpoint/message, cấu trúc dưới đây và cách mã hóa tiền là **baseline kỹ thuật DECIDED theo GOV-144**, dùng để nhóm triển khai thống nhất; không coi đây là kiểm hợp đồng trên service thật.

**Thay đổi hiện hành 29/10 — GOV-156:** user yêu cầu “update lại lại nghiệp vụ cho tôi follow theo ảnh” sau khi xem ảnh Đặt vé.png trên ClickUp. Frontend bắt đầu thanh toán tại Payment; Payment gọi Booking lấy PurchaseSnapshot. Ticket báo kết quả về Payment; Payment yêu cầu Booking hoàn tất order, chờ Booking commit/xác nhận rồi mới hoàn tất Saga. Thay thế hướng phối hợp GOV-149/150 ở phần này; không xóa lịch sử quyết định cũ. Xem [ảnh ClickUp và bản đồ bước](../evidence/use-case-diagrams/2026-10-29-clickup-booking-flow.md). Hướng nghiệp vụ là USER_CONFIRMED; route, DTO và cơ chế freeze dưới đây vẫn REVIEW_READY/CANDIDATE, chưa phải code chạy thật.

Các kiểu trong khối `typescript` là **đặc tả wire format**, không phải mã ứng dụng. Mọi trường đều bắt buộc trừ dấu `?`; `null` chỉ dùng nơi khai rõ. Từ chối trường lạ trên command và snapshot v1; không nhận alias. Không dùng `Record<string, unknown>` hoặc chỉ kiểm JSON là object để coi là hợp đồng hoàn tất.

## 2. Quy ước chung

| Thành phần | Hợp đồng |
|---|---|
| URL | API bên ngoài `/api/v1`; nội bộ `/internal/v1`, không mở route nội bộ qua gateway công khai |
| ID nghiệp vụ | UUID dạng chuỗi; `subject` là chuỗi bất biến từ nguồn danh tính, không lấy email làm ID |
| Thời gian | ISO-8601 UTC có `Z`; DB `timestamptz`; deadline phân xử bằng đồng hồ Booking, không đồng hồ trình duyệt |
| Tiền | Chuỗi khớp `^(0|[1-9][0-9]{0,18})$`, VND; không dấu phẩy, số mũ, dấu cộng hoặc phần lẻ. Giá/tổng thu > 0; giảm/hoàn tổng hợp có thể 0 |
| Số lượng | JSON integer > 0, không làm tròn; giới hạn int32 cho số lượng một request; counter tổng dùng bigint ở DB |
| Version | `schemaVersion=1` là hình dạng; `sourceConfigVersion` là phiên bản cấu hình Event. Version bigint truyền chuỗi số nguyên dương, không ép JS Number |
| Quyền | JWT hợp lệ: issuer/audience/expiry/chữ ký + role + ownership. Internal command xác thực service caller; không tin `buyerSubject` do browser gửi |
| Retry HTTP | `Idempotency-Key` UUID bắt buộc với tạo đơn, bắt đầu thanh toán, gửi lại vé và check-in. Cùng actor + operation + key + input trả lại resource/kết quả cũ; khác input: `409 IDEMPOTENCY_CONFLICT` |
| Correlation | Giao dịch mua dùng `correlationId=orderId`; lưu và truyền qua attempt, callback, Saga, vé, hoàn. Trước có order dùng request correlation tạm, log nối nó với orderId. Không dùng correlation làm credential |
| Lỗi | HTTP 400 sai hình dạng; 401 chưa xác thực; 403 thiếu quyền; 404 không có/không được đọc tài nguyên; 409 xung đột nghiệp vụ; 422 nội dung hợp lệ cú pháp nhưng sai quy tắc; 503 chưa phục vụ được. Không đổi lỗi thiếu dữ liệu thành amount=0 hoặc AVAILABLE |

```typescript
type UUID = string; // RFC UUID; không phải chuỗi bất kỳ
type Instant = string; // UTC ISO-8601
type UInt64 = string; // số nguyên dương trong bigint PostgreSQL
type Money = string; // quy tắc tiền của bảng trên
type Subject = string; // không rỗng
type OrderState = 'PENDING_PAYMENT'|'ISSUING'|'COMPLETED'|'CANCELLED'|'EXPIRED'|'ISSUANCE_FAILED';
type EventState = 'DRAFT'|'PENDING_APPROVAL'|'APPROVED'|'PUBLISHED'|'CANCELLED';
type Problem = { code: string; message: string; correlationId: UUID;
  violations: {field: string; code: string}[] };
```

Danh sách `code` không dùng làm enum mở cho trạng thái DB. Mỗi nhóm dưới đây liệt kê các lỗi nghiệp vụ phải phân biệt. Text `message` để hiển thị; FE rẽ nhánh theo `code`, không theo câu tiếng Việt.

## 3. API giao dịch người mua

| Method / path | Owner / actor | Input → output | Guard và tác dụng |
|---|---|---|---|
| GET `/events?compact=true` | Event / public | `Page<PublicSearchItem>` | Giữ bộ lọc, thứ tự và cursor như danh sách mặc định; chỉ trả `eventId`, `title`, `startsAt`, `endsAt`, `venueName`, `mode`, `ticketTypes`. Không trả mô tả, ảnh hoặc sơ đồ ghế; không đổi response mặc định |
| GET `/events/{eventId}` | Event / public | `EventPublic` | Chỉ sự kiện công bố; không trả audit, cấu hình nháp hoặc thông tin danh tính riêng |
| GET `/events/{eventId}/availability` | Booking / buyer hoặc public | `Availability` | Chỉ trạng thái đọc; không giữ ghế; thiếu snapshot trả `503 CONFIG_NOT_READY` |
| POST `/orders` | Booking / BUYER | `CreateOrder` → 201 `OrderView` | Một transaction giữ tất cả nguồn cung/hạn mức và tạo đơn; không nhận giá từ FE |
| POST `/orders/{orderId}/promotion` | Booking / chủ đơn | `{code:string}` → `OrderView` | Chỉ khi còn giữ chỗ, chưa freeze, chưa có mã; giữ lượt cùng hạn đơn |
| POST `/orders/{orderId}/cancel` | Booking / chủ đơn | `{}` → `OrderView` | Chỉ PENDING_PAYMENT còn giữ chỗ; sau chấp nhận tiền không cho buyer hủy. Retry CANCELLED trả trạng thái hiện có |
| GET `/orders?page&size&state` | Booking / BUYER | `{items:OrderView[],page:number,size:number,totalElements:number,totalPages:number}` | Danh sách của subject đã xác thực, phân trang offset (size 1..100 theo §9, mới nhất trước), `state` tùy chọn; không nhận userId để đổi chủ truy vấn. Đổi từ cursor sang offset theo contract Booking API 2026-11-09 |
| GET `/organizer/events/{eventId}/sales-summary?from&to` | Booking / ORGANIZER chủ event | `SalesSummaryView` (spec trên) | Ownership theo `event_sales_snapshots.organizer_subject`; lọc theo `orders.created_at`, ngày giờ VN; đủ 6 OrderState; "đã bán" = ISSUING+COMPLETED; cache TTL 30s |
| GET `/orders/{orderId}` | Booking / chủ đơn | `OrderView` | `ISSUING` không đổi thành COMPLETED vì trang Return báo thành công |
| POST `/orders/{orderId}/payment-attempts` | Payment / chủ đơn | `{provider:'VNPAY'}` → `PaymentStart` | Route kỹ thuật CANDIDATE cho nhãn POST payment(orderId) bước 16; Payment lấy snapshot từ Booking, lưu snapshot + attempt rồi trả dữ liệu thanh toán. Không đi qua API start của Booking |
| GET `/orders/{orderId}/payment` | Payment / chủ đơn | `PaymentView` | Truy vấn bổ trợ khi cần phục hồi/theo dõi; không phải bước poll bắt buộc trong ảnh. Không freeze, tạo attempt hoặc gọi cổng qua GET |
| GET `/orders/{orderId}/tickets` | Ticket / chủ đơn | `{issuanceState:'PENDING'|'COMPLETED'|'FAILED', tickets:TicketView[]}` | Chỉ trả bộ vé sau issuance COMPLETED; pending trả mảng rỗng; email lỗi không chặn |
| GET `/tickets/{ticketId}/qr` | Ticket / chủ đơn | ảnh QR hoặc `{qrToken:string}` theo Accept | `Cache-Control: no-store`; organizer/admin không được tải QR buyer |
| POST `/orders/{orderId}/ticket-deliveries` | Ticket / chủ đơn | `{}` → 202 `{deliveryId:UUID,state:'PENDING'}` | Gửi lại vào email đã lưu theo đơn; không đổi quyền sở hữu; cùng key không tạo hai job |

```typescript
type CreateOrder = {
  eventId: UUID;
  customerEmail: string; // email hợp lệ, <=254 ký tự; prefill nhưng cho sửa trước POST
  selection:
    | {mode:'QUANTITY'; items:{ticketTypeId:UUID;quantity:number}[]}
    | {mode:'SEAT_MAP'; sectorId:UUID; kind:'SEATED'; seatIds:UUID[]}
    | {mode:'SEAT_MAP'; sectorId:UUID; kind:'STANDING'; items:{ticketTypeId:UUID;quantity:number}[]};
};
type OrderItem = {
  orderItemId:UUID; ticketTypeId:UUID; ticketTypeName:string;
  quantity:number; unitPrice:Money; lineSubtotal:Money; sectorId:UUID|null;
  seats:{seatId:UUID;seatLabel:string;rowName:string;seatNumber:string}[];
};
type OrderView = {
  orderId:UUID; eventId:UUID; state:OrderState; customerEmail:string;
  currency:'VND'; subtotal:Money; discount:Money; total:Money;
  expiresAt:Instant; paymentFrozenAt:Instant|null; sourceConfigVersion:UInt64;
  items:OrderItem[];
};
// Khởi tạo trực tiếp tại Payment; bỏ PaymentRequestAccepted của luồng Booking start/outbox cũ.
type PaymentStart = {
  orderId:UUID; attemptId:UUID; attemptState:'PENDING'|'UNKNOWN'|'SUCCEEDED'|'FAILED';
  amount:Money; currency:'VND'; paymentUrl:string|null; expiresAt:Instant;
};
type PaymentView = {
  orderId:UUID; acceptedChargeId:UUID|null;
  latestAttempt:PaymentStart|null;
  // Không có startRequest của command Booking → Payment trong flow hiện hành.
  refunds:{refundId:UUID;chargeId:UUID;amount:Money;
    state:'PENDING'|'PROCESSING'|'SUCCEEDED'|'FAILED';
    reason:'LATE_PAYMENT'|'DUPLICATE_PAYMENT'|'TICKET_ISSUANCE_FAILED'|'EVENT_CANCELLED'}[];
};
type TicketView = {ticketId:UUID;eventId:UUID;orderItemId:UUID;ordinal:number;
  ticketTypeName:string;seatLabel:string|null;state:'VALID'|'USED'|'VOID'};
type Availability = {
  eventId:UUID;sourceConfigVersion:UInt64;asOf:Instant;
  ticketTypes:{ticketTypeId:UUID;available:UInt64}[];
  sectors:{sectorId:UUID;kind:'SEATED'|'STANDING';available:UInt64}[];
  seats:{seatId:UUID;state:'AVAILABLE'|'HELD'|'PURCHASED'|'UNAVAILABLE'}[];
};
```

`Availability` counter được phép `"0"` (ngoại lệ rõ của kiểu số nguyên không âm; version vẫn >0). Quy tắc mảng: không rỗng khi tạo đơn, ID không trùng, một event, SEAT_MAP đúng một sector; loại ghế/giá do Booking xác định từ snapshot. QUANTITY trừ pool loại vé; STANDING trừ một pool sector dù có nhiều loại vé; SEATED chiếm các seat, không trừ thêm counter sector như một pool độc lập. Trả `409 SEAT_UNAVAILABLE`, `INSUFFICIENT_QUANTITY`, `PURCHASE_LIMIT_EXCEEDED`, `ORDER_EXPIRED`, `ORDER_NOT_PAYABLE`, `PAYMENT_IN_PROGRESS`, `PRICE_FROZEN` đúng nguyên nhân.

Promotion: `PROMOTION_NOT_FOUND`, `PROMOTION_OUTSIDE_WINDOW`, `PROMOTION_EXHAUSTED`, `PROMOTION_ALREADY_USED`, `ORDER_ALREADY_HAS_PROMOTION`, `NON_POSITIVE_TOTAL`. Chuẩn hóa code bằng trim và uppercase không phụ thuộc locale trước lookup; unique theo event + code chuẩn hóa. Không thêm thao tác tháo/đổi promotion vào đơn đang giữ nếu chưa có yêu cầu; muốn lựa chọn khác thì dùng luồng tạo đơn mới theo điều kiện hủy hiện hành.

`PaymentStart.paymentUrl` chỉ có khi cổng đã cấp URL cho attempt còn PENDING; không tái tạo URL với mã giao dịch khác khi mất response. UNKNOWN trả null và FE theo dõi trạng thái. Provider URL phải nằm trong cấu hình cổng cho phép; không dùng redirect URL tự do từ browser. Đây không phải URL callback/secret được hardcode vào tài liệu.

POST thanh toán vào Payment, có Idempotency-Key và subject từ JWT. Cùng actor/key/input trả cùng attempt; khác input trả IDEMPOTENCY_CONFLICT; không tạo hai unfinished attempt cho một order. Payment gọi Booking lấy PurchaseSnapshot trước transaction ghi Payment DB, kiểm chủ đơn theo snapshot nguồn Booking và không nhận giá từ FE. Mất response không chứng minh chưa tạo attempt: retry cùng key, không tự tạo provider identity mới. Không có receipt 202/requestId hay outbox khởi tạo tại Booking trong flow này.

Ảnh bước 22–26 yêu cầu Payment lưu snapshot + PaymentAttempt, commit rồi trả dữ liệu QR cho FE. Cổng/adapter tạo URL hoặc QR thế nào chưa được vẽ; tên field, status HTTP và biểu diễn QR vẫn cần chốt với owner Payment. Không coi DB tự sinh QR hoặc tự thêm polling/command trung gian thành yêu cầu từ ảnh.

Payment kiểm chủ đơn bằng buyerSubject trong snapshot nguồn Booking. Khi chưa có snapshot, GET trả lỗi chưa sẵn sàng chung, không trả thông tin của orderId đoán được; frontend tiếp tục đọc trạng thái đơn từ Booking và poll có backoff. Đơn hết hạn/hủy không được UI coi là chưa thu tiền ở cổng: callback vẫn xử lý độc lập theo rule hoàn muộn.

**QR thanh toán khác QR vé.** Ảnh ClickUp bước 24–26 là Payment trả dữ liệu thanh toán để FE hiển thị; bước 55–61 là đọc vé từ Ticket. B13-OPEN-01 giữ câu hỏi adapter cung cấp URL, chuỗi QR hay ảnh QR và có cần lưu QR riêng. Không tự thêm cột QR hoặc coi QR vé là QR thanh toán.

### 3.1 API admin xử lý yêu cầu hoàn — `BIZ-159`

Owner là Payment, actor là ADMIN; áp cho mọi `reason` của refund. Hai lệnh POST **không** dùng `Idempotency-Key`: chúng idempotent theo trạng thái refund và `externalReference` (gọi lặp trả kết quả hiện có), nên không cần bảng idempotency riêng.

| Method / path | Input → output | Guard và tác dụng |
|---|---|---|
| GET `/admin/refunds?state=FAILED&page=0&size=20` | → `PageResponse<RefundAdminView>` | Chỉ đọc; lọc theo `state`, mặc định `FAILED`; trang bắt đầu từ 0, sắp theo `createdAt` |
| POST `/admin/refunds/{refundId}/retry` | `{}` → `RefundAdminView` | Chỉ khi `FAILED`: chuyển `PENDING`, tạo `refund_attempts` mới với `request_key` mới, worker gửi lại lệnh hoàn trên cùng refund (FR-37a). `PENDING`/`PROCESSING` trả trạng thái hiện có, không gọi cổng thêm; `SUCCEEDED` → `409 REFUND_ALREADY_SUCCEEDED` |
| POST `/admin/refunds/{refundId}/manual-settlement` | `{externalReference:string}` → `RefundAdminView` | Chỉ khi `FAILED` và không có attempt chưa kết thúc: chuyển `SUCCEEDED`, ghi `settled_by`=subject JWT, `external_reference`, `completed_at`=now (FR-39a). Còn attempt chưa kết thúc → `409 REFUND_ATTEMPT_IN_FLIGHT`; `PENDING`/`PROCESSING` → `409 REFUND_NOT_FAILED`; `SUCCEEDED` qua cổng → `409 REFUND_ALREADY_SUCCEEDED`; cùng reference trên refund đã ghi nhận trả kết quả cũ, reference khác → `409 REFUND_ALREADY_SUCCEEDED` |
| GET `/admin/events/{eventId}/refund-progress` | → `EventRefundProgressView` | Chỉ đọc; tiến độ lô hoàn của sự kiện bị hủy (FR-39); không có run → 404 `RESOURCE_NOT_FOUND`

```typescript
type RefundAdminView = {
  refundId:UUID; orderId:UUID; chargeId:UUID; amount:Money; currency:'VND';
  reason:'LATE_PAYMENT'|'DUPLICATE_PAYMENT'|'TICKET_ISSUANCE_FAILED'|'EVENT_CANCELLED';
  state:'PENDING'|'PROCESSING'|'SUCCEEDED'|'FAILED';
  createdAt:Instant; completedAt:Instant|null;
  settledBy:Subject|null; externalReference:string|null; // null = qua cổng hoặc chưa xong
  lastAttemptStartedAt:Instant|null; lastAttemptFinishedAt:Instant|null; lastAttemptOutcome:string|null;
};
type PageResponse<T> = {items:T[]; page:number; size:number; totalElements:number; totalPages:number};
type EventRefundProgressView = {
  eventId:UUID; cancellationId:UUID; selectionComplete:boolean; selectedOrderCount:number;
  pendingCount:number; refundedCount:number; needsAttentionCount:number;
  completedAt:Instant|null; asOf:Instant;
};
```

Cả hai lệnh khóa refund theo `row_version` và ghi audit actor/time. Kết quả thành công từ cổng đến sau ghi nhận ngoài hệ thống chỉ ghi `outcome` của attempt, không đổi refund và không cộng thêm `valid_refunds`; log mã lỗi đã lọc để đối soát ở `UC-18`. Refund `FAILED` vẫn tính vào `refund_pending_count`, nên chi trả mở lại chỉ khi mọi refund của sự kiện đã `SUCCEEDED`. Không lệnh nào đổi trạng thái order, vé hay tài nguyên (`BIZ-150`).

### 3.2 API đối soát và chi trả — `UC-17`–`UC-19`

Owner là Payment. Sổ cái tính khi đọc từ dữ liệu Payment của các đơn thuộc sự kiện: `validGross` = tổng `payment_confirmations.amount`; `validRefunds` = tổng refund `SUCCEEDED` trên charge đã confirmation; `feeAmount` = `(validGross − validRefunds) × feeRate`, HALF_UP về nguyên đồng, một lần trên toàn sự kiện (GOV-140); `netAmount` = `validGross − validRefunds − feeAmount`. `paymentPendingCount` = attempt chưa kết thúc; `refundPendingCount` = refund khác `SUCCEEDED` (gồm `FAILED`).

| Method / path | Actor | Input → output | Guard và tác dụng |
|---|---|---|---|
| GET `/events/{eventId}/reconciliation` | ADMIN, ORGANIZER | → `EventReconciliationView` | Organizer chỉ xem sự kiện có `organizerSubject` trùng subject; khác hoặc chưa có cấu hình phí → `404 RESOURCE_NOT_FOUND` |
| POST `/admin/events/{eventId}/reconciliation` | ADMIN | `{evidence:string}` → `EventReconciliationView` | Theo thứ tự: chưa có phí `409 FINANCE_NOT_CONFIGURED`; đã `PAID` `409 PAYOUT_ALREADY_PAID`; sự kiện hủy `409 EVENT_CANCELLED`; chưa kết thúc `409 EVENT_NOT_ENDED`; còn attempt `409 PAYMENT_PENDING`; còn refund `409 REFUND_PENDING`. Hợp lệ → chốt số tiền vào `event_payouts` kèm `reconciledBy/At/Evidence`; gọi lại trước `PAID` thì ghi đè |
| POST `/admin/events/{eventId}/payout` | ADMIN | `{}` → `EventReconciliationView` | Chưa đối soát `409 RECONCILIATION_REQUIRED`; đã `PAID` `409 PAYOUT_ALREADY_PAID`; cùng guard ở trên; số tiền tính lại khác số đã chốt `409 RECONCILIATION_STALE`. Hợp lệ → `paidBy/At`, đúng một lần (`INV-10`) |

```typescript
type EventReconciliationView = {
  eventId:UUID; organizerSubject:Subject; currency:'VND';
  validGross:Money; validRefunds:Money; feeAmount:Money; netAmount:Money;
  feeRate:string; sourceFeeVersion:number; eventEndsAt:Instant; cancelled:boolean;
  paymentPendingCount:number; refundPendingCount:number; eligibleForReconciliation:boolean;
  reconciledBy:Subject|null; reconciledAt:Instant|null; reconciliationEvidence:string|null;
  paidBy:Subject|null; paidAt:Instant|null; asOf:Instant;
};
```

Nội bộ `GET /internal/v1/events/{eventId}/financial-summary` (role `INTERNAL_SERVICE`) trả JSON phẳng, không bọc `ApiResponse`: `{schemaVersion:1, eventId, organizerSubject, asOf, hasCollectedOrders, currency:'VND', validGross, validRefunds, feeAmount, netAmount}`; `hasCollectedOrders` = có ít nhất một charge của đơn thuộc sự kiện. Chưa có cấu hình phí (sự kiện chưa công bố) → `404`.

## 4. Purchase snapshot cố định và freeze tiền

```typescript
type PurchaseSnapshot = {
  schemaVersion:1;orderId:UUID;eventId:UUID;buyerSubject:Subject;
  customerEmail:string;sourceConfigVersion:UInt64;sourceOrderVersion:UInt64;
  frozenAt:Instant;expiresAt:Instant;currency:'VND';
  eventTitle:string;eventStartsAt:Instant;eventEndsAt:Instant;venueName:string|null;
  mode:'QUANTITY'|'SEAT_MAP';sectorId:UUID|null;
  subtotal:Money;discount:Money;total:Money;
  promotion:{promotionId:UUID;code:string;discount:Money}|null;
  items:OrderItem[];
};
```

Booking sở hữu dữ liệu order/items/giá/promotion và full SalesConfiguration ở event_sales_snapshots.configuration_snapshot. Payment lấy PurchaseSnapshot từ Booking theo orderId (ảnh bước 17–21), lưu bản bất biến trong order_payment_snapshots cùng PaymentAttempt (22–23); Ticket lưu snapshot khi phát vé. Không JOIN DB xuyên service, không dựng lại tiền từ cấu hình Event mới. Theo GOV-157, Booking ghi frozen_purchase_snapshot/payment_frozen_at/payment_snapshot_version cùng transaction chuẩn bị snapshot; không tạo API freeze riêng.

Validator ngoài object/type phải kiểm: sum(quantity × unitPrice)=subtotal; sum(lineSubtotal)=subtotal; total=subtotal-discount>0; promotion null ⇒ discount=0; discount trong promotion bằng discount của đơn; UUID duy nhất; tổng expectedTicketCount bằng tổng quantity; SEATED đúng số seat theo quantity và không trùng; QUANTITY/STANDING không có seat; sector/type khớp selection; `frozenAt < expiresAt`. DB kiểm phần cục bộ; ứng dụng kiểm tổng nhiều dòng trong cùng transaction. Từ chối số nhập lẻ **trước** cast `NUMERIC(19,0)`.

Ảnh chỉ thể hiện lời gọi lấy snapshot, không có API freeze riêng. User đã duyệt chi tiết bổ sung GOV-157: gộp kiểm đơn + cố định tiền + trả PurchaseSnapshot trong một POST nội bộ Payment → Booking. Route CANDIDATE: `POST /internal/v1/orders/{id}/purchase-snapshot`; tên route/body cần rà trong spec, không phải chữ ký Java đã duyệt. Chỉ Payment được gọi bằng credential nội bộ và ngữ cảnh buyer đáng tin. Không dùng GET có tác dụng ghi, không thêm lần gọi freeze trước/sau, không gia hạn giữ chỗ.

Quy tắc hash giữ nguyên: `snapshot_hash`/`input_hash` là SHA-256 của DTO v1 serialize canonically, tên field sắp thứ tự, timestamp UTC, tiền/version chuỗi chuẩn, items theo orderItemId và seats theo seatId. Dùng để phát hiện retry khác nội dung, không phải chữ ký chống sửa DB. Spec triển khai GOV-157 phải giữ các quy tắc này, không bỏ kiểm tổng tiền/version vì đổi hướng gọi.

**B13-OPEN-02 — hướng nghiệp vụ đã chốt theo GOV-157:** POST chuẩn bị snapshot khóa cùng order với thao tác áp voucher; kiểm owner/state/deadline sau khóa. Lần đầu lưu snapshot và mốc/version cùng commit, commit xong mới trả Payment; sau freeze từ chối áp thêm voucher bằng PRICE_FROZEN. Request lặp trên đơn còn payable trả đúng snapshot đã lưu, không tính lại giá hoặc tăng version. Đơn đã hết hạn/hủy không được dùng snapshot cũ để tạo attempt mới. Nếu voucher commit trước thì snapshot chứa giảm giá; nếu snapshot commit trước thì voucher bị từ chối. Không giữ transaction Payment trong lúc gọi HTTP; timeout không phải bằng chứng freeze thất bại, retry dùng lại snapshot. Chi tiết class/method/query/test còn cần duyệt theo workflow; hướng này không khôi phục FE → Booking/outbox start.

**GOV-158 — hướng đã chốt 29/10:** không hủy hoặc chặn order chỉ vì config version tăng. Giá/tên vé/ghế đã giữ lấy từ OrderItem; cấu hình thương mại khóa từ gửi duyệt theo B3/FR-07. Cố định tổng tiền cuối/voucher khi Payment POST yêu cầu snapshot theo GOV-157. Event CANCELLED và order hết hạn/sai trạng thái vẫn kiểm riêng. Chi tiết nguồn metadata/version DTO được trình trong spec v0.2/plan v0.1, chưa coi là duyệt khai báo Java hoặc kiểm chứng branch Event.

Đánh đổi snapshot: thêm dữ liệu sao chép và version nhưng Payment/Ticket có đầu vào bất biến, không lệ thuộc cấu hình Event hiện tại hoặc gọi Booking trong mọi callback/phát vé. Không sao chép toàn bộ user hoặc toàn bộ seat map vào Payment/Ticket.

## 5. Thông điệp và giao tiếp nội bộ

### 5.1 Envelope, quyền và lưu bền

```typescript
type Envelope<T> = {
  messageId:UUID; messageType:string; schemaVersion:1;
  aggregateId:UUID; aggregateVersion:UInt64; occurredAt:Instant;
  correlationId:UUID; causationId:UUID|null; traceparent:string|null; data:T;
};
```

Một messageId cho một bản ghi outbox; publish lại giữ nguyên ID/data. Type dùng chính tên ở bảng §5.2; schemaVersion khác 1 bị từ chối, không tự parse đoán. Routing qua exchange nghiệp vụ `flash-ticket.v1`, routing key là messageType; queue riêng theo owner/consumer. Commands chỉ consumer đích được phép bind/ghi; broker nội bộ không nhận trực tiếp browser. TLS/credential theo baseline triển khai, không nhét credential vào payload.

`outbox_messages` ở từng SQL owner: ghi domain change và outbox trong một transaction. `inbox_messages` khóa `(consumer_name,message_id)`: so hash trước dedupe; commit inbox + hiệu ứng + response outbox cùng transaction. Không ACK trước commit. Consumer đọc trùng đã thành công thì ACK; bản trả lời đã nằm trong outbox nên không cần tạo message mới mỗi lần redelivery. Nếu một operation mới hỏi lại cùng quyết định, lấy dữ liệu terminal cục bộ và phát lại kết quả với causation mới, không thực hiện hiệu ứng lần hai.

Convention các message order gửi Booking: AcceptPayment và BookingIssuanceResult (ticket.issued.v1 / booking.issuance-failed.v1) dùng aggregateVersion=PurchaseSnapshot.sourceOrderVersion đã lưu; OrderCompleted giữ version này. Không lấy JPA rowVersion Saga hoặc tăng version vì retry. Ticket.issue.v1 không bị áp thêm bất biến version này; recovery giữ version command trước. Business recovery có messageId mới, transport retry giữ nguyên messageId và envelope.

Publisher confirm chỉ xác nhận broker nhận, không phải consumer đã xử lý. Crash sau confirm trước published_at dẫn tới publish lặp bình thường. Message sai cấu trúc/khác hash cùng ID được dừng xử lý và báo lỗi kỹ thuật; không bỏ kiểm money để làm queue chạy tiếp. Message phụ thuộc cấu hình chưa tới được retry, không tự tạo cấu hình rỗng. Snapshot Event là full-state có version nên có thể nhận v3 trước v2 và bỏ v2; command chuyển tiền/vé không dựa vào thứ tự broker để bảo đảm đúng.

### 5.2 Danh mục hợp đồng liên service

| messageType | Nguồn → đích | `data` cố định | Hiệu ứng và khóa nghiệp vụ |
|---|---|---|---|
| `event.sales-configured.v1` | Event → Booking | `SalesConfiguration` (§7) | Upsert cấu hình khi version mới; không reset held/purchased khi nhận lại |
| `event.access-configured.v1` | Event → Ticket | `AccessConfiguration` | Full snapshot mới hơn, lưu owner/time/status; CANCELLED không hồi sinh bởi bản cũ |
| `event.finance-configured.v1` | Event → Payment | `FinanceConfiguration` | Phí đã duyệt và thời gian end; không sửa phí đã freeze |
| `event.cancelled.v1` | Event → Booking, Ticket, Payment | `EventCancellation` | Một nguyên nhân cancellationId; đóng gate từng owner; chạy tiếp tới hội tụ (§B14.5), không Saga mới |
| `booking.accept-payment.v1` | Payment → Booking | `AcceptPayment` | order lock; chọn accepted_charge_id đúng một lần; phân xử thời gian sau khi lấy khóa |
| `booking.payment-decision.v1` | Booking → Payment | `PaymentDecision` | Chỉ ACCEPTED mới có quyền điều phối phát vé; LATE/DUPLICATE hội tụ refund |
| `ticket.issue.v1` | Payment → Ticket | `IssueTickets` | order unique + input hash + terminal fence; chỉ từ Payment sau acceptance |
| `ticket.issuance-result.v1` | Ticket → Payment | `IssuanceResult` | COMPLETED: Payment ghi nhận kết quả rồi gửi Booking hoàn tất order; FAILED: giữ nhánh lỗi/hoàn đã có |
| `booking.order-completed.v1` | Booking → Payment | `OrderCompleted` | Sau commit order COMPLETED; Payment kiểm order/charge/issuance và kết thúc Saga đúng một lần |
| `ticket.issued.v1` | Payment → Booking | `BookingIssuanceResult` | COMPLETED: nhận qua booking.tickets-issued.q, kiểm charge/số vé và commit order COMPLETED trước xác nhận Payment |
| `booking.issuance-failed.v1` | Payment → Booking | `BookingIssuanceResult` | FAILED: nhận qua booking.issuance-failed.q, trả purchased/used một lần kể cả hết bán/hủy, giữ CANCELLED nếu đã hủy |

```typescript
type AccessConfiguration = {eventId:UUID;organizerSubject:Subject;
  eventStatus:EventState;eventStartsAt:Instant;eventEndsAt:Instant;sourceConfigVersion:UInt64};
type FinanceConfiguration = {eventId:UUID;organizerSubject:Subject;eventEndsAt:Instant;
  feeRate:string;sourceFeeVersion:UInt64;currency:'VND'}; // decimal fraction [0,1], <=8 decimals
type EventCancellation = {eventId:UUID;cancellationId:UUID;
  sourceConfigVersion:UInt64;cancelledAt:Instant;actorSubject:Subject;
  sales:SalesConfiguration;access:AccessConfiguration};
type AcceptPayment = {orderId:UUID;chargeId:UUID;attemptId:UUID;
  amount:Money;currency:'VND';sourceOrderVersion:UInt64};
type PaymentDecision = {orderId:UUID;chargeId:UUID;decisionAt:Instant;
  outcome:'ACCEPTED'|'LATE'|'DUPLICATE'|'CANCELLED';acceptedChargeId:UUID|null};
type IssueTickets = {orderId:UUID;chargeId:UUID;purchase:PurchaseSnapshot};
type IssuanceResult = {orderId:UUID;chargeId:UUID;issuanceId:UUID;
  state:'COMPLETED'|'FAILED';ticketCount:number;failureCode:string|null};
type OrderCompleted = {orderId:UUID;chargeId:UUID;issuanceId:UUID;ticketCount:number};
type BookingIssuanceResult = {orderId:UUID;chargeId:UUID;issuanceId:UUID;
  state:'COMPLETED'|'FAILED';ticketCount:number;failureCode:string|null};
```

Cancellation mang full sales/access cùng version và trạng thái CANCELLED để Booking/Ticket áp được ngay cả khi bản cấu hình trước chưa đến. Handler khóa/upsert snapshot và đặt cổng hủy trước fan-out; không reset counters hiện có. Payment lưu cancellation_id/cancelled_at tại event_finance_snapshots kể cả finance config chưa có; khi finance tới sau chỉ bổ sung phí, không xóa marker. DRAFT chưa có loại vé có thể phát snapshot CANCELLED với các mảng rỗng; không dùng nó mở bán. Đây là tradeoff payload lớn hơn nhưng ít nhánh thiếu cấu hình.

PaymentDecision ACCEPTED ⇒ acceptedChargeId=chargeId; DUPLICATE ⇒ acceptedChargeId khác chargeId. Replay cùng charge đã được chấp nhận giữ ACCEPTED dù đồng hồ hiện tại đã quá hạn; kiểm duplicate **trước** kiểm deadline. CANCELLED trả lý do hủy, không đổi order đã terminal; Payment chọn EVENT_CANCELLED nếu có marker hủy event, còn đơn buyer hủy dùng nhánh LATE_PAYMENT. DTO `failureCode` FAILED phải không rỗng; COMPLETED phải null và ticketCount bằng tổng snapshot; FAILED ticketCount=0 vé có hiệu lực. Không mã `TIMEOUT` nào tự biến thành terminal FAILED.

Booking nhận result qua Payment, kiểm acceptedChargeId, orderId/version và đủ số vé theo frozen snapshot, rồi ghi ISSUING→COMPLETED + inbox + outbox `booking.order-completed.v1` cùng transaction. Theo xác nhận user 29/10/2026, Booking không lưu hoặc đối chiếu issuanceId của lần trước, chỉ truyền UUID nhận được vào OrderCompleted; Ticket chịu trách nhiệm một issuance/order, Payment kiểm issuance của Saga. Đơn đã CANCELLED không được hồi sinh hoặc phát OrderCompleted. Lặp cùng messageId/cùng hash không thêm hiệu ứng/outbox; messageId mới cùng charge/trạng thái hợp lệ có thể tạo lại xác nhận mà không đổi counter/order. COMPLETED và FAILED mâu thuẫn không được đổi qua lại. Payment chỉ chuyển Saga COMPLETED sau nhận OrderCompleted khớp confirmation; kết quả Ticket COMPLETED tự nó chưa đủ. ACK broker sau commit, không gửi ACK tới database của service khác.

Theo GOV-156, Payment xử lý cả COMPLETED/FAILED của ticket.issuance-result.v1. Theo lựa chọn hai queue riêng ngày 29/10/2026, Payment chuyển COMPLETED qua ticket.issued.v1 → booking.tickets-issued.q và FAILED qua booking.issuance-failed.v1 → booking.issuance-failed.q; hai nhánh dùng BookingIssuanceResult. Tên key ticket.issued.v1 giữ theo binding hiện có, không đổi nguồn gửi thành Ticket trực tiếp Booking; key không tự chứng minh publisher identity. Type chung booking.issuance-result.v1 trong thiết kế trước không còn dùng. OrderCompleted phải khớp checkpoint COMPLETED đã lưu trong outbox Payment (chargeId/issuanceId/ticketCount và version snapshot); thiếu checkpoint không được coi là Ticket gửi trực tiếp Booking. Không bắt buộc published_at đã ghi vì reply có thể tới trước worker commit metadata publish. OrderCompleted chỉ đóng Saga đang WAITING_TICKETS và chưa có marker hủy sau khi Booking đã commit COMPLETED; replay không có hiệu ứng mới, COMPENSATING/COMPENSATED không hồi sinh bởi completion tới trễ. Hủy event vẫn hội tụ theo B14 §5. Producer/quyền và topology runtime phải được đối chiếu khi triển khai, không coi cập nhật contract là đã kiểm chứng producer Payment.

Nội bộ chỉ đọc bổ sung: Ticket `GET /internal/v1/orders/{id}/issuance` trả 404 chưa có hoặc `IssuanceResult`/`{state:'PENDING',orderId,issuanceId}`; Payment có thể probe khi chậm nhưng 404/PENDING/timeout **không** cho quyền refund vì lỗi phát hành. Probe COMPLETED chỉ phục vụ phục hồi/replay Ticket → Payment → Booking; không cho Payment tự bỏ qua OrderCompleted. Event có thể đọc Payment `GET /internal/v1/events/{id}/financial-summary` để phân loại hủy trực tiếp/yêu cầu hủy theo FR-11, không được đọc DB; snapshot này không hứa chặn mọi charge xuất hiện sau lúc đọc. Hủy tiếp theo vẫn áp cơ chế hội tụ cho giao dịch lọt trong khoảng trễ đã được chấp nhận.

### 5.3 Cổng thanh toán

Đường IPN dành riêng Payment, không nhận JWT buyer thay chữ ký cổng. Adapter xác minh chữ ký trên thông điệp chuẩn của provider, merchant account, mã attempt, order, currency, amount, provider result và transaction identity. Chỉ sau xác minh mới insert `charges`; `UNIQUE(provider,merchant_account,provider_charge_id)` phân biệt redelivery một charge với một khoản thu thêm. Không dùng Return page hoặc số tiền FE làm bằng chứng.

Adapter có bốn thao tác: `createPayment(attemptId,amountVnd,expiresAt)`, `verifyNotification(rawRequest)`, `queryPayment(attemptId)`, `refund(refundId,chargeId,amountVnd,requestKey)`/tra cứu kết quả hoàn. Network timeout là UNKNOWN/PROCESSING; trước retry tác động tiền phải query cùng định danh. VNPay ×100 chỉ trong adapter, kiểm chia hết 100 khi giải mã amount và giới hạn provider; không ép giá trị lệch thành amount của đơn. Hợp đồng HTTP/ack cụ thể của merchant phải theo tài liệu provider khi tích hợp; B13 không bịa mã ack sandbox đã được test.

PRJ-024: **không có bảng/luồng Q-07** cho charge sai tiền hoặc không liên kết được. Từ chối chấp nhận và không phát vé; log mã lỗi đã lọc, không ghi raw IPN/secret. Không tuyên bố đã đối soát/phục hồi đầy đủ tiền thực bị thu trong case bị loại này. Các khoản thu muộn/thu thừa đã liên kết đúng vẫn giữ và hoàn, không bị bỏ theo Q-07.

## 6. Vé, email và check-in

QR v1 là bearer token ngẫu nhiên 256 bit bằng CSPRNG, base64url không padding, không nhúng PII/giá/vai trò. Ticket lưu hash SHA-256 để lookup; bản token mã hóa AEAD (AES-256-GCM với nonce ngẫu nhiên 96 bit, authentication tag, AAD=ticketId), kèm key version để chủ đơn tải lại. Key ngoài DB/repo; backup DB mà mất key thì không giải mã tải lại QR. Không đổi format này thành chữ ký HMAC chứa dữ liệu chỉ vì repo cũ có helper QR. Đây là lựa chọn kỹ thuật trong phạm vi token/khóa, không thêm xác thực ảnh/đặt hộ/chuyển nhượng.

Email chỉ gửi thông báo đã phát hành và link đăng nhập xem/tải vé; không gửi raw QR công khai. Email lấy snapshot đơn, không reread profile mới. `ticket_deliveries` là job retry cùng deliveryId; SMTP timeout có thể đã gửi nên không cam kết exactly-once email. Delivery lặp có thể phát sinh email trùng nhưng không tạo vé mới hoặc refund; đây là đánh đổi chấp nhận được của chức năng thông báo đơn giản.

`POST /api/v1/events/{eventId}/check-ins`, ORGANIZER sở hữu event:

```typescript
type CheckIn = {qrToken:string}; // Idempotency-Key UUID là request_key; id do server sinh cho mỗi HTTP receipt
type CheckInResult = {attemptId:UUID;eventId:UUID;ticketId:UUID|null;
  result:'SUCCESS'|'NOT_EVENT_OWNER'|'OUTSIDE_WINDOW'|'UNKNOWN_QR'|
    'WRONG_EVENT'|'NOT_ISSUED'|'VOID'|'ALREADY_USED'|'EVENT_CANCELLED';
  succeeded:boolean;processedAt:Instant};
```

request_hash bao requestedEventId + hash(token) + actor, không raw token. Cùng ID khác dữ liệu 409. Mọi yêu cầu đến ứng dụng với actor xác định lưu kết quả kể cả bị từ chối; request chưa xác thực có security log không lấy subject giả để insert. Retry cùng request trả kết quả gốc nhưng vẫn ghi một audit mới: id mới, cùng request_key, replay_of trỏ bản gốc, succeeded=false, result_code=REPLAYED. Unique(actor_subject,request_key) chỉ trên bản gốc (replay_of NULL); unique success/ticket vẫn giữ. Scan mới cùng vé là ALREADY_USED. Khóa event snapshot trước ticket; kiểm `eventStart <= clock_timestamp() <= eventEnd`, event owner, issuance COMPLETED và ticket VALID rồi atomically VALID→USED + audit trong cùng transaction. Thiết bị không nhận được response báo “chưa xác nhận”, retry cùng key, không báo thành công offline. QR/buyer email không ghi log.

## 7. Hợp đồng cấu hình Event và seat map

### 7.1 Cấu hình bán liên service

```typescript
type PromotionConfig = {promotionId:UUID;code:string;startsAt:Instant;endsAt:Instant;
  maximumUses:UInt64;maximumUsesPerUser:1;
  discount:{kind:'FIXED';amount:Money}|{kind:'PERCENT';percent:number}};
type TicketTypeConfig = {ticketTypeId:UUID;name:string;unitPrice:Money;currency:'VND';
  sectorId:UUID|null;configuredQuantity:UInt64|null;colorCode:string|null};
type SalesConfiguration = {
  schemaVersion:1;eventId:UUID;organizerSubject:Subject;sourceConfigVersion:UInt64;eventStatus:EventState;
  eventTitle:string;eventStartsAt:Instant;eventEndsAt:Instant;venueName:string|null;
  mode:'QUANTITY'|'SEAT_MAP';saleStartsAt:Instant;saleEndsAt:Instant;purchaseLimit:number;
  ticketTypes:TicketTypeConfig[];
  sectors:{sectorId:UUID;kind:'SEATED'|'STANDING';configuredCapacity:UInt64}[];
  seats:{seatId:UUID;sectorId:UUID;ticketTypeId:UUID;seatLabel:string;
    rowName:string;seatNumber:string;isHidden:boolean}[];
  promotions:PromotionConfig[];
};
```

Các counter cấu hình cho phép 0; percent là integer 1..100; fixed >0. QUANTITY sectors/seats rỗng; STANDING không có seat; mọi type SEAT_MAP thuộc sector cùng event. Ghế DRAFT chưa gán type được phép ở editor nhưng **không** gửi cấu hình bán cho ghế bán được thiếu type. Hidden seat có thể chưa gán type ở editor; khi xuất `SalesConfiguration`, chỉ xuất seat có type, hidden không type không vào nguồn cung. Booking giữ mapping type/sector/giá cục bộ; ghế hidden có type thành UNAVAILABLE. Full snapshot mới không được xóa ghế đang HELD/PURCHASED hoặc reset counter; thương mại khóa từ gửi duyệt nên không tạo chức năng sửa giá sau mở bán ở đây.

### 7.2 Editor: form cố định, giữ renderer

GET/PUT `/api/v1/organizer/events/{eventId}/seat-map`, owner Event. PUT chỉ DRAFT + đúng organizer. Input là `SeatMapDraft`; output cùng form đã chuẩn hóa. Lưu full draft một transaction; stable IDs. Ghế không có trong danh sách mới là **xóa nháp**, còn isHidden=true là giữ ghế nhưng không bán. Không xóa nếu tham chiếu còn dùng; có lỗi rollback toàn bộ. Không có ETag cộng tác/merge hai organizer, không lịch sử template/clone.

POST `/api/v1/organizer/events/{eventId}/seat-map/background-image` nhận multipart trường `file` chứa ảnh nền SVG của bản nháp `SEAT_MAP`, chỉ dành cho organizer sở hữu. API kiểm tra SVG và trả `{ "backgroundImageReference": "https://..." }`. Dùng PUT seat-map để lưu tham chiếu này cùng sơ đồ.

```typescript
type Bounds = {x:number;y:number;width:number;height:number};
type SeatLayout = {mode:'grid'|'arc'|'fan';rows:number;seatsPerRow:number;
  gapX:number;gapY:number;paddingX:number;paddingY:number;offsetX:number;offsetY:number;
  seatRadius:number;rowStartCharCode:number;seatStartNumber:number};
type Shape =
  | {shapeType:'rectangle'|'rect'|'roundedRect'|'stage'|'foh'|'circle'|'ellipse';bounds:Bounds}
  | {shapeType:'polygon';bounds:Bounds;points:number[]}
  | {shapeType:'path';bounds:Bounds;pathData:string}
  | {shapeType:'ringSection'|'fan';bounds:Bounds;cx:number;cy:number;
     outerRadius:number;innerRadius:number;startAngle:number;endAngle:number};
type Geometry = {schemaVersion:1;shape:Shape;seatLayout:SeatLayout;
  editorVisible:boolean;editorLocked:boolean};
type SeatMapDraft = {
  schemaVersion:1;layoutId:UUID;name:string;canvasWidth:number;canvasHeight:number;
  backgroundImageReference:string|null;
  layoutData:{schemaVersion:1;decorations:{id:UUID;label:string;colorCode:string;shape:Shape}[]};
  sectors:{sectorId:UUID;name:string;code:string|null;kind:'SEATED'|'STANDING';
    configuredCapacity:UInt64;displayOrder:number;colorCode:string|null;geometry:Geometry;
    seats:{seatId:UUID;seatLabel:string;rowName:string;seatNumber:string;
      coordX:number;coordY:number;ticketTypeId:UUID|null;isHidden:boolean}[]}[];
};
type EventPublic = {eventId:UUID;title:string;description:string;startsAt:Instant;endsAt:Instant;
  venueName:string|null;mode:'QUANTITY'|'SEAT_MAP';ticketTypes:TicketTypeConfig[];
  seatMap:SeatMapDraft|null};
```

Public seatMap là view lọc từ form: không trả hidden seats; editorLocked/editorVisible chỉ dữ liệu trình bày, không nghĩa mở/đóng bán; không để editorVisible=false ngầm xóa nguồn cung. TicketTypeConfig trả giá chuẩn, không lặp giá trong geometry. Background reference được resolver của frontend/storage chuyển thành URL hiển thị; không cho URL tùy ý thành đường đọc file/SSRF.

Validator geometry: mọi number hữu hạn; canvas width/height integer >0; bounds width/height >0; coordX/Y có tối đa hai số lẻ trong phạm vi NUMERIC(10,2); radii dương, 0<=innerRadius<outerRadius; fan innerRadius=0; endAngle khác startAngle và sweep không quá 360 độ; polygon points chẵn và ít nhất 6 số; pathData là SVG path được parse/allow-list lệnh vẽ, không markup/script; rows/seatsPerRow/rowStartCharCode/seatStartNumber integer phù hợp; seatRadius>0, gap/padding không âm. Hình học có số lẻ là đúng, không áp quy tắc nguyên đồng cho canvas.

Các trường thuộc shape khác bị từ chối thay vì giữ blob tự do. Trường presentation không mang sectorType/capacity/typeIds/price. `displayOrder` là thứ tự vẽ, adapter chuyển zIndex; không lưu hai thứ tự khác nhau. Đổi mode cần explicit xác nhận xóa cấu hình không tương thích theo FR-04; PUT seat-map không tự chuyển mode.

## 8. COMPARISON — hợp đồng chuyển FE cũ sang đích

Đã đọc kiểu editor và điểm consumer `frontend/src/components/seat-map/editor/seatMapEditorTypes.ts`, `SeatMapEditorCanvas.tsx` và `runtime/BuyerSeatMapCanvas.tsx` trong repo cũ ngày 2026-09-14. Căn cứ đầy đủ tọa độ/ẩn tại review pack §3.3. Đây là kiểm source, chưa phải browser round-trip.

| Dùng lại | Sửa tại adapter | Bỏ dữ liệu/nhánh dư |
|---|---|---|
| Renderer, kéo/resize, công cụ tạo grid/arc/fan, concert preset | shape/bounds/points và radial fields vào `geometry.shape`; seatLayout đi riêng có kiểu | Alias bounds.x/mapData.x/positionX ở backend; không viết lại renderer |
| Ghế và stable ID, coordX/Y, row/seat/label | `coordX/Y ↔ seat.x/y`; `isHidden ↔ hidden`; giữ ticketType khi hide/unhide | relativeX/Y lưu trùng; không bỏ thuật toán tính relative tạm trong resize |
| Màu loại vé, sector | Derive seat color từ ticket type; displayOrder→zIndex | typeIds/typeNames/capacity lặp trong mapData |
| Local draft phục vụ editor | Import/export dùng chính v1 validator; tải từ API phải khôi phục hidden chính xác | Không để local draft che lỗi server round-trip; không thêm clone source |
| Checkout redirect/polling | Chuỗi Money helper; ISSUING là chờ vé; email sửa ở bước trước tạo đơn | Alias paymentUrl, fallback amount=0; FE tự xác nhận thanh toán từ Return |

`rect`/`rectangle` được giữ như hai giá trị shapeType renderer đã có, **không** là hai tên field cho cùng dữ liệu. Path/radial phải qua test di chuyển/resize như source hiện dùng; việc legacy có fallback vẽ khác nhau giữa editor/buyer không được tuyên bố đã sửa bằng DDL. Giữ renderer không đồng nghĩa mọi bug renderer cũ đã được audit; ca hiển thị được liệt kê ở B15.

## 9. Hồ sơ organizer, follow và API hỗ trợ

User sở hữu `/api/v1/me`, `/organizer-applications`, `/admin/organizer-applications/{id}/approve|reject`, `/organizers/{subject}`, PUT/DELETE `/organizers/{subject}/follow`. Application input cố định `{organizationName:string,shortDescription:string}`; reject `{reason:string}` không rỗng; không thêm ngân hàng/giấy phép/reset-password/social login. Profile công khai `{organizerSubject:Subject,organizationName:string,shortDescription:string,followerCount:number}` chỉ ACTIVE; dùng Subject nhất quán ở đường follow, không lẫn Mongo _id.

Quy trình duyệt User dùng CAS trên application PENDING chưa roleGrant để ghi operationId/REQUESTED trước gọi Keycloak. Reject chỉ được khi chưa có roleGrant; không để một admin reject trong lúc đã bắt đầu cấp quyền. Worker quét PENDING có roleGrant, query role của đúng subject rồi retry hoặc xác nhận; chỉ sau xác nhận ghi ACTIVE. Worker quét ACTIVE và upsert organizer_profiles theo sourceApplicationId/sourceVersion; lỗi ghi profile không làm mất nguồn để rebuild. Không cần transaction Mongo xuyên document hoặc Saga thứ hai. Chưa nhận được role trong token cũ thì client refresh/login lại.

Giữ `organizer_profiles` riêng theo GOV-122; follow unique(buyerSubject,organizerSubject), PUT/DELETE idempotent, count đọc bằng index, không dual-write follower counter. Approve chỉ hoàn tất sau Keycloak xác nhận role ORGANIZER, giữ BUYER; timeout Keycloak không tự ghi ACTIVE. Đây là retry workflow cục bộ của User và nguồn danh tính, **không** thêm Saga nghiệp vụ thứ hai. Baseline quyền admin client/realm phải kiểm ở triển khai; tài liệu này không tuyên bố JSON import sẵn hoạt động hoặc giữ tài khoản cũ.

API đọc danh sách dùng `{items:[...],nextCursor:string|null}` và owner filtering ở backend; page size 1..100 là giới hạn kỹ thuật khởi đầu, không ASR. Hợp đồng CRUD phụ có thể chi tiết hóa theo lát dọc trong chính owner nhưng không thay field/luồng liên service đã mô tả. Không gọi đây là OpenAPI machine-validated: hiện là DTO + quy tắc có thể triển khai và sinh OpenAPI/JSON Schema ở bước code.

## 10. Tự kiểm, giới hạn và nội dung báo cáo

### 10.1 Mapping JSON/cột không để người code tự đoán

| Cột | Form cố định |
|---|---|
| Booking event_sales_snapshots.configuration_snapshot | SalesConfiguration, có schemaVersion=1; chứa giá/type/nhãn/venue và các mảng cấu hình để Booking không gọi Event mỗi lần |
| Booking orders.frozen_purchase_snapshot | PurchaseSnapshot nguyên bản tại freeze; cột tiền/expiry/version phải khớp payload |
| Booking order_items.selection_snapshot | `{schemaVersion:1,seats:{seatId:UUID,seatLabel:string,rowName:string,seatNumber:string}[]}`; QUANTITY/STANDING mảng rỗng; đúng quantity với SEATED |
| Booking promotion_inventory.configuration_snapshot | `{schemaVersion:1,configuration:PromotionConfig}`; id/cửa sổ/giới hạn khớp cột riêng |
| Payment order_payment_snapshots.purchase_snapshot; Ticket issuances.purchase_snapshot | PurchaseSnapshot như §4, không thêm dữ liệu profile hoặc seat map |
| Ticket tickets.display_snapshot | `{schemaVersion:1,eventTitle:string,eventStartsAt:Instant,eventEndsAt:Instant,venueName:string\|null,ticketTypeName:string,seatLabel:string\|null,rowName:string\|null,seatNumber:string\|null}` |
| Event layout_data / geometry | SeatMapDraft.layoutData / Geometry ở §7.2 |
| outbox payload | `Envelope.data` đúng type trong §5.2; envelope fields còn lại nằm ở cột, không hai bộ giá trị độc lập |
| inbox response_payload | Kết quả response có kiểu của command gốc; null nếu event không có response. Không chứa raw IPN/QR/JWT |

`issuances.payment_confirmation_id` lưu orderId dạng chuỗi — khóa chính của payment_confirmations — và không có FK xuyên owner. chargeId trong IssueTickets là khoản được chọn; handler kiểm nhất quán với purchase/order và nguồn Payment. `payment_attempts.request_key/request_hash/payment_url` lưu retry HTTP; `ticket_deliveries.request_key/request_hash` lưu một job gửi lại. Không dùng ID ngẫu nhiên mới cho cùng retry.

Sau khi nhận payload v1, validate toàn bộ DTO và tính nhất quán rồi mới ghi; SQL guard JSON chỉ là hàng rào thứ hai. Những JSON tối giản trong fixture SQL chỉ kiểm khung/constraint và không được dùng làm ví dụ request API hợp lệ.

- Có payload có kiểu cho selection, purchase, Event snapshots, Saga commands/results, check-in và geometry; không dùng object rỗng thay trường chưa chốt.
- Có một nguồn giá, owner và deadline; HTTP/broker retry có khóa; không JOIN xuyên DB.
- Không thêm service, Saga, ngoại lệ Q-07 hoặc nhánh đổi email sau tạo đơn.
- Chưa có contract tests chạy trên service thật; tính đúng của validator, crypto, gateway ack và adapter FE phải được kiểm khi hiện thực theo B15. Đây là giới hạn bằng chứng, không câu hỏi nghiệp vụ hỏi lại Minh.
- Phần đưa vào báo cáo: tại sao snapshot cố định bảo vệ giá và giảm phụ thuộc đồng bộ; vì sao mã tương quan không thay idempotency; vì sao API Return không là bằng chứng thu; phân biệt dữ liệu hình học và nguồn cung. Không đưa khóa, raw QR, callback payload thật hoặc lịch sử refactor làm căn cứ tách service.

| Phiên bản | Ngày | Nội dung |
|---|---|---|
| B13-v0.1 | 2026-09-14 | Đặc tả hợp đồng luồng chính và adapter; chưa phê duyệt gate hoặc hiện thực API |
| B13-v0.2 | 2026-10-03 | Đồng bộ GOV-149/150 theo ảnh: start qua Booking + poll Payment; success Ticket → Booking → Payment. Route/DTO sửa là CANDIDATE, REVIEW_READY; QR thanh toán độc lập còn OPEN; không đổi DDL hoặc nghiệm thu runtime |
| B13-v0.4 | 2026-11-03 | Thêm §3.1 API admin xử lý yêu cầu hoàn theo `BIZ-159`: danh sách refund thất bại, thử lại, ghi nhận đã hoàn ngoài hệ thống và `RefundAdminView`; REVIEW_READY |
| B13-v0.5 | 2026-11-03 | Theo thiết kế payment refund saga (D1–D3): bỏ `Idempotency-Key` ở hai lệnh admin, danh sách refund dùng `page/size` + `PageResponse`, `RefundAdminView` phẳng, thêm `GET /admin/events/{eventId}/refund-progress`; REVIEW_READY |
| B13-v0.6 | 2026-11-03 | Thêm §3.2 API đối soát/chi trả UC-17–19 và hợp đồng `financial-summary` nội bộ theo thiết kế payment reconciliation (D1–D8); REVIEW_READY |

## Phụ lục đối chiếu R0 và phép thử độc lập — 2026-09-14

Qua cửa project/lien-ket-rca.md, đối chiếu R0-v0.5 §3 các mục 4/5/6 ở mức CANDIDATE: B13 có envelope/correlation/traceparent và tên service thống nhất. Việc không đứt trace trên broker/worker/callback vẫn phải chạy kiểm B15/B16; chưa kết luận đạt runtime. Tạo tác thuộc bộ hệ thống, nguồn hình thành liệt kê ở header và quyết định trong thân bài; nguồn RCA chỉ ở phụ lục đối chiếu này, không sinh API, service hoặc bất biến. GOV-144 không nâng trạng thái của R0.

## 11. Thống kê bán vé dùng chung (2026-11-10)

Booking sở hữu bảy GET: `/api/v1/admin/sales/summary`, `/admin/sales/chart`, `/admin/events/sales-statistics` (ADMIN), `/organizers/{organizerSubject}/sales/summary`, `/organizers/{organizerSubject}/sales/chart`, `/organizers/{organizerSubject}/events/sales-statistics` (ADMIN hoặc đúng ORGANIZER), `/events/{eventId}/sales-statistics` (ADMIN hoặc owner event). Các path rút gọn cũng có prefix /api/v1.

Contract đầy đủ và ví dụ: [Thống kê dùng chung](../api-documentation-frontend.md#thống-kê-bán-vé-dùng-chung--2026-11-10). From/to mặc định đầu tháng/hôm nay giờ VN, lọc Order.createdAt. Snapshot PUBLISHED/CANCELLED gồm dòng 0; sold=ISSUING+COMPLETED; state hiện tại, không ledger lịch sử. Hai route chart (admin và organizer) giới hạn 366 kỳ DAY, 104 kỳ WEEK (bắt đầu thứ Hai) hoặc 60 kỳ MONTH; tính cả kỳ đầu và cuối dù không trọn kỳ. Quá giới hạn trả HTTP 400 `INVALID_DATE_RANGE`. Bảng sort doanh số toàn tập trước page. Tiền chuỗi VND; trả thẳng DTO. API summary organizer cũ giữ default ngày mở bán.

Quyền role/owner kiểm trước cache hit. Cache TTL30s, fail-open Redis, không cache lỗi nghiệp vụ, chưa singleflight/invalidation. Mỗi report nhiều query dùng read-only REPEATABLE_READ. Query biểu đồ là ngoại lệ PostgreSQL timezone/to_char + Hibernate GROUP BY biểu thức đã được user duyệt; các query còn lại dùng Spring Data JPA/JPQL, không Criteria/EM/native mới. Không thêm cột; I1 index orders_created_at_idx(created_at).

## 12. Cache GET orders của buyer (2026-11-10)

GET /api/v1/orders giữ nguyên response/params/quyền BUYER. Booking cache theo subject JWT + state/page/size, data TTL24h; generation namespace đổi sau commit trên mọi luồng thay đổi OrderView (tạo, hủy/hết hạn, nhận tiền, phát vé, voucher, freeze). Replays/no-op không invalidate, rollback không đổi generation. RedisService hiện có được tái sử dụng; không thêm query/schema hoặc broker message.

BuyerOrdersChangedEvent là event Spring nội bộ, không phải envelope RabbitMQ hoặc public event liên service. Listener @TransactionalEventListener(AFTER_COMMIT) synchronous, không durable; Redis lỗi/process chết sau commit có thể để cache cũ tới khi payload hết TTL. Metadata generation không TTL, data cũ tự hết hạn; reader cũ không ghi namespace mới. [Contract key/config và giới hạn](../api-documentation-frontend.md#cache-danh-sách-đơn-buyer--2026-11-10).

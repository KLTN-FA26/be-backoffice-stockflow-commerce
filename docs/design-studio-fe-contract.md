# Design Studio: API contract for the frontends

The contract between the backend and the two frontends: the storefront's studio (customers) and the backoffice (Sales
Manager, sales staff). It covers Design Studio packages 2F-1 to 2F-9. The business rules are in kltn-docs
`docs/ecommerce/12-product-design` (cited as 12 §x / BR-x / Bx), `16-sales-chat` and `13-catalog`.

What the backend checks is authoritative. The studio's own checks are a convenience, so the customer sees a problem
before they press a button.

---

## 1. Conventions

- **Envelope.** Every response is `{success, data}`, or `{success: false, errorCode, message, fieldErrors?, details?,
  correlationId, timestamp}`. Null fields are omitted, so test for absence rather than for `null`.
- **Pages.** `?page=0&size=20` returns `data: {items, page, size, totalElements, totalPages, hasNext, hasPrevious}`. `size` is at most 200;
  more is a 400, never a short page.
- **Version.** Every write echoes the `version` the user last read; a stale one is 409 `CONFLICT` (BR-11). These move
  a design's version:
  - saving the layout;
  - uploading a file;
  - submitting;
  - deciding;
  - renaming;
  - joining or leaving a project.

  Re-read the design before the next write.
- **Idempotency.** Send `Idempotency-Key` on POSTs that create something (uploads, submissions). A repeat of a
  settled request is answered with the stored response.
- **Signed links.** `GET .../download-url` returns `{url, expiresAt}`, valid for minutes. Never cache, log or share
  the URL. The object store allows the storefront's origin for `GET` (CORS), so the studio may draw images straight
  from it.
- **Checksums.**
  - A layout is stored as canonical JSON (RFC 8785, JCS), and its checksum is the lower-case hex SHA-256 of that text.
  - The studio must compute the same: numbers as JavaScript doubles, keys sorted by UTF-16 code units, no
    whitespace.
  - Files are bound to the layout by that checksum (BR-10).
- **Dates.** Instants are ISO-8601 UTC. `desiredDeliveryDate` is a calendar date in Vietnam (`Asia/Ho_Chi_Minh`).

---

## 2. Lifecycle

| Design status | Who changes it | Into |
|---|---|---|
| `DRAFT` | the owner | `PENDING_REVIEW` (submission passes preflight), `ARCHIVED` (deleted) |
| `PENDING_REVIEW` | the Sales Manager | `APPROVED` (files stamped, snapshot, own SKU), `DRAFT` (returned with a reason) |
| `APPROVED` | nobody | final: changing it means a revision (a new design) |
| `ARCHIVED` | nobody | final, and invisible (404) |

- A customer holds at most 50 drafts (B37).
- Projects are `ACTIVE` or `ARCHIVED`. A project closes for good once none of its designs waits for review (BR-22).
  A closed project still asks a quote over its **approved** designs (owner decision 2026-12-01; see Quote requests).

---

## 3. Customer endpoints (storefront)

All need a signed-in customer. A design is its owner's; anyone else gets 404, so a design's id reveals nothing.

### Template (P2)
`GET /api/v1/catalog/variants/{slug}/customization` returns the active template of that variant.
Each template is `{templateId, code, name, sku, minDpi, allowedFileFormats, maxFileSizeMb,
allowedFontCodes?, model, printAreas, hasCartonSpec, model3d?, printOptions}`. Filter `templates[]` by `sku`. The
template no longer limits the ink's colour (`printColor` was removed on 2026-12-14): how many colours a design may use
is its print option's `maxColours`, which a variant exception may set to 1 - one colour of any hue. A cup's `material`
may also be `pp`.
- `model` is the cup, bag or box geometry:
  - `{kind: "parametric-cup", topDiameterMm, bottomDiameterMm, heightMm, rimMm, bandTopOffsetMm, bandBottomOffsetMm,
    material}`;
  - or `{kind: "parametric-bag", widthMm, gussetMm, heightMm, topFoldMm, bottomMarginMm, material}` - every figure
    measured on the `.glb`: the fold and the bottom margin are the body above and below the print meshes (kltn-docs 01
    §4.10, 2026-12-03). No `handle`: a handle is only a shape in the file (sent anyway, ignored);
  - or `{kind: "parametric-box", widthMm, depthMm, heightMm, material}` - the closed box's outer sizes (owner decision
    2026-12-26). Its six print areas, in this order: `TOP` (the lid, `widthMm` x `depthMm`), `FRONT` and `BACK`
    (`widthMm` x `heightMm`), `LEFT` and `RIGHT` (`depthMm` x `heightMm`), `BOTTOM` (the base, as the lid), each a
    `rect` read from outside the box. `ONE_SIDE` prints the lid, `TWO_SIDES` the lid and the front, `FULL_WRAP` all six;
    a box has no frame and no seam. A design's `print` and a quote, order or production line's `print` carry the
    template's `kind` as `modelKind`, so that a layout can be named by the faces it prints.
  - No glue flap, no bottom fold, no bleed, no safe margin (owner decision 2026-12-01, kltn-docs 01 §4.10): the shop
    describes where the artwork sits, the producer builds the press's file. A print area is
    `{code, name, xMm, yMm, widthMm, heightMm, shape, uvMapping}`; a cup's `shape` is `rect` or
    `{type: "annular-sector", innerRadiusMm, outerRadiusMm, sweepRad}`, closing exactly once round the cup.
- The cup's sector is computed by the server.
- `hasCartonSpec`: the variant has an active packing unit of more than one piece. Without it a design cannot be
  submitted (`CARTON_SPEC_MISSING`), so the studio can say so before the customer starts.
- `model3d: {url, surfaces: [{printAreaCode, meshName}]}` is the template's `.glb`: a signed link valid one hour,
  readable from the storefront's origin, and the mesh each print area is drawn on (`meshName` is always
  `print:<printAreaCode>`). Absent when the template has no file; the studio then draws the parametric `model`.
  `model`'s measurements are taken from that file by the back office and only ever change together with it.
- `GET /api/v1/designs/{id}/template` returns the template a design is drawn on (see Designs) in nearly the same
  shape, plus:
  - `active`: whether that template still takes **new** designs. A draft keeps its template when it is deactivated
    (B39), so `active: false` alone does not stop a submission;
  - `designable`: the variant is `ACTIVE` and an ordinary one of an `APPROVED` or `PUBLISHED` CUSTOMIZABLE product;
    `false` exactly when a submission now would fail with `VARIANT_UNAVAILABLE`;
  - `hasCartonSpec`: as on `/customization`; `false` exactly when a submission now would fail with
    `CARTON_SPEC_MISSING`;
  - `frozen`: the template came from the design's approval. `false` for a design not approved, and for one approved
    before templates were frozen, which gets the current template: do not draw its file on that one.

  `designable` and `hasCartonSpec` are computed by the very rule the submission's preflight uses, as they are now - also for an approved design,
  whose template is otherwise the one frozen in its snapshot. Gate "Gửi duyệt" on these two, not on whether the
  template is listed in `/customization` (which lists only published products and active templates).

### Designs (P1, P6)
| Endpoint | Body / query | Notes |
|---|---|---|
| `POST /api/v1/designs/mine` | `{productId, sku, templateCode, name, projectId?}` | 201. Empty layout. Every design starts in a project (BR-23.2): the one `projectId` names, else the customer's **default project** (`isDefault`, named "Thiết kế của tôi" in the caller's language), made the first time and retired for a new one (" 2", " 3"…) once full or closed (owner decision 2026-12-01, kltn-docs B50); 404 for a named project that is not the caller's or not of their customer; 409 `DESIGN_PROJECT_ARCHIVED`, `DESIGN_PROJECT_FULL`, `CUSTOMER_NOT_ACTIVE`, `DESIGN_DRAFT_LIMIT_REACHED`. A refused start writes nothing |
| `GET /api/v1/designs` | `?status=&page&size` | The caller's own designs, `ARCHIVED` excluded |
| `GET /api/v1/designs/{id}` | | The design (§6) |
| `PUT /api/v1/designs/{id}/name` | `{version, name}` | Drafts only, otherwise 409 `DESIGN_NOT_DRAFT` - checked before `version`, so a design submitted from another tab says so rather than 409 `CONFLICT`; the same for the archive and the layout save |
| `POST /api/v1/designs/{id}/archive` | `{version}` | Deletes a draft. It leaves its project's open quote request; a request left with no line closes |
| `POST /api/v1/designs/{id}/revisions` | | From an approved design: copies its approved layout and images; counts against the 50 drafts. Body `{projectId?}`, optional. Written into a project (BR-23.3): `projectId` when given (an open project of the caller's with room: 404 when not theirs, 409 `DESIGN_PROJECT_ARCHIVED` / `DESIGN_PROJECT_FULL`); else the source's project while it is open and has room; else 409 `DESIGN_PROJECT_ARCHIVED` / `DESIGN_PROJECT_FULL` with `details.projectId` = the source's project, and nothing is written. A source in no project needs `projectId` (400 `VALIDATION_FAILED`). Never standalone |
| `POST /api/v1/designs/{id}/clones` | `{variantSku, document, projectId?}`; header `Idempotency-Key` **required** | 201 `{design}`. A new draft of the source (any of the caller's designs but an archived one) on another ACTIVE variant of the same product, with the active template `document.templateCode` names; `document` is the layout fitted to that template (checked as a layout save, at most 1,000,000 bytes) and may place only the source's images. The clone gets the source's images **with the same `assetId`s**, so the layout needs no rewriting. Name `"<source name> · <sku>"`. Written into a project exactly as a revision is (BR-23.3, owner decision 2026-11-25): `projectId` when given, else the source's open project with room, else 409 `DESIGN_PROJECT_ARCHIVED` / `DESIGN_PROJECT_FULL` with `details.projectId`; never standalone. `notInProject` is no longer sent (it would always be null). A `projectId` that is not a UUID is 400 `VALIDATION_FAILED`. 409 `DESIGN_CLONE_TARGET_INVALID` (same variant, another product, a variant that cannot be designed on), `DESIGN_DRAFT_LIMIT_REACHED`, `PRODUCT_NOT_CUSTOMIZABLE`; 404 `PRINT_CONFIG_NOT_FOUND`; 400 `VALIDATION_FAILED`; 413. Same key and body again: the first answer; same key, other body: 422 `IDEMPOTENCY_KEY_REUSED` |
| `GET /api/v1/designs/{id}/history` | `?page&size` | Decision history, newest first (§7) |
| `GET /api/v1/designs/{id}/snapshot` | | The approved snapshot: files, `document`, `documentChecksum`, `assets`, `customerSku` |
| `GET /api/v1/designs/{id}/template` | | The template the design is drawn on: current for a draft (B39); frozen in the snapshot for an approved design |

### Layout (P3)
- `GET /api/v1/designs/{id}/document` returns `{designId, version, document, checksum, updatedAt}`.
- `PUT /api/v1/designs/{id}/document` takes `{version, document}`:
  - at most 1,000,000 bytes, and at most 200 elements a surface;
  - `templateCode`, `sku` and surface codes must match the design's template;
  - an image element's `assetId` must be an image of this design.

  It returns the stored canonical layout and its checksum.

### Images (P4)
- **Multipart upload:** `POST /api/v1/designs/{id}/assets` with part `file`.
- **Straight to storage:**
  1. `POST /api/v1/designs/{id}/assets/uploads` with `{fileName, contentType, sizeBytes, sha256}` returns
     `{uploadId, method, url, headers, expiresAt}`.
  2. The browser sends the file with `method` to `url`, with exactly `headers`.
  3. `POST /api/v1/designs/{id}/assets` with `{uploadId}` records it.
- **Rules (both paths):**
  - PNG, JPEG or WebP, and only types in the template's `allowedFileFormats`;
  - at most `maxFileSizeMb`, at most 40 MP, at most 100 images a design;
  - only drafts take images;
  - pixel size is measured after EXIF rotation.
- **From the project library:** `POST /api/v1/designs/{id}/assets/library` with `{assetId}` copies a project library
  file into the design, checked against this design's template; 415 if the template does not take its type.
- **Reading:** `GET /api/v1/designs/{id}/assets` lists them (newest first); `GET .../assets/{assetId}/download-url`
  returns a signed link. `inLayout`: the image is placed in the design's layout, for an approved design in the one
  approved.
- Uploading 120 files an hour per user is allowed; more is 429.

### Rendered files
- **Upload:** `POST /api/v1/designs/{id}/artifacts?role=&documentChecksum=` (multipart `file`), or the slot path
  (`/artifacts/uploads`, then `/artifacts` with `{uploadId, role, documentChecksum}`).
- **Roles the studio renders:** `CUSTOMER_PREVIEW` (an image), `PRINT_READY` (PDF) and `TECHNICAL_SPEC` (PDF).
- **The design file (`PRINT_READY`, kltn-docs 12 §3):** a PDF that describes the design - where every element sits
  on each print area, at real size - for the producer, who builds the press's file from it (bleed, die line, glue flap,
  a bag's flat sheet, white underlay, colour separation). Vector where it can be, one optional content group (layer)
  per element.
  - **Pages.** One page per print area, in the template's order: a cup one page, a bag four (FRONT, BACK, LEFT, RIGHT,
    in the order the template lists them), a box six (TOP, FRONT, BACK, LEFT, RIGHT, BOTTOM). Any other page count is
    refused (`PRINT_FILE_INVALID`).
  - **Page size.** The MediaBox is the print area's flat bounding box, ±0.5 mm (`widthMm × heightMm` of the area; for
    a cup the flattened sector's bounding box). No bleed and no blank margin around it. Example, a 12 oz cup
    (`CUP12-BODY`, the cup below): 269.39 × 117.43 mm.
  - **What the server does at approval.** It checks the page sizes again and sets each page's TrimBox, BleedBox and
    CropBox to the whole page (removing an ArtBox); everything else the studio wrote - layers, XMP, trailer `/ID` - is
    kept, and the identification fields it sets are listed in §11.
- **The technical spec (`TECHNICAL_SPEC`):** the multi-page A4 landscape design description (positions, sizes and
  colours of each element, the proof sign-off box). It is stored and handed over as it is; the server reads nothing
  in it.
- **Reading:** `GET .../artifacts` lists them, `GET .../artifacts/{artifactId}/download-url` returns a signed link.
  `outdated`, in the list and only while the design waits for a review (`SALES_REVIEW`, `PENDING_REVIEW`): the
  submitted file no longer fits the layout, template or print rule, so an approval would answer
  `DESIGN_FILES_OUTDATED`; absent for any other file.
  Before the link is issued:
  - a file of the **approved** bundle is checked against its checksum: missing or changed is 409 `CONFLICT`;
  - any other file (a draft's) is checked only for being there: missing is 503 `STORAGE_ERROR`.

  Either way no link to a broken file is ever issued.
- **Generated at approval, never uploaded:** the stamped `PRINT_READY` and `PRODUCTION_INSTRUCTION`.

### Submission (P5)
A design is submitted **only through its project**, one or more at a time: `POST /api/v1/design-projects/{id}/review-rounds`
(see "Batch submission" under Projects). `POST /api/v1/designs/{id}/technical-review-requests` and its
`quoteRequest` ("Gửi duyệt và yêu cầu báo giá" on one design) are gone (owner decision 2026-12-01, kltn-docs 12 BR-19):
a quote asked with a submission is the project's request (BR-25.1). For each design of a round:
1. **Preflight on the saved layout.** A failure is recorded as `PREFLIGHT_FAILED` and the version does not move; the
   round answers 422 `DESIGN_BATCH_PREFLIGHT_FAILED` with `details.designs: [{designId, issues: [{rule,
   surfaceCode?, elementId?, message, values?}]}]` (§8).
2. **The three files must be rendered from the current layout and template.** Otherwise the same 422 names the design
   with `roles` instead of `issues`. A template edited in place since rendering counts too.
3. **On success** every design of the round is `PENDING_REVIEW` and locked; the answer is 201 `{roundId, project,
   quoteRequest?}`.

### Quote requests (12 §4.8, §4.11)
**Only the project asks a quote** (owner decision 2026-12-01). The single design's request is gone:
`POST/GET /api/v1/designs/{id}/quote-requests`, `/api/v1/design-quote-requests/**` and
`POST /api/v1/design-quote-requests/{id}/quote` answer 404. The button on a design ("Thêm vào yêu cầu báo giá của dự
án") and the one on the project call the same endpoint, which **adds** lines; see Projects below.

- One request per project is open at a time (`uk_design_project_quote_request_open`). Once a quote answers it, or Sales
  or the customer close it, the next ask opens a new one.
- A line names a design waiting for review, returned for changes, or approved (BR-25); Sales quote it once
  `approvedCount == lineCount`. A draft never submitted is 409 `DESIGN_NOT_APPROVED`.
- **A closed (`ARCHIVED`) project** asks too, over **approved designs only**, on every line of its request (kept and
  added): anything else is 409 `DESIGN_PROJECT_ARCHIVED` with `details.designIds`. Submitting, moving designs and the
  library still want an open project.
- A request's `version` moves with every change of it or of its lines.

### Projects (12 §4.9–§4.11)
| Endpoint | Body | Notes |
|---|---|---|
| `POST /api/v1/design-projects` | `{name, description?}` | 201 |
| `GET /api/v1/design-projects` | `?status=ACTIVE\|ARCHIVED&page&size` | The caller's own, newest first, with `designCount` |
| `GET /api/v1/design-projects/{id}` | | The project with `designs` side by side (archived ones excluded) and `assetCount` |
| `PUT /api/v1/design-projects/{id}` | `{version, name, description?}` | Open projects only |
| `POST /api/v1/design-projects/{id}/archive` | `{version}` | 409 `DESIGN_PROJECT_HAS_PENDING` while a design waits for review |
| `POST /api/v1/design-projects/{id}/designs` | `{designId}` | Adds a design in no project, or moves one from another of the caller's open projects (BR-23.4); its history gets `REMOVED_FROM_PROJECT` (old project) then `ADDED_TO_PROJECT` (this one). 404 for a design not the caller's, archived, or of another customer; 409 `DESIGN_PROJECT_ARCHIVED` (this project closed, or the design's project closed: then `details.projectId` names it), `DESIGN_PENDING_IN_PROJECT` (waiting for review), `DESIGN_IN_OPEN_QUOTE_REQUEST` (an open quote request of its project names it; `details.projectId`), `DESIGN_PROJECT_FULL` (20), `CONFLICT` (moved meanwhile: retry). A design never leaves for no project: `DELETE /api/v1/design-projects/{id}/designs/{designId}` is gone (404/405) |
| `GET /api/v1/design-projects/{id}/history` | `?page&size` | The project's history (§7) |
| `POST /api/v1/design-projects/{id}/assets` | multipart `file`; header `Idempotency-Key` optional | The library: as a design's images; at most 30 files (409 `DESIGN_PROJECT_LIBRARY_FULL`). With a key, a retry of an upload that succeeded returns the same file and takes no second place; the same key with another file is 422 `IDEMPOTENCY_KEY_REUSED` |
| `POST /api/v1/design-projects/{id}/assets/from-design` | `{designId, assetId}` | 201, the library file (as an upload's). A server-side copy of an image of one of the project's designs; the same pair again returns the file it made. 404 when the design is not the caller's or not in this project, or the image is not that design's; 409 `DESIGN_PROJECT_LIBRARY_FULL`, `DESIGN_PROJECT_ARCHIVED` |
| `GET /api/v1/design-projects/{id}/assets`, `.../assets/{assetId}/download-url` | | |
| `DELETE /api/v1/design-projects/{id}/assets/{assetId}` | | 204. Designs it was placed on keep their copy |
| `GET /api/v1/design-projects/{id}/texts` | | The library's texts, newest first: `[{id, projectId, text, style, createdAt}]` |
| `POST /api/v1/design-projects/{id}/texts` | `{text, style: {fontCode, sizePt, color, bold?, italic?, align, letterSpacingEm?, lineHeight, outline?: {color, widthMm}}}` | 201, the text. `text` 1–500 characters; `color` `#rgb`/`#rrggbb`/`#rrggbbaa`; `align` `left`/`center`/`right`; `sizePt`, `lineHeight`, `outline.widthMm` > 0; `bold`/`italic` default `false`, `letterSpacingEm` `0`. At most 30 texts, apart from the 30 files: 409 `DESIGN_PROJECT_LIBRARY_FULL`; closed project 409 `DESIGN_PROJECT_ARCHIVED` |
| `DELETE /api/v1/design-projects/{id}/texts/{textId}` | | 204. Open projects only |
| `POST /api/v1/design-projects/{id}/preflight-failures` | `{items: [{designId, issues: [{rule, surfaceCode?, elementId?}]}]}` | 201, one history row `{actorId, event: "BATCH_PREFLIGHT_FAILED", notes, createdAt}`. For a batch the studio's own preflight refused; nothing else changes. 1–20 items, 1–50 issues each, every field at most 64 characters; a `message` is accepted and not stored. Notes: `"<designId>: RULE SURFACE/element, ...; ..."`. 404 for a design not in the project; 409 `DESIGN_PROJECT_ARCHIVED`; 429 `RATE_LIMITED` (60 an hour) |
| `POST /api/v1/design-projects/{id}/review-rounds` | `{designs: [{id, version}, ...], quoteRequest?}` | "Gửi duyệt" - the only submission, details below |
| `POST /api/v1/design-projects/{id}/quote-request-lines` | `{lines: [{designId, cartons}], desiredDeliveryDate?}` | **Adds** designs to the project's open request, or opens one. A design already on it takes the cartons sent now; every other line stays; `desiredDeliveryDate`, when sent, replaces the request's, else it is kept. 201 with a new request; 200 when added, or when it already asks exactly that (nothing written, nobody told). 1–20 lines, each design once, cartons 1..max, date today or later (400); 404 for a design not of the project or a project not the caller's; 409 `DESIGN_NOT_APPROVED` (`details.designIds`), `DESIGN_PROJECT_ARCHIVED` (`details.designIds`), `CUSTOMER_NOT_ACTIVE`. Answers the request (`DesignProjectQuoteRequestResponse`, with `version`) |
| `POST /api/v1/design-projects/{id}/quote-requests` | `{lines: [{designId, cartons}], desiredDeliveryDate?, requestId?, version?}` | **Replaces every line**: the customer's edit of the request (drop a line, change cartons or the date); a line left out is dropped, an empty `lines` closes the open request. Use `quote-request-lines` to add. `version` (optional): the request's `version` as read, **sent together with that request's `requestId`** (400 without it: versions count per request, a new request starts at 0 again); when the request changed since (a line added by another tab, a submission or the add button), 409 `CONFLICT` and nothing changes; not sent, the old behaviour. 201 new / 200 open one; 409 `QUOTE_REQUEST_ALREADY_QUOTED`, `DESIGN_QUOTE_REQUEST_CLOSED` for a `requestId` no longer open, `DESIGN_NOT_APPROVED`, `DESIGN_PROJECT_ARCHIVED`, `CUSTOMER_NOT_ACTIVE` |
| `GET /api/v1/design-projects/{id}/quote-requests` | | The project's requests, newest first, each with `version` |

**Batch submission (`review-rounds`):**
- at least 1 draft (one alone is a round of one), all or none (BR-19; before 2026-12-01 at least 2);
- designs that cannot go as they are are **all** named, whichever check met them (the first read, or the locked
  check just before submitting):
  - `details.designs: [{designId, errorCode}]`, every design refused, each with its own code: `NOT_FOUND` (deleted,
    or not in this project), `DESIGN_NOT_DRAFT` (submitted, approved or archived since), `CONFLICT` (a draft at another
    version);
  - the answer's own code is the most serious of them, in that order: 404 `NOT_FOUND`, then 409 `DESIGN_NOT_DRAFT`,
    then 409 `CONFLICT`;
  - `details.designIds`: the designs refused for that same code (as before);
- a design no longer a draft is `DESIGN_NOT_DRAFT` even when its `version` is stale too: status is checked before
  version, for a design submitted alone as well;
- if any fails preflight, the answer is 422 `DESIGN_BATCH_PREFLIGHT_FAILED` with
  `details.designs: [{designId, issues? | roles?}]`;
- on success it returns 201 `{roundId, project}`.

---

## 4. Backoffice endpoints

| Endpoint | Permission | Notes |
|---|---|---|
| `GET/POST /api/v1/products/{productId}/variants/{variantId}/customization-templates`, `PUT /{templateId}`, `POST /{templateId}/activation`, `/deactivation` | `product-customization-templates` | Templates (2F-2) |
| `GET /api/v1/designs/review-queue` | `design-designs:APPROVE` | Designs submitted on their own **before 2026-12-01** (no new ones: every submission is a round), the longest waiting first |
| `POST /api/v1/designs/{id}/reviews` | `design-designs:APPROVE` | `{version, approved, notes}`, details below |
| `GET /api/v1/design-review-rounds`, `/{id}` | `design-designs:APPROVE` | A project's batch as one item, with the project's name, the customer, and each design as `{designId, design?, outcome?, decidedAt?}`: `design` only while it waits or once approved, `outcome` once decided; `closedAt` once every design is decided |
| `POST /api/v1/design-review-rounds/{id}/approvals` | `design-designs:APPROVE` | "Duyệt tất cả", details below |
| `GET /api/v1/design-project-quote-requests` | `design-quote-requests:READ` | `?customerId&status=OPEN\|CLOSED&ready&responsibleToMe&page&size`: project requests with the project's name and a line per design, details below |
| `POST /api/v1/design-project-quote-requests/{id}/closure` | `design-quote-requests:UPDATE` | `{reason}`: close a request without a quote (BR-25.3) |
| `POST /api/v1/design-project-quote-requests/{id}/quote` | `sales-quotes:CREATE` | Draw the DRAFT quote once every line is approved; the request closes |
| `GET /api/v1/design-snapshots` | `design-snapshots:READ` | Approved designs and their own SKUs by customer |
| `GET /api/v1/design-snapshots/{id}/preview` | `design-snapshots:READ` | `?customerId=`: a signed link to the picture the customer confirmed, with `designId`, the design it is of |

**Templates and their `.glb` (`/api/v1/products/{productId}/variants/{variantId}/customization-templates`):**

The back office measures the model from its `.glb` at upload, so a template's measurements and its file are saved
together and never apart.

| Endpoint | Body | Notes |
|---|---|---|
| `POST` | `multipart/form-data`: part `template` = the template JSON, sent as a Blob with type `application/json`; part `file` = the `.glb` | 201. The file is required: without one (or as plain JSON) 409 `PRINT_CONFIG_MODEL_FILE_REQUIRED` |
| `PUT /{templateId}` | the same multipart, `template` with `version`; `file` optional | Measurements, print areas, mesh map and file are saved in one transaction; a failure changes nothing |
| `PUT /{templateId}` | `application/json`, the template with `version` | For edits without a file |
| `POST /{templateId}/activation`, `/deactivation` | `{version}` | Activation needs a file and a complete mesh map, else 409 / 422 as below |
| `GET /{templateId}/model-file/download-url` | | A signed link to the stored `.glb` |

The response is the template with `model3d: {hasFile, fileName?, fileChecksum?, surfaces: [{printAreaCode,
meshName}]}`; `fileChecksum` is the SHA-256 (hex) of the file. `PUT /{templateId}/model-file` is gone: a file alone
would leave the measurements of the file before.

- **File:** a glTF 2.0 binary (`.glb`), at most 10 MB, virus-scanned. 415 `UNSUPPORTED_MEDIA_TYPE`, 413
  `PAYLOAD_TOO_LARGE`, 400 `VALIDATION_FAILED` when the scan refuses it, 429 `RATE_LIMITED` when too many files are
  being scanned at once (retry later). The download link names the file `<name>.glb`, also for a file stored before
  the extension was kept.
- **Order of checks on `POST`**, as the server runs them - the cheap, pure checks before the file is scanned and
  stored, the product last, inside the transaction:
  1. a file is there: a JSON `POST` (no file) is 409 `PRINT_CONFIG_MODEL_FILE_REQUIRED`, whatever the product;
  2. the model and the print areas: 400 `PRINT_CONFIG_INVALID` with `fieldErrors` (below), whatever the product;
  3. the file itself: 415 / 413 / 400 / 429 as above;
  4. the product: 409 `PRODUCT_NOT_CUSTOMIZABLE`; then the code (400 `PRINT_CONFIG_INVALID`, 409
     `PRINT_CONFIG_CODE_TAKEN`) and the mesh map (422).

  So a multipart `POST` with an invalid model on a product that is not customizable is 400, not 409. The order is
  kept on purpose: checking the product first would cost a virus scan and an upload for a request the model alone
  already refuses.
- **No bleed, safe margin, glue flap or bottom fold** (owner decision 2026-12-01): a print area takes only `code` and
  `name`; the model has none of them. Sent anyway, they are ignored.
- **`PRINT_CONFIG_INVALID` (400)** carries `fieldErrors: [{field, message, code}]`: `field` is the path in the request
  (`model.rimMm`, `model.topFoldMm`, `model.heightMm`, `printAreas[i].name`, ... - `i` the area's index in the
  request), `message` the English reason, `code` the rule (`Range`, `OneOf`, `NoBand`, ...). Map `field` to the form; show `message` only
  as a fallback.
- **Values only a new file may change** (409 `PRINT_CONFIG_MODEL_FILE_REQUIRED`, the message names them). Checked on
  **every** save without a file, whether or not the template has one. Values are stored as sent and compared after
  rounding each to 0.01 mm, so re-sending what was read is never refused:
  - cup: `topDiameterMm`, `bottomDiameterMm`, `heightMm`, `bandTopOffsetMm`, `bandBottomOffsetMm`;
  - bag: `widthMm`, `gussetMm`, `heightMm`, `topFoldMm`, `bottomMarginMm` (all measured on the file since 2026-12-03);
  - box: `widthMm`, `depthMm`, `heightMm`;
  - the model's `kind`, and the set of `model3d.surfaces`. A request with no `surfaces` keeps the stored rows whose
    print area the new model still has, and drops the others.

  Free to change without a file: `name`, `minDpi`, `printColor`, `allowedFileFormats`, `maxFileSizeMb`,
  `allowedFontCodes`, `rimMm`, `material`, and each print area's
  name. A template
  written before files were required, with none, is read as before and takes only these edits until a file is
  uploaded with it. One written before models were stored (no `model` at all) is refused (409) on any save without
  a file, since any `model` sent differs in `kind`: it needs the file with its measurements.
- **Activation** of a template without its file, or without a model at all, is 409
  `PRINT_CONFIG_MODEL_FILE_REQUIRED`: in both cases the fix is to upload the `.glb` with its measurements.
- **Mesh map with a file** (stored, or sent with the request): every print area has exactly one entry, on the mesh
  `print:<printAreaCode>` (`print:BODY`, `print:FRONT`, `print:TOP`, ...). Otherwise 422
  `PRINT_CONFIG_SURFACES_INVALID` with
  `fieldErrors`: `model3d.surfaces` / `PrintAreaMissing`, `model3d.surfaces[i].meshName` / `MeshNameMismatch`, and the
  earlier `PrintAreaUnknown`, `PrintAreaDuplicate`, `Size`. Checked again on activation.
- Stale `version`: 409 `OPTIMISTIC_LOCK`. Permission `product-customization-templates:{VIEW_PAGE, READ, CREATE,
  UPDATE}`, held by the Sales Manager and the System Admin. There is no `DELETE`: a template is never deleted - designs
  and snapshots name it - only deactivated, which is an `UPDATE`.

**`POST /designs/{id}/reviews`:**
- Returning requires `notes`, 1–2000 characters.
- Approving stamps the print file, draws the production instruction, freezes the snapshot and issues the own SKU, all
  in one step (BR-09). The answer to an approval can be:
  - 409 `DESIGN_PRINT_FILE_INVALID`;
  - 409 `CUSTOMER_SKU_SOURCE_UNAVAILABLE`, after which the design stays pending.

**`POST /design-review-rounds/{id}/approvals`:**
- Body `{designs: [{id, version}]}`: each design still waiting is approved in turn.
- The answer is `{outcomes: [{designId, outcome: APPROVED|NOT_APPROVED|SKIPPED, errorCode?, message?}], round}`.

**`GET /design-project-quote-requests`:**
- Each line carries the design as it is now: `designStatus`, `customerSku` once approved, and `returnReason` while it
  is a draft again; `approvedCount` / `lineCount` say whether it can be quoted.
- `closedOutcome` (`QUOTED`, `CLOSED_BY_STAFF`) says how a closed request ended; a request the customer emptied, or
  whose designs were all deleted, has none.
- The permission resource `design-quote-requests` keeps its code; its screen is `/design-project-quote-requests`.

**Who reads what:**
- A reviewer reads a design while it waits for review.
- A holder of `design-quote-requests:READ` reads a design that has an open request while it waits or once it is
  approved. A returned draft is the customer's alone.
- Staff see a project's name only (BR-17).

---

## 5. Notifications (in-app inbox; mail best effort)

| When | Who | Link |
|---|---|---|
| A project batch submitted | holders of `design-designs:APPROVE`, once a round | `/admin/design-review-rounds/{roundId}` |
| A design approved or returned | the owner | the design |
| A project quote asked, or lines added or changed | whoever looks after the customer | `/admin/design-project-quote-requests` |
| Every design of an open project request approved | whoever looks after the customer | `/admin/design-project-quote-requests` |

"Whoever looks after the customer" is its Sales owner or the owner's cover; a customer with no active owner reaches
the Sales Managers, marked "cần phân công" (14 §4.1 step 1). The project request also has its card in the chat
(16 BR-11).

---

## 6. The design object

`{id, customerId, productId, ownerUserId, name, status, version, productSlug, sku, templateCode, projectId,
currentArtifactId, previewArtifactId, reviewRequestedAt, reviewedAt, reviewedBy, reviewNotes, parentSnapshotId,
updatedAt, previewUrl?, variantName, productName}`.

- `previewUrl` is a signed link to the current `CUSTOMER_PREVIEW`, absent when there is none; lists carry it too.
- `variantName` is the variant's name, or its SKU when it has none; `productName` names the product even once it is
  no longer sold.
- `reviewNotes` is the reason the design was returned.
- `updatedAt` covers layout saves.
- `parentSnapshotId` is set on a revision.

---

## 7. History words

- **Design (12 §5.3):**
  - `CREATED`, `DERIVED_FROM_SNAPSHOT`;
  - `PREFLIGHT_FAILED`, `SUBMITTED_FOR_REVIEW` (names the round of a batch);
  - `RETURNED`, `APPROVED` (snapshot, SKU, checksum, and the manager's note);
  - `ARCHIVED`;
  - `QUOTE_REQUESTED` ("Asked again: ..." when an open request changes);
  - `ADDED_TO_PROJECT`, `REMOVED_FROM_PROJECT`.

  Rows written by the retired staff workflow keep their old words.
- **Project (12 §5.4):** `PROJECT_CREATED`, `ASSET_ADDED`, `ASSET_REMOVED`, `TEXT_ADDED`, `TEXT_REMOVED`,
  `BATCH_PREFLIGHT_FAILED`, `BATCH_SUBMITTED`, `BATCH_CLOSED`, `PROJECT_QUOTE_REQUESTED`, `PROJECT_ARCHIVED`.
  `TEXT_*` are the library's texts, beyond kltn-docs.

---

## 8. Preflight rules (server)

Every finding blocks; there is no warning level (B18). Each finding has a `rule`:

| `rule` | Meaning | `values` |
|---|---|---|
| `EMPTY_DESIGN` | nothing on any surface | |
| `ELEMENT_INVALID` | an element the rules cannot read | |
| `OUTSIDE_PRINT_AREA` | an image or drawing reaching past the print area or covering none of it, or text anchored off it. An element covering the whole area is a background, cut to the area. (`CROSSES_SAFE_AREA` is gone with the safe line, 2026-12-01) | |
| `DPI_BELOW_MIN` | effective resolution below the template's `minDpi` (default 300) | `dpi`, `minDpi` |
| `ASSET_INVALID` | not this design's image, or a type or size the template no longer takes | |
| `FONT_NOT_ALLOWED` | a font outside `allowedFontCodes` | |
| `VARIANT_UNAVAILABLE` | the variant or product can no longer be designed on | |
| `CARTON_SPEC_MISSING` | the variant has no carton specification (B25) | |
| `PRINT_FILE_INVALID` | the design file or spec is not a PDF, or the design file is not one page per print area of its size | |

The server has no font metrics, so it checks text by its anchor only. How far text reaches is the studio's to check.

This list is the whole set today. A new or renamed `rule` is announced to the frontends before it ships.

---

## 9. Error codes (design)

**409:**
- `DESIGN_DRAFT_LIMIT_REACHED`, `DESIGN_NOT_DRAFT`, `DESIGN_NOT_APPROVED`;
- `DESIGN_FILES_OUTDATED` (`details.roles`), `DESIGN_PRINT_FILE_INVALID`, `DESIGN_ASSET_LIMIT_REACHED`;
- `DESIGN_PROJECT_ARCHIVED`, `DESIGN_PROJECT_FULL`, `DESIGN_PROJECT_LIBRARY_FULL`, `DESIGN_PROJECT_HAS_PENDING`;
- `DESIGN_PENDING_IN_PROJECT`, `DESIGN_IN_OPEN_QUOTE_REQUEST`, `DESIGN_CLONE_TARGET_INVALID` (`DESIGN_IN_ANOTHER_PROJECT` is no longer sent: a design moves);
- `CUSTOMER_NOT_ACTIVE`, `CUSTOMER_SKU_SOURCE_UNAVAILABLE`, `CONFLICT` (stale version);
- in a batch, `NOT_FOUND`, `CONFLICT` and `DESIGN_NOT_DRAFT` carry `details.designIds` and `details.designs`.

**Other statuses:**
- 422: `DESIGN_PREFLIGHT_FAILED` (`details.issues`), `DESIGN_BATCH_PREFLIGHT_FAILED` (`details.designs`);
- 415: `UNSUPPORTED_MEDIA_TYPE`;
- 413: `PAYLOAD_TOO_LARGE`;
- 429: `RATE_LIMITED`;
- 404: `NOT_FOUND`, for anything not the caller's.

Every message has Vietnamese text in the `_vi` bundle. Show `errorCode`-specific copy in the UI rather than the
`message`.

---

## 10. What the storefront must change (from the 2026-11-05 build)

**Status and lifecycle:**
- `designStatusSchema` is `DRAFT | PENDING_REVIEW | APPROVED | ARCHIVED`.
- Drop `reviewPassed`, `awaitingConfirmation` and "Chốt thiết kế".
- Add "Chờ duyệt" and "Bị trả lại (lý do)" using `reviewNotes`.

**Submitting ("Gửi duyệt"):**
1. Save the layout.
2. Render and upload `CUSTOMER_PREVIEW`, `PRINT_READY` and `TECHNICAL_SPEC` with the layout's `documentChecksum`.
3. Re-read the design's `version`.
4. Submit.

Show `DESIGN_PREFLIGHT_FAILED` issues per element, and select the element when its issue is clicked.

**The studio's own preflight:** `OUTSIDE_PRINT_AREA` blocks, except for a background covering the whole area. There is
no DPI warning level, and the minimum is the template's `minDpi` (300).

**Add:**
- deleting a draft, renaming;
- "Thêm vào yêu cầu báo giá của dự án" on a design (cartons, delivery date), through `quote-request-lines`;
- showing the open request;
- the own SKU on an approved design.

**Projects:**
- a list, and the project screen with designs side by side;
- adding and removing designs;
- the library and "place from library";
- "Gửi duyệt cả bộ" with per-design errors;
- "Yêu cầu báo giá cả dự án".

**Remove:** `reviewerUserId` and QC from the UI; the reviewer is the Sales Manager.

**Backoffice:**
- the review queue and rounds (decide per design, "Duyệt tất cả");
- the project quote request list with the close action (the single design's list is gone);
- templates.

---

## 11. Known limits

- **PDF/X:** the stamped design file is still identified as PDF/X-4 (`GTS_PDFXVersion`, `Trapped`) and
  carries one `GTS_PDFX` output intent from `stockflow.design.print.output-intent`, in place of the studio's: by
  default ISO Coated v2 (ECI), condition `FOGRA39`, info "ISO Coated v2 (ECI)", registry `http://www.color.org` - the
  file `ISOcoated_v2_eci.icc` bundled with the server, byte for byte the one the storefront embeds from
  `public/print/icc/`. A printer's own profile replaces it by configuration (`DESIGN_PRINT_ICC_PROFILE`,
  `DESIGN_PRINT_OUTPUT_CONDITION`, `DESIGN_PRINT_OUTPUT_INFO`); the production instruction says which intent is
  embedded. Colours are never converted to the profile, and nothing in the build checks conformance (no veraPDF). The
  file is a description for the producer (kltn-docs 12 §3, 2026-12-01), who prints from a file of their own; dropping
  the PDF/X identification is a later change.
- **Quotes:** writing a quote from a request, with the customer's SKU filled in, is plan D5 and belongs to the order
  module. Quotes, orders and production orders still use the blank SKU and snapshot until then.
- **Library formats:** the library takes the image types a design takes (PNG, JPEG, WebP). B43's SVG and PDF are
  refused, because no template could place them.
- **Text extent:** the server cannot check how far text reaches (see §8).
- **One formula in three places.** The print areas are computed from the model by the server
  (`CupGeometry`, `PrintConfigRules`), the storefront and the back office alike. `PrintConfigRulesTest` pins the
  server's with literal numbers, the same as the frontends' test: a 90 / 60 / 110 mm cup, band 6 mm below the rim
  and 8 mm above the base → inner radius 230.04 mm, outer 327.05 mm, sweep 0.84894 rad, box 269.39 × 117.43 mm (no
  glue flap since 2026-12-01). Whichever side changes the formula fails its own test. The server rounds to 0.01 mm when it stores.

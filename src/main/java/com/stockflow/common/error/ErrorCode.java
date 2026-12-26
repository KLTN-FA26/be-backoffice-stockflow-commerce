package com.stockflow.common.error;

/**
 * Shared business error codes. Clients branch on the code, never on the human-readable message.
 *
 * <p><b>Adding a code is a contract change.</b> Every code here can appear in an API response and
 * a client may branch on it, so a code is added freely and renamed never. The message is free to
 * change — it is for humans, and it gets translated.</p>
 *
 * <p>Codes are grouped by the HTTP status they map to, because that mapping is the part clients
 * actually depend on: whether to show a form error, retry, or give up.</p>
 */
public enum ErrorCode {
    // ---- 400: the request itself is wrong; retrying it unchanged will not help
    VALIDATION_FAILED("Invalid request data", 400),
    /** A customization template's model, limits or print areas cannot be printed as given (kltn-docs 01 BR-21). */
    PRINT_CONFIG_INVALID("The customization template is not valid", 400),
    /**
     * A print method, print product type, matrix cell, variant exception or history row breaks a rule of the print
     * configuration (design-3d-print plan §3); the field errors name the field and the rule.
     */
    PRINT_RULE_INVALID("The print rule is not valid", 400),
    /**
     * Stock that cannot be used as asked: blocked or expired stock to ship, several layers where one is meant, a
     * layer the fixed stock policy refuses to raise. The name is from the configurable policy team plan 5-5 removed
     * (with {@code INVENTORY_POLICY_INVALID} and {@code COUNT_POLICY_CONFLICT}); kept, since clients match on it.
     */
    INVENTORY_POLICY_STOCK_CONFLICT("This stock cannot be used this way; reconcile it first", 409),
    CATALOG_SLUG_EXISTS("This storefront URL is already reserved", 409),
    CATALOG_LISTING_REQUIRED("Configure the storefront listing before publishing", 409),
    /**
     * Publishing a variant of a product that is not PUBLISHED, or a quote or order line on one (the field error carries
     * the purchasability verdict of the same name). kltn-docs 01 §5, chốt lại 2026-12-04, vòng đời mới.
     */
    PRODUCT_NOT_PUBLISHED("The product is not published", 409),
    /** kltn-docs 01 §5 (chốt lại 2026-12-04): a variant is published only with a published image of its own. */
    PRODUCT_GALLERY_REQUIRED("The variant needs a published image of its own", 409),
    /** Review of #109, item 6: a quote, its acceptance or its order, or a new sample, on a SKU no longer ACTIVE. */
    SKU_NOT_SELLABLE("The SKU is no longer active; change the line to an active SKU", 409),
    /** SCRUM-461, kltn-docs 01 §3 and §5: a product is identified by its brand too, so it is chosen before publishing. */
    PRODUCT_BRAND_REQUIRED("A brand is required before publishing", 409),
    /** SCRUM-87: the request requires a tax class, so a product reaching publication without one is a legacy row. */
    PRODUCT_DETAILS_REQUIRED("A tax class is required before publishing", 409),
    /** SCRUM-87: a retired brand stays on the products that chose it, but no product newly chooses it. */
    BRAND_INACTIVE("This brand is inactive and cannot be chosen for a product", 409),
    /** SCRUM-461, kltn-docs 01 BR-02: only a draft is deleted. */
    PRODUCT_NOT_DELETABLE("Only a draft product can be deleted", 409),
    /** SCRUM-461: stock, a production order, an order or a design already points at the product. */
    PRODUCT_IN_USE("The product is referenced by stock, production orders, orders or designs", 409),
    PRICE_NOT_AVAILABLE("No selling price is available for this SKU", 409),
    /** 13 BR-04 (2026-11-26): the variant has no standard price. */
    STANDARD_PRICE_NOT_FOUND("This variant has no standard price", 404),
    /** 13 BR-04: a standard price is a catalogue variant's; a customer's own SKU is priced from its cost (B2.4). */
    STANDARD_PRICE_VARIANT_REQUIRED("A standard price is set for a variant of the catalogue, not a customer's own SKU",
            409),
    /** P7: a customer group (customer.segment) that does not exist. */
    SEGMENT_NOT_FOUND("Customer group not found", 404),
    MALFORMED_REQUEST("The request body could not be read", 400),
    /** SCRUM-243: the units of a return do not add up (received, accepted and rejected, where they went, how made good). */
    RETURN_QUANTITIES_INVALID("The quantities of this return do not add up", 400),
    UNSUPPORTED_PARAMETER("Unsupported parameter value", 400),
    /** The URL itself was refused before routing: {@code //}, an encoded {@code ..}, a {@code ;}. */
    REQUEST_REJECTED("The request URL is not acceptable", 400),
    /** A permission-matrix edit named a code no {@code @PermissionResource} declares. */
    UNKNOWN_PERMISSION("One or more permissions do not exist", 400),

    // ---- 401 / 403: who the caller is, and what they may do
    UNAUTHORIZED("Not authenticated", 401),
    FORBIDDEN("Not authorised", 403),
    /** Distinct from FORBIDDEN: the action is allowed, but not on these rows. See {@code DataScope}. */
    OUT_OF_DATA_SCOPE("Not authorised for this data", 403),
    /** A provider webhook whose signature is missing, wrong or outside the replay window (SCRUM-352). */
    WEBHOOK_SIGNATURE_INVALID("The webhook signature is missing or invalid", 401),

    // ---- 404
    NOT_FOUND("Resource not found", 404),
    ROLE_NOT_FOUND("Role not found", 404),
    USER_NOT_FOUND("User not found", 404),
    PRODUCT_NOT_FOUND("Product not found", 404),
    BRAND_NOT_FOUND("Brand not found", 404),
    VARIANT_NOT_FOUND("Variant not found", 404),
    /** A customization template that does not exist, or not on this variant (kltn-docs 01 §4.10). */
    PRINT_CONFIG_NOT_FOUND("Customization template not found", 404),
    /** A print method that does not exist (design-3d-print plan §3.1). */
    PRINT_METHOD_NOT_FOUND("Print method not found", 404),
    /** A print product type that does not exist (design-3d-print plan §3.2). */
    PRINT_PRODUCT_TYPE_NOT_FOUND("Print product type not found", 404),
    /** A print material that does not exist (product owner, 2026-12-20: materials are data). */
    PRINT_MATERIAL_NOT_FOUND("Print material not found", 404),
    /** A variant's print exception that does not exist (design-3d-print plan §3.2). */
    PRINT_VARIANT_RULE_NOT_FOUND("Print exception not found", 404),
    /** The variant is not put in a print product type by hand: it takes the automatic match. */
    PRINT_VARIANT_TYPE_NOT_FOUND("The variant has no print product type chosen by hand", 404),
    ATTRIBUTE_NOT_FOUND("Attribute not found", 404),
    ATTRIBUTE_VALUE_NOT_FOUND("Attribute value not found", 404),
    MEDIA_NOT_FOUND("Media not found", 404),
    CUSTOMER_NOT_FOUND("Customer not found", 404),
    ADDRESS_NOT_FOUND("Address not found", 404),
    WAREHOUSE_NOT_FOUND("Warehouse not found", 404),
    WORKSHOP_NOT_FOUND("Workshop not found", 404),
    /** G4-5: a parcel of another task is not found either. */
    PACKAGE_NOT_FOUND("Package not found", 404),
    SHIPMENT_NOT_FOUND("Shipment not found", 404),
    GOODS_RECEIPT_NOT_FOUND("Goods receipt not found", 404),
    /** Also the answer for a message of another user: an inbox id is only meaningful to its recipient. */
    NOTIFICATION_NOT_FOUND("Notification not found", 404),
    /** Also the answer for a zone of another warehouse: a zone id is only meaningful in its own. */
    ZONE_NOT_FOUND("Zone not found", 404),
    SHELF_NOT_FOUND("Shelf not found", 404),
    SHELF_LEVEL_NOT_FOUND("Shelf level not found", 404),
    BIN_NOT_FOUND("Bin not found", 404),
    AREA_NOT_FOUND("Area not found", 404),
    BOUNDARY_NOT_FOUND("Boundary not found", 404),
    /** The storage location id or code is not on any warehouse map. */
    LOCATION_NOT_FOUND("Location not found", 404),
    /** No stock of this SKU (and lot) is held at this location. */
    STOCK_ITEM_NOT_FOUND("No such stock at this location", 404),
    /** No stock package (carton) with this id or LPN (SCRUM-473). */
    STOCK_PACKAGE_NOT_FOUND("No such stock package", 404),
    STOCK_ADJUSTMENT_NOT_FOUND("Stock adjustment not found", 404),
    CANCELLATION_REQUEST_NOT_FOUND("Cancellation request not found", 404),
    /** SCRUM-243: no return request by that id - or not the caller's own, which is not revealed. */
    RETURN_REQUEST_NOT_FOUND("Return request not found", 404),
    RESERVATION_NOT_FOUND("Stock reservation not found", 404),
    /** The SKU has no inventory item yet: its logistics data must be completed first (docs 01 BR-03). */
    INVENTORY_ITEM_NOT_FOUND("No inventory item for this SKU", 404),
    /** No such unit of measure on this SKU's inventory item (docs 01 UoM conversion). */
    UOM_CONVERSION_NOT_FOUND("No such unit of measure on this SKU", 404),
    /** No such sales unit on this variant (docs 01 BR-11). */

    /** Credentials were correct but the account is LOCKED or DISABLED. Distinct from UNAUTHORIZED,
     *  which covers "wrong username or password" without revealing the account exists. */
    ACCOUNT_NOT_ACTIVE("This account cannot sign in right now", 403),
    /** Too many wrong passwords in a row; the lock ends on its own (SCRUM-456). Only revealed to a
     *  caller who then gave the right password, so it cannot be used to probe for accounts. */
    ACCOUNT_TEMPORARILY_LOCKED("Too many failed sign-in attempts; try again later", 403),
    /** The administrator-set temporary password is older than 72 hours; only a reset by an administrator
     *  helps (SCRUM-474 FIRST-LOGIN). Like ACCOUNT_NOT_ACTIVE it is only revealed after the right password. */
    TEMPORARY_PASSWORD_EXPIRED("The temporary password has expired; ask an administrator to reset it", 403),
    /** The account still has an administrator-set password: every call except changing it (and reading who
     *  you are, and signing out) is refused until it is changed (SCRUM-474 FIRST-LOGIN). */
    PASSWORD_CHANGE_REQUIRED("You must change your temporary password before using the system", 403),
    /** You can only hand out what you hold: a role or permission the caller lacks, or managing an
     *  account that holds more than the caller (SCRUM-456). */
    PRIVILEGE_ESCALATION("You cannot grant or manage permissions you do not hold yourself", 403),
    /** The account administration endpoints never act on the caller's own account. */
    OWN_ACCOUNT_NOT_MANAGEABLE("You cannot change your own account from user management", 403),
    /** Only the person who asked for a stock adjustment may take it back (SCRUM-459). */
    ADJUSTMENT_NOT_REQUESTER("Only the person who requested this stock adjustment can withdraw it", 403),

    /** The current password given when changing it was wrong. Distinct from a weak new password so a
     *  form can mark the right field, and a 400 rather than a 401 so a client does not read it as
     *  "your session expired" and sign the user out. */
    INVALID_CURRENT_PASSWORD("The current password is incorrect", 400),

    /** The new password is the same as the current one. */
    PASSWORD_UNCHANGED("The new password must differ from the current one", 400),
    /** SCRUM-427: commercial terms that contradict themselves (kltn-docs 18 §3). */
    CREDIT_PROFILE_INVALID("These commercial terms are inconsistent", 400),

    // ---- 409: the request is fine, the current state is not
    CONFLICT("Conflicting state", 409),
    /** kltn-docs 16 §5: the conversation cannot move to that status from where it is, or not by this caller. */
    CHAT_TRANSITION_NOT_ALLOWED("The conversation cannot move to that status now", 409),
    /**
     * The conversation is closed, or resolved past its reopen window: nothing more is written in it. The customer
     * reopens, which starts a new conversation continuing it (16 §5).
     */
    CHAT_CONVERSATION_ENDED("The conversation has ended; start a new one", 409),
    /** 16 edge case "nhiều agent cùng mở": only the agent in charge (or a chat supervisor) answers the customer. */
    CHAT_NOT_ASSIGNEE("Only the agent in charge of the conversation can do this", 409),
    /** Claiming a conversation another agent already has. */
    CHAT_ALREADY_ASSIGNED("Another agent already has this conversation", 409),
    /** The account a conversation was to be handed to does not answer customers (chat-conversations:UPDATE, staff). */
    CHAT_AGENT_NOT_AVAILABLE("This person cannot take chat conversations", 409),
    /** A retried send named the client id of an earlier message with something else in it. */
    CHAT_CLIENT_MESSAGE_ID_REUSED("This client message id was already used for another message", 409),
    /** 16 package 3: a card, a system line, someone else's message or a deleted one is not edited or deleted. */
    CHAT_MESSAGE_NOT_EDITABLE("This message cannot be changed", 409),
    /** A message is edited or deleted by its author within the edit window (5 minutes) of sending it. */
    CHAT_EDIT_WINDOW_PASSED("The time to change this message has passed", 409),
    /** Chat by deal: a message's deal is set once; one that has a deal is not tagged again. */
    CHAT_MESSAGE_ALREADY_TAGGED("This message already belongs to a deal", 409),
    /** CSAT: a conversation is rated while it is resolved. */
    CHAT_CSAT_NOT_OPEN("This conversation cannot be rated now", 409),
    /** CSAT: a conversation is rated once. */
    CHAT_CSAT_ALREADY_GIVEN("This conversation was already rated", 409),
    /**
     * A card's action that is not open to the caller or to the card now: the customer's action taken by staff (16 BR-10,
     * BR-11), a card that is no longer open, an action the card's kind does not have.
     */
    CHAT_CARD_ACTION_NOT_ALLOWED("This action is not available on this card", 409),
    /** 16 BR-11: a quote is drawn up from a quote request only once its design is approved. */
    CHAT_DESIGN_NOT_APPROVED("The design is not approved yet; a quote follows its approval", 409),
    /**
     * A staff note mentions someone who may not read the conversation (role screens §C-C, C-5): a mention would push the
     * conversation's content to them. Nothing is stored; the details name them ({@code userIds}), and the answer is to
     * hand the conversation over, which makes them a reader.
     */
    CHAT_MENTION_NOT_READER("Someone you mentioned cannot read this conversation; hand it over to them instead", 409),
    /**
     * The customer already has the most open general conversations allowed (CHAT-HOP-DONG D2,
     * {@code stockflow.chat.max-open-general-per-customer}); {@code details.openConversationIds} names them.
     */
    CHAT_TOO_MANY_OPEN_CONVERSATIONS("You already have the most open conversations allowed; continue one of them", 409),
    /** Two conversations that cannot be merged (D7): the localized reason says why. */
    CHAT_MERGE_NOT_ALLOWED("These conversations cannot be merged", 409),
    /** An internal question already answered or withdrawn (D4): it does not change any more. */
    CHAT_INTERNAL_REQUEST_CLOSED("This internal question was already answered or withdrawn", 409),
    /** "Waiting on another team" names nobody (D4): ask a colleague first. */
    CHAT_INTERNAL_REQUEST_REQUIRED("Ask a colleague first: say whom the conversation waits for", 409),
    /** The person asked does not answer internal questions ({@code chat-internal-requests:UPDATE}, D4). */
    CHAT_CONSULTEE_NOT_AVAILABLE("This person does not answer internal questions", 409),
    /** An escalation names no active chat supervisor (D6). */
    CHAT_ESCALATION_TARGET_INVALID("Escalate to an active chat supervisor", 409),
    /** Only the assigned agent snoozes their own open conversation (D8). */
    CHAT_SNOOZE_NOT_ALLOWED("Only the agent in charge snoozes an open conversation", 409),
    /** The inventory item already has a unit with this code (its base unit included). */
    UOM_CONVERSION_DUPLICATE("This SKU already has a unit of measure with this code", 409),
    /** 01 BR-03: one active carton per SKU ({@code uk_uom_conversions_one_carton}); the other is retired first. */
    UOM_CARTON_ALREADY_DECLARED("This SKU already has a carton unit; retire it before declaring another", 409),
    /**
     * Owner decision Q1 (2026-11-26): a customer's own SKU is packed in its catalogue variant's carton and has none of
     * its own; a carton write named by a customer's SKU's code would change every customer's carton of the variant
     * ({@code UomConversionServiceImpl}; the database cannot tell, both resolve to the variant since V20270105000100).
     */
    UOM_CARTON_OF_CUSTOMER_SKU("A customer's own SKU is packed in its variant's carton; declare cartons on the variant",
            409),
    /**
     * The base unit, or a unit a variant sells in, cannot be deleted or retired (docs 01 BR-10, BR-11); a unit
     * a document counts in keeps its factor and code and is not deleted (BR-10, V20261020000600).
     */
    UOM_CONVERSION_IN_USE("This unit of measure is the base unit, is still sold in, or is used by a document", 409),
    /** The variant already sells in this unit. */
    INSUFFICIENT_STOCK("Not enough available stock", 409),
    /** The destination already holds this SKU and lot in another status (stock of two statuses does not merge). */
    STOCK_STATUS_MISMATCH("The destination holds this lot in a different status", 409),
    /** The location exists, but it, its shelf or its warehouse is BLOCKED, in MAINTENANCE or INACTIVE (issue #67). */
    LOCATION_NOT_USABLE("This location cannot take stock right now", 409),
    /** A named location, or its shelf, is INACTIVE: off the layout, so it gets no label (SCRUM-97). */
    LOCATION_INACTIVE("This location is off the layout", 409),
    /** A label print whose selection resolves to no location on the layout (SCRUM-97). */
    LOCATION_LABELS_EMPTY("No storage location matches this selection", 422),
    /** More labels than one print request renders; print by zone or shelf instead (SCRUM-97). */
    LOCATION_LABELS_TOO_MANY("Too many labels for one request", 422),
    /** A carton label print that names neither a receipt line with live cartons nor any carton (SCRUM-473). */
    STOCK_PACKAGE_LABELS_EMPTY("Choose a receipt line or the cartons to print", 422),
    /** More carton labels than one print request renders (SCRUM-473). */
    STOCK_PACKAGE_LABELS_TOO_MANY("At most 500 carton labels at a time", 422),
    /**
     * Docs 11 BR-01: a move stays inside one warehouse (SCRUM-459). Stock never changes warehouse: transfers between
     * warehouses were removed, a Production Order delivers straight to the warehouse that ships (kltn-docs 17).
     */
    MOVE_ACROSS_WAREHOUSES("Stock moves only between locations of one warehouse", 409),
    /**
     * Four eyes: whoever asked for a stock adjustment may not decide it - nor, for a {@code COUNT_VARIANCE}, whoever
     * counted the line it came from.
     */
    ADJUSTMENT_SELF_APPROVAL("A stock adjustment cannot be decided by the person who requested it", 409),
    INVALID_ADJUSTMENT_TRANSITION("This stock adjustment has already been decided", 409),
    /** The life of a stock package (V20261020000100): RECEIVING → IN_STOCK | VOID, IN_STOCK → CONSUMED | LOST, LOST → IN_STOCK. */
    INVALID_STOCK_PACKAGE_TRANSITION("This stock package cannot do that in its current status", 409),
    INVALID_RECEIPT_TRANSITION("This goods receipt cannot move to that status right now", 409),
    /** The location exists but is not the kind of area this step needs (RECEIVING, QUARANTINE), or is in another
     *  warehouse. */
    LOCATION_AREA_MISMATCH("The location is not an area of the right kind in this warehouse", 409),
    /** BR-03: a receipt line without its lot - every SKU is lot-tracked (kltn-docs 01 BR-17, team plan 5-5). */
    RECEIPT_LOT_DATA_INVALID("Every receipt line needs a lot number", 409),
    /** Two receipt lines for the same production order line (uk_goods_receipt_lines_production_order_line). */
    DUPLICATE_RECEIPT_LINE("The same production order line appears twice on this receipt", 409),
    /**
     * SCRUM-473: a receipt line that has ever had labelled cartons - VOID ones too, which still point at it
     * ({@code fk_stock_package_receipt_line}) - cannot be removed from the draft, and its unit cannot change while it
     * keeps cartons in the old one. Such a line is dropped by cancelling the receipt and counting it again.
     */
    RECEIPT_LINE_HAS_PACKAGES("This receipt line has labelled cartons", 409),
    /** SCRUM-473: the cartons counted on a receipt line hold more units than the line received. */
    RECEIPT_PACKAGES_EXCEED_LINE("The cartons hold more than the receipt line", 422),
    /** Kltn-docs 03 BR-12: every unit received is in a carton; units outside one are not received. */
    RECEIPT_LINE_NOT_IN_CARTONS("Every unit of a receipt line must be in a carton", 422),
    /** SCRUM-92: no putaway task with this id. */
    PUTAWAY_TASK_NOT_FOUND("Putaway task not found", 404),
    /** SCRUM-92: the task has been put away completely; nothing is left to move. */
    PUTAWAY_TASK_DONE("This putaway task is already done", 409),
    /** SCRUM-92: more units than the task has left, a zero or negative count, or part of a carton. */
    PUTAWAY_QUANTITY_EXCEEDED("The putaway quantity does not fit what the task has left", 422),
    /** SCRUM-92: the scanned LPN is not the task's carton (or none was scanned for a carton task). */
    PUTAWAY_LPN_MISMATCH("The scanned carton is not the one this putaway task is for", 409),
    /** SCRUM-92: the chosen target is a storage area; goods are put away into bins. */
    PUTAWAY_TARGET_NOT_BIN("Goods are put away into a bin, not a storage area", 422),
    /** SCRUM-92, kltn-docs 05 BR-03: the putaway would take the bin past its computed volume or its weight limit. */
    LOCATION_CAPACITY_EXCEEDED("This bin has no room left for this carton", 409),
    /**
     * kltn-docs 06 BR-01, 11 BR-10: a carton does not fit the bin dimension by dimension, even turned on the
     * horizontal when its item allows. Every move of a carton into a bin is refused for it: putaway, put-back, a move.
     */
    CARTON_DOES_NOT_FIT_BIN("This carton does not fit the bin", 422),
    /**
     * kltn-docs 06 BR-23: resizing a bin, a level's clear height or a carton unit would leave a carton standing where it
     * no longer fits, or a bin holding more volume than it has. The details list the bins and cartons; move them first.
     */
    CARTONS_WOULD_NOT_FIT("This change would leave cartons that no longer fit where they stand", 409),
    /**
     * kltn-docs 06 BR-04: a bin, a shelf, an area or a warehouse is not made INACTIVE while cartons still stand there.
     * The details give the count and list the first cartons; move them first. BLOCKED and MAINTENANCE stay allowed.
     */
    LOCATION_HOLDS_CARTONS("This place still holds cartons; move them first", 409),
    /** kltn-docs 05 BR-13: a carton goes to the OVERFLOW area only when no bin of its warehouse takes it. */
    PUTAWAY_OVERFLOW_NOT_ALLOWED("A bin can still take this carton; put it away into a bin", 409),
    /** Kltn-docs 05 §4.5: no putaway trip with this id. */
    PUTAWAY_TRIP_NOT_FOUND("Putaway trip not found", 404),
    /** Kltn-docs 05 BR-15: a clerk has one open putaway trip (LOADING or IN_PROGRESS) at a time. */
    PUTAWAY_TRIP_ALREADY_OPEN("You already have a putaway trip open", 409),
    /** Kltn-docs 05 §5: the trip is not in the status this step needs (loading a cart that left, closing a closed one). */
    PUTAWAY_TRIP_INVALID_STATE("This putaway trip is not in a state that allows this", 409),
    /** Kltn-docs 05 §5: a trip sets off with at least one carton on the cart. */
    PUTAWAY_TRIP_EMPTY("The cart has no carton; scan cartons onto it first", 422),
    /** Kltn-docs 05 BR-15: a carton is on one open cart at most; this one is on somebody else's. */
    PUTAWAY_TASK_ON_ANOTHER_TRIP("This carton is on the cart of another putaway trip", 409),
    /** Kltn-docs 05 §4.5: the scanned carton is not on this trip's cart. */
    PUTAWAY_CARTON_NOT_ON_TRIP("This carton is not on the cart of this putaway trip", 409),
    /** Kltn-docs 05 §4.5 step 17: a trip is worked and closed by its own clerk; a warehouse manager may close it. */
    PUTAWAY_TRIP_NOT_YOURS("This putaway trip belongs to another clerk", 403),
    /**
     * SCRUM-473: a line with cartons names the active packing unit they are in; a loose line counts in the base unit
     * and claims no packing unit it holds no carton of.
     */
    RECEIPT_LINE_UNIT_INVALID("A receipt line counts in its item's base unit, or in an active packing unit it has cartons of", 422),
    RECEIPT_LINE_NOT_FOUND("This receipt has no such line", 404),
    /** Photos of a delivery or of one of its lines: a bounded set, not an album. */
    GOODS_RECEIPT_PHOTO_LIMIT_REACHED("This receipt has as many photos here as it may hold", 409),
    /** BR-ORD-007 / BR-CUS-003: new work (a sample round, a quote, an order) is only for an ACTIVE customer. */
    CUSTOMER_NOT_ACTIVE("This customer is not active and cannot take on new work", 409),
    /** SCRUM-394: a sample is linked only to a quote still being negotiated. */
    QUOTE_NOT_OPEN("The quote is no longer open", 409),
    /** SCRUM-448: a quote moves only along 03-state-machines §18. */
    INVALID_QUOTE_TRANSITION("This quote cannot move to that status right now", 409),
    /** BR-ORD-008: a quote is answered only within its validity. */
    QUOTE_EXPIRED("This quote is no longer valid", 409),
    /** BR-ORD-007: a quoted line is ordered at or above its minimum order quantity. */
    QUOTE_BELOW_MOQ("The quantity is below the minimum order quantity of the quote", 409),
    /**
     * R1: a line drafted without a price - only a reorder drafted before team plan 5-2 has one - waits for Sales;
     * nothing is sent or accepted unpriced.
     */
    QUOTE_NOT_PRICED("A line of this quote has no price yet; Sales enters it before the quote is sent", 409),
    /** 4B-2, QD-16: a quote drafted on blanks and designs before the customer's own SKUs is kept to read. */
    QUOTE_LINES_LEGACY("This quote was drafted on blanks and designs; quote the customer's own SKUs instead", 409),
    /** Flow audit 2026-12-03 §2: a new quote is drawn up for one design project of its customer. */
    QUOTE_PROJECT_REQUIRED("A quote is drawn up for one design project", 400),
    /**
     * Flow audit 2026-12-03 §2: every line of a quote names a SKU of a design in the quote's project now
     * ({@code details.skus}, {@code details.projectId}; tg_quote_line_in_project says it again).
     */
    QUOTE_LINE_OUTSIDE_PROJECT("These SKUs are not of designs in the quote's project", 409),
    /** Flow audit 2026-12-03 §2: a project is bound once, to a legacy draft; it never changes afterwards. */
    QUOTE_PROJECT_FIXED("The quote's project cannot change", 409),
    /**
     * Flow audit 2026-12-03 §5: Sales took the sent quote back to revise it; the customer answers the next revision.
     */
    QUOTE_BEING_REVISED("Sales are revising this quote; wait for the new version", 409),
    /**
     * Flow audit 2026-12-03 §4.3: the quote a merge ask names takes no merge now. {@code details.reason}: EXPIRED,
     * CANCELLED, ACCEPTED_CONVERT_FIRST, CUSTOMER_SIGNED, SIGNED, ORDER_NOT_DRAFT, ORDER_CANCELLED, LEGACY,
     * OTHER_ADDRESS, SUPPLEMENT (merge into the quote it supplements), SUPPLEMENT_REQUIRED (a converted quote: its
     * order's supplementary quote takes the merge), or a status the quote is in.
     */
    QUOTE_MERGE_TARGET_INVALID("This quote cannot take more products now", 409),
    /** §4.3: the quote changed since the customer chose it; {@code details.quoteVersion} is its version now. */
    QUOTE_MERGE_TARGET_CHANGED("The quote just changed; reload and choose again", 409),
    /** §4.4, §4.5: the merge ask was decided already (absorbed, declined or withdrawn). */
    QUOTE_MERGE_ASK_NOT_PENDING("This merge request is no longer waiting", 409),
    /** §4.4, Q13: an accepted quote takes no merge; Sales convert it and add the products in a supplementary quote. */
    QUOTE_MERGE_CONVERT_FIRST("The customer accepted this quote: create its order, then add the products in a "
            + "supplementary quote", 409),
    /** §4.2, §6.3, decision 9.5: a quote drawn up before projects takes no merge and no supplement. */
    QUOTE_LEGACY_NO_MERGE("This quote predates projects; it takes no merges or supplements", 409),
    /**
     * Flow audit 2026-12-03 §6.3: the order can no longer be amended by a supplementary quote; {@code details.reason} is
     * ORDER_NOT_DRAFT, ORDER_CANCELLED, CONTRACT_CUSTOMER_SIGNED, CONTRACT_SIGNED or ORDER_WITHOUT_SHIPPING_PLAN.
     */
    QUOTE_SUPPLEMENT_NOT_ALLOWED("The order can no longer be changed by a supplementary quote", 409),
    /** §6.3: a supplementary quote sent changes at least one line. */
    QUOTE_SUPPLEMENT_EMPTY("A supplementary quote changes at least one line", 400),
    /** §6.1: a supplementary quote leaves the order a line; an order with none is cancelled instead. */
    QUOTE_SUPPLEMENT_EMPTIES_ORDER("A supplementary quote cannot remove every line; cancel the order instead", 409),
    /** §6.3: {@code details.reason} USE_CHANGE, CHANGE_AND_REMOVE, NOT_ON_ORDER or SKU_OF_OTHER_LINE. */
    QUOTE_SUPPLEMENT_LINE_INVALID("This line cannot be added, changed or removed this way", 400),
    /** §6.4: a supplementary quote is applied to its order when accepted, never converted. */
    QUOTE_SUPPLEMENT_NOT_CONVERTIBLE("A supplementary quote is applied to its order when accepted", 409),
    /** 4B-3 (kltn-docs 14 §4.1 step 3, BR-21): a line's VAT follows its product's tax class, which is not set yet. */
    QUOTE_TAX_CLASS_MISSING("A product on this quote has no tax class; set it before the quote is sent", 409),
    /** B2.5 (BR-Q24): a SKU whose order makes plates no order has paid for yet is sent with its plate fee. */
    QUOTE_PLATE_FEE_MISSING("A SKU on this quote needs plates made and has no plate fee; edit the quote", 409),
    /**
     * B2.5 (BR-Q24): the plate fee is charged once per making - none for a usable set, a making another order carries,
     * or one the company bears; also a second conversion charging the same making.
     */
    QUOTE_PLATE_FEE_REORDER("A SKU on this quote has a plate fee it must not carry; edit the quote and take it off",
            409),
    /**
     * QUYET-DINH-16-12 C6, SOAT-CODE-13 N1: a supplement takes off a SKU whose plate fee pays for plates already made
     * for the order - the order owes that making for good, so the fee line stays.
     */
    QUOTE_SUPPLEMENT_PLATES_MADE("The plates this SKU's plate fee pays for are made: the order keeps its plate fee",
            409),
    /**
     * SOAT-CODE-14 M5: a SKU leaving the order keeps its plate fee on plates a SKU the order keeps prints with, but
     * every such SKU has a plate fee line of its own at another VAT - two fees are never summed at one rate.
     */
    QUOTE_SUPPLEMENT_PLATE_FEE_MOVE("No SKU the order keeps can take this SKU's plate fee at its own VAT", 409),
    /**
     * 14 BR-10 (2026-11-26): a quote waiting for the Sales Manager to approve its prices is neither edited nor sent;
     * Sales withdraws it first.
     */
    QUOTE_PRICE_REVIEW_PENDING("This quote is waiting for its prices to be approved; withdraw it to change it", 409),
    /** 14 BR-10: there is no price approval waiting on this quote to approve, reject or withdraw. */
    QUOTE_PRICE_REVIEW_NOT_PENDING("This quote is not waiting for its prices to be approved", 409),
    /** 14 BR-10, as a product approval (01 §2): whoever sent a quote for approval does not approve or reject it. */
    QUOTE_PRICE_REVIEW_SELF("The prices of a quote are approved by someone other than whoever sent it for approval",
            403),
    /**
     * Quote rework 2026-12-15 (ADR-0021, BR-Q09): a price break of a line has no price band yet - no cost sheet in force
     * covers its cartons, its plates must be made again and nobody decided it, or they have no price in the plate price
     * list - so the quote is drafted but neither sent nor approved.
     * {@code details.lines[{lineNo, sku, cartons, reason}]}, reason NO_COST, COST_EXPIRED, BELOW_LOWEST_BREAK or
     * PLATE_REMAKE_COST_MISSING or PLATE_COST_MISSING. Sales see it, so the message never says "cost": the floor would give the cost away.
     */
    QUOTE_PRICING_NOT_READY("Some price breaks of this quote have no price band yet; it can be drafted but not sent",
            409),
    /** ADR-0021 (BR-Q11): approving a break priced below its cost needs a reason; only the approver sees this. */
    QUOTE_BELOW_COST_REASON_REQUIRED("Approving a price below cost needs a reason", 400),
    /**
     * ADR-0021 (BR-Q02): the cartons breaks of a cost sheet are 1 to 10, each from 1 carton up, strictly increasing,
     * each with a whole unit cost above 0. {@code details.field}.
     */
    COST_SHEET_BREAKS_INVALID("The carton breaks of the cost sheet are not valid", 400),
    /** ADR-0021 (BR-Q03): a cost sheet's last day is on or after its first. */
    COST_SHEET_VALIDITY_INVALID("The validity period of the cost sheet is not valid", 400),
    /** ADR-0021: a cost sheet is entered only for a customer's SKU that is ACTIVE. {@code details.sku}. */
    COST_SHEET_SKU_INACTIVE("The SKU is not active; no cost sheet can be entered for it", 409),
    COST_SHEET_NOT_FOUND("Cost sheet not found", 404),
    /**
     * ADR-0021 (BR-Q06): a SKU's own band belongs to the cost sheet in force; one replaced since is kept as it was.
     * {@code details.activeSheetId}.
     */
    COST_SHEET_SUPERSEDED("This cost sheet has been replaced; work on the one in force", 409),
    /**
     * ADR-0021 (BR-Q36, SOAT-CODE-5 F1): an extension never shortens a cost sheet; one that would end no later than the
     * sheet it extends changes nothing and is refused. {@code details.validUntil} is the sheet's own last day.
     */
    COST_SHEET_EXTENSION_NOT_LATER("This cost sheet already runs at least as long as an extension would; nothing to "
            + "extend", 409),
    /**
     * ADR-0021 (BR-Q05, BR-Q08): a margin pair outside 0 <= minimum <= target <= 1000, a price step not offered, a
     * validity, notice or due time out of range, or a pair for a carton break the sheet does not have.
     * {@code details.field}.
     */
    MARGIN_POLICY_INVALID("The margin policy is not valid", 400),
    /** ADR-0021 (BR-Q06): a SKU's own price band is always set with a reason. */
    MARGIN_OVERRIDE_REASON_REQUIRED("A SKU's own price band needs a reason", 400),
    /**
     * ADR-0021 (KE-HOACH 3.11.4): a design is approved with its plate choice - new plates, or the plates of the SKU
     * it revises. {@code details.designId}.
     */
    PLATE_CHOICE_REQUIRED("Choose the plates for this design before approving it", 400),
    /**
     * ADR-0021 (3.11.4): reusing or completing the plates of an older SKU is offered only for a revision whose older
     * SKU's plate set can still be used, and never for a print method whose plates are made for every run.
     * {@code details.reason}.
     */
    PLATE_CHOICE_NOT_ALLOWED("This plate choice is not available for this design", 409),
    /** ADR-0021 (3.11.3): the plate set is not in a state that allows this. {@code details.status}. */
    PLATE_SET_STATE_INVALID("The plate set does not allow this in its current state", 409),
    /** ADR-0021 (3.11.3): a plate cost negative, not whole or 0 where it must be above 0, or a reason missing. */
    PLATE_SET_INVALID("The plate set details are not valid", 400),
    /** ADR-0021 (3.11.8): no plate set with this id. */
    PLATE_SET_NOT_FOUND("Plate set not found", 404),
    /** Plate price list: the price of one plate missing, not above 0, not whole or too large, or the note too long. */
    PLATE_PRICE_INVALID("The plate price is not valid", 400),
    /** Plate price list: no price with this id, or it was removed meanwhile. */
    PLATE_PRICE_NOT_FOUND("Plate price not found", 404),
    // --- Quote rework 18/12: pricing requests and their costs (THIET-KE-BE §6; owner 20/12: no route) ---
    /** No pricing request by that id, or not one the caller may see. */
    PRICING_REQUEST_NOT_FOUND("Pricing request not found", 404),
    /** A SKU of a pricing request that is not the customer's active SKU any more. {@code details.skus}. */
    SKU_NOT_ACTIVE("This SKU is not an active SKU of the customer", 409),
    /** A move the pricing request's state does not allow (THIET-KE-BE §1.1). {@code details.status}. */
    PRICING_REQUEST_STATE_INVALID("The pricing request does not allow this in its current state", 409),
    /**
     * What a pricing request would be drawn from cannot give one: a design request not open, a merge pending, a design
     * not approved. {@code details.reason}, {@code details.designIds}.
     */
    PRICING_REQUEST_SOURCE_INVALID("A pricing request cannot be drawn from this", 422),
    /**
     * A reorder (or a requote of an order) names no design request, so its quote's project is the one design project
     * its lines' SKUs are in; refused 409 when they are in several projects (details {@code projectIds}), or in none.
     */
    PRICING_REQUEST_PROJECT_UNRESOLVED("The lines of this pricing request are not all of one design project", 409),
    /** A line twice, a SKU not the customer's or not active, cartons below the method's minimum (field errors). */
    PRICING_REQUEST_LINES_INVALID("The pricing request's lines are not valid", 400),
    /** The delivery batches break DeliveryBatchSplit's rules (field errors {@code lines[i].batchCartons}). */
    PRICING_REQUEST_BATCHES_INVALID("The pricing request's delivery batches are not valid", 400),
    /** A line below its SKU's MOQ and no note saying why (owner 18/12/2026; field {@code belowMoqNote}). */
    PRICING_REQUEST_BELOW_MOQ_NOTE_REQUIRED("A line below its minimum order quantity needs a note saying why", 400),
    /** Not a shipping address of the customer, or one missing a recipient, a phone, a street, a ward or a province. */
    PRICING_REQUEST_ADDRESS_INVALID("The pricing request's delivery address is not valid", 400),
    /** A request whose quote was sent, accepted or converted is not revised: withdraw, supplement or requote. */
    PRICING_REQUEST_REVISION_NOT_ALLOWED("This pricing request can no longer be revised", 409),
    /**
     * Owner 22/12: no single ACTIVE warehouse prints every line, and an order is printed in one, so the coordinator
     * cannot confirm the request feasible - they return it to Sales, who split it. {@code details.lines[{lineId, lineNo, sku, methodCode}]}.
     */
    PRICING_REQUEST_NO_WAREHOUSE("No active warehouse prints every line of this pricing request", 409),
    /** A line of the request has no unit cost (field errors). */
    PRICING_COSTS_INCOMPLETE("Every line of the request needs a unit cost", 400),
    /** A quote is drawn, rebased or supplemented only from a costed request. {@code details.status}. */
    PRICING_REQUEST_NOT_COSTED("The pricing request is not costed yet", 409),
    /** A quote edit changing what its pricing request fixed: a SKU, cartons, batches, the address. {@code details.lineId}. */
    QUOTE_LINE_FROM_PRICING_REQUEST("This is fixed by the quote's pricing request", 422),
    /** The quote's pricing request was revised: rebase the quote on the newer revision first. */
    QUOTE_PRICING_REQUEST_SUPERSEDED("The quote's pricing request was revised: rebase the quote first", 409),
    /** A quote is rebased only on a newer revision of its own pricing request. */
    QUOTE_PRICING_REQUEST_NOT_A_REVISION("That pricing request is not a newer revision of the quote's", 409),
    /**
     * ADR-0021 (KE-HOACH 4.3): a quote is drawn up again only from an accepted quote or an order of the same customer,
     * on SKUs still active. {@code details.reason} NOT_ACCEPTED, CANCELLED, OTHER_CUSTOMER or SKU_INACTIVE.
     */
    REQUOTE_SOURCE_INVALID("A new quote cannot be drawn up from this one", 409),
    /** 4B-4 (kltn-docs 14 §4.3): the order has no live sales contract, or no contract by that id. */
    SALES_CONTRACT_NOT_FOUND("No sales contract for this order", 404),
    /** 4B-4 (14 BR-12): one live contract per order. */
    SALES_CONTRACT_EXISTS("This order already has a sales contract in force; cancel it to draw up another", 409),
    /** 4B-4 (14 §4.3 step 11). */
    SALES_CONTRACT_ORDER_NOT_DRAFT("A sales contract is drawn up, edited and sent for a draft order", 409),
    /** 4B-4 (14 BR-23): the delivery schedule counts cartons. */
    SALES_CONTRACT_ORDER_NOT_CARTONS("A sales contract schedules cartons of the customer's own SKUs; this order has lines not ordered in cartons", 409),
    /** 4B-4 (14 §5.2, BR-14): the contract's state machine. */
    SALES_CONTRACT_STATUS_INVALID("The sales contract is not in a status that allows this", 409),
    /** Flow audit 2026-12-03 §6.5: a supplementary quote of the order is open; {@code details.quoteNumber} names it. */
    CONTRACT_SUPPLEMENT_OPEN("A supplementary quote is open for this order: settle it first", 409),
    /** Audit round 2 Q4: a request waiting for a merge is declined (with a reason) or merged, not closed. */
    QUOTE_REQUEST_MERGE_PENDING("This request waits for a merge into a quote: decline or merge it instead", 409),
    /** Audit round 2 Q7: a quote with a merge ask waiting is not sent until Sales merge or decline it. */
    QUOTE_MERGE_ASK_PENDING("A merge ask waits on this quote: merge or decline it before sending or approving its prices", 409),
    /** Audit round 2 Q3: the customer signs while a supplement they cannot see yet is drawn up; Sales are told. */
    CONTRACT_SUPPLEMENT_IN_PREPARATION("The company is preparing a change to this order: signing waits for it", 409),
    /**
     * Owner decision 2026-12-04 (audit Q3): a merge ask of the customer waits on the quote the order came from; the
     * contract is neither sent nor signed until Sales add the goods or decline it. {@code details.count},
     * {@code details.quoteNumber}.
     */
    CONTRACT_MERGE_ASK_PENDING("The customer asked to add goods to this order: add them or decline the ask before the contract is sent or signed", 409),
    /**
     * §6.4: the order changed and the schedule or the plan no longer fits it; {@code details.reasons} lists
     * UNSCHEDULED_LINES and / or PLAN_TOTAL_MISMATCH.
     */
    CONTRACT_CONTENT_STALE("The order changed: update the delivery schedule and the payment plan before sending", 409),
    /**
     * 15 BR-11 (2026-11-26): a contract waiting for accounting to approve the customer's credit is neither edited nor
     * sent; Sales withdraws it first.
     */
    CONTRACT_CREDIT_REVIEW_PENDING("This contract is waiting for accounting to approve the customer's credit; "
            + "withdraw it to change it", 409),
    /** 15 BR-11: there is no credit review waiting on this contract to approve, refuse or withdraw. */
    CONTRACT_CREDIT_REVIEW_NOT_PENDING("This contract is not waiting for accounting to approve the customer's credit",
            409),
    /** 15 BR-11, four eyes: whoever sent a contract for the credit review does not decide it. */
    CONTRACT_CREDIT_REVIEW_SELF("The credit of a contract is decided by someone other than whoever sent it for review",
            403),
    /**
     * QĐ-4, four eyes: the account that drew a contract up or sent it for the terms review does not approve or reject
     * its terms (as {@link #CONTRACT_CREDIT_REVIEW_SELF} for the credit review).
     */
    CONTRACT_TERMS_REVIEW_SELF("The terms of a contract are decided by someone other than whoever drew it up or sent it "
            + "for review", 403),
    /** QĐ-4: a draft that deviates from the standard terms is approved by a Sales Manager before it is sent. */
    CONTRACT_TERMS_REVIEW_REQUIRED("This contract deviates from the standard terms; a Sales Manager approves it before it "
            + "is sent", 409),
    /** QĐ-4: a contract on the standard terms needs no approval of them. */
    CONTRACT_TERMS_REVIEW_NOT_NEEDED("This contract has the standard terms; nobody has to approve them", 409),
    /** QĐ-4: a contract waiting for a Sales Manager to approve its terms is neither edited nor sent; Sales withdraws it. */
    CONTRACT_TERMS_REVIEW_PENDING("This contract is waiting for a Sales Manager to approve its terms; withdraw it to "
            + "change it", 409),
    /** QĐ-4: there is no terms review waiting on this contract to approve, reject or withdraw. */
    CONTRACT_TERMS_REVIEW_NOT_PENDING("This contract is not waiting for a Sales Manager to approve its terms", 409),
    /** E-signing: only a sent contract is signed by the customer. */
    CONTRACT_NOT_SIGNABLE("This contract is not open for the customer to sign", 409),
    /** E-signing: the customer cannot sign past the signing deadline; Sales extends it. */
    CONTRACT_SIGN_DEADLINE_PASSED("The deadline to sign this contract has passed; ask Sales to extend it", 409),
    /** QĐ-2, four eyes: whoever drew a contract up or sent it does not sign it for the company. */
    CONTRACT_SIGNER_IS_AUTHOR("The company's signature is given by someone other than whoever drew up or sent the "
            + "contract", 409),
    /** 4B-4 (14 BR-23): batches, windows and cartons; the field errors name each rule broken. */
    DELIVERY_SCHEDULE_INVALID("The delivery schedule breaks a rule of the contract", 409),
    /** 4B-4 (14 BR-13): installments adding up to the total with tax; the field errors name each rule broken. */
    PAYMENT_PLAN_INVALID("The payment plan breaks a rule of the contract", 409),
    /** 4B-4 (18 BR-05). */
    CUSTOMER_LEGAL_PROFILE_MISSING("The customer's registered address and legal representative are recorded before a contract is drawn up", 409),
    /** 4B-4 (18 §3): the legal profile read before it was recorded. */
    LEGAL_PROFILE_NOT_FOUND("The customer's legal profile is not recorded yet", 404),
    /** 4A-2: no production order with that id (for a warehouse-bound caller: none received at their warehouses). */
    PRODUCTION_ORDER_NOT_FOUND("Production order not found", 404),
    /** 4A-2 (17 §5.3): the production order's status does not allow this. */
    PRODUCTION_ORDER_STATUS_INVALID("The production order is not in a status that allows this", 409),
    /** 4A-2 (17 BR-23): the one who drew a production order up does not approve it. */
    PRODUCTION_ORDER_SELF_APPROVAL("A production order is approved by someone who did not draw it up", 409),
    /** 4A-2 (17 BR-05): production orders come from a confirmed order of a contract with a shipping warehouse. */
    PRODUCTION_ORDER_NOT_ALLOWED("A production order is drawn up for a confirmed order of a contract", 409),
    /** 4A-2 (17 BR-05): the delivery batch lacks nothing - held, or on its way. */
    PRODUCTION_ORDER_NOTHING_SHORT("The delivery batch lacks nothing to produce", 409),
    /**
     * Flow audit L6 (17 §4.3 step 6): production delivers to the order's shipping warehouse, which Sales have not chosen
     * yet - the coordinator waits for Sales, who are told.
     */
    PRODUCTION_ORDER_AWAITING_SHIPPING_WAREHOUSE("Choose the order's shipping warehouse first", 409),
    /** 4A-2: a line makes no more than its delivery batch lacks. */
    PRODUCTION_ORDER_EXCEEDS_SHORTAGE("A line makes more cartons than the delivery batch lacks", 409),
    /** SCRUM-839 (17 §4.13, BR-31): a replacement names posted DAMAGED write-offs of the lot of the one it replaces. */
    PRODUCTION_ORDER_WRITE_OFF_INVALID("Not a posted damaged write-off of a carton of the production order replaced", 409),
    /** SCRUM-839 (17 BR-31): a write-off is made up by one live replacement production order. */
    PRODUCTION_ORDER_WRITE_OFF_MADE_UP("The write-off is already made up by another replacement production order", 409),
    /** SCRUM-839 (17 BR-31): a replacement makes no more cartons of a SKU than were written off. */
    PRODUCTION_ORDER_EXCEEDS_WRITE_OFFS("A replacement production order makes more cartons than were written off", 409),
    /**
     * 4A-5 (kltn-docs 03 BR-01, BR-15): goods are received against a production order IN_PRODUCTION or
     * PARTIALLY_RECEIVED - or SENT / ACCEPTED when no print sample is to be approved first - and nothing else.
     */
    PRODUCTION_ORDER_NOT_RECEIVABLE("Goods cannot be received against this production order now", 409),
    /** 4A-5 (03 BR-02): the cartons on the receipts not cancelled, drafts included, never exceed what the line orders. */
    RECEIPT_EXCEEDS_PRODUCTION_ORDER("More cartons than the production order line orders", 409),
    /** Production handover: the cartons handed over, counted and received never exceed what the line orders. */
    HANDOVER_EXCEEDS_PRODUCTION_ORDER("More cartons handed over than the production order still has to make", 409),
    /** Production handover: the warehouse counts what was handed over at most; more cartons need another handover. */
    RECEIPT_EXCEEDS_HANDOVER("More cartons counted than were handed over; the rest needs another handover", 409),
    /** Production handover: withdrawn only before the warehouse counts a line of it. */
    HANDOVER_COUNTING_STARTED("The warehouse has started counting this receipt, so its handover is not withdrawn", 409),
    /** 4A-5 (03 edge cases): a production order with a draft receipt is neither cancelled nor closed. */
    PRODUCTION_ORDER_HAS_DRAFT_RECEIPTS("A receipt against this production order is still a draft; confirm or cancel it first", 409),
    /** 4A-5 (03 §4.1 step 2): a receipt line counts a line of the receipt's production order. */
    RECEIPT_LINE_NOT_ON_PRODUCTION_ORDER("This line is not a line of the receipt's production order", 409),
    /** 4A-5 (03 BR-12, BR-13): every carton received holds exactly the SKU's standard count. */
    RECEIPT_CARTON_NOT_STANDARD("A carton received holds exactly the standard count of its SKU", 422),
    /**
     * 4A-4 (17 BR-24): with a print sample to approve, mass printing starts when the customer approves it - not when the
     * coordinator records it.
     */
    PRODUCTION_ORDER_SAMPLE_REQUIRED("The customer approves this production order's print sample before mass printing", 409),
    /** 4A-4 (17 BR-24): a production order without a print sample to approve has no sample rounds. */
    PRODUCTION_ORDER_SAMPLE_NOT_REQUIRED("This production order has no print sample to approve", 409),
    /**
     * 4A-4 (17 §4.3 step 9): a new round follows the customer's reprint request of the round before; one round waits
     * for the customer at a time.
     */
    SAMPLE_ROUND_NOT_OPENABLE("A new print sample round follows the customer's request to print it again", 409),
    /** 4A-4 (13 BR-13): no such round - or, for a customer, none of their own production orders'. */
    SAMPLE_ROUND_NOT_FOUND("Print sample round not found", 404),
    /** 4A-4 (13 BR-13): a round takes one answer, on the storefront or through the chat card, and keeps it. */
    SAMPLE_ROUND_ANSWERED("This print sample round has been answered already", 409),
    /** D137 (owner decision 2026-12-03): the SKU named is not one the print sample round shows. */
    SAMPLE_ROUND_LINE_NOT_FOUND("This SKU is not in the print sample round", 404),
    /** D137: a SKU of a print sample round is answered once the round shows a photo or video of it. */
    SAMPLE_ROUND_LINE_NO_MEDIA("This SKU has no photo or video in the print sample round yet", 409),
    /** 4A-2 (17 BR-05): the print files changed since the design was approved. */
    PRINT_FILE_MISMATCH("The print files no longer match the approved design", 409),
    /**
     * kltn-docs 12 BR-10 / 17 BR-23: a file of the approved design - its print file, another file of its bundle or
     * one of the customer's original images - is no longer in the file store. A fact about the design, not an outage
     * ({@code STORAGE_ERROR}): retrying does not bring the file back.
     */
    PRINT_FILE_MISSING("A file of the approved design is missing from file storage", 409),
    /** 4A-3: a production order sent before slips were kept, or not sent yet. */
    PRODUCTION_ORDER_SLIP_NOT_FOUND("The production order has no slip", 404),
    /** 4A-3: the digest the store keeps for the slip is no longer the one recorded when it was sent. */
    PRODUCTION_ORDER_SLIP_MISMATCH("The stored slip no longer matches what was sent", 409),
    /** 4B-7 (17 §4.2 step 2): only a CONFIRMED order of a contract gets a shipping warehouse. */
    ORDER_SHIPPING_WAREHOUSE_NOT_ALLOWED("The shipping warehouse is chosen for a confirmed order of a contract", 409),
    /** 4B-7 (17 BR-22): the shipping warehouse changes only while nothing is held for the order. */
    ORDER_SHIPPING_WAREHOUSE_LOCKED("Stock is held at the order's shipping warehouse; it can no longer change", 409),
    /** 4B-7 (17 BR-22): an order of a contract is released from its shipping warehouse only. */
    ORDER_SHIPPING_WAREHOUSE_MISMATCH("The order ships from another warehouse", 409),
    /** 4B-5: an order confirmed by its contract holds no stock until its shipping warehouse is chosen (4B-7). */
    ORDER_STOCK_NOT_HELD("This order holds no stock yet; its shipping warehouse is chosen and its stock held first", 409),
    /** 4B-8: no delivery batch with that id on the order's signed contract. */
    DELIVERY_BATCH_NOT_FOUND("Delivery batch not found on this order", 404),
    /**
     * 4B-8 (17 BR-29): delivery batches are released one at a time, in schedule order, each once the one before it was
     * handed over; the one named is not the next.
     */
    DELIVERY_BATCH_NOT_NEXT("This is not the order's next delivery batch to release", 409),
    /** 4B-8 (17 BR-29): every delivery batch of the order is released already - there is nothing left to release. */
    DELIVERY_BATCH_ALL_RELEASED("Every delivery batch of this order is released already", 409),
    /** 4B-8 (17 BR-28): a window moves only while no carton of the batch was handed over. */
    DELIVERY_BATCH_WINDOW_LOCKED("Goods of this delivery batch were handed over; its window no longer moves", 409),
    /**
     * 4B-8 (09 BR-18): the vehicle is not handed over at all while an order on it may not let goods leave;
     * {@code details} lists each order, why, and what it still owes.
     */
    LOAD_HANDOVER_BLOCKED("Some orders on this vehicle may not be handed over yet", 409),
    /** WF-05 E2: no e-invoice with that id. */
    EINVOICE_NOT_FOUND("E-invoice not found", 404),
    /** F-13: also the answer for another customer's conversation - a conversation id means something to its customer only. */
    CHAT_CONVERSATION_NOT_FOUND("Conversation not found", 404),
    /**
     * kltn-docs 16 BR-02: the document a conversation was to be about does not exist, or is not the conversation's
     * customer's - one answer for both, so the chat cannot be used to learn which documents exist.
     */
    CHAT_CONTEXT_NOT_FOUND("The document to talk about was not found", 404),
    CHAT_MESSAGE_NOT_FOUND("Message not found", 404),
    /**
     * Chat by deal: the deal a message is to be tagged with, or the thread filtered by, is not one of this
     * conversation's - unknown, another customer's, another project's, or one the customer cannot see yet: one answer
     * for all, so the chat cannot be used to learn which documents exist.
     */
    CHAT_DEAL_NOT_FOUND("The deal was not found in this conversation", 404),
    /** A saved reply that does not exist, is archived, or is another agent's own. */
    CHAT_CANNED_RESPONSE_NOT_FOUND("Saved reply not found", 404),
    /**
     * An internal question that does not exist, or that the caller neither asked, was asked, nor supervises
     * (CHAT-HOP-DONG D4): one answer for both.
     */
    CHAT_INTERNAL_REQUEST_NOT_FOUND("Internal question not found", 404),
    /** WF-05 E2 (kltn-docs 21 §5.1): the e-invoice's status does not allow this - an issued invoice above all, which is never cancelled or changed (TT 91 Điều 10). */
    EINVOICE_INVALID_TRANSITION("The e-invoice's status does not allow this", 409),
    /** WF-05 E2 (21 BR-03): only a draft e-invoice is corrected. */
    EINVOICE_NOT_DRAFT("Only a draft e-invoice can be changed", 409),
    /** WF-05 E2 (21 BR-06; NĐ 254 Phụ lục điểm 4.b): the buyer's name, tax code or address is missing, so the invoice is not issued. */
    EINVOICE_BUYER_PROFILE_INCOMPLETE("The buyer's name, tax code and address are needed before the invoice is issued", 409),
    /**
     * HĐ-8, kltn-docs 21 BR-06 and §4.2 step 4: the buyer has no e-mail to receive the invoice, so it is not issued until
     * Sales records one on the customer and the accountant refreshes the buyer. Apart from the name, tax code and address
     * because it is the business rule, not the law (legal review WF05-E0 L7: not invoice content), and the client tells
     * the two apart.
     */
    /** WF-05 E2 (21 BR-01): the shipment is not delivered, or delivered nothing an invoice can carry. */
    EINVOICE_NOT_INVOICEABLE("This shipment cannot be invoiced: it is not delivered", 409),
    /**
     * WF-05 E2 (NĐ 254 Điều 9 khoản 1; WF05-E0 L6): the delivered shipment has no delivery time, and the invoice is
     * dated by it - never by today. A code of its own because it reaches the accountants as the cause of an
     * {@code EInvoiceDraftFailed}, and it tells them what to correct.
     */
    EINVOICE_DELIVERY_TIME_MISSING("The delivery has no delivery time to date its invoice by; record it first", 409),
    /** WF-05 E2 (TT 91 Điều 4): no invoice series is in use at the provider for the invoice's year. */
    EINVOICE_SERIES_NOT_CONFIGURED("No invoice series is configured for the invoice's year", 409),
    /**
     * HĐ-1: the provider does not list this template code and symbol among the account's templates (SePay:
     * {@code GET /v1/provider-accounts/{id}}, {@code templates}), so every invoice sent under it would be refused.
     */
    EINVOICE_SERIES_NOT_AT_PROVIDER("The e-invoice provider does not offer this template code and symbol on the account", 409),
    /**
     * WF-05 E2, HĐ-2 (NĐ 254 Phụ lục điểm 2; TT 91 Điều 10 khoản 6a): an invoice of the same provider and series dated
     * earlier is at the provider and may already hold the next number; sending this one now could give it the lower
     * number against the dates. A draft or a rejected invoice dated earlier no longer refuses anything. The name is
     * older than the rule and kept: clients match on it.
     */
    EINVOICE_OLDER_DRAFT_PENDING("An invoice of the same series dated earlier is still at the provider; wait for its result, then issue this one", 409),
    /**
     * HĐ-7: a line of the invoice is at 0%, which here only the tax class EXEMPT (not subject to VAT, KCT) produces; an
     * invoice at 0% would declare zero-rated goods instead, and no provider adapter can state KCT yet.
     */
    EINVOICE_TAX_EXEMPT_NOT_SUPPORTED("A line of the invoice is not subject to VAT (tax class EXEMPT), which cannot be issued yet; correct the product's tax class and draw the invoice up again", 409),
    /** WF-05 E2: the e-invoice is not issued, so it has no XML or PDF yet. */
    EINVOICE_NOT_ISSUED("The e-invoice is not issued yet", 409),
    /** WF-05 E2: the e-invoice provider is not configured, or did not answer; nothing is known about the transaction until it is asked again. */
    EINVOICE_PROVIDER_UNAVAILABLE("The e-invoice provider is not available right now; the invoice will be checked again", 503),
    /** WF-05 E3: a real e-invoice provider is put in use only once its account is stored. */
    EINVOICE_PROVIDER_ACCOUNT_INCOMPLETE("The e-invoice provider's account is not stored yet", 409),
    /** WF-05 E3: an invoice at the provider is sent as a new transaction only when the provider no longer remembers the old one and confirms it holds no such invoice. */
    EINVOICE_RESUBMISSION_REFUSED("The e-invoice cannot be sent as a new transaction: the provider may hold it", 409),
    /**
     * HĐ-1: an invoice stuck at the provider is taken back (to REJECTED, reopenable) only when it has waited longer than
     * the provider can still be working on it and the provider, asked now, has no record of it.
     */
    EINVOICE_WITHDRAWAL_REFUSED("The e-invoice cannot be taken back from the provider: it is too recent, or the provider may hold it", 409),
    /**
     * HĐ-1: an invoice whose last attempt was refused on the provider's processing report alone - its look-up never
     * confirmed anything - is sent again under a new transaction only once the provider can no longer be working on
     * the old one and, asked again, does not show it issued or in progress. Sent sooner, both could become invoices.
     */
    /** WF-05 E3+E4: the provider in use writes every invoice as an original, so a correction sent to it would be a second invoice. */
    EINVOICE_PROVIDER_CANNOT_CORRECT("The e-invoice provider in use cannot issue adjustments or replacements yet; the correction is kept as a draft", 409),
    /**
     * HĐ-5: an adjustment or replacement goes through the provider that issued the invoice it corrects - only it knows
     * that invoice - and that provider is no longer usable here (no implementation, no account, or no series in use for
     * the year).
     */
    EINVOICE_ORIGINAL_PROVIDER_UNAVAILABLE("The provider that issued the original e-invoice is not usable any more; the correction is not sent to another provider", 409),
    /** WF-05 E4 (TT 91 Điều 10): only an issued invoice still in force is adjusted, replaced or notified as drawn up wrongly. */
    EINVOICE_NOT_IN_FORCE("Only an issued e-invoice that is still in force can be corrected", 409),
    /**
     * WF-05 E4 (TT 91 Điều 10 khoản 6 điểm a): an invoice already adjusted is adjusted again, one replaced is replaced
     * again. Q-9: an error on a replacement is corrected by a new replacement, never an adjustment.
     */
    EINVOICE_CORRECTION_FORM_FIXED("This e-invoice is already being corrected in the other form; the form first used is kept - an error on a replacement is corrected by a new replacement", 409),
    /** WF-05 E4: the correction asked for is not one the law gives for this invoice (an adjustment of an adjustment, a return that adds, an agreement where none is asked). */
    EINVOICE_CORRECTION_NOT_APPLICABLE("This correction does not apply to this e-invoice", 409),
    /** WF-05 E4 (TT 91 Điều 10 khoản 1 điểm b): the correction of an error is not sent without the written agreement with the buyer. */
    EINVOICE_AGREEMENT_REQUIRED("The written agreement with the buyer - its file, number and date - is needed before the correction is issued", 409),
    /** WF-05 E4: adjustments may not reduce an invoice below nothing. */
    EINVOICE_ADJUSTMENT_EXCEEDS_INVOICE("The adjustment would reduce the e-invoice by more than it holds", 409),
    /** WF-05 E4: no such 04/SS-HĐĐT notice on this invoice. */
    EINVOICE_ERROR_NOTICE_NOT_FOUND("Notice of an e-invoice drawn up wrongly not found", 404),
    /** WF-05 E4: a notice of this invoice is still on its way, or the notice asked about is already answered. */
    EINVOICE_ERROR_NOTICE_NOT_SENDABLE("This notice cannot be recorded or sent now: another one of the invoice is still open, or it is already answered", 409),
    /**
     * HĐ-6: the provider that issued the invoice has no call for a 04/SS-HĐĐT notice (SePay's API has none; Viettel's
     * adapter sends none), so the notice is filed on the provider's or the tax authority's portal by hand, and nothing
     * here records it as sent.
     */
    EINVOICE_ERROR_NOTICE_NOT_SUPPORTED("The e-invoice provider cannot send a notice of an invoice drawn up wrongly; file form 04/SS-HDDT on the provider's or the tax authority's portal", 409),
    /**
     * 4B-4, WF-05 E2, BE3-A: stockflow.seller.* is blank in this deployment; no quote PDF, contract or invoice names a
     * seller.
     */
    SELLER_PROFILE_UNAVAILABLE("The seller's company details are not configured; quotes, contracts and invoices cannot be drawn up", 503),
    /**
     * 4B-2 (kltn-docs 14 BR-04, 13 BR-02): a quote line or an order line placed from one names one
     * of the customer's own SKUs - not a stock variant or a blank. Another customer's SKU answers VARIANT_NOT_FOUND.
     */
    CUSTOMER_SKU_REQUIRED("Only the customer's own SKUs are quoted and priced for them", 409),
    /** 4B-2 (kltn-docs 01 BR-03, BR-11): a SKU is sold in cartons, and this one has no single carton unit. */
    CARTON_SPEC_MISSING("This SKU has no carton specification; it is sold in cartons", 409),
    /**
     * A legacy print line - a blank with a design snapshot, placed before lines named the customer's own SKU (4B-2) -
     * names the blank its design is printed on, whose printed goods were never received into stock: releasing would
     * allocate, pick and ship plain blanks. A line of the customer's own SKU is not refused: its goods arrive printed,
     * received against a production order, as stock (4A-6, team plan QD-16).
     */
    ORDER_PRINT_GOODS_NOT_RECEIVED("This order has printed goods that are not in stock yet; it is released once they "
            + "are printed and received", 409),
    /** SCRUM-460: once released, a customer asks and Sales decides. */
    ORDER_NOT_CANCELLABLE("This order can no longer be cancelled; raise a return instead", 409),
    /** Audit of #109 (decision 2026-10-17): before printing a cancellation is refunded in full - nothing is kept. */
    CANCELLATION_FEE_BEFORE_PRINTING("Printing has not started: the order is refunded in full, no fee is kept", 409),
    /** Work for an order that has been cancelled (printing started, a package completed) is refused. */
    ORDER_CANCELLED("This order is cancelled", 409),
    /** Decision 2026-10-17: once printing started, only staff cancel an order (fee, blanks, printed goods). */
    CANCELLATION_NEEDS_STAFF("Printing has started: staff decide this order's cancellation", 409),
    ORDER_CANCELLATION_REQUEST_PENDING("A cancellation request for this order is already waiting for a decision", 409),
    ORDER_CANCELLATION_REQUEST_NOT_PENDING("This cancellation request has already been decided", 409),
    // ---- returns (SCRUM-243 / SCRUM-260, 03 §12): each names the rule that refused, so the portal can say what to do
    /** BR-RMA-001: only goods the customer received can come back. */
    RETURN_ORDER_NOT_DELIVERED("This order has not been delivered yet; nothing can be returned", 409),
    /** The order's returns were already settled with money, or it is closed: a new claim needs Sales. */
    RETURN_ORDER_NOT_RETURNABLE("This order no longer takes a return", 409),
    /** BR-RMA-001, OQ-07: the return window after delivery has passed. */
    RETURN_WINDOW_CLOSED("The return window for this order has closed", 409),
    /** More units than were delivered, less what the line's other returns claim. */
    RETURN_QUANTITY_EXCEEDED("More units than can still be returned from this order line", 409),
    /** Decision 2026-12-05: the portal returns a line ordered in cartons in whole cartons; a loose rest needs Sales. */
    RETURN_QUANTITY_NOT_WHOLE_CARTONS("This order line is returned in whole cartons", 422),
    /** One open return per order line: the open one is decided first. */
    RETURN_LINE_ALREADY_OPEN("This order line already has an open return", 409),
    /**
     * WF-05 TH-1: a return is against one delivered shipment; the order was delivered in several, and none was named.
     */
    RETURN_SHIPMENT_REQUIRED("Name the delivery the returned goods came on", 422),
    /** WF-05 TH-1 (Luật Thương mại Điều 44): only goods of a shipment the customer received come back. */
    RETURN_SHIPMENT_NOT_DELIVERED("This shipment has not been delivered; its goods cannot be returned", 409),
    /** BR-RMA-002: goods printed to the customer's design come back only when defective. */
    RETURN_CUSTOM_ITEM_NOT_DEFECTIVE("Custom-printed goods are returned only when defective", 409),
    /** SCRUM-243 (B2B plan 2026-10-06): returns are taken for defects and delivery faults, not a change of mind. */
    RETURN_REASON_NOT_ACCEPTED("Returns are accepted for defects and delivery faults only", 409),
    /** 03 §12: the return's status has no such step. */
    RETURN_INVALID_TRANSITION("This return cannot do that in its current status", 409),
    /**
     * WF-05 TH-3: a parcel of the return's goods is already in the warehouse, so the return is not withdrawn - that
     * would leave those goods in quarantine with nothing refunded. Sales mark the goods complete instead.
     */
    RETURN_GOODS_PARTLY_RECEIVED("Some goods of this return are already back; it can no longer be withdrawn - mark "
            + "its goods complete instead", 409),
    /** A defect is approved on evidence: at least one photo of the problem. */
    RETURN_EVIDENCE_REQUIRED("Add at least one photo of the problem before the return is approved", 409),
    RETURN_EVIDENCE_LIMIT_REACHED("This return has as many photos as it may hold", 409),
    /** Kltn-docs 17 BR-18 (team plan 4D-3): the goods of an approved return always come back on a return receipt. */
    RETURN_GOODS_REQUIRED("The goods of this return must be sent back before it is refunded", 409),
    /**
     * Four eyes on anything of value (BR-PAY-003 without approver limits): a claim Sales opened, and a refund - each
     * approved by someone else than who opened or proposed it.
     */
    RETURN_SELF_APPROVAL("A return cannot be approved by the person who opened or proposed it", 409),
    /** BR-CUS-003: a customer who is not ACTIVE opens no return themselves. */
    RETURN_CUSTOMER_NOT_ACTIVE("The customer account is not active", 409),
    /**
     * Team plan 4D-3 (kltn-docs 15 §4.5): a return is refunded against the order's installments. An order with none had
     * nothing paid in the system and is refunded at 0 (WF-05 TH-2); this answers only a refund worth something that
     * finds no installment to settle against - a defect, never the normal answer.
     */
    RETURN_REFUND_NO_INSTALLMENTS("This order is not paid through a contract's installments; refund it outside the "
            + "system", 409),
    /** SCRUM-427: credit approval or refusal on an order that is not waiting for one. */
    ORDER_NOT_ON_CREDIT_HOLD("This order is not waiting for a credit decision", 409),
    /** G3-2 (SCRUM-246/247): the order's lifecycle has no edge from its status to the one asked for. */
    ORDER_INVALID_TRANSITION("This order cannot move to that status now", 409),
    /** G3-2: resolving a hold on an order that is not on hold. */
    ORDER_NOT_ON_HOLD("This order is not on hold", 409),
    /** G3-2: a credit hold is decided through credit approval, not resolved like the others. */
    ORDER_CREDIT_HOLD_USE_APPROVAL("A credit hold is decided through credit approval", 409),
    /** WF-05 GH-2: the order's completion is paused already; release that hold first. */
    ORDER_COMPLETION_ALREADY_HELD("This order's completion is already paused", 409),
    /** WF-05 GH-2: releasing a completion hold on an order whose completion is not paused. */
    ORDER_COMPLETION_NOT_HELD("This order's completion is not paused", 409),
    /** WF-05 GH-2: an order completed, closed, cancelled or refunded has no completion left to pause. */
    ORDER_COMPLETION_HOLD_NOT_APPLICABLE("This order can no longer be completed, so there is nothing to pause", 409),
    /**
     * WF-05 fix plan, section 2: a hold for a failed delivery is lifted by deciding its delivery failure case - deliver
     * again, or cancel what was not delivered - not resolved with a note.
     */
    ORDER_DELIVERY_FAILURE_USE_DECISION("This order is held for a failed delivery; decide to deliver again or to "
            + "cancel what was not delivered", 409),
    /** WF-05 fix plan, section 2: no delivery failure case of that id on that order. */
    DELIVERY_FAILURE_CASE_NOT_FOUND("Delivery failure case not found", 404),
    /** WF-05 fix plan, section 2: the case is not where that step starts from (decided already, not released, ...). */
    DELIVERY_FAILURE_INVALID_TRANSITION("This delivery failure case cannot take that step now", 409),
    /**
     * WF-05 review N1: cancelling what a failed delivery left undelivered on an order that still owes units but is
     * neither held for the failed delivery nor partly fulfilled - on hold for another reason, or packed. Closing it
     * there would cancel the case and leave its units owed with nothing to deliver them; resolve the hold, or let what
     * is packed leave, first.
     */
    DELIVERY_FAILURE_REST_NOT_CLOSABLE("What this order has not delivered cannot be closed now: resolve its other "
            + "hold first, or wait until what is packed has left", 409),
    /**
     * WF-05 redelivery spec G1: a shipment of the order was reported back for a reason Sales decide and its return
     * receipt is not confirmed yet. Its goods will wait for that decision, so the next batch is not released meanwhile;
     * after the receipt the order's DELIVERY_FAILED hold refuses the release instead.
     */
    DELIVERY_FAILURE_DECISION_PENDING("Goods of this order are on their way back and wait for their receipt and "
            + "Sales' decision; the next batch is not released meanwhile", 409),
    /**
     * WF-05 redelivery spec R2b: delivering again with the next batch needs a batch of the order after the returned
     * one that is not released yet; an order without a schedule, or whose last batch came back, has only a trip of
     * its own (D58 (3)).
     */
    DELIVERY_FAILURE_NO_NEXT_BATCH("This order has no later delivery batch left to release; the returned goods are "
            + "delivered again on a trip of their own", 409),
    /**
     * WF-05 redelivery spec A9: goods delivered again on a trip of their own are released and not handed over yet; the
     * next batch waits for that handover, so the two are not loaded together and the fee for a separate trip stays true.
     */
    /**
     * P7a/P7c (17 BR-42, §5.5): the "Giao thất bại - chờ xử lý" flag stands until every failure case of the batch is
     * closed - redelivered (the new shipment's result) or terminated - so a redelivery released holds the next batch
     * until its result, not only its handover (the batch it rides with is released with it).
     */
    DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT("Goods of this order are being delivered again and their delivery result is "
            + "not known; the next batch is released once the delivery failure case closes", 409),
    /**
     * WF-05 redelivery spec A6 (owner-confirmed 2026-12-01): a redelivery fee above 0 is charged only under the
     * contract's failed-delivery clause; a contract sent before the clause existed takes a fee of 0 (anything more is
     * an appendix signed outside the system).
     */
    DELIVERY_FAILURE_FEE_NOT_IN_CONTRACT("This order's contract has no failed-delivery clause; its redelivery fee "
            + "is 0", 409),
    /**
     * Owner decision 18/12/2026: the Accountant enters a redelivery fee only on a redelivery for the customer's fault
     * under the failed-delivery clause - a seller's fault, a hold or a termination expects none.
     */
    DELIVERY_FAILURE_FEE_NOT_EXPECTED("This decision expects no redelivery fee", 409),
    /** Owner decision 18/12/2026: a redelivery fee is entered once (0 included); it never changes afterwards. */
    DELIVERY_FAILURE_FEE_ALREADY_ENTERED("The redelivery fee of this decision was entered already", 409),
    /**
     * WF-05 redelivery round 6 m6-2: a contract numbers its fee items 21 to 40 (after its plan's 20 rows), shared by
     * cancellation, address-change and redelivery fees; a redelivery fee charged again after it was dropped takes a
     * new number each time. Past the last one nothing more can be charged on the contract: the action that would charge
     * it is refused as a business conflict, never a server fault, and the fee is settled outside the system.
     */
    CONTRACT_FEE_ITEMS_EXHAUSTED("This contract has no room for another fee item", 409),
    /**
     * WF-05 redelivery spec PR 2 on PR 1's report-time case: a case opens at the carrier's report, but goods are
     * delivered again - and priced for it - only once they are back: the return receipt shows what came back and in
     * what state, and the redelivery is released from stock. Termination needs no receipt.
     */
    /**
     * P7a (17 §4.15 step 64, GT-3, GT-6, GT-7): the direction Sales chose is not open to the fault they found, the state
     * of the goods or the batches left; {@code details.allowed} names what is.
     */
    DELIVERY_FAILURE_DECISION_NOT_ALLOWED("This decision is not open to this delivery failure case now", 409),
    /** P7a (GT-7, 17 §4.15 step 66): a termination by notice before the customer's answer period ended. */
    DELIVERY_FAILURE_NOTICE_TOO_EARLY("The customer's answer period has not ended; terminate by notice after it, or "
            + "as agreed with the customer", 409),
    /** P7a: a decision is withdrawn only before the warehouse released it. */
    DELIVERY_FAILURE_ALREADY_RELEASED("This decision was released to the warehouse already and is no longer withdrawn",
            409),
    /** P7b (17 §5.8): the shortfall card is not in a state, or offers no direction, for this. */
    SHORTFALL_CARD_NOT_ACTIONABLE("This shortfall card cannot be carried out now, or that direction is not open", 409),
    /**
     * P7b, GT-43: a correction would give back cartons whose shortfall was already reduced off the order or made up;
     * both are final, so the correction is refused.
     */
    SHORTFALL_REDUCTION_IN_PLACE("Cartons of this shortfall were reduced off the order or made up; that is final, so "
            + "the delivery is not corrected this way", 409),
    /** P8 (15 §4.5, BR-36): no such sum payable to the customer on this order. */
    CUSTOMER_PAYABLE_NOT_FOUND("No such sum payable to the customer on this order", 404),
    /** P8 (TT-11, TT-19): the sum was kept as a credit, its reduction reversed, or nothing of the order is to refund. */
    CUSTOMER_PAYABLE_CHOICE_NOT_ALLOWED("The customer's choice cannot be recorded on this sum now", 409),
    /** P8 (15 §5.6): no such customer credit (or another customer's). */
    CUSTOMER_CREDIT_NOT_FOUND("No such customer credit", 404),
    /** P8 (15 §5.6): the credit is used up or was turned back into a refund. */
    CUSTOMER_CREDIT_NOT_OPEN("This customer credit is not open", 409),
    /** P8 (15 §4.2 step 6c, BR-36): an offset receipt never pays an installment of the credit's own order. */
    OFFSET_RECEIPT_SELF("A credit is not offset against an installment of the order it came from", 409),
    /** P8 (15 §4.2 step 6c): more than is left of the credit. */
    OFFSET_RECEIPT_EXCEEDS_CREDIT("The amount is more than is left of the credit", 409),
    /**
     * P7c (17 §4.16 step 74): the make-up delivery of a shortfall card was released and is not handed over yet; nothing
     * more of the order is released until it is (as goods delivered again, DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT).
     */
    /**
     * Owner decision 12/12/2026: the make-up delivery of a shortfall card was handed over and its result is not known;
     * the rest of the order is closed (or the failed delivery terminated) once it is.
     */
    SHORTFALL_MAKE_UP_ON_ITS_WAY("A make-up delivery of this order is on its way; the rest of the order is closed once "
            + "its delivery result is known", 409),
    SHORTFALL_MAKE_UP_IN_FLIGHT("A make-up delivery of this order is released and not handed over yet; nothing more of "
            + "the order is released until it is", 409),
    DELIVERY_FAILURE_GOODS_NOT_RECEIVED("The goods of this delivery failure case are still on their way back; they are "
            + "delivered again once their return receipt is confirmed", 409),
    /**
     * WF-05 redelivery review M1 / m3 (owner decision 2): goods delivered again on a trip of their own never share a
     * vehicle with a batch - they are released once the batch on its way out is handed over in full.
     */
    DELIVERY_FAILURE_BATCH_IN_FLIGHT("A delivery batch of this order is on its way out; goods delivered again on a trip "
            + "of their own are released once it is handed over", 409),
    /**
     * WF-05 redelivery review M4 / round 2 N2 (owner decision 4, 17 §4.15 step 64 "phải lên cùng một xe", read as "no
     * extra trip"): goods delivered again with the next batch leave in that batch's load plan, on a vehicle carrying it.
     */
    DELIVERY_FAILURE_REDELIVERY_NOT_TOGETHER("Goods delivered again with the next batch leave on a vehicle carrying "
            + "that batch", 409),
    /** G4-Q5: an order with shipments records its delivery outcome per shipment, not for the whole order. */
    ORDER_DELIVERY_VIA_SHIPMENT("This order's delivery is recorded per shipment", 409),
    /** G3-Q4: money due before the goods leave has not all arrived; the handover waits for it. */
    ORDER_BALANCE_NOT_PAID("This order must be paid before its goods leave", 409),
    /** G3-2 (split shipments): no shipment by that id was handed over for this order. */
    ORDER_SHIPMENT_NOT_FOUND("This order has no such shipment", 404),
    /** G3-2: the same shipment handed over again with other goods. */
    ORDER_SHIPMENT_CONFLICT("This shipment was already handed over with other goods", 409),
    /** G3-2: more units would leave than the order line has left to ship. */
    ORDER_SHIPMENT_QUANTITY_EXCEEDED("More than this order line has left to ship", 409),
    /** G3-2: a shipment outcome its status does not allow (kltn-docs 09 §5). */
    ORDER_SHIPMENT_INVALID_TRANSITION("This shipment cannot move to that status now", 409),
    /** 4B-6: no installment with that id (for a customer: none of theirs). */
    INSTALLMENT_NOT_FOUND("Installment not found", 404),
    /** 4B-6, 15 BR-05: a paid or cancelled installment takes no more money. */
    INSTALLMENT_NOT_PAYABLE("This installment is paid or cancelled; it takes no more money", 409),
    /**
     * The assistant's payment reminder (work features 2.2): an installment with no due day yet, or due beyond the
     * collections list's week, owes nothing to chase - a letter would ask the customer for money not owed yet.
     */
    INSTALLMENT_NOT_DUE_SOON("This installment is not due within the week; there is nothing to remind the customer "
            + "of yet", 409),
    /** 4B-6, 15 BR-05: a receipt pays installments of its own customer only. */
    INSTALLMENT_CUSTOMER_MISMATCH("This installment belongs to another customer", 409),
    /**
     * WF-05 fix plan, section 8: OVERDUE is no longer a status any installment is in - overdue is the flag
     * {@code overdue=true}. A filter on the old status would answer an empty list, which reads as "nothing overdue".
     */
    INSTALLMENT_OVERDUE_IS_A_FLAG("Overdue is not an installment status; filter with overdue=true", 400),
    /** 4B-6: no payment receipt with that id. */
    PAYMENT_RECEIPT_NOT_FOUND("Payment receipt not found", 404),
    /** 4B-6, 15 BR-03: one bank statement line, one live receipt. */
    PAYMENT_RECEIPT_REFERENCE_IN_USE("This bank statement line is already recorded", 409),
    /** 4B-6, 15 BR-05: a line pays no more than its installment still owes; nothing is left over. */
    PAYMENT_RECEIPT_EXCEEDS_OUTSTANDING("A line pays more than its installment still owes", 409),
    /** 4B-6, 15 BR-04: a receipt is voided once. */
    PAYMENT_RECEIPT_ALREADY_VOIDED("This payment receipt is already voided", 409),
    /** 4B-6, 15 §4.4 step 13: the order is cancelled, completed, closed, being returned or refunded. */
    PAYMENT_RECEIPT_VOID_NOT_ALLOWED("This payment receipt can no longer be voided", 409),
    /** 4B-6, 15 BR-13: the void leaves a confirmed order short of its installment on signing; the accountant agrees to hold it. */
    PAYMENT_RECEIPT_VOID_NEEDS_HOLD("Voiding this receipt leaves a confirmed order unpaid: confirm putting it on hold",
            409),
    /** Credit plan 2026-11-26 part C: no transfer the bank feed reported with that id. */
    BANK_TRANSACTION_NOT_FOUND("Bank transfer not found", 404),
    /** Part C: only a transfer waiting for review is assigned or ignored; it was applied or ignored already. */
    BANK_TRANSACTION_NOT_OPEN("This bank transfer was already dealt with", 409),
    /**
     * A deliver-before-payment grant (owner decision 2026-12-05) cannot be given or revoked now: the batch already has a
     * live grant, has none to revoke, is held back by more than its own installments before delivery, has left, or its
     * order has ended.
     */
    HANDOVER_GRANT_CONFLICT("The batch cannot be granted or revoked in its current state", 409),
    /** Part C, 15 BR-05: the installments a transfer is assigned to are paid no more than the transfer brought. */
    BANK_TRANSACTION_OVER_ASSIGNED("The installments are assigned more than this transfer brought", 409),
    /**
     * Bank ledger (owner decision 2026-12-05): money going out is matched to refunds by the system, never assigned to
     * installments.
     */
    BANK_TRANSACTION_OUTGOING("Money going out is not assigned to installments", 409),
    /** Bank ledger: no company account is configured, so there is no account to hold an opening balance for. */
    BANK_LEDGER_ACCOUNT_NOT_CONFIGURED("The company bank account is not configured", 409),
    /** 4B-9, 15 BR-14: a refund recorded is never more than what the order still has to refund. */
    REFUND_EXCEEDS_REFUNDABLE("This refund is more than the order still has to refund", 409),
    /** 4B-9: no refund record with that id. */
    REFUND_RECORD_NOT_FOUND("Refund record not found", 404),
    /** 4B-9, 15 §4.5 step 16: a refund record is voided once. */
    REFUND_RECORD_ALREADY_VOIDED("This refund record is already voided", 409),
    /** 4B-9: one outgoing bank statement line, one live refund record. */
    REFUND_REFERENCE_IN_USE("This bank statement line is already recorded as a refund", 409),
    /** QĐ-A (2026-11-26): no credit request with that id (for a customer: none of theirs). */
    CREDIT_REQUEST_NOT_FOUND("Credit request not found", 404),
    /** QĐ-A: one credit request is open per customer at a time. */
    CREDIT_REQUEST_ALREADY_OPEN("This customer already has an open credit request", 409),
    /** QĐ-A: the step does not fit the request's status (an opinion once given, a decision on one not waiting). */
    CREDIT_REQUEST_INVALID_TRANSITION("This credit request cannot do that in its status", 409),
    /** QĐ-A, 18 BR-02: whoever decides neither filed the request nor gave Sales' opinion on it. */
    CREDIT_REQUEST_SELF_DECISION("A credit request is decided by someone other than whoever filed it or gave Sales' "
            + "opinion", 409),
    /** QĐ-A, plan §5 question 3: the limit granted is at most the one asked; a higher one is a new request. */
    CREDIT_REQUEST_ABOVE_REQUESTED("The limit granted cannot be above the limit asked", 409),
    /** QĐ-A: a credit request is withdrawn by whoever filed it. */
    CREDIT_REQUEST_NOT_FILER("Only whoever filed this credit request may withdraw it", 403),
    /** PACK-PARTIAL (lead's decision 2026-10-21): the order does not allow a partial shipment; Sales decides. */
    ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED("This order does not allow partial shipments", 409),
    /** PACK-PARTIAL: whether the order may ship in parts can no longer change once everything left or it is closed. */
    ORDER_PARTIAL_SHIPMENT_LOCKED("Partial shipment can no longer be changed on this order", 409),
    /**
     * kltn-docs 17 §4.7 step 24, BR-16; 08 BR-04: the delivery address no longer changes - a carton of the order is
     * labelled, or the order is in a status where only something else changes (a contract sent, packed and later).
     */
    ORDER_ADDRESS_LOCKED("The delivery address of this order can no longer change", 409),
    /**
     * HOP-DONG-API-2 AC (QUYET-DINH C3): once the contract is signed, the delivery address changes only with the
     * customer's consent on record - one file or one of the customer's chat messages, never both, never none.
     */
    ORDER_ADDRESS_CHANGE_EVIDENCE_REQUIRED("After signing, the delivery address changes with the customer's consent: "
            + "attach exactly one file or one chat message", 400),
    /**
     * AC: a signed contract priced its shipping; a new address states the surcharge agreed with the customer, before
     * VAT, 0 when there is none, so nobody forgets to ask or charges by accident.
     */
    /**
     * Owner decision 18/12/2026: the Accountant enters an address-change surcharge only on a change made after signing;
     * a change of a DRAFT order has none.
     */
    ORDER_ADDRESS_CHANGE_SURCHARGE_NOT_EXPECTED("This address change has no surcharge to enter", 409),
    /** Owner decision 18/12/2026: an address-change surcharge is entered once (0 included). */
    ORDER_ADDRESS_CHANGE_SURCHARGE_ALREADY_ENTERED("The surcharge of this address change was entered already", 409),
    /**
     * Decision of 19/12/2026: the Accountant enters no redelivery fee and no address-change surcharge on a cancelled
     * order; such entries leave the two pending lists.
     */
    ORDER_FEE_ENTRY_ORDER_CANCELLED("The order is cancelled: no fee is entered on it", 409),
    /** SCRUM-466: a task is picked in one warehouse; the order's stock is held in more than one, or elsewhere. */
    FULFILLMENT_HOLDS_OUTSIDE_WAREHOUSE("Stock held for this order is in another warehouse", 409),
    /** SCRUM-267 (docs 07 step 6): the bin scanned is not the one this pick line takes its goods from. */
    PICK_LOCATION_MISMATCH("The scanned location is not this line's", 409),
    /**
     * Kltn-docs 07 BR-10 (team plan 4C-4): the code scanned is not this line's carton LPN - a SKU, a barcode or another
     * carton is refused, to pick a line or to put it back. No quantity is scanned any more (BR-04), so the former
     * PICK_QUANTITY_EXCEEDS_ALLOCATION and PICK_QUANTITY_SHORT are gone.
     */
    PICK_ITEM_MISMATCH("The scanned code is not this line's carton LPN", 409),
    /**
     * Team plan 4C-4 (kltn-docs 07 BR-04, BR-10): the stock held for a pick line is in no carton, so no LPN could
     * confirm it. A guard: allocation takes whole cartons only, so nothing should reach it.
     */
    PICK_HOLD_NOT_IN_CARTON("The stock held for this line is in no carton; reallocate it to whole cartons", 409),
    PICK_LINE_NOT_OPEN("This line is no longer open", 409),
    /** A cycle count already completed or cancelled. */
    CYCLE_COUNT_NOT_OPEN("This cycle count is no longer open", 409),
    /** A planned count whose scope resolves to no stock slot. */
    CYCLE_COUNT_EMPTY_SCOPE("The count scope matches no stock", 422),
    /** A planned count above stockflow.inventory.cycle-count-max-lines. */
    CYCLE_COUNT_TOO_LARGE("The count scope is too large - narrow it", 422),
    /** A counter who is not the assignee and may not decide. */
    CYCLE_COUNT_NOT_ASSIGNEE("This count is assigned to someone else", 403),
    /**
     * A line already counted by someone else on a count assigned to a third person: the figure is the counter's to
     * correct. Whoever may decide could otherwise replace it and then approve the variance it raises.
     */
    CYCLE_COUNT_LINE_COUNTED_BY_OTHER("This line was counted by someone else; only the assignee may count it again", 403),
    /** Submitting a count that still has uncounted lines. */
    CYCLE_COUNT_LINE_NOT_COUNTED("Some lines are not counted yet", 409),
    /**
     * A line stated found with an LPN that is not its carton's (kltn-docs 20 §4.2 b4): found means the line's own carton
     * was scanned, as a pick line is confirmed only by its own LPN (07 BR-10).
     */
    CYCLE_COUNT_LPN_MISMATCH("The scanned carton is not this line's carton", 409),
    /** A slot already held by an open count. */
    CYCLE_COUNT_SLOT_BUSY("This stock slot is already on an open count", 409),
    /** A manual move out of or into a slot a cycle count holds (SCRUM-146). */
    STOCK_SLOT_UNDER_COUNT("This stock slot is under a cycle count; stock cannot be moved out of or into it", 409),
    /** A surplus where the slot has no layer to receive it. */
    CYCLE_COUNT_UNKNOWN_LAYER("The surplus cannot be placed on any receipt layer", 422),
    /** A shortage larger than what the slot holds now. */
    CYCLE_COUNT_STALE("Stock changed since it was counted - recount the line", 409),
    /** A COUNT_VARIANCE adjustment withdrawn by its requester: a count's variance is approved or rejected. */
    COUNT_VARIANCE_NOT_WITHDRAWABLE("A count variance is approved or rejected, not withdrawn", 409),
    /** A carton counted at a location it is not in. */
    STOCK_PACKAGE_WRONG_LOCATION("The carton is not at this location", 422),
    /** A carton counted above its received quantity. */
    STOCK_PACKAGE_OVERFILLED("A carton cannot hold more than it was received with", 422),
    /**
     * Kltn-docs 11 BR-05: a carton held or allocated for an order is not moved by hand; its picker would find it gone.
     * Nor written off by hand (20 §4.3, team plan 4C-3): the order's hold is released or reallocated first.
     */
    STOCK_PACKAGE_HELD("The carton is held for an order and cannot be moved or written off by hand", 409),
    /** Team plan 4C-2 (07 BR-03, 11 BR-04): stock leaves a carton whole; nothing takes part of one. */
    STOCK_PACKAGE_TAKEN_WHOLE("A carton is taken whole; part of it cannot be taken", 409),
    /**
     * Team plan 4C-2, review M-5 (kltn-docs 20 BR-14): stock is kept in whole cartons, so units are never added to a row
     * in no carton. A carton found is restocked through a count (by its LPN), never as loose units.
     */
    STOCK_NOT_IN_CARTON("Stock is kept in whole cartons; adjust a carton by its LPN", 422),
    /**
     * Review P-2 (kltn-docs 20 BR-04): a carton is adjusted by hand for DAMAGED, LOST, FOUND, DATA_CORRECTION or OTHER;
     * SCRAP and SAMPLE wrote down loose units. tg_stock_adjustment_whole_carton states it in the table.
     */
    STOCK_ADJUSTMENT_REASON_NOT_FOR_CARTON("A carton is adjusted for DAMAGED, LOST, FOUND, DATA_CORRECTION or OTHER", 422),
    /** Team plan 4D-1 (kltn-docs 20 §4.8): the carton is quarantined already. */
    STOCK_PACKAGE_QUARANTINED("The carton is already in quarantine", 409),
    /** Team plan 4D-1 (kltn-docs 05 BR-01, BR-14): only a quarantined carton is released to a putaway task. */
    STOCK_PACKAGE_NOT_QUARANTINED("The carton is not in quarantine", 409),
    /**
     * Team plan 4D-1 (kltn-docs 20 §4.8 step 3): a carton is released or written off, not both - one has an open
     * putaway task, or a write-off of it awaits approval, or it is not yet given the putaway task of its receipt.
     */
    STOCK_PACKAGE_DECISION_PENDING("A decision about this carton is already under way", 409),
    /** Team plan 4D-2 (kltn-docs 09 BR-06): a return receipt is opened for a shipment the carrier brought back. */
    SHIPMENT_NOT_RETURNED("The shipment has not come back to the warehouse", 409),
    /** Team plan 4D-2 (kltn-docs 17 §4.10): a return receipt is opened for a return request approved and awaiting its goods. */
    RETURN_NOT_AWAITING_GOODS("This return request is not waiting for its goods", 409),
    /** Team plan 4D-2: goods come back once - one return receipt not cancelled per shipment and per return request. */
    RETURN_RECEIPT_ALREADY_OPEN("A return receipt for these goods already exists", 409),
    /** Team plan 4D-2 (kltn-docs 03 BR-14): a return receipt takes only cartons of its shipment or order. */
    RETURN_CARTON_NOT_OF_SOURCE("This carton did not leave on the shipment or order the receipt is for", 409),
    /** Team plan 4D-2 (kltn-docs 03 §4.2 step 10): a carton still in the warehouse has not come back. */
    RETURN_CARTON_IN_WAREHOUSE("This carton is in the warehouse; it has not come back", 409),
    /**
     * WF-05 redelivery (team decision 2026-12-02): a carrier's return for a reason Sales decide goes back to the dispatch
     * area each carton left from; when nothing recorded that area, or it can no longer take stock, the carton is refused
     * rather than put into quarantine or any other area.
     */
    RETURN_DISPATCH_ORIGIN_UNKNOWN("The dispatch area this carton left from is not known or cannot take it back", 409),
    /**
     * WF-05 TH-4 (kltn-docs 20 BR-14): a carton that came back opened - fewer units in it than its label - is not whole,
     * so it never goes back on sale; it is only written off.
     */
    RETURN_CARTON_OPENED("This carton came back opened; it can only be written off, not released", 409),
    /**
     * WF-05 (17 §4.15, 20 §4.4): a carton released while working one return receipt's cartons did not come back into
     * quarantine on that receipt - it belongs to another order's return, or was quarantined by hand.
     */
    STOCK_PACKAGE_NOT_IN_RETURN("This carton did not come back on the chosen return receipt", 409),
    /** Team plan 4C-3 (20 §4.3, BR-05): one adjustment of a carton waits for approval at a time. */
    STOCK_PACKAGE_ADJUSTMENT_PENDING("Another adjustment of this carton is waiting for approval", 409),
    /** Docs 07 step 9: a pick task closes only when every line is picked. */
    PICK_LINES_INCOMPLETE("Some lines are not picked yet", 409),
    PICK_TASK_STATE_CONFLICT("The task cannot do that in its current status", 409),
    /** The pick sheet lists the cartons still to take or taken; a task with none has nothing to print. */
    PICK_SHEET_EMPTY("This task has no carton left to pick; there is nothing to print", 422),
    /** The hold behind a pick line was released, expired or already consumed: nothing is deducted. */
    RESERVATION_NOT_ACTIVE("The stock hold is no longer active", 409),
    /** 4B-7 (20 BR-17): a hold at the order's shipping warehouse is allocated there only. */
    RESERVATION_WAREHOUSE_MISMATCH("The stock is held at another warehouse", 409),
    RESERVATION_NOT_WHOLE_CARTONS("A stock reservation is a whole number of the SKU's cartons", 422),
    /**
     * A hold that is not an order's goods on a shelf - one on a legacy print-shop row (IN_PRODUCTION):
     * a pick does not close it (review of #109). The code keeps its name for clients that read it.
     */
    PRODUCTION_HOLD_NOT_PICKABLE("This stock hold is not an order's goods on a shelf and cannot be picked", 409),
    /** Docs 07 BR-05: only goods picked for an order cancelled afterwards go back to a bin. */
    PUT_BACK_NOT_REQUIRED("Nothing on this line needs putting back", 409),
    /** WF-05 redelivery review round 3 m-4: the line's carton left in a shipment handed over - not here to put back. */
    PUT_BACK_GOODS_LEFT("This carton left the warehouse in a shipment; it is not put back", 409),
    PUT_BACK_LOCATION_INVALID("Put back onto an active bin of the task's warehouse", 409),
    /** kltn-docs 07 BR-12: a carton goes back into OVERFLOW only when no bin of its warehouse takes it. */
    PUT_BACK_OVERFLOW_NOT_ALLOWED("A bin can still take this carton; put it back onto a bin", 409),
    /**
     * Kltn-docs 11 BR-09, 20 BR-20 (team plan 4C-5): a staging area holds cartons picked for an order; stock enters it
     * only by picking, and leaves it only when the task moves to dispatch or by the put-back - never by hand.
     */
    STAGING_MOVE_NOT_ALLOWED("Stock enters a staging area only by picking, and leaves it by dispatch or put-back", 409),
    /** Kltn-docs 07 §3 (4C-5): a STAGING task names an active staging area of its own warehouse. */
    STAGING_AREA_INVALID("Choose an active staging area of the task's warehouse", 422),
    /**
     * Kltn-docs 07 §4.3 step 8 and its edge case of an order on hold while its task is STAGED (4C-5): the order keeps
     * its cartons in the staging area; the task moves to dispatch once the hold is resolved.
     */
    PICK_ORDER_ON_HOLD("The order is on hold; its cartons stay in the staging area until the hold is resolved", 409),
    /**
     * Kltn-docs 07 §4.1 step 2, 17 §4.4 step 15: the part held of an order awaiting stock is picked to the staging area,
     * or to dispatch only when Sales allowed the order to ship in parts.
     */
    PICK_AWAITING_STOCK_DESTINATION("An order awaiting stock is picked to the staging area, or to dispatch only when "
            + "a partial shipment is allowed", 409),
    /**
     * Kltn-docs 07 §4.3 step 8: a staged task moves to dispatch once its order is ready to go - held in full, or allowed
     * to ship in parts.
     */
    PICK_AWAITING_STOCK_NOT_READY("The order still awaits stock; its cartons stay in the staging area until the rest "
            + "arrives or a partial shipment is allowed", 409),
    /** G4-5 (docs 08 step 1): packing starts once picking is complete. */
    PACKING_NOT_READY("Picking must finish before packing starts", 409),
    /** G4-5: another packer took this order at the packing table; a warehouse manager may step in. */
    PACKING_TAKEN("Another packer is packing this order", 409),
    PACK_STATE_CONFLICT("Packing cannot do that in its current status", 409),
    /** A station scan on a COMPLETED check session: a reprinted carton is verified by loading, not by the station. */
    PACKING_SESSION_COMPLETED("The check is completed: scan the new label when loading", 409),
    /**
     * WF4-K2 (owner decision P5, 2026-11-25): the order is on hold, so its cartons are not labelled and the check is not
     * completed until Sales resolves the hold with a note. The details carry {@code holdReason}; starting the session,
     * scanning, viewing, reprinting and removing a damaged carton stay open to a held order.
     */
    PACK_ORDER_ON_HOLD("The order is on hold: Sales must resolve the hold before cartons are labelled or the check is completed", 409),
    /** The scanned code is on two lines of the order (a plain and a printed cup of one SKU): name the line. */
    PACKAGE_SHIPPED("The package is in a shipment already", 409),
    /** Docs 08 BR-01: everything the order still wants must be packed, or a partial shipment asked for. */
    PACKING_INCOMPLETE("Not everything is packed yet", 409),
    /** PACK-PARTIAL (lead's decision 2026-10-21): the order does not allow a partial shipment; Sales decides. */
    PACK_PARTIAL_NOT_ALLOWED("Partial shipments are not allowed", 409),
    PACK_NOTHING_TO_SHIP("No sealed package is waiting to ship", 409),
    /**
     * XUAT3-KT (04/12/2026; kltn-docs 08 §4.4 step 8): "Đã kiểm thùng" needs the session's set of labels printed once
     * ({@code POST /tasks/{taskId}/print-set}); nobody scans a carton to check it any more.
     */
    PACK_PRINT_SET_NOT_PRINTED("The set of shipping labels has not been printed yet", 409),
    /**
     * Owner decision 05/12/2026 (kltn-docs 08 §4.3 step 6): "Đã kiểm thùng" waits while the session's print set is out
     * of date - a carton added, removed, or given a new label version since it was made - until it is made again
     * ({@code POST /tasks/{taskId}/print-set}).
     */
    PACK_PRINT_SET_STALE("The set of shipping labels is out of date: make it again", 409),
    /**
     * Kltn-docs 08 §4.2 step 3, BR-05 (team plan 4C-6): the scanned LPN is not a carton picked for this task - another
     * order's, one never picked, or an unreadable code. Refused; the warehouse manager checks the picking and the stock.
     */
    CARTON_NOT_IN_TASK("This carton was not picked for this order's task", 409),
    /** Kltn-docs 08 BR-08 (4C-6): a shipping label prints only for a carton whose LPN was scanned at the check. */
    CARTON_NOT_CHECKED("Only a checked carton gets a shipping label", 409),
    /**
     * Kltn-docs 08 BR-07 (4C-6): the SKU's carton spec declares no size or full weight, so no shipping label prints and
     * the check cannot complete until the warehouse manager completes it on the item.
     */
    CARTON_SPEC_UNMEASURED("The SKU's carton spec has no size or weight: no shipping label can print", 422),
    /**
     * Shipping labels with a code of their own (owner decisions LC-*-0212; kltn-docs 08 §4, 09 §4.2). The codes below are
     * what the check station's second scan (the label's code, after the carton's LPN) and the loading scan answer; the
     * client shows a short sentence for each and keeps the scanned field.
     */
    LABEL_SCANNED_AS_LPN("This is a shipping label; the first field takes the carton's LPN", 409),
    LPN_SCANNED_AS_LABEL("This is a carton's LPN; the second field takes the shipping label's code", 409),
    LABEL_NOT_IN_SESSION("This label does not belong to this order", 409),
    /** {@code details.currentVersion}: the version to use now. */
    LABEL_VOIDED("This label was replaced by a newer one; use the newest and peel the old one off", 409),
    /** {@code details.lpn}: the carton the label was printed for. */
    LABEL_NOT_FOR_CARTON("This label belongs to another carton", 409),
    LABEL_CARTON_REMOVED("The carton of this label was removed from the order", 409),
    LABEL_NOT_PRINTED("This carton has no shipping label yet; print it first", 409),
    /** The second field was scanned for a carton whose LPN the first field did not take in this session (LC-LPN-FIRST). */
    LPN_NOT_SCANNED_FIRST("Scan the carton's LPN first", 409),
    /**
     * LC-HUY / LC-SAUXEP (decision 04/12/2026): from the first vehicle carrying the order handed over it is not cancelled
     * and its address does not change. (Until then, from the first carton scanned onto a truck: no longer asked.)
     */
    ORDER_ALREADY_LOADING("The order was handed to a carrier; it can no longer be cancelled and its address cannot change", 409),
    LOAD_SCAN_NEEDS_SHIPPING_LABEL("This is a carton's LPN; scan the code on its shipping label to load it", 409),
    /**
     * A carton's label must be printed (again) first. The loading scan says it of a carton labelled the old way;
     * "Đã kiểm thùng" (XUAT3-KT) also of one whose current label version was not printed - its first, or one a reprint
     * or an address change made.
     */
    LABEL_REPRINT_NEEDED("A carton still needs its shipping label printed", 409),
    /**
     * No longer thrown (decision 04/12/2026: a vehicle is handed over by its printed documents, nothing is scanned; a
     * label printed again is {@link #LABEL_REPRINT_NEEDED} until it is printed). Kept for the clients that know it.
     */
    HANDOVER_LABEL_RESCAN_NEEDED("Cartons whose label was printed again are not scanned on the vehicle yet", 409),
    /** Docs 09 §5: the shipment's status does not allow the step. */
    SHIPMENT_STATE_CONFLICT("The shipment cannot do that in its current status", 409),
    /** Docs 09 §4.3 step 2: the delivery time a manager records is when the carrier delivered, so never in the future. */
    SHIPMENT_DELIVERY_TIME_IN_FUTURE("The delivery time cannot be in the future", 422),
    /** Docs 09 §4.3 step 2: a shipment cannot be delivered before it was handed over to the carrier. */
    SHIPMENT_DELIVERY_TIME_BEFORE_HANDOVER("The delivery time cannot be before the shipment was handed over", 422),
    /** Docs 09 §4.3 step 3: a retried delivery comes after the failure it follows. */
    SHIPMENT_DELIVERY_TIME_BEFORE_FAILURE("The delivery time cannot be before the failed delivery it follows", 422),
    // ---- G4-2a loading and handover (kltn-docs 09 §4.1, §5): 404 / 400 / 409 kept together with the flow
    /** G4-2a: a load (manifest) of a warehouse outside the caller's scope is OUT_OF_DATA_SCOPE, not this. */
    LOAD_NOT_FOUND("Load not found", 404),
    /**
     * No longer thrown: the signatures are on the printed documents and the system records none (decision 04/12/2026,
     * XUAT4-KY / XUAT4-TICK). Kept for the clients that know it.
     */
    HANDOVER_NOT_SIGNED("Both sides must sign the manifest", 400),
    /** SCRUM-287 load planning: the vehicle-type catalogue (kltn-docs 09 §3). */
    VEHICLE_TYPE_NOT_FOUND("Vehicle type not found", 404),
    VEHICLE_TYPE_CODE_EXISTS("Vehicle type code already exists", 409),
    /** The company's own vehicles by warehouse (kltn-docs 09 BR-48, XR-1); another warehouse's answers this too. */
    VEHICLE_NOT_FOUND("Vehicle not found", 404),
    /** Another vehicle has this plate, compared on its letters and digits only (uk_vehicle_plate_key). */
    VEHICLE_PLATE_TAKEN("A vehicle with this plate is already declared", 409),
    /** The driver profiles by warehouse (kltn-docs 09 BR-48, XR-1); another warehouse's answers this too. */
    DRIVER_NOT_FOUND("Driver not found", 404),
    /** The account already has a driver profile, at this or another warehouse (uk_driver_profile_user). */
    DRIVER_PROFILE_EXISTS("This account already has a driver profile", 409),
    /** The account does not exist, is not ACTIVE or does not hold the role DRIVER. */
    DRIVER_USER_NOT_DRIVER("The account is not an active driver account", 409),
    /** The warehouse of the profile (made or moved to) is not one the System Admin assigned the account to (q5). */
    DRIVER_WAREHOUSE_NOT_ASSIGNED("The driver's account is not assigned to this warehouse", 409),
    DRIVER_TRANSFER_SAME_WAREHOUSE("The driver already belongs to this warehouse", 409),
    /**
     * XR-2 (09 BR-49): the vehicle is on a trip ASSIGNED or DISPATCHED, so it is not stopped, sent to maintenance or
     * moved to another warehouse; {@code details.loadCode} names the trip.
     */
    VEHICLE_ON_TRIP("The vehicle is on a trip that is not back yet", 409),
    /** XR-2 (09 BR-49): the driver is on a trip ASSIGNED or DISPATCHED: not stopped or moved; {@code details.loadCode}. */
    DRIVER_ON_TRIP("The driver is on a trip that is not back yet", 409),
    /**
     * SCRUM-287 PR EST: the advisory load estimate (design v2 §2, LP2-1 to LP2-5). PACKAGING_MISSING names each blocked
     * line's inventory item in the field errors, so the screen links to the item to complete.
     */
    LOAD_ESTIMATE_NOT_FOUND("Load estimate not found", 404),
    LOAD_ESTIMATE_PACKAGING_MISSING("No line has an item with a size and weight to estimate its cartons", 422),
    LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE("This order cannot be estimated in its current status, or has nothing left to ship", 409),
    LOAD_ESTIMATE_SOURCE_UNSUPPORTED("This kind of source cannot be estimated yet", 400),
    /** Docs 09 §4.0 step 1 (RTM-ESTWH, 18/11): an order is estimated only once its shipping warehouse is chosen. */
    LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN("Choose the order's shipping warehouse before estimating its load", 409),
    LOAD_ESTIMATE_TOO_MANY_CARTONS("The order has too many cartons to estimate at once", 422),
    /** HOP-DONG-API-2 LE: a delivery batch is estimated only while nothing of it was handed over and it is not closed. */
    LOAD_ESTIMATE_BATCH_NOT_ELIGIBLE("Only a delivery batch with nothing handed over and not closed can be estimated",
            409),
    // ---- The shipping fee from the vehicle budget (shipping fee plan 2026-12-01, HOP-DONG-API §3.1; VC-1 .. VC-15)
    /** VC-7: a quote is sent only with the delivery address the customer will accept with it. */
    QUOTE_DELIVERY_ADDRESS_REQUIRED("Choose the delivery address before sending the quote", 422),
    /** VC-7, O-22: the order needs a recipient, a phone and a ward ({@code OrderAddressSnapshot}), so the quote does. */
    QUOTE_DELIVERY_ADDRESS_INCOMPLETE("The delivery address needs a recipient, a phone number and a ward", 422),
    /** VC-1, VC-2: the fee line is the sum of the lines' surcharges per carton, so it is never typed beside them. */
    QUOTE_SHIPPING_FEE_DERIVED("The shipping fee is the sum of the per-carton surcharges of the lines; it is not typed",
            400),
    /**
     * F3 (owner decision 2026-12-03): a price per carton is stored as the price of one piece, so it divides by the
     * carton's pieces; the two nearest prices that do are in the details.
     */
    QUOTE_CARTON_PRICE_NOT_DIVISIBLE("The price of a carton does not divide by its pieces; choose a price that does",
            400),
    /**
     * VC-16: the customer accepts the offer at the cartons Sales set, or asks for a revision; the shipping fee and its
     * budget were reckoned on exactly those cartons and batches.
     */
    QUOTE_ACCEPTANCE_CARTONS_FIXED("The quantities are set by Sales: accept the quote as sent, or ask Sales to revise "
            + "it", 409),
    /** VC-8: the customer accepted the address on the quote; the order goes there. */
    QUOTE_DELIVERY_ADDRESS_FIXED("The order goes to the address the customer accepted on the quote; change it once the "
            + "order exists", 409),
    /** VC-8: a quote sent before it had an address names the order's shipping address by hand; no default is taken. */
    QUOTE_CONVERSION_ADDRESS_REQUIRED("This quote has no delivery address: choose the customer's shipping address for "
            + "the order", 422),
    /** VC-13: with the switch off a load plan carries one customer's goods to one address. */
    LOAD_PLAN_CONSOLIDATION_OFF("Orders are not combined on a vehicle now: a plan carries the goods of one customer to "
            + "one address", 409),
    VEHICLE_TYPE_INACTIVE("This vehicle type is no longer in use", 409),
    INVALID_LOAD_TRANSITION("The load cannot do that in its current status", 409),
    // ---- SCRUM-287 PR D load plans (kltn-docs 09 §4.2, §5, BR-09..BR-15)
    /** A load plan of a warehouse outside the caller's scope is OUT_OF_DATA_SCOPE, not this. */
    LOAD_PLAN_NOT_FOUND("Load plan not found", 404),
    LOAD_PLAN_VEHICLE_NOT_FOUND("This vehicle is not in the load plan", 404),
    /** Docs 09 §4.2 step 9: the shipment taken out of a plan has no parcel the plan holds. */
    LOAD_PLAN_SHIPMENT_NOT_IN_PLAN("This shipment is not in the load plan", 404),
    /** Docs 09 §5: the plan's status does not allow the step. */
    INVALID_LOAD_PLAN_TRANSITION("The load plan cannot do that in its current status", 409),
    /** Docs 09 BR-09: a parcel belongs to at most one load plan that is not cancelled. */
    LOAD_PLAN_PACKAGE_TAKEN("A package of this shipment is already in another load plan", 409),
    /** Docs 09 BR-09 / edge "kiện thiếu kích thước": only sealed parcels with sizes and weight are planned. */
    LOAD_PLAN_PACKAGE_UNMEASURED("A package has no size or weight: measure it again at packing", 422),
    /** Nothing to calculate or confirm: no parcels, no vehicle types, or no parcel placed. */
    LOAD_PLAN_EMPTY("The load plan has nothing to plan or confirm", 409),
    /** Docs 09 BR-13: parcels left unplaced must be acknowledged before the plan is confirmed. */
    LOAD_PLAN_UNPLACED_NOT_ACKNOWLEDGED("Acknowledge the packages left unplaced before confirming", 409),
    /** Docs 09 BR-14: once a vehicle of the plan started loading, the plan is neither reopened nor cancelled here. */
    LOAD_PLAN_LOADING_STARTED("A vehicle of this load plan is already being loaded", 409),
    /**
     * SCRUM-474 UNLOAD-REOPEN: a vehicle of the plan was once called off under control, so the plan counts as "loading
     * started" for good: it is neither reopened nor cancelled the plain way.
     */
    LOAD_PLAN_CONTROLLED_CANCELLED("A vehicle of this load plan was called off under control: the plan can no longer be "
            + "reopened or cancelled the normal way", 409),
    /** Docs 09 BR-10 / BR-11: a placement breaks a loading rule; the field errors name each package and rule. */
    PLACEMENT_RULE_VIOLATION("A placement breaks a loading rule", 422),
    /** Docs 09 edge "bỏ kiện & tính lại": parcels were taken out of a vehicle; recalculate it before confirming. */
    LOAD_PLAN_NEEDS_RECALCULATION("A vehicle of this load plan lost parcels and must be recalculated first", 409),
    /** XEP-THU: a calculation preview that no longer exists - expired, discarded, saved already, or not the caller's. */
    LOAD_PLAN_PREVIEW_NOT_FOUND("No such calculation preview: it expired, was discarded or saved", 404),
    /** XEP-THU: the load plan is no longer the one the preview was calculated for, so saving it would be wrong. */
    LOAD_PLAN_PREVIEW_STALE("The load plan changed since this preview was calculated", 409),
    /** Docs 09 BR-09: a parcel in a load plan is not voided, re-opened or re-measured. */
    PACKAGE_IN_LOAD_PLAN("This package is in a load plan; take it out of the plan first", 409),
    /** Docs 09 edge: a parcel of another shipment, warehouse or load scanned by mistake; the message names where it belongs. */
    PACKAGE_NOT_IN_LOAD("This package is not on this load's manifest", 409),
    PACKAGE_ALREADY_LOADED("This package is already on another load", 409),
    /** Docs 09 BR-01: not sealed, in no shipment, or its shipment no longer waits for dispatch (cancelled, left). */
    PACKAGE_NOT_READY("The package is not ready to hand over", 409),
    SHIPMENT_NOT_FOR_LOAD("This shipment does not leave on this load", 409),
    SHIPMENT_ON_ANOTHER_LOAD("This shipment is on another load", 409),
    /**
     * No longer thrown: nobody scans a parcel onto a vehicle, it carries what its plan placed on it (decision
     * 04/12/2026). Kept for the clients that know it. (Docs 09 BR-03: a shipment leaves with all its parcels.)
     */
    LOAD_NOT_FULLY_LOADED("Some packages on the manifest are not scanned yet", 409),
    LOAD_EMPTY("Nothing is on this load's manifest", 409),
    /** 3-2 (kltn-docs 09 BR-23): documents are printed and the vehicle leaves only once the load carries its waybill number (the system makes it at the booking). */
    LOAD_WAYBILL_MISSING("The load has no waybill number: book the vehicle first", 409),
    /** 09 §4.5 (decision 2026-12-02): a milestone of the journey is typed once the vehicle has left. */
    TRACKING_MILESTONE_LOAD_NOT_DISPATCHED("A milestone of the journey is recorded once the vehicle has left", 409),
    /**
     * 09 §4.5, BR-51: DEPARTED and RETURNED are recorded once per trip, ARRIVED once per shipment, append-only. The
     * driver's app takes it as recorded and reloads the trip.
     */
    TRACKING_MILESTONE_ALREADY_RECORDED("This milestone is already recorded for this vehicle", 409),
    /** 09 §4.5, BR-51 (XR-4): ARRIVED and RETURNED ("Về kho") come after the trip's DEPARTED milestone. */
    TRIP_NOT_DEPARTED("The trip has not left the warehouse yet: record its departure first", 409),
    /**
     * 09 BR-55: "Về kho" once every shipment on the trip has its outcome; {@code details.shipmentCodes} names those
     * still with the driver (HANDED_OVER).
     */
    TRIP_SHIPMENTS_PENDING("Some shipments on the trip have no delivery outcome yet", 409),
    /** 09 §4.5, BR-51: ARRIVED names a shipment on the trip's manifest. */
    SHIPMENT_NOT_ON_TRIP("This shipment is not on the trip", 409),
    /** 09 §4.5, BR-51, BR-55: ARRIVED is recorded before the shipment's outcome; this one has it already. */
    SHIPMENT_ALREADY_SETTLED("This shipment already has its delivery outcome", 409),
    /** 09 §4.3 step 1, BR-50: the driver records a delivery after tapping "Đã tới nơi" (ARRIVED) for it. */
    SHIPMENT_NOT_ARRIVED("Record the arrival at the delivery point first", 409),
    /**
     * 09 §4.3 steps 4-5, BR-46: a delivery with exceptions, or a shipment refused whole, says what became of every
     * carton of the shipment on the vehicle, once; {@code details.missingPackageIds}, {@code details.unknownPackageIds}.
     */
    DELIVERY_CARTONS_INCOMPLETE("Record every carton of the shipment on this vehicle, once", 400),
    /**
     * 09 §4.3 step 4, BR-46: a delivery with exceptions has at least one carton received and one refused or missing;
     * every carton refused is a failed delivery (REFUSED).
     */
    DELIVERY_EXCEPTION_SHAPE("A delivery with exceptions has cartons received and cartons refused or missing", 400),
    /**
     * 09 BR-53: a missing carton, or one refused wet, torn or crushed, is in a transport incident;
     * {@code details.packageIds} names those that are not.
     */
    DELIVERY_INCIDENT_REQUIRED("Record a transport incident for the missing or damaged cartons", 400),
    /**
     * 09 BR-28, BR-52: 1-5 proofs of delivery, 1-5 photos of a failure, a photo of each refused carton - uploads of the
     * caller's, of the kind they were declared for; {@code details.field} names the list at fault.
     */
    DELIVERY_FILES_INVALID("The photos or files of the delivery are missing, too many or not valid", 400),
    /** 09 §4.3 step 5 (GT-1, GT-2): LOST, DAMAGED and LATE are no longer reasons a delivery fails with. */
    DELIVERY_REASON_RETIRED("This failure reason is no longer used: record the cartons and a transport incident", 400),
    /** 09 §4.3 step 10, E17 (q2 of P6): a delivery result is corrected until its order completes - not after. */
    DELIVERY_CORRECTION_ORDER_COMPLETED("The order is completed or closed: its delivery results are no longer corrected", 409),
    /**
     * 09 §4.3 step 10 (q2 of P6): a carton received back on a confirmed return receipt is in the warehouse and is never
     * corrected to RECEIVED; {@code details.packageIds}.
     */
    DELIVERY_CORRECTION_RETURNED_CARTON("Some cartons came back on a return receipt: they cannot be corrected to received", 409),
    /** 09 §4.3 step 10: the corrected result and its cartons are the ones in force. */
    DELIVERY_CORRECTION_NOTHING_CHANGED("The corrected result is the same as the one in force", 400),
    /** 09 §5.1: only a shipment with a delivery result (not RETURNED) is corrected. */
    DELIVERY_CORRECTION_NOT_ALLOWED("This shipment's delivery result cannot be corrected", 409),
    /** WF4-DRIVER (owner decision 12/11; 09 §4.2 step 8): documents are printed and the vehicle leaves only once the load carries the driver's name. */
    LOAD_DRIVER_MISSING("Record the driver's name before the handover", 409),
    /** 09 §4.2 step 8 (decision 04/12/2026): the paper names the vehicle, so its plate is on the load before it is printed. */
    LOAD_PLATE_MISSING("Record the vehicle plate before the handover", 409),
    /**
     * XR-2 (09 BR-42, BR-49): the vehicle is not of the trip's warehouse, not of the type its plan put it on, or not
     * AVAILABLE.
     */
    LOAD_VEHICLE_NOT_ELIGIBLE("This vehicle cannot be assigned to the trip", 409),
    /**
     * XR-2 (09 BR-48, BR-49): the driver has no ACTIVE profile at the trip's warehouse, the account is not active, or the
     * account is no longer assigned to that warehouse ("Lệch kho") - at the assignment, and again at the handover.
     */
    LOAD_DRIVER_NOT_ELIGIBLE("This driver cannot drive the trip", 409),
    /** XR-2 (09 BR-49): the vehicle is on another trip ASSIGNED or DISPATCHED; {@code details.loadCode} names it. */
    LOAD_VEHICLE_BUSY("This vehicle is on another trip that is not back yet", 409),
    /** XR-2 (09 BR-49): the driver is on another trip ASSIGNED or DISPATCHED; {@code details.loadCode} names it. */
    LOAD_DRIVER_BUSY("This driver is on another trip that is not back yet", 409),
    /**
     * XR-2 (09 BR-23): the documents are printed, the trip handed over and shipments taken off it only once a vehicle and
     * a driver of the company are assigned.
     */
    LOAD_NOT_ASSIGNED("Assign a vehicle and a driver to the trip first", 409),
    /** 09 BR-37 (XUAT3-BG): the handover confirms a printed document pack; none was printed for this vehicle. */
    LOAD_DOCUMENTS_NOT_PRINTED("Print the handover documents before the handover", 409),
    /**
     * 09 BR-37 (XUAT4-INLAI): the vehicle changed after its documents were printed (a shipment, a carton, a delivery
     * address, the driver, the plate or the waybill number), or a newer print exists: print them again. {@code
     * details.printedAt}: when the latest print was made.
     */
    LOAD_DOCUMENTS_OUTDATED("The vehicle changed after its documents were printed: print them again", 409),
    /** 09 §4.2 step 8 (XUAT4-TICK): every document of the printed pack is ticked at the handover. {@code details.missing}: their keys. */
    LOAD_DOCUMENTS_NOT_CONFIRMED("Tick every document of the printed pack before the handover", 409),
    /** 3-2 (09 BR-23): a waybill number is unique among loads not cancelled (the system makes them; this is the index's word). */
    WAYBILL_DUPLICATE("Another load has this waybill number", 409),
    /**
     * NC-2c, 09 §4.4 (BR-24): a trip code - or a waybill number of before - typed or scanned in the system's own layout
     * whose check digit does not match: mistyped or misread. The name stays the waybill's, for the clients that know it.
     */
    WAYBILL_CHECK_DIGIT_INVALID("The code's check digit does not match: check it and try again", 400),
    /**
     * 3-6 (09 §4.3 step 5, E17): a delivery is corrected while its order is not completed, and only one that billed
     * nothing (a billed delivery's receivable is taken back by the instalments, not here).
     */
    ORDER_DELIVERY_NOT_CORRECTABLE("This delivery can no longer be corrected", 409),
    /**
     * WF-05 (gap after TH-1): a delivery with a return request against it, open or resolved, is not corrected to a
     * failure - the customer claimed for goods they received, and the return's refund, quarantine and invoice
     * adjustment all stand on that delivery.
     */
    ORDER_DELIVERY_HAS_RETURN("This delivery has a return request against it and cannot be corrected to a failure", 409),
    /**
     * 4B-1 (18 BR-03, 14 BR-13): an instalment after delivery needs the customer's credit approved by accounting with a
     * limit above 0 - and that credit is not taken away while the default schedule still uses it.
     */
    PAYMENT_SCHEDULE_NEEDS_CREDIT("Paying after delivery needs credit approved by accounting", 409),
    /** 3-3 (09 §4.4): the file is not the system's template table; the message says why. */
    WAYBILL_IMPORT_INVALID_FILE("This file cannot be read as the import template", 400),
    WAYBILL_IMPORT_NOT_FOUND("Import not found", 404),
    LOAD_SCAN_ID_CONFLICT("This scan id was already used for another package or load", 409),
    /** SCRUM-392: parcels of a cancelled order are still on the vehicle; unload them before it is handed over. */
    LOAD_UNLOAD_PENDING("Parcels of a cancelled order are still on this vehicle; unload them first", 409),
    /**
     * SCRUM-474 UNLOAD-DESIGN point 4: a parcel of a vehicle called off is locked - not scanned onto a load, not planned,
     * not voided - until it is scanned off (or confirmed off by a warehouse manager).
     */
    PACKAGE_UNLOAD_PENDING("This package is still to be unloaded from a vehicle that was called off; scan it off first",
            409),
    /** SCRUM-474 UNLOAD-DESIGN point 3: a vehicle of the plan already left; cancel the remaining vehicles one by one. */
    LOAD_PLAN_VEHICLE_DISPATCHED("A vehicle of this load plan already left the warehouse; cancel its remaining "
            + "vehicles one by one", 409),
    /**
     * SCRUM-474 UNLOAD-DROP: a vehicle is dropped from its plan only when the plan's other vehicles all left (and at
     * least one did); before that it is booked, loaded or called off like the others.
     */
    LOAD_PLAN_OTHER_VEHICLES_NOT_LEFT("Another vehicle of this load plan has not left yet: a vehicle is dropped from "
            + "the plan only once every other vehicle left", 409),
    /**
     * SCRUM-474 UNLOAD-DROP: the vehicle carries parcels of a shipment, or of an order that may not ship in parts,
     * whose other parcels are on a vehicle that already left: they cannot be left behind for a new plan.
     */
    LOAD_PLAN_VEHICLE_SHARES_ORDER("This vehicle carries parcels of an order that also left on another "
            + "vehicle: it cannot be dropped from the plan", 409),
    /** 09 §4.4 (RTM-WAYBILLFILE): a waybill file is attached to a booked load, not cancelled. */
    LOAD_NOT_BOOKED("This load has no vehicle booked: a waybill file is attached once the vehicle is booked", 409),
    /**
     * 09 §4.2 step 9, BR-09, BR-14: a shipment taken off a vehicle under a controlled cancel goes whole - one with
     * parcels on another vehicle of the plan would be left half in it.
     */
    LOAD_REMOVAL_SPLITS_SHIPMENT("This shipment also has parcels on another vehicle of the plan: it cannot be taken "
            + "off this one alone", 409),
    /** 09 §4.2 step 9, BR-14: the vehicle recalculated for the parcels it keeps could not place every one of them. */
    LOAD_PLAN_RELAYOUT_INCOMPLETE("The parcels left on this vehicle could not all be placed again", 409),
    /**
     * 09 edge "hoàn hàng khi còn Handed Over": the failure reason is corrected until the goods are received back and
     * their delivery failure case is opened on it (the case keeps the reason it was opened with).
     */
    SHIPMENT_FAILURE_REASON_LOCKED("The returned goods were received and their case opened: the failure reason no "
            + "longer changes", 409),
    OPTIMISTIC_LOCK("The record changed meanwhile, please retry", 409),
    /** Two writers reached the same row; the loser waited for the lock and gave up. Retryable. */
    LOCK_TIMEOUT("The record is busy, please retry", 409),
    DUPLICATE_KEY("A record with these values already exists", 409),
    /** Customization templates hang off variants of CUSTOMIZABLE products only (kltn-docs 01 BR-19, 13 BR-14). */
    PRODUCT_NOT_CUSTOMIZABLE("This product cannot be customized", 409),
    /** A template code is unique per variant. */
    PRINT_CONFIG_CODE_TAKEN("This variant already has a template with this code", 409),
    /** A print method's code is unique and never changes ({@code uk_print_methods_code}). */
    PRINT_METHOD_CODE_TAKEN("Another print method already has this code", 409),
    /** Two print methods never share a name, in any case: a customer picks by name ({@code uk_print_methods_name}). */
    PRINT_METHOD_NAME_TAKEN("Another print method already has this name", 409),
    /** A print product type's code is unique and never changes ({@code uk_print_product_types_code}). */
    PRINT_PRODUCT_TYPE_CODE_TAKEN("Another print product type already has this code", 409),
    /** Two print product types never share a name, in any case ({@code uk_print_product_types_name}). */
    PRINT_PRODUCT_TYPE_NAME_TAKEN("Another print product type already has this name", 409),
    /**
     * An ACTIVE print product type already takes this model material for the shape: the automatic match must stay
     * unambiguous ({@code uk_print_product_type_materials_active}); the field errors name each material.
     */
    PRINT_PRODUCT_TYPE_MATERIAL_TAKEN("An active print product type already takes this material", 409),
    /**
     * A print material's code is unique among the materials of its shape and never changes: model files name it
     * ({@code uk_print_materials_code_shape}).
     */
    PRINT_MATERIAL_CODE_TAKEN("Another print material already has this code", 409),
    /** Two print materials never share a name, in any case ({@code uk_print_materials_name}). */
    PRINT_MATERIAL_NAME_TAKEN("Another print material already has this name", 409),
    /** A variant is put by hand only in an ACTIVE print product type. */
    PRINT_PRODUCT_TYPE_INACTIVE("This print product type is inactive", 409),
    /** An exception is written only for an ACTIVE print method; an INACTIVE one gives no option anyway. */
    PRINT_METHOD_INACTIVE("This print method is inactive", 409),
    /**
     * A template's measurements are generated from its {@code .glb} by the back office, so they and the file change
     * together: creating or activating a template without a model file, or changing a value the file determines (a
     * cup's, bag's or box's sizes, the model kind, the mesh map) without sending a new file. One code with one status
     * for every case, so a client handles "send the file" in one place.
     */
    PRINT_CONFIG_MODEL_FILE_REQUIRED("Upload the template's 3D model file together with these measurements", 409),
    /**
     * A template's 3D surfaces name a print area its model does not have, name one twice, or give a mesh name that is
     * empty or longer than 100 characters; {@code fieldErrors} names each entry at fault (FE request 2026-11-13 B-2).
     */
    PRINT_CONFIG_SURFACES_INVALID("The 3D model's surfaces do not match the template's print areas", 422),
    /** A customer SKU is issued only from an ordinary ACTIVE variant of an approved or published product (B20). */
    CUSTOMER_SKU_SOURCE_UNAVAILABLE("This variant cannot have customer SKUs now", 409),
    /**
     * The customer SKU typed at approval is missing, is not a SKU, or does not start with the source variant's SKU and a
     * hyphen (kltn-docs 12 §4.5, chốt lại 2026-12-05); the message says which.
     */
    CUSTOMER_SKU_INVALID("This customer SKU is not valid", 400),
    /** The customer SKU typed at approval is already another customer's SKU or a catalogue variant's (12 §4.5). */
    CUSTOMER_SKU_TAKEN("This SKU is already in use", 409),
    /** No customer's own SKU has this id ({@code product.customer_skus}, V20270105000100). */
    CUSTOMER_SKU_NOT_FOUND("Customer SKU not found", 404),
    /**
     * A customer's SKU moves ACTIVE - BLOCKED - OBSOLETE ({@code CustomerSkuStatus}); OBSOLETE is final, and one goes on
     * sale again only while its product is on sale and the variant it was drawn on is ACTIVE.
     */
    INVALID_CUSTOMER_SKU_TRANSITION("This customer SKU cannot move to that status right now", 409),
    /** A customer holds at most 50 drafts at once (kltn-docs 12 B37); deleting one makes room. */
    DESIGN_DRAFT_LIMIT_REACHED("You already have the most drafts allowed; delete one first", 409),
    /** Only a draft is renamed, laid out or deleted (kltn-docs 12 BR-07, BR-08, BR-16). */
    DESIGN_NOT_DRAFT("Only a draft design can be changed", 409),
    /**
     * The files submitted with a design must be rendered from the layout as it is now (kltn-docs 12 BR-10): one is
     * missing or names another layout. {@code details.roles} lists them.
     */
    DESIGN_FILES_OUTDATED("Render the design's files again from its current layout", 409),
    /**
     * The print file of a design being approved is not what the press needs: not a PDF, or not one page per print
     * area (a bag: one page, its flat sheet) whose BleedBox is the bleed box's size and whose TrimBox, if declared, is
     * the trim (kltn-docs 12 BR-09: the approval is refused and the design stays pending).
     */
    DESIGN_PRINT_FILE_INVALID("The design's print file does not fit its template", 409),
    /** A design holds at most 100 images (Design Studio plan 2F-4). */
    DESIGN_ASSET_LIMIT_REACHED("This design already has the most images allowed", 409),
    /**
     * A quote is asked on an approved design on its own; a draft asks with its submission (kltn-docs 12 §4.8). Sales
     * answer a quote request with a quote only once every design on it is approved and has its customer SKU (14 BR-22,
     * 16 BR-11) - the chat's card answers that with its own {@code CHAT_DESIGN_NOT_APPROVED}.
     */
    DESIGN_NOT_APPROVED("This design is not approved", 409),
    /**
     * A quote request closed without a quote drawn from it (Sales settled it otherwise, or its design was deleted) is
     * not quoted: the customer asks again. One closed by a quote answers that quote instead.
     */
    DESIGN_QUOTE_REQUEST_CLOSED("This quote request is closed", 409),
    /**
     * A project quote request a quote already answered takes no change (kltn-docs 12 BR-25): the quote is what Sales
     * answered, so the customer asks a new request instead - answered from the open request, never the quoted one.
     */
    QUOTE_REQUEST_ALREADY_QUOTED("This quote request already has a quote", 409),
    /** A closed design project takes no design, batch or quote request; it never reopens (kltn-docs 12 BR-22, B42). */
    DESIGN_PROJECT_ARCHIVED("This design project is closed", 409),
    /** A design project holds at most 20 designs, archived ones not counted (kltn-docs 12 B42). */
    DESIGN_PROJECT_FULL("This design project already has the most designs allowed", 409),
    /** A design project's library holds at most 30 files (kltn-docs 12 B43). */
    DESIGN_PROJECT_LIBRARY_FULL("This design project's library already has the most files allowed", 409),
    /** A design project closes only once none of its designs waits for review (kltn-docs 12 BR-22). */
    DESIGN_PROJECT_HAS_PENDING("A design of this project waits for review", 409),
    /**
     * A design project closes with its open quote request only once every design on it is approved: the request goes
     * on to its quote (kltn-docs 12 BR-22, 2026-11-25). A line waiting for review or returned for changes is dropped,
     * or the request closed, first.
     */
    PROJECT_HAS_UNAPPROVED_QUOTE_REQUEST("The project's open quote request names a design not approved yet", 409),
    /**
     * A design belonged to one project at most and never moved (kltn-docs 12 BR-17). No longer thrown: a design moves
     * between its owner's open projects (BR-23.4). Kept for the clients that know it.
     */
    DESIGN_IN_ANOTHER_PROJECT("This design belongs to another project", 409),
    /** A design waiting for review does not move to another project (kltn-docs 12 BR-17, BR-23.4). */
    DESIGN_PENDING_IN_PROJECT("A design waiting for review stays in its project", 409),
    /**
     * The colours confirmed at approval are over the print method's limit and its policy is {@code BLOCK}
     * (design-3d-print plan §4.3): the customer reduces the colours, or the coordinator returns the design.
     * {@code details} carry {@code colourCount} and {@code maxColours}.
     */
    DESIGN_COLOUR_COUNT_EXCEEDED("The design has more colours than its print method allows", 409),
    /**
     * Sales forward or return only a design that waits for them (design-3d-print plan §11.2): one already forwarded,
     * returned or changed meanwhile is answered with this.
     */
    DESIGN_NOT_IN_SALES_REVIEW("This design does not wait for Sales", 409),
    /**
     * A design an open quote request of its project names stays in that project until the sales staff answer the
     * request (BR-23.4; FE request 2026-11-25, point A): the request asks over the project's designs.
     */
    DESIGN_IN_OPEN_QUOTE_REQUEST("An open quote request of its project names this design", 409),
    /**
     * A design a quote in progress of its project names stays in that project (flow audit 2026-12-03 §2.4, decision
     * Q10): the quote's lines must stay in the quote's project. {@code details.quoteNumbers}.
     */
    DESIGN_ON_LIVE_QUOTE("A quote in progress names this design; it stays in its project", 409),
    /**
     * Flow audit 2026-12-03 §3: a quote request is delivered to one of the customer's own SHIPPING addresses
     * ({@code field deliveryAddressId}).
     */
    QUOTE_REQUEST_ADDRESS_INVALID("Choose one of your shipping addresses", 400),
    /**
     * Flow audit 2026-12-03 §3.2: a design asked for again is never overwritten silently; the customer chooses to
     * replace the cartons, add to them or ask separately. {@code details.conflicts[]}: designId, designName, where
     * (REQUEST | QUOTE), requestId, quoteId, quoteNumber, cartonsNow, cartonsAsked, choices, and reason when the choice
     * made is not one of them (SAME_ADDRESS_HAS_ONE_REQUEST, USE_MERGE).
     */
    QUOTE_REQUEST_DESIGN_ALREADY_ASKED("You already asked for this design: choose to replace the cartons, add to "
            + "them, or ask separately", 409),
    /**
     * A design is cloned only onto another ACTIVE variant of its own product (FE request 2026-11-13 E-3; BR-01, BR-02):
     * not onto its own variant, nor one of another product, nor one that cannot be designed on.
     */
    DESIGN_CLONE_TARGET_INVALID("This design cannot be cloned onto that variant", 409),
    /** The same idempotency key is still being processed. The client should poll, not retry blindly. */
    IDEMPOTENT_REQUEST_IN_PROGRESS("An identical request is still being processed", 409),
    /** ADR-0014: a question in this conversation is still being answered; its turns must not interleave. */
    ASSISTANT_BUSY("The assistant is still answering in this conversation", 409),
    /** ADR-0015: a suggestion of the assistant is open for a day; an older one is asked for again, not confirmed. */
    ASSISTANT_ACTION_EXPIRED("This suggestion has expired; ask the assistant again", 409),
    /** ADR-0015: a suggestion already dismissed, or one already confirmed that a dismissal would not undo. */
    ASSISTANT_ACTION_CLOSED("This suggestion has already been decided", 409),
    /** ADR-0017: a credential that outlives the session (an MCP token) is made only just after signing in. */
    RECENT_SIGN_IN_REQUIRED("Sign in again to do this", 403),
    /** ADR-0017: a user holds at most ten live MCP tokens; one they no longer use is revoked first. */
    ASSISTANT_MCP_TOKEN_LIMIT("You already have as many MCP tokens as allowed; revoke one first", 409),
    PRODUCT_CODE_ALREADY_EXISTS("A product with this code already exists", 409),
    BRAND_CODE_ALREADY_EXISTS("A brand with this code or slug already exists", 409),
    VARIANT_SKU_ALREADY_EXISTS("A variant with this SKU or attribute combination already exists", 409),
    ATTRIBUTE_CODE_ALREADY_EXISTS("An attribute or value with this code already exists", 409),
    ATTRIBUTE_IN_USE("This attribute or value is used by a product", 409),
    INVALID_VARIANT_TRANSITION("This variant cannot move to that status right now", 409),
    /** kltn-docs 01 §5.2: an obsolete SKU is only shipped or adjusted to clear its stock; its settings stay as they are. */
    VARIANT_OBSOLETE("This variant is obsolete; its inventory settings can no longer be changed", 409),
    INVALID_PRODUCT_STATUS_TRANSITION("This product cannot move to that status right now", 409),
    PRODUCT_AXES_LOCKED("Variant axes can only change while the product is a draft", 409),
    VARIANT_OPTIONS_INVALID("The options do not name one value per axis of this product", 400),
    VARIANT_MATRIX_TOO_LARGE("Too many variants for one generation", 400),
    CUSTOMER_EMAIL_ALREADY_EXISTS("A customer account with this email already exists", 409),
    /** kltn-docs 18 BR-01: one pending or active customer per tax code. */
    CUSTOMER_TAX_CODE_ALREADY_EXISTS("A customer with this tax code already exists", 409),
    /** kltn-docs 18 §5: only onboarding enters PENDING_ACTIVATION, only activation leaves it for ACTIVE. */
    INVALID_CUSTOMER_STATUS_TRANSITION("This customer cannot move to that status", 409),

    // Sales owner of a customer (sales-owner plan 2026-11-28, API contract "Error codes").
    /** BR-S12 (strict mode): only the owner, the owner's cover or a manager acts for a customer another Sales owns. */
    CUSTOMER_OWNED_BY_OTHER_SALES("This customer is looked after by another salesperson", 409),
    /** BR-S04: an owner, a cover or a lead's Sales is an ACTIVE account holding a Sales role. */
    SALES_OWNER_NOT_ASSIGNABLE("This person cannot look after customers", 422),
    /**
     * Owner decision 2026-11-28: no new customer without an owner. Someone who is not a salesperson (a Sales Manager, a
     * System Admin) names the salesperson who will look after it, unless the customer is made from a lead.
     */
    SALES_OWNER_REQUIRED("Choose the salesperson who will look after this customer", 400),
    /** Two managers changing one customer's owner at once (case 15): the later one reloads. */
    SALES_OWNER_VERSION_CONFLICT("The customer's salesperson was changed meanwhile; reload and try again", 409),
    /** BR-S03: every change of owner says why; OTHER also needs a note. */
    SALES_OWNER_CHANGE_REASON_REQUIRED("Give a reason for changing the customer's salesperson", 400),
    /** BR-S07: one cover at a time for an absent person. */
    STAFF_COVER_OVERLAP("This person already has a cover on some of these days", 409),
    /** BR-S07 / D7: a cover lasts at most 60 days. */
    STAFF_COVER_TOO_LONG("A cover lasts at most 60 days", 422),
    STAFF_COVER_SELF("Nobody covers for themselves", 422),
    STAFF_COVER_NOT_FOUND("Cover not found", 404),
    /**
     * The VAT rate periods (owner 21/12/2026): a class the system does not have, a first day after the last, a rate
     * outside 0 <= rate < 100, or a first day that is not after today. {@code fieldErrors[].field}.
     */
    TAX_RATE_PERIOD_INVALID("The VAT rate period is not valid", 400),
    /** A period that has started is read-only: what was drawn up at its rate keeps it. */
    TAX_RATE_PERIOD_STARTED("This VAT rate period has started and can no longer be changed", 409),
    /** Two periods of one class on one day (ex_tax_rate_period_overlap). {@code details.otherPeriodId}. */
    TAX_RATE_PERIOD_OVERLAP("Another VAT rate period of this class covers some of these days", 409),
    TAX_RATE_PERIOD_NOT_FOUND("VAT rate period not found", 404),
    /** Plan §10.5: one pending request per customer. */
    OWNER_CHANGE_REQUEST_PENDING("A request to change the salesperson is already waiting", 409),
    /** Plan §10.5 / D12: 30 days after a decision before the next request. */
    OWNER_CHANGE_REQUEST_COOLDOWN("A new request to change the salesperson can be sent 30 days after the last decision", 409),
    /** BR-S14 / D4: a business customer is created with its tax code, unless a manager allows an exemption. */
    CUSTOMER_TAX_CODE_REQUIRED("The tax code is required", 400),
    LEAD_ALREADY_HANDLED("This lead was already handled", 409),
    /** BR-S05, case 18: only a customer with no active owner can be claimed from the queue. */
    CUSTOMER_UNASSIGNED_CLAIM_ONLY("Only a customer with no salesperson can be claimed", 409),
    LEAD_NOT_FOUND("Lead not found", 404),
    /** Plan §10.7: a lead becomes a customer through its Sales, so a lead nobody was given yet cannot be converted. */
    LEAD_NOT_ASSIGNED("This lead has no salesperson yet", 409),
    OWNER_CHANGE_REQUEST_NOT_FOUND("Request to change the salesperson not found", 404),
    /** Plan §10.5: a request is decided once. */
    OWNER_CHANGE_REQUEST_ALREADY_DECIDED("This request to change the salesperson was already decided", 409),
    SALES_OWNER_TRANSFER_NOT_FOUND("Transfer of customers not found", 404),
    /** Plan §10.1: only a temporary transfer is returned, and only once. */
    SALES_OWNER_TRANSFER_NOT_RETURNABLE("Only a temporary transfer can be returned", 409),
    /**
     * BR-S09 idempotency (review finding P1): a transfer's {@code requestId} names one request; sent again with another
     * body it would silently answer the first request's result as if it were this one's.
     */
    SALES_OWNER_TRANSFER_REQUEST_REUSED("This request id was already used for another transfer; send a new one", 409),
    /**
     * Review finding P2: one transfer moves at most 500 customers, in one transaction holding their row locks; a larger
     * book is moved in several transfers, each naming its customers.
     */
    SALES_OWNER_TRANSFER_TOO_LARGE("A transfer moves at most 500 customers; split it into several naming the customers",
            422),

    /** Checkout needs somewhere to deliver: no shipping address was chosen and none is the default. */
    SHIPPING_ADDRESS_REQUIRED("Add a shipping address before placing an order", 409),

    /** B2B accounts must be onboarded by Sales, not through public registration. */
    CUSTOMER_REGISTRATION_DISABLED("Public customer registration is not available", 403),
    PORTAL_INVITATION_INVALID("This portal invitation is invalid or no longer available", 400),
    /** A password reset link that cannot be used, alike for every reason (unknown, used, replaced, expired). */
    PASSWORD_RESET_INVALID("This password reset link is invalid or no longer available", 400),
    /** No contact with this id at this customer. */
    CUSTOMER_CONTACT_NOT_FOUND("Contact not found", 404),
    /** The primary contact is removed or unmarked only by making another contact primary first. */
    CUSTOMER_CONTACT_PRIMARY_REQUIRED("A customer with contacts keeps one primary contact", 409),
    /** A company has at most 20 contacts ({@code CustomerContacts.LIMIT}). */
    CUSTOMER_CONTACT_LIMIT_REACHED("This customer already has the most contacts allowed", 409),
    /** Resending would reset a password the customer already chose. */
    PORTAL_ACCOUNT_ALREADY_ACTIVE("This customer has already activated their portal account", 409),
    /** The prefix starts every location code of the warehouse, so it is unique system-wide. */
    WAREHOUSE_PREFIX_ALREADY_EXISTS("A warehouse with this prefix already exists", 409),
    /**
     * D146 (2026-12-05): a warehouse's address - text and point - is set once and never changed, so every road distance
     * priced from it stays true. Stated again by {@code warehouse.tg_warehouse_address_set_once}.
     */
    WAREHOUSE_ADDRESS_LOCKED("This warehouse's address is already set and cannot be changed", 409),
    /** D146: a warehouse is registered, or its address set, with the point picked with Goong. */
    WAREHOUSE_ADDRESS_POINT_REQUIRED("Pick the warehouse's address on the Goong map", 400),
    ZONE_NAME_ALREADY_EXISTS("This warehouse already has a zone with this name", 409),
    /** BR-06: something would end up outside the warehouse map. */
    LAYOUT_OUT_OF_BOUNDS("This would leave part of the layout outside the warehouse map", 409),
    SHELF_CODE_ALREADY_EXISTS("This warehouse already has a shelf with this code", 409),
    SHELF_LEVEL_ALREADY_EXISTS("This shelf already has a level with this number", 409),
    BIN_CODE_ALREADY_EXISTS("This shelf level already has a bin with this code", 409),
    AREA_CODE_ALREADY_EXISTS("This warehouse already has an area with this code", 409),
    /** Issue #18 D10: a storage area keeps its storage location for good, so it never becomes NON_STORAGE. */
    AREA_TYPE_CHANGE_NOT_ALLOWED("An area that holds stock cannot become a non-storage area", 409),
    /** BR-07: two shelves, areas or bins would cover the same floor. Touching edges is fine. */
    LAYOUT_OVERLAP("This would overlap something already on the map", 409),
    /** BR-08: a shelf with pickable bins needs at least one side a picker can reach them from. */
    PICK_FACE_REQUIRED("A shelf with pickable bins needs at least one pick face", 409),
    /** A shelf is loaded and locked as one aggregate, so it is bounded: 20 levels, 200 bins a level. */
    SHELF_CAPACITY_EXCEEDED("This shelf cannot hold that many levels or bins", 409),
    /** BR-14: bins are generated on empty levels only - an INACTIVE bin still counts, its code is taken. */
    SHELF_LEVEL_HAS_BINS("Bins can only be generated on levels that have none yet", 409),

    /** Someone saved this role's permissions after the editor loaded them. Not retryable as-is:
     *  resending the same body would overwrite their change, so the client must reload first. */
    ROLE_PERMISSIONS_CHANGED("The permissions of this role were changed by someone else; reload and try again", 409),
    /** The role's permissions are managed by migrations, not the admin screen (CUSTOMER). */
    ROLE_NOT_EDITABLE("The permissions of this role cannot be edited here", 409),
    /** The edit would leave no role able to edit permissions, and nobody could ever undo it. */
    RBAC_LOCKOUT("At least one role must keep the right to manage permissions", 409),
    USERNAME_ALREADY_EXISTS("An account with this username already exists", 409),
    USER_EMAIL_ALREADY_EXISTS("An account with this email already exists", 409),
    ROLE_CODE_ALREADY_EXISTS("A role with this code already exists", 409),
    /** A custom role still held by someone cannot be deleted; reassign them first. */
    ROLE_IN_USE("This role is still assigned to users", 409),
    /** The roles the code knows by name are never renamed or deleted. */
    SYSTEM_ROLE_IMMUTABLE("System roles cannot be renamed or deleted", 409),
    /** The change would leave no active System Admin to administer the platform. */
    LAST_SYSTEM_ADMIN("At least one active System Admin must remain", 409),
    /** CUSTOMER belongs to customer accounts only, and staff roles to staff accounts only. */
    ROLE_NOT_ASSIGNABLE("This role cannot be assigned to this account", 409),
    INVALID_USER_STATUS_TRANSITION("This account cannot move to that status", 409),
    /** The administrator asked for a status the account already has (lock a locked account, enable an active one). */
    USER_STATUS_UNCHANGED("The account is already in this status", 409),
    /** User management acts on staff accounts; customer accounts belong to the customer screens. */
    STAFF_ACCOUNT_REQUIRED("Customer accounts are managed from the customer screens", 409),
    /** A design holds at most 20 source files (task 4.3, {@code DesignSourceFileService.MAX_SOURCE_FILES}). */
    DESIGN_SOURCE_FILE_LIMIT_REACHED("This design already has the most source files allowed", 409),
    /** The studio's library (kltn-docs 12 §4.13): no such item, deleted meanwhile perhaps. */
    DESIGN_LIBRARY_ITEM_NOT_FOUND("Library item not found", 404),
    /** No such group, or one of the other kind: an element is not listed under a background's group. */
    DESIGN_LIBRARY_GROUP_NOT_FOUND("Library group not found", 404),
    /** Two items, or two groups, of one kind never share a name, in any case. */
    DESIGN_LIBRARY_NAME_TAKEN("This name is already used in the library", 409),
    /** The SVG cannot be a library drawing; {@code fieldErrors} gives every reason ({@code DrawingProblem.Code}). */
    DESIGN_LIBRARY_DRAWING_REFUSED("This SVG file cannot be used in the library", 422),
    /**
     * Owner 22/12 (ADR-0023): no workshop in use of the warehouse declares the print method of a line's design - refused
     * when it is chosen for an order, at draw-up and at sending. The details name the SKU and the method.
     */
    WAREHOUSE_CANNOT_PRINT("This warehouse does not print the method of a line's design", 409),
    WORKSHOP_CODE_TAKEN("Another workshop has this code", 409),
    WORKSHOP_NAME_TAKEN("Another workshop of this warehouse has this name", 409),
    WORKSHOP_INACTIVE("This workshop is out of use", 409),
    /** The workshop chosen for a production order does not declare the method of one of its lines (as above). */
    WORKSHOP_CANNOT_PRINT("This workshop does not print the method of a line's design", 409),
    /** The warehouse has several workshops in use: the coordinator names one, and the cartons it prints. */
    WORKSHOP_CHOICE_REQUIRED("Choose the workshop and the cartons it prints", 409),

    // ---- 413 / 415: payload problems
    PAYLOAD_TOO_LARGE("The uploaded file is too large", 413),
    /** A provider webhook larger than any real delivery report: read no further (SCRUM-352). */
    WEBHOOK_PAYLOAD_TOO_LARGE("The webhook body is too large", 413),
    /** A JSON body over its route's cap (stockflow.web.body-limits): a design document past 1,000,000 bytes. */
    REQUEST_BODY_TOO_LARGE("The request body is too large", 413),
    UNSUPPORTED_MEDIA_TYPE("This file type is not accepted", 415),

    // ---- 422: understood, but semantically refused
    /** The key was reused for a DIFFERENT request. Replaying the stored response would be a lie. */
    IDEMPOTENCY_KEY_REUSED("This idempotency key was already used for a different request", 422),
    /**
     * The server's preflight refused a submitted design (kltn-docs 12 BR-05); it stays a draft.
     * {@code details.issues} lists each finding as {@code {rule, surfaceCode?, elementId?, message}}.
     */
    DESIGN_PREFLIGHT_FAILED("The design did not pass the print checks", 422),
    /**
     * A batch is submitted whole or not at all (kltn-docs 12 BR-19): {@code details.designs} lists each design that
     * did not pass, with its {@code issues} or the {@code roles} of files to render again. A design fails on a finding
     * of level {@code BLOCK}; its {@code issues} list every finding, each {@code {rule, level, surfaceCode?,
     * elementId?, message, values?}} with {@code level} BLOCK, REVIEW or NOTE (design-3d-print plan §4.3).
     */
    DESIGN_BATCH_PREFLIGHT_FAILED("Some designs did not pass the print checks; none was submitted", 422),
    /**
     * An XLSX export over {@code XlsxTable.MAX_ROWS} rows on a sheet (2026-11-14 plan, BE2): refused rather than cut,
     * since a file that silently stops at a limit reads as complete. The client narrows the filter.
     */
    EXPORT_TOO_LARGE("The export has too many rows; narrow the filter", 422),

    // ---- WF-05 full fix (decisions of 2026-11-23): every refusal the six fix groups add, declared once here so no
    // group edits this file or the message bundles. Each names the defect (BE-nn) and decision (Q-n) it serves.

    /**
     * BE-17, Q-12: a shipment's lost part is closed only for a DELIVERY_FAILED shipment whose failure reason is LOST
     * and whose units the order still owes - not delivered, not brought back, not closed already.
     */
    ORDER_SHIPMENT_NOT_LOST_CLOSABLE("This shipment cannot be closed as lost: only a failed delivery the carrier "
            + "reported lost, whose goods are still owed, is closed this way", 409),
    /** BE-17, Q-12: closing a lost shipment needs the carrier's confirmation of the loss, as a file. */
    ORDER_SHIPMENT_LOSS_EVIDENCE_REQUIRED("Attach the carrier's confirmation that the parcel is lost", 400),
    /**
     * BE-33, Q-20: a receipt paying an installment due on signing or before delivery is not voided once goods it let
     * leave were handed over to a carrier - it is what let the vehicle go. A wrong receipt is corrected by an
     * adjusting entry in the accounting software (Luật Kế toán Điều 27).
     */
    PAYMENT_RECEIPT_VOID_AFTER_HANDOVER("This receipt paid for goods that were already handed over to the carrier; it "
            + "can no longer be voided - correct it with an adjusting entry", 409),
    /**
     * BE-07, Q-5: an e-invoice whose provider state is UNCONFIRMED is withdrawn only with the provider support's written
     * answer (its ticket number or text) as evidence.
     */
    EINVOICE_WITHDRAWAL_EVIDENCE_REQUIRED("The provider's written answer is needed to withdraw this e-invoice: enter "
            + "the support ticket number or its reply", 409),
    /**
     * BE-08, BE-10, Q-8: what the accountant entered from the provider's portal (number, symbol, date) does not match
     * what the provider's look-up holds now.
     */
    EINVOICE_PORTAL_RECORD_MISMATCH("What was entered from the provider's portal does not match what the provider "
            + "holds for this invoice", 409),
    /** BE-08, BE-10, Q-8: an XML or PDF handed in from the provider's portal is not that invoice, or cannot be read. */
    EINVOICE_PORTAL_FILE_INVALID("The file from the provider's portal is not this invoice's, or cannot be read", 422),
    /**
     * BE-10, Q-8: a reduction for a failed delivery is voided as unsendable only when it really cannot be sent - its
     * provider unusable, unable to correct, or refusing it again and again.
     */
    EINVOICE_REVERSAL_STILL_SENDABLE("This reduction can still be issued through its provider; issue it instead of "
            + "voiding it", 409),
    /**
     * BE-10, Q-8, Q-9: a reduction made on the provider's portal is recorded only for an invoice whose reduction cannot
     * go through the system - its unsendable reduction voided, or a replacement the provider does not adjust.
     */
    EINVOICE_EXTERNAL_REDUCTION_NOT_APPLICABLE("A reduction made on the provider's portal is recorded only when the "
            + "system cannot send it", 409),
    /**
     * BE-11: "reduce for the failed delivery" applies only to an issued invoice in force whose delivery is not
     * delivered now and that is not reduced already.
     */
    EINVOICE_REVERSAL_NOT_APPLICABLE("This e-invoice's delivery is not failed, or the invoice is already reduced", 409),
    /**
     * BE-25: checked again at manual issue, the draft carries warnings the accountant has not acknowledged;
     * {@code details.warnings} lists them.
     */
    EINVOICE_DRAFT_OUT_OF_DATE("The draft has new warnings since it was drawn up; review and acknowledge them, then "
            + "issue it", 409),
    /** Q-10, Q-1: a draft issued by hand after its delivery day is dated today and needs a reason. */
    EINVOICE_LATE_ISSUE_REASON_REQUIRED("This invoice is issued after its delivery day; give the reason it is late",
            400),
    /**
     * BE-09, Q-9: the provider does not adjust a replacement invoice (SePay: 422), and a return or a failed delivery is
     * corrected by an adjustment (TT 91/2026 Điều 10 khoản 5 điểm c.1): the accountant does it outside the system and
     * records it. An error on a replacement is still corrected by another replacement
     * ({@link #EINVOICE_CORRECTION_FORM_FIXED}).
     */
    EINVOICE_REPLACEMENT_NOT_ADJUSTABLE("A replacement invoice cannot be adjusted through its provider; reduce it on "
            + "the provider's portal and record the result", 409),
    /**
     * BE-54, Q-22 (BR-09): the provider's last known quota is zero, so nothing is sent; drafts stay DRAFT and the
     * automatic issue resumes once invoices are bought.
     */
    EINVOICE_QUOTA_EXHAUSTED("The e-invoice plan has no invoices left; buy more on the provider's portal, then issue",
            409),
    /**
     * BE-12, Q-4: a refund proposed at 0 while units are refundable - refused by policy - names its reason from the
     * fixed list (CUSTOMER_DAMAGE, NOT_DEFECTIVE, OUT_OF_POLICY, OTHER).
     */
    RETURN_REFUSAL_REASON_REQUIRED("Give the reason nothing is refunded", 400),
    /** BE-23, Q-11: goods are marked complete, or a return expires, only when no draft return receipt of it is open. */
    RETURN_RECEIPT_DRAFT_OPEN("A return receipt of this return is still being counted; confirm or cancel it first", 409),
    /**
     * BE-22, Q-11: a return receipt takes only cartons of a SKU the return approved; other goods are kept in custody
     * on the return request, not received into stock.
     */
    RETURN_CARTON_NOT_CLAIMED("This carton holds goods the return did not approve; record them in custody on the "
            + "return request instead", 409),
    /**
     * Q-11 (audit round 3, RAD-3): goods kept in custody on a return leave only as the customer chose, and Sales have not
     * recorded that choice yet.
     */
    RETURN_CUSTODY_CHOICE_REQUIRED("Sales have not recorded what the customer chose for these goods yet", 409),
    /** BE-43, Q-18: loose units go no further than what the return approved and has not received yet. */
    RETURN_LOOSE_EXCEEDS_APPROVED("More loose units than the return approved and has not received yet", 409),
    /** BE-43, Q-18: loose units are recorded with a photo. */
    RETURN_LOOSE_PHOTO_REQUIRED("Add a photo of the loose units", 400),
    /**
     * Q-18: a return receipt holding an opened carton or loose units is confirmed by a warehouse manager
     * ({@code procurement-return-receipt-approvals:APPROVE}).
     */
    RETURN_RECEIPT_MANAGER_CONFIRMATION_REQUIRED("This receipt holds opened cartons or loose units; a warehouse "
            + "manager confirms it", 403),
    /** Q-18: such a receipt is confirmed by someone other than who counted it. */
    RETURN_RECEIPT_SELF_CONFIRMATION("A return receipt is confirmed by someone other than who counted it", 409),
    /**
     * BE-18, Q-15: the portal decides per delivery - this one was already settled by a return; a further claim is
     * Sales'.
     */
    RETURN_SHIPMENT_NOT_RETURNABLE("This delivery was already settled by a return; ask Sales to open a further claim",
            409),

    /**
     * Contract e-signing: the one-time code a customer typed is wrong. {@code details.attemptsLeft} says how many tries
     * the code has left (0: it is spent and a new one has to be asked for).
     */
    CONTRACT_OTP_INVALID("The confirmation code is not correct", 422),
    /** There is no live code to check: none was asked for, it timed out, or its five tries are used up. */
    CONTRACT_OTP_EXPIRED("The confirmation code has expired or can no longer be used", 422),
    /**
     * A signed file sent as the contract's signature was refused: not a PDF this can read, or digitally signed in a way
     * that does not hold (the signature is broken, it does not cover the whole file, or it is over a different document
     * than the one that was sent). {@code details.reason} names why, one of {@code SignedPdfInspector.Reasons}. A scan
     * with no digital signature is never refused for that.
     */
    CONTRACT_SIGNED_FILE_REJECTED("The signed file cannot be accepted as the signed contract", 422),

    // ---- 429
    RATE_LIMITED("Too many requests", 429),
    /**
     * Contract e-signing: a new code was asked for too soon after the last, or too often in the last hour.
     * {@code details.retryAfterSeconds} says when it will be answered.
     */
    CONTRACT_OTP_TOO_MANY("Too many confirmation codes were asked for this contract", 429),
    /**
     * Contract e-signing: wrong codes for this revision of the contract reached the lifetime cap
     * ({@code ContractSignOtps.MAX_FAILED_TRIES}); no code is issued or checked until Sales extends the signing deadline
     * or the contract is redrawn as a new revision. Not retryable: waiting does not lift it.
     */
    CONTRACT_OTP_LOCKED("Too many wrong confirmation codes were entered for this contract", 429),
    /** ADR-0014: the per-user daily cap on assistant questions ({@code stockflow.assistant.daily-message-limit}). */
    ASSISTANT_DAILY_LIMIT("You have asked the assistant as many questions as allowed today", 429),
    /**
     * ADR-0014: the model provider's own quota is used up — a daily quota, or a wait longer than
     * a minute — for every model the assistant routes to ({@code stockflow.assistant.routing}).
     * Not retryable: the same question meets the same refusal until the provider renews a quota,
     * hours later. While one model still has a quota, a spent one is reported as
     * {@code ASSISTANT_UNAVAILABLE}: asking again moves on to that model.
     */
    ASSISTANT_QUOTA_EXHAUSTED("The assistant has used up its model provider's quota; it answers "
            + "again once the quota is renewed", 429),

    // ---- 5xx
    INTERNAL_ERROR("Internal server error", 500),
    /** A dependency we call failed. Separated from INTERNAL_ERROR so alerting can tell them apart. */
    EXTERNAL_SERVICE_ERROR("An upstream service is unavailable", 502),
    STORAGE_ERROR("File storage is unavailable", 503),
    /**
     * Contract e-signing: as many uploaded signed PDFs as the server checks at once are being checked
     * ({@code SignedPdfInspector}); a PDF is parsed in memory, so the number at once is bounded. Retryable.
     */
    CONTRACT_INSPECTION_BUSY("Other signed files are being checked right now; try again in a moment", 503),
    /** No portal activation address is configured, so no invitation link can be built. */
    PORTAL_INVITATION_UNAVAILABLE("Portal invitations cannot be sent right now", 503),
    /** No password reset address is configured, so no reset link can be built - for every caller alike. */
    PASSWORD_RESET_UNAVAILABLE("Password reset is not available right now", 503),
    /** The company bank account customers transfer to is not configured for this deployment (SCRUM-193). */
    TRANSFER_INSTRUCTIONS_UNAVAILABLE("Transfer details cannot be shown right now", 503),
    /** No webhook signing secret is configured, so no webhook can be verified; the provider retries later. */
    WEBHOOK_UNAVAILABLE("Webhooks are not accepted right now", 503),
    /** No key to seal stored secrets with is configured (stockflow.security.secrets.key), so none can be saved. */
    SECRETS_UNAVAILABLE("Secrets cannot be saved right now", 503),
    /** The caller's permissions could not be looked up (ADR-0008). The token itself may be fine,
     *  which is why this is a 503 and not a 401 that would sign the user out. */
    AUTHORIZATION_UNAVAILABLE("Permissions cannot be checked right now, please retry", 503),
    /**
     * ADR-0014: the assistant's model provider could not be reached, timed out, or failed (a 5xx,
     * a per-minute 429) after the adapter's own retries. Retryable.
     */
    ASSISTANT_UNAVAILABLE("The assistant cannot answer right now, please retry", 503),
    /**
     * ADR-0014: the model provider refused the key, the model name, the account or the request
     * itself (400, 401, 402, 403, 404). Not retryable: nothing changes until an administrator
     * fixes the configuration.
     */
    ASSISTANT_MISCONFIGURED("The assistant is not set up correctly; please tell an administrator",
            503),
    /** ADR-0014: the assistant is switched off, or has no credentials, in this deployment. Not retryable. */
    ASSISTANT_DISABLED("The assistant is not available in this deployment", 503);

    private final String defaultMessage;
    private final int httpStatus;

    ErrorCode(String defaultMessage, int httpStatus) {
        this.defaultMessage = defaultMessage;
        this.httpStatus = httpStatus;
    }

    public String defaultMessage() {
        return defaultMessage;
    }

    public int httpStatus() {
        return httpStatus;
    }

    /**
     * Whether repeating the identical request could plausibly succeed.
     *
     * <p>Exposed so a client — or our own {@code RestClient} retry policy — can decide without
     * hard-coding a list of status codes. A 409 from an optimistic lock is worth retrying; a 409
     * from insufficient stock is not, because nothing about retrying makes stock appear.</p>
     *
     * <p>{@code ASSISTANT_QUOTA_EXHAUSTED} and {@code ASSISTANT_MISCONFIGURED} are absent on
     * purpose, although one is a 429 and the other a 503: a spent quota comes back hours later and
     * a refused key never does, so a client that retried would only spend the user's questions on
     * the same refusal.</p>
     */
    public boolean isRetryable() {
        return switch (this) {
            case OPTIMISTIC_LOCK, LOCK_TIMEOUT, RATE_LIMITED,
                 EXTERNAL_SERVICE_ERROR, STORAGE_ERROR, IDEMPOTENT_REQUEST_IN_PROGRESS,
                 AUTHORIZATION_UNAVAILABLE, ASSISTANT_BUSY, ASSISTANT_UNAVAILABLE, CONTRACT_INSPECTION_BUSY -> true;
            default -> false;
        };
    }

    /** 5xx means we broke; 4xx means the caller did. Used to decide log level and alerting. */
    public boolean isServerFault() {
        return httpStatus >= 500;
    }
}

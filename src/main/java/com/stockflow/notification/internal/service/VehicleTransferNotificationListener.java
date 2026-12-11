package com.stockflow.notification.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.common.security.Role;
import com.stockflow.contracts.VehicleTransferred;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * Tells the warehouse manager(s) of the destination that a vehicle was moved to their warehouse (kltn-docs 09 BR-48;
 * owner decision 10/12/2026: the move is one step, so the destination hears it rather than confirming it): INFO, in
 * the in-app inbox only, naming the plate and the warehouse it came from; the reason is in the vehicle's log, which
 * the link opens (the event carries no typed text). As for the capacity warning,
 * the recipients are a role, not a permission: the ACTIVE warehouse managers who can see the destination. A
 * redelivered event tells nobody twice ({@code vehicle-transferred:<event>}).
 */
@Component
class VehicleTransferNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(VehicleTransferNotificationListener.class);

    static final String CATEGORY = "FLEET";
    static final String SOURCE_TYPE = "VEHICLE";

    private final StaffDirectory staff;
    private final Inbox inbox;
    private final WarehouseService warehouses;

    VehicleTransferNotificationListener(StaffDirectory staff, Inbox inbox, WarehouseService warehouses) {
        this.staff = staff;
        this.inbox = inbox;
        this.warehouses = warehouses;
    }

    @ApplicationModuleListener
    public void on(VehicleTransferred event) {
        List<UUID> managers = staff.activeStaff(Role.WAREHOUSE_MANAGER, event.toWarehouseId()).stream()
                .map(StaffContact::userId).filter(Objects::nonNull).distinct().toList();
        if (managers.isEmpty()) {
            log.info("Vehicle {} moved to warehouse {}: no warehouse manager to tell", LogSafe.text(event.plate()),
                    event.toWarehouseId());
            return;
        }
        int told = inbox.post(managers, message(event, name(event.fromWarehouseId()), name(event.toWarehouseId())));
        log.info("Vehicle {} moved to warehouse {}: {} warehouse manager(s) told", LogSafe.text(event.plate()),
                event.toWarehouseId(), told);
    }

    private String name(UUID warehouseId) {
        return warehouses.findWarehouse(warehouseId).map(WarehouseView::name).orElse(warehouseId.toString());
    }

    static InboxMessage message(VehicleTransferred event, String from, String to) {
        ResourceBundle texts = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        String title = texts.getString("inbox.vehicle.transferred.title").formatted(event.plate(), to);
        String body = texts.getString("inbox.vehicle.transferred.body").formatted(event.plate(), from, to);
        return new InboxMessage(CATEGORY, InboxSeverity.INFO,
                title.length() <= InboxMessage.TITLE_MAX ? title : title.substring(0, InboxMessage.TITLE_MAX),
                body.length() <= InboxMessage.BODY_MAX ? body : body.substring(0, InboxMessage.BODY_MAX),
                "/fulfillment/vehicles?vehicleId=" + event.vehicleId(), SOURCE_TYPE,
                event.vehicleId().toString(), "vehicle-transferred:" + event.eventId());
    }
}

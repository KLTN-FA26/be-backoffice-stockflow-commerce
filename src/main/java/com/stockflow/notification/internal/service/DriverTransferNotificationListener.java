package com.stockflow.notification.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.common.security.Role;
import com.stockflow.contracts.DriverTransferred;
import com.stockflow.identity.api.IdentityService;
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
 * Tells the warehouse manager(s) of the destination that a driver's profile was moved to their warehouse (kltn-docs 09
 * BR-48; owner decision 11/12/2026, impl-giao-p1-q5, as for a vehicle): INFO, in the in-app inbox only, naming the
 * driver and the warehouse they came from; the reason is in the profile's log, which the link opens (the event carries
 * no typed text). As for the vehicle transfer, the recipients are a role, not a permission: the ACTIVE warehouse
 * managers who can see the destination. A redelivered event tells nobody twice ({@code driver-transferred:<event>}).
 */
@Component
class DriverTransferNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(DriverTransferNotificationListener.class);

    static final String CATEGORY = "FLEET";
    static final String SOURCE_TYPE = "DRIVER_PROFILE";

    private final StaffDirectory staff;
    private final Inbox inbox;
    private final WarehouseService warehouses;
    private final IdentityService identity;

    DriverTransferNotificationListener(StaffDirectory staff, Inbox inbox, WarehouseService warehouses,
                                       IdentityService identity) {
        this.staff = staff;
        this.inbox = inbox;
        this.warehouses = warehouses;
        this.identity = identity;
    }

    @ApplicationModuleListener
    public void on(DriverTransferred event) {
        List<UUID> managers = staff.activeStaff(Role.WAREHOUSE_MANAGER, event.toWarehouseId()).stream()
                .map(StaffContact::userId).filter(Objects::nonNull).distinct().toList();
        if (managers.isEmpty()) {
            log.info("Driver profile {} moved to warehouse {}: no warehouse manager to tell", event.driverProfileId(),
                    event.toWarehouseId());
            return;
        }
        String driver = identity.displayNames(List.of(event.userId())).getOrDefault(event.userId(),
                event.userId().toString());
        int told = inbox.post(managers, message(event, driver, name(event.fromWarehouseId()),
                name(event.toWarehouseId())));
        log.info("Driver {} moved to warehouse {}: {} warehouse manager(s) told", LogSafe.text(driver),
                event.toWarehouseId(), told);
    }

    private String name(UUID warehouseId) {
        return warehouses.findWarehouse(warehouseId).map(WarehouseView::name).orElse(warehouseId.toString());
    }

    static InboxMessage message(DriverTransferred event, String driver, String from, String to) {
        ResourceBundle texts = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        String title = texts.getString("inbox.driver.transferred.title").formatted(driver, to);
        String body = texts.getString("inbox.driver.transferred.body").formatted(driver, from, to);
        return new InboxMessage(CATEGORY, InboxSeverity.INFO,
                title.length() <= InboxMessage.TITLE_MAX ? title : title.substring(0, InboxMessage.TITLE_MAX),
                body.length() <= InboxMessage.BODY_MAX ? body : body.substring(0, InboxMessage.BODY_MAX),
                "/fulfillment/drivers?driverId=" + event.driverProfileId(), SOURCE_TYPE,
                event.driverProfileId().toString(), "driver-transferred:" + event.eventId());
    }
}

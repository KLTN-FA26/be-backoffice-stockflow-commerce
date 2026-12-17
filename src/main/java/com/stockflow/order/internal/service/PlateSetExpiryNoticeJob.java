package com.stockflow.order.internal.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;

/**
 * "Khuôn sắp hết hạn lưu" (LUONG-NGHIEP-VU 4.4; B3.4): announces the kept plate sets whose storage period ends within
 * the plate setting's notice days ({@link PlateSetExpiryNotices#announce}). It ticks every hour rather than once at a
 * fixed time, so a day the application started late is not skipped; the period's row makes every later tick, and a
 * second instance after ShedLock let go, publish nothing for a period already announced. Off in tests, which call the
 * service with the moment they choose.
 */
@Component
class PlateSetExpiryNoticeJob {

    private static final Logger log = LoggerFactory.getLogger(PlateSetExpiryNoticeJob.class);

    private final PlateSetExpiryNotices notices;
    private final Clock clock;

    PlateSetExpiryNoticeJob(PlateSetExpiryNotices notices, Clock clock) {
        this.notices = notices;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${stockflow.order.plate-set-expiry-notice-interval:PT1H}",
            initialDelayString = "${stockflow.order.plate-set-expiry-notice-initial-delay:PT2M}")
    @SchedulerLock(name = "order.plateSetExpiryNotice", lockAtMostFor = "PT10M", lockAtLeastFor = "PT10S")
    public void announce() {
        PlateSetExpiryNotices.Outcome outcome = notices.announce(clock.instant());
        if (outcome.announced() > 0) {
            log.info("Plate sets whose storage ends soon, announced on {}: {}", outcome.day(), outcome.announced());
        }
    }
}

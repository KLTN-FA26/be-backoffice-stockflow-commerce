-- Nothing of a production order leaves the system any more (decided 2026-12-22, design of printing at the warehouse
-- section 6): the e-mails to the producer, their re-send and their retry job are gone. Publications of the removed
-- listeners would stay incomplete for ever, and the removed job's lock row is idle. The delivery log keeps what was
-- sent.
DELETE FROM public.event_publication
 WHERE event_type = 'com.stockflow.notification.internal.domain.ProductionOrderMailResend'
    OR listener_id LIKE '%ProductionOrderMailListener%';
DELETE FROM platform.shedlock WHERE name = 'notification.retryProductionOrderMail';

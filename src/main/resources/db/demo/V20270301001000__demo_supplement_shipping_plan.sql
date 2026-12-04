-- Demo: the two showcase orders a supplementary quote is opened on (flow audit 2026-12-03 §6) - the DRAFT order
-- SO-20261202-900002 and the PENDING_CONTRACT order SO-20261120-900001 - were seeded before an order line carried its
-- shipping plan (V20270301000500), so SupplementRules refused both with ORDER_WITHOUT_SHIPPING_PLAN. Each has one line of
-- 60 cartons over a contract of two delivery batches: 30 + 30, with no shipping surcharge (the demo ships at the
-- quote's own fee).
--
-- tg_order_line_frozen lets only the transaction placing an order write the lines of an order past DRAFT; the demo marks
-- this transaction as placing those two orders (transaction-local), as ordering.mark_order_placing does, rather than
-- disabling the trigger. A database without these orders (a fresh schema with no demo) changes nothing.

SELECT set_config(ordering.order_placing_key(o.id), 'on', true)
  FROM ordering.customer_order o
 WHERE o.order_number IN ('SO-20261202-900002', 'SO-20261120-900001');

UPDATE ordering.order_line ol
   SET batch_cartons = '{30,30}', shipping_surcharge_per_carton = 0
  FROM ordering.customer_order o
 WHERE o.id = ol.order_id
   AND o.order_number IN ('SO-20261202-900002', 'SO-20261120-900001')
   AND ol.cartons = 60
   AND ol.batch_cartons IS NULL
   AND ol.shipping_surcharge_per_carton IS NULL;

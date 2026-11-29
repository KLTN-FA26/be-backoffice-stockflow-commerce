# Pick route on the warehouse map — design

Date: 2026-11-29 · Size: small change · Status: approved and built 2026-11-29 (branch feat/pick-route-map; frontend contract docs/pick-route-fe-contract.md)

## Intent

Pickers lose time finding where the cartons of a pick task are. Today a task's lines are numbered by location code,
alphabetically (`PickList.java`, stops sorted by `locationCode`), and nothing tells the picker where a bin is on the
floor. Putaway already solves the same problem (issue #410): stops ordered nearest-first from where the clerk is, each
with its point on the map and the line to walk to it round shelves, walls and closed doors. Picking gets the same.

## Goals / non-goals

- Goal: the pick list shows, for the lines still to pick, the visiting order, each stop's point on the map and the
  walking line to it — the same shape the putaway trip already returns, so the front end draws it the same way.
- Goal: the order follows the picker: after each scan, the rest is ordered again from the bin just scanned.
- Goal: when several cartons tie on FIFO (received the same day), allocation takes the nearest ones, so a task's
  cartons sit close together.
- Non-goal: dropping FIFO. Weighed with the owner on 2026-11-29 and kept: oldest receipt day still goes first
  (kltn-docs 01 BR-17, 07 BR-03); distance only decides among cartons of the same day.
- Non-goal: changing what a picker must scan, the lock order, or `sequence_no` (it stays the stored creation order).
- Non-goal: a better algorithm than putaway's (nearest neighbour, Manhattan order, A* line). One route logic for both.
- Anti-goal: a route that blocks picking. It is advice; any line may still be picked in any order, and a location the
  map cannot place still appears, after the placed ones, with no line.

## Approaches

- **A — computed on read, like putaway (chosen by the owner).** Nothing stored; reordered from the last scan.
- B — order computed once at task creation into `sequence_no`. Goes stale as soon as the picker deviates, and the
  start point is unknown at creation.
- C — only each bin's coordinates, no line, no order. Cheapest, but does not walk the picker there.

## Design

1. **warehouse — one route service behind `warehouse :: api`** (`fulfillment` already depends on it). A new interface,
   e.g. `WalkingRoutes.route(warehouseId, originLocationCode, locationCodes)` → ordered stops (sequence, code, x, y,
   path). Its implementation is the `route(...)` + `paths(...)` pair now private in `PutawayTripsImpl`, moved out and
   shared, so putaway and picking use the same code. `PutawayStopReader` gets a lookup by location code
   (`uk_storage_location_code` makes a code unique). The stop record reuses `PutawayTripView.Stop` / `MapPoint` or is
   lifted to a neutral name — builder's call, smallest diff wins.
2. **Origin.** The location of the most recently picked/staged line of the task (`scannedLocationCode`, latest
   `pickedAt`); before any scan, the task's staging area for a STAGING task; otherwise none, and the route begins at
   the first stop by code (putaway's existing fallback).
3. **fulfillment — a read endpoint** `GET /api/v1/fulfillment/tasks/{taskId}/route`, same permission and scope rules as
   `GET …/pick-lines` (assignee or a manager of the task's warehouse). It returns the open lines' locations as stops,
   each stop listing its pick-line ids (several cartons may share a bin). Read-only, no locks.
4. **Allocation tie-break — inventory.** `StockAllocator.comparator()` today orders by `receivedAt`, then location
   code, then id. It becomes: receipt **day** in `BusinessCalendar.ZONE` (nulls last, as now), then distance, then
   location code, then id. Distance is a nearest-neighbour chain over the candidates' stand points: the first carton
   of a day group is the one nearest the previous carton chosen in the same allocation (for the very first, the
   lowest location code, as today); each next is nearest the last chosen. Points come from the warehouse route service
   (a `standPoints(locationIds)` read on the same `warehouse :: api` interface; `inventory` already depends on it), read
   before the stock rows are locked, so lock order is unchanged. A location the map cannot place sorts after placed ones
   within its day. `StockAllocator` stays pure: it receives the points as data. The FIFO javadoc there and in
   `InventoryServiceImpl` (`:309`, `:774`) is rewritten to say day-FIFO, distance within the day.
5. **Business docs.** kltn-docs 07 BR-03.3 gains "same day → nearest carton", and 07's assumption line (route
   optimisation deferred, C17) is rewritten: route on the map is built; waves and zones stay deferred.
6. **Tests.** Unit test of the moved route logic stays green (putaway's existing tests); one integration test of the new
   endpoint on demo data: order from origin, reorder after a scan, unplaceable location last with a null path.
   `StockAllocatorTest`: an older day still wins over a nearer carton; within a day the nearest wins; no map → code
   order as today. Existing FIFO tests stay green (they differ in day, or fall back to code order).

## Left to the builder

Names of the new interface and records; whether the route rides on the existing pick-lines response instead of its own
endpoint (own endpoint is the default: the lines endpoint is paged, a route is not).

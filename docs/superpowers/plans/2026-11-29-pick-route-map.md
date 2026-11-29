# Pick route on the warehouse map — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [x]`) syntax for tracking.

**Goal:** a pick task shows its remaining stops in walking order with map points and walking lines, and allocation
takes the nearest carton among cartons received the same day.

**Architecture:** the route logic now private in `PutawayTripsImpl` moves to a package-private `RouteBuilder` in
`warehouse/internal/service`, used by putaway and by a new `warehouse :: api` interface `WalkingRoutes` (stand points
and routes by location code). `fulfillment` exposes the route of a task; `inventory` passes stand points into the pure
`StockAllocator`, which breaks a same-day FIFO tie by a nearest-neighbour chain.

**Tech Stack:** Java 21, Spring Boot 3.5, Spring Modulith 1.4, JUnit 5, Testcontainers.

**Spec:** `docs/superpowers/specs/2026-11-29-pick-route-map-design.md`

## Global Constraints

- No new migration, no new dependency, no new permission: the route reads with the pick-lines endpoint's rules.
- FIFO by receipt **day** in `BusinessCalendar.ZONE`; nulls last; distance only within a day.
- `StockAllocator` stays free of Spring and of other modules' types.
- Lock order unchanged: points are read before any stock lock.

## Review Focus

- Warehouse with no map / bins with no shelf: route stops have null x/y/path, allocation falls back to code order.
- A task whose every line is picked: the route is empty, not an error.
- Several cartons in one bin: one stop listing every line id.
- Short-pick replacement: nearest to the short carton within the oldest day.
- Availability listing (`InventoryServiceImpl` ~:347) keeps a deterministic order under the day comparator.

---

### Task 1: `WalkingRoutes` in warehouse, putaway on the shared builder

Create `warehouse/api/WalkingRoutes.java`, `warehouse/api/RouteStop.java`, `warehouse/internal/service/RouteBuilder.java`,
`warehouse/internal/service/WalkingRoutesImpl.java`; route/paths move out of `PutawayTripsImpl`; `PutawayStopReader`
gains a lookup by code.

- `Map<String, RouteStop.Point> standPoints(Collection<String> locationCodes)` — absent code = map cannot place it.
- `List<RouteStop> route(UUID warehouseId, String originLocationCode, Collection<String> locationCodes)`.
- `record RouteStop(int sequence, String locationCode, BigDecimal x, BigDecimal y, List<Point> path)`.

- [x] Tests: nearest first from origin; unknown code last with null point/path; putaway trip tests stay green.

### Task 2: route of a pick task

`PickLists.route(taskId, actor)`, `GET /api/v1/fulfillment/tasks/{taskId}/route`, `PickRouteStop(sequence,
locationCode, x, y, path, lineIds)`. Origin: `scannedLocationCode` of the latest `pickedAt`; else the staging area of
a STAGING task; else null. Stops: OPEN lines. Same read checks as `lines(...)`.

- [x] Tests: OPEN lines only; reorders after a confirmation; empty when all picked.

### Task 3: nearest within a day in `StockAllocator`

`comparator()` = receipt day, location code, id. New `plan(..., Map<String, Point> points, Point from)`; the 4-arg
`plan` calls it with no points. Chain: within the current day, smallest Manhattan distance to `here`, ties and missing
points by `comparator()`. `allocate` chains across reservations; `reallocate` starts at the short carton.

- [x] Tests: older day beats nearer; same day nearest wins; chain; no points → today's order.

### Task 4: docs

- [x] `CLAUDE.md` §4 allocation sentence.
- [ ] kltn-docs 07 BR-03.3, line 30 and the edge-case table: patch ready, not pushed (this session cannot reach KLTN-FA26/docs).

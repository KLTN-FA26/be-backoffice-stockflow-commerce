# Pick route on the warehouse map: the frontend contract

A pick task now tells the picker where its cartons are and how to walk there, the same way a putaway trip does
(issue #410). Draw it with the putaway trip's map screen: the stop and point shapes are the same.

## The call

```
GET /api/v1/fulfillment/tasks/{taskId}/route        permission fulfillment pick lists READ (same as /pick-lines)
    ?lineIds=<uuid>,<uuid>,...    optional: only these lines (the cartons chosen for this walk)
    &cartons=<n>                  optional: only the nearest n cartons, n >= 1 (else 400 VALIDATION_FAILED)
-> 200 data: [ {sequence, locationCode, x, y, path: [{x, y}, ...], lineIds: [uuid, ...]}, ... ]
```

- **Choosing the cartons of a walk:** a task holds every carton of its delivery batch; the picker need not walk to all
  of them at once. Send the `lineId`s (from `GET …/pick-lines`; show the LPN, send the id) of the cartons chosen,
  and/or `cartons=n` for the nearest n of them. Both given: the nearest n among the chosen. An id that is no longer an
  OPEN line (picked since) is skipped, so keep sending the same selection after each scan. Nothing is stored: the
  screen keeps the selection.

- **Stops are the bins of the OPEN lines**, one stop per bin however many cartons are there; `lineIds` names the
  pick lines (from `GET …/pick-lines`) to show at that stop.
- **Order:** nearest first by the walk (see below), measured from the bin of the last carton taken; before any carton is taken, from the
  task's staging area (STAGING task), else from the warehouse's dispatch area (the first by code when it has
  several), else, with neither on the map, from the first bin by code. Call it again after every scan
  (`POST …/pick-lines/{lineId}/confirmation`): the order starts again from where the picker now stands.
- **`x`, `y`:** where the picker stands, in metres on the warehouse map (the same unit as the map endpoints).
- **`path`:** the line to walk to the stop, round shelves, walls and closed doors: from where the picker is for the
  first stop, then from the stop before. `null` when it cannot be drawn: draw a straight segment instead.
- **A bin the map cannot place** comes last with `x`, `y` and `path` all `null`: list it, do not draw it.
- **Empty list** once nothing is left to pick. Not an error.
- **Advice only:** the picker may scan the lines in any order; nothing is refused for leaving the route.

## Which cartons a task gets

Unchanged for the screen, worth knowing: allocation is still FIFO by **receipt day**, and among cartons received the
same day the one nearest the walk is taken - the walk starting at the warehouse's dispatch area - so a task's cartons tend to lie close together (decided 2026-11-29).

**Nearest is the walk, not the straight line** (2026-12-04): both the order of the stops and the choice between cartons of
one receipt day measure the distance walked round shelves, walls and closed doors - the same way `path` is drawn - so
the order matches the lines on the map. A bin no way leads to comes after every one that can be reached. A warehouse
with no map still measures |dx| + |dy|.

## Where the cartons go is chosen at the release (2026-12-04)

The release dialog ("Xuất kho") chooses where the order's cartons go, and the cartons of one receipt day are chosen
nearest that place - so a task picking to a staging area gets cartons near the staging area, not near dispatch:

```
POST /api/v1/orders/{orderId}/release
{ "warehouseId": "...", "deliveryBatchId": null,
  "destination": "STAGING",              optional: DISPATCH (default) | STAGING
  "stagingLocationCode": "HCM-STG01" }   optional: the warehouse's only active staging area when omitted
-> 422 STAGING_AREA_INVALID: not an active staging area of the warehouse, or none named while it has none or several
```

- `GET /api/v1/fulfillment/task-candidates` carries `releaseDestination` (`DISPATCH` | `STAGING`) and
  `releaseStagingLocationCode`: the create-task dialog proposes them.
- `POST /api/v1/fulfillment/tasks` **without** `destination` takes the release's; a destination sent wins.
- Changing a PENDING task's destination afterwards does not choose the cartons again; only the walk starts elsewhere.
- An order picked ahead of its release (awaiting stock) chooses its cartons when the task is created, nearest the
  task's destination.

